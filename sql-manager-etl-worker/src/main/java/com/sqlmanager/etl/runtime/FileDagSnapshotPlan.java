package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.IOException;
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

    private FileDagSnapshotPlan(FileDagProgram program, SnapshotPlan.FrozenTable sink, RecordJdbcPlan records,
                                Map<String, FileSnapshotPlan> inputs) {
        this.program = program;
        this.sink = sink;
        this.records = records;
        this.connectionHashes = Map.of(sink.connectionId, sink.configurationHash);
        this.inputs = java.util.Collections.unmodifiableMap(new TreeMap<>(inputs));
    }

    static FileDagSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            FileDagProgram program = FileDagProgram.parse(snapshot);
            JsonNode plan = WorkerJson.object(snapshot, "plan");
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
            return new FileDagSnapshotPlan(program, sink, records, inputs);
        } catch (RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    Map<String, String> roots(JsonNode files) throws IOException {
        if (files == null || !files.isArray() || files.size() != inputs.size()) throw WorkerJson.invalid();
        Map<String, String> result = new LinkedHashMap<>();
        String previous = "";
        for (JsonNode entry : files) {
            WorkerJson.fields(entry, "nodeId", "file");
            String id = SnapshotPlan.nodeId(entry, "nodeId");
            FileSnapshotPlan input = inputs.get(id);
            if (input == null || previous.compareTo(id) >= 0) throw WorkerJson.invalid();
            result.put(id, input.fileRoot(WorkerJson.object(entry, "file")));
            previous = id;
        }
        if (!result.keySet().equals(inputs.keySet())) throw WorkerJson.invalid();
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
}
