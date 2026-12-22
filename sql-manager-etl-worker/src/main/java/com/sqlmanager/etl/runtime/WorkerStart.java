package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcWatermark;
import com.sqlmanager.etl.core.ValueType;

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
    final Map<String, HttpEndpointPolicy> fileDagHttpPolicies;
    final Map<String, FileDagSnapshotPlan.OutputTarget> fileDagOutputs;
    final Map<String, String> secrets;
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
    final ObjectNode queryParameters;
    final String queryParametersHash;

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
                jdbcChainPlan, fileDagPlan, fileDagRoots, Map.of(), Map.of(), Map.of(),
                fileOutputPlan, fileOutputRoot, fileOutputArtifactId,
                jdbcFileOutputPlan, jdbcFileOutputRoot, jdbcFileOutputArtifactId, connections, diagnosticsVersion,
                metrics, rejectExecutionPlan, rejectArtifactPlan, rejectFileRoot, rejectOutputRoot,
                rejectArtifactVersion, null, 0, 0, null, null);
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
        this(runId, generation, snapshotHash, nonce, plan, filePlan, fileRoot, httpPlan, httpPolicy,
                jdbcChainPlan, fileDagPlan, fileDagRoots, Map.of(), Map.of(), Map.of(),
                fileOutputPlan, fileOutputRoot, fileOutputArtifactId,
                jdbcFileOutputPlan, jdbcFileOutputRoot, jdbcFileOutputArtifactId, connections, diagnosticsVersion,
                metrics, rejectExecutionPlan, rejectArtifactPlan, rejectFileRoot, rejectOutputRoot,
                rejectArtifactVersion, previewPlan, previewVersion, cardinalityVersion, null, null);
    }

    private WorkerStart(String runId, long generation, String snapshotHash, String nonce,
                        SnapshotPlan plan, FileSnapshotPlan filePlan, String fileRoot,
                        HttpSnapshotPlan httpPlan, HttpEndpointPolicy httpPolicy, JdbcChainSnapshotPlan jdbcChainPlan,
                        FileDagSnapshotPlan fileDagPlan, Map<String, String> fileDagRoots,
                        Map<String, HttpEndpointPolicy> fileDagHttpPolicies,
                        Map<String, FileDagSnapshotPlan.OutputTarget> fileDagOutputs,
                        Map<String, String> secrets,
                        FileOutputSnapshotPlan fileOutputPlan, String fileOutputRoot, String fileOutputArtifactId,
                        JdbcFileOutputSnapshotPlan jdbcFileOutputPlan, String jdbcFileOutputRoot,
                        String jdbcFileOutputArtifactId,
                        Map<Long, Credentials> connections, int diagnosticsVersion, NodeMetrics metrics,
                        RejectFileOutputSnapshotPlan rejectExecutionPlan, RejectArtifactPlan rejectArtifactPlan,
                        String rejectFileRoot, String rejectOutputRoot, int rejectArtifactVersion,
                        PreviewSnapshotPlan previewPlan, int previewVersion, int cardinalityVersion,
                        ObjectNode queryParameters, String queryParametersHash) {
        this.runId = runId; this.generation = generation; this.snapshotHash = snapshotHash;
        this.nonce = nonce; this.plan = plan; this.filePlan = filePlan; this.fileRoot = fileRoot;
        this.httpPlan = httpPlan; this.httpPolicy = httpPolicy; this.jdbcChainPlan = jdbcChainPlan;
        this.fileDagPlan = fileDagPlan; this.fileDagRoots = fileDagRoots;
        this.fileDagHttpPolicies = fileDagHttpPolicies == null ? Map.of() : Map.copyOf(fileDagHttpPolicies);
        this.fileDagOutputs = fileDagOutputs == null ? Map.of() : Map.copyOf(fileDagOutputs);
        this.secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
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
        this.queryParameters = queryParameters == null ? null : queryParameters.deepCopy();
        this.queryParametersHash = queryParametersHash;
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
        else if (fileDag && FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability)) {
            WorkerJson.allowed(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash",
                    "nonce", "snapshot", "sealedConnections", "files", "httpSources", "outputs");
            if (!frame.has("protocolVersion") || !frame.has("type") || !frame.has("runId")
                    || !frame.has("generation") || !frame.has("snapshotHash") || !frame.has("nonce")
                    || !frame.has("snapshot") || !frame.has("sealedConnections")) throw WorkerJson.invalid();
        }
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
            boolean queryChain = ChainSnapshotSupport.queryChain(capability);
            if (queryChain) {
                WorkerJson.allowed(payload, "connections", "secrets", "queryParameters", "queryParametersHash");
            } else {
                WorkerJson.allowed(payload, "connections", "secrets");
            }
            if (!payload.path("connections").isArray()
                    || payload.has("queryParameters") != payload.has("queryParametersHash")) throw WorkerJson.invalid();
            if (payload.has("queryParameters")) {
                JsonNode parameters = payload.get("queryParameters");
                String parameterHash = WorkerJson.text(payload, "queryParametersHash", 64, false);
                if (!queryChain || !parameters.isObject() || !parameterHash.matches("[0-9a-f]{64}")
                        || !WorkerJson.sameHash(parameterHash, queryParametersHash((ObjectNode) parameters))) {
                    throw WorkerJson.invalid();
                }
            }
            Map<String, String> decryptedSecrets = parseSecrets(payload.get("secrets"));
            if (selected != null) {
                var jdbc = selected.rejectExecutionPlan.jdbc();
                if (jdbc == null) {
                    WorkerJson.array(payload, "connections", 0, 0);
                    return selected;
                }
                if (!decryptedSecrets.isEmpty()) throw WorkerJson.invalid();
                return selected.withRejectConnections(payload);
            }
            ObjectNode internal = frame.deepCopy();
            internal.remove("sealedConnections");
            internal.set("connections", payload.get("connections").deepCopy());
            if (payload.has("queryParameters")) {
                internal.set("queryParameters", payload.get("queryParameters").deepCopy());
                internal.set("queryParametersHash", payload.get("queryParametersHash").deepCopy());
            }
            if (previewSelected) {
                return parsePreview(internal, runId, generation, hash, nonce);
            }
            return parseLegacy(internal, diagnosticsVersion, decryptedSecrets);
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
        if (ChainSnapshotSupport.queryChain(frame.path("snapshot").path("capabilityVersion").asText())) {
            throw WorkerJson.invalid(); // Runtime values must have been authenticated by parseSealed.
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
            boolean hasDriver = connection.has("driverJarPath") || connection.has("driverClass") || connection.has("driverSha256");
            if (hasDriver) {
                WorkerJson.fields(connection, "id", "url", "username", "password", "driverJarPath", "driverClass", "driverSha256");
            } else {
                WorkerJson.fields(connection, "id", "url", "username", "password");
            }
            long id = WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE);
            if (preview.jdbcSource == null || id != preview.jdbcSource.connectionId) throw WorkerJson.invalid();
            JdbcDialect dialect = preview.jdbcSource.jdbc.dialect();
            String url = WorkerJson.text(connection, "url", WorkerJson.START_BYTES, false);
            if (!matchesDialectPrefix(dialect, url)) throw WorkerJson.invalid();
            for (int i = 0; i < url.length(); i++) if (Character.isISOControl(url.charAt(i))) throw WorkerJson.invalid();
            String driverJarPath = hasDriver ? WorkerJson.text(connection, "driverJarPath", 4096, false) : null;
            String driverClass = hasDriver ? WorkerJson.text(connection, "driverClass", 256, false) : null;
            String driverSha256 = hasDriver ? WorkerJson.text(connection, "driverSha256", 64, false) : null;
            if (hasDriver && (driverSha256.length() != 64 || !driverSha256.matches("[0-9a-fA-F]{64}"))) {
                throw WorkerJson.invalid();
            }
            Credentials credentials = new Credentials(id, url,
                    WorkerJson.text(connection, "username", WorkerJson.START_BYTES, true),
                    WorkerJson.text(connection, "password", WorkerJson.START_BYTES, true),
                    dialect, driverJarPath, driverClass, driverSha256);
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

    private static Credentials credentials(JsonNode connection, JdbcDialect dialect) throws IOException {
        boolean hasDriver = connection.has("driverJarPath") || connection.has("driverClass") || connection.has("driverSha256");
        if (hasDriver) {
            WorkerJson.fields(connection, "id", "url", "username", "password", "driverJarPath", "driverClass", "driverSha256");
        } else {
            WorkerJson.fields(connection, "id", "url", "username", "password");
        }
        long id = WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE);
        String url = WorkerJson.text(connection, "url", WorkerJson.START_BYTES, false);
        if (!matchesDialectPrefix(dialect, url)) throw WorkerJson.invalid();
        for (int i = 0; i < url.length(); i++) if (Character.isISOControl(url.charAt(i))) throw WorkerJson.invalid();
        String driverJarPath = hasDriver ? WorkerJson.text(connection, "driverJarPath", 4096, false) : null;
        String driverClass = hasDriver ? WorkerJson.text(connection, "driverClass", 256, false) : null;
        String driverSha256 = hasDriver ? WorkerJson.text(connection, "driverSha256", 64, false) : null;
        if (hasDriver && (driverSha256.length() != 64 || !driverSha256.matches("[0-9a-fA-F]{64}"))) {
            throw WorkerJson.invalid();
        }
        return new Credentials(id, url,
                WorkerJson.text(connection, "username", WorkerJson.START_BYTES, true),
                WorkerJson.text(connection, "password", WorkerJson.START_BYTES, true),
                dialect, driverJarPath, driverClass, driverSha256);
    }

    /** Pure bootstrap validation: no credentials, source, temp file or permission is opened here. */
    private static WorkerStart parseReject(ObjectNode frame, RejectProtocolContext selection, boolean sealed)
            throws IOException {
        RejectFileOutputSnapshotPlan execution = RejectFileOutputSnapshotPlan.parse(WorkerJson.object(frame, "snapshot"));
        String credentials = sealed ? "sealedConnections" : "connections";
        if (execution.jdbc() == null) {
            WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot",
                    "diagnosticsVersion", "rejectArtifactVersion", "file", "output", "rejectOutput", credentials);
        } else {
            WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot",
                    "diagnosticsVersion", "rejectArtifactVersion", "file", "rejectOutput", credentials);
        }
        RejectArtifactPlan artifact = selection.plan;
        JsonNode file = WorkerJson.object(frame, "file");
        String sourceRoot = execution.fileRoot(file);
        if (!WorkerJson.same(sourceRoot, WorkerJson.text(file, "root", 4096, false))) throw WorkerJson.invalid();
        JsonNode rejectOutput = WorkerJson.object(frame, "rejectOutput");
        WorkerJson.fields(rejectOutput, "root", "storageIdentity", "artifactId");
        String rejectRoot;
        try { rejectRoot = execution.outputRoot(WorkerJson.text(rejectOutput, "root", 4096, false)); }
        catch (RuntimeException rejected) { throw WorkerJson.invalid(); }
        if (!WorkerJson.same(artifact.storageIdentity(), WorkerJson.hex(rejectOutput, "storageIdentity"))
                || !WorkerJson.same(artifact.artifactId(), WorkerJson.hex(rejectOutput, "artifactId"))) throw WorkerJson.invalid();
        if (execution.jdbc() == null) {
            JsonNode output = WorkerJson.object(frame, "output");
            String outputRoot = execution.outputRoot(output, selection.runId, selection.generation, selection.snapshotHash);
            if (!WorkerJson.same(outputRoot, WorkerJson.text(output, "root", 4096, false))
                    || !WorkerJson.same(outputRoot, rejectRoot)) throw WorkerJson.invalid();
            if (!sealed) WorkerJson.array(frame, "connections", 0, 0);
        }
        // The private DROP view and legacy executor slots never escape into this selected START.
        WorkerStart checked = new WorkerStart(selection.runId, selection.generation, selection.snapshotHash, selection.nonce,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, Map.of(), NodeMetrics.VERSION, selection.metrics(),
                execution, artifact, sourceRoot, rejectRoot, RejectArtifactObservation.VERSION);
        return !sealed && execution.jdbc() != null ? checked.withRejectConnections(frame) : checked;
    }

    private WorkerStart withRejectConnections(JsonNode payload) throws IOException {
        var target = rejectExecutionPlan.jdbc().sink();
        JsonNode connection = WorkerJson.array(payload, "connections", 1, 1).get(0);
        Credentials frozen = credentials(connection, target.jdbc.dialect());
        if (frozen.id != target.connectionId) throw WorkerJson.invalid();
        return new WorkerStart(runId, generation, snapshotHash, nonce, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, Map.of(frozen.id, frozen), diagnosticsVersion, metrics,
                rejectExecutionPlan, rejectArtifactPlan, rejectFileRoot, rejectOutputRoot, rejectArtifactVersion);
    }

    private static int diagnosticsVersion(ObjectNode frame, boolean offered) throws IOException {
        if (frame == null) throw WorkerJson.invalid();
        if (!frame.has("diagnosticsVersion")) return 0;
        if (!offered || WorkerJson.integer(frame, "diagnosticsVersion", 1, 1) != NodeMetrics.VERSION) throw WorkerJson.invalid();
        return NodeMetrics.VERSION;
    }

    /** START supplies only the lower bound. The snapshot fixes its columns, order and JDBC types. */
    private static JdbcWatermark parseWatermark(JsonNode node, SnapshotPlan.FrozenTable source) throws IOException {
        WorkerJson.fields(node, "cols", "typeTags", "values");
        if (source == null || source.watermarkMode == null) throw WorkerJson.invalid();
        int count = source.watermarkColumns.size();
        JsonNode columns = WorkerJson.array(node, "cols", count, count);
        JsonNode tags = WorkerJson.array(node, "typeTags", count, count);
        JsonNode values = WorkerJson.array(node, "values", count, count);
        var schema = source.jdbc.recordSchema();
        var types = new java.util.ArrayList<String>(count);
        var bound = new java.util.ArrayList<Object>(count);
        for (int i = 0; i < count; i++) {
            String name = source.watermarkColumns.get(i);
            ValueType type = schema.field(name).type();
            if (!name.equals(columns.get(i).textValue()) || !type.name().equals(tags.get(i).textValue())) {
                throw WorkerJson.invalid();
            }
            types.add(type.name());
            bound.add(cursorValue(type, values.get(i)));
        }
        return new JdbcWatermark(source.watermarkColumns, types, bound);
    }

    private static Object cursorValue(ValueType type, JsonNode value) throws IOException {
        try {
            if (type == ValueType.INT64 && value.isNumber()) return value.decimalValue().longValueExact();
            if (type == ValueType.DECIMAL && value.isNumber()) return value.decimalValue();
            if (type == ValueType.BOOLEAN && value.isBoolean()) return value.booleanValue();
            if (!value.isTextual()) throw WorkerJson.invalid();
            String text = value.textValue();
            return switch (type) {
                case STRING -> text;
                case DATE -> java.time.LocalDate.parse(text);
                case TIME -> java.time.LocalTime.parse(text);
                case LOCAL_DATETIME -> java.time.LocalDateTime.parse(text);
                case INSTANT -> java.time.Instant.parse(text);
                case BINARY -> Base64.getDecoder().decode(text);
                // The parent persists non-numeric JSON scalars as text.
                case BOOLEAN -> {
                    if (!"true".equals(text) && !"false".equals(text)) throw WorkerJson.invalid();
                    yield Boolean.valueOf(text);
                }
                default -> throw WorkerJson.invalid();
            };
        } catch (RuntimeException invalid) {
            throw WorkerJson.invalid();
        }
    }

    private static WorkerStart parseLegacy(ObjectNode frame, int diagnosticsVersion) throws IOException {
        return parseLegacy(frame, diagnosticsVersion, Map.of());
    }

    private static WorkerStart parseLegacy(ObjectNode frame, int diagnosticsVersion,
                                           Map<String, String> decryptedSecrets) throws IOException {
        JsonNode snapshot = WorkerJson.object(frame, "snapshot");
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        RejectFileOutputSnapshotPlan.refuseStart(frame);
        boolean file = FileSnapshotPlan.supports(capability);
        boolean fileOutput = FileOutputSnapshotPlan.supports(capability);
        boolean jdbcFileOutput = JdbcFileOutputSnapshotPlan.supports(capability);
        boolean httpOutput = FileOutputSnapshotPlan.httpSource(capability);
        boolean fileDag = FileDagProgram.supports(capability);
        boolean http = HttpRetryContract.jdbc(capability) || ChainSnapshotSupport.httpChain(capability);
        boolean queryChain = ChainSnapshotSupport.queryChain(capability);
        if (queryChain && frame.has("watermark")) throw WorkerJson.invalid();
        if (fileDag && FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability)) {
            WorkerJson.allowed(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash",
                    "nonce", "snapshot", "connections", "files", "httpSources", "outputs");
            if (!frame.has("protocolVersion") || !frame.has("type") || !frame.has("runId")
                    || !frame.has("generation") || !frame.has("snapshotHash") || !frame.has("nonce")
                    || !frame.has("snapshot") || !frame.has("connections")) throw WorkerJson.invalid();
        }
        else if (fileDag) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "files");
        else if (jdbcFileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "output");
        else if (httpOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "http", "output");
        else if (fileOutput) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file", "output");
        else if (file) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file");
        else if (http) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "http");
        else if (ChainSnapshotSupport.jdbcChain(capability) && frame.has("watermark")) WorkerJson.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "watermark");
        else if (queryChain) {
            WorkerJson.allowed(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "snapshot", "connections", "queryParameters", "queryParametersHash");
            for (String required : new String[]{"protocolVersion", "type", "runId", "generation", "snapshotHash",
                    "nonce", "snapshot", "connections"}) {
                if (!frame.has(required)) throw WorkerJson.invalid();
            }
            if (frame.has("queryParameters") != frame.has("queryParametersHash")) throw WorkerJson.invalid();
        }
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
            jdbcChainPlan.watermark(parseWatermark(WorkerJson.object(frame, "watermark"), jdbcChainPlan.source));
        }
        FileOutputSnapshotPlan fileOutputPlan = fileOutput ? FileOutputSnapshotPlan.parse(snapshot) : null;
        JdbcFileOutputSnapshotPlan jdbcFileOutputPlan = jdbcFileOutput ? JdbcFileOutputSnapshotPlan.parse(snapshot) : null;
        String fileRoot = file ? filePlan.fileRoot(WorkerJson.object(frame, "file")) : null;
        Map<String, String> fileDagRoots = fileDag ? fileDagPlan.roots(frame.get("files")) : null;
        Map<String, HttpEndpointPolicy> fileDagHttpPolicies = fileDag
                ? fileDagPlan.httpPolicies(frame.get("httpSources")) : Map.of();
        Map<String, FileDagSnapshotPlan.OutputTarget> fileDagOutputs = fileDag
                ? fileDagPlan.outputTargets(frame.get("outputs"), runId, generation, hash) : Map.of();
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
                dialect = fileDagPlan.connectionDialects.get(id);
                if (dialect == null) throw WorkerJson.invalid();
            } else if (jdbcChain) {
                if (id == jdbcChainPlan.sourceId()) dialect = jdbcChainPlan.sourceDialect();
                else if (id == jdbcChainPlan.sink.connectionId) dialect = jdbcChainPlan.sink.jdbc.dialect();
                else throw WorkerJson.invalid();
            } else if (id == plan.source.connectionId) dialect = plan.source.jdbc.dialect();
            else if (id == plan.sink.connectionId) dialect = plan.sink.jdbc.dialect();
            else throw WorkerJson.invalid();
            Credentials credentials = credentials(connection, dialect);
            if (connections.put(id, credentials) != null) throw WorkerJson.invalid();
        }
        if (!connections.keySet().equals(connectionHashes.keySet())) throw WorkerJson.invalid();
        // Derived strictly from the admitted capability: file-dag-v4, file-dag-v5 and file-dag-v6
        // widen cardinality to 2 (an expanded v5 graph may contain JOIN).
        int cardinalityVersion = "file-dag-v4".equals(capability) || FileDagProgram.SUBFLOW_CAPABILITY.equals(capability)
                || FileDagProgram.MULTI_SINK_CAPABILITY.equals(capability)
                || FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability)
                ? 2 : ChainSnapshotSupport.stateful(capability) ? 1 : 0;
        ObjectNode queryParameters = queryChain ? parseQueryParameters(snapshot, frame) : null;
        String queryParametersHash = queryChain && frame.has("queryParametersHash")
                ? WorkerJson.hex(frame, "queryParametersHash") : null;
        return new WorkerStart(runId, generation, hash, nonce, plan, filePlan, fileRoot,
                httpPlan, httpPolicy, jdbcChainPlan, fileDagPlan, fileDagRoots,
                fileDagHttpPolicies, fileDagOutputs, decryptedSecrets,
                fileOutputPlan, fileOutputRoot, fileOutputArtifactId,
                jdbcFileOutputPlan, jdbcFileOutputRoot, jdbcFileOutputArtifactId, connections, diagnosticsVersion,
                diagnosticsVersion == 0 ? null : NodeMetrics.fromSnapshot(snapshot), null, null, null, null, 0,
                null, 0, cardinalityVersion, queryParameters, queryParametersHash);
    }

    private static ObjectNode parseQueryParameters(JsonNode snapshot, ObjectNode frame) throws IOException {
        JsonNode declared = WorkerJson.object(snapshot, "definition").get("parameters");
        boolean hasValues = frame.has("queryParameters");
        boolean hasHash = frame.has("queryParametersHash");
        if (declared == null) {
            if (hasValues || hasHash) throw WorkerJson.invalid();
            return null;
        }
        if (!declared.isArray() || declared.size() > 64 || !hasValues || !hasHash) throw WorkerJson.invalid();
        ObjectNode values = (ObjectNode) WorkerJson.object(frame, "queryParameters");
        WorkerJson.hex(frame, "queryParametersHash");
        java.util.Map<String, JsonNode> schema = new java.util.LinkedHashMap<>();
        for (JsonNode parameter : declared) {
            if (parameter == null || !parameter.isObject()) throw WorkerJson.invalid();
            String name = WorkerJson.text(parameter, "name", 64, false);
            String type = WorkerJson.text(parameter, "type", 16, false);
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                    || !java.util.Set.of("STRING", "INT64", "DECIMAL", "BOOLEAN").contains(type)
                    || schema.put(name, parameter) != null) throw WorkerJson.invalid();
        }
        java.util.Iterator<String> supplied = values.fieldNames();
        while (supplied.hasNext()) if (!schema.containsKey(supplied.next())) throw WorkerJson.invalid();
        for (java.util.Map.Entry<String, JsonNode> entry : schema.entrySet()) {
            JsonNode declaration = entry.getValue();
            JsonNode value = values.get(entry.getKey());
            if (value == null) throw WorkerJson.invalid();
            boolean nullable = declaration.path("nullable").asBoolean(false);
            if (value.isNull()) {
                if (!nullable) throw WorkerJson.invalid();
                continue;
            }
            String type = declaration.path("type").asText();
            FrozenQuery.validateValue(declaration, value);
            if (("BOOLEAN".equals(type) && !value.isBoolean())
                    || (!"BOOLEAN".equals(type) && !value.isTextual())
                    || ("STRING".equals(type) && value.textValue().length() > 4096)
                    || (("INT64".equals(type) || "DECIMAL".equals(type)) && value.textValue().length() > 64)) {
                throw WorkerJson.invalid();
            }
        }
        String expectedHash = queryParametersHash(values);
        if (!WorkerJson.sameHash(expectedHash, WorkerJson.hex(frame, "queryParametersHash"))) throw WorkerJson.invalid();
        return values.deepCopy();
    }

    private static String queryParametersHash(ObjectNode values) throws IOException {
        java.util.List<String> names = new java.util.ArrayList<>();
        values.fieldNames().forEachRemaining(names::add);
        names.sort(String::compareTo);
        com.fasterxml.jackson.databind.node.ArrayNode canonical = WorkerJson.JSON.createArrayNode();
        for (String name : names) {
            JsonNode value = values.get(name);
            ObjectNode tagged = WorkerJson.JSON.createObjectNode();
            if (value == null || value.isNull()) tagged.put("t", "NULL");
            else if (value.isBoolean()) tagged.put("t", "BOOLEAN").put("v", value.booleanValue());
            else if (value.isTextual()) tagged.put("t", "TEXT").put("v", value.textValue());
            else throw WorkerJson.invalid();
            canonical.add(WorkerJson.JSON.createArrayNode().add(name).add(tagged));
        }
        return WorkerJson.hash(canonical.toString());
    }

    private static Map<String, String> parseSecrets(JsonNode node) throws IOException {
        if (node == null || node.isNull()) return Map.of();
        if (!node.isObject() || node.size() > 64) throw WorkerJson.invalid();
        Map<String, String> result = new HashMap<>();
        java.util.Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (key == null || key.isEmpty() || key.length() > 256
                    || value == null || !value.isTextual() || value.textValue().length() > 8192) {
                throw WorkerJson.invalid();
            }
            result.put(key, value.textValue());
        }
        return Map.copyOf(result);
    }

    private static boolean matchesDialectPrefix(JdbcDialect dialect, String url) {
        return switch (dialect) {
            case MYSQL8, DORIS, STARROCKS -> url.startsWith("jdbc:mysql:") && url.length() > "jdbc:mysql:".length();
            case POSTGRESQL16 -> url.startsWith("jdbc:postgresql:") && url.length() > "jdbc:postgresql:".length();
            case KINGBASE -> (url.startsWith("jdbc:kingbase8:") && url.length() > "jdbc:kingbase8:".length())
                    || (url.startsWith("jdbc:postgresql:") && url.length() > "jdbc:postgresql:".length());
            case ORACLE -> url.startsWith("jdbc:oracle:") && url.length() > "jdbc:oracle:".length();
            case SQLSERVER -> url.startsWith("jdbc:sqlserver:") && url.length() > "jdbc:sqlserver:".length();
            case CLICKHOUSE -> (url.startsWith("jdbc:clickhouse:") && url.length() > "jdbc:clickhouse:".length())
                    || (url.startsWith("jdbc:ch:") && url.length() > "jdbc:ch:".length());
            case DAMENG -> url.startsWith("jdbc:dm:") && url.length() > "jdbc:dm:".length();
        };
    }

    static final class Credentials {
        final long id;
        final String url;
        final String username;
        final String password;
        final JdbcDialect dialect;
        final String driverJarPath;
        final String driverClass;
        final String driverSha256;
        private Credentials(long id, String url, String username, String password, JdbcDialect dialect) {
            this(id, url, username, password, dialect, null, null, null);
        }
        private Credentials(long id, String url, String username, String password, JdbcDialect dialect,
                            String driverJarPath, String driverClass, String driverSha256) {
            this.id = id; this.url = url; this.username = username; this.password = password; this.dialect = dialect;
            this.driverJarPath = driverJarPath; this.driverClass = driverClass; this.driverSha256 = driverSha256;
        }
    }
}
