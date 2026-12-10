package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

import static com.sqlmanager.service.etl.EtlGraphContract.*;

final class EtlDagContract {
    static final int MAX_NODES = 32;
    static final int MAX_EDGES = 64;
    static final int MAX_SOURCES = 8;
    private static final Set<String> KINDS = new HashSet<>(Arrays.asList(
            "FILE_SOURCE", "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING", "UNION_ALL", "LOOKUP", "JOIN",
            "SUBFLOW", "JDBC_SINK"));

    private EtlDagContract() { }

    static boolean applies(JsonNode definition) {
        JsonNode nodes = definition == null ? null : definition.get("nodes");
        if (nodes != null && nodes.isArray()) {
            for (JsonNode node : nodes) {
                String kind = node.path("kind").asText();
                if ("UNION_ALL".equals(kind) || "LOOKUP".equals(kind) || "JOIN".equals(kind)
                        || EtlSubflowContract.CAPABILITY_KIND.equals(kind)) return true;
            }
        }
        return false;
    }

    static ObjectNode validate(JsonNode definition) {
        return validate(definition, false, 4, 3);
    }

    /**
     * EXP-11C: an expanded (inlined) graph is a plain graph whose UNION_ALL is optional, because a
     * fixed-version SUBFLOW can inline to a purely linear chain that has no explicit merge node.
     * Contract section 2.3 also admits a referenced flow of only three nodes, so the minimum edge
     * count follows the node count rather than the outer graph's fixed lower bound.
     */
    static ObjectNode validateExpanded(JsonNode definition) {
        return validate(definition, true, 3, 2);
    }

    private static ObjectNode validate(JsonNode definition, boolean unionOptional, int minimumNodes, int minimumEdges) {
        fields(definition, EtlParameterContract.definitionFields());
        EtlParameterContract.validateSchema(definition);
        integer(definition, "protocolVersion", 2, 2);
        ArrayNode nodes = array(definition, "nodes", minimumNodes, MAX_NODES);
        ArrayNode edges = array(definition, "edges", minimumEdges, MAX_EDGES);
        Map<String, JsonNode> byId = new TreeMap<>();
        Map<String, Integer> in = new HashMap<>();
        Map<String, Integer> out = new HashMap<>();
        Map<String, Set<String>> ports = new HashMap<>();
        int sources = 0;
        int sinks = 0;
        int unions = 0;
        int lookups = 0;
        int joins = 0;
        int subflows = 0;
        for (JsonNode node : nodes) {
            fields(node, "id", "kind", "config");
            String id = nodeId(node, "id");
            String kind = text(node, "kind", 32, false);
            if (byId.put(id, node) != null) throw invalid("ETL_DUPLICATE_NODE");
            if (!KINDS.contains(kind)) throw invalid("ETL_OPERATOR_UNAVAILABLE");
            JsonNode config = node.get("config");
            if ("UNION_ALL".equals(kind)) {
                fields(config);
                ports.put(id, new HashSet<>());
                unions++;
            } else if ("LOOKUP".equals(kind)) {
                EtlLookupJoinContract.validateConfig("LOOKUP", config);
                ports.put(id, new HashSet<>());
                lookups++;
            } else if ("JOIN".equals(kind)) {
                EtlLookupJoinContract.validateConfig("JOIN", config);
                ports.put(id, new HashSet<>());
                joins++;
            } else if (EtlSubflowContract.CAPABILITY_KIND.equals(kind)) {
                EtlSubflowContract.validateConfig(config);
                ports.put(id, new HashSet<>());
                subflows++;
            } else EtlChainContract.config(kind, config);
            if ("FILE_SOURCE".equals(kind)) sources++;
            if ("JDBC_SINK".equals(kind)) sinks++;
            in.put(id, 0);
            out.put(id, 0);
        }
        // EXP-11A/11B/11C: LOOKUP, JOIN and SUBFLOW are themselves explicit DAG merges or a
        // single-in single-out boundary, so UNION_ALL is mandatory only for the legacy fan-in shape.
        if (sources < 1 || sources > MAX_SOURCES || sinks != 1
                || (unions < 1 && lookups == 0 && joins == 0 && subflows == 0 && !unionOptional)) {
            throw invalid("ETL_INVALID_GRAPH");
        }
        Set<String> edgeIds = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (JsonNode edge : edges) {
            fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            if (!edgeIds.add(nodeId(edge, "id"))) throw invalid("ETL_DUPLICATE_EDGE");
            String from = nodeId(edge, "source");
            String to = nodeId(edge, "target");
            if (!byId.containsKey(from) || !byId.containsKey(to)) throw invalid("ETL_UNKNOWN_NODE");
            if (from.equals(to)) throw invalid("ETL_CYCLE");
            if (!paths.add(from + ":" + to)) throw invalid("ETL_DUPLICATE_EDGE");
            String port = text(edge, "targetPort", 16, false);
            String sourceKind = byId.get(from).get("kind").textValue();
            String targetKind = byId.get(to).get("kind").textValue();
            if (!"out".equals(text(edge, "sourcePort", 16, false))
                    || "JDBC_SINK".equals(sourceKind) || "FILE_SOURCE".equals(targetKind)) {
                throw invalid("ETL_INVALID_PORT");
            }
            if ("UNION_ALL".equals(targetKind)) {
                if (!port.matches("in[0-7]") || !ports.get(to).add(port)) throw invalid("ETL_INVALID_PORT");
            } else if ("LOOKUP".equals(targetKind)) {
                if (!("main".equals(port) || "lookup".equals(port)) || !ports.get(to).add(port)) {
                    throw invalid("ETL_LOOKUP_INVALID");
                }
            } else if ("JOIN".equals(targetKind)) {
                if (!("left".equals(port) || "right".equals(port)) || !ports.get(to).add(port)) {
                    throw invalid("ETL_JOIN_INVALID");
                }
            } else if (!"in".equals(port)) throw invalid("ETL_INVALID_PORT");
            out.put(from, out.get(from) + 1);
            in.put(to, in.get(to) + 1);
        }
        for (Map.Entry<String, JsonNode> entry : byId.entrySet()) {
            String id = entry.getKey();
            String kind = entry.getValue().get("kind").textValue();
            int inputs = in.get(id);
            int outputs = out.get(id);
            if ("FILE_SOURCE".equals(kind)) {
                if (inputs != 0 || outputs < 1) throw invalid("ETL_INVALID_GRAPH");
            } else if ("JDBC_SINK".equals(kind)) {
                if (inputs != 1 || outputs != 0) throw invalid("ETL_INVALID_GRAPH");
            } else if ("UNION_ALL".equals(kind)) {
                if (inputs < 2 || inputs > MAX_SOURCES || outputs < 1) throw invalid("ETL_INVALID_GRAPH");
                for (int i = 0; i < inputs; i++) {
                    if (!ports.get(id).contains("in" + i)) throw invalid("ETL_INVALID_PORT");
                }
            } else if ("LOOKUP".equals(kind)) {
                if (inputs != 2 || outputs < 1
                        || !ports.get(id).contains("main") || !ports.get(id).contains("lookup")) {
                    throw invalid("ETL_LOOKUP_INVALID");
                }
            } else if ("JOIN".equals(kind)) {
                if (inputs != 2 || outputs < 1
                        || !ports.get(id).contains("left") || !ports.get(id).contains("right")) {
                    throw invalid("ETL_JOIN_INVALID");
                }
            } else if (inputs != 1 || outputs < 1) throw invalid("ETL_INVALID_GRAPH");
        }
        // Contract section 2.2: the state source must be a FILE_SOURCE with exactly one
        // outgoing edge, and that edge must be the unique state-port edge itself.
        for (JsonNode edge : edges) {
            String targetKind = byId.get(edge.get("target").textValue()).get("kind").textValue();
            String port = edge.get("targetPort").textValue();
            boolean lookupState = "LOOKUP".equals(targetKind) && "lookup".equals(port);
            boolean joinState = "JOIN".equals(targetKind) && "right".equals(port);
            if (lookupState || joinState) {
                String code = lookupState ? "ETL_LOOKUP_INVALID" : "ETL_JOIN_INVALID";
                String from = edge.get("source").textValue();
                if (!"FILE_SOURCE".equals(byId.get(from).get("kind").textValue()) || out.get(from) != 1) {
                    throw invalid(code);
                }
            }
        }
        topological(definition);
        ObjectNode result = definition.deepCopy();
        for (JsonNode node : result.get("nodes")) {
            if ("JDBC_SINK".equals(node.get("kind").textValue())) {
                EtlChainContract.sinkDefaults((ObjectNode) node.get("config"));
            }
        }
        return (ObjectNode) canonical(result);
    }

    static List<JsonNode> topological(JsonNode graph) {
        Map<String, JsonNode> nodes = new TreeMap<>();
        Map<String, Integer> in = new HashMap<>();
        Map<String, List<String>> next = new HashMap<>();
        for (JsonNode node : graph.get("nodes")) {
            String id = nodeId(node, "id");
            nodes.put(id, node);
            in.put(id, 0);
            next.put(id, new ArrayList<>());
        }
        for (JsonNode edge : graph.get("edges")) {
            String from = nodeId(edge, "source");
            String to = nodeId(edge, "target");
            if (!nodes.containsKey(from) || !nodes.containsKey(to)) throw invalid("ETL_UNKNOWN_NODE");
            next.get(from).add(to);
            in.put(to, in.get(to) + 1);
        }
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String id : nodes.keySet()) if (in.get(id) == 0) ready.add(id);
        List<JsonNode> result = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.remove();
            result.add(nodes.get(id));
            for (String target : next.get(id)) {
                int remaining = in.get(target) - 1;
                in.put(target, remaining);
                if (remaining == 0) ready.add(target);
            }
        }
        if (result.size() != nodes.size()) throw invalid("ETL_CYCLE");
        return result;
    }

    private static String nodeId(JsonNode node, String field) {
        String value = text(node, field, 128, false);
        if (!value.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")) throw invalid("ETL_INVALID_ID");
        return value;
    }

    private static ArrayNode array(JsonNode node, String field, int minimum, int maximum) {
        JsonNode value = node.get(field);
        if (value == null || !value.isArray() || value.size() < minimum || value.size() > maximum) {
            throw invalid("ETL_INVALID_ARRAY");
        }
        return (ArrayNode) value;
    }
}
