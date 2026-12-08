package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/** Backend-side negotiation and selected RESULT contract; runtime admission remains disabled. */
class EtlRejectProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String NONCE = repeat('b', 64);

    @Test void helloRequiresDiagnosticsBeforeRejectAndOffersOnlyKnownVersion() throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ObjectNode hello = hello(key);
        assertEquals(0, EtlWorkerProtocol.readHandshake(input(hello), true, true).rejectArtifactVersion);
        hello.putArray("diagnosticsVersions").add(1);
        assertEquals(0, EtlWorkerProtocol.readHandshake(input(hello), true, true).rejectArtifactVersion);
        hello.putArray("rejectArtifactVersions").add(2).add(1);
        assertEquals(1, EtlWorkerProtocol.readHandshake(input(hello), true, true).rejectArtifactVersion);
        for (String malformed : new String[]{"[]", "[1,1]", "[0]", "[17]", "[\"1\"]", "[1.0]", "null"}) {
            ObjectNode bad = hello.deepCopy(); bad.set("rejectArtifactVersions", JSON.readTree(malformed));
            assertThrows(java.io.IOException.class, () -> EtlWorkerProtocol.readHandshake(input(bad), true, true));
        }
        assertThrows(java.io.IOException.class, () -> EtlWorkerProtocol.readHandshake(input(hello), false, true));
    }

    @Test void selectedStartRequiresBothSelectionsIdentityAndOwningSnapshot() throws Exception {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot(); String hash = hash(snapshot);
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(RUN, 2L, hash, NONCE);
        ObjectNode hello = hello(KeyPairGenerator.getInstance("RSA").generateKeyPair());
        hello.putArray("diagnosticsVersions").add(1); hello.putArray("rejectArtifactVersions").add(1);
        EtlWorkerProtocol.Handshake handshake = EtlWorkerProtocol.readHandshake(input(hello), true, true);
        protocol.enableDiagnostics(snapshot);
        ObjectNode start = start(snapshot, hash);
        protocol.enableRejectArtifact(handshake, start);
        assertTrue(protocol.rejectArtifactSelected());
        assertThrows(java.io.IOException.class, () -> protocol.enableRejectArtifact(handshake, start));
        ObjectNode forged = start.deepCopy(); ((ObjectNode) forged.at("/snapshot/plan/reject/budget")).put("maxRows", 1);
        EtlWorkerProtocol second = new EtlWorkerProtocol(RUN, 2L, hash, NONCE); second.enableDiagnostics(snapshot);
        assertThrows(java.io.IOException.class, () -> second.enableRejectArtifact(handshake, forged));
    }

    @Test void selectedResultRequiresExactlySixteenFieldsAndKeepsSequenceOnRejectedInput() throws Exception {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot(); String hash = hash(snapshot);
        EtlWorkerProtocol protocol = selected(snapshot, hash);
        ObjectNode valid = result(snapshot, hash, 1L);
        ObjectNode read = protocol.read(input(valid));
        assertEquals(16, read.size()); assertEquals(1L, read.path("seq").longValue());
        ObjectNode extra = valid.deepCopy().put("extra", true);
        EtlWorkerProtocol retry = selected(snapshot, hash);
        assertThrows(java.io.IOException.class, () -> retry.read(input(extra)));
        assertEquals(1L, retry.read(input(valid)).path("seq").longValue());
        ObjectNode legacy = valid.deepCopy(); legacy.remove("rejectArtifact");
        assertThrows(java.io.IOException.class, () -> selected(snapshot, hash).read(input(legacy)));
    }

    private static EtlWorkerProtocol selected(ObjectNode snapshot, String hash) throws Exception {
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(RUN, 2L, hash, NONCE);
        KeyPair key = KeyPairGenerator.getInstance("RSA").generateKeyPair(); ObjectNode hello = hello(key);
        hello.putArray("diagnosticsVersions").add(1); hello.putArray("rejectArtifactVersions").add(1);
        protocol.enableDiagnostics(snapshot); protocol.enableRejectArtifact(
                EtlWorkerProtocol.readHandshake(input(hello), true, true), start(snapshot, hash));
        return protocol;
    }

    private static ObjectNode result(ObjectNode snapshot, String hash, long seq) {
        ObjectNode result = JSON.createObjectNode().put("protocolVersion", 1).put("type", "RESULT")
                .put("runId", RUN).put("generation", 2L).put("snapshotHash", hash).put("nonce", NONCE)
                .put("seq", seq).put("status", "FAILED").put("code", "INVALID_VALUE")
                .put("targetState", "NOT_STARTED").put("readRows", 0).put("batchedRows", 0)
                .put("valueBytes", 0).put("elapsedMillis", 1);
        result.set("diagnostics", diagnostics(snapshot));
        result.set("rejectArtifact", JSON.createObjectNode().put("schemaVersion", 1)
                .put("status", "NOT_PUBLISHED").putNull("artifact"));
        return result;
    }

    private static ObjectNode diagnostics(ObjectNode snapshot) {
        ObjectNode result = JSON.createObjectNode().put("version", 1).put("eventsTruncated", false);
        ArrayNode nodes = result.putArray("nodes");
        for (JsonNode node : snapshot.at("/definition/nodes"))
            nodes.addObject().put("nodeId", node.path("id").asText()).put("kind", node.path("kind").asText())
                    .put("input", 0).put("output", 0).put("dropped", 0).put("rejected", 0).putNull("error");
        result.putArray("events"); return result;
    }

    private static ObjectNode start(ObjectNode snapshot, String hash) {
        ObjectNode start = JSON.createObjectNode().put("protocolVersion", 1).put("type", "START").put("runId", RUN)
                .put("generation", 2L).put("snapshotHash", hash).put("nonce", NONCE)
                .put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
        start.set("snapshot", snapshot.deepCopy());
        return start;
    }

    private static ObjectNode hello(KeyPair key) {
        return JSON.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
    }
    private static String hash(JsonNode value) { return EtlJdbcCompiler.hash(EtlGraphContract.canonical(value).toString()); }
    private static ByteArrayInputStream input(ObjectNode value) { return new ByteArrayInputStream((value.toString() + "\n").getBytes(StandardCharsets.UTF_8)); }
    private static String repeat(char value, int count) { char[] chars = new char[count]; java.util.Arrays.fill(chars, value); return new String(chars); }
}
