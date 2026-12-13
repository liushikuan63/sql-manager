package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static com.sqlmanager.etl.runtime.FileOutputTestSupport.startFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.ack;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.frames;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.lines;
import static org.junit.jupiter.api.Assertions.*;

/** In-memory control-flow tests; these do not assert native POSIX publication worked. */
class FileArtifactExecutorBoundaryTest {
    @Test void writtenFileRowsRemainObservationsWhenLaterSourceFailurePreventsPublication() throws Exception {
        Fixture f = new Fixture(true);
        f.records = java.util.List.of(new com.sqlmanager.etl.core.TypedRecord(f.start.fileOutputPlan.outputSchema,
                java.util.List.of(2L, new java.math.BigDecimal("1.2300"))));
        f.failSource = true;
        NodeMetrics metrics = new NodeMetrics();
        ExecutionResult result = f.execute(metrics);
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertFalse(f.output.attempted); assertEquals(0, frames(f.wire).size());
        var sink = metrics.snapshots().stream().filter(n -> n.kind().equals("FILE_SINK")).findFirst().orElseThrow();
        assertEquals(1, sink.input()); assertEquals(1, sink.output()); assertEquals(0, sink.rejected());
        assertTrue(metrics.events().isEmpty(), "source failure must not be attributed to the file sink");
    }
    enum Stage { FINISH, COMMIT_ACK, MAY_WRITE }

    @ParameterizedTest @EnumSource(Stage.class)
    void exactDeadlineAfterBlockingBoundaryNeverStartsPublication(Stage stage) throws Exception {
        Fixture f = new Fixture();
        f.at(stage, () -> f.now = f.deadline());
        ExecutionResult result = f.execute();

        assertEquals(FailureCode.TIMEOUT, result.code());
        assertFalse(f.output.attempted);
        assertEquals(0, frames(f.wire).size(), "AFTER_COMMIT must not be sent");
        assertEquals(1, f.sourceCloses);
        assertTrue(f.output.discards > 0);
        if (stage == Stage.FINISH) {
            assertEquals(ExecutionResult.Status.FAILED, result.status());
            assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
            assertEquals(0, f.hooks.commits);
            assertEquals(1, f.hooks.rollbacks);
            assertEquals(0, f.hooks.unknowns);
        } else {
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, result.status());
            assertEquals(ExecutionResult.TargetState.UNKNOWN, result.targetState());
            assertEquals(1, f.hooks.commits);
            assertEquals(0, f.hooks.rollbacks);
            assertEquals(1, f.hooks.unknowns);
            assertEquals(stage == Stage.COMMIT_ACK ? 0 : 1, f.hooks.permits);
        }
    }

    @ParameterizedTest @EnumSource(Stage.class)
    void oneNanosecondBeforeDeadlineStillAllowsConfirmedPublication(Stage stage) throws Exception {
        Fixture f = new Fixture();
        f.at(stage, () -> f.now = f.deadline() - 1);
        ExecutionResult result = f.execute();
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(FailureCode.NONE, result.code());
        assertTrue(f.output.attempted);
        assertEquals(0, f.output.discards, "Never discard after publication has begun");
        assertEquals("AFTER_COMMIT", frames(f.wire).getFirst().path("type").asText());
        assertEquals(0, f.hooks.unknowns);
        assertEquals(0, f.hooks.rollbacks);
    }

    @Test void confirmedPublicationIsNotDowngradedBecausePublishItselfTookTime() throws Exception {
        Fixture f = new Fixture();
        f.output.onPublish = () -> f.now = f.deadline();
        assertEquals(ExecutionResult.Status.SUCCEEDED, f.execute().status());
        assertTrue(f.output.attempted);
        assertEquals(0, f.hooks.unknowns);
    }

    @Test void explicitCommitRejectionCanStillProveRollbackAfterDeadline() throws Exception {
        Fixture f = new Fixture();
        f.hooks.decision = ExecutionHooks.CommitDecision.REJECTED;
        f.hooks.onCommit = () -> f.now = f.deadline();
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.COMMIT_REJECTED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(1, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        assertFalse(f.output.attempted);
    }

    @Test void missingCommitDecisionCannotBeTreatedAsRejectionOrTimeoutRollback() throws Exception {
        Fixture f = new Fixture();
        f.hooks.decision = null;
        f.hooks.onCommit = () -> f.now = f.deadline();
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.COMMIT_ACK_FAILED, result.code());
        assertUnknownWithoutRollback(f, result);
    }

    @Test void inMemoryCommitHookFailureRetainsUnknown() throws Exception {
        Fixture f = new Fixture();
        f.hooks.onCommit = () -> { throw new IllegalStateException("synthetic hook failure"); };
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.COMMIT_ACK_FAILED, result.code());
        assertUnknownWithoutRollback(f, result);
    }

    @Test void inMemoryPermitHookFailureRetainsUnknown() throws Exception {
        Fixture f = new Fixture();
        f.hooks.onPermit = () -> { throw new IllegalStateException("synthetic hook failure"); };
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.COMMIT_FAILED, result.code());
        assertUnknownWithoutRollback(f, result);
    }

    @ParameterizedTest
    @EnumSource(value = FailureCode.class, names = {"CANCELLED", "LEASE_LOST", "ADMISSION_DENIED"})
    void rejectedPublicationPermitKeepsTheOriginalReasonAndUnknownCommitBoundary(FailureCode code) throws Exception {
        Fixture f = new Fixture("NDJSON");
        f.hooks.haltOnPermit = code;
        ExecutionResult result = f.execute();
        assertEquals(code, result.code());
        assertUnknownWithoutRollback(f, result);
        assertEquals(1, f.hooks.commits);
        assertEquals(0, frames(f.wire).size());
    }

    @Test void uncertainCreationNeverSendsRollbackEvenWithoutAnOutputHandle() throws Exception {
        Fixture f = new Fixture();
        f.factory = (root, storage, artifact, max, format) -> { throw new TrustedFileOutput.CreationFailure(true); };
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.READ_FAILED, result.code());
        assertUnknownWithoutRollback(f, result);
        assertEquals(0, f.sourceCloses);
        assertEquals(0, f.output.discards);
    }

    @Test void effectFreeOrVerifiedRemovedCreationFailureMayAcknowledgeRollback() throws Exception {
        Fixture f = new Fixture();
        f.factory = (root, storage, artifact, max, format) -> { throw new TrustedFileOutput.CreationFailure(false); };
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(1, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        assertEquals(0, f.sourceCloses);
    }

    @Test void timeoutWithoutCompleteDiscardProofCannotAcknowledgeRollback() throws Exception {
        Fixture f = new Fixture();
        f.output.onFinish = () -> f.now = f.deadline();
        f.output.clean = false;
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.TIMEOUT, result.code());
        assertUnknownWithoutRollback(f, result);
        assertEquals(0, f.hooks.commits);
    }

    @Test void interruptionAfterCommitIntentNeverStartsPublication() throws Exception {
        Fixture f = new Fixture();
        f.hooks.onCommit = () -> Thread.currentThread().interrupt();
        try {
            ExecutionResult result = f.execute();
            assertEquals(FailureCode.CANCELLED, result.code());
            assertUnknownWithoutRollback(f, result);
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest @EnumSource(Stage.class)
    void jsonArrayUsesTheSamePublicationDeadlineAndUnknownBoundary(Stage stage) throws Exception {
        Fixture f = new Fixture(true);
        f.at(stage, () -> f.now = f.deadline());
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.TIMEOUT, result.code());
        assertEquals("[]", f.output.bytes.toString(StandardCharsets.UTF_8));
        assertFalse(f.output.attempted);
        assertEquals(0, frames(f.wire).size());
        assertEquals(stage == Stage.FINISH ? ExecutionResult.TargetState.ROLLED_BACK : ExecutionResult.TargetState.UNKNOWN,
                result.targetState());
        assertEquals(stage == Stage.FINISH ? 1 : 0, f.hooks.rollbacks);
    }

    @Test void jsonEmptyResultIsFinishedBeforeHashAndDedicatedAfterCommit() throws Exception {
        Fixture f = new Fixture(true);
        f.output.onFinish = () -> assertEquals("[]", f.output.bytes.toString(StandardCharsets.UTF_8));
        ExecutionResult result = f.execute();
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        ObjectNode artifact = (ObjectNode) frames(f.wire).getFirst().get("artifact");
        assertEquals("JSON_ARRAY", artifact.path("format").asText());
        assertEquals(2, artifact.path("sizeBytes").asLong());
        assertEquals(WorkerJson.hash("[]"), artifact.path("sha256").asText());
        assertEquals(0, artifact.path("rowCount").asLong());
        assertEquals(com.sqlmanager.etl.connector.file.FileOutputFormat.JSON_ARRAY, f.requestedFormat);
        assertTrue(f.output.attempted);
        assertEquals(0, f.output.discards);
    }

    @Test void ndjsonEmptyResultPublishesAConfirmedZeroByteArtifact() throws Exception {
        Fixture f = new Fixture("NDJSON");
        assertEquals(ExecutionResult.Status.SUCCEEDED, f.execute().status());
        ObjectNode artifact = (ObjectNode) frames(f.wire).getFirst().get("artifact");
        assertEquals("NDJSON", artifact.path("format").asText());
        assertEquals(0, artifact.path("sizeBytes").asLong());
        assertEquals(WorkerJson.hash(""), artifact.path("sha256").asText());
        assertEquals(0, artifact.path("rowCount").asLong());
        assertEquals(com.sqlmanager.etl.connector.file.FileOutputFormat.NDJSON, f.requestedFormat);
        assertTrue(f.output.attempted);
    }

    @Test void ndjsonSourceFailureDiscardsCompleteLinesWithoutPublishingThem() throws Exception {
        Fixture f = new Fixture("NDJSON");
        f.records = java.util.List.of(new com.sqlmanager.etl.core.TypedRecord(f.start.fileOutputPlan.outputSchema,
                java.util.List.of(Long.MAX_VALUE, new java.math.BigDecimal("1.2300"))));
        f.failSource = true;
        ExecutionResult result = f.execute();
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals("{\"row_id\":9223372036854775807,\"total\":1.2300}\n", f.output.bytes.toString(StandardCharsets.UTF_8));
        assertFalse(f.output.attempted);
        assertEquals(0, f.hooks.commits);
        assertEquals(1, f.hooks.rollbacks);
        assertEquals(0, frames(f.wire).size());
    }

    @Test void jsonRowsKeepDecimalBytesAndFailureNeverPublishesAPartialArray() throws Exception {
        Fixture success = new Fixture(true);
        success.records = java.util.List.of(new com.sqlmanager.etl.core.TypedRecord(success.start.fileOutputPlan.outputSchema,
                java.util.List.of(9007199254740993L, new java.math.BigDecimal("1.2300"))));
        assertEquals(ExecutionResult.Status.SUCCEEDED, success.execute().status());
        String expected = "[{\"row_id\":9007199254740993,\"total\":1.2300}]";
        assertEquals(expected, success.output.bytes.toString(StandardCharsets.UTF_8));
        assertEquals(WorkerJson.hash(expected), frames(success.wire).getFirst().path("artifact").path("sha256").asText());
        assertEquals(1, frames(success.wire).getFirst().path("artifact").path("rowCount").asLong());

        Fixture failure = new Fixture(true);
        failure.records = java.util.List.of(new com.sqlmanager.etl.core.TypedRecord(failure.start.fileOutputPlan.outputSchema,
                java.util.List.of(2L, new java.math.BigDecimal("1.2300"))));
        failure.failSource = true;
        ExecutionResult result = failure.execute();
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals("[{\"row_id\":2,\"total\":1.2300}", failure.output.bytes.toString(StandardCharsets.UTF_8));
        assertFalse(failure.output.attempted);
        assertEquals(0, failure.hooks.commits);
        assertEquals(1, failure.hooks.rollbacks);
        assertEquals(0, frames(failure.wire).size());
    }

    private static void assertUnknownWithoutRollback(Fixture f, ExecutionResult result) {
        assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, result.status());
        assertEquals(ExecutionResult.TargetState.UNKNOWN, result.targetState());
        assertEquals(0, f.hooks.rollbacks);
        assertEquals(1, f.hooks.unknowns);
        assertFalse(f.output.attempted);
    }

    private static final class Fixture {
        final ObjectNode frame;
        final WorkerStart start;
        final long started = System.nanoTime();
        long now = started;
        int sourceCloses;
        final FakeOutput output = new FakeOutput();
        final Hooks hooks = new Hooks();
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        com.sqlmanager.etl.connector.file.FileOutputFormat requestedFormat;
        java.util.List<com.sqlmanager.etl.core.TypedRecord> records = java.util.List.of();
        boolean failSource;
        FileArtifactExecutor.OutputFactory factory = (root, storage, artifact, max, format) -> {
            requestedFormat = format;
            return output;
        };

        Fixture() throws Exception { this(false); }
        Fixture(boolean json) throws Exception {
            this(json ? "JSON_ARRAY" : "CSV");
        }
        Fixture(String format) throws Exception {
            frame = "CSV".equals(format) ? startFrame() : FileOutputTestSupport.output(startFrame(), format);
            start = WorkerStart.parse(frame);
        }
        long deadline() { return started + start.fileOutputPlan.timeoutSeconds * 1_000_000_000L; }
        void at(Stage stage, Runnable action) {
            switch (stage) {
                case FINISH -> output.onFinish = action;
                case COMMIT_ACK -> hooks.onCommit = action;
                case MAY_WRITE -> hooks.onPermit = action;
            }
        }
        ExecutionResult execute() {
            return execute(null);
        }
        ExecutionResult execute(NodeMetrics nodes) {
            PipeExecutionHooks pipe = new PipeExecutionHooks(start, lines(ack(frame, 1, "ACKNOWLEDGED")), wire);
            FileArtifactExecutor executor = new FileArtifactExecutor(new CsvRecordCodec(), () -> now, factory,
                    (plan, root, policy, executionHooks, began, metrics) -> new RecordSource() {
                        public void read(RowConsumer consumer) throws Exception {
                            for (com.sqlmanager.etl.core.TypedRecord record : records) {
                                metrics.readRows++;
                                consumer.accept(record);
                                metrics.outputRows++;
                            }
                            if (failSource) throw new IOException("SYNTHETIC_SOURCE_FAILURE");
                        }
                        public void close() { sourceCloses++; }
                    });
            return executor.execute(start.fileOutputPlan, start.fileRoot, start.fileOutputRoot,
                    start.fileOutputArtifactId, hooks, pipe, started, nodes);
        }
    }

    private static final class FakeOutput implements FileArtifactExecutor.ArtifactOutput {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Runnable onFinish = () -> { };
        Runnable onPublish = () -> { };
        boolean attempted;
        boolean clean = true;
        int discards;
        public ByteArrayOutputStream outputStream() { return bytes; }
        public TrustedFileOutput.Metadata finish() {
            onFinish.run();
            return new TrustedFileOutput.Metadata(bytes.size(), WorkerJson.hash(bytes.toString(StandardCharsets.UTF_8)));
        }
        public void publish() throws IOException { attempted = true; onPublish.run(); }
        public boolean discardUnpublished() { discards++; return clean; }
        public boolean publishAttempted() { return attempted; }
    }

    private static final class Hooks implements ExecutionHooks {
        int commits;
        int permits;
        int rollbacks;
        int unknowns;
        CommitDecision decision = CommitDecision.ACKNOWLEDGED;
        Runnable onCommit = () -> { };
        Runnable onPermit = () -> { };
        FailureCode haltOnPermit;
        public void checkMayWrite() throws Halt {
            permits++;
            onPermit.run();
            if (haltOnPermit != null) throw new Halt(haltOnPermit);
        }
        public CommitDecision beforeCommit() { commits++; onCommit.run(); return decision; }
        public void afterCommit() { fail("File descriptor must go through PipeExecutionHooks"); }
        public void afterRollback() { rollbacks++; }
        public void outcomeUnknown() { unknowns++; }
    }
}
