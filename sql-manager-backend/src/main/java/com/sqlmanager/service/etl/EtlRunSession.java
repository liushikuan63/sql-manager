package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class EtlRunSession {
    private static final Set<String> PRE_COMMIT = new HashSet<>(Arrays.asList("QUEUED", "STARTING", "RUNNING", "CANCEL_REQUESTED"));
    private static final Set<String> TERMINAL = new HashSet<>(Arrays.asList("SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN"));
    private final EtlFlowStore store;
    private final EtlAdmissionGuard admission;
    private final RuntimeExecutionGate gate;
    private final EtlWorkerProtocol protocol;
    private final String runId;
    private final long generation;
    private final String snapshotHash;
    private final JsonNode fileOutputSnapshot;
    private final EtlArtifactStore artifacts;
    private ObjectNode confirmedArtifact;
    private boolean writesPossible;
    private boolean completed;

    EtlRunSession(EtlFlowStore store, EtlAdmissionGuard admission, RuntimeExecutionGate gate,
                  String runId, long generation, String snapshotHash, String nonce) {
        this(store, admission, gate, runId, generation, snapshotHash, nonce, null, null);
    }

    EtlRunSession(EtlFlowStore store, EtlAdmissionGuard admission, RuntimeExecutionGate gate,
                  String runId, long generation, String snapshotHash, String nonce,
                  JsonNode snapshot, EtlArtifactStore artifacts) {
        this.store = store;
        this.admission = admission;
        this.gate = gate;
        this.runId = runId;
        this.generation = generation;
        this.snapshotHash = snapshotHash;
        if (snapshot != null && EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText())) {
            // Even a queued/internal run must resolve its owning version before START. The
            // separate permit/confirmation protocol is not active, so no MAY_WRITE is possible.
            store.rejectPlan(runId, generation, snapshotHash);
            throw new EtlFlowException("ETL_REJECT_RUNTIME_UNAVAILABLE", 422);
        }
        boolean fileOutput = snapshot != null
                && EtlFileOutputContract.supports(snapshot.path("capabilityVersion").asText());
        if (fileOutput) {
            EtlFileOutputContract.validateSnapshot(snapshot);
            if (artifacts == null || !snapshotHash.equals(EtlJdbcCompiler.hash(
                    EtlGraphContract.canonical(snapshot).toString()))) {
                throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        this.fileOutputSnapshot = fileOutput ? snapshot.deepCopy() : null;
        this.artifacts = fileOutput ? artifacts : null;
        this.protocol = new EtlWorkerProtocol(runId, generation, snapshotHash, nonce,
                fileOutput ? EtlFileOutputContract.format(this.fileOutputSnapshot) : null);
    }

    void enableDiagnostics(JsonNode snapshot) throws IOException {
        protocol.enableDiagnostics(snapshot);
    }

    void exchange(InputStream input, OutputStream output) throws IOException {
        for (;;) {
            ObjectNode frame = protocol.read(input);
            if (frame == null) throw new IOException("ETL_WORKER_PROTOCOL_INCOMPLETE");
            String type = frame.path("type").textValue();
            String decision = decide(frame, type);
            if ("MAY_WRITE".equals(type) && "ACKNOWLEDGED".equals(decision)) {
                // A failed flush does not prove that the worker missed the permit.
                writesPossible = true;
            }
            if ("RESULT".equals(type)) {
                // Both observations must commit in one transaction before even the first ACK byte.
                if (frame.has("diagnostics")) {
                    store.recordResultObservation(runId, generation, snapshotHash, EtlResultSummary.fromFrame(frame), frame.get("diagnostics"));
                } else {
                    store.recordResultSummary(runId, generation, snapshotHash, EtlResultSummary.fromFrame(frame));
                }
            }
            protocol.acknowledge(frame, decision, output);
            if ("RESULT".equals(type)) {
                completed = true;
                return;
            }
        }
    }

    private String decide(ObjectNode frame, String type) throws IOException {
        Map<String, Object> run = current();
        String status = (String) run.get("status");
        if ("MAY_WRITE".equals(type)) {
            if ("CANCEL_REQUESTED".equals(status) || "CANCELLED".equals(status)) return "CANCELLED";
            if (!"STARTING".equals(status) && !"RUNNING".equals(status) && !"COMMITTING".equals(status)) return "ADMISSION_DENIED";
            try {
                admission.checkWorkerMayWrite();
                if ("STARTING".equals(status)) transition(run, "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
                return "ACKNOWLEDGED";
            } catch (RuntimeException denied) {
                return gate.isReady() ? "ADMISSION_DENIED" : "LEASE_LOST";
            }
        }
        if ("BEFORE_COMMIT".equals(type)) {
            if ("CANCEL_REQUESTED".equals(status)) return "REJECTED";
            if (!"RUNNING".equals(status) || !writesPossible) throw invalid();
            try {
                admission.checkWorkerMayWrite();
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
            } catch (RuntimeException denied) {
                return "REJECTED";
            }
            transition(run, "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
            gate.assertReady();
            return "ACKNOWLEDGED";
        }
        if ("AFTER_COMMIT".equals(type)) {
            if (!"COMMITTING".equals(status) || !writesPossible) throw invalid();
            if (fileOutputSnapshot != null) {
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
                // Publication is not success until the server has verified and durably confirmed the bytes.
                confirmedArtifact = artifacts.confirm(fileOutputSnapshot, runId, generation, snapshotHash, frame.get("artifact"));
                run = current();
                if (!"COMMITTING".equals(run.get("status"))) throw invalid();
                gate.assertReady();
            }
            transition(run, "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
            return "ACKNOWLEDGED";
        }
        if ("AFTER_ROLLBACK".equals(type)) {
            if (!PRE_COMMIT.contains(status) || !writesPossible) throw invalid();
            try {
                transition(run, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED",
                        EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
            } catch (EtlFlowException conflict) {
                if (!"ETL_STATE_CONFLICT".equals(conflict.getCode()) || !"RUNNING".equals(status)) throw conflict;
                // Cancellation may win after the status read. Reuse this rollback proof once,
                // only for the same fenced execution; no worker operation is retried.
                Map<String, Object> cancelled = current();
                if (!"CANCEL_REQUESTED".equals(cancelled.get("status"))) throw conflict;
                transition(cancelled, "CANCELLED", EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
            }
            return "ACKNOWLEDGED";
        }
        if ("OUTCOME_UNKNOWN".equals(type)) {
            if (!TERMINAL.contains(status)) transition(run, "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
            return "ACKNOWLEDGED";
        }
        if (!"RESULT".equals(type)) throw invalid();
        EtlWorkerProtocol.validateResult(frame);
        String target = frame.path("targetState").textValue();
        if ("COMMITTED".equals(target)) {
            if (!"SUCCEEDED".equals(status)) throw invalid();
            if (fileOutputSnapshot != null && (confirmedArtifact == null
                    || frame.get("batchedRows").longValue() != confirmedArtifact.path("rowCount").longValue())) {
                throw invalid();
            }
        } else if ("UNKNOWN".equals(target)) {
            if (!TERMINAL.contains(status)) transition(run, "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
        } else if (PRE_COMMIT.contains(status)) {
            EtlFlowStore.OutcomeEvidence evidence = "NOT_STARTED".equals(target)
                    ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED
                    : EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED;
            transition(run, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED", evidence);
        } else if (!"FAILED".equals(status) && !"CANCELLED".equals(status)) {
            throw invalid();
        }
        return "ACKNOWLEDGED";
    }

    void interrupted() {
        if (completed) return;
        Map<String, Object> run = current();
        String status = (String) run.get("status");
        if (TERMINAL.contains(status)) return;
        if (!writesPossible && PRE_COMMIT.contains(status)) {
            transition(run, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED",
                    EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        } else {
            transition(run, "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
        }
    }

    private Map<String, Object> current() {
        Map<String, Object> run = store.getRun(runId);
        Object foundGeneration = run.get("executionGeneration");
        if (!Objects.equals(runId, run.get("id")) || !(foundGeneration instanceof Number)
                || ((Number) foundGeneration).longValue() != generation
                || !Objects.equals(snapshotHash, run.get("snapshotHash"))) {
            throw new EtlFlowException("ETL_EXECUTION_LEASE_LOST", 409);
        }
        return run;
    }

    private void transition(Map<String, Object> run, String next, EtlFlowStore.OutcomeEvidence evidence) {
        store.transitionRun(runId, generation, (String) run.get("status"), next, evidence);
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
