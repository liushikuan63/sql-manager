package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.DeleteMarkedSource;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcWatermark;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.IOException;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class JdbcChainSnapshotPlan {
    final SnapshotPlan.FrozenTable source;
    final FrozenQuery query;
    final SnapshotPlan.FrozenTable sink;
    final RecordJdbcPlan records;
    final Map<Long, String> connectionHashes;
    private final JdbcPredicate predicate;
    private JdbcWatermark watermark;
    private JdbcRecordSource lastSource;
    private final TransformChain transform;

    private JdbcChainSnapshotPlan(SnapshotPlan.FrozenTable source, SnapshotPlan.FrozenTable sink,
                                  RecordJdbcPlan records, Map<Long, String> connectionHashes,
                                  JdbcPredicate predicate, TransformChain transform, FrozenQuery query) {
        this.query = query;
        this.source = source;
        this.sink = sink;
        this.records = records;
        this.connectionHashes = Map.copyOf(connectionHashes);
        this.predicate = predicate;
        this.transform = transform;
    }

    static JdbcChainSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(snapshot, "JDBC_SOURCE");
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            boolean isQuery = ChainSnapshotSupport.queryChain(snapshot.path("capabilityVersion").asText());
            FrozenQuery query = isQuery ? FrozenQuery.parse(snapshot, graph.source()) : null;
            SnapshotPlan.FrozenTable source = isQuery ? null : SnapshotPlan.table(WorkerJson.object(plan, "source"), true);
            SnapshotPlan.FrozenTable sink = SnapshotPlan.table(WorkerJson.object(plan, "sink"), false);
            if (!isQuery) SnapshotPlan.checkNode(source, graph.source(), true);
            SnapshotPlan.checkNode(sink, graph.sink(), false);
            if (isQuery) query.checkSink(sink);
            else if (WorkerJson.sameHash(source.tableIdentity, sink.tableIdentity)
                    || source.connectionId == sink.connectionId && (source.jdbc.dialect() != sink.jdbc.dialect()
                    || !source.configurationHash.equals(sink.configurationHash)
                    || !source.serverIdentity.equals(sink.serverIdentity)
                    || !source.driverName.equals(sink.driverName) || !source.driverVersion.equals(sink.driverVersion)
                    || source.jdbc.dialect() == JdbcDialect.POSTGRESQL16 && !source.catalog.equals(sink.catalog))) throw WorkerJson.invalid();
            ArrayNode sourceFields = isQuery ? fields(query.columns, query.metadata, query.dialect) : fields(source);
            TransformChain transform = ChainSnapshotSupport.transform(graph, plan, sourceFields);
            List<JdbcBatchPlan.Mapping> mappings = RecordSnapshotSupport.mappings(transform.outputSpecs(), sink,
                    WorkerJson.array(plan, "mappings", 1, 256));
            RecordSnapshotSupport.Budgets snapshotBudgets = RecordSnapshotSupport.budgetsAndMode(
                    WorkerJson.object(plan, "budgets"), sink, graph.sink().get("config"), mappings);
            JdbcBudgets budgets = snapshotBudgets.budgets();
            RecordJdbcPlan.WriteMode writeMode = snapshotBudgets.writeMode();
            boolean upsertCapability = "jdbc-chain-v6-upsert-v1".equals(
                    QualityCapability.baseCapability(WorkerJson.text(snapshot, "capabilityVersion", 64, false)));
            if (writeMode != RecordJdbcPlan.WriteMode.INSERT && !upsertCapability) throw WorkerJson.invalid();
            if (isQuery) {
                if (writeMode != RecordJdbcPlan.WriteMode.INSERT) throw WorkerJson.invalid();
                query.checkBudget(budgets);
            } else if (writeMode == RecordJdbcPlan.WriteMode.DELETE_MARKED) {
                if (source.deleteFlagColumn == null || !source.jdbc.primaryKey().equals(sink.jdbc.primaryKey())) {
                    throw WorkerJson.invalid();
                }
                validateDeleteKeys(source.jdbc.primaryKey(), plan.get("steps"));
            } else if (source.deleteFlagColumn != null) {
                throw WorkerJson.invalid();
            }
            Map<Long, String> expected = new HashMap<>();
            if (isQuery) expected.put(query.connectionId, query.configurationHash);
            else expected.put(source.connectionId, source.configurationHash);
            expected.put(sink.connectionId, sink.configurationHash);
            Map<Long, String> actual = new HashMap<>();
            for (JsonNode ref : WorkerJson.array(snapshot, "connections", 1, 2)) {
                WorkerJson.fields(ref, "id", "configurationHash", "credentialRef");
                long id = WorkerJson.integer(ref, "id", 1, Long.MAX_VALUE);
                if (!WorkerJson.text(ref, "credentialRef", 64, false).equals("datasource:" + id)
                        || actual.put(id, WorkerJson.hex(ref, "configurationHash")) != null) throw WorkerJson.invalid();
            }
            if (!expected.equals(actual)) throw WorkerJson.invalid();
            JsonNode target = WorkerJson.array(snapshot, "targetKeys", 1, 1).get(0);
            if (!target.isTextual() || !sink.tableIdentity.equals(target.textValue())) throw WorkerJson.invalid();
            JdbcPredicate predicate = isQuery ? null : JdbcPredicate.parse(source.whereCondition, source.jdbc.recordSchema());
            return new JdbcChainSnapshotPlan(source, sink, new RecordJdbcPlan(RecordSnapshotSupport.schema(transform.outputSpecs()),
                    sink.jdbc, mappings, budgets, writeMode), actual, predicate, transform, query);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    // A frozen v6 snapshot can predate the compiler guard. Final identity mappings alone
    // cannot prove that a previous projection did not substitute a different row's key.
    private static void validateDeleteKeys(List<String> keys, JsonNode steps) throws IOException {
        for (JsonNode step : steps) {
            JsonNode config = step.get("config");
            switch (step.get("kind").textValue()) {
                case "FILTER" -> { }
                case "MAP" -> {
                    for (String key : keys) {
                        boolean preserved = false;
                        for (JsonNode mapping : config.get("mappings")) {
                            if (key.equals(mapping.path("target").textValue())) {
                                preserved = key.equals(mapping.path("source").textValue());
                                break;
                            }
                        }
                        if (!preserved) throw WorkerJson.invalid();
                    }
                }
                case "TYPE_CAST", "NULL_POLICY" -> {
                    for (JsonNode field : config.get("fields")) {
                        if (keys.contains(field.path("name").asText()) && !"FAIL".equals(field.path("action").asText())) {
                            throw WorkerJson.invalid();
                        }
                    }
                }
                default -> throw WorkerJson.invalid();
            }
        }
    }

    long sourceId() { return query == null ? source.connectionId : query.connectionId; }
    JdbcDialect sourceDialect() { return query == null ? source.jdbc.dialect() : query.dialect; }
    void verifySource(Connection connection) throws Exception {
        if (query == null) PhysicalConnectionVerifier.verify(connection, source);
        else PhysicalConnectionVerifier.verifyQuery(connection, query);
    }

    RecordSource executeSource(Connection connection, ExecutionHooks hooks, long startedNanos, NodeMetrics metrics,
                               ObjectNode values) throws IOException {
        if (query == null) return source(connection, hooks, startedNanos, metrics);
        RecordSource raw = query.open(connection, records.budgets(), hooks, values);
        RecordSource observed = ObservedRecordSource.wrap(raw, metrics, query.nodeId, "JDBC_SOURCE");
        return new ChainRecordSource(observed, transform, hooks, startedNanos, records.budgets().timeoutSeconds(), metrics);
    }

    RecordSource source(Connection connection, ExecutionHooks hooks, long startedNanos) {
        return source(connection, hooks, startedNanos, null);
    }

    RecordSource source(Connection connection, ExecutionHooks hooks, long startedNanos, NodeMetrics metrics) {
        // The frozen columns drive capture even on the first run, before START has a lower bound.
        JdbcPredicate effective = watermark == null ? predicate
                : predicate.withTupleGreater(watermark.columns(), watermark.typeTags(), watermark.values());
        JdbcRecordSource raw = new JdbcRecordSource(connection, source.jdbc, effective, records.budgets(), hooks, false,
                source.watermarkMode == null ? null : source.watermarkColumns);
        this.lastSource = raw;
        RecordSource delegate = ObservedRecordSource.wrap(raw, metrics, source.nodeId, "JDBC_SOURCE");
        if (records.writeMode() == RecordJdbcPlan.WriteMode.DELETE_MARKED) {
            int index = source.jdbc.recordSchema().indexOf(source.deleteFlagColumn);
            if (index < 0) throw new IllegalStateException("INVALID_PLAN");
            boolean[] flag = new boolean[1];
            RecordSource flagged = new FlagSource(delegate, index, flag);
            return new MarkedSource(new ChainRecordSource(flagged, transform, hooks, startedNanos,
                    records.budgets().timeoutSeconds(), metrics), flag);
        }
        return new ChainRecordSource(delegate, transform, hooks, startedNanos, records.budgets().timeoutSeconds(), metrics);
    }

    /** Reads the frozen delete flag from the input row before the transform chain can drop it. */
    private static final class FlagSource implements RecordSource {
        private final RecordSource delegate;
        private final int index;
        private final boolean[] flag;

        FlagSource(RecordSource delegate, int index, boolean[] flag) {
            this.delegate = delegate;
            this.index = index;
            this.flag = flag;
        }

        @Override public void read(RowConsumer consumer) throws Exception {
            delegate.read(row -> {
                Object value = row.get(index);
                if (!(value instanceof Boolean)) throw new IllegalArgumentException("INVALID_VALUE");
                flag[0] = ((Boolean) value).booleanValue();
                consumer.accept(row);
            });
        }

        @Override public void close() throws Exception { delegate.close(); }
    }

    private static final class MarkedSource implements DeleteMarkedSource {
        private final RecordSource delegate;
        private final boolean[] flag;

        MarkedSource(RecordSource delegate, boolean[] flag) {
            this.delegate = delegate;
            this.flag = flag;
        }

        @Override public void read(RowConsumer consumer) throws Exception { delegate.read(consumer); }
        @Override public void close() throws Exception { delegate.close(); }
        @Override public boolean markedForDelete() { return flag[0]; }
    }

    void watermark(JdbcWatermark value) { this.watermark = value; }
    JdbcWatermark watermark() { return watermark; }
    JdbcWatermark resultWatermark() { return lastSource == null ? null : lastSource.resultWatermark(); }

    static ArrayNode fields(SnapshotPlan.FrozenTable table) throws IOException {
        return fields(table.jdbc.columns(), table.columns, table.jdbc.dialect());
    }

    private static ArrayNode fields(List<com.sqlmanager.etl.connector.jdbc.JdbcColumn> columns,
                                    Map<String, JsonNode> byName, JdbcDialect dialect) throws IOException {
        if (byName.size() > 256) throw WorkerJson.invalid();
        ArrayNode result = WorkerJson.JSON.createArrayNode();
        for (com.sqlmanager.etl.connector.jdbc.JdbcColumn column : columns) {
            JsonNode metadata = byName.get(column.name());
            if (column.field() == null || !SnapshotPlan.supported(metadata, dialect)
                    || WorkerJson.bool(metadata, "unsigned")) throw WorkerJson.invalid();
            ObjectNode field = result.addObject().put("name", column.name()).put("type", column.field().type().name())
                    .put("nullable", column.nullable());
            switch (column.field().type()) {
                case DECIMAL -> field.put("precision", column.precision()).put("scale", column.scale());
                case STRING, BINARY -> field.put("maxLength", Math.min(1_048_576, (int) WorkerJson.integer(metadata, "precision", 1, Integer.MAX_VALUE)));
                case TIME, LOCAL_DATETIME, INSTANT -> field.put("fractionalSecondPrecision", SnapshotPlan.fractionalSecondPrecision(metadata, dialect));
                default -> { }
            }
        }
        RecordSnapshotSupport.fields(result);
        return result;
    }
}
