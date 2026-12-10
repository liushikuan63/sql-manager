package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import static com.sqlmanager.service.etl.EtlGraphContract.*;

final class EtlDagPlanner {
    static final String CAPABILITY = "file-dag-v1";
    static final String STRING_CAPABILITY = "file-dag-v2";
    static final String LOOKUP_CAPABILITY = "file-dag-v3";
    static final String JOIN_CAPABILITY = "file-dag-v4";
    static final int SNAPSHOT_BYTES = 1048576;

    private EtlDagPlanner() { }

    static boolean supports(String capability) {
        return CAPABILITY.equals(capability) || STRING_CAPABILITY.equals(capability)
                || LOOKUP_CAPABILITY.equals(capability) || JOIN_CAPABILITY.equals(capability);
    }

    /** Frozen graph-only derivation; JOIN wins over LOOKUP, which wins over STRING. */
    static String capability(JsonNode graph) {
        boolean lookup = false;
        boolean join = false;
        boolean string = false;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("JOIN".equals(kind)) join = true;
            else if ("LOOKUP".equals(kind)) lookup = true;
            else if ("STRING".equals(kind)) string = true;
        }
        if (join) return JOIN_CAPABILITY;
        if (lookup) return LOOKUP_CAPABILITY;
        if (string) return STRING_CAPABILITY;
        return CAPABILITY;
    }

    static ObjectNode compile(JsonNode definition) {
        ObjectNode graph = EtlDagContract.validate(definition);
        // Port-aware parents: LOOKUP splits main/lookup, JOIN splits left/right, and
        // UNION_ALL keeps its existing in0..in7 ordering.
        Map<String, Map<String, String>> parents = new HashMap<>();
        for (JsonNode node : graph.get("nodes")) parents.put(node.get("id").textValue(), new LinkedHashMap<>());
        for (JsonNode edge : graph.get("edges")) {
            parents.get(edge.get("target").textValue())
                    .put(edge.get("targetPort").textValue(), edge.get("source").textValue());
        }
        Map<String, ArrayNode> outputs = new HashMap<>();
        ArrayNode steps = JsonNodeFactory.instance.arrayNode();
        ArrayNode finalFields = null;
        int maximum = 0;
        for (JsonNode node : graph.get("nodes")) {
            if ("JDBC_SINK".equals(node.get("kind").textValue())) {
                maximum = (int) integer(node.get("config"), "maxValueBytes", 1, 1048576);
            }
        }
        for (JsonNode node : EtlDagContract.topological(graph)) {
            String id = node.get("id").textValue();
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind)) {
                outputs.put(id, EtlFileSchema.validateFields(node.get("config").get("fields")).deepCopy());
                continue;
            }
            Map<String, String> incoming = parents.get(id);
            ArrayNode input;
            ArrayNode secondary = null;
            if ("LOOKUP".equals(kind)) {
                input = outputs.get(incoming.get("main"));
                secondary = outputs.get(incoming.get("lookup"));
            } else if ("JOIN".equals(kind)) {
                input = outputs.get(incoming.get("left"));
                secondary = outputs.get(incoming.get("right"));
            } else if ("UNION_ALL".equals(kind)) {
                input = outputs.get(incoming.get("in0"));
            } else {
                input = outputs.get(incoming.get("in"));
            }
            if ("JDBC_SINK".equals(kind)) {
                finalFields = input.deepCopy();
                continue;
            }
            ObjectNode step;
            if ("UNION_ALL".equals(kind)) {
                for (String parent : incoming.values()) {
                    if (!EtlChainPlanner.same(input, outputs.get(parent))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("outputFields", input.deepCopy());
            } else if ("LOOKUP".equals(kind)) {
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("lookupFields", secondary.deepCopy());
                step.set("outputFields", EtlLookupJoinContract.outputFields("LOOKUP", node.get("config"), input, secondary));
            } else if ("JOIN".equals(kind)) {
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("rightFields", secondary.deepCopy());
                step.set("outputFields", EtlLookupJoinContract.outputFields("JOIN", node.get("config"), input, secondary));
            } else step = EtlChainPlanner.step(node, input, maximum);
            outputs.put(id, ((ArrayNode) step.get("outputFields")).deepCopy());
            steps.add(step);
        }
        if (finalFields == null) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.set("steps", steps);
        result.set("outputFields", finalFields);
        return result;
    }

    static void validateSnapshot(JsonNode snapshot) {
        fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        integer(snapshot, "protocolVersion", 2, 2);
        if (snapshot.size() != 6 || !supports(text(snapshot, "capabilityVersion", 64, false))
                || snapshot.toString().getBytes(StandardCharsets.UTF_8).length > SNAPSHOT_BYTES) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode graph = EtlDagContract.validate(snapshot.get("definition"));
        if (!capability(graph).equals(snapshot.get("capabilityVersion").textValue())) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode derived = compile(graph);
        JsonNode plan = snapshot.get("plan");
        fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        if (plan.size() != 6 || !EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !EtlChainPlanner.same(derived.get("outputFields"), plan.get("outputFields"))
                || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(derived.get("outputFields")), plan.get("mappings"))) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        Map<String, JsonNode> sources = new TreeMap<>();
        JsonNode sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").textValue())) sources.put(node.get("id").textValue(), node);
            if ("JDBC_SINK".equals(node.get("kind").textValue())) sinkNode = node;
        }
        JsonNode frozen = plan.get("sources");
        if (frozen == null || !frozen.isArray() || frozen.size() != sources.size()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String previous = "";
        for (JsonNode source : frozen) {
            fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            String id = text(source, "nodeId", 128, false);
            JsonNode node = sources.remove(id);
            if (source.size() != 7 || node == null || previous.compareTo(id) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previous = id;
            for (String key : Arrays.asList("assetId", "format", "fields")) {
                if (!EtlChainPlanner.same(node.get("config").get(key), source.get(key))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            integer(source, "sizeBytes", 1, 67108864);
            if (!text(source, "sha256", 64, false).matches("[0-9a-f]{64}")
                    || !text(source, "storageIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode sink = plan.get("sink");
        fields(sink, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table", "tableIdentity",
                "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns", "primaryKeys");
        if (sink.size() != 14 || sinkNode == null || !sinkNode.get("id").equals(sink.get("nodeId"))
                || !EtlChainPlanner.same(sinkNode.get("config"), plan.get("budgets"))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        Map<Long, String> refs = new LinkedHashMap<>();
        EtlChainPlanner.bindTable(sink, sinkNode, refs);
        JsonNode connections = snapshot.get("connections");
        JsonNode targets = snapshot.get("targetKeys");
        if (connections == null || !connections.isArray() || connections.size() != 1
                || targets == null || !targets.isArray() || targets.size() != 1) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        JsonNode ref = connections.get(0);
        fields(ref, "id", "configurationHash", "credentialRef");
        long id = integer(ref, "id", 1, Long.MAX_VALUE);
        if (ref.size() != 3 || !refs.containsKey(id) || !refs.get(id).equals(text(ref, "configurationHash", 64, false))
                || !("datasource:" + id).equals(text(ref, "credentialRef", 64, false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String identity = text(sink, "tableIdentity", 64, false);
        if (!identity.matches("[0-9a-f]{64}") || !targets.get(0).isTextual()
                || !identity.equals(targets.get(0).textValue())) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
    }
}
