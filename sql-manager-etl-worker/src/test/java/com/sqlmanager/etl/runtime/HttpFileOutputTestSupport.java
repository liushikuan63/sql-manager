package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Synthetic immutable HTTP fixtures; no transport or native publication is opened. */
final class HttpFileOutputTestSupport {
    static final String URL = "https://api.example.test/rows";
    static final String ORIGIN = "https://api.example.test/";

    private HttpFileOutputTestSupport() { }

    static ObjectNode startFrame(String format) {
        ObjectNode frame = "CSV".equals(format) ? FileOutputTestSupport.startFrame()
                : FileOutputTestSupport.output(FileOutputTestSupport.startFrame(), format);
        object(frame, "/snapshot").put("capabilityVersion",
                "NDJSON".equals(format) ? "http-file-output-v7" : "JSON_ARRAY".equals(format) ? "http-file-output-v2" : "http-file-output-v1");
        ArrayNode fields = FileRuntimeTestSupport.defaultFields();
        ObjectNode config = sourceNode(frame).put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", URL).put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2);
        config.set("fields", fields.deepCopy());
        ArrayNode origins = WorkerJson.JSON.createArrayNode().add(ORIGIN);
        String policyHash = WorkerJson.snapshotHash(origins);
        ObjectNode source = object(frame, "/snapshot/plan").putObject("source")
                .put("nodeId", "read").put("url", URL).put("origin", ORIGIN)
                .put("policyId", "http-public-v1").put("policyHash", policyHash)
                .put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2);
        source.set("fields", fields.deepCopy());
        frame.remove("file");
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash)
                .set("allowedOrigins", origins);
        return rebind(frame);
    }

    /** Keep outer identity valid so contract negatives cannot pass on stale hashes. */
    static ObjectNode rebind(ObjectNode frame) {
        RuntimeTestSupport.rehash(frame);
        frame.with("output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                + frame.path("snapshotHash").asText() + "\n" + frame.at("/snapshot/plan/sink/nodeId").asText()));
        return frame;
    }

    static ObjectNode sourceNode(ObjectNode frame) { return node(frame, "read"); }
    static ObjectNode sinkNode(ObjectNode frame) { return node(frame, "write"); }
    static ObjectNode object(ObjectNode frame, String pointer) { return (ObjectNode) frame.at(pointer); }

    private static ObjectNode node(ObjectNode frame, String id) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        throw new AssertionError("Missing fixture node: " + id);
    }
}
