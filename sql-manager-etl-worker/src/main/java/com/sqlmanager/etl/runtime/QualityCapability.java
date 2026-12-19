package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Must match the backend's explicit list. Unknown extensions are left intact and rejected. */
final class QualityCapability {
    private static final Map<String, String> BASES;
    static {
        Map<String, String> bases = new LinkedHashMap<>();
        for (String base : new String[]{"file-chain-v4", "file-chain-v5", "http-chain-v3", "http-chain-v4",
                "jdbc-chain-v3", "jdbc-chain-v4", "jdbc-chain-v5-watermark-v1", "jdbc-chain-v6-upsert-v1",
                "jdbc-query-chain-v1", "jdbc-query-chain-v2", "jdbc-query-chain-v3", "jdbc-query-chain-v4",
                "file-output-v5", "file-output-v6", "file-output-v9", "file-output-v12",
                "http-file-output-v5", "http-file-output-v6", "http-file-output-v9", "http-file-output-v12",
                "jdbc-file-output-v5", "jdbc-file-output-v6", "jdbc-file-output-v9", "jdbc-file-output-v12"}) {
            bases.put(base + "-quality-v1", base);
            if (base.startsWith("http-")) bases.put(base + "-retry-v1-quality-v1", base + "-retry-v1");
        }
        BASES = Map.copyOf(bases);
    }
    private QualityCapability() { }
    static String baseCapability(String capability) { return BASES.getOrDefault(capability, capability); }
    static boolean enabled(String capability) { return BASES.containsKey(capability); }

    static void bind(String capability, JsonNode definition) throws IOException {
        boolean required = false;
        for (JsonNode node : WorkerJson.array(definition, "nodes", 3, 18)) {
            if ("ASSERT".equals(node.path("kind").asText()) && node.path("config").has("quality")) {
                required = true;
                AssertionQualityPolicy policy = AssertionQualityPolicy.parse(node.get("config"));
                if (policy.action() == AssertionQualityPolicy.Action.REJECT) throw WorkerJson.invalid();
            }
        }
        if (required != enabled(capability)) throw WorkerJson.invalid();
    }
}
