package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class EtlFileOutputTestSupport {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String RUN = "10000000-0000-0000-0000-000000000001";
    static final String NONCE = repeat('b');
    static final String ASSET = "80000000-0000-8000-8000-000000000001";
    private EtlFileOutputTestSupport() { }

    static ObjectNode snapshot() {
        ObjectNode definition = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "file").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "CSV").putArray("fields")
                .addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "key");
        nodes.addObject().put("id", "sink").put("kind", "FILE_SINK").putObject("config").put("format", "CSV");
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "file").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        ObjectNode derived = EtlChainPlanner.compile(definition);
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", "file-output-v1");
        snapshot.set("definition", definition);
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode source = plan.putObject("source").put("nodeId", "file").put("assetId", ASSET)
                .put("sizeBytes", 6).put("sha256", repeat('a')).put("storageIdentity", repeat('c')).put("format", "CSV");
        source.set("fields", definition.at("/nodes/0/config/fields").deepCopy());
        plan.putObject("sink").put("nodeId", "sink").put("format", "CSV").put("storageIdentity", repeat('d'));
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        plan.set("budgets", EtlChainContract.validate(definition).at("/nodes/2/config").deepCopy());
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(EtlFileOutputContract.targetKey(repeat('d')));
        return snapshot;
    }

    static ObjectNode jsonSnapshot() {
        ObjectNode snapshot = snapshot();
        snapshot.put("capabilityVersion", "file-output-v2");
        ((ObjectNode) snapshot.at("/definition/nodes/2/config")).put("format", "JSON_ARRAY");
        ((ObjectNode) snapshot.at("/plan/sink")).put("format", "JSON_ARRAY");
        ((ObjectNode) snapshot.at("/plan/budgets")).put("format", "JSON_ARRAY");
        return snapshot;
    }

    static ObjectNode ndjsonSnapshot() {
        ObjectNode snapshot = snapshot();
        snapshot.put("capabilityVersion", "file-output-v7");
        ((ObjectNode) snapshot.at("/definition/nodes/2/config")).put("format", "NDJSON");
        ((ObjectNode) snapshot.at("/plan/sink")).put("format", "NDJSON");
        ((ObjectNode) snapshot.at("/plan/budgets")).put("format", "NDJSON");
        return snapshot;
    }

    static ObjectNode snapshot(String format) {
        if ("NDJSON".equals(format)) return ndjsonSnapshot();
        return "JSON_ARRAY".equals(format) ? jsonSnapshot() : snapshot();
    }

    static String hash(ObjectNode snapshot) { return EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()); }

    static ObjectNode descriptor(ObjectNode snapshot) {
        String format = snapshot.at("/plan/sink/format").textValue();
        return JSON.createObjectNode().put("artifactId", EtlFileOutputContract.artifactId(RUN, 2, hash(snapshot), "sink"))
                .put("nodeId", "sink").put("format", format)
                .put("sizeBytes", "NDJSON".equals(format) ? 10L : "JSON_ARRAY".equals(format) ? 11L : 8L)
                .put("sha256", repeat('a')).put("rowCount", 1L);
    }

    static ObjectNode metadata(ObjectNode snapshot) {
        ObjectNode descriptor = descriptor(snapshot);
        return descriptor.deepCopy().put("runId", RUN).put("generation", 2L).put("snapshotHash", hash(snapshot))
                .put("storageIdentity", snapshot.at("/plan/sink/storageIdentity").textValue());
    }

    static String repeat(char value) { char[] chars = new char[64]; java.util.Arrays.fill(chars, value); return new String(chars); }
}
