package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.Objects;

/**
 * Publishes one complete reject set before the independently fenced primary file.
 * A local publish is never a parent confirmation. Each request and publish is attempted once;
 * the caller retains the root reservation until both observations have been persisted.
 */
final class RejectFileArtifactExecutor {
    private final RejectFileArtifactStager stager;
    private final FileArtifactExecutor.LongClock clock;

    RejectFileArtifactExecutor() {
        this(new RejectFileArtifactStager(), System::nanoTime);
    }

    RejectFileArtifactExecutor(RejectFileArtifactStager stager, FileArtifactExecutor.LongClock clock) {
        this.stager = Objects.requireNonNull(stager);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Invalid frozen identities/roots fail before a factory or MAY_WRITE can be entered. */
    Outcome execute(RejectFileOutputSnapshotPlan plan, String runId, long generation, String snapshotHash,
                    String inputRoot, String outputRoot, PipeExecutionHooks hooks,
                    long startedNanos, NodeMetrics nodes) throws IOException {
        if (plan == null || hooks == null || inputRoot == null || outputRoot == null) {
            throw new IOException("QUALITY_REJECT_EXECUTION_ARGUMENT");
        }
        RejectArtifactPlan destination = plan.derive(runId, generation, snapshotHash);
        plan.fileRoot(inputRoot);
        plan.outputRoot(outputRoot);
        RejectArtifactObservation unknown = unknown(destination);

        RejectFileArtifactStager.Prepared prepared;
        try {
            prepared = stager.stage(plan, runId, generation, snapshotHash, inputRoot, outputRoot,
                    hooks, startedNanos, nodes);
        } catch (RejectFileArtifactStager.StageFailure failure) {
            return failed(hooks, failure.cleanup(), null, false, failure.code(),
                    failure.readRows(), failure.outputRows(), failure.valueBytes(), startedNanos);
        }

        RejectArtifactObservation confirmed = null;
        boolean rejectPermissionPossible = false;
        boolean primaryConfirmed = false;
        boolean commitBoundary = false;
        FailureCode failureCode = FailureCode.INTERNAL_ERROR;
        Phase phase = Phase.REJECT_PERMIT;
        RejectFileArtifactStager.Cleanup cleanup;
        try {
            checkpoint(plan.output(), hooks, startedNanos);
            ObjectNode descriptor = prepared.rejectDescriptor().json();
            // A request/ACK failure cannot prove that the parent did not grant publication.
            rejectPermissionPossible = true;
            hooks.rejectPublish(descriptor);

            phase = Phase.REJECT_PUBLICATION;
            prepared.publishReject();

            phase = Phase.REJECT_CONFIRMATION;
            RejectArtifactObservation fact = hooks.rejectPublished(descriptor);
            fact = RejectArtifactObservation.parse(destination, fact == null ? null : fact.json());
            if (fact.status() != RejectArtifactObservation.Status.CONFIRMED
                    || !WorkerJson.canonical(descriptor).equals(WorkerJson.canonical(fact.json().get("artifact")))) {
                throw WorkerJson.invalid();
            }
            // Keep this ACK-backed fact outside cleanup: local state remains PUBLISHED_LOCAL.
            confirmed = fact;

            if (prepared.completion() == RejectArtifactStager.Completion.QUALITY_THRESHOLD_EXCEEDED) {
                failureCode = FailureCode.INVALID_VALUE;
            } else {
                phase = Phase.PRIMARY_INTENT;
                checkpoint(plan.output(), hooks, startedNanos);
                // An exception can follow a durable COMMITTING transition even before publish.
                commitBoundary = true;
                ExecutionHooks.CommitDecision decision = hooks.beforeCommit();
                if (decision == ExecutionHooks.CommitDecision.REJECTED) {
                    commitBoundary = false;
                    failureCode = FailureCode.COMMIT_REJECTED;
                } else {
                    if (decision != ExecutionHooks.CommitDecision.ACKNOWLEDGED) throw WorkerJson.invalid();
                    phase = Phase.PRIMARY_PUBLICATION;
                    checkpoint(plan.output(), hooks, startedNanos);
                    prepared.publishMain();
                    phase = Phase.PRIMARY_CONFIRMATION;
                    hooks.fileOutputCommitted(prepared.mainDescriptor());
                    primaryConfirmed = true;
                }
            }
        } catch (Exception failure) {
            failureCode = code(failure, phase.failureCode);
        } finally {
            // Also closes published reject handles without retrying/deleting their data.
            // Neither uncertain cleanup nor a local observation can undo a durable ACK.
            cleanup = discard(prepared, unknown);
        }

        if (primaryConfirmed) {
            return new Outcome(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                    ExecutionResult.TargetState.COMMITTED, prepared.readRows(), prepared.outputRows(),
                    prepared.valueBytes(), elapsed(startedNanos)), confirmed);
        }
        if (confirmed == null && rejectPermissionPossible
                && cleanup.reject().status() == RejectArtifactObservation.Status.NOT_PUBLISHED) {
            // Local discard is insufficient after the independent permit may have arrived.
            // Keep the true primary rollback and persist the role uncertainty separately.
            cleanup = new RejectFileArtifactStager.Cleanup(cleanup.mainAbsent(), unknown);
        }
        return failed(hooks, cleanup, confirmed, commitBoundary || prepared.mainPublishAttempted(),
                failureCode, prepared.readRows(), prepared.outputRows(), prepared.valueBytes(), startedNanos);
    }

    private Outcome failed(PipeExecutionHooks hooks, RejectFileArtifactStager.Cleanup cleanup,
                           RejectArtifactObservation confirmed, boolean primaryUncertain, FailureCode code,
                           long readRows, long outputRows, long valueBytes, long startedNanos) {
        RejectArtifactObservation reject = confirmed == null ? cleanup.reject() : confirmed;
        if (!primaryUncertain && cleanup.mainAbsent()) {
            try {
                hooks.afterRollback();
                return new Outcome(result(code, ExecutionResult.TargetState.ROLLED_BACK,
                        readRows, outputRows, valueBytes, startedNanos), reject);
            } catch (Exception missingRollbackAck) {
                safeUnknown(hooks);
                return new Outcome(result(FailureCode.ROLLBACK_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN,
                        readRows, outputRows, valueBytes, startedNanos), reject);
            }
        }
        safeUnknown(hooks);
        return new Outcome(result(code, ExecutionResult.TargetState.UNKNOWN,
                readRows, outputRows, valueBytes, startedNanos), reject);
    }

    private static RejectFileArtifactStager.Cleanup discard(RejectFileArtifactStager.Prepared prepared,
                                                            RejectArtifactObservation unknown) {
        try {
            return prepared.discard();
        } catch (Exception | LinkageError uncertain) {
            RejectArtifactObservation local = unknown;
            try {
                RejectArtifactObservation observed = prepared.rejectObservation();
                if (observed != null && observed.status() != RejectArtifactObservation.Status.CONFIRMED) {
                    local = observed;
                }
            } catch (Exception | LinkageError ignored) { /* No stronger local absence evidence exists. */ }
            return new RejectFileArtifactStager.Cleanup(false, local);
        }
    }

    private void checkpoint(FileArtifactExecutor.OutputSpec plan, PipeExecutionHooks hooks, long started)
            throws Exception {
        checkBudget(plan, started);
        hooks.checkMayWrite();
        checkBudget(plan, started);
    }

    private void checkBudget(FileArtifactExecutor.OutputSpec plan, long started) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        if (clock.nanoTime() - started >= plan.timeoutSeconds() * 1_000_000_000L) {
            throw new SQLTimeoutException("TIMEOUT");
        }
    }

    private static FailureCode code(Exception failure, FailureCode fallback) {
        return failure instanceof ExecutionHooks.Halt halt ? halt.code()
                : failure instanceof SQLTimeoutException ? FailureCode.TIMEOUT : fallback;
    }

    private ExecutionResult result(FailureCode code, ExecutionResult.TargetState state,
                                   long readRows, long outputRows, long valueBytes, long started) {
        return new ExecutionResult(state == ExecutionResult.TargetState.UNKNOWN
                ? ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN : ExecutionResult.Status.FAILED,
                code == FailureCode.NONE ? FailureCode.INTERNAL_ERROR : code, state,
                Math.max(0, readRows), Math.max(0, outputRows), Math.max(0, valueBytes), elapsed(started));
    }

    private long elapsed(long started) { return Math.max(0, (clock.nanoTime() - started) / 1_000_000L); }

    private static void safeUnknown(PipeExecutionHooks hooks) {
        try { hooks.outcomeUnknown(); }
        catch (Exception ignored) { /* The parent retains its existing uncertain outcome and locks. */ }
    }

    private static RejectArtifactObservation unknown(RejectArtifactPlan plan) throws IOException {
        ObjectNode value = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1).put("status", "UNKNOWN");
        value.putNull("artifact");
        return RejectArtifactObservation.parse(plan, value);
    }

    private enum Phase {
        REJECT_PERMIT(FailureCode.HOOK_FAILED),
        REJECT_PUBLICATION(FailureCode.WRITE_FAILED),
        REJECT_CONFIRMATION(FailureCode.HOOK_FAILED),
        PRIMARY_INTENT(FailureCode.COMMIT_ACK_FAILED),
        PRIMARY_PUBLICATION(FailureCode.COMMIT_FAILED),
        PRIMARY_CONFIRMATION(FailureCode.COMMIT_ACK_FAILED);

        final FailureCode failureCode;
        Phase(FailureCode failureCode) { this.failureCode = failureCode; }
    }

    record Outcome(ExecutionResult primary, RejectArtifactObservation reject) {
        Outcome {
            Objects.requireNonNull(primary);
            Objects.requireNonNull(reject);
        }
    }
}
