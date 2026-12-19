package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Strict JDBC source to file sink snapshot contract with separately versioned output formats. */
final class JdbcFileOutputSnapshotPlan {
    final SnapshotPlan.FrozenTable source;
    final RecordSchema sourceSchema;
    final RecordSchema outputSchema;
    final List<FieldSpec> sourceFields;
    final List<FieldSpec> outputFields;
    final long maxRows;
    final int timeoutSeconds;
    final int maxValueBytes;
    final long maxBytes;
    final String nodeId;
    final String outputStorageIdentity;
    final FileOutputFormat outputFormat;
    final Map<Long, String> connectionHashes;
    private final JdbcPredicate predicate;
    private final TransformChain transform;

    private JdbcFileOutputSnapshotPlan(SnapshotPlan.FrozenTable source, List<FieldSpec> sourceFields,
                                       List<FieldSpec> outputFields, TransformChain transform,
                                       JdbcPredicate predicate, JsonNode sink, JsonNode budgets,
                                       FileOutputFormat outputFormat, Map<Long, String> connectionHashes) throws IOException {
        this.source = source;
        this.sourceFields = List.copyOf(sourceFields);
        this.outputFields = List.copyOf(outputFields);
        this.sourceSchema = RecordSnapshotSupport.schema(sourceFields);
        this.outputSchema = RecordSnapshotSupport.schema(outputFields);
        this.transform = transform;
        this.predicate = predicate;
        nodeId = SnapshotPlan.nodeId(sink, "nodeId");
        this.outputFormat = outputFormat;
        outputStorageIdentity = lowerHash(sink, "storageIdentity");
        maxRows = WorkerJson.integer(budgets, "maxRows", 1, 100_000);
        timeoutSeconds = (int) WorkerJson.integer(budgets, "timeoutSeconds", 1, 600);
        maxValueBytes = (int) WorkerJson.integer(budgets, "maxValueBytes", 1024, 1_048_576);
        maxBytes = WorkerJson.integer(budgets, "maxBytes", 8L * 1024 * 1024, 64L * 1024 * 1024);
        this.connectionHashes = Map.copyOf(connectionHashes);
    }

    static boolean supports(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "jdbc-file-output-v1".equals(capability) || "jdbc-file-output-v2".equals(capability)
                || "jdbc-file-output-v5".equals(capability) || "jdbc-file-output-v6".equals(capability)
                || "jdbc-file-output-v7".equals(capability) || "jdbc-file-output-v9".equals(capability)
                || "jdbc-file-output-v10".equals(capability) || "jdbc-file-output-v12".equals(capability)
                || valueTransforms(capability);
    }

    static boolean valueTransforms(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "jdbc-file-output-v3".equals(capability) || "jdbc-file-output-v4".equals(capability)
                || "jdbc-file-output-v8".equals(capability) || "jdbc-file-output-v11".equals(capability);
    }

    static FileOutputFormat outputFormat(String capability, String format) throws IOException {
        capability = QualityCapability.baseCapability(capability);
        if (("jdbc-file-output-v1".equals(capability) || "jdbc-file-output-v3".equals(capability)
                || "jdbc-file-output-v5".equals(capability)) && "CSV".equals(format)) return FileOutputFormat.CSV;
        if (("jdbc-file-output-v2".equals(capability) || "jdbc-file-output-v4".equals(capability)
                || "jdbc-file-output-v6".equals(capability)) && "JSON_ARRAY".equals(format)) return FileOutputFormat.JSON_ARRAY;
        if (("jdbc-file-output-v7".equals(capability) || "jdbc-file-output-v8".equals(capability)
                || "jdbc-file-output-v9".equals(capability)) && "NDJSON".equals(format)) return FileOutputFormat.NDJSON;
        if (("jdbc-file-output-v10".equals(capability) || "jdbc-file-output-v11".equals(capability)
                || "jdbc-file-output-v12".equals(capability)) && "XLSX".equals(format)) return FileOutputFormat.XLSX;
        throw WorkerJson.invalid();
    }

    static JdbcFileOutputSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            if (!supports(capability)) throw WorkerJson.invalid();
            ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(
                    snapshot, "JDBC_SOURCE", capability, "FILE_SINK");
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            SnapshotPlan.FrozenTable source = SnapshotPlan.table(WorkerJson.object(plan, "source"), true);
            SnapshotPlan.checkNode(source, graph.source(), true);
            ArrayNode sourceDeclarations = JdbcChainSnapshotPlan.fields(source);
            List<FieldSpec> sourceFields = RecordSnapshotSupport.fields(sourceDeclarations);
            TransformChain transform = ChainSnapshotSupport.transform(graph, plan, sourceDeclarations);
            List<FieldSpec> outputFields = RecordSnapshotSupport.fields(WorkerJson.array(plan, "outputFields", 1, 256));

            JsonNode budgets = WorkerJson.object(plan, "budgets");
            WorkerJson.fields(budgets, "format", "maxRows", "timeoutSeconds", "maxValueBytes", "maxBytes");
            String formatName = WorkerJson.text(budgets, "format", 16, false);
            FileOutputFormat format = outputFormat(capability, formatName);
            JsonNode sinkConfig = WorkerJson.object(graph.sink(), "config");
            if (!WorkerJson.same(formatName, WorkerJson.text(sinkConfig, "format", 16, false))
                    || WorkerJson.integer(budgets, "maxRows", 1, 100_000)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxRows", 10_000, 1, 100_000)
                    || WorkerJson.integer(budgets, "timeoutSeconds", 1, 600)
                    != SnapshotPlan.optionalInteger(sinkConfig, "timeoutSeconds", 300, 1, 600)
                    || WorkerJson.integer(budgets, "maxValueBytes", 1024, 1_048_576)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxValueBytes", 65_536, 1024, 1_048_576)
                    || WorkerJson.integer(budgets, "maxBytes", 8L * 1024 * 1024, 64L * 1024 * 1024)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxBytes", 67_108_864,
                    8L * 1024 * 1024, 64L * 1024 * 1024)) throw WorkerJson.invalid();

            ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
            if (mappings.size() != outputFields.size()) throw WorkerJson.invalid();
            JsonNode sink = WorkerJson.object(plan, "sink");
            WorkerJson.fields(sink, "nodeId", "format", "storageIdentity");
            if (!SnapshotPlan.nodeId(sink, "nodeId").equals(SnapshotPlan.nodeId(graph.sink(), "id"))
                    || !WorkerJson.same(WorkerJson.text(sink, "format", 16, false), format.name())) {
                throw WorkerJson.invalid();
            }
            for (int i = 0; i < outputFields.size(); i++) {
                JsonNode mapping = mappings.get(i);
                WorkerJson.fields(mapping, "source", "target");
                String name = outputFields.get(i).field().name();
                if (!name.equals(WorkerJson.identifier(mapping, "source", false))
                        || !name.equals(WorkerJson.identifier(mapping, "target", false))) throw WorkerJson.invalid();
            }

            Map<Long, String> expected = Map.of(source.connectionId, source.configurationHash);
            Map<Long, String> actual = new HashMap<>();
            for (JsonNode reference : WorkerJson.array(snapshot, "connections", 1, 1)) {
                WorkerJson.fields(reference, "id", "configurationHash", "credentialRef");
                long id = WorkerJson.integer(reference, "id", 1, Long.MAX_VALUE);
                if (!WorkerJson.text(reference, "credentialRef", 64, false).equals("datasource:" + id)
                        || actual.put(id, WorkerJson.hex(reference, "configurationHash")) != null) {
                    throw WorkerJson.invalid();
                }
            }
            if (!expected.equals(actual)) throw WorkerJson.invalid();
            ArrayNode targets = WorkerJson.array(snapshot, "targetKeys", 1, 1);
            String outputStorage = lowerHash(sink, "storageIdentity");
            if (!targets.get(0).isTextual()
                    || !WorkerJson.same(targets.get(0).textValue(), WorkerJson.hash("file-output-root-v1\n" + outputStorage))) {
                throw WorkerJson.invalid();
            }
            JdbcPredicate predicate = JdbcPredicate.parse(source.whereCondition, source.jdbc.recordSchema());
            return new JdbcFileOutputSnapshotPlan(source, sourceFields, outputFields, transform, predicate,
                    sink, budgets, format, actual);
        } catch (IllegalArgumentException | ArithmeticException | NullPointerException failure) {
            throw WorkerJson.invalid();
        }
    }

    String outputRoot(JsonNode output, String runId, long generation, String snapshotHash) throws IOException {
        WorkerJson.fields(output, "root", "storageIdentity", "artifactId");
        if (!WorkerJson.same(outputStorageIdentity, lowerHash(output, "storageIdentity"))) throw WorkerJson.invalid();
        String expectedArtifact = WorkerJson.hash("file-artifact-v1\n" + runId + "\n" + generation + "\n"
                + snapshotHash + "\n" + nodeId);
        if (!WorkerJson.same(expectedArtifact, lowerHash(output, "artifactId"))) throw WorkerJson.invalid();
        String root = absoluteRoot(WorkerJson.text(output, "root", 4096, false));
        if (!WorkerJson.same(outputStorageIdentity, WorkerJson.hash(root))) throw WorkerJson.invalid();
        return root;
    }

    RecordSource source(Connection connection, ExecutionHooks hooks, long startedNanos,
                         FileOutputSnapshotPlan.Metrics metrics) {
        return source(connection, hooks, startedNanos, metrics, metrics == null ? null : metrics.nodes);
    }

    RecordSource source(Connection connection, ExecutionHooks hooks, long startedNanos,
                         FileOutputSnapshotPlan.Metrics metrics, NodeMetrics nodeMetrics) {
        if (connection == null || hooks == null || metrics == null) {
            throw new IllegalArgumentException("INVALID_SOURCE_BOOTSTRAP");
        }
        JdbcBudgets jdbcBudgets = new JdbcBudgets(200, maxRows, timeoutSeconds, maxValueBytes,
                JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
        RecordSource records = new JdbcRecordSource(connection, source.jdbc, predicate, jdbcBudgets, hooks);
        RecordSource owned = owningSource(records, connection);
        owned = ObservedRecordSource.wrap(owned, nodeMetrics, source.nodeId, "JDBC_SOURCE");
        TransformChain.Execution execution = transform.execution(nodeMetrics);
        return ChainRecordSource.route(owned, (row, consumer) -> {
            metrics.readRows = Math.addExact(metrics.readRows, 1);
            RecordSnapshotSupport.checkRow(sourceSchema, sourceFields, row, "JDBC_FIELD_LIMIT");
            execution.accept(row, transformed -> {
                RecordSnapshotSupport.checkRow(outputSchema, outputFields, transformed, "FILE_FIELD_LIMIT");
                long valueBytes = TransformChain.check(outputSchema, outputFields, transformed, maxValueBytes);
                metrics.valueBytes = Math.addExact(metrics.valueBytes, valueBytes);
                consumer.accept(transformed);
                metrics.outputRows = Math.addExact(metrics.outputRows, 1);
            });
        }, execution::finish, hooks, startedNanos, timeoutSeconds);
    }

    static RecordSource owningSource(RecordSource delegate, Connection connection) {
        if (delegate == null || connection == null) throw new IllegalArgumentException("INVALID_SOURCE_BOOTSTRAP");
        return new RecordSource() {
            private boolean closed;

            @Override public void read(RowConsumer consumer) throws Exception {
                delegate.read(consumer);
            }

            @Override public synchronized void close() throws Exception {
                if (closed) return;
                closed = true;
                Throwable failure = null;
                try {
                    delegate.close();
                } catch (Throwable closeFailure) {
                    failure = closeFailure;
                }
                try {
                    connection.close();
                } catch (Throwable connectionFailure) {
                    if (failure == null) failure = connectionFailure;
                    else if (failure != connectionFailure) failure.addSuppressed(connectionFailure);
                }
                rethrow(failure);
            }
        };
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure == null) return;
        if (failure instanceof Exception exception) throw exception;
        if (failure instanceof Error error) throw error;
        throw new IOException("SOURCE_CLOSE_FAILED");
    }

    private static String absoluteRoot(String value) throws IOException {
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute() || !path.normalize().equals(path) || path.toString().length() > 4096) {
                throw WorkerJson.invalid();
            }
            return path.toString();
        } catch (RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    private static String lowerHash(JsonNode node, String field) throws IOException {
        String hash = WorkerJson.text(node, field, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw WorkerJson.invalid();
        return hash;
    }
}
