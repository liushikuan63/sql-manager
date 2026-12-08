package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** Real selected START, PipeHooks, staging/typed codecs; only physical output I/O is injected. */
class RejectFileArtifactExecutorTest {
    @Test void mixedInputPublishesEachRoleOnceInOrderAndKeepsConfirmedThroughCleanupAndResult() throws Exception {
        Fixture f = new Fixture(null, -1L, null, 0L, 2L);
        var outcome = f.execute();
        assertEquals(ExecutionResult.Status.SUCCEEDED, outcome.primary().status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, outcome.primary().targetState());
        assertEquals(4, outcome.primary().readRows());
        assertEquals(2, outcome.primary().batchedRows());
        assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
        assertEquals(2, outcome.reject().json().at("/artifact/rowCount").longValue());
        assertEquals("{\"id\":0,\"amount\":1.2300}\n{\"id\":2,\"amount\":1.2300}\n", f.main.text());
        assertEquals(1, f.main.publishes); assertEquals(1, f.reject.publishes);
        assertEquals(0, f.main.discards); assertEquals(0, f.reject.discards);
        assertEquals(1, f.sourceReads); assertEquals(1, f.sourceCloses);
        assertEquals(List.of("REJECT_PUBLISH", "REJECT_PUBLISHED", "BEFORE_COMMIT", "AFTER_COMMIT"), f.controls());
        assertBefore(f.events, "source-close", "reject-finish");
        assertBefore(f.events, "reject-finish", "writer-finish");
        assertBefore(f.events, "main-finish", "ack-REJECT_PUBLISH");
        assertBefore(f.events, "ack-REJECT_PUBLISH", "reject-publish");
        assertBefore(f.events, "reject-publish", "ack-REJECT_PUBLISHED");
        assertBefore(f.events, "ack-REJECT_PUBLISHED", "ack-BEFORE_COMMIT");
        assertBefore(f.events, "ack-BEFORE_COMMIT", "main-publish");
        assertBefore(f.events, "main-publish", "ack-AFTER_COMMIT");
        for (ObjectNode request : f.requests()) {
            if (request.path("type").asText().startsWith("REJECT_")) {
                assertEquals(WorkerJson.canonical(outcome.reject().json().get("artifact")).toString(),
                        WorkerJson.canonical(request.get("artifact")).toString());
            }
        }
        f.hooks.result(outcome.primary(), f.nodes, outcome.reject());
        ObjectNode result = f.requests().getLast();
        assertEquals("RESULT", result.path("type").asText()); assertEquals(16, result.size());
        assertEquals("CONFIRMED", result.at("/rejectArtifact/status").asText());
        assertEquals(WorkerJson.canonical(outcome.reject().json()).toString(),
                WorkerJson.canonical(result.get("rejectArtifact")).toString());
        f.assertSequencesAndIdentity();
    }

    @Test void completeThresholdFailurePublishesFullRejectSetButNeverPrimaryCommitIntent() throws Exception {
        Fixture f = new Fixture(0L, -1L, 0L, -2L, 2L);
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.INVALID_VALUE);
        assertEquals(4, outcome.primary().readRows()); assertEquals(2, outcome.primary().batchedRows());
        assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
        assertEquals(2, outcome.reject().json().at("/artifact/rowCount").longValue());
        assertTrue(f.reject.text().contains("\"id\":-2"));
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
        assertEquals(1, f.reject.publishes); assertEquals(0, f.reject.discards);
        assertEquals(List.of("REJECT_PUBLISH", "REJECT_PUBLISHED", "AFTER_ROLLBACK"), f.controls());
    }

    @Test void emptyAndAllPassedInputsStillConfirmIndependentZeroRowRejectArtifacts() throws Exception {
        for (Long[] rows : List.of(new Long[0], new Long[]{0L, 2L})) {
            Fixture f = new Fixture(null, rows);
            var outcome = f.execute();
            assertEquals(ExecutionResult.Status.SUCCEEDED, outcome.primary().status());
            assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
            assertEquals(0, outcome.reject().json().at("/artifact/rowCount").longValue());
            assertEquals(0, outcome.reject().json().at("/artifact/sizeBytes").longValue());
            assertEquals(WorkerJson.hash(""), outcome.reject().json().at("/artifact/sha256").asText());
            assertEquals(1, f.main.publishes); assertEquals(1, f.reject.publishes);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"REJECT_PUBLISH", "REJECT_PUBLISHED"})
    void oneLostRoleAckCanStillProvePrimaryRollbackWithoutInventingRejectConfirmation(String type) throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        f.pipe.failType = type;
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.HOOK_FAILED);
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
        assertEquals(1, f.count(type));
        assertEquals(1, f.count("AFTER_ROLLBACK")); assertEquals(0, f.count("BEFORE_COMMIT"));
        if (type.equals("REJECT_PUBLISH")) {
            assertEquals(0, f.reject.publishes);
            assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
        } else {
            assertEquals(1, f.reject.publishes); assertTrue(f.reject.published);
            assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
            assertNotNull(outcome.reject().json().get("artifact"));
            assertEquals(0, f.reject.discards);
        }
        f.assertSequencesAndIdentity();
    }

    @Test void mismatchedConfirmationAckNeverBecomesConfirmedAndIsNeverRetried() throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        f.pipe.wrongIdentityType = "REJECT_PUBLISHED";
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.HOOK_FAILED);
        assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
        assertEquals(1, f.reject.publishes); assertEquals(0, f.reject.discards);
        assertEquals(1, f.count("REJECT_PUBLISHED")); assertEquals(0, f.main.publishes);
    }

    @ParameterizedTest @ValueSource(strings = {"false", "true"})
    void rejectPublishExceptionIsUnknownWithItsOwnRoleRegardlessOfPhysicalEffect(String effect) throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        f.reject.publishFault = true; f.reject.effectBeforeFailure = Boolean.parseBoolean(effect);
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.WRITE_FAILED);
        assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
        assertEquals(1, f.reject.publishes); assertEquals(0, f.reject.discards);
        assertEquals(0, f.main.publishes); assertEquals(0, f.count("REJECT_PUBLISHED"));
        assertEquals(0, f.count("BEFORE_COMMIT"));
    }

    @Test void lostBeforeCommitAckRetainsPrimaryUnknownEvenWithProvenPhysicalAbsence() throws Exception {
        Fixture f = new Fixture(null, -1L, 0L); f.pipe.failType = "BEFORE_COMMIT";
        var outcome = f.execute();
        assertUnknown(outcome, FailureCode.COMMIT_ACK_FAILED);
        assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
        assertEquals(1, f.count("BEFORE_COMMIT")); assertEquals(0, f.count("AFTER_ROLLBACK"));
        assertEquals(1, f.count("OUTCOME_UNKNOWN")); assertEquals(1, f.reject.publishes);
    }

    @Test void onlyExplicitCommitRejectionAllowsRollbackAfterSendingIntent() throws Exception {
        for (String decision : List.of("REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED")) {
            Fixture f = new Fixture(null, -1L, 0L);
            f.pipe.decisions = request -> request.path("type").asText().equals("BEFORE_COMMIT") ? decision : "ACKNOWLEDGED";
            var outcome = f.execute();
            if (decision.equals("REJECTED")) {
                assertRolledBack(outcome, FailureCode.COMMIT_REJECTED);
                assertEquals(1, f.count("AFTER_ROLLBACK"));
            } else {
                assertUnknown(outcome, FailureCode.COMMIT_ACK_FAILED);
                assertEquals(0, f.count("AFTER_ROLLBACK"));
            }
            assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
            assertEquals(0, f.main.publishes); assertEquals(1, f.count("BEFORE_COMMIT"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"publish-before-effect", "publish-after-effect", "confirm-ack"})
    void primaryPublicationAndAckFailuresNeverEraseConfirmedRejectOrRetryEitherPublisher(String fault) throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        if (fault.equals("confirm-ack")) f.pipe.failType = "AFTER_COMMIT";
        else { f.main.failPublish = true; f.main.effectBeforeFailure = fault.equals("publish-after-effect"); }
        var outcome = f.execute();
        assertUnknown(outcome, fault.equals("confirm-ack") ? FailureCode.COMMIT_ACK_FAILED : FailureCode.COMMIT_FAILED);
        assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
        assertEquals(1, f.main.publishes); assertEquals(1, f.reject.publishes);
        assertEquals(0, f.main.discards); assertEquals(0, f.reject.discards);
        assertEquals(1, f.count("REJECT_PUBLISH")); assertEquals(1, f.count("REJECT_PUBLISHED"));
        assertEquals(0, f.count("AFTER_ROLLBACK"));
        assertEquals(fault.equals("confirm-ack") ? 1 : 0, f.count("AFTER_COMMIT"));
    }

    @Test void cancellationAndDeadlineAfterRejectConfirmationKeepTruePrimaryRollbackAndConfirmedReject() throws Exception {
        for (boolean deadline : List.of(false, true)) {
            Fixture f = new Fixture(null, -1L, 0L);
            if (deadline) {
                f.pipe.afterAck = request -> {
                    if (request.path("type").asText().equals("REJECT_PUBLISHED")) {
                        f.now = f.started + f.plan.output().timeoutSeconds() * 1_000_000_000L;
                    }
                };
            } else {
                f.pipe.decisions = request -> request.path("type").asText().equals("MAY_WRITE")
                        && f.count("REJECT_PUBLISHED") > 0 ? "CANCELLED" : "ACKNOWLEDGED";
            }
            var outcome = f.execute();
            assertRolledBack(outcome, deadline ? FailureCode.TIMEOUT : FailureCode.CANCELLED);
            assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
            assertEquals(0, f.main.publishes); assertEquals(0, f.count("BEFORE_COMMIT"));
            assertEquals(1, f.reject.publishes); assertEquals(1, f.main.discards);
        }
    }

    @Test void cancellationAfterRejectPermitBeforePhysicalPublicationPersistsIndependentUnknown() throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        f.pipe.decisions = request -> request.path("type").asText().equals("MAY_WRITE")
                && f.count("REJECT_PUBLISH") > 0 ? "CANCELLED" : "ACKNOWLEDGED";
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.CANCELLED);
        assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
        assertEquals(0, f.reject.publishes); assertEquals(1, f.reject.discards);
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
        assertEquals(List.of("REJECT_PUBLISH", "AFTER_ROLLBACK"), f.controls());
        f.hooks.result(outcome.primary(), f.nodes, outcome.reject());
        ObjectNode result = f.requests().getLast();
        assertEquals("RESULT", result.path("type").asText());
        assertEquals("ROLLED_BACK", result.path("targetState").asText());
        assertEquals("UNKNOWN", result.at("/rejectArtifact/status").asText());
        f.assertSequencesAndIdentity();
    }

    @Test void permanentTransportLossCannotInventTheRollbackAckEvenThoughPrimaryWasDiscarded() throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        f.pipe.failType = "REJECT_PUBLISHED"; f.pipe.permanent = true;
        var outcome = f.execute();
        assertUnknown(outcome, FailureCode.ROLLBACK_ACK_FAILED);
        assertEquals(RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
        assertEquals(1, f.count("REJECT_PUBLISHED")); assertEquals(1, f.count("AFTER_ROLLBACK"));
        assertEquals(1, f.reject.publishes); assertEquals(0, f.reject.discards);
    }

    @Test void rollbackAckLossAfterThresholdFailurePreservesConfirmedRejectAndNeverRepeatsRollback() throws Exception {
        Fixture f = new Fixture(0L, -1L, 0L); f.pipe.failType = "AFTER_ROLLBACK";
        var outcome = f.execute();
        assertUnknown(outcome, FailureCode.ROLLBACK_ACK_FAILED);
        assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
        assertEquals(1, f.count("AFTER_ROLLBACK")); assertEquals(1, f.count("OUTCOME_UNKNOWN"));
        assertEquals(0, f.main.publishes); assertEquals(1, f.main.discards);
    }

    @ParameterizedTest @ValueSource(strings = {"source-tail", "writer-finish", "main-finish"})
    void incompleteStagingNeverRequestsPermitAndRetainsActualAttemptCounters(String fault) throws Exception {
        Fixture f = new Fixture(null, -1L, 0L); f.fault = fault;
        var outcome = f.execute();
        assertRolledBack(outcome, FailureCode.WRITE_FAILED);
        assertEquals(2, outcome.primary().readRows()); assertEquals(1, outcome.primary().batchedRows());
        assertTrue(outcome.primary().valueBytes() > 0);
        assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, outcome.reject().status());
        assertEquals(List.of("AFTER_ROLLBACK"), f.controls());
        assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes);
        assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards);
    }

    @Test void cleanupUncertaintyRemainsWithItsOwningRole() throws Exception {
        for (boolean uncertainMain : List.of(false, true)) {
            Fixture f = new Fixture(null, -1L, 0L); f.fault = "source-tail";
            f.main.clean = !uncertainMain; f.reject.discardSucceeds = uncertainMain;
            var outcome = f.execute();
            if (uncertainMain) assertUnknown(outcome, FailureCode.WRITE_FAILED);
            else assertRolledBack(outcome, FailureCode.WRITE_FAILED);
            assertEquals(uncertainMain ? RejectArtifactObservation.Status.NOT_PUBLISHED
                    : RejectArtifactObservation.Status.UNKNOWN, outcome.reject().status());
            assertEquals(0, f.count("REJECT_PUBLISH"));
            assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards);
        }
    }

    @Test void invalidFrozenHashOrRootFailsBeforeAnyFactorySourceOrControlFrame() throws Exception {
        for (String fault : List.of("hash", "input", "output")) {
            Fixture f = new Fixture(null, 0L);
            assertThrows(IOException.class, () -> f.executor.execute(f.plan, f.frame.path("runId").asText(),
                    f.frame.path("generation").longValue(), fault.equals("hash") ? "e".repeat(64) : f.hash,
                    fault.equals("input") ? Path.of(f.input, "other").toString() : f.input,
                    fault.equals("output") ? Path.of(f.output, "other").toString() : f.output,
                    f.hooks, f.started, f.nodes));
            assertEquals(0, f.factories); assertEquals(0, f.sourceReads); assertTrue(f.requests().isEmpty());
        }
    }

    private static void assertRolledBack(RejectFileArtifactExecutor.Outcome outcome, FailureCode code) {
        assertEquals(ExecutionResult.Status.FAILED, outcome.primary().status());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, outcome.primary().targetState());
        assertEquals(code, outcome.primary().code());
    }

    private static void assertUnknown(RejectFileArtifactExecutor.Outcome outcome, FailureCode code) {
        assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, outcome.primary().status());
        assertEquals(ExecutionResult.TargetState.UNKNOWN, outcome.primary().targetState());
        assertEquals(code, outcome.primary().code());
    }

    private static void assertBefore(List<String> events, String before, String after) {
        assertTrue(events.indexOf(before) >= 0, () -> before + " missing from " + events);
        assertTrue(events.indexOf(after) > events.indexOf(before), () -> before + " must precede " + after + ": " + events);
    }

    private static final class Fixture {
        final String input = Path.of(System.getProperty("java.io.tmpdir"), "reject-executor-input").toAbsolutePath().toString();
        final String output = Path.of(System.getProperty("java.io.tmpdir"), "reject-executor-output").toAbsolutePath().toString();
        final ObjectNode frame;
        final RejectFileOutputSnapshotPlan plan;
        final String hash;
        final NodeMetrics nodes;
        final long started = System.nanoTime();
        long now = started;
        String fault = "";
        int factories, sourceReads, sourceCloses;
        final List<String> events = new ArrayList<>();
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        final MainOutput main = new MainOutput();
        final RejectArtifactWriterTest.MemoryOutput reject = new RejectArtifactWriterTest.MemoryOutput() {
            @Override public TrustedFileOutput.Metadata finish() throws IOException {
                events.add("reject-finish"); return super.finish();
            }
            @Override public void publish() throws IOException { events.add("reject-publish"); super.publish(); }
        };
        final PairedParent pipe;
        final PipeExecutionHooks hooks;
        final RejectFileArtifactExecutor executor;

        Fixture(Long threshold, Long... rows) throws Exception {
            frame = RejectFileArtifactStagerTest.frame(input, output, "[]", threshold)
                    .put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
            hash = frame.path("snapshotHash").asText();
            plan = RejectFileOutputSnapshotPlan.parse(frame.get("snapshot"));
            RejectArtifactPlan bootstrapDestination = plan.derive(frame.path("runId").asText(),
                    frame.path("generation").longValue(), hash);
            frame.putObject("rejectOutput").put("root", output)
                    .put("storageIdentity", bootstrapDestination.storageIdentity())
                    .put("artifactId", bootstrapDestination.artifactId());
            nodes = NodeMetrics.fromSnapshot(frame.get("snapshot"));
            pipe = new PairedParent(frame, wire, events);
            // Requires the real executable selected START; no protocol-only or allowRuntime seam.
            hooks = new PipeExecutionHooks(WorkerStart.parse(frame, true, true), pipe, wire);
            var stager = new RejectFileArtifactStager((root, storage, id, max, format) -> {
                factories++; return main;
            }, (destination, root, checkpoint) -> {
                factories++; return new RejectArtifactWriter(destination, reject, checkpoint);
            }, (parsed, root, executionHooks, began, metrics) -> {
                RecordSource raw = new RecordSource() {
                    public void read(RowConsumer consumer) throws Exception {
                        sourceReads++;
                        for (Long id : rows) {
                            consumer.accept(new TypedRecord(parsed.input().schema(), Arrays.asList(id, new BigDecimal("1.2300"))));
                        }
                        if (fault.equals("source-tail")) throw new IOException("private-source-tail");
                    }
                    public void close() { sourceCloses++; events.add("source-close"); }
                };
                return parsed.input().protect(ObservedRecordSource.wrap(raw, nodes, "read", "FILE_SOURCE"),
                        executionHooks, began, metrics);
            }, (spec, stream) -> {
                var writer = new FileArtifactExecutor().beginWrite(spec, stream);
                return new FileArtifactExecutor.RowWriter() {
                    public void write(TypedRecord row) throws IOException { writer.write(row); }
                    public long finish() throws IOException {
                        events.add("writer-finish");
                        if (fault.equals("writer-finish")) throw new IOException("private-writer-finish");
                        return writer.finish();
                    }
                };
            }, () -> now);
            executor = new RejectFileArtifactExecutor(stager, () -> now);
        }

        RejectFileArtifactExecutor.Outcome execute() throws IOException {
            return executor.execute(plan, frame.path("runId").asText(), frame.path("generation").longValue(),
                    hash, input, output, hooks, started, nodes);
        }
        List<ObjectNode> requests() { return RuntimeTestSupport.frames(wire); }
        int count(String type) { return (int) requests().stream().filter(r -> r.path("type").asText().equals(type)).count(); }
        List<String> controls() { return requests().stream().map(r -> r.path("type").asText()).filter(t -> !t.equals("MAY_WRITE")).toList(); }
        void assertSequencesAndIdentity() {
            var requests = requests();
            for (int i = 0; i < requests.size(); i++) {
                ObjectNode request = requests.get(i);
                assertEquals(i + 1L, request.path("seq").longValue());
                for (String name : List.of("runId", "generation", "snapshotHash", "nonce")) {
                    assertEquals(frame.get(name), request.get(name));
                }
            }
        }

        private final class MainOutput implements FileArtifactExecutor.ArtifactOutput {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int publishes, discards;
            boolean attempted, published, clean = true, failPublish, effectBeforeFailure;
            String text() { return bytes.toString(StandardCharsets.UTF_8); }
            public OutputStream outputStream() { return bytes; }
            public TrustedFileOutput.Metadata finish() throws IOException {
                events.add("main-finish");
                if (fault.equals("main-finish")) throw new IOException("private-main-finish");
                return new TrustedFileOutput.Metadata(bytes.size(), WorkerJson.hash(text()));
            }
            public void publish() throws IOException {
                attempted = true; publishes++; events.add("main-publish");
                if (failPublish) { published = effectBeforeFailure; throw new IOException("private-primary-publish"); }
                published = true;
            }
            public boolean discardUnpublished() { discards++; return clean && !attempted; }
            public boolean publishAttempted() { return attempted; }
        }
    }

    /** Answers actual emitted requests, including subsequent rollback/unknown after one lost ACK. */
    private static final class PairedParent extends InputStream {
        final ObjectNode start;
        final ByteArrayOutputStream wire;
        final List<String> events;
        ByteArrayInputStream segment = new ByteArrayInputStream(new byte[0]);
        Function<ObjectNode, String> decisions = request -> "ACKNOWLEDGED";
        Consumer<ObjectNode> afterAck = request -> { };
        String failType = "", wrongIdentityType = "";
        long last;
        boolean failed, wrongIdentity, permanent, dead;

        PairedParent(ObjectNode start, ByteArrayOutputStream wire, List<String> events) {
            this.start = start; this.wire = wire; this.events = events;
        }
        @Override public int read() throws IOException {
            if (segment.available() > 0) return segment.read();
            if (dead) return -1;
            var requests = RuntimeTestSupport.frames(wire);
            if (requests.isEmpty()) throw new IOException("NO_REQUEST");
            ObjectNode request = requests.getLast();
            long seq = request.path("seq").longValue();
            if (seq <= last) throw new IOException("NO_NEW_REQUEST");
            last = seq;
            String type = request.path("type").asText();
            if (!failed && type.equals(failType)) {
                failed = true;
                if (permanent) { dead = true; return -1; }
                throw new IOException("TEST_ACK_READ_LOST");
            }
            ObjectNode ack = RuntimeTestSupport.ack(start, seq, decisions.apply(request));
            if (!wrongIdentity && type.equals(wrongIdentityType)) {
                wrongIdentity = true; ack.put("nonce", "f".repeat(64));
            }
            events.add("ack-" + type);
            afterAck.accept(request);
            segment = new ByteArrayInputStream(RuntimeTestSupport.line(ack));
            return segment.read();
        }
    }
}
