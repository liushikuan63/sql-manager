package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class RejectProtocolTest {
    @Test void helloRequiresBothExplicitRequestsAndLegacyOverloadsKeepTheirShape() throws Exception {
        var key = WorkerStart.newHandshakeKeyPair();
        assertEquals(5, WorkerStart.hello(key.getPublic()).size());
        assertEquals(6, WorkerStart.hello(key.getPublic(), true).size());
        ObjectNode hello = WorkerStart.hello(key.getPublic(), true, true);
        assertEquals(7, hello.size()); assertEquals("[1]", hello.get("rejectArtifactVersions").toString());
        assertThrows(IOException.class, () -> WorkerStart.hello(key.getPublic(), false, true));
    }

    @Test void selectedMetadataRequiresOffersBothSelectionsAndAFullTrustedSnapshot() throws Exception {
        ObjectNode selected = selected();
        assertThrows(IOException.class, () -> RejectProtocolContext.select(selected, false, true));
        assertThrows(IOException.class, () -> RejectProtocolContext.select(selected, true, false));
        for (String field : List.of("diagnosticsVersion", "rejectArtifactVersion", "snapshot", "nonce")) {
            ObjectNode missing = selected.deepCopy(); missing.remove(field);
            assertThrows(IOException.class, () -> RejectProtocolContext.select(missing, true, true), field);
        }
        for (String field : List.of("diagnosticsVersion", "rejectArtifactVersion")) {
            for (String value : List.of("null", "0", "2", "\"1\"", "1.0")) {
                ObjectNode wrong = selected.deepCopy(); wrong.set(field, WorkerJson.JSON.readTree(value));
                assertThrows(IOException.class, () -> RejectProtocolContext.select(wrong, true, true));
            }
        }
        RejectProtocolContext context = RejectProtocolContext.select(selected, true, true);
        ObjectNode identity = context.plan.identity(); selected.removeAll();
        assertEquals(identity, context.plan.identity()); assertEquals(3, context.metrics().snapshots().size());
        ObjectNode old = selected(); ((ObjectNode) old.get("snapshot")).put("capabilityVersion", "file-output-v9-quality-v1");
        old.put("snapshotHash", WorkerJson.snapshotHash(old.get("snapshot")));
        assertThrows(IOException.class, () -> RejectProtocolContext.select(old, true, true));
    }

    @Test void validSelectedPlainSealedAndActualMainStillRefuseBeforeOpeningAnything() throws Exception {
        ObjectNode frame = selected(); var keys = WorkerStart.newHandshakeKeyPair();
        IOException plain = assertThrows(IOException.class, () -> WorkerStart.parse(frame, true, true));
        assertEquals("QUALITY_REJECT_RUNTIME_UNAVAILABLE", plain.getMessage());
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic(), true, true));
        assertEquals("QUALITY_REJECT_RUNTIME_UNAVAILABLE", assertThrows(IOException.class,
                () -> WorkerStart.parseSealed(sealed, null, true, true)).getMessage());
        assertThrows(IOException.class, () -> WorkerStart.parse(frame, true));
        var output = new ByteArrayOutputStream(); var errors = new ByteArrayOutputStream(); var opened = new AtomicInteger();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> { fail("Execution event"); return null; }),
                output, new PrintStream(errors, true, StandardCharsets.UTF_8), credentials -> {
                    opened.incrementAndGet(); throw new AssertionError("Opened connection");
                }, true, true);
        assertEquals(1, exit); assertEquals(0, opened.get());
        var emitted = wireFrames(output); assertEquals(1, emitted.size()); assertEquals(7, emitted.getFirst().size());
        assertEquals("HELLO", emitted.getFirst().path("type").asText());
    }

    @Test void protocolOnlyContextCannotIssuePermitsAndResultHasExactlySixteenFields() throws Exception {
        ObjectNode frame = selected(); var context = RejectProtocolContext.select(frame, true, true);
        var output = new ByteArrayOutputStream(); var input = lines(ack(frame, 1, "ACKNOWLEDGED"));
        var hooks = new PipeExecutionHooks(context, input, output);
        assertThrows(IOException.class, hooks::checkMayWrite); assertEquals(0, output.size());
        hooks.result(result(), context.metrics(), observation(context, "UNKNOWN", false));
        ObjectNode wire = frames(output).getFirst(); assertEquals(16, wire.size()); assertEquals(1, wire.path("seq").longValue());
        assertTrue(wire.at("/rejectArtifact/artifact").isNull());
    }

    @Test void localBudgetFailureWritesNothingConsumesNoAckAndDoesNotSpendSequence() throws Exception {
        ObjectNode frame = selected(); var context = RejectProtocolContext.select(frame, true, true);
        var input = lines(ack(frame, 1, "ACKNOWLEDGED")); int before = input.available();
        var output = new ByteArrayOutputStream(); var hooks = new PipeExecutionHooks(context, input, output);
        var oversized = new NodeMetrics();
        for (int i = 0; i < 24; i++) oversized.register("n" + i + "x".repeat(120), "MAP");
        assertTrue(NodeDiagnostics.encode(oversized).toString().getBytes(StandardCharsets.UTF_8).length > 4096);
        assertThrows(IOException.class, () -> hooks.result(result(), oversized, observation(context, "UNKNOWN", false)));
        assertEquals(0, output.size()); assertEquals(before, input.available());
        hooks.result(result(), context.metrics(), observation(context, "NOT_PUBLISHED", false));
        assertEquals(1, frames(output).getFirst().path("seq").longValue());
    }

    @Test void partialWriteFailureNeverReusesThePossiblyObservedSequence() throws Exception {
        ObjectNode frame = selected(); var context = RejectProtocolContext.select(frame, true, true);
        var output = new ByteArrayOutputStream();
        OutputStream partial = new OutputStream() {
            boolean first = true;
            @Override public void write(int b) { output.write(b); }
            @Override public void write(byte[] bytes) throws IOException {
                if (first) { first = false; output.write(bytes[0]); throw new IOException("partial-write"); }
                output.write(bytes);
            }
        };
        var hooks = new PipeExecutionHooks(context, lines(ack(frame, 2, "ACKNOWLEDGED")), partial);
        assertThrows(IOException.class, () -> hooks.result(result(), context.metrics(), observation(context, "UNKNOWN", false)));
        hooks.result(result(), context.metrics(), observation(context, "UNKNOWN", false));
        byte[] bytes = output.toByteArray();
        assertEquals(2, WorkerJson.parse(java.util.Arrays.copyOfRange(bytes, 1, bytes.length)).path("seq").longValue());
    }

    @Test void exportsRealJava21SenderFramesWithExactLongAndIndependentNullableOutcomes() throws Exception {
        String directory = System.getenv("ETL_REJECT_PROTOCOL_WIRE_DIR");
        for (int i = 0; i < 3; i++) {
            ObjectNode frame = selected(); frame.put("generation", i == 2 ? Long.MAX_VALUE : i == 1 ? 9007199254740993L : 7L);
            var context = RejectProtocolContext.select(frame, true, true); var output = new ByteArrayOutputStream();
            var hooks = new PipeExecutionHooks(context, lines(ack(frame, 1, "ACKNOWLEDGED")), output);
            hooks.result(result(), context.metrics(), observation(context, i == 1 ? "NOT_PUBLISHED" : "UNKNOWN", i == 2));
            assertEquals(frame.get("generation").longValue(), frames(output).getFirst().path("generation").longValue());
            if (directory != null) {
                Path root = Path.of(directory); Files.createDirectories(root);
                var keys = WorkerStart.newHandshakeKeyPair();
                Files.writeString(root.resolve("hello-" + i + ".json"), WorkerStart.hello(keys.getPublic(), true, true) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                Files.writeString(root.resolve("start-" + i + ".json"), frame + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                Files.write(root.resolve("result-" + i + ".json"), output.toByteArray(), StandardOpenOption.CREATE_NEW);
            }
        }
    }

    static ObjectNode selected() { return RejectSnapshotPlanTest.frame(false).put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1); }
    private static ExecutionResult result() { return new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_VALUE, ExecutionResult.TargetState.ROLLED_BACK, 0, 0, 0, 0); }
    private static RejectArtifactObservation observation(RejectProtocolContext context, String status, boolean descriptor) throws IOException {
        ObjectNode value = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1).put("status", status);
        if (descriptor) value.set("artifact", context.plan.identity().put("rowCount", 0).put("sizeBytes", 0).put("sha256", WorkerJson.hash("")));
        else value.putNull("artifact");
        return RejectArtifactObservation.parse(context.plan, value);
    }
}
