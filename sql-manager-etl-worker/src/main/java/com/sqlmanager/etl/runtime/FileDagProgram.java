package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.core.RecordSchema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.SequencedMap;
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

    /** EXP-11D: two to four JDBC sinks committed serially, one independent transaction each. */
    static final String MULTI_SINK_CAPABILITY = "file-dag-v6";

    /** P3: conditional ROUTE branching and outbound sinks (Kafka/RabbitMQ/RocketMQ/HTTP). */
    static final String ROUTE_OUTBOUND_CAPABILITY = "file-dag-v7";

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

    record Edge(String sourcePort, String target, Port port) { }

    record Node(String id, String kind, List<Edge> next, List<RecordSnapshotSupport.FieldSpec> fields,
                RecordSchema schema, List<RecordSnapshotSupport.FieldSpec> stateFields, RecordSchema stateSchema,
                TransformChain transform, LookupOperator lookup, JoinOperator join, RouteOperator route) {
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

    /** Dependency order, also retained when a sink tour projects out unrelated branches. */
    final SequencedMap<String, Node> nodes;
    final Map<String, JsonNode> sources;
    /** The single frozen sink node of a v1..v5 graph, or null for a v6 graph. */
    final JsonNode sink;
    /** EXP-11D: every frozen sink node, in ascending node id order (one entry for v1..v5). */
    final Map<String, JsonNode> sinkNodes;
    /** EXP-11D: the input schema each sink receives; one entry per sink. */
    final Map<String, List<RecordSnapshotSupport.FieldSpec>> sinkOutputs;
    /** The single-sink output schema; null for a v6 graph. */
    final List<RecordSnapshotSupport.FieldSpec> outputFields;
    /** Exclusive direct build sources, read before every streaming source. */
    final Set<String> stateSources;
    /** All remaining sources (including v7 shared build inputs), in id order. */
    final Set<String> streamSources;

    private FileDagProgram(SequencedMap<String, Node> nodes, Map<String, JsonNode> sources, JsonNode sink,
                           Map<String, JsonNode> sinkNodes,
                           Map<String, List<RecordSnapshotSupport.FieldSpec>> sinkOutputs,
                           List<RecordSnapshotSupport.FieldSpec> outputFields, Set<String> stateSources,
                           Set<String> streamSources) {
        this.nodes = Collections.unmodifiableSequencedMap(new LinkedHashMap<>(nodes));
        this.sources = Collections.unmodifiableMap(new TreeMap<>(sources));
        this.sink = sink;
        this.sinkNodes = Collections.unmodifiableMap(new TreeMap<>(sinkNodes));
        Map<String, List<RecordSnapshotSupport.FieldSpec>> frozen = new TreeMap<>();
        for (Map.Entry<String, List<RecordSnapshotSupport.FieldSpec>> entry : sinkOutputs.entrySet()) {
            frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        this.sinkOutputs = Collections.unmodifiableMap(frozen);
        this.outputFields = outputFields == null ? null : List.copyOf(outputFields);
        this.stateSources = Collections.unmodifiableSet(new TreeSet<>(stateSources));
        this.streamSources = Collections.unmodifiableSet(new TreeSet<>(streamSources));
    }

    static boolean supports(String capability) {
        return "file-dag-v1".equals(capability) || "file-dag-v2".equals(capability)
                || "file-dag-v3".equals(capability) || "file-dag-v4".equals(capability)
                || SUBFLOW_CAPABILITY.equals(capability) || MULTI_SINK_CAPABILITY.equals(capability)
                || ROUTE_OUTBOUND_CAPABILITY.equals(capability);
    }

    static boolean isSourceKind(String kind) {
        return "FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind);
    }

    static boolean isSinkKind(String kind) {
        return "JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind) || OutboundSinkExecutor.isOutboundKind(kind);
    }

    static FileDagProgram parse(JsonNode snapshot) throws IOException {
        // The capability decides the snapshot shape, so it is read before any key-count rule.
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        boolean subflow = SUBFLOW_CAPABILITY.equals(capability);
        boolean routeOutbound = ROUTE_OUTBOUND_CAPABILITY.equals(capability);
        boolean multiSink = MULTI_SINK_CAPABILITY.equals(capability) || routeOutbound;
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
            // The frozen reference triples are only shape-checked. Check the audit sink
            // against the expanded one below, without interpreting SUBFLOW configs.
            graph = WorkerJson.object(snapshot, "expandedDefinition");
            WorkerJson.fieldsWithParameters(graph, "protocolVersion", "nodes", "edges");
            WorkerJson.integer(graph, "protocolVersion", 2, 2);
        }
        JsonNode plan = WorkerJson.object(snapshot, "plan");
        if (multiSink) WorkerJson.fields(plan, "sources", "steps", "sinks");
        else WorkerJson.fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        Map<String, JsonNode> declarations = new LinkedHashMap<>();
        Map<String, JsonNode> sources = new TreeMap<>();
        Map<String, JsonNode> sinkNodes = new TreeMap<>();
        Map<String, List<Incoming>> incoming = new HashMap<>();
        Map<String, List<Edge>> children = new HashMap<>();
        int unions = 0;
        boolean hasLookup = false;
        boolean hasJoin = false;
        boolean hasString = false;
        for (JsonNode node : WorkerJson.array(graph, "nodes", routeOutbound ? 2 : 4, 32)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            JsonNode config = WorkerJson.object(node, "config");
            if (!"JDBC_SINK".equals(kind) && config.has("tableCreation")) throw WorkerJson.invalid();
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
                case "HTTP_SOURCE" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                    WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry",
                            "secretRef", "authType", "authHeader");
                    FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                    RecordSnapshotSupport.fields(WorkerJson.array(config, "fields", 1, 256));
                    sources.put(id, node);
                }
                case "JDBC_SOURCE" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                    WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "columns",
                            "where", "whereCondition", "orderBy", "limit", "fetchSize", "maxRows", "timeoutSeconds",
                            "watermarkMode", "watermarkColumns", "deleteFlagColumn");
                    WorkerJson.bindingId(config);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    sources.put(id, node);
                }
                case "JDBC_SINK" -> {
                    // EXP-11D: a v6 graph freezes two to four sinks; every other capability one.
                    if (sinkNodes.put(id, node) != null) throw WorkerJson.invalid();
                    JdbcSinkContract.configFields(config, routeOutbound);
                    if (routeOutbound) {
                        if (config.has("writeMode")) {
                            String wm = WorkerJson.text(config, "writeMode", 16, false);
                            if (!"INSERT".equals(wm) && !"UPSERT".equals(wm)) throw WorkerJson.invalid();
                        }
                    } else {
                        if (config.has("writeMode") && !"INSERT".equals(WorkerJson.text(config, "writeMode", 16, false))) throw WorkerJson.invalid();
                    }
                    WorkerJson.bindingId(config);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65536, 1024, 1048576);
                }
                case "FILE_SINK" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                    if (sinkNodes.put(id, node) != null) throw WorkerJson.invalid();
                    WorkerJson.allowed(config, "format", "maxRows", "timeoutSeconds", "maxValueBytes", "maxBytes");
                    com.sqlmanager.etl.connector.file.FileOutputFormat.valueOf(WorkerJson.text(config, "format", 16, false));
                    SnapshotPlan.optionalInteger(config, "maxRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65536, 1024, 1048576);
                    SnapshotPlan.optionalInteger(config, "maxBytes", 67_108_864L, 8L * 1024 * 1024, 64L * 1024 * 1024);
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
                case "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING",
                        "MASK", "EXPRESSION", "JSON_EXTRACT", "UNNEST" -> {
                    if ("STRING".equals(kind)) hasString = true;
                }
                case "NUMBER", "TEXT", "DATE", "ASSERT", "SORT", "DEDUP", "GROUP_BY" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                }
                case "ROUTE" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                }
                case "KAFKA_SINK", "RABBITMQ_SINK", "ROCKETMQ_SINK", "HTTP_SINK",
                        "ELASTICSEARCH_SINK", "REDIS_SINK", "OBJECT_STORAGE_SINK" -> {
                    if (!routeOutbound) throw WorkerJson.invalid();
                    if (sinkNodes.put(id, node) != null) throw WorkerJson.invalid();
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
        if (!subflow && !multiSink && !expected.equals(capability)) throw WorkerJson.invalid();
        if (routeOutbound) {
            if (sinkNodes.isEmpty() || sinkNodes.size() > 8) throw WorkerJson.invalid();
        } else if (multiSink) {
            if (sinkNodes.size() < 2 || sinkNodes.size() > 4) throw WorkerJson.invalid();
        } else if (sinkNodes.size() != 1) throw WorkerJson.invalid();
        if (subflow) checkSubflowDefinition(definition, sinkNodes.values().iterator().next());
        // v5 is the only capability whose inline graph may be a plain linear chain: a subflow already
        // supplies the second branch, so UNION_ALL is not required there. v6 splits the stream into
        // its sinks, so it needs no merge node either.
        if (sources.isEmpty() || sources.size() > 8
                || (!subflow && !multiSink && unions == 0 && !hasLookup && !hasJoin)) throw WorkerJson.invalid();
        Set<String> edgeIds = new HashSet<>();
        Set<String> paths = new HashSet<>();
        Map<String, Set<Integer>> ports = new HashMap<>();
        for (JsonNode edge : WorkerJson.array(graph, "edges", routeOutbound ? 1 : 3, 64)) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            String from = SnapshotPlan.nodeId(edge, "source");
            String to = SnapshotPlan.nodeId(edge, "target");
            String sourcePort = WorkerJson.text(edge, "sourcePort", 16, false);
            String port = WorkerJson.text(edge, "targetPort", 16, false);
            // A v7 output may feed two distinct input ports on the same merge node.
            String path = from + "\u0000" + sourcePort + "\u0000" + to + (routeOutbound ? "\u0000" + port : "");
            if (!edgeIds.add(SnapshotPlan.nodeId(edge, "id")) || !declarations.containsKey(from) || !declarations.containsKey(to)
                    || from.equals(to) || !paths.add(path)) throw WorkerJson.invalid();
            String sourceKind = declarations.get(from).get("kind").textValue();
            if ("ROUTE".equals(sourceKind)) {
                if (!"default".equals(sourcePort) && !sourcePort.matches("case_[0-7]")) throw WorkerJson.invalid();
            } else if (!"out".equals(sourcePort)) {
                throw WorkerJson.invalid();
            }
            String targetKind = declarations.get(to).get("kind").textValue();
            if (multiSink && isSinkKind(sourceKind)) throw WorkerJson.invalid();
            if ("UNION_ALL".equals(targetKind)) {
                if (!port.matches("in[0-7]") || !ports.computeIfAbsent(to, ignored -> new HashSet<>()).add(port.charAt(2) - '0')) throw WorkerJson.invalid();
            }
            Port kind = Port.of(port, targetKind);
            if ("LOOKUP".equals(targetKind) || "JOIN".equals(targetKind)) {
                long same = incoming.get(to).stream().filter(item -> item.port().equals(port)).count();
                if (same != 0) throw WorkerJson.invalid();
            }
            incoming.get(to).add(new Incoming(from, port));
            children.get(from).add(new Edge(sourcePort, to, kind));
        }
        for (Map.Entry<String, JsonNode> item : declarations.entrySet()) {
            String id = item.getKey();
            String kind = item.getValue().get("kind").textValue();
            List<Incoming> inputs = incoming.get(id);
            int outgoing = children.get(id).size();
            if (isSourceKind(kind)) {
                if (!inputs.isEmpty() || outgoing == 0) throw WorkerJson.invalid();
            } else if (isSinkKind(kind)) {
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
        // Only an exclusive direct source can be read early. A v7 build may instead depend on
        // ordinary stream processing or on another node's EOF; these probes wait for that node.
        Set<String> stateSources = new TreeSet<>();
        for (Map.Entry<String, JsonNode> item : declarations.entrySet()) {
            String id = item.getKey();
            String kind = item.getValue().get("kind").textValue();
            if (!"LOOKUP".equals(kind) && !"JOIN".equals(kind)) continue;
            String statePort = "LOOKUP".equals(kind) ? "lookup" : "right";
            Incoming state = incoming.get(id).stream().filter(input -> statePort.equals(input.port())).findFirst().orElseThrow();
            if (sources.containsKey(state.from()) && children.get(state.from()).size() == 1) {
                stateSources.add(state.from());
            } else if (!routeOutbound) {
                // v1..v6 only admit FILE_SOURCE and require an exclusive direct build.
                throw WorkerJson.invalid();
            }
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
        ArrayNode steps = WorkerJson.array(plan, "steps", routeOutbound ? 0 : 1, 30);
        int index = 0;
        int maximum = 65536;
        for (JsonNode sinkNode : sinkNodes.values()) {
            String sk = sinkNode.get("kind").textValue();
            if ("JDBC_SINK".equals(sk) || "FILE_SINK".equals(sk)) {
                maximum = Math.max(maximum, (int) SnapshotPlan.optionalInteger(sinkNode.get("config"), "maxValueBytes", 65536, 1024, 1048576));
            }
        }
        Map<String, JsonNode> planSourcesById = new HashMap<>();
        for (JsonNode ps : WorkerJson.array(plan, "sources", 1, 8)) {
            planSourcesById.put(SnapshotPlan.nodeId(ps, "nodeId"), ps);
        }
        Map<String, List<RecordSnapshotSupport.FieldSpec>> outputs = new HashMap<>();
        SequencedMap<String, Node> compiled = new LinkedHashMap<>();
        Map<String, List<RecordSnapshotSupport.FieldSpec>> sinkOutputs = new TreeMap<>();
        List<RecordSnapshotSupport.FieldSpec> finalFields = null;
        for (String id : ordered) {
            JsonNode node = declarations.get(id);
            String kind = node.get("kind").textValue();
            List<RecordSnapshotSupport.FieldSpec> input;
            List<RecordSnapshotSupport.FieldSpec> output;
            TransformChain transform = null;
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind)) {
                input = RecordSnapshotSupport.fields((ArrayNode) node.get("config").get("fields"));
                output = input;
            } else if ("JDBC_SOURCE".equals(kind)) {
                JsonNode ps = planSourcesById.get(id);
                if (ps == null) throw WorkerJson.invalid();
                SnapshotPlan.FrozenTable frozenSource = SnapshotPlan.table(ps, true);
                input = RecordSnapshotSupport.fields(JdbcChainSnapshotPlan.fields(frozenSource));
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
                            RecordSnapshotSupport.schema(lookupFields), null, lookupOperator, null, null));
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
                            RecordSnapshotSupport.schema(rightFields), null, null, joinOperator, null));
                    continue;
                }
                input = outputs.get(parents.getFirst().from());
                RouteOperator routeOperator = null;
                if (isSinkKind(kind)) {
                    finalFields = input;
                    sinkOutputs.put(id, input);
                    output = input;
                } else {
                    if (index == steps.size()) throw WorkerJson.invalid();
                    JsonNode step = steps.get(index++);
                    WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
                    JsonNode config = node.get("config");
                    if ("ROUTE".equals(kind) && !config.has("matchMode")) {
                        // EtlRouteOutboundContract.routeDefaults only normalizes the compiled step.
                        ObjectNode normalized = config.deepCopy();
                        config = normalized.put("matchMode", "FIRST_MATCH");
                    }
                    if (!id.equals(SnapshotPlan.nodeId(step, "nodeId")) || !kind.equals(WorkerJson.text(step, "kind", 32, false))
                            || !config.equals(step.get("config"))
                            || !input.equals(RecordSnapshotSupport.fields(WorkerJson.array(step, "inputFields", 1, 256)))) throw WorkerJson.invalid();
                    if ("UNION_ALL".equals(kind)) {
                        for (Incoming parent : parents) if (!input.equals(outputs.get(parent.from()))) throw WorkerJson.invalid();
                        output = RecordSnapshotSupport.fields(WorkerJson.array(step, "outputFields", 1, 256));
                        if (!input.equals(output)) throw WorkerJson.invalid();
                    } else if ("ROUTE".equals(kind)) {
                        routeOperator = RouteOperator.compile(config, input, maximum);
                        for (Edge edge : children.get(id)) {
                            if (!routeOperator.isValidPort(edge.sourcePort())) throw WorkerJson.invalid();
                        }
                        output = RecordSnapshotSupport.fields(WorkerJson.array(step, "outputFields", 1, 256));
                        if (!input.equals(output)) throw WorkerJson.invalid();
                    } else {
                        ArrayNode inArr = WorkerJson.JSON.createArrayNode().addAll((ArrayNode) step.get("inputFields"));
                        ArrayNode stepArr = WorkerJson.JSON.createArrayNode().add(step);
                        if (routeOutbound) {
                            transform = TransformChain.compileQuality(inArr, stepArr, maximum, true);
                        } else {
                            transform = TransformChain.compile(inArr, stepArr, maximum);
                        }
                        output = transform.outputSpecs();
                    }
                }
                outputs.put(id, output);
                compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(input),
                        RecordSnapshotSupport.schema(input), null, null, transform, null, null, routeOperator));
                continue;
            }
            outputs.put(id, output);
            compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(input),
                    RecordSnapshotSupport.schema(input), null, null, transform, null, null, null));
        }
        if (index != steps.size() || sinkOutputs.size() != sinkNodes.size()) throw WorkerJson.invalid();
        if (!multiSink) {
            ArrayNode declared = WorkerJson.array(plan, "outputFields", 1, 256);
            if (finalFields == null || !finalFields.equals(RecordSnapshotSupport.fields(declared))) throw WorkerJson.invalid();
            ArrayNode expectedMappings = WorkerJson.JSON.createArrayNode();
            for (RecordSnapshotSupport.FieldSpec spec : finalFields) {
                String name = spec.field().name();
                expectedMappings.addObject().put("source", name).put("target", name);
            }
            if (!expectedMappings.equals(WorkerJson.array(plan, "mappings", 1, 256))) throw WorkerJson.invalid();
        }
        Set<String> streamSources = new TreeSet<>(sources.keySet());
        streamSources.removeAll(stateSources);
        JsonNode singleSink = multiSink ? null : sinkNodes.values().iterator().next();
        return new FileDagProgram(compiled, sources, singleSink, sinkNodes, sinkOutputs,
                multiSink ? null : finalFields, stateSources, streamSources);
    }

    /**
     * EXP-11D: the subgraph that a single sink's tour executes. A v6 graph is validated once and
     * then restricted per sink, so each tour reads its own sources and writes exactly one target.
     */
    FileDagProgram project(String sinkNodeId) {
        JsonNode sinkNode = sinkNodes.get(sinkNodeId);
        if (sinkNode == null) throw new IllegalArgumentException("DAG_SINK_ARGUMENT");
        Set<String> keep = new HashSet<>();
        List<String> pending = new ArrayList<>();
        pending.add(sinkNodeId);
        while (!pending.isEmpty()) {
            String id = pending.remove(pending.size() - 1);
            if (!keep.add(id)) continue;
            Node node = nodes.get(id);
            if (node == null) throw new IllegalArgumentException("DAG_SINK_ARGUMENT");
            // Reverse reachability needs the incoming edges, which are rebuilt from the children lists.
            for (Map.Entry<String, Node> candidate : nodes.entrySet()) {
                for (Edge edge : candidate.getValue().next()) {
                    if (edge.target().equals(id)) { pending.add(candidate.getKey()); break; }
                }
            }
        }
        SequencedMap<String, Node> restricted = new LinkedHashMap<>();
        for (Map.Entry<String, Node> entry : nodes.entrySet()) {
            if (!keep.contains(entry.getKey())) continue;
            Node node = entry.getValue();
            List<Edge> next = new ArrayList<>();
            for (Edge edge : node.next()) if (keep.contains(edge.target())) next.add(edge);
            restricted.put(node.id(), new Node(node.id(), node.kind(), List.copyOf(next), node.fields(), node.schema(),
                    node.stateFields(), node.stateSchema(), node.transform(), node.lookup(), node.join(), node.route()));
        }
        Map<String, JsonNode> selected = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : sources.entrySet()) if (keep.contains(entry.getKey())) selected.put(entry.getKey(), entry.getValue());
        Set<String> state = new TreeSet<>(stateSources);
        state.retainAll(keep);
        Set<String> stream = new TreeSet<>(selected.keySet());
        stream.removeAll(state);
        return new FileDagProgram(restricted, selected, sinkNode, Map.of(sinkNodeId, sinkNode),
                Map.of(sinkNodeId, sinkOutputs.get(sinkNodeId)), sinkOutputs.get(sinkNodeId), state, stream);
    }

    /** Inlining replaces SUBFLOW nodes, never the outer target or its creation declaration. */
    private static void checkSubflowDefinition(JsonNode definition, JsonNode expandedSink) throws IOException {
        boolean subflow = false;
        JsonNode expected = expandedSink.path("config").path("tableCreation");
        boolean found = false;
        for (JsonNode node : WorkerJson.array(definition, "nodes", 1, 32)) {
            if ("SUBFLOW".equals(node.path("kind").asText())) subflow = true;
            JsonNode option = node.path("config").path("tableCreation");
            if (option.isMissingNode()) continue;
            if (found || !"JDBC_SINK".equals(node.path("kind").asText())
                    || !expandedSink.path("id").equals(node.path("id")) || !expected.equals(option)) {
                throw WorkerJson.invalid();
            }
            found = true;
        }
        if (!subflow || (!expected.isMissingNode() && !found)) throw WorkerJson.invalid();
    }
}
