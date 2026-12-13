package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class FileDagSnapshotPlan {
    final FileDagProgram program;
    final SnapshotPlan.FrozenTable sink;
    final RecordJdbcPlan records;
    final Map<Long, String> connectionHashes;
    private final Map<String, FileSnapshotPlan> inputs;
    /** EXP-11D: one frozen execution plan per sink, ascending node id; empty for v1..v5. */
    final Map<String, Sink> sinks;

    /** One sink's independently committed tour: its own subgraph, source factory and write plan. */
    static final class Sink {
        final String nodeId;
        final String kind;
        final SnapshotPlan.FrozenTable table;
        final RecordJdbcPlan records;
        final JsonNode outboundConfig;
        final com.sqlmanager.etl.core.RecordSchema outboundSchema;
        final JdbcBudgets outboundBudgets;
        final FileDagProgram program;
        private final Map<String, FileSnapshotPlan> inputs;

        private Sink(String nodeId, SnapshotPlan.FrozenTable table, RecordJdbcPlan records,
                     FileDagProgram program, Map<String, FileSnapshotPlan> inputs) {
            this.nodeId = nodeId;
            this.kind = "JDBC_SINK";
            this.table = table;
            this.records = records;
            this.outboundConfig = null;
            this.outboundSchema = null;
            this.outboundBudgets = null;
            this.program = program;
            this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
        }

        private Sink(String nodeId, String kind, JsonNode outboundConfig,
                     com.sqlmanager.etl.core.RecordSchema outboundSchema, JdbcBudgets outboundBudgets,
                     FileDagProgram program, Map<String, FileSnapshotPlan> inputs) {
            this.nodeId = nodeId;
            this.kind = kind;
            this.table = null;
            this.records = null;
            this.outboundConfig = outboundConfig;
            this.outboundSchema = outboundSchema;
            this.outboundBudgets = outboundBudgets;
            this.program = program;
            this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
        }

        boolean isOutbound() {
            return table == null;
        }

        RecordSource source(Map<String, String> roots, ExecutionHooks hooks, long started, NodeMetrics metrics) {
            if (roots == null || !roots.keySet().containsAll(inputs.keySet())) {
                throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
            }
            Map<String, RecordSource> sources = new LinkedHashMap<>();
            for (Map.Entry<String, FileSnapshotPlan> entry : inputs.entrySet()) {
                sources.put(entry.getKey(), entry.getValue().source(roots.get(entry.getKey()), hooks, started));
            }
            JdbcBudgets budgets = isOutbound() ? outboundBudgets : records.budgets();
            return new FileDagRecordSource(program, sources, budgets, hooks, started, metrics);
        }
    }

    private FileDagSnapshotPlan(FileDagProgram program, SnapshotPlan.FrozenTable sink, RecordJdbcPlan records,
                                Map<String, FileSnapshotPlan> inputs, Map<String, Sink> sinks) {
        this.program = program;
        this.sink = sink;
        this.records = records;
        this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
        this.sinks = Collections.unmodifiableMap(new TreeMap<>(sinks));
        if (sink != null) {
            this.connectionHashes = Map.of(sink.connectionId, sink.configurationHash);
        } else {
            Map<Long, String> hashes = new LinkedHashMap<>();
            for (Sink s : sinks.values()) {
                if (s.table != null) {
                    hashes.put(s.table.connectionId, s.table.configurationHash);
                }
            }
            this.connectionHashes = Collections.unmodifiableMap(hashes);
        }
    }

    static FileDagSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            FileDagProgram program = FileDagProgram.parse(snapshot);
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            if (program.sink == null) return parseMultiSink(snapshot, plan, program);
            SnapshotPlan.FrozenTable sink = FileSnapshotPlan.sink(plan, program.sink);
            List<JdbcBatchPlan.Mapping> mappings = RecordSnapshotSupport.mappings(program.outputFields, sink,
                    WorkerJson.array(plan, "mappings", 1, 256));
            JdbcBudgets budgets = RecordSnapshotSupport.budgets(WorkerJson.object(plan, "budgets"), sink,
                    WorkerJson.object(program.sink, "config"));
            JsonNode ref = WorkerJson.array(snapshot, "connections", 1, 1).get(0);
            WorkerJson.fields(ref, "id", "configurationHash", "credentialRef");
            if (WorkerJson.integer(ref, "id", 1, Long.MAX_VALUE) != sink.connectionId
                    || !WorkerJson.hex(ref, "configurationHash").equals(sink.configurationHash)
                    || !("datasource:" + sink.connectionId).equals(WorkerJson.text(ref, "credentialRef", 64, false))) throw WorkerJson.invalid();
            JsonNode target = WorkerJson.array(snapshot, "targetKeys", 1, 1).get(0);
            if (!target.isTextual() || !sink.tableIdentity.equals(target.textValue())) throw WorkerJson.invalid();
            Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
            String previous = "";
            for (JsonNode source : WorkerJson.array(plan, "sources", program.sources.size(), program.sources.size())) {
                String id = SnapshotPlan.nodeId(source, "nodeId");
                JsonNode node = program.sources.get(id);
                if (node == null || previous.compareTo(id) >= 0) throw WorkerJson.invalid();
                inputs.put(id, FileSnapshotPlan.input(source, node, program.outputFields, sink, mappings, budgets));
                previous = id;
            }
            if (!inputs.keySet().equals(program.sources.keySet())) throw WorkerJson.invalid();
            RecordJdbcPlan records = new RecordJdbcPlan(RecordSnapshotSupport.schema(program.outputFields), sink.jdbc, mappings, budgets);
            return new FileDagSnapshotPlan(program, sink, records, inputs, Map.of());
        } catch (RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    /**
     * EXP-11D section 1: {@code plan.sinks} freezes two to four seventeen-key entries in ascending
     * node id order, all bound to the snapshot's single connection, one target key each.
     */
    private static FileDagSnapshotPlan parseMultiSink(JsonNode snapshot, JsonNode plan, FileDagProgram program)
            throws IOException {
        String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
        boolean routeOutbound = FileDagProgram.ROUTE_OUTBOUND_CAPABILITY.equals(capability);
        ArrayNode declared = WorkerJson.array(plan, "sinks", routeOutbound ? 1 : 2, routeOutbound ? 8 : 4);
        if (declared.size() != program.sinkNodes.size()) throw WorkerJson.invalid();
        Map<Long, String> declaredConns = new LinkedHashMap<>();
        ArrayNode connArray = WorkerJson.array(snapshot, "connections", routeOutbound ? 0 : 1, routeOutbound ? 8 : 1);
        for (JsonNode ref : connArray) {
            WorkerJson.fields(ref, "id", "configurationHash", "credentialRef");
            long cid = WorkerJson.integer(ref, "id", 1, Long.MAX_VALUE);
            String chash = WorkerJson.hex(ref, "configurationHash");
            if (!("datasource:" + cid).equals(WorkerJson.text(ref, "credentialRef", 64, false))) throw WorkerJson.invalid();
            declaredConns.put(cid, chash);
        }
        ArrayNode targets = WorkerJson.array(snapshot, "targetKeys", declared.size(), declared.size());
        Map<String, Sink> sinks = new TreeMap<>();
        String previous = "";
        for (int index = 0; index < declared.size(); index++) {
            JsonNode entry = declared.get(index);
            String entryKind = routeOutbound ? WorkerJson.text(entry, "kind", 32, false) : "JDBC_SINK";
            if (OutboundSinkExecutor.isOutboundKind(entryKind)) {
                WorkerJson.fields(entry, "nodeId", "kind", "targetKey", "config", "outputFields", "mappings");
                String nodeId = SnapshotPlan.nodeId(entry, "nodeId");
                if (previous.compareTo(nodeId) >= 0) throw WorkerJson.invalid();
                previous = nodeId;
                JsonNode sinkNode = program.sinkNodes.get(nodeId);
                List<RecordSnapshotSupport.FieldSpec> outputFields = program.sinkOutputs.get(nodeId);
                if (sinkNode == null || outputFields == null || !entryKind.equals(sinkNode.get("kind").textValue())) {
                    throw WorkerJson.invalid();
                }
                if (!outputFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(entry, "outputFields", 1, 256)))) {
                    throw WorkerJson.invalid();
                }
                String targetKey = WorkerJson.hex(entry, "targetKey");
                JsonNode target = targets.get(index);
                if (!target.isTextual() || !targetKey.equals(target.textValue())) throw WorkerJson.invalid();
                JsonNode sinkCfg = WorkerJson.object(entry, "config");
                int batchSize = (int) SnapshotPlan.optionalInteger(sinkCfg, "batchSize", 100, 1, 500);
                int timeoutSeconds = (int) SnapshotPlan.optionalInteger(sinkCfg, "timeoutSeconds", 30, 1, 300);
                JdbcBudgets budgets = new JdbcBudgets(batchSize, 100_000L, timeoutSeconds, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
                FileDagProgram projected = program.project(nodeId);
                Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
                for (JsonNode source : WorkerJson.array(plan, "sources", 1, 8)) {
                    String id = SnapshotPlan.nodeId(source, "nodeId");
                    JsonNode node = projected.sources.get(id);
                    if (node == null) continue;
                    inputs.put(id, FileSnapshotPlan.outboundInput(source, node, outputFields, budgets));
                }
                if (!inputs.keySet().equals(projected.sources.keySet())) throw WorkerJson.invalid();
                sinks.put(nodeId, new Sink(nodeId, entryKind, sinkCfg,
                        RecordSnapshotSupport.schema(outputFields), budgets, projected, inputs));
                continue;
            }
            if (routeOutbound) {
                WorkerJson.fields(entry, "kind", "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                        "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                        "columns", "primaryKeys", "outputFields", "mappings", "budgets");
            } else {
                WorkerJson.fields(entry, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                        "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                        "columns", "primaryKeys", "outputFields", "mappings", "budgets");
            }
            String nodeId = SnapshotPlan.nodeId(entry, "nodeId");
            if (previous.compareTo(nodeId) >= 0) throw WorkerJson.invalid();
            previous = nodeId;
            JsonNode sinkNode = program.sinkNodes.get(nodeId);
            List<RecordSnapshotSupport.FieldSpec> outputFields = program.sinkOutputs.get(nodeId);
            if (sinkNode == null || outputFields == null) throw WorkerJson.invalid();
            if (!outputFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(entry, "outputFields", 1, 256)))) {
                throw WorkerJson.invalid();
            }
            SnapshotPlan.FrozenTable table = FileSnapshotPlan.sinkEntry(entry, sinkNode);
            String expectedHash = declaredConns.get(table.connectionId);
            if (expectedHash == null || !table.configurationHash.equals(expectedHash)) {
                throw WorkerJson.invalid();
            }
            if (!WorkerJson.bindsConnection(WorkerJson.object(sinkNode, "config"), table.connectionId)) throw WorkerJson.invalid();
            if (!WorkerJson.canonical(WorkerJson.object(entry, "budgets"))
                    .equals(WorkerJson.canonical(WorkerJson.object(sinkNode, "config")))) throw WorkerJson.invalid();
            JsonNode target = targets.get(index);
            if (!target.isTextual() || !table.tableIdentity.equals(target.textValue())) throw WorkerJson.invalid();
            List<JdbcBatchPlan.Mapping> mappings = RecordSnapshotSupport.mappings(outputFields, table,
                    WorkerJson.array(entry, "mappings", 1, 256));
            JdbcBudgets budgets = RecordSnapshotSupport.budgets(WorkerJson.object(entry, "budgets"), table,
                    WorkerJson.object(sinkNode, "config"));
            FileDagProgram projected = program.project(nodeId);
            Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
            String previousSource = "";
            for (JsonNode source : WorkerJson.array(plan, "sources", projected.sources.size(), 8)) {
                String id = SnapshotPlan.nodeId(source, "nodeId");
                JsonNode node = projected.sources.get(id);
                if (node == null) {
                    if (routeOutbound) continue;
                    throw WorkerJson.invalid();
                }
                if (previousSource.compareTo(id) >= 0) throw WorkerJson.invalid();
                inputs.put(id, FileSnapshotPlan.input(source, node, outputFields, table, mappings, budgets));
                previousSource = id;
            }
            if (!inputs.keySet().equals(projected.sources.keySet())) throw WorkerJson.invalid();
            sinks.put(nodeId, new Sink(nodeId, table, new RecordJdbcPlan(RecordSnapshotSupport.schema(outputFields),
                    table.jdbc, mappings, budgets), projected, inputs));
        }
        if (!sinks.keySet().equals(program.sinkNodes.keySet())) throw WorkerJson.invalid();
        return new FileDagSnapshotPlan(program, null, null, Collections.emptyMap(), sinks);
    }

    boolean multiSink() { return !sinks.isEmpty(); }

    Map<String, String> roots(JsonNode files) throws IOException {
        Map<String, FileSnapshotPlan> union = new TreeMap<>(inputs);
        for (Sink sink : sinks.values()) for (Map.Entry<String, FileSnapshotPlan> input : sink.inputs.entrySet()) {
            union.putIfAbsent(input.getKey(), input.getValue());
        }
        if (files == null || !files.isArray() || files.size() != union.size()) throw WorkerJson.invalid();
        Map<String, String> result = new LinkedHashMap<>();
        String previous = "";
        for (JsonNode entry : files) {
            WorkerJson.fields(entry, "nodeId", "file");
            String id = SnapshotPlan.nodeId(entry, "nodeId");
            FileSnapshotPlan input = union.get(id);
            if (input == null || previous.compareTo(id) >= 0) throw WorkerJson.invalid();
            result.put(id, input.fileRoot(WorkerJson.object(entry, "file")));
            previous = id;
        }
        if (!result.keySet().equals(union.keySet())) throw WorkerJson.invalid();
        return Map.copyOf(result);
    }

    RecordSource source(Map<String, String> roots, ExecutionHooks hooks, long started) {
        return source(roots, hooks, started, null);
    }

    RecordSource source(Map<String, String> roots, ExecutionHooks hooks, long started, NodeMetrics metrics) {
        if (roots == null || !roots.keySet().equals(inputs.keySet())) throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
        Map<String, RecordSource> sources = new LinkedHashMap<>();
        for (Map.Entry<String, FileSnapshotPlan> entry : inputs.entrySet()) {
            sources.put(entry.getKey(), entry.getValue().source(roots.get(entry.getKey()), hooks, started));
        }
        return new FileDagRecordSource(program, sources, records.budgets(), hooks, started, metrics);
    }

    /** EXP-11D: every sink tour reads only the sources of its own frozen subgraph. */
    Sink sink(String nodeId) {
        Sink sink = sinks.get(nodeId);
        if (sink == null) throw new IllegalArgumentException("DAG_SINK_ARGUMENT");
        return sink;
    }
}
