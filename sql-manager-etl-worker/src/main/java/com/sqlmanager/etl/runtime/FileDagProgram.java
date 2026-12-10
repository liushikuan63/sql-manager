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

final class FileDagProgram {
    record Node(String id, String kind, List<String> next, List<RecordSnapshotSupport.FieldSpec> fields,
                RecordSchema schema, TransformChain transform) { }

    final Map<String, Node> nodes;
    final Map<String, JsonNode> sources;
    final JsonNode sink;
    final List<RecordSnapshotSupport.FieldSpec> outputFields;

    private FileDagProgram(Map<String, Node> nodes, Map<String, JsonNode> sources, JsonNode sink,
                           List<RecordSnapshotSupport.FieldSpec> outputFields) {
        this.nodes = Map.copyOf(nodes);
        this.sources = java.util.Collections.unmodifiableMap(new TreeMap<>(sources));
        this.sink = sink;
        this.outputFields = List.copyOf(outputFields);
    }

    static boolean supports(String capability) {
        return "file-dag-v1".equals(capability) || "file-dag-v2".equals(capability);
    }

    static FileDagProgram parse(JsonNode snapshot) throws IOException {
        WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        if (WorkerJson.integer(snapshot, "protocolVersion", 2, 2) != 2
                || !supports(capability)
                || snapshot.toString().getBytes(StandardCharsets.UTF_8).length > 1048576) throw WorkerJson.invalid();
        JsonNode definition = WorkerJson.object(snapshot, "definition");
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        WorkerJson.integer(definition, "protocolVersion", 2, 2);
        JsonNode plan = WorkerJson.object(snapshot, "plan");
        WorkerJson.fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        Map<String, JsonNode> declarations = new HashMap<>();
        Map<String, JsonNode> sources = new TreeMap<>();
        Map<String, List<String>> parents = new HashMap<>();
        Map<String, List<String>> children = new HashMap<>();
        JsonNode sink = null;
        int unions = 0;
        for (JsonNode node : WorkerJson.array(definition, "nodes", 4, 32)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            JsonNode config = WorkerJson.object(node, "config");
            if (declarations.put(id, node) != null) throw WorkerJson.invalid();
            parents.put(id, new ArrayList<>());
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
                    WorkerJson.allowed(config, "dataSourceId", "schema", "table", "writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
                    WorkerJson.integer(config, "dataSourceId", 1, Long.MAX_VALUE);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    if (config.has("writeMode") && !"INSERT".equals(WorkerJson.text(config, "writeMode", 16, false))) throw WorkerJson.invalid();
                    SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10000, 1, 100000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65536, 1024, 1048576);
                }
                case "UNION_ALL" -> { WorkerJson.fields(config); unions++; }
                case "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING" -> { }
                default -> throw WorkerJson.invalid();
            }
        }
        boolean strings = declarations.values().stream().anyMatch(node -> "STRING".equals(node.get("kind").textValue()));
        if (strings != "file-dag-v2".equals(capability)) throw WorkerJson.invalid();
        if (sources.isEmpty() || sources.size() > 8 || sink == null || unions == 0) throw WorkerJson.invalid();
        Set<String> edgeIds = new HashSet<>();
        Set<String> paths = new HashSet<>();
        Map<String, Set<Integer>> ports = new HashMap<>();
        for (JsonNode edge : WorkerJson.array(definition, "edges", 3, 64)) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            String from = SnapshotPlan.nodeId(edge, "source");
            String to = SnapshotPlan.nodeId(edge, "target");
            if (!edgeIds.add(SnapshotPlan.nodeId(edge, "id")) || !declarations.containsKey(from) || !declarations.containsKey(to)
                    || from.equals(to) || !paths.add(from + "\u0000" + to)
                    || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))) throw WorkerJson.invalid();
            String port = WorkerJson.text(edge, "targetPort", 16, false);
            if ("UNION_ALL".equals(declarations.get(to).get("kind").textValue())) {
                if (!port.matches("in[0-7]") || !ports.computeIfAbsent(to, ignored -> new HashSet<>()).add(port.charAt(2) - '0')) throw WorkerJson.invalid();
            } else if (!"in".equals(port)) throw WorkerJson.invalid();
            parents.get(to).add(from);
            children.get(from).add(to);
        }
        for (Map.Entry<String, JsonNode> item : declarations.entrySet()) {
            String id = item.getKey();
            String kind = item.getValue().get("kind").textValue();
            int incoming = parents.get(id).size();
            int outgoing = children.get(id).size();
            if ("FILE_SOURCE".equals(kind)) {
                if (incoming != 0 || outgoing == 0) throw WorkerJson.invalid();
            } else if ("JDBC_SINK".equals(kind)) {
                if (incoming != 1 || outgoing != 0) throw WorkerJson.invalid();
            } else {
                if (outgoing == 0) throw WorkerJson.invalid();
                if ("UNION_ALL".equals(kind)) {
                    if (incoming < 2 || incoming > 8 || ports.get(id) == null || ports.get(id).size() != incoming) throw WorkerJson.invalid();
                    for (int port = 0; port < incoming; port++) if (!ports.get(id).contains(port)) throw WorkerJson.invalid();
                } else if (incoming != 1) throw WorkerJson.invalid();
            }
        }
        Map<String, Integer> remaining = new HashMap<>();
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String id : declarations.keySet()) {
            remaining.put(id, parents.get(id).size());
            if (parents.get(id).isEmpty()) ready.add(id);
            children.get(id).sort(String::compareTo);
        }
        List<String> ordered = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.remove();
            ordered.add(id);
            for (String to : children.get(id)) if (remaining.compute(to, (ignored, count) -> count - 1) == 0) ready.add(to);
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
                input = outputs.get(parents.get(id).getFirst());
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
                        for (String parent : parents.get(id)) if (!input.equals(outputs.get(parent))) throw WorkerJson.invalid();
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
            compiled.put(id, new Node(id, kind, List.copyOf(children.get(id)), List.copyOf(input), RecordSnapshotSupport.schema(input), transform));
        }
        if (index != steps.size() || finalFields == null
                || !finalFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(plan, "outputFields", 1, 256)))) throw WorkerJson.invalid();
        ArrayNode expected = WorkerJson.JSON.createArrayNode();
        for (RecordSnapshotSupport.FieldSpec spec : finalFields) {
            String name = spec.field().name();
            expected.addObject().put("source", name).put("target", name);
        }
        if (!expected.equals(WorkerJson.array(plan, "mappings", 1, 256))) throw WorkerJson.invalid();
        return new FileDagProgram(compiled, sources, sink, finalFields);
    }
}
