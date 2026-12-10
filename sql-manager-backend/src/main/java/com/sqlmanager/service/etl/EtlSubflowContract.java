package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.service.etl.EtlGraphContract.fields;
import static com.sqlmanager.service.etl.EtlGraphContract.identifier;
import static com.sqlmanager.service.etl.EtlGraphContract.integer;
import static com.sqlmanager.service.etl.EtlGraphContract.invalid;
import static com.sqlmanager.service.etl.EtlGraphContract.text;

/**
 * EXP-11C: fixed-version SUBFLOW. A SUBFLOW node names one published flow version; publication
 * freezes the referenced version identity and the fully inlined plain graph, so the worker keeps
 * executing ordinary steps and no new run, lock or execution semantics are introduced.
 */
public final class EtlSubflowContract {
    /** The node kind and the only kind that upgrades a graph to {@code file-dag-v5}. */
    static final String CAPABILITY_KIND = "SUBFLOW";
    static final String CAPABILITY = "file-dag-v5";
    /** Top-level SUBFLOW counts as depth 1; each nested reference adds one. */
    static final int MAX_DEPTH = 3;
    static final int MAX_MAP_ENTRIES = 256;
    static final int MAX_PLAN_STEPS = 30;
    private static final String FLOW_ID = "[A-Za-z0-9][A-Za-z0-9_-]{0,35}";
    private static final String IN_SUFFIX = "__in";
    private static final String OUT_SUFFIX = "__out";
    private static final char SEPARATOR = '\u0000';

    private EtlSubflowContract() { }

    /** Read-only view of one published flow version. The store owns the SQL and the row integrity rules. */
    public interface Resolver {
        /** Returns the frozen definition of the published row, or null when that version does not exist. */
        Resolved resolve(String flowId, long versionNo);
    }

    /** One resolved published version: its immutable definition and the row's recorded snapshot hash. */
    public static final class Resolved {
        private final JsonNode definition;
        private final String snapshotHash;

        public Resolved(JsonNode definition, String snapshotHash) {
            this.definition = definition;
            this.snapshotHash = snapshotHash;
        }

        public JsonNode definition() { return definition; }
        public String snapshotHash() { return snapshotHash; }
    }

    /**
     * Whether a missing referenced row is a publication error (422) or a post-publication staleness
     * error (409). Contract section 3.2 fixes both boundaries explicitly.
     */
    public enum Mode { PUBLISH, REPLAY }

    /** The inlined plain graph, the deduplicated frozen reference set and the boundary schemas. */
    static final class Expansion {
        final ObjectNode graph;
        final ArrayNode refs;
        /** Expected {@code <id>__in} output schema; compared during step derivation for type equality. */
        private final Map<String, ArrayNode> boundaries;

        Expansion(ObjectNode graph, ArrayNode refs, Map<String, ArrayNode> boundaries) {
            this.graph = graph;
            this.refs = refs;
            this.boundaries = boundaries;
        }

        /** Section 2.2: an outer field must carry exactly the referenced source field's declaration. */
        void checkBoundary(String nodeId, ObjectNode step) {
            ArrayNode expected = boundaries.get(nodeId);
            if (expected == null) return;
            if (!EtlChainPlanner.same(expected, step.get("outputFields"))) throw invalid("ETL_SUBFLOW_INVALID");
        }

        boolean isBoundary(String nodeId) {
            return boundaries.containsKey(nodeId);
        }
    }

    /** Section 2.2 strict whitelist. Referenced-field coverage is checked once the version is resolved. */
    static void validateConfig(JsonNode config) {
        try {
            fields(config, "flowId", "versionNo", "inputMap", "outputMap");
            if (!text(config, "flowId", 36, false).matches(FLOW_ID)) throw invalid("ETL_SUBFLOW_INVALID");
            integer(config, "versionNo", 1, Long.MAX_VALUE);
            ArrayNode inputMap = array(config, "inputMap", 1, MAX_MAP_ENTRIES);
            ArrayNode outputMap = array(config, "outputMap", 1, MAX_MAP_ENTRIES);
            Set<String> outers = new HashSet<String>();
            Set<String> inners = new HashSet<String>();
            for (JsonNode row : inputMap) {
                fields(row, "outer", "inner");
                if (!outers.add(identifier(row, "outer", false)) || !inners.add(identifier(row, "inner", false))) {
                    throw invalid("ETL_SUBFLOW_INVALID");
                }
            }
            Set<String> innerNames = new HashSet<String>();
            Set<String> outerNames = new HashSet<String>();
            for (JsonNode row : outputMap) {
                fields(row, "inner", "outer");
                if (!innerNames.add(identifier(row, "inner", false)) || !outerNames.add(identifier(row, "outer", false))) {
                    throw invalid("ETL_SUBFLOW_INVALID");
                }
            }
        } catch (EtlGraphContract.ContractException failure) {
            // Shape, key and value problems always surface as the node's own contract code.
            if ("ETL_SUBFLOW_INVALID".equals(failure.getCode())) throw failure;
            throw invalid("ETL_SUBFLOW_INVALID");
        }
    }

    /** Returns null when the validated graph carries no SUBFLOW node, so v1..v4 stay byte-identical. */
    static Expansion expand(ObjectNode graph, Resolver resolver, Mode mode) {
        boolean any = false;
        for (JsonNode node : graph.get("nodes")) {
            if (CAPABILITY_KIND.equals(node.get("kind").textValue())) { any = true; break; }
        }
        if (!any) return null;
        Inlined inlined = inline(graph, resolver, mode, new ArrayDeque<String>(), 1);
        return new Expansion(inlined.graph, sortedRefs(inlined.refs), inlined.boundaries);
    }

    private static final class Inlined {
        private final ObjectNode graph;
        private final ArrayNode refs;
        private final Map<String, ArrayNode> boundaries;

        private Inlined(ObjectNode graph, ArrayNode refs, Map<String, ArrayNode> boundaries) {
            this.graph = graph;
            this.refs = refs;
            this.boundaries = boundaries;
        }
    }

    /**
     * Section 4.1 deterministic inlining. Each SUBFLOW becomes a {@code <id>__in} MAP, the referenced
     * graph's interior nodes and edges under a {@code <id>__} prefix, and a {@code <id>__out} MAP;
     * the referenced source and sink are dropped so the outer file and sink stay the only IO binding.
     */
    private static Inlined inline(ObjectNode graph, Resolver resolver, Mode mode, Deque<String> stack, int depth) {
        List<JsonNode> nodes = new ArrayList<JsonNode>();
        List<JsonNode> edges = new ArrayList<JsonNode>();
        ArrayNode refs = JsonNodeFactory.instance.arrayNode();
        Map<String, ArrayNode> boundaries = new LinkedHashMap<String, ArrayNode>();
        Map<String, String[]> boundary = new LinkedHashMap<String, String[]>();
        for (JsonNode node : graph.get("nodes")) {
            if (!CAPABILITY_KIND.equals(node.get("kind").textValue())) {
                nodes.add(node.deepCopy());
                continue;
            }
            String id = node.get("id").textValue();
            JsonNode config = node.get("config");
            String flowId = text(config, "flowId", 36, false);
            long versionNo = integer(config, "versionNo", 1, Long.MAX_VALUE);
            if (resolver == null) throw invalid("ETL_SUBFLOW_INVALID");
            String key = flowId + "@" + versionNo;
            // Section 4.2 order: cycle, then depth, then the expansion budget.
            if (stack.contains(key)) throw invalid("ETL_SUBFLOW_CYCLE");
            if (depth > MAX_DEPTH) throw invalid("ETL_SUBFLOW_DEPTH");
            Resolved resolved = resolver.resolve(flowId, versionNo);
            if (resolved == null) {
                throw invalid(Mode.REPLAY == mode ? "ETL_SUBFLOW_STALE" : "ETL_SUBFLOW_INVALID");
            }
            ArrayNode inputMap = array(config, "inputMap", 1, MAX_MAP_ENTRIES);
            ArrayNode outputMap = array(config, "outputMap", 1, MAX_MAP_ENTRIES);
            ObjectNode referenced = referenced(resolved.definition());
            Inlined inner;
            stack.push(key);
            try {
                inner = inline(referenced, resolver, mode, stack, depth + 1);
            } finally {
                stack.pop();
            }
            ObjectNode expandedInner = inner.graph;
            for (JsonNode ref : inner.refs) refs.add(ref.deepCopy());
            refs.addObject().put("flowId", flowId).put("versionNo", versionNo).put("snapshotHash", resolved.snapshotHash());
            JsonNode innerSource = only(expandedInner, "FILE_SOURCE");
            JsonNode innerSink = only(expandedInner, "JDBC_SINK");
            ArrayNode innerSourceFields = (ArrayNode) innerSource.get("config").get("fields");
            ArrayNode innerSinkFields = (ArrayNode) EtlDagPlanner.derivePlain(expandedInner).get("outputFields");
            coverInOrder(inputMap, "inner", innerSourceFields);
            coverInOrder(outputMap, "inner", innerSinkFields);
            String inId = id + IN_SUFFIX;
            String outId = id + OUT_SUFFIX;
            ObjectNode inNode = JsonNodeFactory.instance.objectNode().put("id", inId).put("kind", "MAP");
            ArrayNode inMappings = inNode.putObject("config").putArray("mappings");
            for (JsonNode row : inputMap) {
                inMappings.addObject().put("source", row.get("outer").textValue()).put("target", row.get("inner").textValue());
            }
            ObjectNode outNode = JsonNodeFactory.instance.objectNode().put("id", outId).put("kind", "MAP");
            ArrayNode outMappings = outNode.putObject("config").putArray("mappings");
            for (JsonNode row : outputMap) {
                outMappings.addObject().put("source", row.get("inner").textValue()).put("target", row.get("outer").textValue());
            }
            // The input MAP must reproduce the referenced source declarations under the inner names.
            ArrayNode expectedIn = JsonNodeFactory.instance.arrayNode();
            for (int index = 0; index < inputMap.size(); index++) {
                ObjectNode spec = (ObjectNode) innerSourceFields.get(index).deepCopy();
                spec.put("name", inputMap.get(index).get("inner").textValue());
                expectedIn.add(spec);
            }
            boundaries.put(inId, expectedIn);
            for (Map.Entry<String, ArrayNode> entry : inner.boundaries.entrySet()) {
                boundaries.put(id + "__" + entry.getKey(), entry.getValue());
            }
            nodes.add(inNode);
            String innerSourceId = innerSource.get("id").textValue();
            String innerSinkId = innerSink.get("id").textValue();
            for (JsonNode nested : expandedInner.get("nodes")) {
                String innerId = nested.get("id").textValue();
                if (innerId.equals(innerSourceId) || innerId.equals(innerSinkId)) continue;
                ObjectNode copy = nested.deepCopy();
                copy.put("id", id + "__" + innerId);
                nodes.add(copy);
            }
            nodes.add(outNode);
            for (JsonNode nested : expandedInner.get("edges")) {
                String from = nested.get("source").textValue();
                String to = nested.get("target").textValue();
                String port = nested.get("targetPort").textValue();
                String edgeId = id + "__" + nested.get("id").textValue();
                if (from.equals(innerSourceId)) {
                    boolean toSink = to.equals(innerSinkId);
                    edges.add(edge(edgeId, inId, toSink ? outId : id + "__" + to, toSink ? "in" : port));
                } else if (to.equals(innerSinkId)) {
                    edges.add(edge(edgeId, id + "__" + from, outId, "in"));
                } else {
                    edges.add(edge(edgeId, id + "__" + from, id + "__" + to, port));
                }
            }
            boundary.put(id, new String[]{inId, outId});
        }
        // Section 4.1 step 6: every outer edge is re-attached to the boundary MAPs of its endpoints.
        for (JsonNode edge : graph.get("edges")) {
            String from = edge.get("source").textValue();
            String to = edge.get("target").textValue();
            String port = edge.get("targetPort").textValue();
            String[] entering = boundary.get(to);
            String[] leaving = boundary.get(from);
            edges.add(edge(edge.get("id").textValue(),
                    leaving == null ? from : leaving[1],
                    entering == null ? to : entering[0],
                    entering == null ? port : "in"));
        }
        // Section 4.1 step 7: a global id collision is a contract failure, never a silent rename.
        Set<String> ids = new HashSet<String>();
        for (JsonNode node : nodes) if (!ids.add(node.get("id").textValue())) throw invalid("ETL_SUBFLOW_INVALID");
        Set<String> edgeIds = new HashSet<String>();
        for (JsonNode edge : edges) if (!edgeIds.add(edge.get("id").textValue())) throw invalid("ETL_SUBFLOW_INVALID");
        if (nodes.size() > EtlDagContract.MAX_NODES || edges.size() > EtlDagContract.MAX_EDGES) {
            throw invalid("ETL_SUBFLOW_INVALID");
        }
        nodes.sort(Comparator.comparing(node -> node.get("id").textValue()));
        edges.sort(Comparator.comparing(edge -> edge.get("id").textValue()));
        ObjectNode result = JsonNodeFactory.instance.objectNode().put("protocolVersion", 2);
        ArrayNode sortedNodes = result.putArray("nodes");
        for (JsonNode node : nodes) sortedNodes.add(node);
        ArrayNode sortedEdges = result.putArray("edges");
        for (JsonNode edge : edges) sortedEdges.add(edge);
        return new Inlined(EtlDagContract.validateExpanded(result), refs, boundaries);
    }

    /** Section 2.3: one FILE_SOURCE, one JDBC_SINK, no LOOKUP/JOIN, no parameters, plain transforms. */
    private static ObjectNode referenced(JsonNode definition) {
        if (definition == null || !definition.isObject()) throw invalid("ETL_SUBFLOW_INVALID");
        if (definition.has("parameters")) {
            JsonNode parameters = definition.get("parameters");
            if (!parameters.isArray() || parameters.size() != 0) throw invalid("ETL_SUBFLOW_INVALID");
        }
        ObjectNode graph;
        try {
            // A referenced flow may inline to a purely linear chain, so UNION_ALL is optional there.
            graph = EtlDagContract.validateExpanded(definition);
        } catch (EtlGraphContract.ContractException failure) {
            throw invalid("ETL_SUBFLOW_INVALID");
        }
        int sources = 0;
        int sinks = 0;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind)) sources++;
            else if ("JDBC_SINK".equals(kind)) sinks++;
            else if ("LOOKUP".equals(kind) || "JOIN".equals(kind)
                    || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind) || "FILE_SINK".equals(kind)) {
                throw invalid("ETL_SUBFLOW_INVALID");
            }
        }
        if (sources != 1 || sinks != 1) throw invalid("ETL_SUBFLOW_INVALID");
        return graph;
    }

    private static JsonNode only(ObjectNode graph, String kind) {
        JsonNode found = null;
        for (JsonNode node : graph.get("nodes")) {
            if (!kind.equals(node.get("kind").textValue())) continue;
            if (found != null) throw invalid("ETL_SUBFLOW_INVALID");
            found = node;
        }
        if (found == null) throw invalid("ETL_SUBFLOW_INVALID");
        return found;
    }

    /** Section 2.2: the named side must cover the referenced schema completely, in the same order. */
    private static void coverInOrder(ArrayNode mapping, String key, ArrayNode expected) {
        if (mapping.size() != expected.size()) throw invalid("ETL_SUBFLOW_INVALID");
        for (int index = 0; index < expected.size(); index++) {
            if (!mapping.get(index).get(key).textValue().equals(expected.get(index).get("name").textValue())) {
                throw invalid("ETL_SUBFLOW_INVALID");
            }
        }
    }

    private static ObjectNode edge(String id, String from, String to, String port) {
        return JsonNodeFactory.instance.objectNode().put("id", id).put("source", from).put("sourcePort", "out")
                .put("target", to).put("targetPort", port);
    }

    /** Section 3.1: deduplicated by {@code (flowId, versionNo)} and ascending on the same pair. */
    private static ArrayNode sortedRefs(ArrayNode refs) {
        Map<String, ObjectNode> unique = new LinkedHashMap<String, ObjectNode>();
        for (JsonNode ref : refs) {
            String key = ref.get("flowId").textValue() + SEPARATOR + ref.get("versionNo").longValue();
            ObjectNode copy = (ObjectNode) ref.deepCopy();
            ObjectNode previous = unique.put(key, copy);
            if (previous != null && !previous.get("snapshotHash").textValue().equals(copy.get("snapshotHash").textValue())) {
                throw invalid("ETL_SUBFLOW_STALE");
            }
        }
        List<ObjectNode> ordered = new ArrayList<ObjectNode>(unique.values());
        ordered.sort(Comparator.<ObjectNode, String>comparing(ref -> ref.get("flowId").textValue())
                .thenComparingLong(ref -> ref.get("versionNo").longValue()));
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (ObjectNode ref : ordered) result.add(ref);
        return result;
    }

    /** Shape-only validation for a frozen v5 snapshot when no store resolver is available. */
    static void validateRefs(JsonNode refs) {
        if (refs == null || !refs.isArray() || refs.size() > MAX_MAP_ENTRIES) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String previous = null;
        for (JsonNode ref : refs) {
            if (ref == null || !ref.isObject()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            fields(ref, "flowId", "versionNo", "snapshotHash");
            String flowId = text(ref, "flowId", 36, false);
            if (!flowId.matches(FLOW_ID)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            long versionNo = integer(ref, "versionNo", 1, Long.MAX_VALUE);
            if (!text(ref, "snapshotHash", 64, false).matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            String key = flowId + SEPARATOR + String.format("%020d", versionNo);
            if (previous != null && previous.compareTo(key) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previous = key;
        }
    }

    private static ArrayNode array(JsonNode node, String field, int minimum, int maximum) {
        JsonNode value = node.get(field);
        if (value == null || !value.isArray() || value.size() < minimum || value.size() > maximum) {
            throw invalid("ETL_SUBFLOW_INVALID");
        }
        return (ArrayNode) value;
    }
}
