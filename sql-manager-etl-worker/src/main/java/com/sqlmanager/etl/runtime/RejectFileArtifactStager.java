package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Stages the two files for one frozen FILE -> ASSERT(REJECT) -> NDJSON run. A successful stage
 * owns two sealed, unpublished files; it is not a permit, parent confirmation or primary outcome.
 * The caller must keep the root reservation until both independent outcomes have been recorded.
 */
final class RejectFileArtifactStager {
    private final FileArtifactExecutor.OutputFactory outputs;
    private final RejectFactory rejects;
    private final SourceFactory sources;
    private final WriterFactory writers;
    private final FileArtifactExecutor.LongClock clock;

    RejectFileArtifactStager() {
        this(FileArtifactExecutor::createOutput, RejectArtifactWriter::open,
                RejectFileOutputSnapshotPlan::rawSource, new FileArtifactExecutor()::beginWrite, System::nanoTime);
    }

    RejectFileArtifactStager(FileArtifactExecutor.OutputFactory outputs, RejectFactory rejects,
                            SourceFactory sources, WriterFactory writers, FileArtifactExecutor.LongClock clock) {
        this.outputs = java.util.Objects.requireNonNull(outputs);
        this.rejects = java.util.Objects.requireNonNull(rejects);
        this.sources = java.util.Objects.requireNonNull(sources);
        this.writers = java.util.Objects.requireNonNull(writers);
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    Prepared stage(RejectFileOutputSnapshotPlan plan, String runId, long generation, String snapshotHash,
                   String inputRoot, String outputRoot, ExecutionHooks hooks, long startedNanos, NodeMetrics nodes)
            throws IOException {
        if (plan == null || hooks == null) throw new IllegalArgumentException("QUALITY_REJECT_STAGE_ARGUMENT");
        // All identities and roots are rechecked before factories can create a directory or file.
        RejectArtifactPlan rejectPlan = plan.derive(runId, generation, snapshotHash);
        plan.fileRoot(inputRoot);
        plan.outputRoot(outputRoot);
        FileArtifactExecutor.OutputSpec outputPlan = plan.output();
        FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics(nodes);
        if (nodes != null) nodes.register(outputPlan.nodeId(), "FILE_SINK");
        FileArtifactExecutor.ArtifactOutput primary = null;
        RejectArtifactWriter rejected = null;
        RecordSource raw = null;
        boolean creatingReject = false;
        boolean sinkStage = false;
        try {
            checkpoint(hooks, outputPlan, startedNanos);
            String mainId = rejectPlan.identity().get("mainArtifactId").textValue();
            sinkStage = true;
            primary = outputs.create(Path.of(outputRoot), outputPlan.outputStorageIdentity(), mainId,
                    outputPlan.maxBytes(), outputPlan.outputFormat());
            FileArtifactExecutor.RowWriter writer = writers.begin(outputPlan, primary.outputStream());
            sinkStage = false;
            creatingReject = true;
            rejected = rejects.open(rejectPlan, Path.of(outputRoot), () -> checkpoint(hooks, outputPlan, startedNanos));
            creatingReject = false;
            raw = sources.create(plan, inputRoot, hooks, startedNanos, metrics);
            RecordSource ownedRaw = raw;
            raw = null; // RejectArtifactStager owns read and close, including its preflight failures.
            RejectArtifactStager.Completion completion = RejectArtifactStager.stage(ownedRaw, plan.transform(), nodes,
                    rejected, row -> {
                        if (nodes != null) nodes.input(outputPlan.nodeId(), 1);
                        try {
                            RecordSnapshotSupport.checkRow(outputPlan.outputSchema(), outputPlan.outputFields(), row, "FILE_FIELD_LIMIT");
                            long bytes = TransformChain.check(outputPlan.outputSchema(), outputPlan.outputFields(), row,
                                    outputPlan.maxValueBytes());
                            metrics.valueBytes = Math.addExact(metrics.valueBytes, bytes);
                            writer.write(row);
                            metrics.outputRows = Math.addExact(metrics.outputRows, 1);
                            if (nodes != null) nodes.complete(outputPlan.nodeId(), NodeMetrics.Outcome.OUTPUT, 1, null);
                        } catch (Exception failure) {
                            if (nodes != null) nodes.failure(outputPlan.nodeId(), true, code(failure));
                            throw failure;
                        }
                    }, hooks, startedNanos, outputPlan.timeoutSeconds());

            // SEALED above proves a complete rejection set, not a finished main file. Even a
            // complete threshold failure must pass both main finish gates before any role permit.
            sinkStage = true;
            long rows = writer.finish();
            if (rows != metrics.outputRows || rows > outputPlan.maxRows() || metrics.readRows > outputPlan.maxRows()) {
                throw new IOException("QUALITY_REJECT_PRIMARY_ROWS_INVALID");
            }
            checkpoint(hooks, outputPlan, startedNanos);
            TrustedFileOutput.Metadata metadata = primary.finish();
            if (metadata == null || metadata.sizeBytes() < 0 || metadata.sizeBytes() > outputPlan.maxBytes()
                    || !RejectArtifactPlan.hash(metadata.sha256())
                    || rows == 0 && (metadata.sizeBytes() != 0 || !WorkerJson.hash("").equals(metadata.sha256()))) {
                throw new IOException("QUALITY_REJECT_PRIMARY_METADATA_INVALID");
            }
            sinkStage = false;
            checkpoint(hooks, outputPlan, startedNanos);
            ObjectNode descriptor = WorkerJson.JSON.createObjectNode().put("artifactId", mainId)
                    .put("nodeId", outputPlan.nodeId()).put("format", outputPlan.outputFormat().name())
                    .put("sizeBytes", metadata.sizeBytes()).put("sha256", metadata.sha256()).put("rowCount", rows);
            return new Prepared(rejectPlan, primary, rejected, descriptor, completion, metrics);
        } catch (Exception | Error failure) {
            if (sinkStage && nodes != null) nodes.failure(outputPlan.nodeId(), true, code(failure));
            if (raw != null) {
                try { raw.close(); }
                catch (Throwable ignored) { /* Staging already failed; no completion is inferred. */ }
            }
            boolean creationUncertain = failure instanceof TrustedFileOutput.CreationFailure creation && creation.cleanupUncertain();
            Cleanup cleanup = discard(rejectPlan, primary, rejected,
                    primary == null && !creatingReject && creationUncertain,
                    rejected == null && creatingReject && creationUncertain);
            throw new StageFailure(code(failure), cleanup, metrics.readRows, metrics.outputRows, metrics.valueBytes);
        }
    }

    private void checkpoint(ExecutionHooks hooks, FileArtifactExecutor.OutputSpec plan, long started) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        if (clock.nanoTime() - started >= plan.timeoutSeconds() * 1_000_000_000L) throw new java.sql.SQLTimeoutException("TIMEOUT");
        hooks.checkMayWrite();
        // A blocked admission check must not extend the frozen deadline.
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        if (clock.nanoTime() - started >= plan.timeoutSeconds() * 1_000_000_000L) throw new java.sql.SQLTimeoutException("TIMEOUT");
    }

    private static Cleanup discard(RejectArtifactPlan plan, FileArtifactExecutor.ArtifactOutput main,
                                   RejectArtifactWriter reject, boolean mainCreationUnknown, boolean rejectCreationUnknown)
            throws IOException {
        boolean mainAbsent = main == null && !mainCreationUnknown;
        if (main != null) {
            try { mainAbsent = !main.publishAttempted() && main.discardUnpublished(); }
            catch (RuntimeException | LinkageError ignored) { mainAbsent = false; }
        }
        RejectArtifactObservation observation;
        if (reject == null) {
            ObjectNode value = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1)
                    .put("status", rejectCreationUnknown ? "UNKNOWN" : "NOT_PUBLISHED").putNull("artifact");
            observation = RejectArtifactObservation.parse(plan, value);
        } else {
            try { reject.close(); }
            catch (IOException | RuntimeException | LinkageError ignored) { /* Its state retains the cleanup evidence. */ }
            observation = RejectArtifactObservation.fromLocal(plan, reject.observation());
        }
        return new Cleanup(mainAbsent, observation);
    }

    private static FailureCode code(Throwable failure) {
        return failure instanceof ExecutionHooks.Halt halt ? halt.code()
                : failure instanceof java.sql.SQLTimeoutException ? FailureCode.TIMEOUT : FailureCode.WRITE_FAILED;
    }

    /** One owner and one attempt per publication; permits and durable confirmation belong to the executor. */
    static final class Prepared implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private final RejectArtifactPlan plan;
        private final FileArtifactExecutor.ArtifactOutput main;
        private final RejectArtifactWriter reject;
        private final ObjectNode mainDescriptor;
        private final RejectArtifactStager.Completion completion;
        private final FileOutputSnapshotPlan.Metrics metrics;
        private Cleanup cleanup;
        private boolean rejectPublishAttempted, mainPublishAttempted;

        private Prepared(RejectArtifactPlan plan, FileArtifactExecutor.ArtifactOutput main, RejectArtifactWriter reject,
                         ObjectNode descriptor, RejectArtifactStager.Completion completion, FileOutputSnapshotPlan.Metrics metrics) {
            this.plan = plan; this.main = main; this.reject = reject; this.mainDescriptor = descriptor.deepCopy();
            this.completion = completion; this.metrics = metrics;
        }

        ObjectNode mainDescriptor() { return mainDescriptor.deepCopy(); }
        RejectArtifactWriter.Descriptor rejectDescriptor() { return reject.observation().descriptor(); }
        RejectArtifactStager.Completion completion() { return completion; }
        long readRows() { return metrics.readRows; }
        long outputRows() { return metrics.outputRows; }
        long valueBytes() { return metrics.valueBytes; }

        void publishReject() throws Exception {
            requireOpen();
            if (rejectPublishAttempted) throw new IOException("QUALITY_REJECT_STAGE_STATE");
            rejectPublishAttempted = true;
            reject.publish();
        }

        void publishMain() throws IOException {
            requireOpen();
            if (mainPublishAttempted || !rejectPublishAttempted
                    || reject.observation().state() != RejectArtifactWriter.State.PUBLISHED_LOCAL
                    || completion != RejectArtifactStager.Completion.PASSED) throw new IOException("QUALITY_REJECT_STAGE_STATE");
            mainPublishAttempted = true;
            main.publish();
        }

        boolean mainPublishAttempted() { return mainPublishAttempted || main.publishAttempted(); }
        RejectArtifactObservation rejectObservation() throws IOException {
            return RejectArtifactObservation.fromLocal(plan, reject.observation());
        }

        private void requireOpen() throws IOException {
            if (Thread.currentThread() != owner || cleanup != null) throw new IOException("QUALITY_REJECT_STAGE_STATE");
        }

        Cleanup discard() throws IOException {
            if (Thread.currentThread() != owner) throw new IOException("QUALITY_REJECT_STAGE_STATE");
            if (cleanup == null) cleanup = RejectFileArtifactStager.discard(plan, main, reject, false, false);
            return cleanup;
        }

        @Override public void close() throws IOException {
            Cleanup result = discard();
            if (!result.mainAbsent() || result.reject().status() != RejectArtifactObservation.Status.NOT_PUBLISHED) {
                throw new IOException("QUALITY_REJECT_STAGE_CLEANUP_UNKNOWN");
            }
        }
    }

    record Cleanup(boolean mainAbsent, RejectArtifactObservation reject) { }

    static final class StageFailure extends IOException {
        private final FailureCode code;
        private final Cleanup cleanup;
        private final long readRows, outputRows, valueBytes;
        StageFailure(FailureCode code, Cleanup cleanup, long readRows, long outputRows, long valueBytes) {
            super("QUALITY_REJECT_STAGE_FAILED");
            this.code = code; this.cleanup = cleanup;
            this.readRows = readRows; this.outputRows = outputRows; this.valueBytes = valueBytes;
        }
        FailureCode code() { return code; }
        Cleanup cleanup() { return cleanup; }
        long readRows() { return readRows; }
        long outputRows() { return outputRows; }
        long valueBytes() { return valueBytes; }
    }

    @FunctionalInterface interface RejectFactory {
        RejectArtifactWriter open(RejectArtifactPlan plan, Path root, RejectArtifactWriter.Checkpoint checkpoint) throws Exception;
    }
    @FunctionalInterface interface SourceFactory {
        RecordSource create(RejectFileOutputSnapshotPlan plan, String root, ExecutionHooks hooks, long started,
                            FileOutputSnapshotPlan.Metrics metrics) throws Exception;
    }
    @FunctionalInterface interface WriterFactory {
        FileArtifactExecutor.RowWriter begin(FileArtifactExecutor.OutputSpec plan, java.io.OutputStream output) throws IOException;
    }
}
