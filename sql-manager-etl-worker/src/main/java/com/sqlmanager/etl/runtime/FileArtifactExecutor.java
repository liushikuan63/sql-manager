package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.JsonRecordCodec;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Single-attempt file publisher with explicit commit-intent and ambiguous-outcome handling. */
final class FileArtifactExecutor {
    private final CsvRecordCodec codec;
    private final LongClock clock;
    private final OutputFactory outputs;
    private final SourceFactory sources;

    FileArtifactExecutor() { this(new CsvRecordCodec(), System::nanoTime); }
    FileArtifactExecutor(CsvRecordCodec codec, LongClock clock) {
        this(codec, clock, FileArtifactExecutor::createOutput, FileOutputSnapshotPlan::source);
    }
    FileArtifactExecutor(CsvRecordCodec codec, LongClock clock, OutputFactory outputs, SourceFactory sources) {
        this.codec = java.util.Objects.requireNonNull(codec);
        this.clock = java.util.Objects.requireNonNull(clock);
        this.outputs = java.util.Objects.requireNonNull(outputs);
        this.sources = java.util.Objects.requireNonNull(sources);
    }

    ExecutionResult execute(FileOutputSnapshotPlan plan, String inputRoot, String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos) {
        return execute(plan, inputRoot, null, outputRoot, artifactId, hooks, pipeHooks, startedNanos);
    }

    ExecutionResult execute(FileOutputSnapshotPlan plan, String inputRoot, String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos, NodeMetrics nodes) {
        return execute(plan, inputRoot, null, outputRoot, artifactId, hooks, pipeHooks, startedNanos, nodes);
    }

    ExecutionResult execute(FileOutputSnapshotPlan plan, String inputRoot, HttpEndpointPolicy policy,
                            String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos) {
        return execute(plan, inputRoot, policy, outputRoot, artifactId, hooks, pipeHooks, startedNanos, null);
    }

    ExecutionResult execute(FileOutputSnapshotPlan plan, String inputRoot, HttpEndpointPolicy policy,
                            String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos, NodeMetrics nodes) {
        return execute(plan, inputRoot, policy, java.util.Map.of(), outputRoot, artifactId, hooks, pipeHooks, startedNanos, nodes);
    }

    ExecutionResult execute(FileOutputSnapshotPlan plan, String inputRoot, HttpEndpointPolicy policy,
                            java.util.Map<String, String> secrets, String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos, NodeMetrics nodes) {
        if (plan == null || (plan.isHttpSource() ? inputRoot != null || policy == null : inputRoot == null || policy != null)
                || outputRoot == null || artifactId == null || hooks == null || pipeHooks == null) {
            return failed(FailureCode.INVALID_CONNECTION, ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, startedNanos);
        }
        FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics(nodes);
        RecordSource prepared = (secrets != null && !secrets.isEmpty())
                ? plan.source(inputRoot, policy, secrets, hooks, startedNanos, metrics, nodes) : null;
        return execute(OutputSpec.from(plan), prepared == null ? plan : null, prepared, metrics,
                inputRoot, policy, outputRoot, artifactId,
                hooks, pipeHooks, startedNanos);
    }

    ExecutionResult execute(JdbcFileOutputSnapshotPlan plan, RecordSource source, FileOutputSnapshotPlan.Metrics metrics,
                            String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos) {
        if (plan == null || source == null || metrics == null || outputRoot == null || artifactId == null
                || hooks == null || pipeHooks == null) {
            closeSource(source);
            return failed(FailureCode.INVALID_CONNECTION, ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, startedNanos);
        }
        return execute(OutputSpec.from(plan), null, source, metrics, null, null, outputRoot, artifactId,
                hooks, pipeHooks, startedNanos);
    }

    ExecutionResult execute(OutputSpec spec, RecordSource source, String outputRoot, String artifactId,
                            ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos, NodeMetrics nodes) {
        if (spec == null || source == null || outputRoot == null || artifactId == null || hooks == null || pipeHooks == null) {
            closeSource(source);
            return failed(FailureCode.INVALID_CONNECTION, ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, startedNanos);
        }
        FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics(nodes);
        RecordSource counted = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                source.read(row -> {
                    metrics.readRows = Math.addExact(metrics.readRows, 1);
                    RecordSnapshotSupport.checkRow(spec.outputSchema, spec.outputFields, row, "FILE_FIELD_LIMIT");
                    long bytes = TransformChain.check(spec.outputSchema, spec.outputFields, row, spec.maxValueBytes);
                    metrics.valueBytes = Math.addExact(metrics.valueBytes, bytes);
                    consumer.accept(row);
                    metrics.outputRows = Math.addExact(metrics.outputRows, 1);
                });
            }
            @Override public void close() throws Exception { source.close(); }
        };
        return execute(spec, null, counted, metrics, null, null, outputRoot, artifactId, hooks, pipeHooks, startedNanos);
    }

    private ExecutionResult execute(OutputSpec plan, FileOutputSnapshotPlan fileSourcePlan, RecordSource preparedSource,
                                    FileOutputSnapshotPlan.Metrics metrics, String inputRoot, HttpEndpointPolicy policy,
                                    String outputRoot, String artifactId,
                                    ExecutionHooks hooks, PipeExecutionHooks pipeHooks, long startedNanos) {
        ArtifactOutput output = null;
        RecordSource source = preparedSource;
        boolean commitBoundary = false;
        boolean publishAttempted = false;
        boolean sinkStage = true;
        NodeMetrics nodes = metrics.nodes;
        if (nodes != null) nodes.register(plan.nodeId, "FILE_SINK");
        try {
            output = outputs.create(Path.of(outputRoot), plan.outputStorageIdentity, artifactId, plan.maxBytes, plan.outputFormat);
            RowWriter writer = beginWrite(plan, output.outputStream());
            sinkStage = false;
            if (source == null) source = sources.create(fileSourcePlan, inputRoot, policy, hooks, startedNanos, metrics);
            RecordSource ownedSource = source;
            source = null;
            try (RecordSource owned = ownedSource) {
                owned.read(row -> {
                    if (nodes != null) nodes.input(plan.nodeId, 1);
                    try {
                        writer.write(row);
                        if (nodes != null) nodes.complete(plan.nodeId, NodeMetrics.Outcome.OUTPUT, 1, null);
                    } catch (Exception failure) {
                        if (nodes != null) nodes.failure(plan.nodeId, true, observationCode(failure));
                        throw failure;
                    }
                });
            }
            sinkStage = true;
            long rows = writer.finish();
            if (rows != metrics.outputRows || rows > plan.maxRows || metrics.readRows > plan.maxRows) {
                throw new Failure(FailureCode.ROW_LIMIT_EXCEEDED);
            }
            checkBudget(plan, startedNanos);
            TrustedFileOutput.Metadata published = output.finish();
            if (published.sizeBytes() > plan.maxBytes) throw new Failure(FailureCode.VALUE_LIMIT_EXCEEDED);
            checkBudget(plan, startedNanos);
            sinkStage = false; // Encoding is observed; the following handshake governs publication.
            ExecutionHooks.CommitDecision decision;
            try {
                commitBoundary = true;
                decision = hooks.beforeCommit();
            } catch (Exception uncertain) {
                safeUnknown(hooks);
                return failed(FailureCode.COMMIT_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN,
                        metrics.readRows, rows, metrics.valueBytes, startedNanos);
            }
            if (decision == ExecutionHooks.CommitDecision.REJECTED) {
                commitBoundary = false;
                return rollback(output, hooks, metrics, startedNanos, FailureCode.COMMIT_REJECTED);
            }
            if (decision != ExecutionHooks.CommitDecision.ACKNOWLEDGED) {
                safeUnknown(hooks);
                return failed(FailureCode.COMMIT_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN,
                        metrics.readRows, rows, metrics.valueBytes, startedNanos);
            }
            checkBudget(plan, startedNanos);
            try {
                hooks.checkMayWrite();
                checkBudget(plan, startedNanos);
                publishAttempted = true;
                output.publish();
            } catch (Failure expected) {
                throw expected;
            } catch (ExecutionHooks.Halt halted) {
                throw halted;
            } catch (Exception uncertain) {
                safeUnknown(hooks);
                return failed(FailureCode.COMMIT_FAILED, ExecutionResult.TargetState.UNKNOWN,
                        metrics.readRows, rows, metrics.valueBytes, startedNanos);
            }
            ObjectNode artifact = WorkerJson.JSON.createObjectNode().put("artifactId", artifactId)
                    .put("nodeId", plan.nodeId).put("format", plan.outputFormat.name()).put("sizeBytes", published.sizeBytes())
                    .put("sha256", published.sha256()).put("rowCount", rows);
            try {
                pipeHooks.fileOutputCommitted(artifact);
            } catch (Exception uncertain) {
                safeUnknown(hooks);
                return failed(FailureCode.COMMIT_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN,
                        metrics.readRows, rows, metrics.valueBytes, startedNanos);
            }
            return new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                    ExecutionResult.TargetState.COMMITTED, metrics.readRows, rows, metrics.valueBytes, elapsed(startedNanos));
        } catch (Exception failure) {
            if (sinkStage && nodes != null) nodes.failure(plan.nodeId, true, observationCode(failure));
            closeSource(source);
            source = null;
            if (commitBoundary || publishAttempted || output != null && output.publishAttempted()
                    || failure instanceof TrustedFileOutput.CreationFailure creation && creation.cleanupUncertain()) {
                safeUnknown(hooks);
                FailureCode code = failure instanceof Failure expected ? expected.code
                        : failure instanceof ExecutionHooks.Halt halt ? halt.code()
                        : failure instanceof TrustedFileOutput.CreationFailure ? FailureCode.READ_FAILED : FailureCode.COMMIT_FAILED;
                return failed(code, ExecutionResult.TargetState.UNKNOWN, metrics.readRows, metrics.outputRows,
                        metrics.valueBytes, startedNanos);
            }
            FailureCode code = failure instanceof Failure expected ? expected.code
                    : failure instanceof ExecutionHooks.Halt halt ? halt.code()
                    : failure instanceof java.sql.SQLTimeoutException ? FailureCode.TIMEOUT
                    : failure instanceof IllegalArgumentException ? FailureCode.INVALID_VALUE : FailureCode.READ_FAILED;
            return rollback(output, hooks, metrics, startedNanos, code);
        } finally {
            closeSource(source);
            if (output != null && !output.publishAttempted()) output.discardUnpublished();
        }
    }

    private ExecutionResult rollback(ArtifactOutput output, ExecutionHooks hooks,
                                     FileOutputSnapshotPlan.Metrics metrics, long started, FailureCode code) {
        if (output != null && !output.discardUnpublished()) {
            safeUnknown(hooks);
            return failed(code, ExecutionResult.TargetState.UNKNOWN, metrics.readRows, metrics.outputRows,
                    metrics.valueBytes, started);
        }
        try {
            hooks.afterRollback();
        } catch (Exception uncertain) {
            safeUnknown(hooks);
            return failed(FailureCode.ROLLBACK_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN,
                    metrics.readRows, metrics.outputRows, metrics.valueBytes, started);
        }
        return failed(code, ExecutionResult.TargetState.ROLLED_BACK, metrics.readRows, metrics.outputRows,
                metrics.valueBytes, started);
    }

    private static void safeUnknown(ExecutionHooks hooks) {
        try { hooks.outcomeUnknown(); } catch (Exception ignored) { /* Durable parent fencing remains authoritative. */ }
    }

    private static FailureCode observationCode(Exception failure) {
        return failure instanceof Failure expected ? expected.code
                : failure instanceof ExecutionHooks.Halt halt ? halt.code()
                : failure instanceof java.sql.SQLTimeoutException ? FailureCode.TIMEOUT : FailureCode.WRITE_FAILED;
    }

    private ExecutionResult failed(FailureCode code, ExecutionResult.TargetState target, long read, long written,
                                   long valueBytes, long started) {
        return new ExecutionResult(target == ExecutionResult.TargetState.UNKNOWN
                ? ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN : ExecutionResult.Status.FAILED,
                code == FailureCode.NONE ? FailureCode.INTERNAL_ERROR : code, target,
                Math.max(0, read), Math.max(0, written), Math.max(0, valueBytes), elapsed(started));
    }

    private void checkBudget(OutputSpec plan, long started) throws Failure {
        if (Thread.currentThread().isInterrupted()) throw new Failure(FailureCode.CANCELLED);
        if (clock.nanoTime() - started >= plan.timeoutSeconds * 1_000_000_000L) throw new Failure(FailureCode.TIMEOUT);
    }

    private long elapsed(long started) { return Math.max(0, (clock.nanoTime() - started) / 1_000_000L); }

    RowWriter beginWrite(OutputSpec plan, java.io.OutputStream output) throws IOException {
        RecordFileLimits limits = new RecordFileLimits(plan.maxBytes, plan.maxRows, plan.maxValueBytes,
                RecordFileLimits.MAX_RECORD_BYTES);
        return switch (plan.outputFormat) {
            case CSV -> {
                CsvRecordCodec.Writer writer = codec.beginWrite(output, plan.outputSchema, limits);
                yield new RowWriter() {
                    public void write(TypedRecord record) throws IOException { writer.write(record); }
                    public long finish() { return writer.finish(); }
                };
            }
            case JSON_ARRAY, NDJSON -> {
                JsonRecordCodec json = new JsonRecordCodec();
                JsonRecordCodec.Writer writer = plan.outputFormat == FileOutputFormat.NDJSON
                        ? json.beginWriteLines(output, plan.outputSchema, limits)
                        : json.beginWrite(output, plan.outputSchema, limits);
                yield new RowWriter() {
                    public void write(TypedRecord record) throws IOException { writer.write(record); }
                    public long finish() throws IOException { return writer.finish(); }
                };
            }
            case XLSX -> {
                java.util.List<String> headers = new java.util.ArrayList<>(plan.outputSchema.size());
                for (int i = 0; i < plan.outputSchema.size(); i++) {
                    headers.add(plan.outputSchema.field(i).name());
                }
                java.util.List<java.util.List<Object>> buffered = new java.util.ArrayList<>();
                long[] rows = {0L};
                yield new RowWriter() {
                    public void write(TypedRecord record) throws IOException {
                        if (++rows[0] > plan.maxRows) {
                            throw new IOException("ROW_LIMIT_EXCEEDED");
                        }
                        java.util.List<Object> rowValues = new java.util.ArrayList<>(plan.outputSchema.size());
                        for (int i = 0; i < plan.outputSchema.size(); i++) {
                            Object val = record.get(i);
                            if (val == null) {
                                rowValues.add(null);
                            } else if (val instanceof Number || val instanceof Boolean) {
                                rowValues.add(val);
                            } else {
                                rowValues.add(com.sqlmanager.etl.connector.file.TextValueCodec.format(
                                        plan.outputSchema.field(i), val));
                            }
                        }
                        buffered.add(rowValues);
                    }
                    public long finish() throws IOException {
                        java.io.OutputStream nonClosing = new java.io.FilterOutputStream(output) {
                            @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
                            @Override public void close() throws IOException { out.flush(); }
                        };
                        com.sqlmanager.etl.connector.file.ExcelXlsxCodec.writeRows(nonClosing, headers, buffered);
                        return rows[0];
                    }
                };
            }
        };
    }

    interface RowWriter {
        void write(TypedRecord record) throws IOException;
        long finish() throws IOException;
    }

    static ArtifactOutput createOutput(Path root, String storageIdentity, String artifactId, long maxBytes,
                                               FileOutputFormat format) throws IOException {
        TrustedFileOutput output = TrustedFileOutput.create(root, storageIdentity, artifactId, maxBytes, format);
        return new ArtifactOutput() {
            public java.io.OutputStream outputStream() { return output.outputStream(); }
            public TrustedFileOutput.Metadata finish() throws IOException { return output.finish(); }
            public void publish() throws IOException { output.publish(); }
            public boolean discardUnpublished() { return output.discardUnpublished(); }
            public boolean publishAttempted() { return output.publishAttempted(); }
        };
    }

    private static void closeSource(RecordSource source) {
        if (source == null) return;
        try { source.close(); } catch (Exception ignored) { /* Unpublished output cleanup remains authoritative. */ }
    }

    record OutputSpec(RecordSchema outputSchema, List<FieldSpec> outputFields, long maxRows,
                              int timeoutSeconds, int maxValueBytes, long maxBytes, String nodeId,
                              String outputStorageIdentity, FileOutputFormat outputFormat) {
        static OutputSpec from(FileOutputSnapshotPlan plan) {
            return new OutputSpec(plan.outputSchema, plan.outputFields, plan.maxRows, plan.timeoutSeconds,
                    plan.maxValueBytes, plan.maxBytes, plan.nodeId, plan.outputStorageIdentity, plan.outputFormat);
        }

        static OutputSpec from(JdbcFileOutputSnapshotPlan plan) {
            return new OutputSpec(plan.outputSchema, plan.outputFields, plan.maxRows, plan.timeoutSeconds,
                    plan.maxValueBytes, plan.maxBytes, plan.nodeId, plan.outputStorageIdentity, plan.outputFormat);
        }
    }

    // Package-private seams exercise boundary ordering without relaxing the production POSIX checks.
    interface ArtifactOutput {
        java.io.OutputStream outputStream();
        TrustedFileOutput.Metadata finish() throws IOException;
        void publish() throws IOException;
        boolean discardUnpublished();
        boolean publishAttempted();
    }
    @FunctionalInterface interface OutputFactory {
        ArtifactOutput create(Path root, String storageIdentity, String artifactId, long maxBytes,
                              FileOutputFormat format) throws IOException;
    }
    @FunctionalInterface interface SourceFactory {
        RecordSource create(FileOutputSnapshotPlan plan, String root, HttpEndpointPolicy policy, ExecutionHooks hooks, long started,
                            FileOutputSnapshotPlan.Metrics metrics) throws Exception;
    }
    @FunctionalInterface interface LongClock { long nanoTime(); }
    private static final class Failure extends Exception {
        final FailureCode code;
        Failure(FailureCode code) { this.code = code; }
    }
}
