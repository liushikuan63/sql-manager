package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * P7 Reject Replay Executor: reads rejected records from an NDJSON reject artifact,
 * applies optional field patches/defaults, and replays each record through a target processor.
 */
public final class RejectReplayExecutor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private RejectReplayExecutor() {
    }

    public record ReplayResult(int totalRead, int replayedSucceeded, int stillRejected, List<String> errors) {
    }

    public static ReplayResult replayNdjson(
            Path rejectArtifact,
            Map<String, Object> fieldOverrides,
            Function<Map<String, Object>, Boolean> targetProcessor) throws IOException {
        int total = 0;
        int succeeded = 0;
        int rejected = 0;
        List<String> errors = new ArrayList<>();

        try (BufferedReader br = Files.newBufferedReader(rejectArtifact, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                total++;
                try {
                    Map<String, Object> entry = MAPPER.readValue(trimmed, MAP_TYPE);
                    Map<String, Object> record;
                    if (entry.get("record") instanceof Map<?, ?> nested) {
                        record = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> e : nested.entrySet()) {
                            record.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    } else {
                        record = new LinkedHashMap<>(entry);
                    }
                    if (fieldOverrides != null && !fieldOverrides.isEmpty()) {
                        record.putAll(fieldOverrides);
                    }
                    boolean ok = Boolean.TRUE.equals(targetProcessor.apply(record));
                    if (ok) {
                        succeeded++;
                    } else {
                        rejected++;
                        errors.add("Row " + total + " rejected by target processor");
                    }
                } catch (Exception ex) {
                    rejected++;
                    errors.add("Row " + total + " failed: " + ex.getMessage());
                }
            }
        }
        return new ReplayResult(total, succeeded, rejected, errors);
    }
}
