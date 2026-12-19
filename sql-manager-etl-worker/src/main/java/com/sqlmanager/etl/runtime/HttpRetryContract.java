package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Map;

/** Retry changes execution semantics only for these explicitly versioned HTTP capabilities. */
final class HttpRetryContract {
    private static final Map<String, String> BASE_CAPABILITIES = Map.ofEntries(
            Map.entry("http-jdbc-v1-retry-v1", "http-jdbc-v1"),
            Map.entry("http-chain-v1-retry-v1", "http-chain-v1"),
            Map.entry("http-chain-v2-retry-v1", "http-chain-v2"),
            Map.entry("http-chain-v3-retry-v1", "http-chain-v3"),
            Map.entry("http-chain-v4-retry-v1", "http-chain-v4"),
            Map.entry("http-file-output-v1-retry-v1", "http-file-output-v1"),
            Map.entry("http-file-output-v2-retry-v1", "http-file-output-v2"),
            Map.entry("http-file-output-v3-retry-v1", "http-file-output-v3"),
            Map.entry("http-file-output-v4-retry-v1", "http-file-output-v4"),
            Map.entry("http-file-output-v5-retry-v1", "http-file-output-v5"),
            Map.entry("http-file-output-v6-retry-v1", "http-file-output-v6"),
            Map.entry("http-file-output-v7-retry-v1", "http-file-output-v7"),
            Map.entry("http-file-output-v8-retry-v1", "http-file-output-v8"),
            Map.entry("http-file-output-v9-retry-v1", "http-file-output-v9"),
            Map.entry("http-file-output-v10-retry-v1", "http-file-output-v10"),
            Map.entry("http-file-output-v11-retry-v1", "http-file-output-v11"),
            Map.entry("http-file-output-v12-retry-v1", "http-file-output-v12"));

    private HttpRetryContract() { }

    static String baseCapability(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return BASE_CAPABILITIES.getOrDefault(capability, capability);
    }

    static boolean jdbc(String capability) {
        return "http-jdbc-v1".equals(baseCapability(capability));
    }

    static int maxRetries(JsonNode source, String capability) throws IOException {
        boolean required = BASE_CAPABILITIES.containsKey(QualityCapability.baseCapability(capability));
        if (source.has("retry") != required) throw WorkerJson.invalid();
        if (!required) return 0;
        JsonNode retry = WorkerJson.object(source, "retry");
        WorkerJson.fields(retry, "policyId", "maxRetries");
        if (!"http-status-retry-v1".equals(WorkerJson.text(retry, "policyId", 64, false))) throw WorkerJson.invalid();
        return (int) WorkerJson.integer(retry, "maxRetries", 0, 3);
    }
}
