package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.fileChainFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.rehash;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.start;

final class FileOutputTestSupport {
    static final String CONTENT = "[{\"id\":2,\"amount\":1.2300}]";

    private FileOutputTestSupport() { }

    static ObjectNode startFrame() {
        String inputRoot = Path.of(System.getProperty("java.io.tmpdir"), "file-output-input").toAbsolutePath().normalize().toString();
        String outputRoot = Path.of(System.getProperty("java.io.tmpdir"), "file-output-output").toAbsolutePath().normalize().toString();
        return startFrame(inputRoot, outputRoot, CONTENT);
    }

    static ObjectNode startFrame(String inputRoot, String outputRoot, String content) {
        ObjectNode frame = fileChainFrame(start(), inputRoot, content, "JSON_ARRAY", defaultFields());
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", "file-output-v1");
        ObjectNode sink = (ObjectNode) snapshot.at("/definition/nodes/0");
        sink.put("kind", "FILE_SINK");
        ObjectNode config = sink.putObject("config").put("format", "CSV").put("maxRows", 10000)
                .put("timeoutSeconds", 300).put("maxValueBytes", 65536).put("maxBytes", 67108864);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        plan.putObject("sink").put("nodeId", "write").put("format", "CSV")
                .put("storageIdentity", WorkerJson.hash(outputRoot));
        plan.set("budgets", config.deepCopy());
        ((ArrayNode) snapshot.get("connections")).removeAll();
        ((ArrayNode) frame.get("connections")).removeAll();
        ArrayNode targetKeys = (ArrayNode) snapshot.get("targetKeys");
        targetKeys.removeAll();
        targetKeys.add(WorkerJson.hash("file-output-root-v1\n" + WorkerJson.hash(outputRoot)));
        frame.putObject("output").put("root", outputRoot)
                .put("storageIdentity", WorkerJson.hash(outputRoot))
                .put("artifactId", WorkerJson.hash("file-artifact-v1\n" + frame.path("runId").asText() + "\n"
                        + frame.path("generation").asLong() + "\n" + WorkerJson.snapshotHash(snapshot) + "\nwrite"));
        return rehash(frame);
    }

    static ObjectNode jsonStartFrame() { return jsonOutput(startFrame()); }

    static ObjectNode jsonOutput(ObjectNode frame) {
        return output(frame, "JSON_ARRAY");
    }

    static ObjectNode output(ObjectNode frame, String format) {
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", switch (format) {
            case "CSV" -> "file-output-v1";
            case "JSON_ARRAY" -> "file-output-v2";
            case "NDJSON" -> "file-output-v7";
            default -> throw new IllegalArgumentException(format);
        });
        snapshot.at("/definition/nodes").forEach(node -> {
            if ("FILE_SINK".equals(node.path("kind").asText())) ((ObjectNode) node.get("config")).put("format", format);
        });
        snapshot.with("plan").with("sink").put("format", format);
        snapshot.with("plan").with("budgets").put("format", format);
        rehash(frame);
        String node = snapshot.at("/plan/sink/nodeId").asText();
        frame.with("output").put("artifactId", WorkerJson.hash("file-artifact-v1\n" + frame.path("runId").asText() + "\n"
                + frame.path("generation").asLong() + "\n" + frame.path("snapshotHash").asText() + "\n" + node));
        return frame;
    }

    static ObjectNode descriptor(ObjectNode frame) {
        String format = frame.at("/snapshot/plan/sink/format").asText();
        String content = switch (format) {
            case "CSV" -> "id,total\r\n2,1.23\r\n";
            case "JSON_ARRAY" -> "[{\"row_id\":2,\"total\":1.2300}]";
            case "NDJSON" -> "{\"row_id\":2,\"total\":1.2300}\n";
            default -> throw new IllegalArgumentException(format);
        };
        return WorkerJson.JSON.createObjectNode().put("artifactId", frame.at("/output/artifactId").asText())
                .put("nodeId", frame.at("/snapshot/plan/sink/nodeId").asText())
                .put("format", format).put("sizeBytes", content.getBytes(StandardCharsets.UTF_8).length)
                .put("sha256", WorkerJson.hash(content)).put("rowCount", 1);
    }
}
