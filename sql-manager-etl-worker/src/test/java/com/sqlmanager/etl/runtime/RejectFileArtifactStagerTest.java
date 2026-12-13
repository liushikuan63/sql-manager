package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real parser, raw validation, one REJECT execution and NDJSON codec; file I/O is a fault seam. */
class RejectFileArtifactStagerTest {
    @Test void mixedFalseUnknownAndPassedRowsHaveOneDestinationAndExactBytesAndCounts() throws Exception {
        Fixture f = new Fixture(null, -1L, null, 0L, 2L);
        try (var stage = f.stage()) {
            assertEquals(RejectArtifactStager.Completion.PASSED, stage.completion());
            assertEquals(4, stage.readRows()); assertEquals(2, stage.outputRows());
            assertEquals("{\"id\":0,\"amount\":1.2300}\n{\"id\":2,\"amount\":1.2300}\n", f.main.text());
            String prefix = "{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":";
            String rejected = prefix + "{\"id\":-1,\"amount\":1.2300}}\n"
                    + prefix + "{\"id\":null,\"amount\":1.2300}}\n";
            assertEquals(rejected, f.reject.text());
            assertDescriptor(stage.mainDescriptor(), f.main.bytes.toByteArray(), 2);
            assertDescriptor(stage.rejectDescriptor().json(), f.reject.data.toByteArray(), 2);
            assertNotEquals(stage.mainDescriptor().get("artifactId"), stage.rejectDescriptor().json().get("artifactId"));
            f.counts(4, 2, 2);
            assertEquals(1, f.source.reads); assertEquals(1, f.source.closes);
            assertEquals(List.of("source-close", "reject-finish", "writer-finish", "main-finish"), f.events);
            assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes); assertEquals(0, f.hooks.terminalCalls);
            ObjectNode copy = stage.mainDescriptor(); copy.put("rowCount", 100);
            assertEquals(2, stage.mainDescriptor().get("rowCount").longValue());
        }
        assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards);
    }

    @Test void emptyAllPassedAllRejectedAndRealZeroRemainIndependent() throws Exception {
        for (Long[] input : List.of(new Long[0], new Long[]{0L, 3L}, new Long[]{-1L, null})) {
            Fixture f = new Fixture(null, input);
            long passed = Arrays.stream(input).filter(v -> v != null && v >= 0).count();
            try (var stage = f.stage()) {
                assertEquals(input.length, stage.readRows()); assertEquals(passed, stage.outputRows());
                assertDescriptor(stage.mainDescriptor(), f.main.bytes.toByteArray(), passed);
                assertDescriptor(stage.rejectDescriptor().json(), f.reject.data.toByteArray(), input.length - passed);
                f.counts(input.length, passed, input.length - passed);
                assertEquals(RejectArtifactStager.Completion.PASSED, stage.completion());
            }
        }
    }

    @Test void completeThresholdFailureStillFinishesBothFilesAndKeepsTheFullTrailingRejectionSet() throws Exception {
        Fixture f = new Fixture(0L, -1L, 0L, -2L, 2L);
        try (var stage = f.stage()) {
            assertEquals(RejectArtifactStager.Completion.QUALITY_THRESHOLD_EXCEEDED, stage.completion());
            assertEquals(4, stage.readRows()); assertEquals(2, stage.rejectDescriptor().json().get("rowCount").longValue());
            assertTrue(f.reject.text().contains("\"id\":-2"));
            assertEquals(1, f.main.finishes); assertEquals(1, f.reject.finishes);
            assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes); assertEquals(0, f.hooks.terminalCalls);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"tail", "threshold-text", "close", "late-close", "cancel-close", "swallow"})
    void partialReadCloseLateCallbackOrCancellationCannotReturnACompleteStage(String fault) throws Exception {
        Fixture f = new Fixture(0L, -1L, 0L); f.source.fault = fault;
        if (fault.equals("swallow")) f.main.failWrite = true;
        var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
        assertEquals("QUALITY_REJECT_STAGE_FAILED", failure.getMessage()); assertNull(failure.getCause());
        assertTrue(failure.cleanup().mainAbsent());
        assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, failure.cleanup().reject().status());
        assertEquals(1, f.source.closes); assertEquals(0, f.reject.finishes); assertEquals(0, f.main.finishes);
        assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes); assertEquals(0, f.hooks.terminalCalls);
        assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards);
        if (fault.equals("cancel-close")) assertEquals(FailureCode.CANCELLED, failure.code());
    }

    @ParameterizedTest @ValueSource(strings = {"writer-finish", "main-finish", "main-metadata", "cancel-main-finish", "deadline-main-finish"})
    void primaryFinishFailuresDiscardAnAlreadySealedRejectForPassedAndThresholdSets(String fault) throws Exception {
        for (Long threshold : Arrays.asList(null, 0L)) {
            Fixture f = new Fixture(threshold, -1L, 0L); f.fault = fault;
            var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
            assertEquals(1, f.reject.finishes, "Reject was already SEALED: " + fault);
            assertEquals(1, f.source.closes); assertTrue(failure.cleanup().mainAbsent());
            assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, failure.cleanup().reject().status());
            assertEquals(1, f.reject.discards); assertEquals(1, f.main.discards);
            assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes); assertEquals(0, f.hooks.terminalCalls);
            if (fault.startsWith("cancel")) assertEquals(FailureCode.CANCELLED, failure.code());
            if (fault.startsWith("deadline")) assertEquals(FailureCode.TIMEOUT, failure.code());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"reject-write", "reject-seal", "reject-size", "reject-hash"})
    void rejectWriteOrSealFailureNeverFinishesOrPublishesThePrimary(String fault) throws Exception {
        Fixture f = new Fixture(null, -1L, 0L); f.fault = fault;
        var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
        assertTrue(failure.cleanup().mainAbsent());
        assertEquals(RejectArtifactObservation.Status.NOT_PUBLISHED, failure.cleanup().reject().status());
        assertEquals(0, f.main.finishes); assertEquals(0, f.hooks.terminalCalls);
        assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes);
        assertEquals(fault.equals("reject-write") ? 0 : 1, f.node("guard").rejected());
    }

    @Test void cleanupEvidenceForTheTwoRolesIsIndependentAndNeverInventsRollback() throws Exception {
        for (String role : List.of("main", "reject", "both")) {
            Fixture f = new Fixture(null, -1L); f.source.fault = "tail";
            f.main.clean = role.equals("reject"); f.reject.discardSucceeds = role.equals("main");
            var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
            assertEquals(role.equals("reject"), failure.cleanup().mainAbsent());
            assertEquals(role.equals("main") ? RejectArtifactObservation.Status.NOT_PUBLISHED : RejectArtifactObservation.Status.UNKNOWN,
                    failure.cleanup().reject().status());
            assertEquals(0, f.hooks.terminalCalls); assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"main", "reject", "both"})
    void throwingCleanupStillAttemptsBothRolesOnceAndKeepsUnknownWithItsOwner(String role) throws Exception {
        for (boolean prepared : List.of(false, true)) {
            Fixture f = new Fixture(null, -1L, 0L);
            f.main.throwDiscard = !role.equals("reject");
            f.throwRejectDiscard = !role.equals("main");
            RejectFileArtifactStager.Cleanup cleanup;
            if (prepared) {
                var stage = f.stage();
                cleanup = stage.discard();
                assertSame(cleanup, stage.discard());
                assertThrows(IOException.class, stage::close);
            } else {
                f.source.fault = "tail";
                cleanup = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage).cleanup();
            }
            assertEquals(role.equals("reject"), cleanup.mainAbsent());
            assertEquals(role.equals("main") ? RejectArtifactObservation.Status.NOT_PUBLISHED
                    : RejectArtifactObservation.Status.UNKNOWN, cleanup.reject().status());
            assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards); assertEquals(1, f.reject.closes);
            assertEquals(0, f.main.publishes); assertEquals(0, f.reject.publishes); assertEquals(0, f.hooks.terminalCalls);
        }
    }

    @Test void creationWithoutAHandleRetainsTheOwningRolesUncertainCleanup() throws Exception {
        for (String role : List.of("main", "reject")) for (boolean uncertain : List.of(false, true)) {
            Fixture f = new Fixture(null, -1L); f.fault = role + "-create"; f.creationUnknown = uncertain;
            var failure = assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
            assertEquals(!role.equals("main") || !uncertain, failure.cleanup().mainAbsent());
            assertEquals(role.equals("reject") && uncertain ? RejectArtifactObservation.Status.UNKNOWN
                    : RejectArtifactObservation.Status.NOT_PUBLISHED, failure.cleanup().reject().status());
            assertEquals(0, f.source.reads); assertEquals(0, f.source.closes); assertEquals(0, f.hooks.terminalCalls);
        }
    }

    @Test void wrongSnapshotOrEitherPhysicalRootFailsBeforeAnyFactoryOrSource() throws Exception {
        for (String wrong : List.of("hash", "source", "output")) {
            Fixture f = new Fixture(null, 0L);
            if (wrong.equals("hash")) f.hash = "e".repeat(64);
            if (wrong.equals("source")) f.input = Path.of(f.input, "other").toString();
            if (wrong.equals("output")) f.output = Path.of(f.output, "other").toString();
            assertThrows(IOException.class, f::stage);
            assertEquals(0, f.factories); assertEquals(0, f.source.reads); assertEquals(0, f.hooks.checks);
        }
    }

    @Test void wrongRawSchemaCannotBeReclassifiedAsAnAssertionRejection() throws Exception {
        Fixture f = new Fixture(null, -1L); f.source.fault = "schema";
        assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
        assertEquals(1, f.node("read").output()); assertEquals(0, f.node("guard").input());
        assertEquals(0, f.reject.data.size()); assertEquals(0, f.main.bytes.size()); assertEquals(1, f.source.closes);
    }

    @Test void zeroRejectRowBudgetAllowsPassedAndEmptyInputsButRejectsTheFirstViolation() throws Exception {
        for (Long[] rows : List.of(new Long[0], new Long[]{0L}, new Long[]{-1L})) {
            Fixture f = new Fixture(null, rows); object(f.frame, "/snapshot/plan/reject/budget").put("maxRows", 0); f.reparse();
            if (rows.length > 0 && rows[0] < 0) {
                assertThrows(RejectFileArtifactStager.StageFailure.class, f::stage);
                assertEquals(0, f.node("guard").rejected());
            } else try (var stage = f.stage()) { assertEquals(0, stage.rejectDescriptor().json().get("rowCount").longValue()); }
        }
    }

    @Test void successfulStageCleanupIsSingleAttemptAndLateCallbacksCannotMutateObservations() throws Exception {
        Fixture f = new Fixture(null, -1L, 0L);
        var stage = f.stage(); var snapshots = f.nodes.snapshots();
        assertThrows(Exception.class, () -> f.source.callback.accept(f.row(-2L)));
        assertEquals(snapshots, f.nodes.snapshots());
        var cleanup = stage.discard(); assertSame(cleanup, stage.discard()); stage.close();
        assertEquals(1, f.main.discards); assertEquals(1, f.reject.discards); assertEquals(1, f.reject.closes);
    }

    static ObjectNode frame(String input, String output, String content, Long threshold) {
        ObjectNode frame = RejectSnapshotPlanTest.frame(false);
        ObjectNode plan = object(frame, "/snapshot/plan"); ArrayNode fields = (ArrayNode) plan.at("/source/fields");
        ((ObjectNode) fields.get(0)).put("nullable", true);
        object(frame, "/snapshot/definition/nodes/0/config").set("fields", fields.deepCopy());
        plan.set("outputFields", fields.deepCopy());
        object(frame, "/snapshot/plan/steps/0").set("inputFields", fields.deepCopy());
        object(frame, "/snapshot/plan/steps/0").set("outputFields", fields.deepCopy());
        object(frame, "/snapshot/plan/reject").set("recordFields", fields.deepCopy());
        object(frame, "/snapshot/plan/reject").put("recordSchemaHash", WorkerJson.snapshotHash(fields));
        ObjectNode config = object(frame, "/snapshot/definition/nodes/1/config");
        config.putObject("predicate").put("op", "GE").put("field", "id").put("value", 0);
        ObjectNode quality = config.putObject("quality").put("action", "REJECT");
        if (threshold != null) quality.put("maxFailures", threshold);
        object(frame, "/snapshot/plan/steps/0").set("config", config.deepCopy());
        for (String pointer : List.of("/snapshot/plan/source", "/file")) {
            object(frame, pointer).put("sizeBytes", content.getBytes(StandardCharsets.UTF_8).length)
                    .put("sha256", WorkerJson.hash(content)).put("storageIdentity", WorkerJson.hash(input));
        }
        object(frame, "/file").put("root", input);
        object(frame, "/snapshot/plan/sink").put("storageIdentity", WorkerJson.hash(output));
        object(frame, "/snapshot/plan/reject").put("storageIdentity", WorkerJson.hash(output));
        object(frame, "/output").put("root", output).put("storageIdentity", WorkerJson.hash(output));
        object(frame, "/snapshot").putArray("targetKeys").add(WorkerJson.hash("file-output-root-v1\n" + WorkerJson.hash(output)));
        HttpFileOutputTestSupport.rebind(frame); return frame;
    }

    static void assertDescriptor(ObjectNode descriptor, byte[] bytes, long rows) {
        assertEquals(rows, descriptor.get("rowCount").longValue());
        assertEquals(bytes.length, descriptor.get("sizeBytes").longValue());
        assertEquals(WorkerJson.hash(new String(bytes, StandardCharsets.UTF_8)), descriptor.get("sha256").textValue());
    }
    static ObjectNode object(ObjectNode frame, String pointer) { return (ObjectNode) frame.at(pointer); }

    private static final class Fixture {
        ObjectNode frame; RejectFileOutputSnapshotPlan plan; NodeMetrics nodes;
        String hash, input, output, fault = ""; int factories; boolean creationUnknown, throwRejectDiscard;
        final long started = System.nanoTime(); long now = started;
        final Hooks hooks = new Hooks(); final List<String> events = new ArrayList<>();
        final Source source; final MainOutput main = new MainOutput();
        final RejectArtifactWriterTest.MemoryOutput reject = new RejectArtifactWriterTest.MemoryOutput() {
            @Override public TrustedFileOutput.Metadata finish() throws IOException {
                events.add("reject-finish"); return super.finish();
            }
            @Override public boolean discard() {
                if (throwRejectDiscard) { discards++; throw new IllegalStateException("private-reject-discard"); }
                return super.discard();
            }
        };

        Fixture(Long threshold, Long... rows) throws Exception {
            input = Path.of(System.getProperty("java.io.tmpdir"), "stage-input").toAbsolutePath().toString();
            output = Path.of(System.getProperty("java.io.tmpdir"), "stage-output").toAbsolutePath().toString();
            frame = frame(input, output, "[]", threshold); reparse(); source = new Source(rows);
        }
        void reparse() throws Exception {
            HttpFileOutputTestSupport.rebind(frame); hash = frame.get("snapshotHash").textValue();
            plan = RejectFileOutputSnapshotPlan.parse(frame.get("snapshot")); nodes = NodeMetrics.fromSnapshot(frame.get("snapshot"));
        }
        TypedRecord row(Long id) { return new TypedRecord(plan.input().schema(), Arrays.asList(id, new BigDecimal("1.2300"))); }
        RejectFileArtifactStager.Prepared stage() throws IOException {
            var stager = new RejectFileArtifactStager((root, storage, artifact, max, format) -> {
                factories++; if (fault.equals("main-create")) throw new TrustedFileOutput.CreationFailure(creationUnknown);
                return main;
            }, (destination, root, checkpoint) -> {
                factories++; if (fault.equals("reject-create")) throw new TrustedFileOutput.CreationFailure(creationUnknown);
                reject.failWrite = fault.equals("reject-write");
                reject.sealFault = fault.equals("reject-seal") ? 1 : fault.equals("reject-size") ? 2 : fault.equals("reject-hash") ? 3 : 0;
                return new RejectArtifactWriter(destination, reject, checkpoint);
            }, (parsed, root, executionHooks, began, metrics) -> parsed.input().protect(
                    ObservedRecordSource.wrap(source, nodes, "read", "FILE_SOURCE"), executionHooks, began, metrics),
                    (spec, stream) -> {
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
            return stager.stage(plan, frame.get("runId").textValue(), frame.get("generation").longValue(), hash,
                    input, output, hooks, started, nodes);
        }
        NodeMetrics.Snapshot node(String name) { return nodes.snapshots().stream().filter(n -> n.nodeId().equals(name)).findFirst().orElseThrow(); }
        void counts(long read, long written, long rejected) {
            assertEquals(read, node("read").input()); assertEquals(read, node("read").output());
            assertEquals(read, node("guard").input()); assertEquals(written, node("guard").output());
            assertEquals(rejected, node("guard").rejected()); assertEquals(0, node("guard").dropped());
            assertEquals(written, node("write").input()); assertEquals(written, node("write").output());
        }

        private final class Source implements RecordSource {
            final Long[] rows; String fault = ""; int reads, closes; RowConsumer callback;
            Source(Long[] rows) { this.rows = rows; }
            public void read(RowConsumer consumer) throws Exception {
                reads++; callback = consumer;
                for (Long id : rows) {
                    TypedRecord record = row(id);
                    if (fault.equals("schema")) record = new TypedRecord(new com.sqlmanager.etl.core.RecordSchema(List.of(
                            new com.sqlmanager.etl.core.FieldDefinition("other", com.sqlmanager.etl.core.ValueType.INT64, true))), Arrays.asList(id));
                    try { consumer.accept(record); }
                    catch (Exception failure) { if (!fault.equals("swallow")) throw failure; }
                }
                if (fault.equals("tail")) throw new IOException("private-tail");
                if (fault.equals("threshold-text")) throw new IOException("QUALITY_THRESHOLD_EXCEEDED");
            }
            public void close() throws Exception {
                closes++; events.add("source-close");
                if (fault.equals("close")) throw new IOException("private-close");
                if (fault.equals("cancel-close")) hooks.cancel = true;
                if (fault.equals("late-close")) callback.accept(row(-1L));
            }
        }
        private final class MainOutput implements FileArtifactExecutor.ArtifactOutput {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int publishes, finishes, discards; boolean clean = true, failWrite, throwDiscard;
            String text() { return bytes.toString(StandardCharsets.UTF_8); }
            public OutputStream outputStream() { return new OutputStream() {
                public void write(int b) throws IOException { if (failWrite) throw new IOException("private-write"); bytes.write(b); }
                public void write(byte[] b, int off, int len) throws IOException {
                    if (failWrite) throw new IOException("private-write"); bytes.write(b, off, len);
                }
            }; }
            public TrustedFileOutput.Metadata finish() throws IOException {
                finishes++; events.add("main-finish");
                if (fault.equals("main-finish")) throw new IOException("private-fsync");
                if (fault.equals("cancel-main-finish")) hooks.cancel = true;
                if (fault.equals("deadline-main-finish")) now = started + plan.output().timeoutSeconds() * 1_000_000_000L;
                return new TrustedFileOutput.Metadata(bytes.size(), fault.equals("main-metadata") ? "bad" : WorkerJson.hash(text()));
            }
            public void publish() { publishes++; fail("Staging must never publish"); }
            public boolean discardUnpublished() {
                discards++;
                if (throwDiscard) throw new IllegalStateException("private-main-discard");
                return clean;
            }
            public boolean publishAttempted() { return false; }
        }
    }

    static final class Hooks implements ExecutionHooks {
        int checks, terminalCalls; boolean cancel;
        public void checkMayWrite() throws Halt { checks++; if (cancel) throw new Halt(FailureCode.CANCELLED); }
        public CommitDecision beforeCommit() { terminalCalls++; throw new AssertionError("No stage permit/commit"); }
        public void afterCommit() { terminalCalls++; throw new AssertionError("No stage commit"); }
        public void afterRollback() { terminalCalls++; throw new AssertionError("No stage rollback"); }
        public void outcomeUnknown() { terminalCalls++; throw new AssertionError("No stage outcome"); }
    }
}
