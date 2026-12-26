package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EXP-14B pure static field lineage under {@code lineage-policy-v1}.
 *
 * <p>Every edge is derived from the frozen plan only: {@code plan.source}/{@code plan.sources[]}
 * columns or fields, then each {@code plan.steps[]} input/output pair, then {@code plan.mappings}
 * into the sink. Nothing is read from a database, a clock or a worker, so the same snapshot always
 * yields the same edge set.</p>
 *
 * <p>An edge is only emitted for a field whose producer is unambiguous. When any output field cannot
 * be resolved statically the whole version is {@link #UNAVAILABLE} with no edges: the derivation
 * never guesses a name, a position or an empty graph. A MAP is always {@link #MAP}, a declared type
 * change is {@link #CAST}, a value transform is {@link #DERIVED} and an unchanged field is
 * {@link #PASSTHROUGH}.</p>
 */
public final class EtlLineage {
    public static final String POLICY_VERSION = "lineage-policy-v1";
    public static final String STATIC_DERIVED = "STATIC_DERIVED";
    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String PASSTHROUGH = "PASSTHROUGH";
    public static final String MAP = "MAP";
    public static final String CAST = "CAST";
    public static final String DERIVED = "DERIVED";
    /**
     * Edge kind of the single marker row that records an unresolvable plan. It is not a field edge:
     * both field columns hold {@link #MARKER_FIELD}, so a marker can never be mistaken for, or merged
     * with, a real dependency.
     */
    public static final String NONE = "NONE";
    public static final String MARKER_FIELD = "*";
    public static final String REASON_NOT_RECORDED = "NOT_RECORDED";
    public static final String REASON_PLAN_UNRESOLVABLE = "PLAN_UNRESOLVABLE";
    /** Guards the publication transaction against an unexpectedly wide plan. */
    public static final int MAX_EDGES = 20000;

    private static final String COUNT_STAR = "*";
    private static final List<String> TIME_TYPES = Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT");
    private static final List<String> VALUE_STEPS = Arrays.asList("STRING", "NUMBER", "TEXT", "DATE");
    private static final List<String> PASS_THROUGH_STEPS = Arrays.asList("FILTER", "ASSERT", "SORT", "DEDUP");
    private static final Comparator<Edge> ORDER = new Comparator<Edge>() {
        @Override
        public int compare(Edge left, Edge right) {
            int result = left.fromNode.compareTo(right.fromNode);
            if (result != 0) { return result; }
            result = left.fromField.compareTo(right.fromField);
            if (result != 0) { return result; }
            result = left.toNode.compareTo(right.toNode);
            if (result != 0) { return result; }
            result = left.toField.compareTo(right.toField);
            return result != 0 ? result : left.kind.compareTo(right.kind);
        }
    };

    private EtlLineage() { }

    // ------------------------------------------------------------------ public entry point

    /**
     * Derives the edge set of one frozen snapshot. Structural damage, an unknown step kind or an
     * unresolvable field is {@link #UNAVAILABLE}, never an exception and never a partial graph.
     */
    public static Result derive(JsonNode snapshot) {
        List<Edge> edges;
        try {
            edges = deriveEdges(snapshot);
        } catch (RuntimeException unsafe) {
            return Result.unavailable();
        }
        if (edges == null || edges.size() > MAX_EDGES) { return Result.unavailable(); }
        return Result.derived(edges);
    }

    /** One directed field dependency between two nodes of the same frozen plan. */
    public static final class Edge {
        public final String fromNode;
        public final String fromField;
        public final String toNode;
        public final String toField;
        public final String kind;

        Edge(String fromNode, String fromField, String toNode, String toField, String kind) {
            this.fromNode = fromNode;
            this.fromField = fromField;
            this.toNode = toNode;
            this.toField = toField;
            this.kind = kind;
        }

        String identity() {
            return fromNode + '\u0000' + fromField + '\u0000' + toNode + '\u0000' + toField + '\u0000' + kind;
        }

        /**
         * Two boundary passes and the step itself can legitimately describe the same dependency
         * (for example a LOOKUP that passes its main input through unchanged). Identity is the five
         * frozen columns, so the derived set holds one row per persisted unique key instead of a
         * duplicate that the version unique constraint would reject at publication time.
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Edge && identity().equals(((Edge) other).identity());
        }

        @Override
        public int hashCode() {
            return identity().hashCode();
        }
    }

    /** Derived edges, or the explicit reason why this version has none. */
    public static final class Result {
        public final String state;
        public final String reason;
        public final List<Edge> edges;

        private Result(String state, String reason, List<Edge> edges) {
            this.state = state;
            this.reason = reason;
            this.edges = edges;
        }

        static Result derived(List<Edge> edges) {
            List<Edge> ordered = new ArrayList<Edge>(edges);
            Collections.sort(ordered, ORDER);
            return new Result(STATIC_DERIVED, null, Collections.unmodifiableList(ordered));
        }

        static Result unavailable() {
            return new Result(UNAVAILABLE, REASON_PLAN_UNRESOLVABLE, Collections.<Edge>emptyList());
        }

        public boolean isUnavailable() { return UNAVAILABLE.equals(state); }
    }

    // ------------------------------------------------------------------ derivation

    private static List<Edge> deriveEdges(JsonNode snapshot) {
        JsonNode plan = snapshot == null ? null : snapshot.get("plan");
        if (plan == null || !plan.isObject()) { return null; }
        Map<String, JsonNode> sources = new LinkedHashMap<String, JsonNode>();
        JsonNode single = plan.get("source");
        if (single != null && single.isObject()) {
            String id = single.path("nodeId").asText("");
            if (id.isEmpty() || fields(single) == null) { return null; }
            sources.put(id, single);
        }
        JsonNode many = plan.get("sources");
        if (many != null && many.isArray()) {
            for (JsonNode item : many) {
                String id = item.path("nodeId").asText("");
                if (id.isEmpty() || fields(item) == null || sources.put(id, item) != null) { return null; }
            }
        }
        if (sources.isEmpty()) { return null; }
        JsonNode manySinks = plan.get("sinks");
        boolean multiSink = manySinks != null && manySinks.isArray() && manySinks.size() >= 1;
        JsonNode sink = null;
        String sinkNode = null;
        JsonNode mappings = null;
        if (!multiSink) {
            // EXP-11D: a v6 plan has no single top-level sink; each sink entry is frozen separately.
            sink = plan.get("sink");
            if (sink == null || !sink.isObject()) { return null; }
            sinkNode = sink.path("nodeId").asText("");
            if (sinkNode.isEmpty()) { return null; }
            mappings = plan.get("mappings");
            if (mappings == null || !mappings.isArray() || mappings.size() < 1) { return null; }
        }

        Map<String, Map<String, String>> parents = parents(snapshot);
        if (parents == null) { return null; }
        JsonNode steps = plan.get("steps");
        Set<Edge> edges = new LinkedHashSet<Edge>();
        if (steps == null || !steps.isArray() || steps.size() == 0) {
            if (multiSink) {
                for (JsonNode entry : manySinks) {
                    String node = entry.path("nodeId").asText("");
                    JsonNode entryMappings = entry.get("mappings");
                    if (node.isEmpty() || entryMappings == null || !entryMappings.isArray() || entryMappings.size() < 1) {
                        return null;
                    }
                    Map<String, String> ports = parents.get(node);
                    String parent = ports == null ? null : ports.get("in");
                    if (parent == null || !sources.containsKey(parent)) { return null; }
                    List<Edge> stage = sinkEdges(parent, sources.get(parent), null, entry, node, entryMappings);
                    if (stage == null) { return null; }
                    edges.addAll(stage);
                }
                return new ArrayList<Edge>(edges);
            }
            // Protocol 1 plans freeze one MAP between the source table and the sink table.
            if (sources.size() != 1) { return null; }
            String sourceNode = sources.keySet().iterator().next();
            return sinkEdges(sourceNode, sources.get(sourceNode), null, sink, sinkNode, mappings);
        }
        Map<String, ArrayNode> outputs = new LinkedHashMap<String, ArrayNode>();
        String previous = null;
        for (JsonNode step : steps) {
            String nodeId = step.path("nodeId").asText("");
            String kind = step.path("kind").asText("");
            ArrayNode input = array(step.get("inputFields"));
            ArrayNode output = array(step.get("outputFields"));
            if (nodeId.isEmpty() || kind.isEmpty() || input == null || output == null) { return null; }
            Map<String, String> ports = parents.get(nodeId);
            if (ports == null) { return null; }
            if ("UNION_ALL".equals(kind)) {
                if (!unionEdges(edges, nodeId, ports, sources, outputs, input, output)) { return null; }
                outputs.put(nodeId, output);
                previous = nodeId;
                continue;
            }
            String mainPort = mainPort(kind);
            String secondaryPort = secondaryPort(kind);
            String parentMain = ports.get(mainPort);
            if (parentMain == null) { return null; }
            String parentSecondary = secondaryPort == null ? null : ports.get(secondaryPort);
            if (secondaryPort != null && parentSecondary == null) { return null; }

            if (!sources.containsKey(parentMain) && !outputs.containsKey(parentMain)) { return null; }
            ArrayNode secondary = null;
            if (secondaryPort != null) {
                if (!sources.containsKey(parentSecondary) && !outputs.containsKey(parentSecondary)) { return null; }
                secondary = array(step.get(secondaryPort.equals("lookup") ? "lookupFields" : "rightFields"));
                if (secondary == null) { return null; }
            }
            if (!stepEdges(edges, kind, step, nodeId, parentMain, parentSecondary, input, secondary, output)) {
                return null;
            }
            outputs.put(nodeId, output);
            previous = nodeId;
        }
        if (previous == null) { return null; }
        if (multiSink) {
            for (JsonNode entry : manySinks) {
                String node = entry.path("nodeId").asText("");
                JsonNode entryMappings = entry.get("mappings");
                if (node.isEmpty() || entryMappings == null || !entryMappings.isArray() || entryMappings.size() < 1) {
                    return null;
                }
                Map<String, String> ports = parents.get(node);
                String parent = ports == null ? null : ports.get("in");
                if (parent == null) { return null; }
                ArrayNode fromFields = sources.containsKey(parent) ? (ArrayNode) fields(sources.get(parent)) : outputs.get(parent);
                if (fromFields == null) { return null; }
                List<Edge> stage = sinkEdges(parent, null, fromFields, entry, node, entryMappings);
                if (stage == null) { return null; }
                edges.addAll(stage);
            }
            return new ArrayList<Edge>(edges);
        }
        List<Edge> sinkStage = sinkEdges(previous, null, outputs.get(previous), sink, sinkNode, mappings);
        if (sinkStage == null) { return null; }
        edges.addAll(sinkStage);
        return new ArrayList<Edge>(edges);
    }

    // The planner freezes one shared schema from in0, but rows can arrive through every port.
    // Repeated ports from the same producer represent one field dependency, regardless of row count.
    private static boolean unionEdges(Set<Edge> edges, String nodeId, Map<String, String> ports,
                                      Map<String, JsonNode> sources, Map<String, ArrayNode> outputs,
                                      ArrayNode input, ArrayNode output) {
        if (ports.size() < 2 || ports.size() > EtlDagContract.MAX_SOURCES
                || input.size() == 0 || !EtlChainPlanner.same(input, output)) { return false; }
        Set<String> names = new LinkedHashSet<String>();
        for (JsonNode field : input) {
            String name = field.path("name").asText("");
            if (name.isEmpty() || !names.add(name)) { return false; }
        }
        for (int index = 0; index < ports.size(); index++) {
            String parent = ports.get("in" + index);
            if (parent == null) { return false; }
            JsonNode source = sources.get(parent);
            JsonNode produced = source == null ? outputs.get(parent) : fields(source);
            if (source != null && "JDBC_SOURCE".equals(source.path("kind").asText())) {
                produced = EtlChainPlanner.jdbcFields(source);
            }
            if (!EtlChainPlanner.same(input, produced)) { return false; }
            for (String name : names) {
                edges.add(new Edge(parent, name, nodeId, name, PASSTHROUGH));
            }
        }
        return true;
    }

    private static boolean stepEdges(Set<Edge> edges, String kind, JsonNode step, String nodeId,
                                     String parentMain, String parentSecondary, ArrayNode input,
                                     ArrayNode secondary, ArrayNode output) {
        JsonNode config = step.path("config");
        Set<String> resolved = new HashSet<String>();
        if ("MAP".equals(kind)) {
            JsonNode mappings = config.get("mappings");
            if (mappings == null || !mappings.isArray() || mappings.size() < 1) { return false; }
            for (JsonNode mapping : mappings) {
                String from = mapping.path("source").asText("");
                String to = mapping.path("target").asText("");
                if (from.isEmpty() || to.isEmpty() || byName(input, from) == null || byName(output, to) == null) {
                    return false;
                }
                edges.add(new Edge(parentMain, from, nodeId, to, MAP));
                resolved.add(to);
            }
            return covers(output, resolved);
        }
        if ("TYPE_CAST".equals(kind)) {
            Set<String> declared = declaredNames(config.get("fields"));
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, declared.contains(name) ? CAST : PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if ("NULL_POLICY".equals(kind)) {
            Set<String> selected = declaredNames(config.get("fields"));
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, selected.contains(name) ? DERIVED : PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if ("GROUP_BY".equals(kind)) {
            JsonNode keys = config.get("groupBy");
            if (keys == null || !keys.isArray()) { return false; }
            for (JsonNode key : keys) {
                String name = key.asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, DERIVED));
                resolved.add(name);
            }
            JsonNode aggregates = config.get("aggregates");
            if (aggregates == null || !aggregates.isArray()) { return false; }
            for (JsonNode aggregate : aggregates) {
                String name = aggregate.path("name").asText("");
                if (name.isEmpty() || byName(output, name) == null) { return false; }
                JsonNode field = aggregate.get("field");
                if (field != null && field.isTextual()) {
                    if (byName(input, field.textValue()) == null) { return false; }
                    edges.add(new Edge(parentMain, field.textValue(), nodeId, name, DERIVED));
                } else {
                    // COUNT(*) depends on the row set of the grouped input, not on one column.
                    edges.add(new Edge(parentMain, COUNT_STAR, nodeId, name, DERIVED));
                }
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (VALUE_STEPS.contains(kind)) {
            Set<String> operated = declaredNames(config.get("fields"));
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, operated.contains(name) ? DERIVED : PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (PASS_THROUGH_STEPS.contains(kind)) {
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if ("LOOKUP".equals(kind)) {
            for (JsonNode field : input) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(output, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                resolved.add(name);
            }
            JsonNode project = config.get("project");
            if (project == null || !project.isArray() || secondary == null) { return false; }
            for (JsonNode item : project) {
                String from = item.path("lookup").asText("");
                String to = item.path("as").asText("");
                if (from.isEmpty() || to.isEmpty() || byName(secondary, from) == null || byName(output, to) == null) {
                    return false;
                }
                edges.add(new Edge(parentSecondary, from, nodeId, to, DERIVED));
                resolved.add(to);
            }
            return covers(output, resolved);
        }
        if ("JOIN".equals(kind)) {
            for (JsonNode field : input) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(output, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                resolved.add(name);
            }
            if (secondary == null) { return false; }
            JsonNode project = config.get("project");
            if (project == null) {
                // The default projection is every right field under its original name.
                for (JsonNode field : secondary) {
                    String name = field.path("name").asText("");
                    if (name.isEmpty() || byName(output, name) == null) { return false; }
                    edges.add(new Edge(parentSecondary, name, nodeId, name, DERIVED));
                    resolved.add(name);
                }
            } else {
                if (!project.isArray()) { return false; }
                for (JsonNode item : project) {
                    String from = item.path("right").asText("");
                    String to = item.path("as").asText("");
                    if (from.isEmpty() || to.isEmpty() || byName(secondary, from) == null || byName(output, to) == null) {
                        return false;
                    }
                    edges.add(new Edge(parentSecondary, from, nodeId, to, DERIVED));
                    resolved.add(to);
                }
            }
            return covers(output, resolved);
        }
        if ("ROUTE".equals(kind)) {
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (EtlP5TransformContract.MASK.equals(kind)) {
            Set<String> masked = new HashSet<String>();
            JsonNode rules = config.get("rules");
            if (rules != null && rules.isArray()) {
                for (JsonNode rule : rules) {
                    String f = rule.path("field").asText("");
                    if (!f.isEmpty()) masked.add(f);
                }
            }
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty() || byName(input, name) == null) { return false; }
                edges.add(new Edge(parentMain, name, nodeId, name, masked.contains(name) ? DERIVED : PASSTHROUGH));
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (EtlP5TransformContract.EXPRESSION.equals(kind)) {
            Set<String> targets = new HashSet<String>();
            JsonNode rules = config.get("rules");
            if (rules != null && rules.isArray()) {
                for (JsonNode rule : rules) {
                    String t = rule.path("targetField").asText("");
                    if (!t.isEmpty()) targets.add(t);
                }
            }
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty()) { return false; }
                if (byName(input, name) != null && !targets.contains(name)) {
                    edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                } else {
                    String fallbackSrc = input.size() > 0 ? input.get(0).path("name").asText("") : "";
                    if (fallbackSrc.isEmpty()) { return false; }
                    edges.add(new Edge(parentMain, byName(input, name) != null ? name : fallbackSrc, nodeId, name, DERIVED));
                }
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (EtlP5TransformContract.JSON_EXTRACT.equals(kind)) {
            Map<String, String> extractedFrom = new LinkedHashMap<String, String>();
            String defaultSrc = config.path("sourceField").asText("");
            JsonNode exts = config.get("extractions");
            if (exts != null && exts.isArray()) {
                for (JsonNode ext : exts) {
                    String src = ext.path("sourceField").asText(defaultSrc);
                    String target = ext.path("targetField").asText("");
                    if (!src.isEmpty() && !target.isEmpty()) extractedFrom.put(target, src);
                }
            }
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty()) { return false; }
                String src = extractedFrom.get(name);
                if (src != null && byName(input, src) != null) {
                    edges.add(new Edge(parentMain, src, nodeId, name, DERIVED));
                } else if (byName(input, name) != null) {
                    edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                } else {
                    return false;
                }
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        if (EtlP5TransformContract.UNNEST.equals(kind)) {
            String srcField = config.path("sourceField").asText("");
            String targetField = config.path("targetField").asText("");
            String indexField = config.path("indexField").asText("");
            if (srcField.isEmpty() || byName(input, srcField) == null) { return false; }
            for (JsonNode field : output) {
                String name = field.path("name").asText("");
                if (name.isEmpty()) { return false; }
                if (name.equals(targetField) || (!indexField.isEmpty() && name.equals(indexField))) {
                    edges.add(new Edge(parentMain, srcField, nodeId, name, DERIVED));
                } else if (byName(input, name) != null) {
                    edges.add(new Edge(parentMain, name, nodeId, name, PASSTHROUGH));
                } else {
                    return false;
                }
                resolved.add(name);
            }
            return covers(output, resolved);
        }
        return false;
    }

    /**
     * SINK_COLUMN: {@code plan.mappings} binds the last step's output to the sink declaration. A
     * file sink freezes a record schema instead of target columns, so its identity mapping is a
     * pass-through.
     */
    private static List<Edge> sinkEdges(String fromNode, JsonNode sourceTable, ArrayNode fromFields,
                                        JsonNode sink, String sinkNode, JsonNode mappings) {
        JsonNode fields = fromFields;
        String dialect = "";
        if (sourceTable != null) {
            fields = fields(sourceTable);
            dialect = sourceTable.path("dialect").asText("");
        }
        if (fields == null) { return null; }
        ArrayNode columns = array(sink.get("columns"));
        String sinkDialect = sink.path("dialect").asText("");
        List<Edge> edges = new ArrayList<Edge>();
        for (JsonNode mapping : mappings) {
            String from = mapping.path("source").asText("");
            String to = mapping.path("target").asText("");
            JsonNode produced = from.isEmpty() ? null : byName(fields, from);
            if (produced == null || to.isEmpty()) { return null; }
            boolean renamed = !from.equals(to);
            String kind;
            if (columns == null) {
                kind = renamed ? MAP : PASSTHROUGH;
            } else {
                JsonNode column = byName(columns, to);
                if (column == null) { return null; }
                boolean retyped = !signature(produced, dialect).equals(signature(column, sinkDialect));
                kind = retyped ? CAST : (renamed ? MAP : PASSTHROUGH);
            }
            edges.add(new Edge(fromNode, from, sinkNode, to, kind));
        }
        return edges.isEmpty() ? null : edges;
    }

    // ------------------------------------------------------------------ graph ports

    /** Step graph of the frozen snapshot: the inlined graph when a SUBFLOW version carries one. */
    private static Map<String, Map<String, String>> parents(JsonNode snapshot) {
        Map<String, Map<String, String>> parents = new LinkedHashMap<String, Map<String, String>>();
        JsonNode graph = snapshot.path("expandedDefinition");
        if (graph == null || !graph.isObject()) { graph = snapshot.path("definition"); }
        JsonNode nodes = graph.get("nodes");
        if (nodes == null || !nodes.isArray()) { return parents; }
        for (JsonNode node : nodes) {
            String id = node.path("id").asText("");
            if (!id.isEmpty()) { parents.put(id, new LinkedHashMap<String, String>()); }
        }
        JsonNode edges = graph.get("edges");
        if (edges == null || !edges.isArray()) { return parents; }
        for (JsonNode edge : edges) {
            String target = edge.path("target").asText("");
            String port = edge.path("targetPort").asText("");
            String source = edge.path("source").asText("");
            Map<String, String> ports = parents.get(target);
            if (ports == null || port.isEmpty() || source.isEmpty() || ports.put(port, source) != null) { return null; }
        }
        return parents;
    }

    private static String mainPort(String kind) {
        if ("LOOKUP".equals(kind)) { return "main"; }
        if ("JOIN".equals(kind)) { return "left"; }
        return "in";
    }

    private static String secondaryPort(String kind) {
        if ("LOOKUP".equals(kind)) { return "lookup"; }
        if ("JOIN".equals(kind)) { return "right"; }
        return null;
    }

    // ------------------------------------------------------------------ helpers

    /** Logical type plus the size attributes both a JDBC column and a step field can declare. */
    private static String signature(JsonNode field, String dialect) {
        String type = field.path("type").asText("");
        if ("DECIMAL".equals(type)) {
            return type + "/" + field.path("precision").asInt(0) + "." + field.path("scale").asInt(0);
        }
        if ("STRING".equals(type) || "BINARY".equals(type)) {
            int length = field.has("maxLength") ? field.path("maxLength").asInt(0) : field.path("precision").asInt(0);
            return type + "/" + length;
        }
        if (TIME_TYPES.contains(type)) {
            int digits = field.has("fractionalSecondPrecision")
                    ? field.path("fractionalSecondPrecision").asInt(-1)
                    : EtlJdbcCompiler.fractionalSecondPrecision(field, dialect);
            return type + "/" + digits;
        }
        return type;
    }

    private static JsonNode fields(JsonNode table) {
        JsonNode fields = table.get("fields");
        if (fields != null && fields.isArray()) { return fields; }
        JsonNode columns = table.get("columns");
        return columns != null && columns.isArray() ? columns : null;
    }

    private static ArrayNode array(JsonNode value) {
        return value != null && value.isArray() ? (ArrayNode) value : null;
    }

    private static JsonNode byName(JsonNode fields, String name) {
        if (fields == null || name.isEmpty()) { return null; }
        for (JsonNode field : fields) {
            if (name.equals(field.path("name").asText(""))) { return field; }
        }
        return null;
    }

    private static Set<String> declaredNames(JsonNode declarations) {
        Set<String> names = new HashSet<String>();
        if (declarations != null && declarations.isArray()) {
            for (JsonNode item : declarations) {
                String name = item.path("name").asText("");
                if (!name.isEmpty()) { names.add(name); }
            }
        }
        return names;
    }

    private static boolean covers(ArrayNode output, Set<String> resolved) {
        for (JsonNode field : output) {
            if (!resolved.contains(field.path("name").asText(""))) { return false; }
        }
        return true;
    }
}
