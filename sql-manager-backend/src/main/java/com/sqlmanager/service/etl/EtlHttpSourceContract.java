package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

/** Shared immutable HTTP input binding; independent of the sink capability. */
final class EtlHttpSourceContract {
    private EtlHttpSourceContract() { }

    static void validate(JsonNode sourceNode, JsonNode source) {
        EtlGraphContract.fields(source, "nodeId", "url", "origin", "policyId", "policyHash", "format", "maxBytes", "maxPages", "fields");
        if ((source.size() != 8 && source.size() != 9)
                || !sourceNode.get("id").equals(source.get("nodeId"))
                || !"http-public-v1".equals(EtlGraphContract.text(source, "policyId", 64, false))
                || !EtlGraphContract.text(source, "policyHash", 64, false).matches("[0-9a-f]{64}")) throw invalid();
        JsonNode config = sourceNode.get("config");
        EtlFileSchema.validateHttpConfig(config);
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
        if (EtlFileSchema.httpMaxPages(config) != EtlFileSchema.httpMaxPages(source)) throw invalid();
    }

    private static EtlGraphContract.ContractException invalid() {
        return EtlGraphContract.invalid("ETL_P2_PLAN_INVALID");
    }
}
