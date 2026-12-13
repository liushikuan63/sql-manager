package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

final class FileDagTestSupport {
    private FileDagTestSupport() { }

    static ObjectNode frame(ObjectNode initial, String firstRoot, String firstContent, String secondRoot, String secondContent) {
        ObjectNode frame = FileRuntimeTestSupport.fileChainFrame(initial, firstRoot, firstContent, "JSON_ARRAY", FileRuntimeTestSupport.defaultFields());
        ObjectNode snapshot = object(frame, "/snapshot");
        snapshot.put("capabilityVersion", "file-dag-v1");
        ObjectNode definition = object(snapshot, "/definition");
        ObjectNode source = node(definition, "read").deepCopy();
        ObjectNode sink = node(definition, "write").deepCopy();
        ObjectNode project = node(definition, "project").deepCopy();
        ObjectNode second = source.deepCopy();
        source.put("id", "read_a"); second.put("id", "read_b");
        ObjectNode merge = WorkerJson.JSON.createObjectNode().put("id", "merge").put("kind", "UNION_ALL");
        merge.putObject("config");
        ArrayNode nodes = definition.putArray("nodes");
        nodes.add(sink); nodes.add(project); nodes.add(second); nodes.add(merge); nodes.add(source);
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "a", "read_a", "merge", "in0");
        edge(edges, "b", "read_b", "merge", "in1");
        edge(edges, "c", "merge", "project", "in");
        edge(edges, "d", "project", "write", "in");
        ObjectNode plan = object(snapshot, "/plan");
        ObjectNode firstFrozen = object(plan, "/source").deepCopy();
        firstFrozen.put("nodeId", "read_a");
        ObjectNode secondFrozen = firstFrozen.deepCopy().put("nodeId", "read_b")
                .put("sizeBytes", secondContent.getBytes(StandardCharsets.UTF_8).length)
                .put("sha256", WorkerJson.hash(secondContent)).put("storageIdentity", WorkerJson.hash(secondRoot));
        plan.remove("source");
        plan.putArray("sources").add(firstFrozen).add(secondFrozen);
        ArrayNode input = (ArrayNode) firstFrozen.get("fields");
        ArrayNode output = (ArrayNode) plan.get("outputFields");
        ObjectNode projectStep = ((ObjectNode) plan.get("steps").get(0)).deepCopy();
        ArrayNode steps = plan.putArray("steps");
        ObjectNode unionStep = steps.addObject().put("nodeId", "merge").put("kind", "UNION_ALL");
        unionStep.putObject("config"); unionStep.set("inputFields", input.deepCopy()); unionStep.set("outputFields", input.deepCopy());
        projectStep.set("outputFields", output.deepCopy()); steps.add(projectStep);
        ObjectNode firstFile = object(frame, "/file").deepCopy();
        ObjectNode secondFile = firstFile.deepCopy().put("root", secondRoot)
                .put("sizeBytes", secondFrozen.get("sizeBytes").longValue())
                .put("sha256", secondFrozen.get("sha256").textValue()).put("storageIdentity", secondFrozen.get("storageIdentity").textValue());
        frame.remove("file");
        ArrayNode files = frame.putArray("files");
        files.addObject().put("nodeId", "read_a").set("file", firstFile);
        files.addObject().put("nodeId", "read_b").set("file", secondFile);
        return RuntimeTestSupport.rehash(frame);
    }

    static ObjectNode idFrame(ObjectNode initial, String firstRoot, String firstContent, String secondRoot, String secondContent) {
        ObjectNode frame = frame(initial, firstRoot, firstContent, secondRoot, secondContent);
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ObjectNode definition = object(frame, "/snapshot/definition");
        for (JsonNode node : definition.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").textValue())) ((ObjectNode) node.get("config")).set("fields", fields.deepCopy());
        }
        ObjectNode map = (ObjectNode) node(definition, "project").get("config");
        map.putArray("mappings").addObject().put("source", "id").put("target", "id");
        ObjectNode plan = object(frame, "/snapshot/plan");
        for (JsonNode source : plan.get("sources")) ((ObjectNode) source).set("fields", fields.deepCopy());
        for (JsonNode step : plan.get("steps")) {
            ((ObjectNode) step).set("inputFields", fields.deepCopy()); ((ObjectNode) step).set("outputFields", fields.deepCopy());
            if ("MAP".equals(step.get("kind").textValue())) ((ObjectNode) step).set("config", map.deepCopy());
        }
        plan.set("outputFields", fields.deepCopy()); plan.putArray("mappings").addObject().put("source", "id").put("target", "id");
        return RuntimeTestSupport.rehash(frame);
    }

    static ObjectNode node(JsonNode definition, String id) {
        for (JsonNode node : definition.get("nodes")) if (id.equals(node.get("id").textValue())) return (ObjectNode) node;
        throw new AssertionError("MISSING_TEST_NODE");
    }

    static ObjectNode object(JsonNode root, String pointer) { return (ObjectNode) root.at(pointer); }

    static void edge(ArrayNode edges, String id, String from, String to, String port) {
        edges.addObject().put("id", id).put("source", from).put("sourcePort", "out").put("target", to).put("targetPort", port);
    }
}
