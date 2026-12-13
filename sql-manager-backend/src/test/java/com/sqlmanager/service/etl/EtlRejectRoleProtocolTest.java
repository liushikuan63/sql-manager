package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class EtlRejectRoleProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String NONCE = repeat("b", 64);

    @Test void selectedRolesShareGlobalSequenceWithOtherEventsAndCarryOnlyThePinnedDescriptor() throws Exception {
        Fixture f = new Fixture();
        EtlWorkerProtocol protocol = f.selected();
        assertEquals(1L, protocol.read(input(f.event("MAY_WRITE", 1).toString())).path("seq").longValue());
        ObjectNode permit = protocol.read(input(f.role("REJECT_PUBLISH", 2).toString()));
        assertEquals(8, permit.size()); assertCanonicalEquals(f.descriptor, permit.get("artifact"));
        ObjectNode fact = protocol.read(input(f.role("REJECT_PUBLISHED", 3).toString()));
        assertEquals(3L, fact.path("seq").longValue());
        assertEquals(4L, protocol.read(input(f.event("BEFORE_COMMIT", 4).toString())).path("seq").longValue());
        ByteArrayOutputStream ack = new ByteArrayOutputStream(); protocol.acknowledge(fact, "ACKNOWLEDGED", ack);
        assertEquals(3L, JSON.readTree(ack.toByteArray()).path("seq").longValue());
    }

    @Test void unselectedAndDiagnosticsOnlyProtocolsRejectRolesWithoutSpendingSequence() throws Exception {
        Fixture f = new Fixture();
        for (boolean diagnostics : new boolean[]{false, true}) {
            EtlWorkerProtocol protocol = f.legacy(); if (diagnostics) protocol.enableDiagnostics(f.snapshot);
            assertThrows(IOException.class, () -> protocol.read(input(f.role("REJECT_PUBLISH", 1).toString())));
            assertEquals(1L, protocol.read(input(f.event("MAY_WRITE", 1).toString())).path("seq").longValue());
        }
    }

    @Test void wrongIdentityTypeShapeSequenceOrDescriptorNeverConsumesTheRejectedSequence() throws Exception {
        Fixture f = new Fixture();
        for (Consumer<ObjectNode> change : Arrays.<Consumer<ObjectNode>>asList(
                n -> n.put("runId", "10000000-0000-0000-0000-000000000002"),
                n -> n.put("generation", 3), n -> n.put("snapshotHash", repeat("e", 64)),
                n -> n.put("nonce", repeat("f", 64)), n -> n.put("seq", 2),
                n -> n.put("protocolVersion", 2), n -> n.put("type", "REJECT_FUTURE"),
                n -> n.put("extra", true), n -> n.remove("artifact"),
                n -> ((ObjectNode) n.get("artifact")).put("mainArtifactId", repeat("e", 64)),
                n -> ((ObjectNode) n.get("artifact")).put("rowCount", 1),
                n -> ((ObjectNode) n.get("artifact")).put("extra", true))) {
            EtlWorkerProtocol protocol = f.selected(); ObjectNode bad = f.role("REJECT_PUBLISH", 1); change.accept(bad);
            assertThrows(IOException.class, () -> protocol.read(input(bad.toString())));
            assertEquals(1L, protocol.read(input(f.role("REJECT_PUBLISH", 1).toString())).path("seq").longValue());
        }
    }

    @Test void rawRoleBudgetsAreEnforcedBeforeDescriptorNormalization() throws Exception {
        Fixture f = new Fixture(); String compact = f.role("REJECT_PUBLISH", 1).toString();
        String descriptor = f.descriptor.toString();
        String exact = compact.replace(descriptor, padObject(descriptor, 4096));
        assertCanonicalEquals(f.descriptor, f.selected().read(input(exact)).get("artifact"));
        EtlWorkerProtocol retry = f.selected();
        assertThrows(IOException.class, () -> retry.read(input(compact.replace(descriptor, padObject(descriptor, 4097)))));
        assertEquals(1L, retry.read(input(compact)).path("seq").longValue());
        int envelope = bytes(compact).length - bytes(descriptor).length;
        assertNotNull(f.selected().read(input(repeat(" ", 1024 - envelope) + compact)));
        assertThrows(IOException.class, () -> f.selected().read(input(repeat(" ", 1025 - envelope) + compact)));
        assertNotNull(f.selected().read(input(compact.replace("\"artifact\":", "\"\\u0061rtifact\":"))));
    }

    @Test void selectedSealingAuthenticatesEveryClearStartFieldAndLegacyAadRemainsFourIdentities() throws Exception {
        Fixture f = new Fixture(); KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ObjectNode plain = f.start.deepCopy(); plain.putArray("connections");
        plain.putObject("file").put("root", "/fixture/input");
        plain.putObject("output").put("root", "/fixture/output").put("artifactId", "main");
        plain.putObject("rejectOutput").put("root", "/fixture/output").put("artifactId", "reject");
        ObjectNode sealed = EtlWorkerProtocol.sealStart(plain, keys.getPublic(), new SecureRandom());
        assertEquals(plain.get("connections"), decrypt(sealed, keys, true).get("connections"));
        assertThrows(javax.crypto.AEADBadTagException.class, () -> decrypt(sealed, keys, false));
        for (Consumer<ObjectNode> change : Arrays.<Consumer<ObjectNode>>asList(
                n -> ((ObjectNode) n.get("file")).put("root", "/changed/input"),
                n -> ((ObjectNode) n.get("output")).put("artifactId", "changed"),
                n -> ((ObjectNode) n.get("rejectOutput")).put("artifactId", "changed"),
                n -> n.remove("rejectArtifactVersion"), n -> n.put("diagnosticsVersion", 2),
                n -> ((ObjectNode) n.get("snapshot")).put("extra", true))) {
            ObjectNode tampered = sealed.deepCopy(); change.accept(tampered);
            assertThrows(javax.crypto.AEADBadTagException.class, () -> decrypt(tampered, keys, true));
        }
        ObjectNode legacy = plain.deepCopy(); legacy.remove("rejectArtifactVersion");
        ObjectNode oldWire = EtlWorkerProtocol.sealStart(legacy, keys.getPublic(), new SecureRandom());
        assertEquals(legacy.get("connections"), decrypt(oldWire, keys, false).get("connections"));
    }

    private static ObjectNode decrypt(ObjectNode frame, KeyPair key, boolean selected) throws Exception {
        JsonNode sealed = frame.get("sealedConnections");
        Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
        wrapping.init(Cipher.DECRYPT_MODE, key.getPrivate(), new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] contentKey = wrapping.doFinal(Base64.getDecoder().decode(sealed.path("wrappedKey").textValue()));
        try {
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.DECRYPT_MODE, new SecretKeySpec(contentKey, "AES"), new GCMParameterSpec(128, Base64.getDecoder().decode(sealed.path("iv").textValue())));
            ByteArrayOutputStream aad = new ByteArrayOutputStream();
            try (DataOutputStream data = new DataOutputStream(aad)) {
                for (String field : new String[]{"runId", "generation", "snapshotHash", "nonce"}) writeValue(data, frame.path(field).asText());
                if (selected) {
                    ObjectNode clear = frame.deepCopy(); clear.remove("connections"); clear.remove("sealedConnections");
                    writeValue(data, "etl-reject-start-v1\0" + EtlGraphContract.canonical(clear).toString());
                }
            }
            content.updateAAD(aad.toByteArray());
            return (ObjectNode) JSON.readTree(content.doFinal(Base64.getDecoder().decode(sealed.path("ciphertext").textValue())));
        } finally { Arrays.fill(contentKey, (byte) 0); }
    }

    private static void assertCanonicalEquals(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(), EtlGraphContract.canonical(actual).toString());
    }

    private static void writeValue(DataOutputStream data, String value) throws IOException { byte[] raw = bytes(value); data.writeInt(raw.length); data.write(raw); }
    private static String padObject(String object, int length) { return object.substring(0, object.length() - 1) + repeat(" ", length - bytes(object).length) + "}"; }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static ByteArrayInputStream input(String text) { return new ByteArrayInputStream(bytes(text + "\n")); }
    private static String repeat(String value, int count) { StringBuilder out = new StringBuilder(); for (int i = 0; i < count; i++) out.append(value); return out.toString(); }

    private static final class Fixture {
        final ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        final String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
        final ObjectNode start = JSON.createObjectNode().put("protocolVersion", 1).put("type", "START")
                .put("runId", RUN).put("generation", 2L).put("snapshotHash", hash).put("nonce", NONCE)
                .put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
        final ObjectNode descriptor = EtlRejectSnapshotContract.derive(snapshot, RUN, 2L, hash).identity()
                .put("rowCount", 0L).put("sizeBytes", 0L).put("sha256", EtlJdbcCompiler.hash(""));
        final EtlWorkerProtocol.Handshake hello;
        Fixture() throws Exception {
            start.set("snapshot", snapshot.deepCopy());
            KeyPair key = KeyPairGenerator.getInstance("RSA").generateKeyPair();
            ObjectNode frame = JSON.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                    .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                    .put("publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
            frame.putArray("diagnosticsVersions").add(1); frame.putArray("rejectArtifactVersions").add(1);
            hello = EtlWorkerProtocol.readHandshake(input(frame.toString()), true, true);
        }
        EtlWorkerProtocol legacy() { return new EtlWorkerProtocol(RUN, 2L, hash, NONCE); }
        EtlWorkerProtocol selected() throws Exception { EtlWorkerProtocol protocol = legacy(); protocol.enableDiagnostics(snapshot); protocol.enableRejectArtifact(hello, start); return protocol; }
        ObjectNode event(String type, long seq) { return JSON.createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", RUN).put("generation", 2L).put("snapshotHash", hash).put("nonce", NONCE).put("seq", seq); }
        ObjectNode role(String type, long seq) { return event(type, seq).set("artifact", descriptor.deepCopy()); }
    }
}
