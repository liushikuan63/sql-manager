package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class FileDagSnapshotPlan {
    record OutputTarget(String root, String artifactId) { }

    static final class DagSource {
        final String nodeId;
        final String kind;
        final FileSnapshotPlan filePlan;
        final HttpSourcePlan httpPlan;
        final SnapshotPlan.FrozenTable jdbcTable;
        final JdbcPredicate jdbcPredicate;
        final List<RecordSnapshotSupport.FieldSpec> jdbcFields;
        final RecordSchema jdbcSchema;

        static DagSource file(String nodeId, FileSnapshotPlan filePlan) {
            return new DagSource(nodeId, "FILE_SOURCE", filePlan, null, null, null, null, null);
        }

        static DagSource http(String nodeId, HttpSourcePlan httpPlan) {
            return new DagSource(nodeId, "HTTP_SOURCE", null, httpPlan, null, null, null, null);
        }

        static DagSource jdbc(String nodeId, SnapshotPlan.FrozenTable table, JdbcPredicate predicate,
                              List<RecordSnapshotSupport.FieldSpec> fields) {
            return new DagSource(nodeId, "JDBC_SOURCE", null, null, table, predicate,
                    List.copyOf(fields), RecordSnapshotSupport.schema(fields));
        }

        private DagSource(String nodeId, String kind, FileSnapshotPlan filePlan, HttpSourcePlan httpPlan,
                          SnapshotPlan.FrozenTable jdbcTable, JdbcPredicate jdbcPredicate,
                          List<RecordSnapshotSupport.FieldSpec> jdbcFields, RecordSchema jdbcSchema) {
            this.nodeId = nodeId;
            this.kind = kind;
            this.filePlan = filePlan;
            this.httpPlan = httpPlan;
            this.jdbcTable = jdbcTable;
            this.jdbcPredicate = jdbcPredicate;
            this.jdbcFields = jdbcFields;
            this.jdbcSchema = jdbcSchema;
        }
    }

    final FileDagProgram program;
    final SnapshotPlan.FrozenTable sink;
    final RecordJdbcPlan records;
    final Map<Long, String> connectionHashes;
    final Map<Long, JdbcDialect> connectionDialects;
    private final Map<String, FileSnapshotPlan> inputs;
    final Map<String, DagSource> allSources;
    /** EXP-11D: one frozen execution plan per sink, ascending node id; empty for v1..v5. */
    final Map<String, Sink> sinks;

    @FunctionalInterface
    interface SourceOpener {
        RecordSource open(DagSource source, JdbcBudgets budgets);
    }

    /** One sink's independently committed tour: its own subgraph, source factory and write plan. */
    static final class Sink {
        final String nodeId;
        final String kind;
        final SnapshotPlan.FrozenTable table;
        final RecordJdbcPlan records;
        final JsonNode outboundConfig;
        final RecordSchema outboundSchema;
        final JdbcBudgets outboundBudgets;
        final FileArtifactExecutor.OutputSpec fileOutputSpec;
        final FileDagProgram program;
        private final Map<String, FileSnapshotPlan> inputs;
        final Map<String, DagSource> dagSources;

        private Sink(String nodeId, SnapshotPlan.FrozenTable table, RecordJdbcPlan records,
                     FileDagProgram program, Map<String, FileSnapshotPlan> inputs,
                     Map<String, DagSource> dagSources) {
            this.nodeId = nodeId;
            this.kind = "JDBC_SINK";
            this.table = table;
            this.records = records;
            this.outboundConfig = null;
            this.outboundSchema = null;
            this.outboundBudgets = null;
            this.fileOutputSpec = null;
            this.program = program;
            this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
            this.dagSources = Collections.unmodifiableMap(new TreeMap<>(dagSources));
        }

        private Sink(String nodeId, String kind, JsonNode outboundConfig,
                     RecordSchema outboundSchema, JdbcBudgets outboundBudgets,
                     FileDagProgram program, Map<String, FileSnapshotPlan> inputs,
                     Map<String, DagSource> dagSources) {
            this.nodeId = nodeId;
            this.kind = kind;
            this.table = null;
            this.records = null;
            this.outboundConfig = outboundConfig;
            this.outboundSchema = outboundSchema;
            this.outboundBudgets = outboundBudgets;
            this.fileOutputSpec = null;
            this.program = program;
            this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
            this.dagSources = Collections.unmodifiableMap(new TreeMap<>(dagSources));
        }

        private Sink(String nodeId, FileArtifactExecutor.OutputSpec fileOutputSpec, JdbcBudgets fileBudgets,
                     FileDagProgram program, Map<String, FileSnapshotPlan> inputs,
                     Map<String, DagSource> dagSources) {
            this.nodeId = nodeId;
            this.kind = "FILE_SINK";
            this.table = null;
            this.records = null;
            this.outboundConfig = null;
            this.outboundSchema = fileOutputSpec.outputSchema();
            this.outboundBudgets = fileBudgets;
            this.fileOutputSpec = fileOutputSpec;
            this.program = program;
            this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
            this.dagSources = Collections.unmodifiableMap(new TreeMap<>(dagSources));
        }

        boolean isOutbound() {
            return OutboundSinkExecutor.isOutboundKind(kind);
        }

        boolean isFileSink() {
            return "FILE_SINK".equals(kind);
        }

        JdbcBudgets budgets() {
            return records == null ? outboundBudgets : records.budgets();
        }

        private static RecordSource openDagSource(DagSource ds,
                                                  Map<String, String> roots,
                                                  Map<String, HttpEndpointPolicy> httpPolicies,
                                                  MultiSinkExecutor.Connections connections,
                                                  Map<String, String> secrets,
                                                  JdbcBudgets budgets,
                                                  ExecutionHooks hooks,
                                                  long started) {
            switch (ds.kind) {
                case "FILE_SOURCE": {
                    if (roots == null || !roots.containsKey(ds.nodeId)) {
                        throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
                    }
                    return ds.filePlan.source(roots.get(ds.nodeId), budgets, hooks, started, null);
                }
                case "HTTP_SOURCE": {
                    HttpEndpointPolicy policy = httpPolicies == null ? null : httpPolicies.get(ds.nodeId);
                    if (policy == null) {
                        throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
                    }
                    return ds.httpPlan.source(policy, hooks, started,
                            budgets.maxRows(), budgets.maxValueBytes(), budgets.timeoutSeconds(), secrets);
                }
                case "JDBC_SOURCE": {
                    if (connections == null) {
                        throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
                    }
                    return new RecordSource() {
                        private Connection conn;
                        private JdbcRecordSource delegate;
                        @Override public void read(RowConsumer consumer) throws Exception {
                            conn = connections.open(ds.jdbcTable.connectionId);
                            PhysicalConnectionVerifier.verify(conn, ds.jdbcTable);
                            delegate = new JdbcRecordSource(conn, ds.jdbcTable.jdbc, ds.jdbcPredicate, budgets, hooks);
                            delegate.read(consumer);
                        }
                        @Override public void close() throws Exception {
                            Exception first = null;
                            if (delegate != null) {
                                try { delegate.close(); } catch (Exception ex) { first = ex; }
                            }
                            if (conn != null) {
                                try { conn.close(); } catch (Exception ex) { if (first == null) first = ex; }
                            }
                            if (first != null) throw first;
                        }
                    };
                }
                default:
                    throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
            }
        }
    }

    private FileDagSnapshotPlan(FileDagProgram program, SnapshotPlan.FrozenTable sink, RecordJdbcPlan records,
                                Map<String, FileSnapshotPlan> inputs, Map<String, Sink> sinks) {
        this.program = program;
        this.sink = sink;
        this.records = records;
        this.inputs = Collections.unmodifiableMap(new TreeMap<>(inputs));
        this.sinks = Collections.unmodifiableMap(new TreeMap<>(sinks));
        Map<String, DagSource> unionSources = new TreeMap<>();
        for (Map.Entry<String, FileSnapshotPlan> e : inputs.entrySet()) {
            unionSources.put(e.getKey(), DagSource.file(e.getKey(), e.getValue()));
        }
        for (Sink s : sinks.values()) {
            for (Map.Entry<String, DagSource> e : s.dagSources.entrySet()) {
                unionSources.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        this.allSources = Collections.unmodifiableMap(unionSources);
        Map<Long, String> hashes = new LinkedHashMap<>();
        Map<Long, JdbcDialect> dialects = new LinkedHashMap<>();
        if (sink != null) {
            hashes.put(sink.connectionId, sink.configurationHash);
            dialects.put(sink.connectionId, sink.jdbc.dialect());
        } else {
            for (DagSource ds : unionSources.values()) {
                if (ds.jdbcTable != null) {
                    hashes.put(ds.jdbcTable.connectionId, ds.jdbcTable.configurationHash);
                    dialects.put(ds.jdbcTable.connectionId, ds.jdbcTable.jdbc.dialect());
                }
            }
            for (Sink s : sinks.values()) {
                if (s.table != null) {
                    hashes.put(s.table.connectionId, s.table.configurationHash);
                    dialects.put(s.table.connectionId, s.table.jdbc.dialect());
                }
            }
        }
        this.connectionHashes = Collections.unmodifiableMap(hashes);
        this.connectionDialects = Collections.unmodifiableMap(dialects);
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
                    WorkerJson.object(program.sink, "config"), mappings);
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
        ArrayNode connArray = WorkerJson.array(snapshot, "connections", routeOutbound ? 0 : 1, routeOutbound ? 16 : 1);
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
                if (sinkCfg.has("tableCreation")) throw WorkerJson.invalid();
                JdbcBudgets budgets = outboundBudgets(entryKind, sinkCfg);
                if (!budgets.equals(outboundBudgets(entryKind, sinkNode.get("config")))) throw WorkerJson.invalid();
                FileDagProgram projected = program.project(nodeId);
                Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
                Map<String, DagSource> dagSources = parseDagSources(plan, projected, capability, declaredConns,
                        outputFields, null, null, budgets, routeOutbound, inputs);
                sinks.put(nodeId, new Sink(nodeId, entryKind, sinkCfg,
                        RecordSnapshotSupport.schema(outputFields), budgets, projected, inputs, dagSources));
                continue;
            }
            if (routeOutbound && "FILE_SINK".equals(entryKind)) {
                WorkerJson.fields(entry, "nodeId", "kind", "format", "storageIdentity", "targetKey",
                        "outputFields", "mappings", "budgets");
                String nodeId = SnapshotPlan.nodeId(entry, "nodeId");
                if (previous.compareTo(nodeId) >= 0) throw WorkerJson.invalid();
                previous = nodeId;
                JsonNode sinkNode = program.sinkNodes.get(nodeId);
                List<RecordSnapshotSupport.FieldSpec> outputFields = program.sinkOutputs.get(nodeId);
                if (sinkNode == null || outputFields == null || !"FILE_SINK".equals(sinkNode.get("kind").textValue())) {
                    throw WorkerJson.invalid();
                }
                if (!outputFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(entry, "outputFields", 1, 256)))) {
                    throw WorkerJson.invalid();
                }
                String formatName = WorkerJson.text(entry, "format", 16, false);
                FileOutputFormat outputFormat = FileOutputFormat.valueOf(formatName);
                String storageIdentity = WorkerJson.hex(entry, "storageIdentity");
                String targetKey = WorkerJson.hex(entry, "targetKey");
                JsonNode target = targets.get(index);
                if (!target.isTextual() || !targetKey.equals(target.textValue())) throw WorkerJson.invalid();
                JsonNode budgetsNode = WorkerJson.object(entry, "budgets");
                if (budgetsNode.has("tableCreation")) throw WorkerJson.invalid();
                long maxRows = WorkerJson.integer(budgetsNode, "maxRows", 1, 100_000);
                int timeoutSeconds = (int) WorkerJson.integer(budgetsNode, "timeoutSeconds", 1, 600);
                int maxValueBytes = (int) WorkerJson.integer(budgetsNode, "maxValueBytes", 1024, 1_048_576);
                long maxBytes = WorkerJson.integer(budgetsNode, "maxBytes", 8L * 1024 * 1024, 64L * 1024 * 1024);
                JdbcBudgets budgets = new JdbcBudgets(200, maxRows, timeoutSeconds, maxValueBytes, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
                FileDagProgram projected = program.project(nodeId);
                Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
                Map<String, DagSource> dagSources = parseDagSources(plan, projected, capability, declaredConns,
                        outputFields, null, null, budgets, true, inputs);
                FileArtifactExecutor.OutputSpec spec = new FileArtifactExecutor.OutputSpec(
                        RecordSnapshotSupport.schema(outputFields), outputFields, maxRows, timeoutSeconds,
                        maxValueBytes, maxBytes, nodeId, storageIdentity, outputFormat);
                sinks.put(nodeId, new Sink(nodeId, spec, budgets, projected, inputs, dagSources));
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
            if (sinkNode == null || outputFields == null || !"JDBC_SINK".equals(entryKind)
                    || !entryKind.equals(sinkNode.get("kind").textValue())) throw WorkerJson.invalid();
            if (!outputFields.equals(RecordSnapshotSupport.fields(WorkerJson.array(entry, "outputFields", 1, 256)))) {
                throw WorkerJson.invalid();
            }
            SnapshotPlan.FrozenTable table = FileSnapshotPlan.sinkEntry(entry, sinkNode);
            String expectedHash = declaredConns.get(table.connectionId);
            if (expectedHash == null || !table.configurationHash.equals(expectedHash)) {
                throw WorkerJson.invalid();
            }
            JsonNode config = WorkerJson.object(sinkNode, "config");
            JsonNode budget = WorkerJson.object(entry, "budgets");
            if (!WorkerJson.bindsConnection(config, table.connectionId)) throw WorkerJson.invalid();
            JsonNode expected = routeOutbound ? jdbcSinkDefaults(config) : config;
            if (!expected.equals(budget)) throw WorkerJson.invalid();
            JsonNode target = targets.get(index);
            if (!target.isTextual() || !table.tableIdentity.equals(target.textValue())) throw WorkerJson.invalid();
            List<JdbcBatchPlan.Mapping> mappings = RecordSnapshotSupport.mappings(outputFields, table,
                    WorkerJson.array(entry, "mappings", 1, 256));
            JdbcBudgets budgets = RecordSnapshotSupport.budgets(budget, table, config, mappings);
            FileDagProgram projected = program.project(nodeId);
            Map<String, FileSnapshotPlan> inputs = new TreeMap<>();
            Map<String, DagSource> dagSources = parseDagSources(plan, projected, capability, declaredConns,
                    outputFields, table, mappings, budgets, routeOutbound, inputs);
            sinks.put(nodeId, new Sink(nodeId, table, new RecordJdbcPlan(RecordSnapshotSupport.schema(outputFields),
                    table.jdbc, mappings, budgets), projected, inputs, dagSources));
        }
        if (!sinks.keySet().equals(program.sinkNodes.keySet())) throw WorkerJson.invalid();
        FileDagSnapshotPlan result = new FileDagSnapshotPlan(program, null, null, Collections.emptyMap(), sinks);
        if (routeOutbound) {
            // Check the entire graph, even when a source and a conflicting sink belong to different tours.
            // Physical identities include the database namespace; names and connection ids alone do not.
            Set<String> written = new HashSet<>();
            for (Sink sink : sinks.values()) {
                if (sink.table != null && !written.add(sink.table.tableIdentity)) throw WorkerJson.invalid();
            }
            for (DagSource source : result.allSources.values()) {
                if (source.jdbcTable != null && written.contains(source.jdbcTable.tableIdentity)) throw WorkerJson.invalid();
            }
        }
        return result;
    }

    // A v7 definition can omit defaults that the backend freezes into plan.sinks[].config.
    private static JdbcBudgets outboundBudgets(String kind, JsonNode config) throws IOException {
        boolean http = "HTTP_SINK".equals(kind);
        int batchSize = (int) SnapshotPlan.optionalInteger(config, "batchSize", http ? 50 : 100, 1, 500);
        long maxRows = SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, JdbcBudgets.LEGACY_MAX_ROWS);
        int timeout = (int) SnapshotPlan.optionalInteger(config, "timeoutSeconds", http ? 30 : 60, 1, 300);
        int maxValueBytes = (int) SnapshotPlan.optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576);
        return new JdbcBudgets(batchSize, maxRows, timeout, maxValueBytes, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
    }

    // v7 preserves the draft in definition but freezes EtlChainContract.sinkDefaults in budgets.
    // Only absent keys may be filled: explicit nulls and contradictory values must still fail.
    private static ObjectNode jdbcSinkDefaults(JsonNode draft) {
        ObjectNode config = draft.deepCopy();
        if (!config.has("batchSize")) config.put("batchSize", 200);
        if (!config.has("maxRows")) config.put("maxRows", 10_000);
        if (!config.has("timeoutSeconds")) config.put("timeoutSeconds", 300);
        if (!config.has("maxValueBytes")) config.put("maxValueBytes", 65_536);
        if (!config.has("writeMode")) config.put("writeMode", "INSERT");
        return config;
    }

    private static Map<String, DagSource> parseDagSources(JsonNode plan,
                                                          FileDagProgram projected,
                                                          String capability,
                                                          Map<Long, String> declaredConns,
                                                          List<RecordSnapshotSupport.FieldSpec> outputFields,
                                                          SnapshotPlan.FrozenTable sinkTable,
                                                          List<JdbcBatchPlan.Mapping> mappings,
                                                          JdbcBudgets budgets,
                                                          boolean routeOutbound,
                                                          Map<String, FileSnapshotPlan> fileInputsOut) throws IOException {
        Map<String, DagSource> dagSources = new TreeMap<>();
        String previousSource = "";
        int minSources = routeOutbound ? 1 : projected.sources.size();
        for (JsonNode source : WorkerJson.array(plan, "sources", minSources, 8)) {
            String id = SnapshotPlan.nodeId(source, "nodeId");
            JsonNode node = projected.sources.get(id);
            if (node == null) {
                if (routeOutbound) continue;
                throw WorkerJson.invalid();
            }
            if (previousSource.compareTo(id) >= 0) throw WorkerJson.invalid();
            String srcKind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(srcKind)) {
                FileSnapshotPlan fp = sinkTable != null
                        ? FileSnapshotPlan.input(source, node, outputFields, sinkTable, mappings, budgets)
                        : FileSnapshotPlan.outboundInput(source, node, outputFields, budgets);
                fileInputsOut.put(id, fp);
                dagSources.put(id, DagSource.file(id, fp));
            } else if (routeOutbound && "HTTP_SOURCE".equals(srcKind)) {
                HttpSourcePlan hp = HttpSourcePlan.parse(source, node, capability);
                dagSources.put(id, DagSource.http(id, hp));
            } else if (routeOutbound && "JDBC_SOURCE".equals(srcKind)) {
                SnapshotPlan.FrozenTable jt = SnapshotPlan.table(source, true);
                String expectedHash = declaredConns.get(jt.connectionId);
                if (expectedHash == null || !jt.configurationHash.equals(expectedHash)) {
                    throw WorkerJson.invalid();
                }
                if (!WorkerJson.bindsConnection(WorkerJson.object(node, "config"), jt.connectionId)) {
                    throw WorkerJson.invalid();
                }
                JdbcPredicate predicate = JdbcPredicate.parse(jt.whereCondition, jt.jdbc.recordSchema());
                List<RecordSnapshotSupport.FieldSpec> fields = RecordSnapshotSupport.fields(JdbcChainSnapshotPlan.fields(jt));
                dagSources.put(id, DagSource.jdbc(id, jt, predicate, fields));
            } else {
                throw WorkerJson.invalid();
            }
            previousSource = id;
        }
        if (!dagSources.keySet().equals(projected.sources.keySet())) throw WorkerJson.invalid();
        return dagSources;
    }

    boolean multiSink() { return !sinks.isEmpty(); }

    ReplaySources replaySources(Map<String, String> roots, Map<String, HttpEndpointPolicy> httpPolicies,
                                MultiSinkExecutor.Connections connections, Map<String, String> secrets,
                                ExecutionHooks hooks, long started, NodeMetrics metrics) {
        return new ReplaySources((ds, budget) -> Sink.openDagSource(ds, roots, httpPolicies, connections,
                secrets, budget, hooks, started), hooks, started, metrics);
    }

    /** One run owns one cache. Exclusive sources (including all single-sink inputs) still stream. */
    final class ReplaySources implements MultiSinkExecutor.Sources, AutoCloseable {
        // Logical bytes alone do not bound wide rows of nulls/empty strings. Also cap the number
        // of retained field slots at one 8 MiB batch of 64-bit references, not an estimated heap size.
        private static final long MAX_CELLS = JdbcBudgets.DEFAULT_BATCH_BYTES / Long.BYTES;
        private final SourceOpener opener;
        private final ExecutionHooks hooks;
        private final long started;
        private final NodeMetrics metrics;
        private final Map<String, List<TypedRecord>> cache = new LinkedHashMap<>();
        private long rows, bytes, cells;
        private boolean attempted, ready;

        ReplaySources(SourceOpener opener, ExecutionHooks hooks, long started, NodeMetrics metrics) {
            this.opener = opener;
            this.hooks = hooks;
            this.started = started;
            this.metrics = metrics;
        }

        @Override public void prepare() throws Exception {
            if (attempted) throw new IllegalStateException("DAG_SOURCE_STATE");
            attempted = true;
            long maxRows = sinks.values().stream().mapToLong(s -> s.budgets().maxRows()).max().orElseThrow();
            long maxBytes = sinks.values().stream().mapToLong(s -> s.budgets().maxBatchBytes()).min().orElseThrow();
            try {
                for (DagSource ds : allSources.values()) {
                    List<Sink> consumers = sinks.values().stream().filter(s -> s.dagSources.containsKey(ds.nodeId)).toList();
                    // A frozen file is its own replay store: open() streams it again per tour,
                    // rechecking size, digest and asset identity. Batch bytes are not a file limit.
                    if (consumers.size() < 2 || "FILE_SOURCE".equals(ds.kind)) continue;
                    // Count this source once globally and against the remaining raw rows of each
                    // consuming tour. A zero remaining budget still permits a genuinely empty source.
                    long available = Math.min(maxRows - rows,
                            consumers.stream().mapToLong(this::remainingRows).min().orElseThrow());
                    int maxValue = consumers.stream().mapToInt(s -> s.budgets().maxValueBytes()).min().orElseThrow();
                    int timeout = consumers.stream().mapToInt(s -> s.budgets().timeoutSeconds()).min().orElseThrow();
                    JdbcBudgets first = consumers.getFirst().budgets();
                    JdbcBudgets budget = new JdbcBudgets(first.batchSize(), maxRows, timeout, maxValue,
                            maxBytes, first.fetchSize());
                    FileDagProgram.Node node = program.nodes.get(ds.nodeId);
                    List<TypedRecord> captured = new ArrayList<>();
                    cache.put(ds.nodeId, captured);
                    hooks.checkMayWrite();
                    try (RecordSource input = ChainRecordSource.route(opener.open(ds, budget),
                            (row, output) -> output.accept(row), hooks, started, budget.timeoutSeconds())) {
                        input.read(row -> {
                            if (captured.size() >= available) {
                                throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
                            }
                            long size = TransformChain.check(node.schema(), node.fields(), row, maxValue);
                            if (size > maxBytes - bytes || row.size() > MAX_CELLS - cells) {
                                throw new RecordSource.LimitExceeded(FailureCode.BATCH_LIMIT_EXCEEDED);
                            }
                            captured.add(row);
                            rows++;
                            bytes += size;
                            cells += row.size();
                        });
                    }
                    hooks.checkMayWrite();
                }
                ready = true;
            } finally {
                if (!ready) close();
            }
        }

        private long remainingRows(Sink sink) {
            long remaining = sink.budgets().maxRows();
            for (String id : sink.dagSources.keySet()) remaining -= cache.getOrDefault(id, List.of()).size();
            return remaining;
        }

        @Override public RecordSource open(Sink sink) {
            if (!ready) throw new IllegalStateException("DAG_SOURCE_STATE");
            Map<String, RecordSource> sources = new LinkedHashMap<>();
            for (DagSource ds : sink.dagSources.values()) {
                List<TypedRecord> cached = cache.get(ds.nodeId);
                sources.put(ds.nodeId, cached == null ? opener.open(ds, sink.budgets()) : new RecordSource() {
                    @Override public void read(RowConsumer consumer) throws Exception {
                        for (TypedRecord row : cached) consumer.accept(row);
                    }
                    @Override public void close() { /* The run owns this list across tours. */ }
                });
            }
            return new FileDagRecordSource(sink.program, sources, sink.budgets(), hooks, started, metrics);
        }

        long cachedRows() { return cache.values().stream().mapToLong(List::size).sum(); }

        @Override public void close() {
            attempted = true;
            ready = false;
            cache.values().forEach(List::clear);
            cache.clear();
            rows = bytes = cells = 0;
        }
    }

    Map<String, String> roots(JsonNode files) throws IOException {
        Map<String, FileSnapshotPlan> union = new TreeMap<>(inputs);
        for (Sink sink : sinks.values()) for (Map.Entry<String, FileSnapshotPlan> input : sink.inputs.entrySet()) {
            union.putIfAbsent(input.getKey(), input.getValue());
        }
        if (union.isEmpty()) {
            if (files == null || files.isNull() || (files.isArray() && files.isEmpty())) return Map.of();
            throw WorkerJson.invalid();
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

    Map<String, HttpEndpointPolicy> httpPolicies(JsonNode httpSources) throws IOException {
        Map<String, HttpSourcePlan> required = new TreeMap<>();
        for (DagSource ds : allSources.values()) {
            if (ds.httpPlan != null) required.put(ds.nodeId, ds.httpPlan);
        }
        if (required.isEmpty()) {
            if (httpSources == null || httpSources.isNull() || (httpSources.isArray() && httpSources.isEmpty())) return Map.of();
            throw WorkerJson.invalid();
        }
        if (httpSources == null || !httpSources.isArray() || httpSources.size() != required.size()) throw WorkerJson.invalid();
        Map<String, HttpEndpointPolicy> result = new LinkedHashMap<>();
        String previous = "";
        for (JsonNode entry : httpSources) {
            WorkerJson.fields(entry, "nodeId", "http");
            String id = SnapshotPlan.nodeId(entry, "nodeId");
            HttpSourcePlan plan = required.get(id);
            if (plan == null || previous.compareTo(id) >= 0) throw WorkerJson.invalid();
            result.put(id, plan.policy(WorkerJson.object(entry, "http")));
            previous = id;
        }
        if (!result.keySet().equals(required.keySet())) throw WorkerJson.invalid();
        return Map.copyOf(result);
    }

    Map<String, OutputTarget> outputTargets(JsonNode outputs, String runId, long generation, String snapshotHash) throws IOException {
        Map<String, Sink> required = new TreeMap<>();
        for (Sink sink : sinks.values()) {
            if (sink.isFileSink()) required.put(sink.nodeId, sink);
        }
        if (required.isEmpty()) {
            if (outputs == null || outputs.isNull() || (outputs.isArray() && outputs.isEmpty())) return Map.of();
            throw WorkerJson.invalid();
        }
        if (outputs == null || !outputs.isArray() || outputs.size() != required.size()) throw WorkerJson.invalid();
        Map<String, OutputTarget> result = new LinkedHashMap<>();
        String previous = "";
        for (JsonNode entry : outputs) {
            WorkerJson.fields(entry, "nodeId", "output");
            String id = SnapshotPlan.nodeId(entry, "nodeId");
            Sink sink = required.get(id);
            if (sink == null || previous.compareTo(id) >= 0) throw WorkerJson.invalid();
            JsonNode outObj = WorkerJson.object(entry, "output");
            String root = FileOutputSnapshotPlan.outputRoot(outObj, runId, generation, snapshotHash,
                    id, sink.fileOutputSpec.outputStorageIdentity());
            String artifactId = WorkerJson.text(outObj, "artifactId", 64, false);
            result.put(id, new OutputTarget(root, artifactId));
            previous = id;
        }
        if (!result.keySet().equals(required.keySet())) throw WorkerJson.invalid();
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
