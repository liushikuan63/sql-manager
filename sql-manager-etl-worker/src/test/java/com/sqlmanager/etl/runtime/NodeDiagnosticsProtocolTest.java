package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class NodeDiagnosticsProtocolTest {
    @Test void absentParentRequestKeepsExactLegacyHelloAndStart() throws Exception {
        var keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode hello = WorkerStart.hello(keys.getPublic());
        assertEquals(5, hello.size()); assertFalse(hello.has("diagnosticsVersions"));
        assertEquals(0, WorkerStart.parse(start()).diagnosticsVersion);
        assertEquals(0, WorkerStart.parse(start(), true).diagnosticsVersion);
        assertEquals(0, WorkerStart.parseSealed(sealForWorker(start(), hello), keys.getPrivate(), true).diagnosticsVersion);
    }

    @Test void selectedVersionRequiresOfferAndSurvivesSealedCredentialParsingWithoutMutatingInput() throws Exception {
        var keys = WorkerStart.newHandshakeKeyPair(); ObjectNode hello = WorkerStart.hello(keys.getPublic(), true);
        assertEquals(6, hello.size()); assertEquals(1, hello.get("diagnosticsVersions").size());
        assertEquals(1, hello.at("/diagnosticsVersions/0").intValue());
        ObjectNode plain = start().put("diagnosticsVersion", 1), before = plain.deepCopy();
        assertEquals(1, WorkerStart.parse(plain, true).diagnosticsVersion); assertEquals(before, plain);
        ObjectNode sealed = sealForWorker(plain, hello), sealedBefore = sealed.deepCopy();
        assertEquals(1, WorkerStart.parseSealed(sealed, keys.getPrivate(), true).diagnosticsVersion);
        assertEquals(sealedBefore, sealed);
        safe(() -> WorkerStart.parse(plain)); safe(() -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
        for (ObjectNode changed : List.of(start().put("diagnosticsVersion", 0), start().put("diagnosticsVersion", 2),
                start().put("diagnosticsVersion", "1"), start().putNull("diagnosticsVersion"))) {
            safe(() -> WorkerStart.parse(changed, true));
            safe(() -> WorkerStart.parseSealed(sealForWorker(changed, hello), keys.getPrivate(), true));
        }
    }

    @Test void negotiatedResultContainsDiagnosticsAndOldResultRemainsExactlyFourteenFields() throws Exception {
        ObjectNode frame = start(); var metrics = metrics(frame);
        var result = new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                ExecutionResult.TargetState.COMMITTED, 4, 4, 32, 1);
        var legacyBytes = new ByteArrayOutputStream();
        var oldHooks = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), legacyBytes);
        oldHooks.result(result); assertEquals(14, frames(legacyBytes).getFirst().size());
        safe(() -> new PipeExecutionHooks(WorkerStart.parse(frame), lines(), new ByteArrayOutputStream()).result(result, metrics));
        ObjectNode selected = frame.deepCopy().put("diagnosticsVersion", 1);
        safe(() -> new PipeExecutionHooks(WorkerStart.parse(selected, true), lines(), new ByteArrayOutputStream()).result(result));
        var newBytes = new ByteArrayOutputStream();
        var hooks = new PipeExecutionHooks(WorkerStart.parse(selected, true), lines(ack(frame, 1, "ACKNOWLEDGED")), newBytes);
        hooks.result(result, metrics); ObjectNode encoded = frames(newBytes).getFirst();
        assertEquals(15, encoded.size());
        assertEquals(WorkerJson.parse(NodeDiagnostics.encode(metrics).toString().getBytes(StandardCharsets.UTF_8)),
                encoded.get("diagnostics"));
        for (String key : List.of("runId", "generation", "snapshotHash", "nonce")) assertEquals(frame.get(key), encoded.get(key));
        assertEquals(1, encoded.get("seq").intValue());
        // Optional export feeds a separate Java 8 consumer test; it contains synthetic snapshot metadata and public keys only.
        String directory = System.getProperty("etl.diagnostics.wire.dir");
        if (directory != null) {
            Path dir = Path.of(directory); Files.createDirectories(dir);
            var keys = WorkerStart.newHandshakeKeyPair();
            Files.writeString(dir.resolve("hello-legacy.json"), WorkerStart.hello(keys.getPublic()) + "\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("hello-v1.json"), WorkerStart.hello(keys.getPublic(), true) + "\n", StandardCharsets.UTF_8);
            Files.write(dir.resolve("result-legacy.json"), legacyBytes.toByteArray());
            Files.write(dir.resolve("result-v1.json"), newBytes.toByteArray());
            Files.writeString(dir.resolve("snapshot.json"), frame.get("snapshot") + "\n", StandardCharsets.UTF_8);
        }
    }

    @Test void diagnosticsCannotTurnLostOrNegativeResultAckIntoSuccess() throws Exception {
        ObjectNode frame = start().put("diagnosticsVersion", 1); var metrics = metrics(frame);
        var result = new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_VALUE,
                ExecutionResult.TargetState.ROLLED_BACK, 4, 0, 0, 1);
        for (String decision : List.of("REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED")) {
            safe(() -> new PipeExecutionHooks(WorkerStart.parse(frame, true), lines(ack(frame, 1, decision)),
                    new ByteArrayOutputStream()).result(result, metrics));
        }
        safe(() -> new PipeExecutionHooks(WorkerStart.parse(frame, true), lines(), new ByteArrayOutputStream()).result(result, metrics));
    }

    private static NodeMetrics metrics(ObjectNode frame) {
        var metrics = new NodeMetrics();
        for (var node : frame.at("/snapshot/definition/nodes")) {
            String id = node.get("id").textValue(); metrics.register(id, node.get("kind").textValue());
            metrics.record(id, NodeMetrics.Outcome.OUTPUT, 4, null);
        }
        return metrics;
    }
    private static void safe(org.junit.jupiter.api.function.Executable action) {
        IOException error = assertThrows(IOException.class, action);
        assertEquals("WORKER_PROTOCOL_ERROR", error.getMessage()); assertNull(error.getCause());
    }
}
