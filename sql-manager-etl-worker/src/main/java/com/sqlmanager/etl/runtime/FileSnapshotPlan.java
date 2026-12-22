package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class FileSnapshotPlan {
    final String nodeId;
    final String assetId;
    final long sizeBytes;
    final String sha256;
    final String storageIdentity;
    final FileRecordSource.Format format;
    final RecordSchema schema;
    final SnapshotPlan.FrozenTable sink;
    final RecordJdbcPlan records;
    final Map<Long, String> connectionHashes;
    private final JdbcBudgets budgets;
    private final List<FieldSpec> sourceFields;
    private final TransformChain transform;

    private FileSnapshotPlan(JsonNode source, List<FieldSpec> sourceFields, List<FieldSpec> outputFields,
                             SnapshotPlan.FrozenTable sink, List<JdbcBatchPlan.Mapping> mappings,
                             JdbcBudgets budgets, TransformChain transform) throws IOException {
        this.nodeId = SnapshotPlan.nodeId(source, "nodeId");
        this.assetId = assetId(source);
        this.sizeBytes = WorkerJson.integer(source, "sizeBytes", 1, RecordFileLimits.MAX_BYTES);
        this.sha256 = lowerHash(source, "sha256");
        this.storageIdentity = lowerHash(source, "storageIdentity");
        this.format = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        this.sourceFields = List.copyOf(sourceFields);
        this.schema = RecordSnapshotSupport.schema(sourceFields);
        this.sink = sink;
        this.budgets = budgets;
        this.records = sink == null ? null : new RecordJdbcPlan(RecordSnapshotSupport.schema(outputFields), sink.jdbc, mappings, budgets);
        this.connectionHashes = sink == null ? Map.of() : Map.of(sink.connectionId, sink.configurationHash);
        this.transform = transform;
    }

    static boolean supports(String capability) {
        return "file-jdbc-v1".equals(capability) || ChainSnapshotSupport.fileChain(capability);
    }

    static FileSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            if (ChainSnapshotSupport.fileChain(capability)) return parseChain(snapshot, null);
            return parseFile(snapshot);
        } catch (IllegalArgumentException | ArithmeticException | NullPointerException failure) {
            throw WorkerJson.invalid();
        }
    }

    private static FileSnapshotPlan parseFile(JsonNode snapshot) throws IOException {
        WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        if (WorkerJson.integer(snapshot, "protocolVersion", 1, Long.MAX_VALUE) != 1
                || !"file-jdbc-v1".equals(WorkerJson.text(snapshot, "capabilityVersion", 64, false))) throw WorkerJson.invalid();
        Map<String, JsonNode> nodes = definition(WorkerJson.object(snapshot, "definition"));
        JsonNode plan = WorkerJson.object(snapshot, "plan");
        WorkerJson.fields(plan, "source", "sink", "mappings", "budgets");
        JsonNode source = WorkerJson.object(plan, "source");
        WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        JsonNode fileNode = nodes.get("FILE_SOURCE");
        JsonNode config = WorkerJson.object(fileNode, "config");
        if (!SnapshotPlan.nodeId(source, "nodeId").equals(WorkerJson.text(fileNode, "id", 128, false))
                || !assetId(source).equals(assetId(config))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                || !source.get("fields").equals(config.get("fields"))) throw WorkerJson.invalid();
        List<FieldSpec> fields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        JsonNode sinkNode = nodes.get("JDBC_SINK");
        SnapshotPlan.FrozenTable sink = sink(plan, sinkNode);
        ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
        if (!mappings.equals(nodes.get("MAP").get("config").get("mappings"))) throw WorkerJson.invalid();
        return finish(snapshot, source, fields, fields, sink, mappings, WorkerJson.object(plan, "budgets"),
                WorkerJson.object(sinkNode, "config"), null, null);
    }

    static FileSnapshotPlan parseChain(JsonNode snapshot, RejectFileOutputSnapshotPlan.AcceptedRows accepted) throws IOException {
        ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(snapshot, "FILE_SOURCE");
        JsonNode fileNode = graph.source();
        JsonNode sinkNode = graph.sink();
        JsonNode plan = WorkerJson.object(snapshot, "plan");
        JsonNode source = WorkerJson.object(plan, "source");
        WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        JsonNode fileConfig = WorkerJson.object(fileNode, "config");
        if (!SnapshotPlan.nodeId(source, "nodeId").equals(WorkerJson.text(fileNode, "id", 128, false))
                || !assetId(source).equals(assetId(fileConfig))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(fileConfig, "format", 32, false))
                || !source.get("fields").equals(fileConfig.get("fields"))) throw WorkerJson.invalid();
        List<FieldSpec> sourceFields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        SnapshotPlan.FrozenTable sink = sink(plan, sinkNode);
        JsonNode sinkConfig = WorkerJson.object(sinkNode, "config");
        TransformChain transform = ChainSnapshotSupport.transform(graph, plan, WorkerJson.array(source, "fields", 1, 256));
        ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
        return finish(snapshot, source, sourceFields, transform.outputSpecs(), sink, mappings,
                WorkerJson.object(plan, "budgets"), sinkConfig, transform, accepted);
    }

    private static FileSnapshotPlan finish(JsonNode snapshot, JsonNode source, List<FieldSpec> sourceFields,
                                           List<FieldSpec> outputFields, SnapshotPlan.FrozenTable sink,
                                           ArrayNode mappings, JsonNode budget, JsonNode sinkConfig,
                                           TransformChain transform, RejectFileOutputSnapshotPlan.AcceptedRows accepted) throws IOException {
        List<JdbcBatchPlan.Mapping> converted = RecordSnapshotSupport.mappings(outputFields, sink, mappings, accepted);
        JdbcBudgets budgets = RecordSnapshotSupport.budgets(budget, sink, sinkConfig, converted);
        JsonNode connection = WorkerJson.array(snapshot, "connections", 1, 1).get(0);
        WorkerJson.fields(connection, "id", "configurationHash", "credentialRef");
        if (WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE) != sink.connectionId
                || !WorkerJson.hex(connection, "configurationHash").equals(sink.configurationHash)
                || !WorkerJson.text(connection, "credentialRef", 64, false).equals("datasource:" + sink.connectionId)) throw WorkerJson.invalid();
        JsonNode target = WorkerJson.array(snapshot, "targetKeys", 1, 1).get(0);
        if (!target.isTextual() || !target.textValue().equals(sink.tableIdentity)) throw WorkerJson.invalid();
        return new FileSnapshotPlan(source, sourceFields, outputFields, sink, converted, budgets, transform);
    }

    static FileSnapshotPlan input(JsonNode source, JsonNode node, List<FieldSpec> outputFields,
                                  SnapshotPlan.FrozenTable sink, List<JdbcBatchPlan.Mapping> mappings,
                                  JdbcBudgets budgets) throws IOException {
        if (source.has("kind")) {
            if (!"FILE_SOURCE".equals(WorkerJson.text(source, "kind", 32, false))) throw WorkerJson.invalid();
            WorkerJson.fields(source, "kind", "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        } else {
            WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        }
        JsonNode config = WorkerJson.object(node, "config");
        if (!SnapshotPlan.nodeId(source, "nodeId").equals(SnapshotPlan.nodeId(node, "id"))
                || !assetId(source).equals(assetId(config))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                || !source.get("fields").equals(config.get("fields"))) throw WorkerJson.invalid();
        List<FieldSpec> fields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        return new FileSnapshotPlan(source, fields, outputFields, sink, mappings, budgets, null);
    }

    /** P3: file input bound to an outbound sink (no JDBC FrozenTable). */
    static FileSnapshotPlan outboundInput(JsonNode source, JsonNode node, List<FieldSpec> outputFields,
                                          JdbcBudgets budgets) throws IOException {
        if (source.has("kind")) {
            if (!"FILE_SOURCE".equals(WorkerJson.text(source, "kind", 32, false))) throw WorkerJson.invalid();
            WorkerJson.fields(source, "kind", "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        } else {
            WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        }
        JsonNode config = WorkerJson.object(node, "config");
        if (!SnapshotPlan.nodeId(source, "nodeId").equals(SnapshotPlan.nodeId(node, "id"))
                || !assetId(source).equals(assetId(config))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                || !source.get("fields").equals(config.get("fields"))) throw WorkerJson.invalid();
        List<FieldSpec> fields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        return new FileSnapshotPlan(source, fields, outputFields, null, null, budgets, null);
    }

    static SnapshotPlan.FrozenTable sink(JsonNode plan, JsonNode sinkNode) throws IOException {
        SnapshotPlan.FrozenTable sink = SnapshotPlan.table(WorkerJson.object(plan, "sink"), false);
        JsonNode sinkConfig = WorkerJson.object(sinkNode, "config");
        String configuredSchema = WorkerJson.identifier(sinkConfig, "schema", true);
        if (!sink.nodeId.equals(WorkerJson.text(sinkNode, "id", 128, false))
                || !WorkerJson.bindsConnection(sinkConfig, sink.connectionId)
                || !sink.jdbc.table().equals(WorkerJson.identifier(sinkConfig, "table", false))
                || (!configuredSchema.isEmpty() && !sink.jdbc.schema().equals(configuredSchema))) throw WorkerJson.invalid();
        return sink;
    }

    /**
     * EXP-11D: a v6 sink entry adds outputFields, mappings and budgets to the fourteen frozen table
     * keys; the table itself is still validated by the same single-sink rules.
     */
    static SnapshotPlan.FrozenTable sinkEntry(JsonNode entry, JsonNode sinkNode) throws IOException {
        ObjectNode table = WorkerJson.JSON.createObjectNode();
        for (String key : new String[]{"nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                "columns", "primaryKeys"}) {
            JsonNode value = entry.get(key);
            if (value == null) throw WorkerJson.invalid();
            table.set(key, value);
        }
        SnapshotPlan.FrozenTable sink = SnapshotPlan.table(table, false);
        JsonNode sinkConfig = WorkerJson.object(sinkNode, "config");
        String configuredSchema = WorkerJson.identifier(sinkConfig, "schema", true);
        if (!sink.nodeId.equals(WorkerJson.text(sinkNode, "id", 128, false))
                || !sink.jdbc.table().equals(WorkerJson.identifier(sinkConfig, "table", false))
                || (!configuredSchema.isEmpty() && !sink.jdbc.schema().equals(configuredSchema))) throw WorkerJson.invalid();
        return sink;
    }

    String fileRoot(JsonNode file) throws IOException {
        WorkerJson.fields(file, "root", "assetId", "sizeBytes", "sha256", "storageIdentity");
        if (!assetId.equals(assetId(file)) || sizeBytes != WorkerJson.integer(file, "sizeBytes", 1, RecordFileLimits.MAX_BYTES)
                || !sha256.equals(lowerHash(file, "sha256")) || !storageIdentity.equals(lowerHash(file, "storageIdentity"))) throw WorkerJson.invalid();
        return WorkerJson.text(file, "root", 4096, false);
    }

    RecordSource source(String root, ExecutionHooks hooks, long startedNanos) {
        return source(root, hooks, startedNanos, null);
    }

    RecordSource source(String root, ExecutionHooks hooks, long startedNanos, NodeMetrics metrics) {
        return source(root, null, hooks, startedNanos, metrics);
    }

    RecordSource source(String root, JdbcBudgets overrideBudgets, ExecutionHooks hooks, long startedNanos, NodeMetrics metrics) {
        JdbcBudgets effective = overrideBudgets != null ? overrideBudgets
                : (this.budgets != null ? this.budgets : records.budgets());
        RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, effective.maxRows(),
                effective.maxValueBytes(), RecordFileLimits.MAX_RECORD_BYTES);
        FileRecordSource delegate = new FileRecordSource(root, assetId, sizeBytes, sha256, storageIdentity, schema, limits, format);
        RecordSource checkedSource = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                delegate.read(row -> {
                    RecordSnapshotSupport.checkRow(schema, sourceFields, row, "FILE_FIELD_LIMIT");
                    consumer.accept(row);
                });
            }
            @Override public void close() throws Exception { delegate.close(); }
        };
        RecordSource observed = ObservedRecordSource.wrap(checkedSource, metrics, nodeId, "FILE_SOURCE");
        if (transform == null) return observed;
        return new ChainRecordSource(observed, transform, hooks, startedNanos, effective.timeoutSeconds(), metrics);
    }

    private static Map<String, JsonNode> definition(JsonNode definition) throws IOException {
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        if (WorkerJson.integer(definition, "protocolVersion", 1, Long.MAX_VALUE) != 1) throw WorkerJson.invalid();
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, String> kinds = new HashMap<>();
        for (JsonNode node : WorkerJson.array(definition, "nodes", 3, 3)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            if (!Set.of("FILE_SOURCE", "MAP", "JDBC_SINK").contains(kind)
                    || nodes.put(kind, node) != null || kinds.put(id, kind) != null) throw WorkerJson.invalid();
            JsonNode config = WorkerJson.object(node, "config");
            switch (kind) {
                case "FILE_SOURCE" -> {
                    WorkerJson.fields(config, "assetId", "format", "fields");
                    assetId(config);
                    FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                    RecordSnapshotSupport.fields(WorkerJson.array(config, "fields", 1, 256));
                }
                case "MAP" -> {
                    WorkerJson.fields(config, "mappings");
                    for (JsonNode mapping : WorkerJson.array(config, "mappings", 1, 256)) {
                        WorkerJson.fields(mapping, "source", "target");
                        WorkerJson.identifier(mapping, "source", false);
                        WorkerJson.identifier(mapping, "target", false);
                    }
                }
                case "JDBC_SINK" -> {
                    JdbcSinkContract.configFields(config, false);
                    WorkerJson.bindingId(config);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    if (config.has("writeMode") && !"INSERT".equals(WorkerJson.text(config, "writeMode", 16, false))) throw WorkerJson.invalid();
                    SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, 100_000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576);
                }
                default -> throw WorkerJson.invalid();
            }
        }
        Set<String> ids = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (JsonNode edge : WorkerJson.array(definition, "edges", 2, 2)) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            if (!ids.add(SnapshotPlan.nodeId(edge, "id"))) throw WorkerJson.invalid();
            String from = kinds.get(SnapshotPlan.nodeId(edge, "source"));
            String to = kinds.get(SnapshotPlan.nodeId(edge, "target"));
            if (from == null || to == null || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))
                    || !"in".equals(WorkerJson.text(edge, "targetPort", 16, false))) throw WorkerJson.invalid();
            String path = from + ":" + to;
            if (!(path.equals("FILE_SOURCE:MAP") || path.equals("MAP:JDBC_SINK")) || !paths.add(path)) throw WorkerJson.invalid();
        }
        return nodes;
    }

    private static String assetId(JsonNode node) throws IOException {
        String id = WorkerJson.text(node, "assetId", 36, false);
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw WorkerJson.invalid();
        return id;
    }

    private static String lowerHash(JsonNode node, String field) throws IOException {
        String hash = WorkerJson.text(node, field, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw WorkerJson.invalid();
        return hash;
    }
}
