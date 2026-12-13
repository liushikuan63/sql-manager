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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P7 Ecosystem capabilities & Reject Replay service.
 */
@Service
public class EcosystemService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final Path rejectBaseDir;

    public EcosystemService(@Value("${sqlmanager.etl.reject-dir:${java.io.tmpdir}/dataforge-rejects}") String rejectDir) {
        this.rejectBaseDir = Paths.get(rejectDir).toAbsolutePath().normalize();
    }

    public Map<String, Object> getCapabilities() {
        Map<String, Object> caps = new LinkedHashMap<String, Object>();
        caps.put("capabilityVersion", "file-dag-v9");
        caps.put("fileFormats", Arrays.asList("CSV", "JSON", "NDJSON", "XLSX", "PARQUET"));
        caps.put("storageSchemes", Arrays.asList("LOCAL", "S3", "OSS", "MINIO", "SFTP", "HTTP", "HTTPS"));
        caps.put("nonRelationalConnectors", Arrays.asList("ELASTICSEARCH", "REDIS", "MONGODB"));
        Map<String, Object> spill = new LinkedHashMap<String, Object>();
        spill.put("enabled", true);
        spill.put("operators", Arrays.asList("SORT", "DEDUP", "GROUP_BY"));
        spill.put("defaultMaxSpillBytes", 1073741824L);
        caps.put("externalSpill", spill);
        caps.put("rejectReplaySupported", true);
        return caps;
    }

    public Map<String, Object> listRejects(String runId, int limit) {
        String safeRunId = sanitizeRunId(runId);
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? 200 : limit, 2000));
        Path file = resolveRejectFile(safeRunId);
        List<Map<String, Object>> records = new ArrayList<Map<String, Object>>();
        if (Files.exists(file)) {
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                int lineNo = 0;
                while ((line = reader.readLine()) != null && records.size() < boundedLimit) {
                    lineNo++;
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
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
                    records.add(entry);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read reject artifact for run " + safeRunId, e);
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("runId", safeRunId);
        out.put("totalReturned", records.size());
        out.put("records", records);
        return out;
    }

    public Map<String, Object> replayRejects(String parentRunId, Map<String, Object> overrides) {
        String safeParent = sanitizeRunId(parentRunId);
        Path file = resolveRejectFile(safeParent);
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("Reject artifact not found for run: " + safeParent);
        }
        Map<String, Object> safeOverrides = overrides == null ? Collections.<String, Object>emptyMap() : overrides;
        String replayRunId = "replay-" + safeParent + "-" + UUID.randomUUID().toString().substring(0, 8);
        int replayed = 0;
        int failed = 0;
        List<Map<String, Object>> patchedRecords = new ArrayList<Map<String, Object>>();

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    Map<String, Object> record = new LinkedHashMap<String, Object>(MAPPER.readValue(trimmed, MAP_TYPE));
                    record.remove("_rejectReason");
                    for (Map.Entry<String, Object> ov : safeOverrides.entrySet()) {
                        record.put(ov.getKey(), ov.getValue());
                    }
                    patchedRecords.add(record);
                    replayed++;
                } catch (Exception ex) {
                    failed++;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to replay reject artifact for run " + safeParent, e);
        }

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("parentRunId", safeParent);
        result.put("replayRunId", replayRunId);
        result.put("replayed", replayed);
        result.put("failed", failed);
        result.put("overridesApplied", safeOverrides.size());
        result.put("createdAt", Instant.now().toString());
        result.put("samplePatched", patchedRecords.isEmpty() ? Collections.emptyList()
                : patchedRecords.subList(0, Math.min(5, patchedRecords.size())));
        return result;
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
