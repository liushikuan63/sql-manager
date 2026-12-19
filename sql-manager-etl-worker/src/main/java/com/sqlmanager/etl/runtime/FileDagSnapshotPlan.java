package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

        RecordSource source(Map<String, String> roots, ExecutionHooks hooks, long started, NodeMetrics metrics) {
            return source(roots, Map.of(), null, Map.of(), null, hooks, started, metrics);
        }

        RecordSource source(Map<String, String> roots,
                            Map<String, HttpEndpointPolicy> httpPolicies,
                            MultiSinkExecutor.Connections connections,
                            Map<String, String> secrets,
                            Map<String, List<TypedRecord>> sourceCache,
                            ExecutionHooks hooks, long started, NodeMetrics metrics) {
            return source(roots, httpPolicies, connections, secrets, sourceCache, -1L, hooks, started, metrics);
        }

        RecordSource source(Map<String, String> roots,
                            Map<String, HttpEndpointPolicy> httpPolicies,
                            MultiSinkExecutor.Connections connections,
                            Map<String, String> secrets,
                            Map<String, List<TypedRecord>> sourceCache,
                            long maxCacheRowsOverride,
                            ExecutionHooks hooks, long started, NodeMetrics metrics) {
            JdbcBudgets budgets = (isOutbound() || isFileSink()) ? outboundBudgets : records.budgets();
            Map<String, RecordSource> sources = new LinkedHashMap<>();
            for (Map.Entry<String, DagSource> entry : dagSources.entrySet()) {
                String srcId = entry.getKey();
                DagSource ds = entry.getValue();
                if (sourceCache != null && sourceCache.containsKey(srcId)) {
                    List<TypedRecord> cached = sourceCache.get(srcId);
                    sources.put(srcId, new RecordSource() {
                        @Override public void read(RowConsumer consumer) throws Exception {
                            for (TypedRecord row : cached) consumer.accept(row);
                        }
                        @Override public void close() { /* Replay buffer owned by MultiSinkExecutor. */ }
                    });
                    continue;
                }
                long effectiveMaxRows = maxCacheRowsOverride > budgets.maxRows() ? maxCacheRowsOverride : budgets.maxRows();
                JdbcBudgets readBudgets = effectiveMaxRows == budgets.maxRows() ? budgets
                        : new JdbcBudgets(budgets.batchSize(), effectiveMaxRows, budgets.timeoutSeconds(),
                                budgets.maxValueBytes(), budgets.maxBatchBytes(), budgets.fetchSize());
                RecordSource opened = openDagSource(ds, roots, httpPolicies, connections, secrets, readBudgets, hooks, started);
                if (sourceCache != null) {
                    RecordSource delegate = opened;
                    long maxCachedRows = effectiveMaxRows;
                    opened = new RecordSource() {
                        @Override public void read(RowConsumer consumer) throws Exception {
                            List<TypedRecord> captured = new ArrayList<>();
                            delegate.read(row -> {
                                if (captured.size() < maxCachedRows) captured.add(row);
                                consumer.accept(row);
                            });
                            sourceCache.put(srcId, List.copyOf(captured));
                        }
                        @Override public void close() throws Exception { delegate.close(); }
                    };
                }
                sources.put(srcId, opened);
            }
            return new FileDagRecordSource(program, sources, budgets, hooks, started, metrics);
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
                int batchSize = (int) SnapshotPlan.optionalInteger(sinkCfg, "batchSize", 100, 1, 500);
                int timeoutSeconds = (int) SnapshotPlan.optionalInteger(sinkCfg, "timeoutSeconds", 30, 1, 300);
                JdbcBudgets budgets = new JdbcBudgets(batchSize, 100_000L, timeoutSeconds, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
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
            Map<String, DagSource> dagSources = parseDagSources(plan, projected, capability, declaredConns,
                    outputFields, table, mappings, budgets, routeOutbound, inputs);
            sinks.put(nodeId, new Sink(nodeId, table, new RecordJdbcPlan(RecordSnapshotSupport.schema(outputFields),
                    table.jdbc, mappings, budgets), projected, inputs, dagSources));
        }
        if (!sinks.keySet().equals(program.sinkNodes.keySet())) throw WorkerJson.invalid();
        return new FileDagSnapshotPlan(program, null, null, Collections.emptyMap(), sinks);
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

    long maxSinkRows() {
        long max = 0L;
        for (Sink sink : sinks.values()) {
            JdbcBudgets b = (sink.isOutbound() || sink.isFileSink()) ? sink.outboundBudgets : sink.records.budgets();
            if (b != null && b.maxRows() > max) max = b.maxRows();
        }
        return max;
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
