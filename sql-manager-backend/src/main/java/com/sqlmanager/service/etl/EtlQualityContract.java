package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Exact opt-in list; no suffix parsing can admit an unknown runtime or reorder retry semantics. */
final class EtlQualityContract {
    private static final Map<String, String> BASES;
    static {
        Map<String, String> bases = new LinkedHashMap<>();
        for (String base : Arrays.asList("file-chain-v4", "http-chain-v3", "jdbc-chain-v3",
                "file-chain-v5", "http-chain-v4", "jdbc-chain-v4", "jdbc-chain-v5-watermark-v1",
                "jdbc-chain-v6-upsert-v1", "jdbc-query-chain-v1", "jdbc-query-chain-v2",
                "jdbc-query-chain-v3", "jdbc-query-chain-v4",
                "file-output-v5", "file-output-v6", "file-output-v9", "file-output-v12",
                "http-file-output-v5", "http-file-output-v6", "http-file-output-v9", "http-file-output-v12",
                "jdbc-file-output-v5", "jdbc-file-output-v6", "jdbc-file-output-v9", "jdbc-file-output-v12")) {
            bases.put(base + "-quality-v1", base);
            if (base.startsWith("http-")) bases.put(base + "-retry-v1-quality-v1", base + "-retry-v1");
        }
        BASES = Collections.unmodifiableMap(bases);
    }
    private EtlQualityContract() { }

    static String baseCapability(String capability) {
        String base = BASES.get(capability);
        return base == null ? capability : base;
    }
    static boolean enabled(String capability) { return BASES.containsKey(capability); }

    static void validate(JsonNode quality) {
        EtlGraphContract.fields(quality, "action", "maxFailures", "maxFailureRatioBps");
        String action = EtlGraphContract.text(quality, "action", 16, false);
        // REJECT needs an independently admitted artifact destination before publication is safe.
        if (!"WARN".equals(action) && !"DROP".equals(action)) throw invalid();
        if (quality.has("maxFailures")) EtlGraphContract.integer(quality, "maxFailures", 0, Long.MAX_VALUE);
        if (quality.has("maxFailureRatioBps")) EtlGraphContract.integer(quality, "maxFailureRatioBps", 0, 10_000);
    }

    static String capability(String legacy, JsonNode graph) {
        boolean required = false;
        for (JsonNode node : graph.path("nodes")) {
            if ("ASSERT".equals(node.path("kind").asText()) && node.path("config").has("quality")) {
                validate(node.path("config").get("quality")); required = true;
            }
        }
        if (!required) return legacy;
        String selected = legacy + "-quality-v1";
        if (!enabled(selected)) throw invalid();
        return selected;
    }
    private static EtlGraphContract.ContractException invalid() { return EtlGraphContract.invalid("ETL_QUALITY_INVALID"); }
}
