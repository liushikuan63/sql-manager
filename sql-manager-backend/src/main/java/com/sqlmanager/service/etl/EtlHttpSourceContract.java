package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

/** Shared immutable HTTP input binding; independent of the sink capability. */
final class EtlHttpSourceContract {
    private EtlHttpSourceContract() { }

    static void validate(JsonNode sourceNode, JsonNode source, String capability) {
        validate(sourceNode, source, capability, false);
    }

    static void validate(JsonNode sourceNode, JsonNode source, String capability, boolean historical) {
        EtlGraphContract.fields(source, "nodeId", "kind", "url", "origin", "policyId", "policyHash",
                "format", "maxBytes", "maxPages", "fields", "retry",
                "secretRef", "authType", "authHeader",
                "method", "requestBody", "paginationMode", "pageParam", "sizeParam",
                "startPage", "pageSize", "cursorParam", "nextCursorPath", "recordsPath", "oauthTokenUrl");
        int expectedSize = 8 + (source.has("kind") ? 1 : 0)
                + (source.has("maxPages") ? 1 : 0)
                + (EtlHttpRetryContract.requiresRetry(capability) || source.has("retry") ? 1 : 0)
                + (source.has("secretRef") ? 1 : 0)
                + (source.has("authType") ? 1 : 0)
                + (source.has("authHeader") ? 1 : 0);
        for (String v2Key : EtlFileSchema.HTTP_V2_OPTIONAL_FIELDS) {
            if (source.has(v2Key)) expectedSize++;
        }
        if (source.size() != expectedSize
                || (source.has("kind") && !"HTTP_SOURCE".equals(EtlGraphContract.text(source, "kind", 32, false)))
                || !sourceNode.get("id").equals(source.get("nodeId"))
                || !"http-public-v1".equals(EtlGraphContract.text(source, "policyId", 64, false))
                || !EtlGraphContract.text(source, "policyHash", 64, false).matches("[0-9a-f]{64}")) throw invalid();
        JsonNode config = sourceNode.get("config");
        EtlFileSchema.validateHttpConfig(config, historical);
        if (config.has("authType") && !"NONE".equalsIgnoreCase(config.path("authType").asText())
                && config.path("secretRef").asText().isEmpty()) throw invalid();
        if (!EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(capability)) {
            if (EtlFileSchema.hasHttpV2Options(config)) throw invalid();
            EtlHttpRetryContract.bind(capability, config, source);
        } else if (config.has("retry") != source.has("retry")
                || (config.has("retry") && !EtlChainPlanner.same(config.get("retry"), source.get("retry")))) {
            throw invalid();
        }
        String url = EtlGraphContract.text(source, "url", 4096, false);
        try {
            if (!url.equals(EtlHttpPolicy.persistenceUrl(EtlGraphContract.text(config, "url", 4096, false)))) throw invalid();
        } catch (EtlFlowException unsafe) {
            throw invalid();
        }
        try {
            java.net.URI uri = new java.net.URI(url);
            if (!(uri.getScheme() + "://" + uri.getRawAuthority() + "/").equals(
                    EtlGraphContract.text(source, "origin", 4096, false))) throw invalid();
        } catch (java.net.URISyntaxException unsafe) {
            throw invalid();
        }
        for (String key : new String[]{"format", "maxBytes", "fields"}) {
            if (!EtlChainPlanner.same(config.get(key), source.get(key))) throw invalid();
        }
        for (String key : new String[]{"secretRef", "authType", "authHeader"}) {
            if (config.has(key) != source.has(key)
                    || (config.has(key) && !EtlChainPlanner.same(config.get(key), source.get(key)))) {
                throw invalid();
            }
        }
        for (String key : EtlFileSchema.HTTP_V2_OPTIONAL_FIELDS) {
            if (config.has(key) != source.has(key)
                    || (config.has(key) && !EtlChainPlanner.same(config.get(key), source.get(key)))) {
                throw invalid();
            }
        }
        if (EtlFileSchema.httpMaxPages(config) != EtlFileSchema.httpMaxPages(source)) throw invalid();
    }

    /** P1 persistence revalidates the immutable HTTP source binding. */
    static void validateP1Snapshot(JsonNode snapshot) {
        EtlGraphContract.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        String capability = EtlGraphContract.text(snapshot, "capabilityVersion", 64, false);
        if (snapshot.size() != 6 || !EtlJdbcCompiler.httpJdbcCapability(capability)
                || EtlGraphContract.integer(snapshot, "protocolVersion", 1, 1) != 1) throw invalid();
        JsonNode graph = EtlGraphContract.validate(snapshot.get("definition"));
        if (EtlGraphContract.integer(graph, "protocolVersion", 1, 1) != 1) throw invalid();
        for (JsonNode node : graph.get("nodes")) {
            if ("HTTP_SOURCE".equals(node.path("kind").asText())) {
                validate(node, snapshot.path("plan").get("source"), capability);
                return;
            }
        }
        throw invalid();
    }

    private static EtlGraphContract.ContractException invalid() {
        return EtlGraphContract.invalid("ETL_P2_PLAN_INVALID");
    }
}
