package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.sqlmanager.etl.runtime.RejectArtifactPlanTest.*;
import static org.junit.jupiter.api.Assertions.*;

class RejectArtifactWriterTest {
    @Test void exactTypedEnvelopeIncludesRuleAttributionAndEscapedUnicodeWithNoDiagnosticRowValues() throws Exception {
        MemoryOutput file = new MemoryOutput(); NodeMetrics metrics = new NodeMetrics();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
            TransformChain.Execution execution = chain(null).execution(metrics, writer);
            assertNull(execution.apply(row(Long.MIN_VALUE, "私密😀\n\"record\"")));
            assertNull(execution.apply(row(null, "")));
            assertNull(execution.apply(row(-1L, null)));
            assertEquals(Long.MAX_VALUE, execution.apply(row(Long.MAX_VALUE, "ok")).get(0));
            execution.finish();
            assertEquals(RejectArtifactWriter.State.WRITING, writer.observation().state());
            assertNull(writer.observation().descriptor());
            List<String> lines = file.text().lines().toList(); assertEquals(3, lines.size());
            JsonNode first = WorkerJson.JSON.readTree(lines.getFirst());
            assertEquals(5, first.size()); assertEquals(1, first.get("schemaVersion").intValue());
            assertEquals("guard", first.get("nodeId").textValue());
            assertEquals(0, first.get("ruleIndex").intValue()); assertEquals(0, first.get("fieldIndex").intValue());
            assertEquals(Long.MIN_VALUE, first.at("/record/v").longValue());
            assertEquals("私密😀\n\"record\"", first.at("/record/record").textValue());
            assertEquals(new java.math.BigDecimal("9007199254740993.000001"), first.at("/record/amount").decimalValue());
            assertTrue(WorkerJson.JSON.readTree(lines.get(1)).at("/record/v").isNull());
            assertEquals("", WorkerJson.JSON.readTree(lines.get(1)).at("/record/record").textValue());
            assertTrue(WorkerJson.JSON.readTree(lines.get(2)).at("/record/record").isNull());
            ObjectNodeCheck.check(writer.seal().json(), file);
            assertEquals(RejectArtifactWriter.State.SEALED, writer.observation().state());
            assertEquals(0, file.publishes);
            assertFalse(metrics.events().toString().contains("私密"));
            assertEquals(3, metrics.snapshots().getFirst().rejected());
            assertEquals(1, metrics.snapshots().getFirst().output());
            writer.publish(); assertEquals(RejectArtifactWriter.State.PUBLISHED_LOCAL, writer.observation().state());
            assertThrows(IOException.class, writer::publish); assertThrows(IOException.class, writer::seal);
            assertThrows(IOException.class, () -> writer.accept("guard", 0, 0, row(-1L, "late")));
        }
        assertEquals(1, file.publishes); assertEquals(0, file.discards); assertEquals(1, file.closes);
    }

    @Test void byteBudgetsIncludeEnvelopeAndLfAndRejectWholeExtraRowsBeforeAnyWrite() throws Exception {
        String expected = "{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"v\":-1,\"record\":\"雪\",\"amount\":9007199254740993.000001}}\n";
        int size = expected.getBytes(StandardCharsets.UTF_8).length;
        MemoryOutput exact = new MemoryOutput();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(new RejectArtifactPlan.Budget(1, size, 32, size)), exact, () -> { })) {
            writer.accept("guard", 0, 0, row(-1L, "雪")); assertEquals(expected, exact.text());
            assertEquals(size, writer.seal().json().get("sizeBytes").longValue());
        }
        for (RejectArtifactPlan.Budget limit : List.of(new RejectArtifactPlan.Budget(1, size - 1, 32, size - 1),
                new RejectArtifactPlan.Budget(1, 1024, 32, size - 1), new RejectArtifactPlan.Budget(0, 1024, 32, 1024))) {
            MemoryOutput file = new MemoryOutput();
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(limit), file, () -> { })) {
                assertThrows(IOException.class, () -> writer.accept("guard", 0, 0, row(-1L, "雪")));
                assertEquals(0, file.data.size()); assertEquals(0, writer.observation().acceptedRows());
                assertThrows(IOException.class, writer::seal);
            }
            assertEquals(1, file.discards); assertEquals(0, file.publishes);
        }
        MemoryOutput file = new MemoryOutput();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(new RejectArtifactPlan.Budget(2, size * 2L - 1, 32, size)), file, () -> { })) {
            writer.accept("guard", 0, 0, row(-1L, "雪"));
            assertThrows(IOException.class, () -> writer.accept("guard", 0, 0, row(-1L, "雪")));
            assertEquals(expected, file.text()); assertEquals(1, writer.observation().acceptedRows());
        }
    }

    @Test void wrongAttributionSchemaAndFieldBudgetFailBeforeCountingOrPublishing() throws Exception {
        for (int fault = 0; fault < 6; fault++) {
            final int mode = fault; MemoryOutput file = new MemoryOutput();
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(new RejectArtifactPlan.Budget(10, 1024, 32, 1024)), file, () -> { })) {
                var differentFields = fields();
                ((com.fasterxml.jackson.databind.node.ObjectNode) differentFields.get(0)).put("name", "different");
                var wrongSchema = new com.sqlmanager.etl.core.TypedRecord(
                        RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(differentFields)), row(-1L, "private").values());
                Exception failure = assertThrows(IOException.class, () -> writer.accept(mode == 0 ? "wrong" : "guard",
                        mode == 1 ? 1 : 0, mode == 2 ? null : 0,
                        mode == 4 ? wrongSchema : mode == 5 ? null : row(-1L, mode == 3 ? "雪".repeat(11) : "private")));
                assertNull(failure.getCause()); assertFalse(failure.getMessage().contains("private"));
                assertEquals(0, writer.observation().acceptedRows()); assertEquals(0, file.data.size());
            }
        }
    }

    @Test void partialIoFailureDoesNotCountTheRowAndVerifiedCleanupDoesNotErasePriorMetrics() throws Exception {
        MemoryOutput file = new MemoryOutput(); NodeMetrics metrics = new NodeMetrics();
        RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { });
        TransformChain.Execution execution = chain(null).execution(metrics, writer);
        assertNull(execution.apply(row(-1L, "first"))); file.failWrite = true;
        IOException failure = assertThrows(IOException.class, () -> execution.apply(row(-2L, "secret-row")));
        assertEquals("QUALITY_REJECT_WRITE_FAILED", failure.getMessage()); assertNull(failure.getCause());
        assertEquals(2, metrics.snapshots().getFirst().input()); assertEquals(1, metrics.snapshots().getFirst().rejected());
        assertEquals(1, writer.observation().acceptedRows()); assertNull(writer.observation().descriptor());
        assertThrows(IOException.class, writer::seal); writer.close(); writer.close();
        assertEquals(RejectArtifactWriter.State.DISCARDED, writer.observation().state()); assertEquals(1, file.discards);
    }

    @Test void sealFailureAndWrongMetadataNeverProduceACompleteDescriptor() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            MemoryOutput file = new MemoryOutput(); file.sealFault = mode + 1;
            try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { })) {
                writer.accept("guard", 0, 0, row(-1L, "private"));
                assertThrows(IOException.class, writer::seal); assertNull(writer.observation().descriptor());
                assertThrows(IOException.class, writer::publish);
            }
            assertEquals(0, file.publishes); assertEquals(1, file.discards);
        }
    }

    @Test void anyPublishAttemptFailureIsUnknownAndNeverRetriedOrDiscarded() throws Exception {
        for (boolean afterEffect : List.of(false, true)) {
            MemoryOutput file = new MemoryOutput(); file.publishFault = true; file.effectBeforeFailure = afterEffect;
            RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { });
            writer.accept("guard", 0, 0, row(-1L, "private")); writer.seal();
            assertThrows(IOException.class, writer::publish);
            assertEquals(RejectArtifactWriter.State.UNKNOWN, writer.observation().state());
            assertNotNull(writer.observation().descriptor()); assertThrows(IOException.class, writer::publish);
            assertThrows(IOException.class, writer::close); writer.close();
            assertEquals(0, file.discards); assertEquals(1, file.publishes); assertEquals(afterEffect, file.published);
        }
    }

    @Test void failedCleanupRemainsUnknownAndCancellationBeforePublishHasNoPublishAttempt() throws Exception {
        MemoryOutput file = new MemoryOutput(); file.discardSucceeds = false;
        RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { });
        assertThrows(IOException.class, writer::close); assertEquals(RejectArtifactWriter.State.UNKNOWN, writer.observation().state());
        writer.close(); assertEquals(1, file.discards);
        MemoryOutput cancelled = new MemoryOutput(); boolean[] halt = {false};
        try (RejectArtifactWriter pending = new RejectArtifactWriter(plan(), cancelled, () -> {
            if (halt[0]) throw new com.sqlmanager.etl.connector.jdbc.ExecutionHooks.Halt(com.sqlmanager.etl.connector.jdbc.FailureCode.CANCELLED);
        })) {
            pending.seal(); halt[0] = true;
            assertThrows(com.sqlmanager.etl.connector.jdbc.ExecutionHooks.Halt.class, pending::publish);
            assertEquals(RejectArtifactWriter.State.FAILED_UNPUBLISHED, pending.observation().state());
        }
        assertEquals(0, cancelled.publishes); assertEquals(1, cancelled.discards);
    }

    @Test void foreignThreadCannotMutateAndInterruptOrTimeoutCannotCompleteAFile() throws Exception {
        MemoryOutput foreign = new MemoryOutput();
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), foreign, () -> { })) {
            var rejected = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread thread = new Thread(() -> {
                try { writer.accept("guard", 0, 0, row(-1L, "private")); }
                catch (Throwable failure) { rejected.set(failure); }
            });
            thread.start(); thread.join(2000);
            assertFalse(thread.isAlive()); assertInstanceOf(IOException.class, rejected.get());
            assertEquals(RejectArtifactWriter.State.WRITING, writer.observation().state());
            assertEquals(0, foreign.data.size());
            Thread.currentThread().interrupt();
            try { assertThrows(com.sqlmanager.etl.connector.jdbc.ExecutionHooks.Halt.class,
                    () -> writer.accept("guard", 0, 0, row(-1L, "private"))); }
            finally { Thread.interrupted(); }
            assertEquals(RejectArtifactWriter.State.FAILED_UNPUBLISHED, writer.observation().state());
            assertEquals(0, writer.observation().acceptedRows()); assertNull(writer.observation().descriptor());
        }
        assertEquals(1, foreign.discards); assertEquals(0, foreign.finishes);
        MemoryOutput timed = new MemoryOutput(); boolean[] expired = {false};
        try (RejectArtifactWriter writer = new RejectArtifactWriter(plan(), timed, () -> {
            if (expired[0]) throw new java.sql.SQLTimeoutException("private-timeout");
        })) {
            writer.accept("guard", 0, 0, row(-1L, "private")); expired[0] = true;
            var failure = assertThrows(java.sql.SQLTimeoutException.class, writer::seal);
            assertEquals("TIMEOUT", failure.getMessage()); assertNull(failure.getCause());
            assertNull(writer.observation().descriptor()); assertEquals(0, timed.finishes);
        }
        assertEquals(1, timed.discards); assertEquals(0, timed.publishes);
    }

    @Test void closeFailureKeepsKnownPublicationAndNeverRetriesOrDiscardsIt() throws Exception {
        MemoryOutput file = new MemoryOutput() {
            @Override public void close() throws IOException { super.close(); throw new IOException("private-close"); }
        };
        RejectArtifactWriter writer = new RejectArtifactWriter(plan(), file, () -> { });
        writer.accept("guard", 0, 0, row(-1L, "private")); writer.seal(); writer.publish();
        var failure = assertThrows(IOException.class, writer::close);
        assertEquals("QUALITY_REJECT_CLOSE_FAILED", failure.getMessage()); assertNull(failure.getCause());
        assertEquals(RejectArtifactWriter.State.PUBLISHED_LOCAL, writer.observation().state());
        writer.close(); assertEquals(0, file.discards); assertEquals(1, file.publishes); assertEquals(1, file.closes);
    }

    @Test void openingCheckpointUsesTheSameSafeFailureBoundaryAsWriting() throws Exception {
        var failure = assertThrows(IOException.class, () -> RejectArtifactWriter.open(plan(), java.nio.file.Path.of("."),
                () -> { throw new IOException("private-checkpoint"); }));
        assertEquals("QUALITY_REJECT_CHECKPOINT_FAILED", failure.getMessage()); assertNull(failure.getCause());
    }

    @Test void sameThreadReentryCannotBypassRowOrByteBudgetsEvenWhenInnerFailureIsSwallowed() throws Exception {
        for (boolean outputCallback : List.of(false, true)) {
            var reference = new java.util.concurrent.atomic.AtomicReference<RejectArtifactWriter>();
            boolean[] entered = {false};
            int[] checkpoints = {0};
            RejectArtifactWriter.Checkpoint callback = () -> {
                if (!entered[0] && (outputCallback || ++checkpoints[0] == 2)) {
                    entered[0] = true;
                    try { reference.get().accept("guard", 0, 0, row(-1L, "inner")); }
                    catch (Exception ignored) { /* The outer operation must remember this violation. */ }
                }
            };
            MemoryOutput file = new MemoryOutput() {
                @Override public OutputStream stream() {
                    if (outputCallback) {
                        try { callback.check(); } catch (Exception failure) { throw new IllegalStateException(failure); }
                    }
                    return super.stream();
                }
            };
            try (RejectArtifactWriter writer = new RejectArtifactWriter(
                    plan(new RejectArtifactPlan.Budget(1, 1024, 32, 1024)), file, outputCallback ? () -> { } : callback)) {
                reference.set(writer);
                assertThrows(IOException.class, () -> writer.accept("guard", 0, 0, row(-1L, "outer")));
                assertEquals(0, writer.observation().acceptedRows()); assertNull(writer.observation().descriptor());
                assertThrows(IOException.class, writer::seal); assertEquals(0, file.publishes);
            }
            assertEquals(1, file.discards);
        }
    }

    static class MemoryOutput implements RejectArtifactWriter.Output {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        int publishes, discards, closes, finishes, sealFault;
        boolean failWrite, publishFault, effectBeforeFailure, published, discardSucceeds = true;
        public OutputStream stream() {
            return new OutputStream() {
                public void write(int b) throws IOException { write(new byte[]{(byte)b}); }
                public void write(byte[] b, int offset, int count) throws IOException {
                    if (failWrite) { data.write(b, offset, Math.min(3, count)); throw new IOException("private-io"); }
                    data.write(b, offset, count);
                }
            };
        }
        String text() { return data.toString(StandardCharsets.UTF_8); }
        public TrustedFileOutput.Metadata finish() throws IOException {
            finishes++;
            if (sealFault == 1) throw new IOException("private-seal");
            return new TrustedFileOutput.Metadata(data.size() + (sealFault == 2 ? 1 : 0), sealFault == 3 ? "bad" : WorkerJson.hash(text()));
        }
        public void publish() throws IOException {
            publishes++;
            if (publishFault) { published = effectBeforeFailure; throw new IOException("private-publish"); }
            published = true;
        }
        public boolean discard() { discards++; return discardSucceeds; }
        public void close() throws IOException { closes++; }
    }

    private static final class ObjectNodeCheck {
        static void check(com.fasterxml.jackson.databind.node.ObjectNode descriptor, MemoryOutput output) {
            assertEquals(output.data.size(), descriptor.get("sizeBytes").longValue());
            assertEquals(WorkerJson.hash(output.text()), descriptor.get("sha256").textValue());
            assertEquals(3, descriptor.get("rowCount").longValue());
        }
    }
}
