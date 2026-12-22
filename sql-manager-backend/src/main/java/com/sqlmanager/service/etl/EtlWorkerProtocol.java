package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class EtlWorkerProtocol {
    static final int FRAME_BYTES = 16384;
    static final int PREVIEW_FRAME_BYTES = 262144;
    static final int PREVIEW_VERSION = 1;
    static final int START_BYTES = 2097152;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper PREVIEW_JSON = new ObjectMapper(new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private static final Set<String> TYPES = set("MAY_WRITE", "BEFORE_COMMIT", "AFTER_COMMIT", "AFTER_ROLLBACK", "OUTCOME_UNKNOWN", "REJECT_PUBLISH", "REJECT_PUBLISHED", "LOG", "PROGRESS", "RESULT", "PREVIEW_RESULT");
    private static final Set<String> TRUNCATION_REASONS = set("NONE", "READ_ROW_LIMIT", "SAMPLE_ROW_LIMIT", "HTTP_PAGE_LIMIT");
    private static final Set<String> CODES = set("NONE", "INVALID_CONNECTION", "UNSUPPORTED_DATABASE", "UNSUPPORTED_COLUMN", "SCHEMA_DRIFT",
            "SOURCE_REQUIRES_PRIMARY_KEY", "SAME_PHYSICAL_TABLE", "NON_TRANSACTIONAL_TABLE", "UNSAFE_SQL_MODE", "TRANSACTION_SETUP_FAILED",
            "READ_FAILED", "WRITE_FAILED", "INVALID_VALUE", "ROW_LIMIT_EXCEEDED", "VALUE_LIMIT_EXCEEDED", "BATCH_LIMIT_EXCEEDED", "TIMEOUT",
            "STATE_LIMIT_EXCEEDED", "LOOKUP_DUPLICATE_KEY", "LOOKUP_LIMIT_EXCEEDED", "JOIN_LIMIT_EXCEEDED", "JOIN_CARDINALITY_EXCEEDED",
            "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED", "HOOK_FAILED", "COMMIT_REJECTED", "COMMIT_ACK_FAILED", "COMMIT_FAILED",
            "ROLLBACK_FAILED", "ROLLBACK_ACK_FAILED", "INTERNAL_ERROR", "UPSERT_DUPLICATE_KEY");
    private final String runId;
    private final long generation;
    private final String snapshotHash;
    private final String nonce;
    private final EtlArtifactFormat fileOutputFormat;
    /** Trusted-snapshot derived RESULT cardinality expectation: 0 legacy, 1 versioned expansion. */
    private final int cardinalityVersion;
    /** EXP-11D: the frozen ascending sink node ids of a v6/v7 run, otherwise null. */
    private final java.util.List<String> sinkNodeIds;
    /** R5-B6: per-sink FILE_SINK artifact formats in a file-dag-v7 run (empty when none). */
    private final Map<String, EtlArtifactFormat> sinkFileFormats;
    /** EXP-13A: a watermark snapshot may carry one bounded cursor in RESULT. */
    private final boolean watermarkExpected;
    private int sinkIndex;
    private JsonNode diagnosticsSnapshot;
    private EtlRejectArtifactContract.Plan rejectPlan;
    private EtlPreviewCompiler.CompiledPreview previewContext;
    private long sequence;

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce) {
        this(runId, generation, snapshotHash, nonce, false);
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce, boolean fileOutput) {
        this(runId, generation, snapshotHash, nonce, fileOutput ? EtlArtifactFormat.CSV : null);
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce, EtlArtifactFormat fileOutputFormat) {
        this(runId, generation, snapshotHash, nonce, fileOutputFormat, 0);
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce,
                      EtlArtifactFormat fileOutputFormat, int cardinalityVersion) {
        this(runId, generation, snapshotHash, nonce, fileOutputFormat, cardinalityVersion, null);
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce,
                      EtlArtifactFormat fileOutputFormat, int cardinalityVersion, java.util.List<String> sinkNodeIds) {
        this(runId, generation, snapshotHash, nonce, fileOutputFormat, cardinalityVersion, sinkNodeIds, false);
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce,
                      EtlArtifactFormat fileOutputFormat, int cardinalityVersion, java.util.List<String> sinkNodeIds,
                      boolean watermarkExpected) {
        this(runId, generation, snapshotHash, nonce, fileOutputFormat, cardinalityVersion, sinkNodeIds,
                watermarkExpected, Collections.<String, EtlArtifactFormat>emptyMap());
    }

    EtlWorkerProtocol(String runId, long generation, String snapshotHash, String nonce,
                      EtlArtifactFormat fileOutputFormat, int cardinalityVersion, java.util.List<String> sinkNodeIds,
                      boolean watermarkExpected, Map<String, EtlArtifactFormat> sinkFileFormats) {
        this.runId = runId;
        this.generation = generation;
        this.snapshotHash = snapshotHash;
        this.nonce = nonce;
        this.fileOutputFormat = fileOutputFormat;
        this.cardinalityVersion = cardinalityVersion;
        this.sinkNodeIds = sinkNodeIds == null ? null
                : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(sinkNodeIds));
        this.watermarkExpected = watermarkExpected;
        this.sinkFileFormats = sinkFileFormats == null || sinkFileFormats.isEmpty()
                ? Collections.<String, EtlArtifactFormat>emptyMap()
                : Collections.unmodifiableMap(new java.util.LinkedHashMap<>(sinkFileFormats));
    }

    /** True only for a v6 run whose trusted snapshot froze two to four sink node ids. */
    boolean multiSink() { return sinkNodeIds != null; }

    /**
     * Only the owning trusted snapshot decides whether a RESULT may expand rows. file-dag-v4 and
     * file-dag-v5 admit 1:N JOIN expansion (2); the fixed EXP-09 stateful set keeps 1; everything else 0.
     */
    static int cardinalityExpectation(JsonNode snapshot) {
        if (snapshot == null) return 0;
        String capability = snapshot.path("capabilityVersion").asText();
        // EXP-11C: a v5 inline graph may contain JOIN, so it keeps the widened expectation.
        // EXP-11D: a v6 multi-sink plan keeps the same cardinality expectation.
        if (EtlDagPlanner.JOIN_CAPABILITY.equals(capability) || EtlDagPlanner.SUBFLOW_CAPABILITY.equals(capability)
                || EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(capability)
                || EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(capability)) return 2;
        return EtlJdbcCompiler.statefulChainCapability(capability) ? 1 : 0;
    }

    int cardinalityVersion() { return cardinalityVersion; }

    static PublicKey readHello(InputStream input) throws IOException {
        return readHandshake(input, false).key;
    }

    static final class Handshake {
        final PublicKey key;
        final int diagnosticsVersion;
        final int rejectArtifactVersion;
        final int previewVersion;
        private Handshake(PublicKey key, int diagnosticsVersion, int rejectArtifactVersion, int previewVersion) {
            this.key = key;
            this.diagnosticsVersion = diagnosticsVersion;
            this.rejectArtifactVersion = rejectArtifactVersion;
            this.previewVersion = previewVersion;
        }
    }

    static Handshake readHandshake(InputStream input, boolean diagnosticsRequested) throws IOException {
        return readHandshake(input, diagnosticsRequested, false, false);
    }

    static Handshake readHandshake(InputStream input, boolean diagnosticsRequested, boolean rejectRequested) throws IOException {
        return readHandshake(input, diagnosticsRequested, rejectRequested, false);
    }

    static Handshake readHandshake(InputStream input, boolean diagnosticsRequested, boolean rejectRequested,
                                   boolean previewRequested) throws IOException {
        if ((rejectRequested && !diagnosticsRequested)
                || (previewRequested && (!diagnosticsRequested || rejectRequested))) throw invalid();
        ObjectNode frame = readFrame(input, FRAME_BYTES);
        try {
            if (rejectRequested) EtlGraphContract.fields(frame, "protocolVersion", "type", "keyAlgorithm", "keyBits", "publicKey", "diagnosticsVersions", "rejectArtifactVersions");
            else if (previewRequested) EtlGraphContract.fields(frame, "protocolVersion", "type", "keyAlgorithm", "keyBits", "publicKey", "diagnosticsVersions", "previewVersions");
            else if (diagnosticsRequested) EtlGraphContract.fields(frame, "protocolVersion", "type", "keyAlgorithm", "keyBits", "publicKey", "diagnosticsVersions");
            else EtlGraphContract.fields(frame, "protocolVersion", "type", "keyAlgorithm", "keyBits", "publicKey");
            if (number(frame, "protocolVersion", 1) != 1 || !"HELLO".equals(string(frame, "type"))
                    || !"RSA-OAEP-SHA256-MGF1-SHA256".equals(string(frame, "keyAlgorithm"))
                    || number(frame, "keyBits", 1) != 2048) throw invalid();
            JsonNode encoded = frame.get("publicKey");
            if (encoded == null || !encoded.isTextual() || encoded.textValue().length() > 2048) throw invalid();
            byte[] der = canonicalBase64(encoded.textValue(), 1536);
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof RSAPublicKey) || !MessageDigest.isEqual(der, key.getEncoded())) throw invalid();
            RSAPublicKey rsa = (RSAPublicKey) key;
            if (rsa.getModulus().bitLength() != 2048 || !rsa.getPublicExponent().equals(java.math.BigInteger.valueOf(65537))) throw invalid();
            int diagnosticsVersion = offered(frame, "diagnosticsVersions", EtlNodeDiagnostics.VERSION);
            int rejectVersion = offered(frame, "rejectArtifactVersions", EtlRejectArtifactContract.VERSION);
            int previewVersion = offered(frame, "previewVersions", PREVIEW_VERSION);
            return new Handshake(key, diagnosticsVersion, rejectVersion, previewVersion);
        } catch (Exception unsafe) {
            throw invalid();
        }
    }

    private static int offered(ObjectNode frame, String field, int supported) throws IOException {
        if (!frame.has(field)) return 0;
        JsonNode versions = frame.get(field);
        if (!versions.isArray() || versions.size() < 1 || versions.size() > 16) throw invalid();
        int selected = 0;
        Set<Long> seen = new HashSet<>();
        for (JsonNode version : versions) {
            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1
                    || version.longValue() > 16 || !seen.add(version.longValue())) throw invalid();
            if (version.longValue() == supported) selected = supported;
        }
        return selected;
    }

    /** Selected only after an explicitly requested HELLO offer, before any execution event is read. */
    void enableDiagnostics(JsonNode snapshot) throws IOException {
        if (sequence != 0 || diagnosticsSnapshot != null || snapshot == null || !snapshot.isObject()
                || !snapshotHash.equals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()))) throw invalid();
        // The trusted snapshot must agree with the expectation this protocol was created with.
        if (cardinalityExpectation(snapshot) != cardinalityVersion) throw invalid();
        diagnosticsSnapshot = snapshot.deepCopy();
    }

    /** No execution admission: bind a selected START to the requested HELLO and full trusted snapshot. */
    void enableRejectArtifact(Handshake hello, JsonNode start) throws IOException {
        try {
            if (sequence != 0 || rejectPlan != null || diagnosticsSnapshot == null || hello == null
                    || hello.diagnosticsVersion != EtlNodeDiagnostics.VERSION
                    || hello.rejectArtifactVersion != EtlRejectArtifactContract.VERSION
                    || number(start, "protocolVersion", 1) != 1 || !"START".equals(string(start, "type"))
                    || number(start, "diagnosticsVersion", 1) != EtlNodeDiagnostics.VERSION
                    || number(start, "rejectArtifactVersion", 1) != EtlRejectArtifactContract.VERSION
                    || !runId.equals(string(start, "runId")) || generation != number(start, "generation", 1)
                    || !snapshotHash.equals(string(start, "snapshotHash")) || !same(nonce, string(start, "nonce"))
                    || !EtlGraphContract.canonical(diagnosticsSnapshot).toString().equals(
                            EtlGraphContract.canonical(start.get("snapshot")).toString())) throw invalid();
            rejectPlan = EtlRejectSnapshotContract.derive(diagnosticsSnapshot, runId, generation, snapshotHash);
        } catch (IOException | RuntimeException rejected) { throw invalid(); }
    }

    boolean rejectArtifactSelected() { return rejectPlan != null; }

    void enablePreview(Handshake hello, JsonNode start, EtlPreviewCompiler.CompiledPreview compiled) throws IOException {
        try {
            if (sequence != 0 || rejectPlan != null || previewContext != null || compiled == null || hello == null
                    || hello.diagnosticsVersion != EtlNodeDiagnostics.VERSION
                    || hello.previewVersion != PREVIEW_VERSION
                    || hello.rejectArtifactVersion != 0
                    || number(start, "protocolVersion", 1) != 1 || !"START".equals(string(start, "type"))
                    || number(start, "diagnosticsVersion", 1) != EtlNodeDiagnostics.VERSION
                    || number(start, "previewVersion", 1) != PREVIEW_VERSION
                    || !runId.equals(string(start, "runId")) || generation != 1L || number(start, "generation", 1) != 1L
                    || !snapshotHash.equals(string(start, "snapshotHash")) || !same(nonce, string(start, "nonce"))
                    || !EtlGraphContract.canonical(compiled.snapshot).toString().equals(
                            EtlGraphContract.canonical(start.get("snapshot")).toString())) {
                throw invalid();
            }
            previewContext = compiled;
        } catch (IOException | RuntimeException rejected) {
            throw invalid();
        }
    }

    static ObjectNode sealStart(ObjectNode frame, PublicKey workerKey, SecureRandom random) throws IOException {
        JsonNode connections = frame.get("connections");
        if (connections == null || !connections.isArray()) throw invalid();
        byte[] contentKey = new byte[16];
        byte[] iv = new byte[12];
        byte[] clear = null;
        byte[] encrypted = null;
        byte[] wrapped = null;
        try {
            ObjectNode payload = frame.objectNode();
            payload.set("connections", connections);
            if (frame.has("secrets") && frame.get("secrets").isObject()) {
                payload.set("secrets", frame.get("secrets"));
            }
            JsonNode queryParameters = frame.get("queryParameters");
            JsonNode queryParametersHash = frame.get("queryParametersHash");
            boolean queryCapability = EtlJdbcCompiler.queryChainCapability(
                    frame.path("snapshot").path("capabilityVersion").asText());
            if ((queryParameters == null) != (queryParametersHash == null)) throw invalid();
            if (queryParameters != null) {
                if (!queryCapability || !queryParameters.isObject() || !queryParametersHash.isTextual()
                        || !EtlParameterContract.hash((ObjectNode) queryParameters).equals(queryParametersHash.textValue())) {
                    throw invalid();
                }
                payload.set("queryParameters", queryParameters);
                payload.set("queryParametersHash", queryParametersHash);
            }
            clear = JSON.writeValueAsBytes(payload);
            if (clear.length > START_BYTES) throw invalid();
            random.nextBytes(contentKey);
            random.nextBytes(iv);
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(contentKey, "AES"), new GCMParameterSpec(128, iv));
            content.updateAAD(aad(frame));
            encrypted = content.doFinal(clear);
            Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
            wrapping.init(Cipher.ENCRYPT_MODE, workerKey,
                    new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT), random);
            wrapped = wrapping.doFinal(contentKey);
            ObjectNode envelope = frame.objectNode().put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256")
                    .put("contentAlgorithm", "AES-128-GCM")
                    .put("wrappedKey", Base64.getEncoder().encodeToString(wrapped))
                    .put("iv", Base64.getEncoder().encodeToString(iv))
                    .put("ciphertext", Base64.getEncoder().encodeToString(encrypted));
            ObjectNode result = frame.deepCopy();
            result.remove("connections");
            result.remove("secrets");
            result.remove("queryParameters");
            result.remove("queryParametersHash");
            result.set("sealedConnections", envelope);
            if (JSON.writeValueAsBytes(result).length > START_BYTES) throw invalid();
            return result;
        } catch (GeneralSecurityException unsafe) {
            throw invalid();
        } finally {
            Arrays.fill(contentKey, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            if (clear != null) Arrays.fill(clear, (byte) 0);
            if (encrypted != null) Arrays.fill(encrypted, (byte) 0);
            if (wrapped != null) Arrays.fill(wrapped, (byte) 0);
        }
    }

    private static byte[] aad(JsonNode frame) throws IOException {
        String[] fields = {string(frame, "runId"), Long.toString(number(frame, "generation", 1)),
                string(frame, "snapshotHash"), string(frame, "nonce")};
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            for (String field : fields) {
                byte[] value = field.getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            }
            if (frame.has("rejectArtifactVersion")) {
                if (number(frame, "rejectArtifactVersion", 1) != EtlRejectArtifactContract.VERSION
                        || number(frame, "diagnosticsVersion", 1) != EtlNodeDiagnostics.VERSION) throw invalid();
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("secrets");
                binding.remove("sealedConnections");
                // The selected role binds every clear START field, including both destinations.
                byte[] value = ("etl-reject-start-v1\0" + EtlGraphContract.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            } else if (frame.has("previewVersion")) {
                if (number(frame, "previewVersion", 1) != PREVIEW_VERSION
                        || number(frame, "diagnosticsVersion", 1) != EtlNodeDiagnostics.VERSION) throw invalid();
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("secrets");
                binding.remove("sealedConnections");
                byte[] value = ("etl-preview-start-v1\0" + EtlGraphContract.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] canonicalBase64(String value, int limit) throws IOException {
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length > limit || !Base64.getEncoder().encodeToString(decoded).equals(value)) throw invalid();
            return decoded;
        } catch (IllegalArgumentException unsafe) {
            throw invalid();
        }
    }

    private static ObjectNode readFrame(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (;;) {
            int value = input.read();
            if (value < 0 || line.size() >= limit && value != '\n') throw invalid();
            if (value == '\n') break;
            line.write(value);
        }
        try { return EtlGraphContract.readObject(new ByteArrayInputStream(line.toByteArray())); }
        catch (EtlGraphContract.ContractException | IllegalArgumentException unsafe) { throw invalid(); }
    }

    ObjectNode read(InputStream input) throws IOException {
        int maxFrameLimit = previewContext != null ? PREVIEW_FRAME_BYTES : FRAME_BYTES;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (;;) {
            int value = input.read();
            if (value < 0) {
                if (line.size() == 0) return null;
                throw invalid();
            }
            if (value == '\n') break;
            if (line.size() >= maxFrameLimit) throw invalid();
            line.write(value);
        }
        try {
            byte[] raw = line.toByteArray();
            ObjectNode frame = previewContext != null
                    ? parsePreviewWireFrame(raw, previewContext.maxValueBytes)
                    : EtlGraphContract.readObject(new ByteArrayInputStream(raw));
            String type = string(frame, "type");
            if (!TYPES.contains(type)) throw invalid();
            if (!"PREVIEW_RESULT".equals(type) && raw.length > FRAME_BYTES) throw invalid();
            if ("PREVIEW_RESULT".equals(type)) {
                if (previewContext == null) throw invalid();
                validatePreviewResult(frame, previewContext);
            } else if ("RESULT".equals(type)) {
                if (previewContext != null) throw invalid();
                if (rejectPlan != null) {
                    requiredFields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                            "status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis", "diagnostics", "rejectArtifact");
                    EtlResultFrameBudget.validate(raw, 2);
                    frame.set("diagnostics", EtlNodeDiagnostics.normalize(frame.get("diagnostics"), diagnosticsSnapshot));
                    frame.set("rejectArtifact", EtlRejectArtifactContract.normalize(frame.get("rejectArtifact"), rejectPlan));
                } else if (diagnosticsSnapshot != null) {
                    EtlGraphContract.fields(frame, resultFields(true));
                    frame.set("diagnostics", EtlNodeDiagnostics.normalize(frame.get("diagnostics"), diagnosticsSnapshot));
                } else {
                    EtlGraphContract.fields(frame, resultFields(false));
                }
                validateResult(frame, cardinalityVersion);
                // Empty increments and failures have no checkpoint to advance. A successful
                // scan still owes a cursor when all its rows were filtered out downstream.
                if (frame.has("watermark")) {
                    if (!watermarkExpected) throw invalid();
                    validateWatermark(frame.get("watermark"));
                } else if (watermarkExpected && "SUCCEEDED".equals(frame.path("status").textValue())
                        && frame.path("readRows").longValue() > 0) {
                    throw invalid();
                }
                if (multiSink()) validateSinkSection(frame, sinkNodeIds);
                if (multiSink() || diagnosticsSnapshot != null || rejectPlan != null) {
                    EtlResultFrameBudget.validate(raw, payloadExpectation());
                }
            } else if ("LOG".equals(type)) {
                EtlGraphContract.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                        "level", "nodeId", "message");
                EtlGraphContract.text(frame, "level", 16, false);
                EtlGraphContract.text(frame, "nodeId", 128, true);
                EtlGraphContract.text(frame, "message", 2048, true);
            } else if ("PROGRESS".equals(type)) {
                EtlGraphContract.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                        "nodeId", "rowsRead", "rowsWritten", "durationMs");
                EtlGraphContract.text(frame, "nodeId", 128, false);
                number(frame, "rowsRead", 0);
                number(frame, "rowsWritten", 0);
                number(frame, "durationMs", 0);
            } else if ("REJECT_PUBLISH".equals(type) || "REJECT_PUBLISHED".equals(type)) {
                if (rejectPlan == null) throw invalid();
                requiredFields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "artifact");
                EtlRejectRoleFrameBudget.validate(raw);
                frame.set("artifact", EtlRejectArtifactContract.descriptor(frame.get("artifact"), rejectPlan));
            } else if (multiSink() && ("BEFORE_COMMIT".equals(type) || "AFTER_COMMIT".equals(type))) {
                // EXP-11D / R5-B6: one commit boundary per sink in ascending sink order; v7 FILE_SINK AFTER_COMMIT also carries artifact descriptor.
                String peekSink = frame.path("sinkNodeId").asText("");
                EtlArtifactFormat dagFileFormat = "AFTER_COMMIT".equals(type) ? sinkFileFormats.get(peekSink) : null;
                if (dagFileFormat != null) {
                    requiredFields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "sinkNodeId", "artifact");
                    frame.set("artifact", EtlFileOutputContract.descriptor(frame.get("artifact"), dagFileFormat));
                } else {
                    requiredFields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "sinkNodeId");
                }
                String sinkNodeId = EtlGraphContract.text(frame, "sinkNodeId", 128, false);
                if (sinkIndex >= sinkNodeIds.size() || !sinkNodeIds.get(sinkIndex).equals(sinkNodeId)) throw invalid();
                if ("AFTER_COMMIT".equals(type)) sinkIndex++;
            } else if (fileOutputFormat != null && "AFTER_COMMIT".equals(type)) {
                EtlGraphContract.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "artifact");
                frame.set("artifact", EtlFileOutputContract.descriptor(frame.get("artifact"), fileOutputFormat));
            } else if (previewContext != null && !"MAY_WRITE".equals(type)) {
                throw invalid();
            } else {
                EtlGraphContract.fields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq");
            }
            if (sequence == Long.MAX_VALUE || number(frame, "protocolVersion", 1) != 1
                    || !runId.equals(string(frame, "runId")) || number(frame, "generation", 1) != generation
                    || !snapshotHash.equals(string(frame, "snapshotHash")) || !same(nonce, string(frame, "nonce"))
                    || number(frame, "seq", 1) != sequence + 1) throw invalid();
            sequence++;
            return frame;
        } catch (EtlGraphContract.ContractException | IllegalArgumentException | EtlFlowException unsafe) {
            throw invalid();
        }
    }

    /** The optional RESULT cursor is bounded and typed; it never carries free-form text. */
    private static void validateWatermark(JsonNode node) throws IOException {
        if (node == null || !node.isObject()) throw invalid();
        EtlGraphContract.fields(node, "cols", "typeTags", "values");
        JsonNode cols = node.get("cols");
        JsonNode tags = node.get("typeTags");
        JsonNode values = node.get("values");
        if (cols == null || !cols.isArray() || cols.size() < 1 || cols.size() > 8
                || tags == null || !tags.isArray() || tags.size() != cols.size()
                || values == null || !values.isArray() || values.size() != cols.size()) throw invalid();
        for (int index = 0; index < cols.size(); index++) {
            if (!cols.get(index).isTextual() || !tags.get(index).isTextual()) throw invalid();
            JsonNode value = values.get(index);
            if (value == null || value.isContainerNode() || value.isNull()) throw invalid();
        }
    }

    private static void requiredFields(JsonNode frame, String... names) throws IOException {
        EtlGraphContract.fields(frame, names);
        if (frame.size() != names.length) throw invalid();
        for (String name : names) if (!frame.has(name)) throw invalid();
    }

    void acknowledge(ObjectNode frame, String decision, OutputStream output) throws IOException {
        if (!set("ACKNOWLEDGED", "REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED").contains(decision)) throw invalid();
        ObjectNode ack = frame.objectNode().put("protocolVersion", 1).put("type", "ACK")
                .put("runId", runId).put("generation", generation).put("snapshotHash", snapshotHash)
                .put("nonce", nonce).put("seq", frame.path("seq").longValue()).put("decision", decision);
        write(ack, FRAME_BYTES, output);
    }

    static void write(ObjectNode frame, int limit, OutputStream output) throws IOException {
        byte[] bytes = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) throw invalid();
        output.write(bytes);
        output.write('\n');
        output.flush();
    }

    /**
     * The optional versioned field is admitted only under this protocol's own trusted expectation,
     * never because the frame claims it.
     */
    private String[] resultFields(boolean diagnostics) {
        String[] base = {"protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                "status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"};
        java.util.List<String> names = new java.util.ArrayList<>(Arrays.asList(base));
        if (diagnostics) names.add("diagnostics");
        if (cardinalityVersion != 0) names.add("cardinalityVersion");
        if (multiSink()) names.add("sinks");
        if (watermarkExpected) names.add("watermark");
        return names.toArray(new String[0]);
    }

    /** The paid payload count this protocol's own trusted context admits. */
    private int payloadExpectation() {
        int expected = 0;
        if (multiSink()) expected++;
        if (diagnosticsSnapshot != null) expected++;
        if (rejectPlan != null) expected++;
        return expected;
    }

    /**
     * EXP-11D section 1: the RESULT sink section is two to four eight-key observations in ascending
     * nodeId order. Counters are the sum of the sinks, and a partially committed run may never be
     * described as fully committed or as a plain not-started failure.
     */
    static void validateSinkSection(JsonNode frame, java.util.List<String> expectedSinkIds) throws IOException {
        JsonNode sinks = frame.get("sinks");
        int minSinks = (expectedSinkIds != null && expectedSinkIds.size() == 1) ? 1 : 2;
        int maxSinks = (expectedSinkIds != null && expectedSinkIds.size() > 4)
                ? EtlRouteOutboundContract.MAX_V7_SINKS : 4;
        if (sinks == null || !sinks.isArray() || sinks.size() < minSinks || sinks.size() > maxSinks) throw invalid();
        if (expectedSinkIds != null && sinks.size() != expectedSinkIds.size()) throw invalid();
        String previous = "";
        long readRows = 0;
        long batchedRows = 0;
        long valueBytes = 0;
        int committed = 0;
        int uncommitted = 0;
        int partial = 0;
        int unknown = 0;
        int index = 0;
        for (JsonNode sink : sinks) {
            EtlGraphContract.fields(sink, "nodeId", "status", "code", "targetState", "readRows", "batchedRows",
                    "valueBytes", "elapsedMillis");
            if (sink.size() != 8) throw invalid();
            String nodeId = string(sink, "nodeId");
            if (previous.compareTo(nodeId) >= 0) throw invalid();
            previous = nodeId;
            if (expectedSinkIds != null && !expectedSinkIds.get(index).equals(nodeId)) throw invalid();
            index++;
            String status = string(sink, "status");
            String code = string(sink, "code");
            String target = string(sink, "targetState");
            boolean valid = "SUCCEEDED".equals(status)
                    ? "COMMITTED".equals(target) && "NONE".equals(code)
                    : "FAILED".equals(status)
                    ? set("NOT_STARTED", "ROLLED_BACK", "PARTIALLY_COMMITTED").contains(target) && !"NONE".equals(code)
                    : "NOT_STARTED".equals(status)
                    ? "NOT_STARTED".equals(target) && "NONE".equals(code)
                    : "COMMIT_OUTCOME_UNKNOWN".equals(status) && "UNKNOWN".equals(target) && !"NONE".equals(code);
            if (!valid || !CODES.contains(code)) throw invalid();
            long sinkRead = number(sink, "readRows", 0);
            long sinkBatched = number(sink, "batchedRows", 0);
            long sinkBytes = number(sink, "valueBytes", 0);
            number(sink, "elapsedMillis", 0);
            if ("NOT_STARTED".equals(status) && (sinkRead != 0 || sinkBatched != 0 || sinkBytes != 0)) throw invalid();
            if ("SUCCEEDED".equals(status)) committed++;
            else if ("COMMIT_OUTCOME_UNKNOWN".equals(status)) unknown++;
            else {
                uncommitted++;
                if ("PARTIALLY_COMMITTED".equals(target)) partial++;
            }
            readRows += sinkRead;
            batchedRows += sinkBatched;
            valueBytes += sinkBytes;
        }
        if (number(frame, "readRows", 0) != readRows || number(frame, "batchedRows", 0) != batchedRows
                || number(frame, "valueBytes", 0) != valueBytes) throw invalid();
        String frameStatus = string(frame, "status");
        String frameTarget = string(frame, "targetState");
        if ("COMMITTED".equals(frameTarget) && committed != sinks.size()) throw invalid();
        if ("PARTIALLY_COMMITTED".equals(frameTarget)
                && (!"FAILED".equals(frameStatus) || ((committed < 1 || uncommitted < 1) && partial < 1) || unknown != 0)) throw invalid();
        if ("UNKNOWN".equals(frameTarget) && unknown < 1) throw invalid();
        if ("PARTIALLY_COMMITTED".equals(frameTarget)) {
            String firstFailure = null;
            for (JsonNode sink : sinks) {
                if ("SUCCEEDED".equals(sink.get("status").textValue())) continue;
                firstFailure = sink.get("code").textValue();
                break;
            }
            if (firstFailure == null || !firstFailure.equals(string(frame, "code"))) throw invalid();
        }
    }

    static void validateResult(JsonNode frame) throws IOException {
        validateResult(frame, 0);
    }

    /**
     * Expected cardinality version comes from the owning trusted snapshot: 0 keeps the legacy
     * {@code batchedRows <= readRows} rule, 1 admits row expansion and global aggregation,
     * 2 admits 1:N JOIN expansion with no row-count ceiling.
     */
    static void validateResult(JsonNode frame, int expectedCardinalityVersion) throws IOException {
        validateResultShape(frame);
        long batchedRows = number(frame, "batchedRows", 0);
        long readRows = number(frame, "readRows", 0);
        if (expectedCardinalityVersion == 2) {
            if (number(frame, "cardinalityVersion", 1) != 2) throw invalid();
        } else if (expectedCardinalityVersion == 1) {
            if (number(frame, "cardinalityVersion", 1) != 1) throw invalid();
        } else if (expectedCardinalityVersion == 0) {
            if (frame.has("cardinalityVersion")) throw invalid();
            if (batchedRows > readRows) throw invalid();
        } else throw invalid();
    }

    /**
     * The seven-field summary carries no cardinality version, so it cannot re-derive the owning
     * run's expectation. A buffered stage never emits more rows than it consumed, so the only
     * expansion a summary can describe is the global aggregation of an empty input
     * (0 read rows, 1 emitted row); every other expansion belongs to the frame, which was already
     * validated against the owning run's expectation.
     */
    static void validateResultSummary(JsonNode frame) throws IOException {
        validateResultShape(frame);
        long readRows = number(frame, "readRows", 0);
        long batchedRows = number(frame, "batchedRows", 0);
        if (batchedRows > readRows && !(readRows == 0 && batchedRows == 1)) throw invalid();
    }

    /**
     * Status, code, target and counter shape only. The cardinality inequality is deliberately not
     * applied here because it depends on the owning run's expectation.
     */
    static void validateResultShape(JsonNode frame) throws IOException {
        String status = string(frame, "status");
        String code = string(frame, "code");
        String target = string(frame, "targetState");
        boolean valid = "SUCCEEDED".equals(status) ? "COMMITTED".equals(target) && "NONE".equals(code)
                : "FAILED".equals(status) ? set("NOT_STARTED", "ROLLED_BACK", "PARTIALLY_COMMITTED").contains(target) && !"NONE".equals(code)
                : set("ROLLBACK_OUTCOME_UNKNOWN", "COMMIT_OUTCOME_UNKNOWN").contains(status)
                    && "UNKNOWN".equals(target) && !"NONE".equals(code);
        if (!valid || !CODES.contains(code)) throw invalid();
        number(frame, "readRows", 0);
        number(frame, "batchedRows", 0);
        number(frame, "valueBytes", 0);
        number(frame, "elapsedMillis", 0);
    }

    private static ObjectNode parsePreviewWireFrame(byte[] raw, int maxValueBytes) throws IOException {
        String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw)).toString();
        int depth = 0;
        int roots = 0;
        int tokens = 0;
        try (JsonParser parser = PREVIEW_JSON.getFactory().createParser(text)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (++tokens > 100000) throw invalid();
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                    if (depth++ == 0) roots++;
                    if (depth > 32) throw invalid();
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    depth--;
                } else if (token.isScalarValue() && depth == 0) {
                    roots++;
                }
                if (roots > 1) throw invalid();
                if (token == JsonToken.FIELD_NAME && parser.getTextLength() > 4096) throw invalid();
                if (token == JsonToken.VALUE_STRING && parser.getTextLength() > Math.max(4096, maxValueBytes)) throw invalid();
                if (token.isNumeric() && parser.getTextLength() > 1024) throw invalid();
            }
        }
        JsonNode root = PREVIEW_JSON.readTree(text);
        if (roots != 1 || depth != 0 || root == null || !root.isObject()) throw invalid();
        return (ObjectNode) root;
    }

    private static void validatePreviewResult(ObjectNode frame, EtlPreviewCompiler.CompiledPreview context) throws IOException {
        requiredFields(frame, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                "status", "code", "targetNodeId", "readRows", "sampleRows", "valueBytes", "elapsedMillis",
                "truncated", "truncationReason", "fields", "rows", "diagnostics");
        String status = string(frame, "status");
        String code = string(frame, "code");
        if (!CODES.contains(code)) throw invalid();
        boolean succeeded = "SUCCEEDED".equals(status);
        boolean failed = "FAILED".equals(status);
        if ((!succeeded && !failed) || (succeeded != "NONE".equals(code))) throw invalid();
        if (!context.targetNodeId.equals(string(frame, "targetNodeId"))) throw invalid();
        long readRows = number(frame, "readRows", 0);
        long sampleRows = number(frame, "sampleRows", 0);
        long valueBytes = number(frame, "valueBytes", 0);
        number(frame, "elapsedMillis", 0);
        if (readRows > context.maxReadRows || sampleRows > context.maxSampleRows || valueBytes > context.maxSampleTotalBytes) {
            throw invalid();
        }
        JsonNode truncatedNode = frame.get("truncated");
        if (truncatedNode == null || !truncatedNode.isBoolean()) throw invalid();
        boolean truncated = truncatedNode.booleanValue();
        String reason = string(frame, "truncationReason");
        if (!TRUNCATION_REASONS.contains(reason) || (truncated == "NONE".equals(reason))) throw invalid();
        JsonNode fields = frame.get("fields");
        if (fields == null || !fields.isArray()
                || !EtlGraphContract.canonical(fields).toString().equals(
                        EtlGraphContract.canonical(context.outputFields).toString())) {
            throw invalid();
        }
        JsonNode rows = frame.get("rows");
        if (rows == null || !rows.isArray() || rows.size() != sampleRows) throw invalid();
        if (!succeeded && (sampleRows != 0 || truncated)) throw invalid();
        for (JsonNode row : rows) {
            if (row == null || !row.isObject() || row.size() != context.outputFields.size()) throw invalid();
            for (JsonNode fieldSpec : context.outputFields) {
                String colName = fieldSpec.get("name").textValue();
                if (!row.has(colName)) throw invalid();
                JsonNode cell = row.get(colName);
                if (cell.isNull()) {
                    if (!fieldSpec.get("nullable").booleanValue()) throw invalid();
                    continue;
                }
                String colType = fieldSpec.get("type").textValue();
                if ("INT64".equals(colType)) {
                    if (!cell.isIntegralNumber() || !cell.canConvertToLong()) throw invalid();
                } else if ("DECIMAL".equals(colType)) {
                    if (!cell.isNumber()) throw invalid();
                } else if ("BOOLEAN".equals(colType)) {
                    if (!cell.isBoolean()) throw invalid();
                } else {
                    if (!cell.isTextual()) throw invalid();
                }
            }
        }
        frame.set("diagnostics", EtlNodeDiagnostics.normalizePreview(
                frame.get("diagnostics"), context.prefixNodes, context.maxReadRows));
    }

    private static String string(JsonNode frame, String name) throws IOException {
        JsonNode node = frame.get(name);
        if (node == null || !node.isTextual() || node.textValue().length() > 128) throw invalid();
        return node.textValue();
    }

    private static long number(JsonNode frame, String name, long minimum) throws IOException {
        JsonNode node = frame.get(name);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < minimum) throw invalid();
        return node.longValue();
    }

    private static boolean same(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
