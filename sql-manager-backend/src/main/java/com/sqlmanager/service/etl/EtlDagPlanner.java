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
    static final String SUBFLOW_CAPABILITY = EtlSubflowContract.CAPABILITY;
    static final int SNAPSHOT_BYTES = 1048576;
    private static final int MAX_STEPS = 30;

    private EtlDagPlanner() { }

    static boolean supports(String capability) {
        return CAPABILITY.equals(capability) || STRING_CAPABILITY.equals(capability)
                || LOOKUP_CAPABILITY.equals(capability) || JOIN_CAPABILITY.equals(capability)
                || SUBFLOW_CAPABILITY.equals(capability);
    }

    /** Frozen graph-only derivation; SUBFLOW wins over JOIN, which wins over LOOKUP, which wins over STRING. */
    static String capability(JsonNode graph) {
        boolean subflow = false;
        boolean lookup = false;
        boolean join = false;
        boolean string = false;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if (EtlSubflowContract.CAPABILITY_KIND.equals(kind)) subflow = true;
            else if ("JOIN".equals(kind)) join = true;
            else if ("LOOKUP".equals(kind)) lookup = true;
            else if ("STRING".equals(kind)) string = true;
        }
        if (subflow) return SUBFLOW_CAPABILITY;
        if (join) return JOIN_CAPABILITY;
        if (lookup) return LOOKUP_CAPABILITY;
        if (string) return STRING_CAPABILITY;
        return CAPABILITY;
    }

    /**
     * Contract section 6: without a resolver a SUBFLOW graph cannot be inlined, so it is rejected
     * rather than published with an incomplete plan.
     */
    static ObjectNode compile(JsonNode definition) {
        ObjectNode graph = EtlDagContract.validate(definition);
        if (SUBFLOW_CAPABILITY.equals(capability(graph))) throw invalid("ETL_SUBFLOW_INVALID");
        return derivePlain(graph);
    }

    /** Publication-time compile: inlines every SUBFLOW and freezes the reference set. */
    static ObjectNode compile(JsonNode definition, EtlSubflowContract.Resolver resolver) {
        ObjectNode graph = EtlDagContract.validate(definition);
        EtlSubflowContract.Expansion expansion =
                EtlSubflowContract.expand(graph, resolver, EtlSubflowContract.Mode.PUBLISH);
        ObjectNode result = expansion == null ? derivePlain(graph) : deriveExpanded(expansion, graph);
        if (result.get("steps").size() > MAX_STEPS) throw invalid("ETL_SUBFLOW_INVALID");
        return result;
    }

    /** Step derivation for an already-expanded plain graph; no SUBFLOW node may remain. */
    static ObjectNode derivePlain(ObjectNode graph) {
        for (JsonNode node : graph.get("nodes")) {
            if (EtlSubflowContract.CAPABILITY_KIND.equals(node.get("kind").textValue())) {
                throw invalid("ETL_SUBFLOW_INVALID");
            }
        }
        return derive(graph, null);
    }

    private static ObjectNode deriveExpanded(EtlSubflowContract.Expansion expansion, ObjectNode outer) {
        ObjectNode result = derive(expansion.graph, expansion);
        ObjectNode plan = JsonNodeFactory.instance.objectNode();
        plan.set("steps", result.get("steps"));
        plan.set("outputFields", result.get("outputFields"));
        plan.set("expandedDefinition", expansion.graph);
        plan.set("subflowRefs", expansion.refs);
        return plan;
    }

    private static ObjectNode derive(ObjectNode graph, EtlSubflowContract.Expansion expansion) {
        // Port-aware parents: LOOKUP splits main/lookup, JOIN splits left/right, and
        // UNION_ALL keeps its existing in0..in7 ordering.
        Map<String, Map<String, String>> parents = new HashMap<String, Map<String, String>>();
        for (JsonNode node : graph.get("nodes")) parents.put(node.get("id").textValue(), new LinkedHashMap<String, String>());
        for (JsonNode edge : graph.get("edges")) {
            parents.get(edge.get("target").textValue())
                    .put(edge.get("targetPort").textValue(), edge.get("source").textValue());
        }
        Map<String, ArrayNode> outputs = new HashMap<String, ArrayNode>();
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
            } else {
                boolean boundary = expansion != null && expansion.isBoundary(id);
                if (input == null) throw invalid(boundary ? "ETL_SUBFLOW_INVALID" : "ETL_CHAIN_SCHEMA_INVALID");
                if (boundary) {
                    // A missing outer field or a mismatched declaration is a SUBFLOW config problem.
                    try {
                        step = EtlChainPlanner.step(node, input, maximum);
                    } catch (EtlGraphContract.ContractException failure) {
                        throw invalid("ETL_SUBFLOW_INVALID");
                    }
                } else step = EtlChainPlanner.step(node, input, maximum);
            }
            // Section 2.2: a boundary MAP must reproduce the referenced declaration exactly.
            if (expansion != null) expansion.checkBoundary(id, step);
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
        validateSnapshot(snapshot, null);
    }

    /**
     * Contract section 3.2: publication and every run start re-query each referenced row, so a changed
     * or deleted version surfaces as {@code ETL_SUBFLOW_STALE} instead of executing a stale inline plan.
     */
    static void validateSnapshot(JsonNode snapshot, EtlSubflowContract.Resolver resolver) {
        String capability = text(snapshot, "capabilityVersion", 64, false);
        boolean subflow = SUBFLOW_CAPABILITY.equals(capability);
        if (subflow) {
            fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys",
                    "expandedDefinition", "subflowRefs");
        } else {
            fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        }
        integer(snapshot, "protocolVersion", 2, 2);
        if (snapshot.size() != (subflow ? 8 : 6) || !supports(capability)
                || snapshot.toString().getBytes(StandardCharsets.UTF_8).length > SNAPSHOT_BYTES) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode graph = EtlDagContract.validate(snapshot.get("definition"));
        if (!capability(graph).equals(capability)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode derived;
        ObjectNode stepGraph = graph;
        if (subflow) {
            if (resolver == null) throw invalid("ETL_SUBFLOW_INVALID");
            EtlSubflowContract.Expansion expansion =
                    EtlSubflowContract.expand(graph, resolver, EtlSubflowContract.Mode.REPLAY);
            if (expansion == null) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            // A changed or removed referenced row makes the frozen triple set disagree first.
            if (!EtlChainPlanner.same(expansion.refs, snapshot.get("subflowRefs"))) throw invalid("ETL_SUBFLOW_STALE");
            EtlSubflowContract.validateRefs(snapshot.get("subflowRefs"));
            JsonNode expanded = snapshot.get("expandedDefinition");
            if (expanded == null || !expanded.isObject()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            for (JsonNode node : expanded.path("nodes")) {
                if (EtlSubflowContract.CAPABILITY_KIND.equals(node.path("kind").asText())) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
            }
            ObjectNode frozenExpanded;
            try {
                frozenExpanded = EtlDagContract.validateExpanded(expanded);
            } catch (EtlGraphContract.ContractException unsafe) {
                // Section 3.2: a frozen inline graph that no longer validates is treated as tampering.
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            if (!EtlChainPlanner.same(expansion.graph, frozenExpanded)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");            derived = deriveExpanded(expansion, graph);
            if (derived.get("steps").size() > MAX_STEPS) throw invalid("ETL_SUBFLOW_INVALID");
            stepGraph = frozenExpanded;
        } else {
            derived = derivePlain(graph);
        }
        JsonNode plan = snapshot.get("plan");
        fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        if (plan.size() != 6 || !EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !EtlChainPlanner.same(derived.get("outputFields"), plan.get("outputFields"))
                || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(derived.get("outputFields")), plan.get("mappings"))) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        // plan.sources / plan.sink stay bound to the outer file source and the single outer sink.
        Map<String, JsonNode> sources = new TreeMap<String, JsonNode>();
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
        Map<Long, String> refs = new LinkedHashMap<Long, String>();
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
