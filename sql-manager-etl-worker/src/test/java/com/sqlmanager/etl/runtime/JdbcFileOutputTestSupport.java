package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.Objects;

/** Synthetic JDBC-to-file fixtures that keep the production snapshot and START contracts intact. */
final class JdbcFileOutputTestSupport {
    static final long MAX_BYTES = 67_108_864L;
    static final int MAX_ROWS = 10_000;
    static final int TIMEOUT_SECONDS = 300;
    static final int MAX_VALUE_BYTES = 65_536;

    private JdbcFileOutputTestSupport() { }

    static ObjectNode startFrame(String format) {
        Objects.requireNonNull(format);
        if (!"CSV".equals(format) && !"JSON_ARRAY".equals(format) && !"NDJSON".equals(format)) {
            throw new IllegalArgumentException("UNSUPPORTED_TEST_FORMAT");
        }

        ObjectNode frame = RuntimeTestSupport.start();
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        String capability = "NDJSON".equals(format) ? "jdbc-file-output-v7" : "CSV".equals(format) ? "jdbc-file-output-v1" : "jdbc-file-output-v2";
        snapshot.put("protocolVersion", 2).put("capabilityVersion", capability);

        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        definition.put("protocolVersion", 2);
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        ObjectNode map = (ObjectNode) nodes.get(1);
        ArrayNode mapMappings = map.with("config").putArray("mappings");
        mapMappings.addObject().put("source", "id").put("target", "row_id");
        mapMappings.addObject().put("source", "amount").put("target", "total");

        ObjectNode sink = (ObjectNode) nodes.get(2);
        sink.put("kind", "FILE_SINK");
        ObjectNode sinkConfig = sink.putObject("config").put("format", format)
                .put("maxRows", MAX_ROWS).put("timeoutSeconds", TIMEOUT_SECONDS)
                .put("maxValueBytes", MAX_VALUE_BYTES).put("maxBytes", MAX_BYTES);

        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ObjectNode source = (ObjectNode) plan.get("source");
        ((ArrayNode) source.get("columns")).remove(2); // JDBC chain execution rejects the unsupported fixture column.
        ArrayNode sourceFields = FileRuntimeTestSupport.defaultFields();
        ArrayNode outputFields = sourceFields.deepCopy();
        ((ObjectNode) outputFields.get(0)).put("name", "row_id");
        ((ObjectNode) outputFields.get(1)).put("name", "total");

        ArrayNode steps = plan.putArray("steps");
        ObjectNode mapStep = steps.addObject().put("nodeId", "map").put("kind", "MAP");
        mapStep.set("config", map.get("config").deepCopy());
        mapStep.set("inputFields", sourceFields.deepCopy());
        mapStep.set("outputFields", outputFields.deepCopy());
        plan.set("outputFields", outputFields);
        ArrayNode outputMappings = plan.putArray("mappings");
        outputMappings.addObject().put("source", "row_id").put("target", "row_id");
        outputMappings.addObject().put("source", "total").put("target", "total");

        String outputRoot = Path.of(System.getProperty("java.io.tmpdir"), "jdbc-file-output")
                .toAbsolutePath().normalize().toString();
        String storageIdentity = WorkerJson.hash(outputRoot);
        plan.putObject("sink").put("nodeId", "write").put("format", format)
                .put("storageIdentity", storageIdentity);
        plan.set("budgets", sinkConfig.deepCopy());

        // The JDBC sink connection from the base fixture is not part of this source-only run.
        ((ArrayNode) snapshot.get("connections")).remove(1);
        ((ArrayNode) frame.get("connections")).remove(1);
        ArrayNode targetKeys = (ArrayNode) snapshot.get("targetKeys");
        targetKeys.removeAll();
        targetKeys.add(WorkerJson.hash("file-output-root-v1\n" + storageIdentity));

        frame.putObject("output").put("root", outputRoot).put("storageIdentity", storageIdentity)
                .put("artifactId", "0".repeat(64));
        return rebind(frame);
    }

    static ObjectNode rebind(ObjectNode frame) {
        RuntimeTestSupport.rehash(frame);
        frame.with("output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                + frame.path("snapshotHash").asText() + "\n" + frame.at("/snapshot/plan/sink/nodeId").asText()));
        return frame;
    }

    static ObjectNode object(ObjectNode frame, String pointer) { return (ObjectNode) frame.at(pointer); }

    static ObjectNode sourceNode(ObjectNode frame) { return node(frame, "read"); }

    static ObjectNode sinkNode(ObjectNode frame) { return node(frame, "write"); }

    private static ObjectNode node(ObjectNode frame, String id) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        throw new AssertionError("Missing fixture node: " + id);
    }
}
