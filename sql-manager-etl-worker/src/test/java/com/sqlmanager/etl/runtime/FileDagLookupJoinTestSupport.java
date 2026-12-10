package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.sqlmanager.etl.runtime.FileDagTestSupport.edge;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.node;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.object;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.start;

/** Full snapshot fixtures for the EXP-11A/11B DAG operators. */
final class FileDagLookupJoinTestSupport {
    private FileDagLookupJoinTestSupport() { }

    record Source(String id, String root, ArrayNode fields) { }

    static ObjectNode intField(String name, boolean nullable) {
        return WorkerJson.JSON.createObjectNode().put("name", name).put("type", "INT64").put("nullable", nullable);
    }

    static ObjectNode decimalField(String name, boolean nullable, int precision, int scale) {
        return WorkerJson.JSON.createObjectNode().put("name", name).put("type", "DECIMAL").put("nullable", nullable)
                .put("precision", precision).put("scale", scale);
    }

    static ObjectNode stringField(String name, boolean nullable, int maxLength) {
        return WorkerJson.JSON.createObjectNode().put("name", name).put("type", "STRING").put("nullable", nullable)
                .put("maxLength", maxLength);
    }

    static ArrayNode fields(ObjectNode... declarations) {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        for (ObjectNode declaration : declarations) fields.add(declaration.deepCopy());
        return fields;
    }

    static TypedRecord row(ArrayNode fields, Object... values) throws Exception {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), Arrays.asList(values));
    }

    static ObjectNode operator(String id, String kind, ObjectNode config) {
        ObjectNode node = WorkerJson.JSON.createObjectNode().put("id", id).put("kind", kind);
        node.set("config", config.deepCopy());
        return node;
    }

    static ObjectNode step(String id, String kind, ObjectNode config, ArrayNode inputFields, String stateKey,
                           ArrayNode stateFields, ArrayNode outputFields) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", id).put("kind", kind);
        step.set("config", config.deepCopy());
        step.set("inputFields", inputFields.deepCopy());
        step.set(stateKey, stateFields.deepCopy());
        step.set("outputFields", outputFields.deepCopy());
        return step;
    }

    /**
     * Builds a file-dag snapshot with the given sources, operator nodes, edges, frozen steps and
     * final output schema. Source order is preserved for both plan.sources and the START files.
     */
    static ObjectNode frame(String capability, List<Source> sources, List<ObjectNode> operators,
                            List<String[]> edges, List<ObjectNode> steps, ArrayNode outputFields) {
        ObjectNode frame = FileDagTestSupport.frame(start(), "/fixture/main", "[]", "/fixture/state", "[]");
        ObjectNode snapshot = object(frame, "/snapshot");
        snapshot.put("capabilityVersion", capability);
        ObjectNode definition = object(snapshot, "/definition");
        ObjectNode sourceTemplate = node(definition, "read_a").deepCopy();
        ObjectNode sinkTemplate = node(definition, "write").deepCopy();
        ObjectNode plan = object(snapshot, "/plan");
        ObjectNode sourcePlanTemplate = ((ArrayNode) plan.get("sources")).get(0).deepCopy();
        ObjectNode fileTemplate = ((ObjectNode) ((ArrayNode) frame.get("files")).get(0).get("file")).deepCopy();

        ArrayNode nodes = definition.putArray("nodes");
        for (Source source : sources) {
            ObjectNode sourceNode = sourceTemplate.deepCopy().put("id", source.id());
            ((ObjectNode) sourceNode.get("config")).set("fields", source.fields().deepCopy());
            nodes.add(sourceNode);
        }
        for (ObjectNode operator : operators) nodes.add(operator.deepCopy());
        nodes.add(sinkTemplate);

        ArrayNode edgeArray = definition.putArray("edges");
        for (String[] specification : edges) edge(edgeArray, specification[0], specification[1], specification[2], specification[3]);

        ArrayNode planSources = plan.putArray("sources");
        ArrayNode files = frame.putArray("files");
        for (Source source : sources) {
            ObjectNode planSource = sourcePlanTemplate.deepCopy().put("nodeId", source.id());
            planSource.set("fields", source.fields().deepCopy());
            planSource.put("sizeBytes", 2).put("sha256", WorkerJson.hash("[]"))
                    .put("storageIdentity", WorkerJson.hash(source.root()));
            planSources.add(planSource);
            ObjectNode file = fileTemplate.deepCopy().put("root", source.root())
                    .put("sizeBytes", 2).put("sha256", WorkerJson.hash("[]"))
                    .put("storageIdentity", WorkerJson.hash(source.root()));
            files.addObject().put("nodeId", source.id()).set("file", file);
        }

        ArrayNode stepArray = plan.putArray("steps");
        for (ObjectNode step : steps) stepArray.add(step.deepCopy());
        plan.set("outputFields", outputFields.deepCopy());
        ArrayNode mappings = plan.putArray("mappings");
        for (JsonNode field : outputFields) {
            mappings.addObject().put("source", field.get("name").asText()).put("target", field.get("name").asText());
        }
        sinkColumns((ObjectNode) plan.get("sink"), outputFields);
        return RuntimeTestSupport.rehash(frame);
    }

    private static void sinkColumns(ObjectNode sink, ArrayNode outputFields) {
        ArrayNode columns = WorkerJson.JSON.createArrayNode();
        for (JsonNode field : outputFields) {
            String name = field.get("name").asText();
            String type = field.get("type").asText();
            boolean nullable = field.get("nullable").booleanValue();
            switch (type) {
                case "INT64" -> RuntimeTestSupport.column(columns, name, Types.BIGINT, "BIGINT", 19, 0, nullable, "INT64");
                case "DECIMAL" -> RuntimeTestSupport.column(columns, name, Types.NUMERIC, "numeric",
                        Math.max(38, field.get("precision").intValue()), field.get("scale").intValue(), nullable, "DECIMAL");
                case "STRING" -> RuntimeTestSupport.column(columns, name, Types.VARCHAR, "varchar",
                        field.get("maxLength").intValue(), 0, nullable, "STRING");
                case "BOOLEAN" -> RuntimeTestSupport.column(columns, name, Types.BOOLEAN, "boolean", 1, 0, nullable, "BOOLEAN");
                default -> throw new IllegalArgumentException("TEST_FIELD_TYPE " + type);
            }
        }
        sink.set("columns", columns);
        ArrayNode primaryKeys = WorkerJson.JSON.createArrayNode();
        String primaryKey = null;
        for (JsonNode field : outputFields) {
            if (!field.get("nullable").booleanValue()) { primaryKey = field.get("name").asText(); break; }
        }
        primaryKeys.add(primaryKey == null ? outputFields.get(0).get("name").asText() : primaryKey);
        sink.set("primaryKeys", primaryKeys);
    }

    static List<String[]> edges(String[]... specifications) {
        return new ArrayList<>(List.of(specifications));
    }

    static ObjectNode lookupConfig(String mainKey, String lookupKey, String lookupProject, String as,
                                   String onMissing, Integer maxRows, Integer maxBufferBytes) {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        config.putArray("match").addObject().put("main", mainKey).put("lookup", lookupKey);
        config.putArray("project").addObject().put("lookup", lookupProject).put("as", as);
        config.put("onMissing", onMissing);
        if (maxRows != null) config.put("maxRows", maxRows);
        if (maxBufferBytes != null) config.put("maxBufferBytes", maxBufferBytes);
        return config;
    }

    static ObjectNode joinConfig(String type, String leftKey, String rightKey, String rightProject, String as,
                                 Integer maxOutputRows, Integer maxBufferBytes, Integer maxFanoutPerKey) {
        ObjectNode config = WorkerJson.JSON.createObjectNode().put("type", type);
        config.putArray("keys").addObject().put("left", leftKey).put("right", rightKey);
        config.putArray("project").addObject().put("right", rightProject).put("as", as);
        if (maxOutputRows != null) config.put("maxOutputRows", maxOutputRows);
        if (maxBufferBytes != null) config.put("maxBufferBytes", maxBufferBytes);
        if (maxFanoutPerKey != null) config.put("maxFanoutPerKey", maxFanoutPerKey);
        return config;
    }
}
