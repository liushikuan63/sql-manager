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
    /** EXP-11D: a v6 graph commits two to four JDBC sinks serially. */
    static final int MAX_SINKS = 4;
    private static final Set<String> KINDS = new HashSet<String>(Arrays.asList(
            "FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE",
            "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING", "TEXT", "NUMBER", "DATE", "ASSERT",
            "SORT", "DEDUP", "GROUP_BY",
            "UNION_ALL", "LOOKUP", "JOIN",
            "SUBFLOW", "JDBC_SINK", "FILE_SINK",
            EtlRouteOutboundContract.ROUTE_KIND,
            EtlRouteOutboundContract.KAFKA_SINK,
            EtlRouteOutboundContract.RABBITMQ_SINK,
            EtlRouteOutboundContract.ROCKETMQ_SINK,
            EtlRouteOutboundContract.HTTP_SINK,
            EtlRouteOutboundContract.ELASTICSEARCH_SINK,
            EtlRouteOutboundContract.REDIS_SINK,
            EtlRouteOutboundContract.OBJECT_STORAGE_SINK,
            EtlP5TransformContract.MASK,
            EtlP5TransformContract.EXPRESSION,
            EtlP5TransformContract.JSON_EXTRACT,
            EtlP5TransformContract.UNNEST));

    private EtlDagContract() { }

    static boolean applies(JsonNode definition) {
        JsonNode nodes = definition == null ? null : definition.get("nodes");
        int sinks = 0;
        int sources = 0;
        if (nodes != null && nodes.isArray()) {
            for (JsonNode node : nodes) {
                String kind = node.path("kind").asText();
                if (EtlRouteOutboundContract.isAnySource(kind) && ++sources >= 2) return true;
                // EXP-11D / R5-B2: two or more sinks of any kind triggers multi-sink DAG without merge node.
                if (EtlRouteOutboundContract.isAnySink(kind) && ++sinks >= 2) return true;
                if ("UNION_ALL".equals(kind) || "LOOKUP".equals(kind) || "JOIN".equals(kind)
                        || EtlSubflowContract.CAPABILITY_KIND.equals(kind)
                        || EtlRouteOutboundContract.isRoute(kind)
                        || EtlRouteOutboundContract.isOutboundSink(kind)) return true;
            }
        }
        return false;
    }

    // Only a new, whole graph must wire every declared route. Frozen plans can contain a
    // single-sink projection. Historical JDBC options may be displayed but never executed.
    enum Validation { PUBLICATION, REPLAY, HISTORY_READ }

    static ObjectNode validate(JsonNode definition) {
        return validate(definition, Validation.PUBLICATION);
    }

    static ObjectNode validate(JsonNode definition, Validation validation) {
        boolean routeOutbound = definition != null && EtlRouteOutboundContract.triggersV7(definition.get("nodes"));
        return validate(definition, false, routeOutbound ? 2 : 4, routeOutbound ? 1 : 3, validation);
    }

    /**
     * EXP-11C: an expanded (inlined) graph is a plain graph whose UNION_ALL is optional, because a
     * fixed-version SUBFLOW can inline to a purely linear chain that has no explicit merge node.
     * Contract section 2.3 also admits a referenced flow of only three nodes, so the minimum edge
     * count follows the node count rather than the outer graph's fixed lower bound.
     */
    static ObjectNode validateExpanded(JsonNode definition) {
        return validate(definition, true, 3, 2, Validation.PUBLICATION);
    }

    private static ObjectNode validate(JsonNode definition, boolean unionOptional, int minimumNodes, int minimumEdges,
                                       Validation validation) {
        fields(definition, EtlParameterContract.definitionFields());
        EtlParameterContract.validateSchema(definition);
        integer(definition, "protocolVersion", 2, 2);
        ArrayNode nodes = array(definition, "nodes", minimumNodes, MAX_NODES);
        ArrayNode edges = array(definition, "edges", minimumEdges, MAX_EDGES);
        Map<String, JsonNode> byId = new TreeMap<>();
        Map<String, Integer> in = new HashMap<>();
        Map<String, Integer> out = new HashMap<>();
        Map<String, Set<String>> ports = new HashMap<String, Set<String>>();
        Map<String, Set<String>> routePorts = new HashMap<String, Set<String>>();
        Map<String, Set<String>> wiredRoutePorts = new HashMap<>();
        int sources = 0;
        int sinks = 0;
        int jdbcSinks = 0;
        int unions = 0;
        int lookups = 0;
        int joins = 0;
        int subflows = 0;
        int routes = 0;
        int outboundSinks = 0;
        // EXP-11D: the sink count decides whether this is a v6 graph, so it is counted before any
        // per-node config is interpreted; a v6 graph can never carry SUBFLOW semantics.
        int declaredSinks = 0;
        boolean declaredSubflow = false;
        boolean routeOutbound = EtlRouteOutboundContract.triggersV7(nodes);
        for (JsonNode node : nodes) {
            String kind = node.path("kind").asText();
            if (EtlRouteOutboundContract.isAnySink(kind)) declaredSinks++;
            else if (EtlSubflowContract.CAPABILITY_KIND.equals(kind)) declaredSubflow = true;
        }
        boolean multiSink = !routeOutbound && declaredSinks >= 2;
        if ((multiSink || routeOutbound) && declaredSubflow) throw invalid("ETL_OPERATOR_UNAVAILABLE");
        for (JsonNode node : nodes) {
            fields(node, "id", "kind", "config");
            String id = nodeId(node, "id");
            String kind = text(node, "kind", 32, false);
            if (byId.put(id, node) != null) throw invalid("ETL_DUPLICATE_NODE");
            if (!KINDS.contains(kind)) throw invalid("ETL_OPERATOR_UNAVAILABLE");
            if (!routeOutbound && ("NUMBER".equals(kind) || "TEXT".equals(kind) || "DATE".equals(kind)
                    || "ASSERT".equals(kind) || "SORT".equals(kind) || "DEDUP".equals(kind)
                    || "GROUP_BY".equals(kind))) {
                throw invalid("ETL_OPERATOR_UNAVAILABLE");
            }
            JsonNode config = node.get("config");
            if ("UNION_ALL".equals(kind)) {
                fields(config);
                ports.put(id, new HashSet<String>());
                unions++;
            } else if ("LOOKUP".equals(kind)) {
                EtlLookupJoinContract.validateConfig("LOOKUP", config);
                ports.put(id, new HashSet<String>());
                lookups++;
            } else if ("JOIN".equals(kind)) {
                EtlLookupJoinContract.validateConfig("JOIN", config);
                ports.put(id, new HashSet<String>());
                joins++;
            } else if (EtlSubflowContract.CAPABILITY_KIND.equals(kind)) {
                EtlSubflowContract.validateConfig(config);
                ports.put(id, new HashSet<String>());
                subflows++;
            } else if (EtlRouteOutboundContract.isRoute(kind)) {
                routePorts.put(id, EtlRouteOutboundContract.validateRouteConfig(config));
                wiredRoutePorts.put(id, new HashSet<>());
                routes++;
            } else if (EtlRouteOutboundContract.isOutboundSink(kind)) {
                EtlRouteOutboundContract.validateOutboundSinkConfig(kind, config, validation == Validation.HISTORY_READ);
                outboundSinks++;
            } else if (routeOutbound && "HTTP_SOURCE".equals(kind)) {
                EtlFileSchema.validateHttpConfig(config, validation == Validation.HISTORY_READ);
            } else if (routeOutbound && "JDBC_SINK".equals(kind) && validation != Validation.HISTORY_READ) {
                // The DAG writer is insert-only, unlike the incremental chain writer.
                EtlGraphContract.config(kind, config);
            } else {
                EtlChainContract.config(kind, config);
                if (routeOutbound && "JDBC_SOURCE".equals(kind)) validateDagSource(config, validation);
            }
            if (EtlRouteOutboundContract.isAnySource(kind)) sources++;
            if ("JDBC_SINK".equals(kind)) {
                sinks++;
                jdbcSinks++;
            } else if ("FILE_SINK".equals(kind) || EtlRouteOutboundContract.isOutboundSink(kind)) {
                sinks++;
            }
            in.put(id, 0);
            out.put(id, 0);
        }
        int maxSinks = routeOutbound ? EtlRouteOutboundContract.MAX_V7_SINKS : MAX_SINKS;
        // EXP-11A/11B/11C: LOOKUP, JOIN and SUBFLOW are themselves explicit DAG merges or a
        // single-in single-out boundary, so UNION_ALL is mandatory only for the legacy fan-in shape.
        // EXP-11D: a v6 graph (two or more sinks) needs no merge node and forbids SUBFLOW.
        // P3 (v7): ROUTE / outbound sinks allow 1..8 heterogeneous sinks with optional branching.
        if (sources < 1 || sources > MAX_SOURCES || sinks < 1 || sinks > maxSinks
                || (!multiSink && !routeOutbound && unions < 1 && lookups == 0 && joins == 0 && subflows == 0 && !unionOptional)) {
            throw invalid("ETL_INVALID_GRAPH");
        }
        if ((sinks >= 2 || routeOutbound) && subflows > 0) throw invalid("ETL_OPERATOR_UNAVAILABLE");
        Set<String> edgeIds = new HashSet<String>();
        Set<String> paths = new HashSet<String>();
        for (JsonNode edge : edges) {
            fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            if (!edgeIds.add(nodeId(edge, "id"))) throw invalid("ETL_DUPLICATE_EDGE");
            String from = nodeId(edge, "source");
            String to = nodeId(edge, "target");
            if (!byId.containsKey(from) || !byId.containsKey(to)) throw invalid("ETL_UNKNOWN_NODE");
            if (from.equals(to)) throw invalid("ETL_CYCLE");
            String sourcePort = text(edge, "sourcePort", 16, false);
            String port = text(edge, "targetPort", 16, false);
            String sourceKind = byId.get(from).get("kind").textValue();
            String targetKind = byId.get(to).get("kind").textValue();
            // In v7 an output may feed multiple distinct inputs of one merge (e.g. a self join).
            String edgeSignature = routeOutbound
                    ? from + ":" + sourcePort + "->" + to + ":" + port
                    : from + ":" + to;
            if (!paths.add(edgeSignature)) throw invalid("ETL_DUPLICATE_EDGE");
            if ((multiSink || routeOutbound) && EtlRouteOutboundContract.isAnySink(sourceKind)) throw invalid("ETL_INVALID_GRAPH");
            if (EtlRouteOutboundContract.isRoute(sourceKind)) {
                Set<String> allowedSourcePorts = routePorts.get(from);
                if (allowedSourcePorts == null || !allowedSourcePorts.contains(sourcePort)
                        || EtlRouteOutboundContract.isAnySource(targetKind)) {
                    throw invalid("ETL_INVALID_PORT");
                }
                wiredRoutePorts.get(from).add(sourcePort);
            } else if (!"out".equals(sourcePort)
                    || EtlRouteOutboundContract.isAnySink(sourceKind) || EtlRouteOutboundContract.isAnySource(targetKind)) {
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
        if (validation == Validation.PUBLICATION && !wiredRoutePorts.equals(routePorts)) {
            throw invalid("ETL_INVALID_PORT");
        }
        for (Map.Entry<String, JsonNode> entry : byId.entrySet()) {
            String id = entry.getKey();
            String kind = entry.getValue().get("kind").textValue();
            int inputs = in.get(id);
            int outputs = out.get(id);
            if (EtlRouteOutboundContract.isAnySource(kind)) {
                if (inputs != 0 || outputs < 1) throw invalid("ETL_INVALID_GRAPH");
            } else if (EtlRouteOutboundContract.isAnySink(kind)) {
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
        // v1..v6 stream state from a dedicated source. v7 materializes either input from
        // its upstream output; topological order and per-port schemas still apply to both.
        if (!routeOutbound) validateLegacyStateInputs(edges, byId, out);
        if (multiSink) multiSinkTargets(nodes, true);
        else if (routeOutbound && jdbcSinks >= 2) multiSinkTargets(nodes, false);
        topological(definition);
        ObjectNode result = definition.deepCopy();
        for (JsonNode node : result.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("JDBC_SINK".equals(kind)) {
                EtlChainContract.sinkDefaults((ObjectNode) node.get("config"));
            } else if ("FILE_SINK".equals(kind)) {
                EtlFileOutputContract.defaults((ObjectNode) node.get("config"));
            } else if (EtlRouteOutboundContract.isRoute(kind)) {
                EtlRouteOutboundContract.routeDefaults((ObjectNode) node.get("config"));
            } else if (EtlRouteOutboundContract.isOutboundSink(kind)) {
                EtlRouteOutboundContract.outboundSinkDefaults(kind, (ObjectNode) node.get("config"));
            }
        }
        return (ObjectNode) canonical(result);
    }

    private static void validateDagSource(JsonNode config, Validation validation) {
        // Only the optional row predicate is frozen in a v7 table scan. Do not silently
        // run an incremental or delete-marked source as a full scan.
        if (config.has("sourceMode")) throw invalid("ETL_QUERY_TOPOLOGY_UNSUPPORTED");
        JsonNode mode = config.get("watermarkMode");
        JsonNode columns = config.get("watermarkColumns");
        if (validation == Validation.HISTORY_READ) {
            // Legacy v7 retained these options independently, not as an executable watermark.
            if (mode != null) text(config, "watermarkMode", 32, true);
            if (columns != null) {
                for (JsonNode column : array(config, "watermarkColumns", 0, 8)) {
                    if (!column.isTextual() || column.textValue().isEmpty()) throw invalid("ETL_WATERMARK_KEY_UNSUPPORTED");
                }
            }
            return;
        }
        if (config.has("deleteFlagColumn")) throw invalid("ETL_WRITE_MODE_UNAVAILABLE");
        if ((mode != null && !"".equals(mode.textValue()))
                || (columns != null && (!columns.isArray() || columns.size() != 0))) {
            throw invalid("ETL_WATERMARK_KEY_UNSUPPORTED");
        }
    }

    private static void validateLegacyStateInputs(ArrayNode edges, Map<String, JsonNode> byId, Map<String, Integer> out) {
        for (JsonNode edge : edges) {
            String targetKind = byId.get(edge.get("target").textValue()).get("kind").textValue();
            String port = edge.get("targetPort").textValue();
            boolean lookupState = "LOOKUP".equals(targetKind) && "lookup".equals(port);
            boolean joinState = "JOIN".equals(targetKind) && "right".equals(port);
            if (lookupState || joinState) {
                String from = edge.get("source").textValue();
                if (!EtlRouteOutboundContract.isAnySource(byId.get(from).get("kind").textValue()) || out.get(from) != 1) {
                    throw invalid(lookupState ? "ETL_LOOKUP_INVALID" : "ETL_JOIN_INVALID");
                }
            }
        }
    }

    /**
     * EXP-11D section 1: every v6 sink shares one physical database, and no two sinks may address
     * the same table. R5-B2 (v7): cross-database JDBC sinks are permitted, while duplicate
     * (binding, schema, table) targets remain rejected.
     */
    private static void multiSinkTargets(ArrayNode nodes, boolean requireSameDatabase) {
        String database = null;
        Set<String> targets = new HashSet<>();
        for (JsonNode node : nodes) {
            if (!"JDBC_SINK".equals(node.path("kind").asText())) continue;
            JsonNode config = node.get("config");
            String binding = config.has("dataSourceId")
                    ? "id:" + config.get("dataSourceId").asText()
                    : "ref:" + config.get("dataSourceRef").asText();
            if (requireSameDatabase) {
                if (database == null) database = binding;
                else if (!database.equals(binding)) throw invalid("ETL_MULTI_SINK_CROSS_DATABASE");
            }
            String target = binding + "\u0000" + text(config, "schema", 128, true)
                    + "\u0000" + text(config, "table", 128, false);
            if (!targets.add(target)) throw invalid("ETL_MULTI_SINK_DUPLICATE_TARGET");
        }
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
