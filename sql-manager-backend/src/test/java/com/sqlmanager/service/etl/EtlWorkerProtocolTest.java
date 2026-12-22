package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.*;

class EtlWorkerProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String HASH = repeat('a', 64);
    private static final String NONCE = repeat('b', 64);

    @Test
    void fileOutputAllowsArtifactOnlyOnAfterCommit() throws Exception {
        EtlWorkerProtocol file = new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, true);
        ObjectNode artifact = EtlFileOutputTestSupport.descriptor(EtlFileOutputTestSupport.snapshot());
        ObjectNode after = frame(1).put("type", "AFTER_COMMIT").set("artifact", artifact);
        assertEquals("AFTER_COMMIT", file.read(input(after.toString())).path("type").asText());
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, true)
                .read(input(frame(1).put("type", "MAY_WRITE").set("artifact", artifact).toString())));
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2L, HASH, NONCE)
                .read(input(after.toString())));
    }

    @Test void identityBoundFramesAndAcknowledgementsKeepExactSequence() throws Exception {
        EtlWorkerProtocol protocol = protocol();
        ObjectNode frame = protocol.read(input(frame(1).toString()));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        protocol.acknowledge(frame, "ACKNOWLEDGED", output);
        ObjectNode ack = (ObjectNode) JSON.readTree(output.toByteArray());
        assertEquals("ACK", ack.path("type").textValue());
        assertEquals(NONCE, ack.path("nonce").textValue());
        assertEquals(HASH, ack.path("snapshotHash").textValue());
        assertEquals(1, ack.path("seq").intValue());
        assertEquals(2, protocol.read(input(frame(2).toString())).path("seq").intValue());
        assertThrows(IOException.class, () -> protocol.read(input(frame(2).toString())));
    }

    @ParameterizedTest @ValueSource(strings = {"runId", "snapshotHash", "nonce", "type"})
    void rejectsWrongIdentityOrEventType(String field) {
        assertThrows(IOException.class, () -> protocol().read(input(frame(1).put(field, "other").toString())));
    }

    @ParameterizedTest @ValueSource(strings = {"generation", "protocolVersion", "seq"})
    void rejectsWrongOrNonIntegralControlNumbers(String field) {
        assertThrows(IOException.class, () -> protocol().read(input(frame(1).put(field, 99).toString())));
        assertThrows(IOException.class, () -> protocol().read(input(frame(1).put(field, "1").toString())));
    }

    @Test void rejectsDuplicateKeysUnknownFieldsInvalidUtf8AndTrailingRoots() {
        String valid = frame(1).toString();
        assertThrows(IOException.class, () -> protocol().read(input(valid.substring(0, valid.length() - 1) + ",\"seq\":1}")));
        assertThrows(IOException.class, () -> protocol().read(input(frame(1).put("password", "never-accepted").toString())));
        assertThrows(IOException.class, () -> protocol().read(input(valid + " {}")));
        assertThrows(IOException.class, () -> protocol().read(new ByteArrayInputStream(new byte[]{'{', (byte) 0xc3, (byte) 0x28, '}', '\n'})));
    }

    @Test void eofIsNotACompleteFrameAndTheByteLimitIsEnforced() {
        assertThrows(IOException.class, () -> protocol().read(new ByteArrayInputStream(frame(1).toString().getBytes(StandardCharsets.UTF_8))));
        assertThrows(IOException.class, () -> protocol().read(input(repeat(' ', EtlWorkerProtocol.FRAME_BYTES + 1))));
        assertNull(assertDoesNotThrow(() -> protocol().read(new ByteArrayInputStream(new byte[0]))));
    }

    private static EtlWorkerProtocol incremental() {
        return new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, null, 0, null, true);
    }

    @Test void successfulEmptyIncrementHasNoNewCursor() throws Exception {
        ObjectNode empty = result("SUCCEEDED", "NONE", "COMMITTED").put("readRows", 0).put("batchedRows", 0);
        assertFalse(incremental().read(input(empty.toString())).has("watermark"));
        assertThrows(IOException.class, () -> incremental().read(input(empty.putNull("watermark").toString())));
    }

    @Test void failedIncrementDoesNotRequireACursor() throws Exception {
        ObjectNode failed = result("FAILED", "READ_FAILED", "ROLLED_BACK");
        assertFalse(incremental().read(input(failed.toString())).has("watermark"));
    }

    @Test void nonemptyIncrementStillRequiresCursorEvenAfterFiltering() throws Exception {
        ObjectNode filtered = result("SUCCEEDED", "NONE", "COMMITTED").put("batchedRows", 0);
        assertThrows(IOException.class, () -> incremental().read(input(filtered.toString())));
        ObjectNode cursor = filtered.putObject("watermark");
        cursor.putArray("cols").add("id");
        cursor.putArray("typeTags").add("INT64");
        cursor.putArray("values").add(3);
        assertEquals(3, incremental().read(input(filtered.toString())).at("/watermark/values/0").asInt());
        assertThrows(IOException.class, () -> protocol().read(input(filtered.toString())));
    }

    @Test void validatesResultStatusCodeTargetAndCountersTogether() throws Exception {
        ObjectNode success = result("SUCCEEDED", "NONE", "COMMITTED");
        assertNotNull(protocol().read(input(success.toString())));
        assertThrows(IOException.class, () -> protocol().read(input(success.deepCopy().put("targetState", "NOT_STARTED").toString())));
        assertThrows(IOException.class, () -> protocol().read(input(success.deepCopy().put("code", "UNKNOWN_ENUM").toString())));
        assertThrows(IOException.class, () -> protocol().read(input(success.deepCopy().put("batchedRows", 4).toString())));
        assertThrows(IOException.class, () -> protocol().read(input(success.deepCopy().put("valueBytes", -1).toString())));
        assertNotNull(protocol().read(input(result("FAILED", "INVALID_CONNECTION", "NOT_STARTED").toString())));
        assertNotNull(protocol().read(input(result("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN").toString())));
        assertThrows(IOException.class, () -> protocol().read(input(result("FAILED", "COMMIT_FAILED", "UNKNOWN").toString())));
    }

    @Test void cardinalityExpectationIsTwoForJoinDagAndZeroForLookupOrLegacyDags() {
        assertEquals(2, EtlWorkerProtocol.cardinalityExpectation(capability("file-dag-v4")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(capability("file-dag-v3")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(capability("file-dag-v2")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(capability("file-dag-v1")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(capability("file-chain-v5")));
        assertEquals(2, EtlWorkerProtocol.cardinalityExpectation(capability("file-dag-v6")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(null));
    }

    @Test void multiSinkCommitBoundariesCarryTheSinkNodeIdInAscendingOrder() throws Exception {
        EtlWorkerProtocol protocol = multi();
        assertTrue(protocol.multiSink());
        assertFalse(new EtlWorkerProtocol(RUN, 2L, HASH, NONCE).multiSink());
        // Missing or unknown sink identity is a protocol failure.
        assertThrows(IOException.class, () -> protocol.read(input(frame(1).put("type", "BEFORE_COMMIT").toString())));
        assertThrows(IOException.class, () -> protocol.read(input(frame(1).put("type", "BEFORE_COMMIT")
                .put("sinkNodeId", "sink_c").toString())));
        // Out of order: the second sink cannot enter its boundary first.
        assertThrows(IOException.class, () -> protocol.read(input(frame(1).put("type", "BEFORE_COMMIT")
                .put("sinkNodeId", "sink_b").toString())));
        assertEquals("sink_a", protocol.read(input(frame(1).put("type", "BEFORE_COMMIT")
                .put("sinkNodeId", "sink_a").toString())).path("sinkNodeId").asText());
        assertNotNull(protocol.read(input(frame(2).put("type", "AFTER_COMMIT").put("sinkNodeId", "sink_a").toString())));
        assertNotNull(protocol.read(input(frame(3).put("type", "BEFORE_COMMIT").put("sinkNodeId", "sink_b").toString())));
        assertNotNull(protocol.read(input(frame(4).put("type", "AFTER_COMMIT").put("sinkNodeId", "sink_b").toString())));
        // A single-sink protocol keeps the seven-field boundary and rejects the eighth field.
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2L, HASH, NONCE)
                .read(input(frame(1).put("type", "AFTER_COMMIT").put("sinkNodeId", "sink_a").toString())));
    }

    @Test void multiSinkResultRequiresAValidatedSinkSection() throws Exception {
        assertNotNull(multi().read(input(multiResult().toString())));
        assertNotNull(multi().read(input(multiResult().put("targetState", "PARTIALLY_COMMITTED")
                .put("status", "FAILED").put("code", "WRITE_FAILED")
                .set("sinks", sinkSection("SUCCEEDED", "COMMITTED", "FAILED", "ROLLED_BACK")).toString())));
        List<ObjectNode> invalid = new ArrayList<>();
        invalid.add(withoutSinks(multiResult()));
        invalid.add(multiResult().deepCopy().set("sinks", sinkSection("SUCCEEDED", "COMMITTED")));
        invalid.add(multiResult().deepCopy().set("sinks", sinkSection("SUCCEEDED", "COMMITTED", "SUCCEEDED", "COMMITTED",
                "SUCCEEDED", "COMMITTED", "SUCCEEDED", "COMMITTED", "SUCCEEDED", "COMMITTED")));
        invalid.add(entryRemoved(multiResult(), "valueBytes"));
        invalid.add(entryAdded(multiResult()));
        invalid.add(multiResult().deepCopy().set("sinks", sinkSection("SUCCEEDED", "ROLLED_BACK", "SUCCEEDED", "COMMITTED")));
        invalid.add(multiResult().deepCopy().set("sinks", sinkSection("FAILED", "NOT_STARTED", "SUCCEEDED", "COMMITTED")));
        invalid.add(notStartedWithCounters(multiResult()));
        invalid.add(negativeCounter(multiResult()));
        invalid.add(multiResult().deepCopy().put("readRows", 7));
        for (ObjectNode candidate : invalid) {
            assertThrows(IOException.class, () -> multi().read(input(candidate.toString())));
        }
    }

    @Test void versionTwoResultAdmitsExpansionWithoutTheBatchedRowsCeiling() throws Exception {
        ObjectNode expansion = result("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 1).put("batchedRows", 9).put("cardinalityVersion", 2);
        assertDoesNotThrow(() -> EtlWorkerProtocol.validateResult(expansion, 2));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion.deepCopy().remove("cardinalityVersion"), 2));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion.deepCopy().put("cardinalityVersion", 1), 2));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion, 1));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion, 0));
        EtlWorkerProtocol v4 = new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, (EtlArtifactFormat) null, 2);
        assertNotNull(v4.read(input(expansion.toString())));
        assertEquals(9, v4.read(input(result("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 1).put("batchedRows", 9).put("cardinalityVersion", 2).put("seq", 2).toString())).path("batchedRows").longValue());
    }

    @Test void sevenFieldSummaryStillCarriesNoCardinalityVersion() {
        ObjectNode frame = result("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 3).put("batchedRows", 3).put("cardinalityVersion", 2);
        ObjectNode summary = EtlResultSummary.fromFrame(frame);
        assertEquals(7, summary.size());
        assertFalse(summary.has("cardinalityVersion"));
    }

    @Test void sealsCredentialsWithFreshKeysAndAuthenticatedExecutionIdentity() throws Exception {
        KeyPair worker = keyPair(2048, RSAKeyGenParameterSpec.F4);
        ObjectNode start = frame(1).put("type", "START");
        start.remove("seq");
        start.set("snapshot", JSON.createObjectNode());
        start.putArray("connections").addObject().put("id", 7L).put("url", "jdbc:mysql://fixture/etl")
                .put("username", "synthetic-user").put("password", "synthetic-control-password");
        ObjectNode sealed = EtlWorkerProtocol.sealStart(start,
                EtlWorkerProtocol.readHello(input(hello(worker).toString())), new SecureRandom());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        EtlWorkerProtocol.write(sealed, EtlWorkerProtocol.START_BYTES, output);
        String wire = new String(output.toByteArray(), StandardCharsets.UTF_8);
        assertFalse(wire.contains("synthetic-control-password"));
        assertFalse(wire.contains("synthetic-user"));
        assertFalse(wire.contains("jdbc:mysql:"));
        assertFalse(sealed.has("connections"));
        assertTrue(sealed.has("sealedConnections"));
        assertEquals(JSON.readTree(JSON.writeValueAsBytes(start.get("connections"))),
                decrypt(sealed, worker.getPrivate()).get("connections"));
        assertTrue(start.has("connections"));
        ObjectNode again = EtlWorkerProtocol.sealStart(start, worker.getPublic(), new SecureRandom());
        assertNotEquals(sealed.path("sealedConnections").path("iv"), again.path("sealedConnections").path("iv"));
        assertNotEquals(sealed.path("sealedConnections").path("wrappedKey"), again.path("sealedConnections").path("wrappedKey"));
        assertNotEquals(sealed.path("sealedConnections").path("ciphertext"), again.path("sealedConnections").path("ciphertext"));
        assertThrows(javax.crypto.AEADBadTagException.class,
                () -> decrypt(sealed.deepCopy().put("generation", 3L), worker.getPrivate()));
    }

    @Test void helloRejectsDowngradeMixedFieldsMalformedAndNonconformingKeys() throws Exception {
        ObjectNode valid = hello(keyPair(2048, RSAKeyGenParameterSpec.F4));
        assertNotNull(EtlWorkerProtocol.readHello(input(valid.toString())));
        List<ObjectNode> invalid = new ArrayList<>();
        invalid.add(valid.deepCopy().put("protocolVersion", 2));
        invalid.add(valid.deepCopy().put("protocolVersion", "1"));
        invalid.add(valid.deepCopy().put("type", "START"));
        invalid.add(valid.deepCopy().put("keyAlgorithm", "RSA"));
        invalid.add(valid.deepCopy().put("keyBits", 1024));
        invalid.add(valid.deepCopy().put("publicKey", "not-base64"));
        invalid.add(valid.deepCopy().put("publicKey", valid.path("publicKey").asText() + "="));
        invalid.add(valid.deepCopy().put("password", "must-not-accept"));
        invalid.add(hello(keyPair(1024, RSAKeyGenParameterSpec.F4)));
        invalid.add(hello(keyPair(2048, java.math.BigInteger.valueOf(3))));
        ObjectNode missing = valid.deepCopy();
        missing.remove("publicKey");
        invalid.add(missing);
        for (ObjectNode candidate : invalid) {
            assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(input(candidate.toString())));
        }
        String text = valid.toString();
        assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(input(text + " {}")));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(input(text.substring(0, text.length() - 1) + ",\"type\":\"HELLO\"}")));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.readHello(input(repeat(' ', EtlWorkerProtocol.FRAME_BYTES + 1))));
    }

    private static KeyPair keyPair(int bits, java.math.BigInteger exponent) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(bits, exponent));
        return generator.generateKeyPair();
    }

    private static ObjectNode hello(KeyPair key) {
        return JSON.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
    }

    private static ObjectNode decrypt(ObjectNode frame, PrivateKey key) throws Exception {
        Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
        wrapping.init(Cipher.DECRYPT_MODE, key,
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] contentKey = wrapping.doFinal(Base64.getDecoder().decode(frame.path("sealedConnections").path("wrappedKey").asText()));
        try {
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.DECRYPT_MODE, new SecretKeySpec(contentKey, "AES"),
                    new GCMParameterSpec(128, Base64.getDecoder().decode(frame.path("sealedConnections").path("iv").asText())));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                for (String name : new String[]{"runId", "generation", "snapshotHash", "nonce"}) {
                    byte[] field = frame.path(name).asText().getBytes(StandardCharsets.UTF_8);
                    output.writeInt(field.length);
                    output.write(field);
                }
            }
            content.updateAAD(bytes.toByteArray());
            return (ObjectNode) JSON.readTree(content.doFinal(Base64.getDecoder().decode(frame.path("sealedConnections").path("ciphertext").asText())));
        } finally {
            java.util.Arrays.fill(contentKey, (byte) 0);
        }
    }

    static ObjectNode frame(long sequence) {
        return JSON.createObjectNode().put("protocolVersion", 1).put("type", "MAY_WRITE").put("runId", RUN)
                .put("generation", 2).put("snapshotHash", HASH).put("nonce", NONCE).put("seq", sequence);
    }
    private static ObjectNode result(String status, String code, String target) {
        return frame(1).put("type", "RESULT").put("status", status).put("code", code).put("targetState", target)
                .put("readRows", 3).put("batchedRows", 3).put("valueBytes", 10).put("elapsedMillis", 5);
    }
    private static EtlWorkerProtocol protocol() { return new EtlWorkerProtocol(RUN, 2, HASH, NONCE); }

    private static EtlWorkerProtocol multi() {
        return new EtlWorkerProtocol(RUN, 2, HASH, NONCE, (EtlArtifactFormat) null, 2,
                java.util.Arrays.asList("sink_a", "sink_b"));
    }

    private static ObjectNode multiResult() {
        return frame(1).put("type", "RESULT").put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 6).put("batchedRows", 6)
                .put("valueBytes", 20).put("elapsedMillis", 5).put("cardinalityVersion", 2)
                .set("sinks", sinkSection("SUCCEEDED", "COMMITTED", "SUCCEEDED", "COMMITTED"));
    }

    /** Two strings per sink: status and targetState. */
    private static ArrayNode sinkSection(String... pairs) {
        ArrayNode sinks = JSON.createArrayNode();
        for (int index = 0; index < pairs.length; index += 2) {
            String status = pairs[index];
            String target = pairs[index + 1];
            String code = "SUCCEEDED".equals(status) ? "NONE"
                    : "FAILED".equals(status) ? "WRITE_FAILED"
                    : "COMMIT_OUTCOME_UNKNOWN".equals(status) ? "COMMIT_FAILED" : "NONE";
            sinks.addObject().put("nodeId", "sink_" + (char) ('a' + index / 2)).put("status", status)
                    .put("code", code).put("targetState", target).put("readRows", 3L)
                    .put("batchedRows", 3L).put("valueBytes", 10L).put("elapsedMillis", 5L);
        }
        return sinks;
    }

    private static ObjectNode withoutSinks(ObjectNode frame) {
        frame.remove("sinks");
        return frame;
    }

    private static ObjectNode entryRemoved(ObjectNode frame, String field) {
        ((ObjectNode) frame.at("/sinks/0")).remove(field);
        return frame;
    }

    private static ObjectNode entryAdded(ObjectNode frame) {
        ((ObjectNode) frame.at("/sinks/0")).put("extra", true);
        return frame;
    }

    private static ObjectNode notStartedWithCounters(ObjectNode frame) {
        ((ObjectNode) frame.at("/sinks/1")).put("status", "NOT_STARTED").put("targetState", "NOT_STARTED").put("code", "NONE");
        return frame;
    }

    private static ObjectNode negativeCounter(ObjectNode frame) {
        ((ObjectNode) frame.at("/sinks/0")).put("readRows", -1);
        return frame;
    }

    private static ObjectNode capability(String value) { return JSON.createObjectNode().put("capabilityVersion", value); }
    private static ByteArrayInputStream input(String text) { return new ByteArrayInputStream((text + "\n").getBytes(StandardCharsets.UTF_8)); }
    private static String repeat(char value, int count) { char[] chars = new char[count]; java.util.Arrays.fill(chars, value); return new String(chars); }
}
