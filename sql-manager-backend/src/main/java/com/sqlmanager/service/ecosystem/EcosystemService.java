package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlJdbcCompiler;
import com.sqlmanager.service.etl.EtlRejectArtifactAccessService.Download;
import java.io.InputStreamReader;
import java.util.Objects;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * P7 Ecosystem capabilities & Reject Replay service.
 */
@Service
public class EcosystemService {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    static final String QUALITY_JDBC = "file-jdbc-quality-reject-v1";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final Path rejectBaseDir;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.service.etl.EtlRunService etlRunService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.service.etl.EtlFlowStore etlFlowStore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.mapper.DataSourceMapper dataSourceMapper;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.service.etl.EtlRejectArtifactAccessService rejectArtifactAccessService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EtlReplayReceiptStore replayReceiptStore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.common.security.JdbcConnectionFactory jdbcConnectionFactory;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sqlmanager.common.security.DataSourceCredentialResolver credentialResolver;
    private PatchedReplayTargetWriter patchedReplayTargetWriter;
    private EtlAdmissionGuard admission;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAdmissionGuard(EtlAdmissionGuard admission) {
        this.admission = admission;
    }

    /**
     * Target-only sink for PATCHED_REPLAY. Implementations MUST write only the supplied patched rows
     * to the target destination and MUST NEVER re-read the parent run's source table.
     */
    public interface PatchedReplayTargetWriter {
        int writePatchedRows(String parentRunId, List<Map<String, Object>> patchedRows) throws Exception;
    }

    public EcosystemService(@Value("${sqlmanager.etl.reject-dir:${java.io.tmpdir}/dataforge-rejects}") String rejectDir) {
        this.rejectBaseDir = Paths.get(rejectDir).toAbsolutePath().normalize();
    }

    public void setEtlRunService(com.sqlmanager.service.etl.EtlRunService etlRunService) {
        this.etlRunService = etlRunService;
    }

    public void setEtlFlowStore(com.sqlmanager.service.etl.EtlFlowStore etlFlowStore) {
        this.etlFlowStore = etlFlowStore;
    }

    public void setDataSourceMapper(com.sqlmanager.mapper.DataSourceMapper dataSourceMapper) {
        this.dataSourceMapper = dataSourceMapper;
    }

    public void setJdbcConnectionFactory(com.sqlmanager.common.security.JdbcConnectionFactory jdbcConnectionFactory) {
        this.jdbcConnectionFactory = jdbcConnectionFactory;
    }

    public void setReplayReceiptStore(EtlReplayReceiptStore replayReceiptStore) {
        this.replayReceiptStore = replayReceiptStore;
    }

    public void setPatchedReplayTargetWriter(PatchedReplayTargetWriter writer) {
        this.patchedReplayTargetWriter = writer;
    }

    public void setRejectArtifactAccessService(com.sqlmanager.service.etl.EtlRejectArtifactAccessService service) {
        this.rejectArtifactAccessService = service;
    }

    public Map<String, Object> getCapabilities() {
        // Report the published DAG contract. The worker also has standalone connector helpers.
        Map<String, Object> caps = new LinkedHashMap<String, Object>();
        caps.put("capabilityVersion", "file-dag-v7");
        caps.put("fileFormats", Arrays.asList("CSV", "JSON_ARRAY", "NDJSON", "XLSX"));
        caps.put("parquetSupported", false);
        caps.put("storageSchemes", Arrays.asList("HTTP", "HTTPS"));
        caps.put("nonRelationalConnectors", Arrays.asList("ELASTICSEARCH", "REDIS"));
        Map<String, Object> spill = new LinkedHashMap<String, Object>();
        spill.put("enabled", false);
        spill.put("operators", Collections.emptyList());
        spill.put("defaultMaxSpillBytes", 0L);
        caps.put("externalSpill", spill);
        caps.put("rejectReplaySupported", true);
        caps.put("rejectReplayMode", "PATCHED_ONLY_NO_SOURCE_RESCAN");
        return caps;
    }

    public Map<String, Object> listRejects(String runId, int limit) {
        return listRejects(runId, limit, 0L, null);
    }

    public Map<String, Object> listRejects(String runId, int limit, long actorId, String role) {
        return listRejects(runId, limit, 0, null, actorId, role);
    }

    public Map<String, Object> listRejects(String runId, int limit, int afterLine, String artifactId, long actorId, String role) {
        sanitizeRunId(runId);
        if (afterLine < 0) throw invalid();
        int count = Math.min(limit <= 0 ? 200 : limit, 2000);
        JsonNode descriptor = descriptor(runId, actorId, role, artifactId);
        List<Map<String, Object>> records = new ArrayList<>();
        int total;
        JsonNode fields = null;
        if (descriptor != null) {
            artifactId = descriptor.path("artifactId").asText();
            total = totalRows(descriptor);
            List<String> lines = readPage(runId, descriptor, actorId, role, afterLine, count);
            for (int i = 0; i < lines.size(); i++) records.add(parseRejectLine(afterLine + i + 1, lines.get(i)));
            if (total > 0 && etlFlowStore != null) {
                Map<String, Object> parent = etlFlowStore.getRun(runId);
                if (parent != null && "SUCCEEDED".equals(parent.get("status")) && parent.containsKey("versionId")) {
                    JsonNode snapshot = frozenSnapshot(parent);
                    if (quality(snapshot)) fields = new QualityReplay(snapshot).fields();
                }
            }
        } else {
            // Legacy local artifacts lack a trusted descriptor. Count physical lines including
            // blanks and pin subsequent pages to the exact content, without retaining all rows.
            Path file = resolveRejectFile(runId);
            total = 0;
            if (Files.exists(file)) {
                try {
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    digest.update((runId + "\n").getBytes(StandardCharsets.UTF_8));
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(new java.security.DigestInputStream(
                            Files.newInputStream(file), digest), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (++total > MAX_REJECT_ARTIFACT_ROWS) throw unavailable();
                            if (total > afterLine && records.size() < count && !line.trim().isEmpty()) {
                                records.add(parseRejectLine(total, line.trim()));
                            }
                        }
                    }
                    String id = hex(digest.digest());
                    if (artifactId != null && !id.equals(artifactId)) throw unavailable();
                    artifactId = id;
                } catch (IOException | java.security.NoSuchAlgorithmException ex) { throw unavailable(); }
            } else if (artifactId != null) throw unavailable();
        }
        int cursor = records.isEmpty() ? afterLine : (Integer) records.get(records.size() - 1).get("lineNumber");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("source", descriptor == null ? "LOCAL_FILE" : "DURABLE_ARTIFACT_STORE");
        out.put("totalReturned", records.size());
        out.put("records", records);
        out.put("artifactId", artifactId);
        out.put("total", total);
        out.put("nextAfterLine", cursor);
        out.put("hasMore", !records.isEmpty() && cursor < total);
        out.put("replaySupported", fields != null);
        out.put("replayUnavailableReason", fields != null ? null : "ETL_REPLAY_UNSUPPORTED");
        if (fields != null) out.put("replayFields", fields);
        return out;
    }

    private Map<String, Object> parseRejectLine(int lineNo, String trimmed) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("lineNumber", lineNo);
        try {
            Map<String, Object> parsed = MAPPER.readValue(trimmed, MAP_TYPE);
            Object reason = parsed.get("_rejectReason");
            entry.put("reason", reason != null ? String.valueOf(reason) : "VALIDATION_ERROR");
            entry.put("payload", parsed);
        } catch (Exception parseEx) {
            entry.put("reason", "MALFORMED_JSON");
            entry.put("payload", Collections.singletonMap("raw", trimmed));
        }
        return entry;
    }

    private JsonNode descriptor(String runId, long actorId, String role, String requested) {
        if (rejectArtifactAccessService == null) return null;
        if (actorId < 1L || role == null || role.trim().isEmpty()) throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        JsonNode obs = rejectArtifactAccessService.read(runId, actorId, role);
        if (obs == null) return null; // Legacy capability; ACL checked by read().
        JsonNode descriptor = obs.path("artifact");
        String actual = descriptor.path("artifactId").asText("");
        if (!"CONFIRMED".equals(obs.path("status").asText()) || actual.isEmpty()
                || (requested != null && !requested.equals(actual))) throw unavailable();
        return descriptor;
    }

    private static int totalRows(JsonNode descriptor) {
        JsonNode count = descriptor.path("rowCount");
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 0
                || count.intValue() > MAX_REJECT_ARTIFACT_ROWS) throw unavailable();
        return count.intValue();
    }

    private List<String> readPage(String runId, JsonNode descriptor, long actorId, String role, int afterLine, int limit) {
        int rows = Math.max(0, Math.min(totalRows(descriptor) - afterLine, limit));
        List<String> lines = new ArrayList<>(rows);
        Download download = rejectArtifactAccessService.openPage(runId, descriptor.path("artifactId").asText(),
                actorId, role, afterLine, limit);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(download.getContent(), StandardCharsets.UTF_8))) {
            JsonNode meta = download.getMetadata();
            if (!Objects.equals(meta.get("artifactId"), descriptor.get("artifactId")) || totalRows(meta) != totalRows(descriptor)
                    || !Objects.equals(meta.get("sha256"), descriptor.get("sha256"))) throw unavailable();
            for (int i = 0; i < rows; i++) {
                String line = reader.readLine();
                if (line == null || line.trim().isEmpty()) throw unavailable();
                lines.add(line);
            }
            if (reader.readLine() != null) throw unavailable();
            return lines;
        } catch (IOException unavailable) { throw unavailable(); }
    }

    private static EtlFlowException unavailable() { return new EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409); }
    private static EtlFlowException invalid() { return new EtlFlowException("ETL_INVALID_ARGUMENT", 400); }
    private static EtlFlowException unsupported() { return new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422); }

    private static final int MAX_REJECT_ARTIFACT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_REJECT_ARTIFACT_ROWS = 100_000;

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides) {
        throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides,
                                             long actorId, String idempotencyKey) {
        if (actorId < 1L) throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        return replayRejects(parentRunId, overrides, Collections.<Map<String, Object>>emptyList(),
                actorId, "ADMIN", idempotencyKey);
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides,
                                             List<Map<String, Object>> patches,
                                             long actorId, String role, String idempotencyKey) {
        return replayRejects(parentRunId, overrides, patches, actorId, role, idempotencyKey, null);
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides,
                                             List<Map<String, Object>> patches, long actorId, String role,
                                             String idempotencyKey, String artifactId) {
        String safeParent = sanitizeRunId(parentRunId);
        if (actorId < 1L || idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        if (replayReceiptStore == null) throw new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        if (etlFlowStore == null) throw new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null || !"SUCCEEDED".equals(parentRun.get("status"))) {
            throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }

        checkOwner(parentRun, actorId, role);
        JsonNode snapshot = frozenSnapshot(parentRun);
        boolean standard = quality(snapshot);
        if (snapshot != null && !isReplayableJdbcCapability(snapshot.path("capabilityVersion").asText())) throw unsupported();
        if (snapshot == null && rejectArtifactAccessService != null && patchedReplayTargetWriter == null) throw unsupported();
        QualityReplay quality = standard ? new QualityReplay(snapshot) : null;
        JsonNode artifact = descriptor(safeParent, actorId, role, artifactId);
        if (standard && (artifact == null || artifactId == null || !safeParent.equals(artifact.path("runId").asText())
                || !artifact.path("snapshotHash").asText().equals(parentRun.get("snapshotHash"))
                || !artifact.path("sha256").asText().matches("[0-9a-f]{64}"))) throw unavailable();
        if (!standard && artifact != null && snapshot != null) throw unsupported();
        if (standard && (patches == null || patches.isEmpty() || patches.size() > 200
                || overrides != null && !overrides.isEmpty())) throw invalid();

        Map<String, Object> safeOverrides = overrides == null ? Collections.emptyMap() : overrides;
        Map<Integer, Map<String, Object>> perLinePatches = new TreeMap<>();
        Set<Integer> requestedLines = new java.util.LinkedHashSet<>();
        if (patches != null) {
            for (Object value : patches) {
                if (!(value instanceof Map)) throw invalid();
                Map<?, ?> patch = (Map<?, ?>) value;
                if (standard && patch.size() != 2) throw invalid();
                if (!(patch.get("fields") instanceof Map)) throw invalid();
                // Only Jackson integer tokens are line addresses. A decimal or exponent may
                // already have rounded to a different physical line in an untyped JSON map.
                Object rawLine = patch.get("lineNumber");
                final int line;
                try {
                    if (rawLine instanceof Integer) line = (Integer) rawLine;
                    else if (rawLine instanceof Long) line = Math.toIntExact((Long) rawLine);
                    else if (rawLine instanceof java.math.BigInteger) line = ((java.math.BigInteger) rawLine).intValueExact();
                    else throw invalid();
                } catch (ArithmeticException outOfRange) { throw invalid(); }
                if (line < 1 || !requestedLines.add(line)) throw invalid();
                @SuppressWarnings("unchecked") Map<String, Object> fields = (Map<String, Object>) patch.get("fields");
                if (fields.isEmpty()) throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                perLinePatches.put(line, fields);
            }
        }
        Map<Integer, String> selected = new LinkedHashMap<>();
        Object evidence;
        int available = 0;
        if (standard) {
            available = totalRows(artifact);
            List<Integer> lines = new ArrayList<>(perLinePatches.keySet());
            if (lines.get(lines.size() - 1) > available) throw invalid();
            // Coalesce adjacent selected lines only; never re-read the source or build a full artifact.
            for (int from = 0; from < lines.size();) {
                int first = lines.get(from), end = from + 1;
                while (end < lines.size() && lines.get(end) == first + end - from) end++;
                for (String line : readPage(safeParent, artifact, actorId, role, first - 1, end - from)) {
                    selected.put(first++, line);
                }
                from = end;
            }
            evidence = Arrays.asList(artifactId, artifact.path("sha256").asText(), parentRun.get("snapshotHash"));
        } else {
            List<String> rawLines = artifact == null ? legacyLines(safeParent, artifactId)
                    : readPage(safeParent, artifact, actorId, role, 0, totalRows(artifact));
            for (int i = 0; i < rawLines.size(); i++) {
                String line = rawLines.get(i).trim();
                if (line.isEmpty()) continue;
                available++;
                if (perLinePatches.isEmpty() || perLinePatches.containsKey(i + 1)) selected.put(i + 1, line);
            }
            if (!selected.keySet().containsAll(perLinePatches.keySet())) throw invalid();
            evidence = rawLines;
        }
        String requestHash = replayRequestHash(safeParent, actorId, evidence, safeOverrides,
                standard ? perLinePatches : patches == null ? Collections.emptyList() : patches);
        String ownerToken = UUID.randomUUID().toString();
        String target = snapshot == null ? null : replayTarget(snapshot);
        EtlReplayReceiptStore.Claim claim = target == null
                ? replayReceiptStore.claim(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken)
                : replayReceiptStore.claimTarget(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken,
                        standard ? artifactId : null, new ArrayList<>(perLinePatches.keySet()), target, admission);
        if (!claim.newlyClaimed()) {
            if ("UNKNOWN".equals(claim.state())) {
                throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
            }
            if ("APPLYING".equals(claim.state())) {
                throw new EtlFlowException("ETL_REPLAY_IN_PROGRESS", 409);
            }
            if ("FAILED_KNOWN".equals(claim.state())) {
                throw new EtlFlowException("ETL_REPLAY_PREVIOUSLY_FAILED", 422);
            }
            return claim.receipt();
        }
        String replayReceiptId = claim.replayId();
        List<Map<String, Object>> patchedRecords = new ArrayList<>();
        int writtenToTarget;
        try {
            for (Map.Entry<Integer, String> line : selected.entrySet()) {
                Map<String, Object> entry;
                try { entry = MAPPER.readValue(line.getValue(), MAP_TYPE); }
                catch (IOException ex) { throw unsupported(); }
                if (entry == null || standard && !(entry.get("record") instanceof Map)) throw unsupported();
                @SuppressWarnings("unchecked") Map<String, Object> row = entry.get("record") instanceof Map
                        ? (Map<String, Object>) entry.get("record") : entry;
                if (!standard) row.remove("_rejectReason");
                row.putAll(safeOverrides);
                if (perLinePatches.containsKey(line.getKey())) row.putAll(perLinePatches.get(line.getKey()));
                if (standard) quality.validateAndConvert(row);
                else if (row.isEmpty() || row.containsKey("_rejectReason")
                        || row.keySet().stream().anyMatch(c -> c == null || !c.matches("[A-Za-z0-9_]{1,64}"))) throw invalid();
                patchedRecords.add(row);
            }
            if (patchedRecords.isEmpty()) throw invalid();
            if (target != null) admission.checkWorkerMayWrite();
            writtenToTarget = replayReceiptStore.withWriter(actorId, safeParent, idempotencyKey.trim(), requestHash,
                    ownerToken, target, () -> writeRows(safeParent, snapshot, patchedRecords));
        } catch (EtlFlowException safeFailure) {
            boolean unknown = "ETL_REPLAY_OUTCOME_UNKNOWN".equals(safeFailure.getCode());
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken,
                    unknown ? "UNKNOWN" : "FAILED_KNOWN", null, target);
            throw safeFailure;
        } catch (Exception unexpectedFailure) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "UNKNOWN", null, target);
            throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("parentRunId", safeParent);
        result.put("replayReceiptId", replayReceiptId);
        result.put("mode", "PATCHED_REPLAY");
        result.put("sourceReadCount", 0);
        result.put("realRunTriggered", false);
        result.put("status", "SUCCEEDED");
        result.put("replayed", patchedRecords.size());
        result.put("writtenToTarget", writtenToTarget);
        result.put("skippedUnmodified", available - selected.size());
        result.put("failed", 0);
        result.put("actorId", actorId);
        result.put("overridesApplied", safeOverrides.size() + perLinePatches.size());
        result.put("idempotentReplay", false);
        result.put("createdAt", Instant.now().toString());
        try {
            EtlReplayReceiptStore.Claim finished = replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(),
                    requestHash, ownerToken, "SUCCEEDED", result, target);
            if (!"SUCCEEDED".equals(finished.state())) throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
            return finished.receipt();
        } catch (RuntimeException receiptWriteFailure) {
            // The target may already be committed. Try to replace a still-APPLYING receipt with
            // UNKNOWN; if the SUCCESS update actually committed but its acknowledgement was lost,
            // finish() returns the existing SUCCEEDED receipt and we can safely report it.
            try {
                EtlReplayReceiptStore.Claim resolved = replayReceiptStore.finish(actorId, safeParent,
                        idempotencyKey.trim(), requestHash, ownerToken, "UNKNOWN", null, target);
                if ("SUCCEEDED".equals(resolved.state())) return resolved.receipt();
            } catch (RuntimeException unresolved) {
                receiptWriteFailure.addSuppressed(unresolved);
            }
            throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        }
    }

    public Map<String, Object> listReplayReceipts(String parentRunId, long actorId, String role) {
        if (actorId < 1L || role == null || role.trim().isEmpty()) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        if (!"ADMIN".equalsIgnoreCase(role.trim()) && !"DBA".equalsIgnoreCase(role.trim())) {
            throw new EtlFlowException("ETL_FORBIDDEN", 403);
        }
        String safeParent = requireValidRunId(parentRunId);
        if (replayReceiptStore == null || etlFlowStore == null) {
            throw new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null) {
            throw new EtlFlowException("ETL_RUN_NOT_FOUND", 404);
        }
        checkOwner(parentRun, actorId, role);
        List<Map<String, Object>> receipts = replayReceiptStore.listReceipts(safeParent);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", safeParent);
        out.put("total", receipts.size());
        out.put("receipts", receipts);
        return out;
    }

    public Map<String, Object> resolveReplayReceipt(String parentRunId, String replayId, String targetState,
                                                    String reason, long actorId, String role) {
        if (actorId < 1L || role == null || role.trim().isEmpty()) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        if (!"ADMIN".equalsIgnoreCase(role.trim())) {
            throw new EtlFlowException("ETL_FORBIDDEN", 403);
        }
        String safeParent = requireValidRunId(parentRunId);
        if (replayReceiptStore == null || etlFlowStore == null) {
            throw new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null) {
            throw new EtlFlowException("ETL_RUN_NOT_FOUND", 404);
        }
        String target = jdbcTarget(parentRun);
        if (target == null) throw unsupported();
        return replayReceiptStore.resolveReceipt(safeParent, replayId, targetState, reason, actorId, target);
    }

    private String requireValidRunId(String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        return runId;
    }

    private static boolean isReplayableJdbcCapability(String capabilityVersion) {
        if (capabilityVersion == null || capabilityVersion.trim().isEmpty()) return false;
        String cap = capabilityVersion.trim();
        if (cap.startsWith("jdbc-query-chain-")) return false;
        if (QUALITY_JDBC.equals(cap) || "file-jdbc-v1".equals(cap) || "jdbc-batch-v1".equals(cap)) return true;
        if (cap.startsWith("file-chain-") || cap.startsWith("jdbc-chain-")) return true;
        return false;
    }

    private static void checkOwner(Map<String, Object> run, long actor, String role) {
        if ("ADMIN".equals(role)) return;
        if (!"DBA".equals(role) || (run.containsKey("createBy") && !Long.valueOf(actor).equals(run.get("createBy")))) {
            throw new EtlFlowException("ETL_FORBIDDEN", 403);
        }
    }

    private static boolean quality(JsonNode snapshot) {
        return snapshot != null && QUALITY_JDBC.equals(snapshot.path("capabilityVersion").asText());
    }

    String jdbcTarget(String runId) { return jdbcTarget(etlFlowStore.getRun(runId)); }

    private String jdbcTarget(Map<String, Object> run) {
        if (run == null || !"SUCCEEDED".equals(run.get("status"))) return null;
        JsonNode snapshot = frozenSnapshot(run);
        if (snapshot == null || !isReplayableJdbcCapability(snapshot.path("capabilityVersion").asText())) return null;
        return replayTarget(snapshot);
    }

    private String replayTarget(JsonNode snapshot) {
        String key = owningReplaySink(snapshot).path("tableIdentity").asText("");
        if (!key.matches("[0-9a-f]{64}") || !key.equals(snapshot.path("targetKeys").path(0).asText())) {
            throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        return key;
    }

    private JsonNode frozenSnapshot(Map<String, Object> run) {
        if (!run.containsKey("flowId") && !run.containsKey("versionId")) return null;
        Map<String, Object> version = etlFlowStore.getVersion(String.valueOf(run.get("flowId")), String.valueOf(run.get("versionId")));
        if (version == null || run.get("snapshotHash") == null || !run.get("snapshotHash").equals(version.get("snapshotHash"))
                || !(version.get("snapshot") instanceof JsonNode)) throw unsupported();
        return (JsonNode) version.get("snapshot");
    }

    private List<String> legacyLines(String run, String expectedId) {
        Path file = resolveRejectFile(run);
        List<String> lines = new ArrayList<>();
        try {
            if (!Files.exists(file) || Files.size(file) > MAX_REJECT_ARTIFACT_BYTES) throw unavailable();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((run + "\n").getBytes(StandardCharsets.UTF_8));
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new java.security.DigestInputStream(
                    Files.newInputStream(file), digest), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (lines.size() >= MAX_REJECT_ARTIFACT_ROWS) throw unavailable();
                    lines.add(line);
                }
            }
            if (expectedId != null && !expectedId.equals(hex(digest.digest()))) throw unavailable();
            return lines;
        } catch (IOException | java.security.NoSuchAlgorithmException failure) { throw unavailable(); }
    }

    private int writeRows(String parent, JsonNode snapshot, List<Map<String, Object>> rows) {
        if (snapshot == null && patchedReplayTargetWriter != null) {
            try {
                int count = patchedReplayTargetWriter.writePatchedRows(parent, rows);
                if (count == rows.size()) return count;
            } catch (Exception uncertain) { /* external outcome cannot be inferred */ }
            throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        }
        try {
            if (snapshot == null) throw unsupported();
            return writePatchedRowsToSnapshotTarget(snapshot, rows);
        } catch (EtlFlowException safe) { throw safe; }
        catch (ReplayKnownTargetFailureException known) { throw unsupported(); }
        catch (Exception uncertain) { throw new EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503); }
    }

    private int writePatchedRowsToSnapshotTarget(JsonNode snapshot, List<Map<String, Object>> patchedRows) throws Exception {
        if (dataSourceMapper == null || jdbcConnectionFactory == null) throw new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        JsonNode sourceNodes = snapshot.path("definition").path("nodes");
        JsonNode sink = owningReplaySink(snapshot);
        if (!isReplayableJdbcCapability(snapshot.path("capabilityVersion").asText())) {
            throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        for (JsonNode node : sourceNodes) {
            if ("JDBC_SOURCE".equals(node.path("kind").asText())
                    && "QUERY".equals(node.path("config").path("sourceMode").asText())) {
                throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
            }
        }
        long targetConnectionId = sink.path("connectionId").asLong(-1L);
        String targetDialect = sink.path("dialect").asText("").toUpperCase(java.util.Locale.ROOT);
        boolean mysql = "MYSQL".equals(targetDialect);
        boolean standard = quality(snapshot);
        String targetTable = ReplayTarget.identifier(sink, "table", false);
        String targetSchema = !standard && mysql && !sink.has("schema") ? "" : ReplayTarget.identifier(sink, "schema", mysql);
        String targetCatalog = !standard && !mysql && !sink.has("catalog") ? "" : ReplayTarget.identifier(sink, "catalog", !standard && !mysql);
        if (!(mysql || "POSTGRESQL".equals(targetDialect)) || targetConnectionId < 1L) {
            throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        com.sqlmanager.entity.DataSource ds = dataSourceMapper.selectById(targetConnectionId);
        if (ds == null || !Integer.valueOf(0).equals(ds.getDeleted())) {
            throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        JsonNode connectionRefs = snapshot.path("connections");
        JsonNode connectionRef = null;
        int connectionRefCount = 0;
        if (connectionRefs.isArray()) {
            for (JsonNode ref : connectionRefs) {
                if (ref.path("id").asLong(-1L) == targetConnectionId) {
                    connectionRef = ref;
                    connectionRefCount++;
                }
            }
        }
        if (connectionRefCount != 1 || !connectionRef.path("credentialRef").asText("").equals("datasource:" + targetConnectionId)
                || !com.sqlmanager.service.etl.EtlJdbcCompiler.configurationHash(ds).equals(connectionRef.path("configurationHash").asText())) {
            throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        if (!sink.path("configurationHash").asText("").equals(connectionRef.path("configurationHash").asText())) {
            throw new EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        JsonNode frozenColumns = sink.path("columns");
        if (!frozenColumns.isArray() || frozenColumns.size() < 1 || frozenColumns.size() > 512) {
            throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        Set<String> allowedColumns = new java.util.HashSet<>();
        Set<String> identityColumns = new java.util.HashSet<>();
        for (JsonNode column : frozenColumns) {
            String name = ReplayTarget.identifier(column, "name", false);
            if (column.path("autoIncrement").booleanValue()) identityColumns.add(name);
            if (!allowedColumns.add(name)) {
                throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        int identityRefCount = 0;
        for (JsonNode node : sourceNodes) {
            if ("JDBC_SINK".equals(node.path("kind").asText())
                    && node.path("id").asText().equals(sink.path("nodeId").asText())) identityRefCount++;
        }
        if (identityRefCount != 1 || !sink.path("tableIdentity").asText("").matches("[0-9a-f]{64}")
                || !sink.path("serverIdentity").asText("").matches("[0-9a-f]{64}")) {
            throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        if (standard && (!Long.valueOf(targetConnectionId).equals(ds.getId()) || !targetDialect.equalsIgnoreCase(ds.getDbType())
                || targetCatalog.isEmpty() || mysql != targetSchema.isEmpty())) throw changed();
        if (credentialResolver != null) {
            try { credentialResolver.assertLegacySnapshotCredentialUnchanged(ds); }
            catch (RuntimeException unproven) { throw changed(); }
        }
        String namespace = mysql ? targetCatalog : targetSchema;
        String table = EtlJdbcCompiler.quoted(targetDialect, namespace) + "." + EtlJdbcCompiler.quoted(targetDialect, targetTable);
        int inserted = 0;
        boolean committing = false, committed = false;
        try (java.sql.Connection conn = jdbcConnectionFactory.getConnection(ds)) {
            conn.setNetworkTimeout(Runnable::run, 10000);
            conn.setAutoCommit(false);
            try {
                if (!com.sqlmanager.service.etl.EtlJdbcCompiler.matchesTargetIdentity(conn, targetDialect,
                        namespace, targetTable, sink.get("serverIdentity").asText(), sink.get("tableIdentity").asText())) throw changed();
                if (standard) ReplayTarget.verify(conn, sink, table, mysql);
                if (mysql && patchedRows.stream().anyMatch(row -> !Collections.disjoint(identityColumns, row.keySet()))) {
                    ReplayTarget.requireExplicitZero(conn);
                }
                for (Map<String, Object> row : patchedRows) {
                    if (row.isEmpty() || !allowedColumns.containsAll(row.keySet())) throw unsupported();
                    String identity = !mysql && !Collections.disjoint(identityColumns, row.keySet()) ? " OVERRIDING SYSTEM VALUE" : "";
                    List<String> names = new ArrayList<>();
                    for (String name : row.keySet()) names.add(EtlJdbcCompiler.quoted(targetDialect, name));
                    String sql = "INSERT INTO " + table + " (" + String.join(",", names) + ")" + identity
                            + " VALUES (" + String.join(",", Collections.nCopies(row.size(), "?")) + ")";
                    try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setQueryTimeout(10);
                        int index = 1;
                        for (Object value : row.values()) ReplayTarget.bind(ps, index++, value, mysql);
                        if (ps.executeUpdate() != 1 || ps.getWarnings() != null) throw unsupported();
                        inserted++;
                    }
                }
                committing = true;
                conn.commit();
                committed = true;
            } catch (Exception failure) {
                // Never call setAutoCommit(true) to reset a connection: doing so can commit
                // pending rows if rollback failed. Only a pre-commit, confirmed rollback is known.
                try { conn.rollback(); }
                catch (Exception rollback) { throw new ReplayCommitOutcomeUnknownException(rollback); }
                if (committing) throw new ReplayCommitOutcomeUnknownException(failure);
                throw failure;
            }
        } catch (ReplayCommitOutcomeUnknownException | EtlFlowException safe) {
            if (!committed) throw safe;
        } catch (Exception failure) {
            if (!committed) throw new ReplayKnownTargetFailureException(failure);
            // Closing a dedicated connection cannot undo a confirmed commit.
        }
        return inserted;
    }

    private static EtlFlowException changed() { return new EtlFlowException("ETL_CONNECTION_CHANGED", 409); }

    private JsonNode owningReplaySink(JsonNode snapshot) {
        JsonNode plan = snapshot.path("plan");
        if (plan.hasNonNull("sink")) return plan.path("sink");
        JsonNode sinks = plan.path("sinks");
        if (!sinks.isArray() || sinks.size() != 1) throw new EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        return sinks.get(0);
    }

    private static final class ReplayKnownTargetFailureException extends Exception {
        private ReplayKnownTargetFailureException(Throwable cause) { super(cause); }
    }

    private static final class ReplayCommitOutcomeUnknownException extends Exception {
        private ReplayCommitOutcomeUnknownException(Throwable cause) { super(cause); }
    }

    private static String replayRequestHash(String parentRunId, long actorId, Object rawLines,
                                            Map<String, Object> overrides, Object patches) {
        try {
            TreeMap<String, Object> canonical = new TreeMap<>();
            canonical.put("protocol", "patched-replay-v1");
            canonical.put("parentRunId", parentRunId);
            canonical.put("actorId", actorId);
            canonical.put("artifact", rawLines);
            canonical.put("overrides", canonicalMap(overrides));
            canonical.put("patches", canonicalValue(patches));
            return hex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(canonical)));
        } catch (Exception impossible) { throw new IllegalStateException("Replay request hash unavailable"); }
    }

    private static String hex(byte[] digest) {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest) hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        return hex.toString();
    }

    private static Map<String, Object> canonicalMap(Map<String, Object> values) {
        Map<String, Object> out = new TreeMap<>();
        if (values != null) for (Map.Entry<String, Object> entry : values.entrySet()) out.put(entry.getKey(), canonicalValue(entry.getValue()));
        return out;
    }

    private static Object canonicalValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> sorted = new TreeMap<>();
            ((Map<?, ?>) value).forEach((key, child) -> sorted.put(String.valueOf(key), canonicalValue(child)));
            return sorted;
        }
        if (value instanceof List) {
            List<Object> items = new ArrayList<>();
            for (Object item : (List<?>) value) items.add(canonicalValue(item));
            return items;
        }
        return value;
    }

    private String sanitizeRunId(String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new IllegalArgumentException("Invalid runId: " + runId);
        }
        return runId;
    }

    private Path resolveRejectFile(String safeRunId) {
        Path candidate = rejectBaseDir.resolve(safeRunId + ".ndjson").normalize();
        if (!candidate.startsWith(rejectBaseDir)) {
            throw new IllegalArgumentException("Path traversal detected for runId: " + safeRunId);
        }
        return candidate;
    }
}
