package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** No generated toString: a START contains short-lived credentials and a private nonce. */
final class WorkerStart {
    final String runId;
    final long generation;
    final String snapshotHash;
    final String nonce;
    final SnapshotPlan plan;
    final FileSnapshotPlan filePlan;
    final String fileRoot;
    final HttpSnapshotPlan httpPlan;
    final HttpEndpointPolicy httpPolicy;
    final JdbcChainSnapshotPlan jdbcChainPlan;
    final FileDagSnapshotPlan fileDagPlan;
    final Map<String, String> fileDagRoots;
    final FileOutputSnapshotPlan fileOutputPlan;
    final String fileOutputRoot;
    final String fileOutputArtifactId;
    final JdbcFileOutputSnapshotPlan jdbcFileOutputPlan;
    final String jdbcFileOutputRoot;
    final String jdbcFileOutputArtifactId;
    final Map<Long, Credentials> connections;
    final int diagnosticsVersion;
    final NodeMetrics metrics;
    final RejectFileOutputSnapshotPlan rejectExecutionPlan;
    final RejectArtifactPlan rejectArtifactPlan;
    final String rejectFileRoot;
    final String rejectOutputRoot;
    final int rejectArtifactVersion;
    final PreviewSnapshotPlan previewPlan;
    final int previewVersion;
    /**
     * RESULT-frame cardinality protocol version, derived from the admitted snapshot's capability
     * (never caller-asserted). 0 means the optional field must be absent.
     */
    final int cardinalityVersion;

    private WorkerStart(String runId, long generation, String snapshotHash, String nonce,
                        SnapshotPlan plan, FileSnapshotPlan filePlan, String fileRoot,
                        HttpSnapshotPlan httpPlan, HttpEndpointPolicy httpPolicy, JdbcChainSnapshotPlan jdbcChainPlan,
                        FileDagSnapshotPlan fileDagPlan, Map<String, String> fileDagRoots,
                        FileOutputSnapshotPlan fileOutputPlan, String fileOutputRoot, String fileOutputArtifactId,
                        JdbcFileOutputSnapshotPlan jdbcFileOutputPlan, String jdbcFileOutputRoot,
                        String jdbcFileOutputArtifactId,
                        Map<Long, Credentials> connections, int diagnosticsVersion, NodeMetrics metrics,
                        RejectFileOutputSnapshotPlan rejectExecutionPlan, RejectArtifactPlan rejectArtifactPlan,
                        String rejectFileRoot, String rejectOutputRoot, int rejectArtifactVersion) {
        this(runId, generation, snapshotHash, nonce, plan, filePlan, fileRoot, httpPlan, httpPolicy,
                jdbcChainPlan, fileDagPlan, fileDagRoots, fileOutputPlan, fileOutputRoot, fileOutputArtifactId,
                jdbcFileOutputPlan, jdbcFileOutputRoot, jdbcFileOutputArtifactId, connections, diagnosticsVersion,
                metrics, rejectExecutionPlan, rejectArtifactPlan, rejectFileRoot, rejectOutputRoot,
                rejectArtifactVersion, null, 0, 0);
    }

    private WorkerStart(String runId, long generation, String snapshotHash, String nonce,
                        SnapshotPlan plan, FileSnapshotPlan filePlan, String fileRoot,
                        HttpSnapshotPlan httpPlan, HttpEndpointPolicy httpPolicy, JdbcChainSnapshotPlan jdbcChainPlan,
                        FileDagSnapshotPlan fileDagPlan, Map<String, String> fileDagRoots,
                        FileOutputSnapshotPlan fileOutputPlan, String fileOutputRoot, String fileOutputArtifactId,
                        JdbcFileOutputSnapshotPlan jdbcFileOutputPlan, String jdbcFileOutputRoot,
                        String jdbcFileOutputArtifactId,
                        Map<Long, Credentials> connections, int diagnosticsVersion, NodeMetrics metrics,
                        RejectFileOutputSnapshotPlan rejectExecutionPlan, RejectArtifactPlan rejectArtifactPlan,
                        String rejectFileRoot, String rejectOutputRoot, int rejectArtifactVersion,
                        PreviewSnapshotPlan previewPlan, int previewVersion, int cardinalityVersion) {
        this.runId = runId; this.generation = generation; this.snapshotHash = snapshotHash;
        this.nonce = nonce; this.plan = plan; this.filePlan = filePlan; this.fileRoot = fileRoot;
        this.httpPlan = httpPlan; this.httpPolicy = httpPolicy; this.jdbcChainPlan = jdbcChainPlan;
        this.fileDagPlan = fileDagPlan; this.fileDagRoots = fileDagRoots;
        this.fileOutputPlan = fileOutputPlan; this.fileOutputRoot = fileOutputRoot; this.fileOutputArtifactId = fileOutputArtifactId;
        this.jdbcFileOutputPlan = jdbcFileOutputPlan; this.jdbcFileOutputRoot = jdbcFileOutputRoot;
        this.jdbcFileOutputArtifactId = jdbcFileOutputArtifactId;
        this.connections = Map.copyOf(connections);
        this.diagnosticsVersion = diagnosticsVersion;
        this.metrics = metrics;
        this.rejectExecutionPlan = rejectExecutionPlan;
        this.rejectArtifactPlan = rejectArtifactPlan;
        this.rejectFileRoot = rejectFileRoot;
        this.rejectOutputRoot = rejectOutputRoot;
        this.rejectArtifactVersion = rejectArtifactVersion;
        this.previewPlan = previewPlan;
        this.previewVersion = previewVersion;
        this.cardinalityVersion = cardinalityVersion;
    }

    static KeyPair newHandshakeKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    static ObjectNode hello(PublicKey key) throws IOException {
        return hello(key, false);
    }

    static ObjectNode hello(PublicKey key, boolean diagnosticsRequested) throws IOException {
        return hello(key, diagnosticsRequested, false);
    }

    static ObjectNode hello(PublicKey key, boolean diagnosticsRequested, boolean rejectRequested) throws IOException {
        return hello(key, diagnosticsRequested, rejectRequested, false);
    }

    static ObjectNode hello(PublicKey key, boolean diagnosticsRequested, boolean rejectRequested,
                            boolean previewRequested) throws IOException {
        if ((rejectRequested && !diagnosticsRequested)
                || (previewRequested && (!diagnosticsRequested || rejectRequested))) throw WorkerJson.invalid();
        if (!(key instanceof RSAPublicKey)) throw WorkerJson.invalid();
        RSAPublicKey rsa = (RSAPublicKey) key;
        if (rsa.getModulus().bitLength() != 2048 || !rsa.getPublicExponent().equals(java.math.BigInteger.valueOf(65537))) {
            throw WorkerJson.invalid();
        }
        ObjectNode result = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", Base64.getEncoder().encodeToString(key.getEncoded()));
        if (diagnosticsRequested) result.putArray("diagnosticsVersions").add(NodeMetrics.VERSION);
        if (rejectRequested) result.putArray("rejectArtifactVersions").add(RejectArtifactObservation.VERSION);
        if (previewRequested) result.putArray("previewVersions").add(PreviewSnapshotPlan.VERSION);
        return result;
    }

    static WorkerStart parseSealed(ObjectNode frame, PrivateKey workerKey) throws IOException {
        return parseSealed(frame, workerKey, false);
    }

    static WorkerStart parseSealed(ObjectNode frame, PrivateKey workerKey, boolean diagnosticsOffered) throws IOException {
        return parseSealed(frame, workerKey, diagnosticsOffered, false);
    }

    static WorkerStart parseSealed(ObjectNode frame, PrivateKey workerKey, boolean diagnosticsOffered,
                                   boolean rejectOffered) throws IOException {
        return parseSealed(frame, workerKey, diagnosticsOffered, rejectOffered, false);
    }

    static WorkerStart parseSealed(ObjectNode frame, PrivateKey workerKey, boolean diagnosticsOffered,
                                   boolean rejectOffered, boolean previewOffered) throws IOException {
        if (previewOffered && (!diagnosticsOffered || rejectOffered)) throw WorkerJson.invalid();
        ObjectNode authenticatedStart = frame;
        boolean previewSelected = previewSelection(frame, diagnosticsOffered, previewOffered);
        if (previewSelected && frame.has("rejectArtifactVersion")) throw WorkerJson.invalid();
        RejectProtocolContext selection = previewSelected ? null : rejectSelection(frame, diagnosticsOffered, rejectOffered);
        WorkerStart selected = selection == null ? null : parseReject(frame, selection, true);
        int diagnosticsVersion = diagnosticsVersion(frame, diagnosticsOffered);
        if (previewSelected && diagnosticsVersion != NodeMetrics.VERSION) throw WorkerJson.invalid();
        if (!previewSelected && (frame.has("previewVersion")
                || PreviewSnapshotPlan.supports(WorkerJson.object(frame, "snapshot").path("capabilityVersion").asText()))) {
            throw WorkerJson.invalid();
        }
        if (diagnosticsVersion != 0 && selected == null && !previewSelected) {
            frame = frame.deepCopy(); frame.remove("diagnosticsVersion");
        }
        JsonNode snapshot = WorkerJson.object(frame, "snapshot");
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        if (selected == null && !previewSelected) RejectFileOutputSnapshotPlan.refuseStart(frame);
        boolean file = !previewSelected && FileSnapshotPlan.supports(capability);
        boolean fileOutput = !previewSelected && FileOutputSnapshotPlan.supports(capability);
        boolean jdbcFileOutput = !previewSelected && JdbcFileOutputSnapshotPlan.supports(capability);
        boolean httpOutput = !previewSelected && FileOutputSnapshotPlan.httpSource(capability);
        boolean fileDag = !previewSelected && FileDagProgram.supports(capability);
        boolean http = !previewSelected && (HttpRetryContract.jdbc(capability) || ChainSnapshotSupport.httpChain(capability));
        if (selected != null) { /* parseReject validated the complete selected shape before decrypt. */ }
        else if (previewSelected) validatePreviewStartShape(frame, capability, true);
        else if (fileDag) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "files");
        else if (jdbcFileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "output");
        else if (httpOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "http", "output");
        else if (fileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "file", "output");
        else if (file) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "file");
        else if (http) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "http");
        else if (ChainSnapshotSupport.jdbcChain(capability) && frame.has("watermark")) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections", "watermark");
        else WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "sealedConnections");
        if (WorkerJson.integer(frame, "protocolVersion", 1, Long.MAX_VALUE) != 1
                || !"START".equals(WorkerJson.text(frame, "type", 32, false))) throw WorkerJson.invalid();
        String runId = WorkerJson.text(frame, "runId", 36, false);
        if (!runId.matches("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")) throw WorkerJson.invalid();
        try { UUID.fromString(runId); } catch (IllegalArgumentException failure) { throw WorkerJson.invalid(); }
        long generation = WorkerJson.integer(frame, "generation", 1, Long.MAX_VALUE);
        String hash = WorkerJson.hex(frame, "snapshotHash");
        String nonce = WorkerJson.hex(frame, "nonce");
        if (!WorkerJson.sameHash(hash, WorkerJson.snapshotHash(snapshot))) throw WorkerJson.invalid();
        JsonNode envelope = WorkerJson.object(frame, "sealedConnections");
        WorkerJson.fields(envelope, "keyAlgorithm", "contentAlgorithm", "wrappedKey", "iv", "ciphertext");
        if (!"RSA-OAEP-SHA256-MGF1-SHA256".equals(WorkerJson.text(envelope, "keyAlgorithm", 64, false))
                || !"AES-128-GCM".equals(WorkerJson.text(envelope, "contentAlgorithm", 32, false))) throw WorkerJson.invalid();
        byte[] wrapped = base64(envelope, "wrappedKey", 512);
        byte[] iv = base64(envelope, "iv", 12);
        byte[] encrypted = base64(envelope, "ciphertext", WorkerJson.START_BYTES);
        byte[] contentKey = null;
        byte[] clear = null;
        try {
            if (wrapped.length != 256 || iv.length != 12 || encrypted.length < 16) throw WorkerJson.invalid();
            Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
            wrapping.init(Cipher.DECRYPT_MODE, workerKey,
                    new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            contentKey = wrapping.doFinal(wrapped);
            if (contentKey.length != 16) throw WorkerJson.invalid();
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.DECRYPT_MODE, new SecretKeySpec(contentKey, "AES"), new GCMParameterSpec(128, iv));
            content.updateAAD(aad(authenticatedStart, runId, generation, hash, nonce));
            clear = content.doFinal(encrypted);
            if (clear.length > WorkerJson.START_BYTES) throw WorkerJson.invalid();
            ObjectNode payload = WorkerJson.parse(clear);
            WorkerJson.fields(payload, "connections");
            if (!payload.path("connections").isArray()) throw WorkerJson.invalid();
            if (selected != null) {
                WorkerJson.array(payload, "connections", 0, 0);
                return selected;
            }
            ObjectNode internal = frame.deepCopy();
            internal.remove("sealedConnections");
            internal.set("connections", payload.get("connections").deepCopy());
            if (previewSelected) {
                return parsePreview(internal, runId, generation, hash, nonce);
            }
            return parseLegacy(internal, diagnosticsVersion);
        } catch (GeneralSecurityException | RuntimeException unsafe) {
            throw WorkerJson.invalid();
        } finally {
            Arrays.fill(wrapped, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            Arrays.fill(encrypted, (byte) 0);
            if (contentKey != null) Arrays.fill(contentKey, (byte) 0);
            if (clear != null) Arrays.fill(clear, (byte) 0);
        }
    }

    private static byte[] base64(JsonNode frame, String name, int maximum) throws IOException {
        String value = WorkerJson.text(frame, name, WorkerJson.START_BYTES, false);
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length > maximum || !Base64.getEncoder().encodeToString(decoded).equals(value)) throw WorkerJson.invalid();
            return decoded;
        } catch (IllegalArgumentException unsafe) {
            throw WorkerJson.invalid();
        }
    }

    private static byte[] aad(ObjectNode frame, String runId, long generation, String hash, String nonce) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            for (String field : new String[]{runId, Long.toString(generation), hash, nonce}) {
                byte[] value = field.getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            }
            if (frame.has("rejectArtifactVersion")) {
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("sealedConnections");
                byte[] value = ("etl-reject-start-v1\0" + WorkerJson.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            } else if (frame.has("previewVersion")) {
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("sealedConnections");
                byte[] value = ("etl-preview-start-v1\0" + WorkerJson.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            }
        }
        return bytes.toByteArray();
    }

    static WorkerStart parse(ObjectNode frame) throws IOException {
        return parse(frame, false);
    }

    static WorkerStart parse(ObjectNode frame, boolean diagnosticsOffered) throws IOException {
        return parse(frame, diagnosticsOffered, false);
    }

    static WorkerStart parse(ObjectNode frame, boolean diagnosticsOffered, boolean rejectOffered) throws IOException {
        return parse(frame, diagnosticsOffered, rejectOffered, false);
    }

    static WorkerStart parse(ObjectNode frame, boolean diagnosticsOffered, boolean rejectOffered,
                             boolean previewOffered) throws IOException {
        if (previewOffered && (!diagnosticsOffered || rejectOffered)) throw WorkerJson.invalid();
        if (previewSelection(frame, diagnosticsOffered, previewOffered)) {
            if (frame.has("rejectArtifactVersion")) throw WorkerJson.invalid();
            if (diagnosticsVersion(frame, diagnosticsOffered) != NodeMetrics.VERSION) throw WorkerJson.invalid();
            JsonNode snapshot = WorkerJson.object(frame, "snapshot");
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            validatePreviewStartShape(frame, capability, false);
            if (WorkerJson.integer(frame, "protocolVersion", 1, Long.MAX_VALUE) != 1
                    || !"START".equals(WorkerJson.text(frame, "type", 32, false))) throw WorkerJson.invalid();
            String runId = WorkerJson.text(frame, "runId", 36, false);
            if (!runId.matches("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")) throw WorkerJson.invalid();
            try { UUID.fromString(runId); } catch (IllegalArgumentException failure) { throw WorkerJson.invalid(); }
            long generation = WorkerJson.integer(frame, "generation", 1, Long.MAX_VALUE);
            String hash = WorkerJson.hex(frame, "snapshotHash");
            String nonce = WorkerJson.hex(frame, "nonce");
            if (!WorkerJson.sameHash(hash, WorkerJson.snapshotHash(snapshot))) throw WorkerJson.invalid();
            return parsePreview(frame, runId, generation, hash, nonce);
        }
        if (frame != null && (frame.has("previewVersion")
                || PreviewSnapshotPlan.supports(frame.path("snapshot").path("capabilityVersion").asText()))) {
            throw WorkerJson.invalid();
        }
        RejectProtocolContext selection = rejectSelection(frame, diagnosticsOffered, rejectOffered);
        if (selection != null) return parseReject(frame, selection, false);
        int diagnosticsVersion = diagnosticsVersion(frame, diagnosticsOffered);
        if (diagnosticsVersion != 0) {
            frame = frame.deepCopy(); frame.remove("diagnosticsVersion");
        }
        return parseLegacy(frame, diagnosticsVersion);
    }

    private static boolean previewSelection(ObjectNode frame, boolean diagnosticsOffered, boolean previewOffered) throws IOException {
        if (frame == null) throw WorkerJson.invalid();
        if (!frame.has("previewVersion")) return false;
        if (!previewOffered || !diagnosticsOffered
                || WorkerJson.integer(frame, "previewVersion", 1, 1) != PreviewSnapshotPlan.VERSION) {
            throw WorkerJson.invalid();
        }
        return true;
    }

    private static void validatePreviewStartShape(ObjectNode frame, String capability, boolean sealed) throws IOException {
        if (!PreviewSnapshotPlan.supports(capability)) throw WorkerJson.invalid();
        String connField = sealed ? "sealedConnections" : "connections";
        if ("file-preview-v1".equals(capability)) {
            WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "diagnosticsVersion", "previewVersion", "snapshot", connField, "file");
        } else if ("http-preview-v1".equals(capability) || "http-preview-v1-retry-v1".equals(capability)) {
            WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "diagnosticsVersion", "previewVersion", "snapshot", connField, "http");
        } else if ("jdbc-preview-v1".equals(capability)) {
            WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "diagnosticsVersion", "previewVersion", "snapshot", connField);
        } else {
            throw WorkerJson.invalid();
        }
    }

    private static WorkerStart parsePreview(ObjectNode frame, String runId, long generation, String hash, String nonce)
            throws IOException {
        if (generation != 1L) throw WorkerJson.invalid();
        PreviewSnapshotPlan preview = PreviewSnapshotPlan.parse(WorkerJson.object(frame, "snapshot"));
        String fileRoot = preview.fileSource != null ? preview.fileRoot(WorkerJson.object(frame, "file")) : null;
        HttpEndpointPolicy httpPolicy = preview.httpSource != null ? preview.httpPolicy(WorkerJson.object(frame, "http")) : null;
        Map<Long, Credentials> connections = new HashMap<>();
        int expectedConnections = preview.jdbcSource != null ? 1 : 0;
        for (JsonNode connection : WorkerJson.array(frame, "connections", expectedConnections, expectedConnections)) {
            WorkerJson.fields(connection, "id", "url", "username", "password");
            long id = WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE);
            if (preview.jdbcSource == null || id != preview.jdbcSource.connectionId) throw WorkerJson.invalid();
            JdbcDialect dialect = preview.jdbcSource.jdbc.dialect();
            String url = WorkerJson.text(connection, "url", WorkerJson.START_BYTES, false);
            String prefix = dialect == JdbcDialect.MYSQL8 ? "jdbc:mysql:" : "jdbc:postgresql:";
            if (!url.startsWith(prefix) || url.length() == prefix.length()) throw WorkerJson.invalid();
            for (int i = 0; i < url.length(); i++) if (Character.isISOControl(url.charAt(i))) throw WorkerJson.invalid();
            Credentials credentials = new Credentials(id, url,
                    WorkerJson.text(connection, "username", WorkerJson.START_BYTES, true),
                    WorkerJson.text(connection, "password", WorkerJson.START_BYTES, true), dialect);
            if (connections.put(id, credentials) != null) throw WorkerJson.invalid();
        }
        if (!connections.keySet().equals(preview.connectionHashes.keySet())) throw WorkerJson.invalid();
        return new WorkerStart(runId, generation, hash, nonce,
                null, null, fileRoot, null, httpPolicy, null, null, null,
                null, null, null, null, null, null,
                connections, NodeMetrics.VERSION, preview.createMetrics(),
                null, null, null, null, 0,
                preview, PreviewSnapshotPlan.VERSION, 0);
    }

    private static RejectProtocolContext rejectSelection(ObjectNode frame, boolean diagnosticsOffered,
                                                          boolean rejectOffered) throws IOException {
        if (frame == null) throw WorkerJson.invalid();
        return frame.has("rejectArtifactVersion")
                ? RejectProtocolContext.select(frame, diagnosticsOffered, rejectOffered) : null;
    }

    /** Pure bootstrap validation: no credentials, source, temp file or permission is opened here. */
    private static WorkerStart parseReject(ObjectNode frame, RejectProtocolContext selection, boolean sealed)
            throws IOException {
        WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot",
                "diagnosticsVersion", "rejectArtifactVersion", "file", "output", "rejectOutput",
                sealed ? "sealedConnections" : "connections");
        RejectFileOutputSnapshotPlan execution = RejectFileOutputSnapshotPlan.parse(WorkerJson.object(frame, "snapshot"));
        RejectArtifactPlan artifact = selection.plan;
        JsonNode file = WorkerJson.object(frame, "file"), output = WorkerJson.object(frame, "output");
        String sourceRoot = execution.fileRoot(file);
        String outputRoot = execution.outputRoot(output,
                selection.runId, selection.generation, selection.snapshotHash);
        if (!WorkerJson.same(sourceRoot, WorkerJson.text(file, "root", 4096, false))
                || !WorkerJson.same(outputRoot, WorkerJson.text(output, "root", 4096, false))) throw WorkerJson.invalid();
        JsonNode rejectOutput = WorkerJson.object(frame, "rejectOutput");
        WorkerJson.fields(rejectOutput, "root", "storageIdentity", "artifactId");
        String rejectRoot;
        try { rejectRoot = execution.outputRoot(WorkerJson.text(rejectOutput, "root", 4096, false)); }
        catch (RuntimeException rejected) { throw WorkerJson.invalid(); }
        if (!WorkerJson.same(outputRoot, rejectRoot)
                || !WorkerJson.same(artifact.storageIdentity(), WorkerJson.hex(rejectOutput, "storageIdentity"))
                || !WorkerJson.same(artifact.artifactId(), WorkerJson.hex(rejectOutput, "artifactId"))) throw WorkerJson.invalid();
        if (!sealed) WorkerJson.array(frame, "connections", 0, 0);
        // The private DROP view and legacy executor slots never escape into this selected START.
        return new WorkerStart(selection.runId, selection.generation, selection.snapshotHash, selection.nonce,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, Map.of(), NodeMetrics.VERSION, selection.metrics(),
                execution, artifact, sourceRoot, outputRoot, RejectArtifactObservation.VERSION);    }

    private static int diagnosticsVersion(ObjectNode frame, boolean offered) throws IOException {
        if (frame == null) throw WorkerJson.invalid();
        if (!frame.has("diagnosticsVersion")) return 0;
        if (!offered || WorkerJson.integer(frame, "diagnosticsVersion", 1, 1) != NodeMetrics.VERSION) throw WorkerJson.invalid();
        return NodeMetrics.VERSION;
    }

    /** EXP-13A: START watermark cursor, 1..8 typed values; the snapshot already declared the columns. */
    private static com.sqlmanager.etl.connector.jdbc.JdbcWatermark parseWatermark(JsonNode node) throws IOException {
        WorkerJson.fields(node, "cols", "typeTags", "values");
        java.util.List<String> columns = new java.util.ArrayList<>();
        java.util.List<String> tags = new java.util.ArrayList<>();
        java.util.List<Object> values = new java.util.ArrayList<>();
        for (JsonNode column : WorkerJson.array(node, "cols", 1, 8)) {
            if (!column.isTextual()) throw WorkerJson.invalid();
            columns.add(column.textValue());
        }
        for (JsonNode tag : WorkerJson.array(node, "typeTags", 1, 8)) {
            if (!tag.isTextual()) throw WorkerJson.invalid();
            tags.add(tag.textValue());
        }
        for (JsonNode value : WorkerJson.array(node, "values", 1, 8)) {
            if (value.isNumber()) values.add(value.decimalValue());
            else if (value.isTextual()) values.add(value.textValue());
            else if (value.isBoolean()) values.add(value.booleanValue());
            else throw WorkerJson.invalid();
        }
        if (columns.size() != tags.size() || columns.size() != values.size()) throw WorkerJson.invalid();
        return new com.sqlmanager.etl.connector.jdbc.JdbcWatermark(columns, tags, values);
    }

    private static WorkerStart parseLegacy(ObjectNode frame, int diagnosticsVersion) throws IOException {
        JsonNode snapshot = WorkerJson.object(frame, "snapshot");
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        RejectFileOutputSnapshotPlan.refuseStart(frame);
        boolean file = FileSnapshotPlan.supports(capability);
        boolean fileOutput = FileOutputSnapshotPlan.supports(capability);
        boolean jdbcFileOutput = JdbcFileOutputSnapshotPlan.supports(capability);
        boolean httpOutput = FileOutputSnapshotPlan.httpSource(capability);
        boolean fileDag = FileDagProgram.supports(capability);
        boolean http = HttpRetryContract.jdbc(capability) || ChainSnapshotSupport.httpChain(capability);
        if (fileDag) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "files");
        else if (jdbcFileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "output");
        else if (httpOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "http", "output");
        else if (fileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file", "output");
        else if (file) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file");
        else if (http) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "http");
        else if (ChainSnapshotSupport.jdbcChain(capability) && frame.has("watermark")) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "watermark");
        else WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections");
        if (WorkerJson.integer(frame, "protocolVersion", 1, Long.MAX_VALUE) != 1
                || !"START".equals(WorkerJson.text(frame, "type", 32, false))) throw WorkerJson.invalid();
        String runId = WorkerJson.text(frame, "runId", 36, false);
        if (!runId.matches("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")) throw WorkerJson.invalid();
        try { UUID.fromString(runId); } catch (IllegalArgumentException failure) { throw WorkerJson.invalid(); }
        long generation = WorkerJson.integer(frame, "generation", 1, Long.MAX_VALUE);
        String hash = WorkerJson.hex(frame, "snapshotHash");
        String nonce = WorkerJson.hex(frame, "nonce");
        if (!WorkerJson.sameHash(hash, WorkerJson.snapshotHash(snapshot))) throw WorkerJson.invalid();
        boolean jdbcChain = ChainSnapshotSupport.jdbcChain(capability);
        if (!file && !fileOutput && !jdbcFileOutput && !fileDag && !http && !jdbcChain && !"jdbc-batch-v1".equals(capability)) throw WorkerJson.invalid();
        SnapshotPlan plan = file || fileOutput || jdbcFileOutput || fileDag || http || jdbcChain ? null : SnapshotPlan.parse(snapshot);
        FileSnapshotPlan filePlan = file ? FileSnapshotPlan.parse(snapshot) : null;
        FileDagSnapshotPlan fileDagPlan = fileDag ? FileDagSnapshotPlan.parse(snapshot) : null;
        HttpSnapshotPlan httpPlan = http ? HttpSnapshotPlan.parse(snapshot) : null;
        JdbcChainSnapshotPlan jdbcChainPlan = jdbcChain ? JdbcChainSnapshotPlan.parse(snapshot) : null;
        if (jdbcChainPlan != null && frame.has("watermark")) {
            jdbcChainPlan.watermark(parseWatermark(WorkerJson.object(frame, "watermark")));
        }
        FileOutputSnapshotPlan fileOutputPlan = fileOutput ? FileOutputSnapshotPlan.parse(snapshot) : null;
        JdbcFileOutputSnapshotPlan jdbcFileOutputPlan = jdbcFileOutput ? JdbcFileOutputSnapshotPlan.parse(snapshot) : null;
        String fileRoot = file ? filePlan.fileRoot(WorkerJson.object(frame, "file")) : null;
        Map<String, String> fileDagRoots = fileDag ? fileDagPlan.roots(frame.get("files")) : null;
        String fileOutputRoot = fileOutput ? fileOutputPlan.outputRoot(
                WorkerJson.object(frame, "output"), runId, generation, hash) : null;
        String fileOutputArtifactId = fileOutput ? WorkerJson.text(
                WorkerJson.object(frame, "output"), "artifactId", 64, false) : null;
        String jdbcFileOutputRoot = jdbcFileOutput ? jdbcFileOutputPlan.outputRoot(
                WorkerJson.object(frame, "output"), runId, generation, hash) : null;
        String jdbcFileOutputArtifactId = jdbcFileOutput ? WorkerJson.text(
                WorkerJson.object(frame, "output"), "artifactId", 64, false) : null;
        if (fileOutput && !httpOutput) fileRoot = fileOutputPlan.fileRoot(WorkerJson.object(frame, "file"));
        HttpEndpointPolicy httpPolicy = httpOutput ? fileOutputPlan.policy(WorkerJson.object(frame, "http"))
                : http ? httpPlan.policy(WorkerJson.object(frame, "http")) : null;
        Map<Long, String> connectionHashes = file ? filePlan.connectionHashes : fileDag ? fileDagPlan.connectionHashes
                : http ? httpPlan.connectionHashes : jdbcChain ? jdbcChainPlan.connectionHashes
                : jdbcFileOutput ? jdbcFileOutputPlan.connectionHashes : fileOutput ? Map.of() : plan.connectionHashes;
        Map<Long, Credentials> connections = new HashMap<>();
        int minimumConnections = fileOutput || (fileDag && fileDagPlan.connectionHashes.isEmpty()) ? 0 : 1;
        int maximumConnections = fileOutput ? 0 : file || http || jdbcFileOutput ? 1
                : fileDag ? Math.max(1, fileDagPlan.connectionHashes.size()) : 2;
        for (JsonNode connection : WorkerJson.array(frame, "connections", minimumConnections, maximumConnections)) {
            WorkerJson.fields(connection, "id", "url", "username", "password");
            long id = WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE);
            JdbcDialect dialect;
            if (http) {
                if (id != httpPlan.sink.connectionId) throw WorkerJson.invalid();
                dialect = httpPlan.sink.jdbc.dialect();
            } else if (jdbcFileOutput) {
                if (id != jdbcFileOutputPlan.source.connectionId) throw WorkerJson.invalid();
                dialect = jdbcFileOutputPlan.source.jdbc.dialect();
            } else if (file) {
                if (id != filePlan.sink.connectionId) throw WorkerJson.invalid();
                dialect = filePlan.sink.jdbc.dialect();
            } else if (fileDag) {
                SnapshotPlan.FrozenTable frozenSink = null;
                if (fileDagPlan.multiSink()) {
                    for (FileDagSnapshotPlan.Sink s : fileDagPlan.sinks.values()) {
                        if (s.table != null && s.table.connectionId == id) { frozenSink = s.table; break; }
                    }
                } else {
                    frozenSink = fileDagPlan.sink;
                }
                if (frozenSink == null || id != frozenSink.connectionId) throw WorkerJson.invalid();
                dialect = frozenSink.jdbc.dialect();
            } else if (jdbcChain) {
                if (id == jdbcChainPlan.source.connectionId) dialect = jdbcChainPlan.source.jdbc.dialect();
                else if (id == jdbcChainPlan.sink.connectionId) dialect = jdbcChainPlan.sink.jdbc.dialect();
                else throw WorkerJson.invalid();
            } else if (id == plan.source.connectionId) dialect = plan.source.jdbc.dialect();
            else if (id == plan.sink.connectionId) dialect = plan.sink.jdbc.dialect();
            else throw WorkerJson.invalid();
            String url = WorkerJson.text(connection, "url", WorkerJson.START_BYTES, false);
            String prefix = dialect == JdbcDialect.MYSQL8 ? "jdbc:mysql:" : "jdbc:postgresql:";
            if (!url.startsWith(prefix) || url.length() == prefix.length()) throw WorkerJson.invalid();
            for (int i = 0; i < url.length(); i++) if (Character.isISOControl(url.charAt(i))) throw WorkerJson.invalid();
            Credentials credentials = new Credentials(id, url,
                    WorkerJson.text(connection, "username", WorkerJson.START_BYTES, true),
                    WorkerJson.text(connection, "password", WorkerJson.START_BYTES, true), dialect);
            if (connections.put(id, credentials) != null) throw WorkerJson.invalid();
        }
        if (!connections.keySet().equals(connectionHashes.keySet())) throw WorkerJson.invalid();
        // Derived strictly from the admitted capability: file-dag-v4, file-dag-v5 and file-dag-v6
        // widen cardinality to 2 (an expanded v5 graph may contain JOIN).
        int cardinalityVersion = "file-dag-v4".equals(capability) || FileDagProgram.SUBFLOW_CAPABILITY.equals(capability)
                || FileDagProgram.MULTI_SINK_CAPABILITY.equals(capability)
                || FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability)
                ? 2 : ChainSnapshotSupport.stateful(capability) ? 1 : 0;
        return new WorkerStart(runId, generation, hash, nonce, plan, filePlan, fileRoot,
                httpPlan, httpPolicy, jdbcChainPlan, fileDagPlan, fileDagRoots,
                fileOutputPlan, fileOutputRoot, fileOutputArtifactId,
                jdbcFileOutputPlan, jdbcFileOutputRoot, jdbcFileOutputArtifactId, connections, diagnosticsVersion,
                diagnosticsVersion == 0 ? null : NodeMetrics.fromSnapshot(snapshot), null, null, null, null, 0,
                null, 0, cardinalityVersion);
    }

    static final class Credentials {
        final long id;
        final String url;
        final String username;
        final String password;
        final JdbcDialect dialect;
        private Credentials(long id, String url, String username, String password, JdbcDialect dialect) {
            this.id = id; this.url = url; this.username = username; this.password = password; this.dialect = dialect;
        }
    }
}
