package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;

import static com.sqlmanager.service.etl.EtlFileOutputTestSupport.JSON;

/** Synthetic frozen snapshots only: no HTTP transport, credentials or native output root. */
final class EtlHttpFileOutputTestSupport {
    static final String ORIGINS = "https://export.example";
    static final String REQUEST_URL = "HTTPS://EXPORT.EXAMPLE:443/exports/orders?batch=1";
    static final String CANONICAL_URL = "https://export.example/exports/orders?batch=1";

    private EtlHttpFileOutputTestSupport() { }

    static ObjectNode snapshot(String inputFormat, String outputFormat) {
        if (!"CSV".equals(outputFormat) && !"JSON_ARRAY".equals(outputFormat)) {
            throw new IllegalArgumentException(outputFormat);
        }
        ObjectNode snapshot = "CSV".equals(outputFormat)
                ? EtlFileOutputTestSupport.snapshot() : EtlFileOutputTestSupport.jsonSnapshot();
        snapshot.put("capabilityVersion", "CSV".equals(outputFormat)
                ? "http-file-output-v1" : "http-file-output-v2");
        // A node ID does not imply a connector kind; preserve the existing edges and MAP.
        ObjectNode node = object(snapshot, "/definition/nodes/0");
        node.put("kind", "HTTP_SOURCE");
        ObjectNode config = object(snapshot, "/definition/nodes/0/config");
        config.remove("assetId");
        config.put("url", REQUEST_URL).put("format", inputFormat).put("maxBytes", 4096L).put("maxPages", 3);
        ObjectNode source = JSON.valueToTree(new EtlHttpPolicy(ORIGINS).freeze(REQUEST_URL));
        source.put("nodeId", node.path("id").textValue()).put("format", inputFormat)
                .put("maxBytes", 4096L).put("maxPages", 3);
        source.set("fields", config.get("fields").deepCopy());
        object(snapshot, "/plan").set("source", source);
        return snapshot;
    }

    static ObjectNode object(ObjectNode value, String pointer) { return (ObjectNode) value.at(pointer); }
}
