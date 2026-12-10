package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.core.RecordSchema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class FileDagProgram {
    /**
     * EXP-11C: a fixed-version subflow snapshot. Its {@code definition} keeps the user graph (with
     * SUBFLOW nodes) and its {@code expandedDefinition} is the compiled, subflow-free graph this
     * worker executes. No SUBFLOW execution semantics exist here.
     */
    static final String SUBFLOW_CAPABILITY = "file-dag-v5";

    /** The capability function over the expanded graph can only ever derive one of these. */
    private static final Set<String> INLINE_CAPABILITIES = Set.of(
            "file-dag-v1", "file-dag-v2", "file-dag-v3", "file-dag-v4");

    /** The target-port class travels with every edge so a delivered row knows which side it is on. */
    enum Port {
        NONE, MAIN, LOOKUP, LEFT, RIGHT;

        static Port of(String targetPort, String targetKind) throws IOException {
            return switch (targetKind) {
                case "LOOKUP" -> switch (targetPort) {
                    case "main" -> MAIN;
                    case "lookup" -> LOOKUP;
                    default -> throw WorkerJson.invalid();
                };
                case "JOIN" -> switch (targetPort) {
                    case "left" -> LEFT;
                    case "right" -> RIGHT;
                    default -> throw WorkerJson.invalid();
                };
                default -> {
                    if (!"in".equals(targetPort) && !targetPort.matches("in[0-7]")) throw WorkerJson.invalid();
                    yield NONE;
                }
            };
        }
    }

    record Edge(String target, Port port) { }

    record Node(String id, String kind, List<Edge> next, List<RecordSnapshotSupport.FieldSpec> fields,
                RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> stateFields, RecordSchema stateSchema,
                TransformChain transform, LookupOperator lookup, JoinOperator join) {
        List<RecordSnapshotSupport.FieldSpec> fieldsFor(Port port) {
            return stateFields != null && (("LOOKUP".equals(kind) && port == Port.LOOKUP)
                    || ("JOIN".equals(kind) && port == Port.RIGHT)) ? stateFields : fields;
        }

        RecordSchema schemaFor(Port port) {
            return stateFields != null && (("LOOKUP".equals(kind) && port == Port.LOOKUP)
                    || ("JOIN".equals(kind) && port == Port.RIGHT)) ? stateSchema : schema;
        }
    }

    private record Incoming(String from, String port) { }

    final Map<String, Node> nodes;
    final Map<String, JsonNode> sources;
    final JsonNode sink;
    final List<RecordSnapshotSupport.FieldSpec> outputFields;
    /** FILE_SOURCE node ids that only feed a LOOKUP.lookup or JOIN.right state port, in id order. */
    final Set<String> stateSources;
    /** All remaining FILE_SOURCE node ids, in id order. */
    final Set<String> streamSources;

    private FileDagProgram(Map<String, Node> nodes, Map<String, JsonNode> sources, JsonNode sink,
                           List<RecordSnapshotSupport.FieldSpec> outputFields, Set<String> stateSources,
                           Set<String> streamSources) {
        this.nodes = Map.copyOf(nodes);
        this.sources = java.util.Collections.unmodifiableMap(new TreeMap<>(sources));
        this.sink = sink;
        this.outputFields = List.copyOf(outputFields);
        this.stateSources = java.util.Collections.unmodifiableSet(new TreeSet<>(stateSources));
        this.streamSources = java.util.Collections.unmodifiableSet(new TreeSet<>(streamSources));
    }

    static boolean supports(String capability) {
        return "file-dag-v1".equals(capability) || "file-dag-v2".equals(capability)
                || "file-dag-v3".equals(capability) || "file-dag-v4".equals(capability)
                || SUBFLOW_CAPABILITY.equals(capability);
    }

    static FileDagProgram parse(JsonNode snapshot) throws IOException {
        // The capability decides the snapshot shape, so it is read before any key-count rule.
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        boolean subflow = SUBFLOW_CAPABILITY.equals(capability);
        if (subflow) {
            WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan",
                    "connections", "targetKeys", "expandedDefinition", "subflowRefs");
        } else {
            WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        }
        if (WorkerJson.integer(snapshot, "protocolVersion", 2, 2) != 2
                || !supports(capability)
                || snapshot.toString().getBytes(StandardCharsets.UTF_8).length > 1048576) throw WorkerJson.invalid();
        JsonNode definition = WorkerJson.object(snapshot, "definition");
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        WorkerJson.integer(definition, "protocolVersion", 2, 2);
        // Only the compiled graph is executed. For v5 the original definition stays the audit copy
        // of the user graph (it still carries the SUBFLOW nodes) and the expanded graph is the
        // ordinary graph every rule below validates.
        JsonNode graph = definition;
        if (subflow) {
            if (!snapshot.get("subflowRefs").isArray()) throw WorkerJson.invalid();
            // The capability function is a pure function of the original graph, so a v5 snapshot must
            // really declare a SUBFLOW node there. Its config is the backend's contract and is not
            // interpreted; the frozen reference triples are only shape-checked as an array.
            if (!declaresSubflow(definition)) throw WorkerJson.invalid();
            graph = WorkerJson.object(snapshot, "expandedDefinition");
            WorkerJson.fieldsWithParameters(graph, "protocolVersion", "nodes", "edges");
            WorkerJson.integer(graph, "protocolVersion", 2, 2);
        }
        JsonNode plan = WorkerJson.object(snapshot, "plan");
        WorkerJson.fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        Map<String, JsonNode> declarations = new LinkedHashMap<>();
        Map<String, JsonNode> sources = new TreeMap<>();
        Map<String, List<Incoming>> incoming = new HashMap<>();
        Map<String, List<Edge>> children = new HashMap<>();
        JsonNode sink = null;
        int unions = 0;
        boolean hasLookup = false;
        boolean hasJoin = false;
        boolean hasString = false;
        for (JsonNode node : WorkerJson.array(graph, "nodes", 4, 32)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            JsonNode config = WorkerJson.object(node, "config");
            if (declarations.put(id, node) != null) throw WorkerJson.invalid();
            incoming.put(id, new ArrayList<>());
            children.put(id, new ArrayList<>());
            switch (kind) {
                case "FILE_SOURCE" -> {
                    WorkerJson.fields(config, "assetId", "format", "fields");
                    if (!WorkerJson.text(config, "assetId", 36, false).matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw WorkerJson.invalid();
                    FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                    RecordSnapshotSupport.fields(WorkerJson.array(config, "fields", 1, 256));
                    sources.put(id, node);
                }
                case "JDBC_SINK" -> {
                    if (sink != null) throw WorkerJson.invalid();
                    sink = node;
                    WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
                    WorkerJson.bindingId(config);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    if (config.has("writeMode") && !"INSERT".equals(WorkerJson.text(config, "writeMode", 16, false))) throw WorkerJson.invalid();
                    SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65536, 1024, 1048576);
                }
                case "UNION_ALL" -> { WorkerJson.fields(config); unions++; }
                case "LOOKUP" -> {
                    hasLookup = true;
                    WorkerJson.allowed(config, "key", "match", "project", "onMissing", "maxRows", "maxBufferBytes");
                    WorkerJson.array(config, "match", 1, 4);
                    WorkerJson.array(config, "project", 1, 16);
                    switch (WorkerJson.text(config, "onMissing", 16, false)) {
                        case "FAIL", "NULL" -> { }
                        default -> throw WorkerJson.invalid();
                    }
                    if (config.has("key")) WorkerJson.array(config, "key", 1, 4);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, 67_108_864);
                }
                case "JOIN" -> {
                    hasJoin = true;
                    WorkerJson.allowed(config, "type", "keys", "project", "maxOutputRows", "maxBufferBytes", "maxFanoutPerKey");
                    switch (WorkerJson.text(config, "type", 16, false)) {
                        case "INNER", "LEFT" -> { }
                        default -> throw WorkerJson.invalid();
                    }
                    WorkerJson.array(config, "keys", 1, 4);
                    if (config.has("project")) WorkerJson.array(config, "project", 1, 16);
                    SnapshotPlan.optionalInteger(config, "maxOutputRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "maxBufferBytes", 8_388_608L, 1024, 67_108_864);
                    SnapshotPlan.optionalInteger(config, "maxFanoutPerKey", 100, 1, 1000);
                }
                case "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING" -> {
                    if ("STRING".equals(kind)) hasString = true;
                }
                default -> throw WorkerJson.invalid();
            }
        }
        // Capability is a pure function of node kinds; recompute and compare with the frozen snapshot.
        // For v5 the function is applied to the expanded graph, so it may only derive a v1..v4
        // capability: the inline result must never need subflow semantics to execute.
        String expected = hasJoin ? "file-dag-v4" : hasLookup ? "file-dag-v3"
                : hasString ? "file-dag-v2" : "file-dag-v1";
        if (!INLINE_CAPABILITIES.contains(expected)) throw WorkerJson.invalid();
        if (!subflow && !expected.equals(capability)) throw WorkerJson.invalid();
        // v5 is the only capability whose inline graph may be a plain linear chain: a subflow already
        // supplies the second branch, so UNION_ALL is not required there.
        if (sources.isEmpty() || sources.size() > 8 || sink == null
                || (!subflow && unions == 0 && !hasLookup && !hasJoin)) throw WorkerJson.invalid();
        Set<String> edgeIds = new HashSet<>();
        Set<String> paths = new HashSet<>();
        Map<String, Set<Integer>> ports = new HashMap<>();
        for (JsonNode edge : WorkerJson.array(graph, "edges", 3, 64)) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            String from = SnapshotPlan.nodeId(edge, "source");
            String to = SnapshotPlan.nodeId(edge, "target");
            if (!edgeIds.add(SnapshotPlan.nodeId(edge, "id")) || !declarations.containsKey(from) || !declarations.containsKey(to)
                    || from.equals(to) || !paths.add(from + "\u0000" + to)
                    || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))) throw WorkerJson.invalid();
            String port = WorkerJson.text(edge, "targetPort", 16, false);
            String targetKind = declarations.get(to).get("kind").textValue();
            if ("UNION_ALL".equals(targetKind)) {
                if (!port.matches("in[0-7]") || !ports.computeIfAbsent(to, ignored -> new HashSet<>()).add(port.charAt(2) - '0')) throw WorkerJson.invalid();
            }
            Port kind = Port.of(port, targetKind);
            if ("LOOKUP".equals(targetKind) || "JOIN".equals(targetKind)) {
                long same = incoming.get(to).stream().filter(item -> item.port().equals(port)).count();
                if (same != 0) throw WorkerJson.invalid();
            }
            incoming.get(to).add(new Incoming(from, port));
            children.get(from).add(new Edge(to, kind));
        }
        for (Map.Entry<String, JsonNode> item : declarations.entrySet()) {
            String id = item.getKey();
            String kind = item.getValue().get("kind").textValue();
            List<Incoming> inputs = incoming.get(id);
            int outgoing = children.get(id).size();
            if ("FILE_SOURCE".equals(kind)) {
                if (!inputs.isEmpty() || outgoing == 0) throw WorkerJson.invalid();
            } else if ("JDBC_SINK".equals(kind)) {
                if (inputs.size() != 1 || !"in".equals(inputs.getFirst().port()) || outgoing != 0) throw WorkerJson.invalid();
            } else if ("LOOKUP".equals(kind) || "JOIN".equals(kind)) {
                String mainPort = "LOOKUP".equals(kind) ? "main" : "left";
                String statePort = "LOOKUP".equals(kind) ? "lookup" : "right";
                if (outgoing == 0 || inputs.size() != 2
                        || inputs.stream().filter(input -> mainPort.equals(input.port())).count() != 1
                        || inputs.stream().filter(input -> statePort.equals(input.port())).count() != 1) throw WorkerJson.invalid();
            } else {
                if (outgoing == 0) throw WorkerJson.invalid();
                if ("UNION_ALL".equals(kind)) {
                    if (inputs.size() < 2 || inputs.size() > 8 || ports.get(id) == null || ports.get(id).size() != inputs.size()) throw WorkerJson.invalid();
                    for (int port = 0; port < inputs.size(); port++) if (!ports.get(id).contains(port)) throw WorkerJson.invalid();
                } else if (inputs.size() != 1 || !"in".equals(inputs.getFirst().port())) throw WorkerJson.invalid();
            }
        }
        // State source: the single source of a LOOKUP.lookup / JOIN.right port must be a
        // FILE_SOURCE whose only outgoing edge is that state port.
        Set<String> stateSources = new TreeSet<>();
        for (Map.Entry<String, JsonNode> item : declarations.entrySet()) {
            String id = item.getKey();
            String kind = item.getValue().get("kind").textValue();
            if (!"LOOKUP".equals(kind) && !"JOIN".equals(kind)) continue;
            String statePort = "LOOKUP".equals(kind) ? "lookup" : "right";
            Incoming state = incoming.get(id).stream().filter(input -> statePort.equals(input.port())).findFirst().orElseThrow();
            if (!"FILE_SOURCE".equals(declarations.get(state.from()).get("kind").textValue())) throw WorkerJson.invalid();
            List<Edge> sourceChildren = children.get(state.from());
            if (sourceChildren.size() != 1 || !id.equals(sourceChildren.getFirst().target())
                    || sourceChildren.getFirst().port() != Port.of(statePort, kind)) throw WorkerJson.invalid();
            stateSources.add(state.from());
        }
        Map<String, Integer> remaining = new HashMap<>();
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String id : declarations.keySet()) {
            remaining.put(id, incoming.get(id).size());
            if (incoming.get(id).isEmpty()) ready.add(id);
            children.get(id).sort(java.util.Comparator.comparing(Edge::target));
        }
        List<String> ordered = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.remove();
            ordered.add(id);
            for (Edge to : children.get(id)) if (remaining.compute(to.target(), (ignored, count) -> count - 1) == 0) ready.add(to.target());
        }
        if (ordered.size() != declarations.size()) throw WorkerJson.invalid();
        ArrayNode steps = WorkerJson.array(plan, "steps", 1, 30);
        int index = 0;
        int maximum = (int) SnapshotPlan.optionalInteger(sink.get("config"), "maxValueBytes", 65536, 1024, 1048576);
        Map<String, List<RecordSnapshotSupport.FieldSpec>> outputs = new HashMap<>();
        Map<String, Node> compiled = new LinkedHashMap<>();
        List<RecordSnapshotSupport.FieldSpec> finalFields = null;
        for (String id : ordered) {
            JsonNode node = declarations.get(id);
            String kind = node.get("kind").textValue();
            List<RecordSnapshotSupport.FieldSpec> input;
            List<RecordSnapshotSupport.FieldSpec> output;
            TransformChain transform = null;
            if ("FILE_SOURCE".equals(kind)) {
                input = RecordSnapshotSupport.fields((ArrayNode) node.get("config").get("fields"));
                output = input;
            } else {
                List<Incoming> parents = incoming.get(id);
                if ("LOOKUP".equals(kind)) {
                    Incoming main = parents.stream().filter(parent -> "main".equals(parent.port())).findFirst().orElseThrow();
                    Incoming lookup = parents.stream().filter(parent -> "lookup".equals(parent.port())).findFirst().orElseThrow();
                    List<RecordSnapshotSupport.FieldSpec> mainFields = outputs.get(main.from());
                    List<RecordSnapshotSupport.FieldSpec> lookupFields = outputs.get(lookup.from());
                    if (index == steps.size()) throw WorkerJson.invalid();
                    JsonNode step = steps.get(index++);
                    WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "lookupFields", "outputFields");
                    if (!id.equals(SnapshotPlan.nodeId(step, "nodeId")) || !kind.equals(WorkerJson.text(step, "kind", 32, false))
                            || !node.get("config").equals(step.get("config"))
                            || !mainFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "inputFields", 1, 256)))
                            || !lookupFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "lookupFields", 1, 256)))) throw WorkerJson.invalid();
                    LookupOperator lookupOperator = LookupOperator.compile(node.get("config"), mainFields, lookupFields, maximum);
                    output = lookupOperator.outputFields();
                    if (!output.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "outputFields", 1, 256)))) throw WorkerJson.invalid();
                    outputs.put(id, output);
                    compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(mainFields),
                            RecordSnapshotSupport.schema(mainFields), List.copyOf(lookupFields),
                            RecordSnapshotSupport.schema(lookupFields), null, lookupOperator, null));
                    continue;
                }
                if ("JOIN".equals(kind)) {
                    Incoming left = parents.stream().filter(parent -> "left".equals(parent.port())).findFirst().orElseThrow();
                    Incoming right = parents.stream().filter(parent -> "right".equals(parent.port())).findFirst().orElseThrow();
                    List<RecordSnapshotSupport.FieldSpec> leftFields = outputs.get(left.from());
                    List<RecordSnapshotSupport.FieldSpec> rightFields = outputs.get(right.from());
                    if (index == steps.size()) throw WorkerJson.invalid();
                    JsonNode step = steps.get(index++);
                    WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "rightFields", "outputFields");
                    if (!id.equals(SnapshotPlan.nodeId(step, "nodeId")) || !kind.equals(WorkerJson.text(step, "kind", 32, false))
                            || !node.get("config").equals(step.get("config"))
                            || !leftFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "inputFields", 1, 256)))
                            || !rightFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "rightFields", 1, 256)))) throw WorkerJson.invalid();
                    JoinOperator joinOperator = JoinOperator.compile(node.get("config"), leftFields, rightFields, maximum);
                    output = joinOperator.outputFields();
                    if (!output.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "outputFields", 1, 256)))) throw WorkerJson.invalid();
                    outputs.put(id, output);
                    compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(leftFields),
                            RecordSnapshotSupport.schema(leftFields), List.copyOf(rightFields),
                            RecordSnapshotSupport.schema(rightFields), null, null, joinOperator));
                    continue;
                }
                input = outputs.get(parents.getFirst().from());
                if ("JDBC_SINK".equals(kind)) {
                    finalFields = input;
                    output = input;
                } else {
                    if (index == steps.size()) throw WorkerJson.invalid();
                    JsonNode step = steps.get(index++);
                    WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
                    if (!id.equals(SnapshotPlan.nodeId(step, "nodeId")) || !kind.equals(WorkerJson.text(step, "kind", 32, false))
                            || !node.get("config").equals(step.get("config"))
                            || !input.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "inputFields", 1, 256)))) throw WorkerJson.invalid();
                    if ("UNION_ALL".equals(kind)) {
                        for (Incoming parent : parents) if (!input.equals(outputs.get(parent.from()))) throw WorkerJson.invalid();
                        output = RecordSnapshotSupport.fields(WorkerJson.array(step, "outputFields", 1, 256));
                        if (!input.equals(output)) throw WorkerJson.invalid();
                    } else {
                        transform = TransformChain.compile(WorkerJson.JSON.createArrayNode().addAll((ArrayNode) step.get("inputFields")),
                                WorkerJson.JSON.createArrayNode().add(step), maximum);
                        output = transform.outputSpecs();
                    }
                }
            }
            outputs.put(id, output);
            compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(input),
                    RecordSnapshotSupport.schema(input), null, null, transform, null, null));
        }
        if (index != steps.size() || finalFields == null
                || !finalFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(plan, "outputFields", 1, 256)))) throw WorkerJson.invalid();
        ArrayNode expectedMappings = WorkerJson.JSON.createArrayNode();
        for (RecordSnapshotSupport.FieldSpec spec : finalFields) {
            String name = spec.field().name();
            expectedMappings.addObject().put("source", name).put("target", name);
        }
        if (!expectedMappings.equals(WorkerJson.array(plan, "mappings", 1, 256))) throw WorkerJson.invalid();
        Set<String> streamSources = new TreeSet<>(sources.keySet());
        streamSources.removeAll(stateSources);
        return new FileDagProgram(compiled, sources, sink, finalFields, stateSources, streamSources);
    }

    /**
     * Runs the capability function on the original graph: only the node kinds matter, and v5 is
     * exactly the graph that declares a SUBFLOW node. Nothing else of the audit copy is read.
     */
    private static boolean declaresSubflow(JsonNode definition) throws IOException {
        for (JsonNode node : WorkerJson.array(definition, "nodes", 1, 32)) {
            if ("SUBFLOW".equals(node.path("kind").asText())) return true;
        }
        return false;
    }
}
