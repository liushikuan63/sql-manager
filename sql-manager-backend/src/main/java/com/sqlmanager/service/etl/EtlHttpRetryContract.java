package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Explicit capability opt-in prevents a retry field from changing a historical snapshot. */
final class EtlHttpRetryContract {
    private static final Map<String, String> BASE_CAPABILITIES;

    static {
        Map<String, String> capabilities = new LinkedHashMap<>();
        for (String legacy : Arrays.asList("http-jdbc-v1", "http-chain-v1", "http-chain-v2", "http-chain-v3", "http-chain-v4",
                "http-file-output-v1", "http-file-output-v2", "http-file-output-v3", "http-file-output-v4",
                "http-file-output-v5", "http-file-output-v6", "http-file-output-v7", "http-file-output-v8",
                "http-file-output-v9", "http-file-output-v10", "http-file-output-v11", "http-file-output-v12")) {
            capabilities.put(legacy + "-retry-v1", legacy);
        }
        BASE_CAPABILITIES = Collections.unmodifiableMap(capabilities);
    }

    private EtlHttpRetryContract() { }

    static void validate(JsonNode retry) {
        EtlGraphContract.fields(retry, "policyId", "maxRetries");
        if (retry.size() != 2 || !"http-status-retry-v1".equals(
                EtlGraphContract.text(retry, "policyId", 64, false))) throw invalid();
        EtlGraphContract.integer(retry, "maxRetries", 0, 3);
    }

    static boolean requiresRetry(String capability) {
        return BASE_CAPABILITIES.containsKey(EtlQualityContract.baseCapability(capability));
    }

    static String baseCapability(String capability) {
        capability = EtlQualityContract.baseCapability(capability);
        String base = BASE_CAPABILITIES.get(capability);
        return base == null ? capability : base;
    }

    static String capability(String legacyCapability, JsonNode graph) {
        for (JsonNode node : graph.path("nodes")) {
            if ("HTTP_SOURCE".equals(node.path("kind").asText()) && node.path("config").has("retry")) {
                String retryCapability = legacyCapability + "-retry-v1";
                if (!requiresRetry(retryCapability)) throw invalid();
                return retryCapability;
            }
        }
        return legacyCapability;
    }

    static void bind(String capability, JsonNode config, JsonNode source) {
        boolean required = requiresRetry(capability);
        if (config.has("retry") != required || source.has("retry") != required) throw invalid();
        if (required) {
            validate(config.get("retry"));
            validate(source.get("retry"));
            if (!EtlChainPlanner.same(config.get("retry"), source.get("retry"))) throw invalid();
        }
    }

    private static EtlGraphContract.ContractException invalid() {
        return EtlGraphContract.invalid("ETL_HTTP_RETRY_INVALID");
    }
}
