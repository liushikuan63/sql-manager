package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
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

final class HttpSnapshotPlan {
    final String url;
    final String origin;
    final String policyId;
    final String policyHash;
    final long maxBytes;
    final int maxPages;
    final FileRecordSource.Format format;
    final RecordSchema schema;
    final SnapshotPlan.FrozenTable sink;
    final RecordJdbcPlan records;
    final Map<Long, String> connectionHashes;
    private final HttpSourcePlan input;
    private final TransformChain transform;

    private HttpSnapshotPlan(HttpSourcePlan source, List<FieldSpec> outputFields,
                             SnapshotPlan.FrozenTable sink, List<JdbcBatchPlan.Mapping> mappings,
                             JdbcBudgets budgets, TransformChain transform) {
        this.input = source;
        this.url = source.url;
        this.origin = source.origin;
        this.policyId = source.policyId;
        this.policyHash = source.policyHash;
        this.maxBytes = source.maxBytes;
        this.maxPages = source.maxPages;
        this.format = source.format;
        this.schema = source.schema;
        this.sink = sink;
        this.records = new RecordJdbcPlan(RecordSnapshotSupport.schema(outputFields), sink.jdbc, mappings, budgets);
        this.connectionHashes = Map.of(sink.connectionId, sink.configurationHash);
        this.transform = transform;
    }

    static HttpSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            boolean chained = ChainSnapshotSupport.httpChain(capability);
            ChainSnapshotSupport.Graph graph = chained ? ChainSnapshotSupport.graph(snapshot, "HTTP_SOURCE") : null;
            if (!chained && (WorkerJson.integer(snapshot, "protocolVersion", 1, 1) != 1
                    || !HttpRetryContract.jdbc(capability))) throw WorkerJson.invalid();
            Map<String, JsonNode> nodes = chained ? Map.of("HTTP_SOURCE", graph.source(), "JDBC_SINK", graph.sink())
                    : definition(WorkerJson.object(snapshot, "definition"), capability);
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            if (!chained) WorkerJson.fields(plan, "source", "sink", "mappings", "budgets");
            JsonNode source = WorkerJson.object(plan, "source");
            HttpSourcePlan input = HttpSourcePlan.parse(source, nodes.get("HTTP_SOURCE"), capability);
            List<FieldSpec> fields = input.fields;
            SnapshotPlan.FrozenTable sink = SnapshotPlan.table(WorkerJson.object(plan, "sink"), false);
            JsonNode sinkNode = nodes.get("JDBC_SINK");
            JsonNode sinkConfig = sinkNode.get("config");
            String configuredSchema = WorkerJson.identifier(sinkConfig, "schema", true);
            if (!sink.nodeId.equals(sinkNode.get("id").textValue())
                    || !WorkerJson.bindsConnection(sinkConfig, sink.connectionId)
                    || !sink.jdbc.table().equals(WorkerJson.identifier(sinkConfig, "table", false))
                    || (!configuredSchema.isEmpty() && !sink.jdbc.schema().equals(configuredSchema))) throw WorkerJson.invalid();
            TransformChain transform = chained ? ChainSnapshotSupport.transform(graph, plan, WorkerJson.array(source, "fields", 1, 256)) : null;
            List<FieldSpec> outputFields = chained ? transform.outputSpecs() : fields;
            ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
            if (!chained && !mappings.equals(nodes.get("MAP").get("config").get("mappings"))) throw WorkerJson.invalid();
            List<JdbcBatchPlan.Mapping> converted = RecordSnapshotSupport.mappings(outputFields, sink, mappings);
            JdbcBudgets budgets = RecordSnapshotSupport.budgets(WorkerJson.object(plan, "budgets"), sink, sinkConfig);
            JsonNode connection = WorkerJson.array(snapshot, "connections", 1, 1).get(0);
            WorkerJson.fields(connection, "id", "configurationHash", "credentialRef");
            if (WorkerJson.integer(connection, "id", 1, Long.MAX_VALUE) != sink.connectionId
                    || !WorkerJson.hex(connection, "configurationHash").equals(sink.configurationHash)
                    || !WorkerJson.text(connection, "credentialRef", 64, false).equals("datasource:" + sink.connectionId)) throw WorkerJson.invalid();
            JsonNode target = WorkerJson.array(snapshot, "targetKeys", 1, 1).get(0);
            if (!target.isTextual() || !target.textValue().equals(sink.tableIdentity)) throw WorkerJson.invalid();
            return new HttpSnapshotPlan(input, outputFields, sink, converted, budgets, transform);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    HttpEndpointPolicy policy(JsonNode http) throws IOException {
        return input.policy(http);
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos) {
        return source(policy, hooks, startedNanos, null);
    }

    RecordSource source(HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos, NodeMetrics metrics) {
        return source(policy, java.util.Map.of(), hooks, startedNanos, metrics);
    }

    RecordSource source(HttpEndpointPolicy policy, java.util.Map<String, String> secrets, ExecutionHooks hooks,
                        long startedNanos, NodeMetrics metrics) {
        RecordSource source = input.source(policy, hooks, startedNanos, records.budgets().maxRows(),
                records.budgets().maxValueBytes(), records.budgets().timeoutSeconds(), secrets);
        source = ObservedRecordSource.wrap(source, metrics, input.nodeId, "HTTP_SOURCE");
        return transform == null ? source
                : new ChainRecordSource(source, transform, hooks, startedNanos, records.budgets().timeoutSeconds(), metrics);
    }

    private RecordSource checkedSource(RecordSource delegate) {
        return input.checkedSource(delegate);
    }

    private static Map<String, JsonNode> definition(JsonNode definition, String capability) throws IOException {
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        if (WorkerJson.integer(definition, "protocolVersion", 1, Long.MAX_VALUE) != 1) throw WorkerJson.invalid();
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, String> kinds = new HashMap<>();
        for (JsonNode node : WorkerJson.array(definition, "nodes", 3, 3)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            if (!Set.of("HTTP_SOURCE", "MAP", "JDBC_SINK").contains(kind)
                    || nodes.put(kind, node) != null || kinds.put(id, kind) != null) throw WorkerJson.invalid();
            JsonNode config = WorkerJson.object(node, "config");
            switch (kind) {
                case "HTTP_SOURCE" -> {
                    WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry", "secretRef", "authType", "authHeader");
                    HttpRetryContract.maxRetries(config, capability);
                    HttpEndpointPolicy.canonicalUrl(WorkerJson.text(config, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false));
                    FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                    WorkerJson.integer(config, "maxBytes", 1, RecordFileLimits.MAX_BYTES);
                    SnapshotPlan.optionalInteger(config, "maxPages", 1, 1, 100);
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
                    WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes");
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
            if (!(path.equals("HTTP_SOURCE:MAP") || path.equals("MAP:JDBC_SINK")) || !paths.add(path)) throw WorkerJson.invalid();
        }
        if (paths.size() != 2) throw WorkerJson.invalid();
        return nodes;
    }

}
