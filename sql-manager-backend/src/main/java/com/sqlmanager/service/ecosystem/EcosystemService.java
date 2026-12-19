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
import java.security.NoSuchAlgorithmException;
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

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final Path rejectBaseDir;
    private final Map<String, Map<String, Object>> legacyReplayReceipts = Collections.synchronizedMap(
            new LinkedHashMap<String, Map<String, Object>>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> eldest) {
                    return size() > 256;
                }
            }
    );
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
    private PatchedReplayTargetWriter patchedReplayTargetWriter;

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
        Map<String, Object> caps = new LinkedHashMap<String, Object>();
        caps.put("capabilityVersion", "file-dag-v9");
        caps.put("fileFormats", Arrays.asList("CSV", "JSON", "NDJSON", "XLSX"));
        caps.put("parquetSupported", false);
        caps.put("storageSchemes", Arrays.asList("LOCAL", "S3", "OSS", "MINIO", "SFTP", "HTTP", "HTTPS"));
        caps.put("nonRelationalConnectors", Arrays.asList("ELASTICSEARCH", "REDIS", "MONGODB"));
        Map<String, Object> spill = new LinkedHashMap<String, Object>();
        spill.put("enabled", true);
        spill.put("operators", Arrays.asList("SORT", "DEDUP", "GROUP_BY"));
        spill.put("defaultMaxSpillBytes", 1073741824L);
        caps.put("externalSpill", spill);
        caps.put("rejectReplaySupported", true);
        caps.put("rejectReplayMode", "PATCHED_ONLY_NO_SOURCE_RESCAN");
        return caps;
    }

    public Map<String, Object> listRejects(String runId, int limit) {
        return listRejects(runId, limit, 0L, null);
    }

    public Map<String, Object> listRejects(String runId, int limit, long actorId, String role) {
        String safeRunId = sanitizeRunId(runId);
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? 200 : limit, 2000));
        List<Map<String, Object>> records = new ArrayList<Map<String, Object>>();
        String source = "LOCAL_FILE";
        List<String> lines = readRejectLinesFromDurableStore(safeRunId, actorId, role);
        if (lines != null) {
            source = "DURABLE_ARTIFACT_STORE";
            int lineNo = 0;
            for (String line : lines) {
                lineNo++;
                if (records.size() >= boundedLimit) break;
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                records.add(parseRejectLine(lineNo, trimmed));
            }
        } else {
            Path file = resolveRejectFile(safeRunId);
            if (Files.exists(file)) {
                try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    int lineNo = 0;
                    while ((line = reader.readLine()) != null && records.size() < boundedLimit) {
                        lineNo++;
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        records.add(parseRejectLine(lineNo, trimmed));
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Failed to read reject artifact for run " + safeRunId, e);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("runId", safeRunId);
        out.put("source", source);
        out.put("totalReturned", records.size());
        out.put("records", records);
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

    private List<String> readRejectLinesFromDurableStore(String safeRunId, long actorId, String role) {
        if (rejectArtifactAccessService == null) return null;
        if (actorId < 1L || role == null || role.trim().isEmpty()) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode obs = rejectArtifactAccessService.read(safeRunId, actorId, role);
            if (obs == null) {
                // Non-reject-artifact capabilities (e.g. file-jdbc-v1 / jdbc-batch-v1) return null after ACL checks pass.
                return null;
            }
            if (!"CONFIRMED".equals(obs.path("status").asText())) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
            }
            String artifactId = obs.path("artifact").path("artifactId").asText("");
            if (artifactId.isEmpty()) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
            com.sqlmanager.service.etl.EtlRejectArtifactAccessService.Download download =
                    rejectArtifactAccessService.open(safeRunId, artifactId, actorId, role);
            List<String> lines = new ArrayList<>();
            int totalBytes = 0;
            try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(download.getContent(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    totalBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                    if (totalBytes > MAX_REJECT_ARTIFACT_BYTES || lines.size() >= MAX_REJECT_ARTIFACT_ROWS) {
                        throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
                    }
                    lines.add(line);
                }
            }
            return lines;
        } catch (com.sqlmanager.service.etl.EtlFlowException safe) {
            throw safe;
        } catch (Exception unavailable) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
        }
    }

    private static final int MAX_REJECT_ARTIFACT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_REJECT_ARTIFACT_ROWS = 100_000;

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides) {
        throw new com.sqlmanager.service.etl.EtlFlowException("ETL_AUTH_REQUIRED", 401);
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides,
                                             long actorId, String idempotencyKey) {
        if (actorId < 1L) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_AUTH_REQUIRED", 401);
        return replayRejects(parentRunId, overrides, Collections.<Map<String, Object>>emptyList(),
                actorId, "ADMIN", idempotencyKey);
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides,
                                             List<Map<String, Object>> patches,
                                             long actorId, String role, String idempotencyKey) {
        String safeParent = sanitizeRunId(parentRunId);
        if (actorId < 1L || idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        if (replayReceiptStore == null) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        if (etlFlowStore == null) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null || !"SUCCEEDED".equals(parentRun.get("status"))) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }

        List<String> rawLines = readRejectLinesFromDurableStore(safeParent, actorId, role);
        if (rawLines == null) {
            Path file = resolveRejectFile(safeParent);
            if (!Files.exists(file)) {
                if (rejectArtifactAccessService != null) {
                    throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
                }
                throw new IllegalArgumentException("Reject artifact not found for run: " + safeParent);
            }
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                rawLines = new ArrayList<>();
                int totalBytes = 0;
                String line;
                while ((line = reader.readLine()) != null) {
                    totalBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                    if (totalBytes > MAX_REJECT_ARTIFACT_BYTES || rawLines.size() >= MAX_REJECT_ARTIFACT_ROWS) {
                        throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409);
                    }
                    rawLines.add(line);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to replay reject artifact for run " + safeParent, e);
            }
        }

        Map<String, Object> safeOverrides = overrides == null ? Collections.emptyMap() : overrides;
        Map<Integer, Map<String, Object>> perLinePatches = new LinkedHashMap<>();
        Set<Integer> requestedLines = new java.util.LinkedHashSet<>();
        if (patches != null) {
            for (Map<String, Object> patch : patches) {
                if (patch == null || !(patch.get("lineNumber") instanceof Number) || !(patch.get("fields") instanceof Map)) {
                    throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                }
                Number rawLine = (Number) patch.get("lineNumber");
                final int line;
                try {
                    java.math.BigDecimal exact = new java.math.BigDecimal(rawLine.toString()).stripTrailingZeros();
                    if (exact.scale() > 0 || exact.compareTo(java.math.BigDecimal.ONE) < 0
                            || exact.compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                        throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                    }
                    line = exact.intValueExact();
                } catch (NumberFormatException | ArithmeticException invalidLine) {
                    throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                }
                if (line < 1 || !requestedLines.add(line)) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                @SuppressWarnings("unchecked") Map<String, Object> fields = (Map<String, Object>) patch.get("fields");
                if (fields.isEmpty()) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
                perLinePatches.put(line, fields);
            }
        }
        Set<Integer> selectableLines = new java.util.HashSet<>();
        for (int index = 0; index < rawLines.size(); index++) {
            if (!rawLines.get(index).trim().isEmpty()) selectableLines.add(index + 1);
        }
        if (!perLinePatches.isEmpty()) {
            for (Integer line : perLinePatches.keySet()) {
                if (!selectableLines.contains(line)) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
            }
        }
        boolean selectiveMode = !perLinePatches.isEmpty();
        String requestHash = replayRequestHash(safeParent, actorId, rawLines, safeOverrides, patches == null ? Collections.emptyList() : patches);
        String ownerToken = UUID.randomUUID().toString();
        EtlReplayReceiptStore.Claim claim = replayReceiptStore.claim(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken);
        if (!claim.newlyClaimed()) {
            if ("UNKNOWN".equals(claim.state())) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
            }
            if ("APPLYING".equals(claim.state())) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_IN_PROGRESS", 409);
            }
            if ("FAILED_KNOWN".equals(claim.state())) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_PREVIOUSLY_FAILED", 422);
            }
            return claim.receipt();
        }
        String replayReceiptId = claim.replayId();
        int replayed = 0;
        int skippedUnmodified = 0;
        int failed = 0;
        List<Map<String, Object>> patchedRecords = new ArrayList<>();

        int lineNo = 0;
        for (String line : rawLines) {
            lineNo++;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (selectiveMode && !perLinePatches.containsKey(lineNo)) {
                skippedUnmodified++;
                continue;
            }
            try {
                Map<String, Object> entry = MAPPER.readValue(trimmed, MAP_TYPE);
                Map<String, Object> record = entry.get("record") instanceof Map
                        ? new LinkedHashMap<>((Map<String, Object>) entry.get("record")) : new LinkedHashMap<>(entry);
                record.remove("_rejectReason");
                for (Map.Entry<String, Object> override : safeOverrides.entrySet()) record.put(override.getKey(), override.getValue());
                Map<String, Object> rowPatch = perLinePatches.get(lineNo);
                if (rowPatch != null) for (Map.Entry<String, Object> field : rowPatch.entrySet()) record.put(field.getKey(), field.getValue());
                patchedRecords.add(record);
                replayed++;
            } catch (Exception malformed) {
                failed++;
            }
        }
        if (!perLinePatches.isEmpty() && replayed != perLinePatches.size()) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        if (patchedRecords.isEmpty()) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        if (failed > 0) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        for (Map<String, Object> record : patchedRecords) {
            if (record.isEmpty() || record.containsKey("_rejectReason")
                    || record.keySet().stream().anyMatch(column -> column == null || !column.matches("[A-Za-z0-9_]{1,64}"))) {
                replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
            }
        }

        Path patchedFile = rejectBaseDir.resolve(replayReceiptId + ".patched.ndjson").normalize();
        try {
            Files.createDirectories(rejectBaseDir);
            StringBuilder content = new StringBuilder();
            for (Map<String, Object> record : patchedRecords) content.append(MAPPER.writeValueAsString(record)).append('\n');
            Files.write(patchedFile, content.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }

        int writtenToTarget;
        try {
            if (patchedReplayTargetWriter != null) {
                try {
                    writtenToTarget = patchedReplayTargetWriter.writePatchedRows(safeParent, patchedRecords);
                } catch (Exception writerFailure) {
                    // A writer exception does not prove that the external side effect did not happen.
                    throw new ReplayCommitOutcomeUnknownException(writerFailure);
                }
            } else {
                writtenToTarget = writePatchedRowsToSnapshotTarget(safeParent, patchedRecords);
            }
            if (writtenToTarget != patchedRecords.size()) throw new IllegalStateException("Replay target acknowledgement mismatch");
        } catch (com.sqlmanager.service.etl.EtlFlowException knownBeforeTarget) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw knownBeforeTarget;
        } catch (IllegalArgumentException deterministicWriteFailure) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        } catch (ReplayKnownTargetFailureException knownTargetFailure) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "FAILED_KNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        } catch (ReplayCommitOutcomeUnknownException uncertainCommit) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "UNKNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        } catch (Exception unexpectedFailure) {
            replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash, ownerToken, "UNKNOWN", null);
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("parentRunId", safeParent);
        result.put("replayReceiptId", replayReceiptId);
        result.put("mode", "PATCHED_REPLAY");
        result.put("sourceReadCount", 0);
        result.put("patchedArtifactPath", patchedFile.toString());
        result.put("realRunTriggered", false);
        result.put("status", "SUCCEEDED");
        result.put("replayed", replayed);
        result.put("writtenToTarget", writtenToTarget);
        result.put("skippedUnmodified", skippedUnmodified);
        result.put("failed", failed);
        result.put("actorId", actorId);
        result.put("overridesApplied", safeOverrides.size() + perLinePatches.size());
        result.put("idempotentReplay", false);
        result.put("createdAt", Instant.now().toString());
        result.put("samplePatched", patchedRecords.subList(0, Math.min(5, patchedRecords.size())));
        try {
            return replayReceiptStore.finish(actorId, safeParent, idempotencyKey.trim(), requestHash,
                    ownerToken, "SUCCEEDED", result).receipt();
        } catch (RuntimeException receiptWriteFailure) {
            // The target may already be committed. Try to replace a still-APPLYING receipt with
            // UNKNOWN; if the SUCCESS update actually committed but its acknowledgement was lost,
            // finish() returns the existing SUCCEEDED receipt and we can safely report it.
            try {
                EtlReplayReceiptStore.Claim resolved = replayReceiptStore.finish(actorId, safeParent,
                        idempotencyKey.trim(), requestHash, ownerToken, "UNKNOWN", null);
                if ("SUCCEEDED".equals(resolved.state())) return resolved.receipt();
            } catch (RuntimeException unresolved) {
                receiptWriteFailure.addSuppressed(unresolved);
            }
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
        }
    }

    public Map<String, Object> listReplayReceipts(String parentRunId, long actorId, String role) {
        if (actorId < 1L || role == null || role.trim().isEmpty()) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        if (!"ADMIN".equalsIgnoreCase(role.trim()) && !"DBA".equalsIgnoreCase(role.trim())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_FORBIDDEN", 403);
        }
        String safeParent = requireValidRunId(parentRunId);
        if (replayReceiptStore == null || etlFlowStore == null) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_RUN_NOT_FOUND", 404);
        }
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
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        if (!"ADMIN".equalsIgnoreCase(role.trim())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_FORBIDDEN", 403);
        }
        String safeParent = requireValidRunId(parentRunId);
        if (replayReceiptStore == null || etlFlowStore == null) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        Map<String, Object> parentRun = etlFlowStore.getRun(safeParent);
        if (parentRun == null) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_RUN_NOT_FOUND", 404);
        }
        return replayReceiptStore.resolveReceipt(safeParent, replayId, targetState, reason, actorId);
    }

    private String requireValidRunId(String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        return runId;
    }

    private static boolean isReplayableJdbcCapability(String capabilityVersion) {
        if (capabilityVersion == null || capabilityVersion.trim().isEmpty()) return false;
        String cap = capabilityVersion.trim();
        if (cap.startsWith("jdbc-query-chain-")) return false;
        if ("file-jdbc-v1".equals(cap) || "jdbc-batch-v1".equals(cap)) return true;
        if (cap.startsWith("file-chain-") || cap.startsWith("jdbc-chain-")) return true;
        return false;
    }

    /**
     * Resolves ONLY the target sink connection & table from the parent run's frozen snapshot and inserts
     * ONLY the patched rows inside a single transaction. Never opens or queries the source connection.
     * Returns -1 when no durable parent run / JDBC sink metadata is available.
     */
    private int writePatchedRowsToSnapshotTarget(String parentRunId, List<Map<String, Object>> patchedRows) throws Exception {
        if (etlFlowStore == null || dataSourceMapper == null || jdbcConnectionFactory == null) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        Map<String, Object> parentRun;
        try { parentRun = etlFlowStore.getRun(parentRunId); }
        catch (Exception unavailable) { throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503); }
        if (parentRun == null || !"SUCCEEDED".equals(parentRun.get("status"))) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        String expectedSnapshotHash = String.valueOf(parentRun.get("snapshotHash"));
        String flowId = String.valueOf(parentRun.get("flowId"));
        String versionId = String.valueOf(parentRun.get("versionId"));
        Map<String, Object> version;
        try {
            version = etlFlowStore.getVersion(flowId, versionId);
        } catch (RuntimeException unavailable) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        }
        if (version == null || !expectedSnapshotHash.equals(version.get("snapshotHash"))
                || !(version.get("snapshot") instanceof com.fasterxml.jackson.databind.JsonNode)) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        com.fasterxml.jackson.databind.JsonNode snapshot = (com.fasterxml.jackson.databind.JsonNode) version.get("snapshot");
        com.fasterxml.jackson.databind.JsonNode sourceNodes = snapshot.path("definition").path("nodes");
        com.fasterxml.jackson.databind.JsonNode sink = owningReplaySink(snapshot);
        if (!isReplayableJdbcCapability(snapshot.path("capabilityVersion").asText())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        for (com.fasterxml.jackson.databind.JsonNode node : sourceNodes) {
            if ("JDBC_SOURCE".equals(node.path("kind").asText())
                    && "QUERY".equals(node.path("config").path("sourceMode").asText())) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
            }
        }
        long targetConnectionId = sink.path("connectionId").asLong(-1L);
        String targetTable = sink.path("table").asText("");
        String targetSchema = sink.path("schema").asText("");
        String targetCatalog = sink.path("catalog").asText("");
        String targetDialect = sink.path("dialect").asText("").toUpperCase(java.util.Locale.ROOT);
        if (!("MYSQL".equals(targetDialect) || "POSTGRESQL".equals(targetDialect))
                || targetConnectionId < 1L || !targetTable.matches("[A-Za-z0-9_]{1,128}")
                || (!targetSchema.isEmpty() && !targetSchema.matches("[A-Za-z0-9_]{1,128}"))
                || (!targetCatalog.isEmpty() && !targetCatalog.matches("[A-Za-z0-9_]{1,128}"))) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        com.sqlmanager.entity.DataSource ds = dataSourceMapper.selectById(targetConnectionId);
        if (ds == null || !Integer.valueOf(0).equals(ds.getDeleted())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        com.fasterxml.jackson.databind.JsonNode connectionRefs = snapshot.path("connections");
        com.fasterxml.jackson.databind.JsonNode connectionRef = null;
        int connectionRefCount = 0;
        if (connectionRefs.isArray()) {
            for (com.fasterxml.jackson.databind.JsonNode ref : connectionRefs) {
                if (ref.path("id").asLong(-1L) == targetConnectionId) {
                    connectionRef = ref;
                    connectionRefCount++;
                }
            }
        }
        if (connectionRefCount != 1 || !connectionRef.path("credentialRef").asText("").equals("datasource:" + targetConnectionId)
                || !com.sqlmanager.service.etl.EtlJdbcCompiler.configurationHash(ds).equals(connectionRef.path("configurationHash").asText())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        if (!sink.path("configurationHash").asText("").equals(connectionRef.path("configurationHash").asText())) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_CONNECTION_CHANGED", 409);
        }
        com.fasterxml.jackson.databind.JsonNode frozenSink = owningReplaySink(snapshot);
        com.fasterxml.jackson.databind.JsonNode frozenColumns = frozenSink.path("columns");
        if (!frozenColumns.isArray() || frozenColumns.size() < 1 || frozenColumns.size() > 512) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        Set<String> allowedColumns = new java.util.HashSet<>();
        for (com.fasterxml.jackson.databind.JsonNode column : frozenColumns) {
            String name = column.path("name").asText("");
            if (!name.matches("[A-Za-z0-9_]{1,64}") || !allowedColumns.add(name)) {
                throw new com.sqlmanager.service.etl.EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        int identityRefCount = 0;
        for (com.fasterxml.jackson.databind.JsonNode node : sourceNodes) {
            if ("JDBC_SINK".equals(node.path("kind").asText())
                    && node.path("id").asText().equals(frozenSink.path("nodeId").asText())) identityRefCount++;
        }
        if (identityRefCount != 1 || !frozenSink.path("tableIdentity").asText("").matches("[0-9a-f]{64}")
                || !frozenSink.path("serverIdentity").asText("").matches("[0-9a-f]{64}")) {
            throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        }
        int inserted = 0;
        boolean targetCommitted = false;
        try {
            java.sql.Connection targetConnection = jdbcConnectionFactory.getConnection(ds);
            try {
                if (!com.sqlmanager.service.etl.EtlJdbcCompiler.matchesTargetIdentity(targetConnection, targetDialect,
                        "MYSQL".equals(targetDialect) ? targetCatalog : targetSchema, targetTable,
                        frozenSink.path("serverIdentity").asText(), frozenSink.path("tableIdentity").asText())) {
                    try { targetConnection.close(); } catch (Exception ignored) { }
                    throw new com.sqlmanager.service.etl.EtlFlowException("ETL_CONNECTION_CHANGED", 409);
                }
            } catch (com.sqlmanager.service.etl.EtlFlowException identityRejected) {
                try { targetConnection.close(); } catch (Exception ignored) { }
                throw identityRejected;
            } catch (Exception identityCheckFailure) {
                try { targetConnection.close(); } catch (Exception ignored) { }
                throw identityCheckFailure;
            }
            try (java.sql.Connection conn = targetConnection) {
                String qualifiedTable = "MYSQL".equals(targetDialect)
                        ? "`" + (targetCatalog.isEmpty() ? targetSchema : targetCatalog) + "`.`" + targetTable + "`"
                        : "\"" + targetSchema + "\".\"" + targetTable + "\"";
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    for (Map<String, Object> row : patchedRows) {
                        if (row.isEmpty()) continue;
                        List<String> cols = new ArrayList<String>();
                        List<Object> vals = new ArrayList<Object>();
                        for (Map.Entry<String, Object> e : row.entrySet()) {
                            String col = e.getKey();
                            if (col == null || !allowedColumns.contains(col)) {
                                throw new IllegalArgumentException("Patched reject column is not present in frozen sink schema");
                            }
                            cols.add(col);
                            vals.add(e.getValue());
                        }
                        StringBuilder sql = new StringBuilder("INSERT INTO ").append(qualifiedTable).append(" (");
                        StringBuilder ph = new StringBuilder();
                        for (int i = 0; i < cols.size(); i++) {
                            if (i > 0) { sql.append(", "); ph.append(", "); }
                            String identifier = "MYSQL".equals(targetDialect) ? "`" + cols.get(i) + "`" : "\"" + cols.get(i) + "\"";
                            sql.append(identifier);
                            ph.append("?");
                        }
                        sql.append(") VALUES (").append(ph).append(")");
                        try (java.sql.PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                            for (int i = 0; i < vals.size(); i++) {
                                ps.setObject(i + 1, vals.get(i));
                            }
                            inserted += ps.executeUpdate();
                        }
                    }
                    try {
                        conn.commit();
                        targetCommitted = true;
                    } catch (Exception commitFailure) {
                        throw new ReplayCommitOutcomeUnknownException(commitFailure);
                    }
                } catch (ReplayCommitOutcomeUnknownException uncertainCommit) {
                    try { conn.rollback(); } catch (Exception rollbackFailure) { uncertainCommit.addSuppressed(rollbackFailure); }
                    throw uncertainCommit;
                } catch (Exception ex) {
                    try {
                        conn.rollback();
                        throw new ReplayKnownTargetFailureException(ex);
                    } catch (ReplayKnownTargetFailureException knownRollback) {
                        throw knownRollback;
                    } catch (Exception rollbackFailure) {
                        ex.addSuppressed(rollbackFailure);
                        throw new ReplayCommitOutcomeUnknownException(ex);
                    }
                } finally {
                    try { conn.setAutoCommit(prevAuto); } catch (Exception ignored) { }
                }
            } catch (Exception closeOrTargetFailure) {
                if (!targetCommitted) throw closeOrTargetFailure;
                // Commit already succeeded; closing the target connection must not turn a durable commit into UNKNOWN.
            }
        } catch (ReplayCommitOutcomeUnknownException uncertain) {
            throw uncertain;
        } catch (com.sqlmanager.service.etl.EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (Exception targetConnectionFailure) {
            if (targetCommitted) throw new ReplayCommitOutcomeUnknownException(targetConnectionFailure);
            throw new ReplayKnownTargetFailureException(targetConnectionFailure);
        }
        return inserted;
    }

    private com.fasterxml.jackson.databind.JsonNode owningReplaySink(com.fasterxml.jackson.databind.JsonNode snapshot) {
        com.fasterxml.jackson.databind.JsonNode plan = snapshot.path("plan");
        if (plan.hasNonNull("sink")) return plan.path("sink");
        com.fasterxml.jackson.databind.JsonNode sinks = plan.path("sinks");
        if (!sinks.isArray() || sinks.size() != 1) throw new com.sqlmanager.service.etl.EtlFlowException("ETL_REPLAY_UNSUPPORTED", 422);
        return sinks.get(0);
    }

    private static final class ReplayKnownTargetFailureException extends Exception {
        private ReplayKnownTargetFailureException(Throwable cause) { super(cause); }
    }

    private static final class ReplayCommitOutcomeUnknownException extends Exception {
        private ReplayCommitOutcomeUnknownException(Throwable cause) { super(cause); }
    }

    private static String replayRequestHash(String parentRunId, long actorId, List<String> rawLines,
                                            Map<String, Object> overrides, List<Map<String, Object>> patches) {
        try {
            TreeMap<String, Object> canonical = new TreeMap<>();
            canonical.put("protocol", "patched-replay-v1");
            canonical.put("parentRunId", parentRunId);
            canonical.put("actorId", actorId);
            canonical.put("artifact", rawLines);
            canonical.put("overrides", canonicalMap(overrides));
            canonical.put("patches", canonicalValue(patches));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(canonical));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
            return hex.toString();
        } catch (Exception impossible) { throw new IllegalStateException("Replay request hash unavailable"); }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> legacyReplayRejects(String safeParent, Map<String, Object> overrides, List<Map<String, Object>> patches) {
        Map<String, Object> cached = legacyReplayReceipts.get(safeParent + "::" + String.valueOf(overrides) + "::" + String.valueOf(patches));
        if (cached != null) return new LinkedHashMap<>(cached);
        List<String> raw;
        try { raw = Files.readAllLines(resolveRejectFile(safeParent), StandardCharsets.UTF_8); }
        catch (IOException failure) { throw new IllegalArgumentException("Reject artifact not found for run: " + safeParent, failure); }
        List<Map<String, Object>> records = new ArrayList<>();
        for (String line : raw) {
            try {
                Map<String, Object> record = MAPPER.readValue(line.trim(), MAP_TYPE);
                record.remove("_rejectReason");
                if (overrides != null) record.putAll(overrides);
                records.add(record);
            } catch (Exception ignored) { }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("parentRunId", safeParent); result.put("replayRunId", "legacy-" + UUID.randomUUID());
        result.put("mode", "PATCHED_REPLAY"); result.put("sourceReadCount", 0); result.put("realRunTriggered", false);
        result.put("status", "PATCHED_ONLY"); result.put("replayed", records.size()); result.put("writtenToTarget", 0);
        result.put("failed", 0); result.put("idempotentReplay", false); result.put("samplePatched", records);
        legacyReplayReceipts.put(safeParent + "::" + String.valueOf(overrides) + "::" + String.valueOf(patches), result);
        return result;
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
