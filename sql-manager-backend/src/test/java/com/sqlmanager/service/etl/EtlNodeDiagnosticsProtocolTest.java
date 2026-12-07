package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class EtlNodeDiagnosticsProtocolTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String NONCE = new String(new char[64]).replace('\0', 'b');

    @Test void explicitRequestAcceptsLegacyHelloAndSelectsOnlySupportedVersion() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ObjectNode hello = hello(keys);
        assertEquals(keys.getPublic(), EtlWorkerProtocol.readHello(input(hello)));
        assertEquals(0, EtlWorkerProtocol.readHandshake(input(hello), true).diagnosticsVersion);
        hello.putArray("diagnosticsVersions").add(2);
        assertEquals(0, EtlWorkerProtocol.readHandshake(input(hello), true).diagnosticsVersion);
        hello.withArray("diagnosticsVersions").add(1);
        assertEquals(1, EtlWorkerProtocol.readHandshake(input(hello), true).diagnosticsVersion);
        safe(() -> EtlWorkerProtocol.readHello(input(hello)));
    }

    @Test void malformedOffersCannotCoerceOrSilentlyDowngrade() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        for (String value : new String[]{"[]", "[1,1]", "[0]", "[17]", "[\"1\"]", "[1.0]", "[true]", "null", "{}", "[1,null]"}) {
            ObjectNode hello = hello(keys); hello.set("diagnosticsVersions", json.readTree(value));
            safe(() -> EtlWorkerProtocol.readHandshake(input(hello), true));
        }
        ObjectNode unknown = hello(keys); unknown.put("extra", true);
        safe(() -> EtlWorkerProtocol.readHandshake(input(unknown), true));
    }

    @Test void selectedProtocolRequiresSnapshotBoundDiagnosticsAndKeepsSequenceFencing() throws Exception {
        ObjectNode snapshot = snapshot(); String hash = hash(snapshot);
        ObjectNode frame = result(hash); frame.set("diagnostics", diagnostics());
        EtlWorkerProtocol protocol = protocol(hash); protocol.enableDiagnostics(snapshot);
        snapshot.removeAll(); // The selected context is a defensive snapshot.
        ObjectNode read = protocol.read(input(frame)); assertEquals(1, read.at("/diagnostics/version").intValue());
        safe(() -> protocol.read(input(frame)));
        safe(() -> protocol.enableDiagnostics(snapshot()));
        safe(() -> protocol(hash).read(input(frame)));
        EtlWorkerProtocol missing = protocol(hash); missing.enableDiagnostics(snapshot());
        safe(() -> missing.read(input(result(hash))));
        ObjectNode wrong = frame.deepCopy(); ((ObjectNode) wrong.at("/diagnostics/nodes/0")).put("nodeId", "other");
        safe(() -> missing.read(input(wrong)));
        assertEquals(1, missing.read(input(frame)).get("seq").intValue(), "Rejected input must not advance the sequence");
    }

    @Test void negotiationIsOneTimeAndMustPrecedeAllExecutionEvents() throws Exception {
        String hash = hash(snapshot()); EtlWorkerProtocol protocol = protocol(hash);
        protocol.enableDiagnostics(snapshot()); safe(() -> protocol.enableDiagnostics(snapshot()));
        safe(() -> protocol(hash).enableDiagnostics(json.createObjectNode()));
        EtlWorkerProtocol started = protocol(hash); ObjectNode permit = result(hash).put("type", "MAY_WRITE");
        for (String field : new String[]{"status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"}) permit.remove(field);
        started.read(input(permit)); safe(() -> started.enableDiagnostics(snapshot()));
    }

    private ObjectNode snapshot() {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.putObject("definition").putArray("nodes").addObject().put("id", "node").put("kind", "MAP");
        snapshot.putObject("plan").putObject("budgets").put("maxRows", 10); return snapshot;
    }
    private ObjectNode diagnostics() {
        ObjectNode data = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        data.putArray("nodes").addObject().put("nodeId", "node").put("kind", "MAP").put("input", 0).put("output", 0)
                .put("dropped", 0).put("rejected", 0).putNull("error"); data.putArray("events"); return data;
    }
    private ObjectNode result(String hash) {
        return json.createObjectNode().put("protocolVersion", 1).put("type", "RESULT").put("runId", RUN).put("generation", 1)
                .put("snapshotHash", hash).put("nonce", NONCE).put("seq", 1).put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 0).put("batchedRows", 0).put("valueBytes", 0).put("elapsedMillis", 1);
    }
    private ObjectNode hello(KeyPair keys) {
        return json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO").put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256")
                .put("keyBits", 2048).put("publicKey", Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
    }
    private static String hash(ObjectNode snapshot) { return EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()); }
    private static EtlWorkerProtocol protocol(String hash) { return new EtlWorkerProtocol(RUN, 1, hash, NONCE); }
    private static ByteArrayInputStream input(ObjectNode node) { return new ByteArrayInputStream((node.toString() + "\n").getBytes(StandardCharsets.UTF_8)); }
    private static void safe(org.junit.jupiter.api.function.Executable action) {
        IOException error = assertThrows(IOException.class, action); assertEquals("ETL_WORKER_PROTOCOL_FAILED", error.getMessage()); assertNull(error.getCause());
    }
}
