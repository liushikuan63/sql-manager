package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Strict immutable file output with separately versioned FILE and HTTP inputs. */
final class FileOutputSnapshotPlan {
    final String assetId;
    final long sizeBytes;
    final String sha256;
    final String sourceStorageIdentity;
    final FileRecordSource.Format sourceFormat;
    final RecordSchema sourceSchema;
    final RecordSchema outputSchema;
    final List<FieldSpec> sourceFields;
    final List<FieldSpec> outputFields;
    final long maxRows;
    final int timeoutSeconds;
    final int maxValueBytes;
    final long maxBytes;
    final String nodeId;
    final String sourceNodeId;
    final String outputStorageIdentity;
    final FileOutputFormat outputFormat;
    private final TransformChain transform;
    private final HttpSourcePlan httpInput;

    static boolean supports(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "file-output-v1".equals(capability) || "file-output-v2".equals(capability)
                || "file-output-v3".equals(capability) || "file-output-v4".equals(capability)
                || "file-output-v5".equals(capability) || "file-output-v6".equals(capability)
                || "file-output-v7".equals(capability) || "file-output-v8".equals(capability) || "file-output-v9".equals(capability)
                || "file-output-v10".equals(capability) || "file-output-v11".equals(capability) || "file-output-v12".equals(capability)
                || httpSource(capability);
    }

    static boolean httpSource(String capability) {
        capability = HttpRetryContract.baseCapability(capability);
        return "http-file-output-v1".equals(capability) || "http-file-output-v2".equals(capability)
                || "http-file-output-v3".equals(capability) || "http-file-output-v4".equals(capability)
                || "http-file-output-v5".equals(capability) || "http-file-output-v6".equals(capability)
                || "http-file-output-v7".equals(capability) || "http-file-output-v8".equals(capability) || "http-file-output-v9".equals(capability)
                || "http-file-output-v10".equals(capability) || "http-file-output-v11".equals(capability) || "http-file-output-v12".equals(capability);
    }

    static boolean valueTransforms(String capability) {
        capability = HttpRetryContract.baseCapability(capability);
        return "file-output-v3".equals(capability) || "file-output-v4".equals(capability)
                || "http-file-output-v3".equals(capability) || "http-file-output-v4".equals(capability)
                || "file-output-v8".equals(capability) || "http-file-output-v8".equals(capability)
                || "file-output-v11".equals(capability) || "http-file-output-v11".equals(capability);
    }

    static FileOutputFormat outputFormat(String capability, String format) throws IOException {
        capability = HttpRetryContract.baseCapability(capability);
        if (("file-output-v1".equals(capability) || "http-file-output-v1".equals(capability)
                || "file-output-v3".equals(capability) || "http-file-output-v3".equals(capability)
                || "file-output-v5".equals(capability) || "http-file-output-v5".equals(capability))
                && "CSV".equals(format)) return FileOutputFormat.CSV;
        if (("file-output-v2".equals(capability) || "http-file-output-v2".equals(capability)
                || "file-output-v4".equals(capability) || "http-file-output-v4".equals(capability)
                || "file-output-v6".equals(capability) || "http-file-output-v6".equals(capability))
                && "JSON_ARRAY".equals(format)) return FileOutputFormat.JSON_ARRAY;
        if (("file-output-v7".equals(capability) || "http-file-output-v7".equals(capability)
                || "file-output-v8".equals(capability) || "http-file-output-v8".equals(capability)
                || "file-output-v9".equals(capability) || "http-file-output-v9".equals(capability))
                && "NDJSON".equals(format)) return FileOutputFormat.NDJSON;
        if (("file-output-v10".equals(capability) || "http-file-output-v10".equals(capability)
                || "file-output-v11".equals(capability) || "http-file-output-v11".equals(capability)
                || "file-output-v12".equals(capability) || "http-file-output-v12".equals(capability))
                && "XLSX".equals(format)) return FileOutputFormat.XLSX;
        throw WorkerJson.invalid();
    }

    private FileOutputSnapshotPlan(JsonNode source, List<FieldSpec> sourceFields, List<FieldSpec> outputFields,
                                  TransformChain transform, JsonNode sink, JsonNode budgets,
                                  FileOutputFormat outputFormat, HttpSourcePlan httpInput) throws IOException {
        this.httpInput = httpInput;
        sourceNodeId = SnapshotPlan.nodeId(source, "nodeId");
        assetId = httpInput == null ? assetId(source) : null;
        sizeBytes = httpInput == null ? WorkerJson.integer(source, "sizeBytes", 1, RecordFileLimits.MAX_BYTES) : 0;
        sha256 = httpInput == null ? lowerHash(source, "sha256") : null;
        sourceStorageIdentity = httpInput == null ? lowerHash(source, "storageIdentity") : null;
        sourceFormat = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        this.sourceFields = List.copyOf(sourceFields);
        this.outputFields = List.copyOf(outputFields);
        sourceSchema = RecordSnapshotSupport.schema(sourceFields);
        outputSchema = RecordSnapshotSupport.schema(outputFields);
        nodeId = SnapshotPlan.nodeId(sink, "nodeId");
        this.outputFormat = outputFormat;
        outputStorageIdentity = lowerHash(sink, "storageIdentity");
        if (httpInput == null && sourceStorageIdentity.equals(outputStorageIdentity)) throw WorkerJson.invalid();
        maxRows = WorkerJson.integer(budgets, "maxRows", 1, 100_000);
        timeoutSeconds = (int) WorkerJson.integer(budgets, "timeoutSeconds", 1, 600);
        maxValueBytes = (int) WorkerJson.integer(budgets, "maxValueBytes", 1024, 1_048_576);
        maxBytes = WorkerJson.integer(budgets, "maxBytes", 8L * 1024 * 1024, 64L * 1024 * 1024);
        this.transform = transform;
    }

    static FileOutputSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            if (!supports(capability)) throw WorkerJson.invalid();
            boolean http = httpSource(capability);
            ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(
                    snapshot, http ? "HTTP_SOURCE" : "FILE_SOURCE", capability, "FILE_SINK");
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            JsonNode source = WorkerJson.object(plan, "source");
            HttpSourcePlan httpInput = http ? HttpSourcePlan.parse(source, graph.source(), capability) : null;
            if (!http) {
                WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
                JsonNode sourceNode = graph.source();
                JsonNode sourceConfig = WorkerJson.object(sourceNode, "config");
                if (!SnapshotPlan.nodeId(source, "nodeId").equals(SnapshotPlan.nodeId(sourceNode, "id"))
                        || !assetId(source).equals(assetId(sourceConfig))
                        || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(sourceConfig, "format", 32, false))
                        || !source.get("fields").equals(sourceConfig.get("fields"))) throw WorkerJson.invalid();
            }
            List<FieldSpec> sourceFields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
            TransformChain transform = ChainSnapshotSupport.transform(graph, plan, (ArrayNode) source.get("fields"));
            List<FieldSpec> outputFields = RecordSnapshotSupport.fields(WorkerJson.array(plan, "outputFields", 1, 256));
            JsonNode budgets = WorkerJson.object(plan, "budgets");
            WorkerJson.fields(budgets, "format", "maxRows", "timeoutSeconds", "maxValueBytes", "maxBytes");
            FileOutputFormat format = outputFormat(capability, WorkerJson.text(budgets, "format", 16, false));
            JsonNode sinkConfig = WorkerJson.object(graph.sink(), "config");
            if (!WorkerJson.same(WorkerJson.text(budgets, "format", 16, false),
                    WorkerJson.text(sinkConfig, "format", 16, false))
                    || WorkerJson.integer(budgets, "maxRows", 1, 100_000)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxRows", 10_000, 1, 100_000)
                    || WorkerJson.integer(budgets, "timeoutSeconds", 1, 600)
                    != SnapshotPlan.optionalInteger(sinkConfig, "timeoutSeconds", 300, 1, 600)
                    || WorkerJson.integer(budgets, "maxValueBytes", 1024, 1_048_576)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxValueBytes", 65_536, 1024, 1_048_576)
                    || WorkerJson.integer(budgets, "maxBytes", 8L * 1024 * 1024, 64L * 1024 * 1024)
                    != SnapshotPlan.optionalInteger(sinkConfig, "maxBytes", 67_108_864, 8L * 1024 * 1024, 64L * 1024 * 1024)) {
                throw WorkerJson.invalid();
            }
            ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
            if (mappings.size() != outputFields.size()) throw WorkerJson.invalid();
            JsonNode sink = WorkerJson.object(plan, "sink");
            WorkerJson.fields(sink, "nodeId", "format", "storageIdentity");
            if (!SnapshotPlan.nodeId(sink, "nodeId").equals(SnapshotPlan.nodeId(graph.sink(), "id"))
                    || !WorkerJson.same(WorkerJson.text(sink, "format", 16, false), format.name())) throw WorkerJson.invalid();
            for (int i = 0; i < outputFields.size(); i++) {
                JsonNode mapping = mappings.get(i);
                WorkerJson.fields(mapping, "source", "target");
                String name = outputFields.get(i).field().name();
                if (!name.equals(WorkerJson.identifier(mapping, "source", false))
                        || !name.equals(WorkerJson.identifier(mapping, "target", false))) throw WorkerJson.invalid();
            }
            JsonNode connections = WorkerJson.array(snapshot, "connections", 0, 0);
            JsonNode targets = WorkerJson.array(snapshot, "targetKeys", 1, 1);
            String outputStorage = lowerHash(sink, "storageIdentity");
            if (!WorkerJson.same(targets.get(0).textValue(), WorkerJson.hash("file-output-root-v1\n" + outputStorage))) {
                throw WorkerJson.invalid();
            }
            return new FileOutputSnapshotPlan(source, sourceFields, outputFields, transform, sink, budgets, format, httpInput);
        } catch (IllegalArgumentException | ArithmeticException | NullPointerException failure) {
            throw WorkerJson.invalid();
        }
    }

    boolean isHttpSource() { return httpInput != null; }

    HttpEndpointPolicy policy(JsonNode http) throws IOException {
        if (httpInput == null) throw WorkerJson.invalid();
        return httpInput.policy(http);
    }

    String fileRoot(JsonNode file) throws IOException {
        if (httpInput != null) throw WorkerJson.invalid();
        return fileInput().root(file);
    }

    String outputRoot(JsonNode output, String runId, long generation, String snapshotHash) throws IOException {
        return outputRoot(output, runId, generation, snapshotHash, nodeId, outputStorageIdentity);
    }

    static String outputRoot(JsonNode output, String runId, long generation, String snapshotHash,
                             String nodeId, String storageIdentity) throws IOException {
        WorkerJson.fields(output, "root", "storageIdentity", "artifactId");
        if (!WorkerJson.same(storageIdentity, lowerHash(output, "storageIdentity"))) throw WorkerJson.invalid();
        String expectedArtifact = WorkerJson.hash("file-artifact-v1\n" + runId + "\n" + generation + "\n"
                + snapshotHash + "\n" + nodeId);
        if (!WorkerJson.same(expectedArtifact, lowerHash(output, "artifactId"))) throw WorkerJson.invalid();
        String root = absoluteRoot(WorkerJson.text(output, "root", 4096, false));
        if (!WorkerJson.same(storageIdentity, WorkerJson.hash(root))) throw WorkerJson.invalid();
        return root;
    }

    RecordSource source(String root, ExecutionHooks hooks, long startedNanos, Metrics metrics) {
        return source(root, null, hooks, startedNanos, metrics);
    }

    RecordSource source(String root, HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos, Metrics metrics) {
        return source(root, policy, hooks, startedNanos, metrics, metrics.nodes);
    }

    RecordSource source(String root, HttpEndpointPolicy policy, ExecutionHooks hooks, long startedNanos, Metrics metrics,
                        NodeMetrics nodeMetrics) {
        return source(root, policy, java.util.Map.of(), hooks, startedNanos, metrics, nodeMetrics);
    }

    RecordSource source(String root, HttpEndpointPolicy policy, java.util.Map<String, String> secrets,
                        ExecutionHooks hooks, long startedNanos, Metrics metrics, NodeMetrics nodeMetrics) {
        if (isHttpSource() ? root != null || policy == null : root == null || policy != null) {
            throw new IllegalArgumentException("INVALID_SOURCE_BOOTSTRAP");
        }
        RecordSource checked = httpInput != null
                ? httpInput.source(policy, hooks, startedNanos, maxRows, maxValueBytes, timeoutSeconds, secrets)
                : fileInput().open(root);
        checked = ObservedRecordSource.wrap(checked, nodeMetrics, sourceNodeId, isHttpSource() ? "HTTP_SOURCE" : "FILE_SOURCE");
        TransformChain.Execution execution = transform.execution(nodeMetrics);
        return ChainRecordSource.route(checked, (row, consumer) -> {
            metrics.readRows = Math.addExact(metrics.readRows, 1);
            if (httpInput == null) RecordSnapshotSupport.checkRow(sourceSchema, sourceFields, row, "FILE_FIELD_LIMIT");
            execution.accept(row, transformed -> {
                RecordSnapshotSupport.checkRow(outputSchema, outputFields, transformed, "FILE_FIELD_LIMIT");
                long valueBytes = TransformChain.check(outputSchema, outputFields, transformed, maxValueBytes);
                metrics.valueBytes = Math.addExact(metrics.valueBytes, valueBytes);
                consumer.accept(transformed);
                metrics.outputRows = Math.addExact(metrics.outputRows, 1);
            });
        }, execution::finish, hooks, startedNanos, timeoutSeconds);
    }

    /** Pure FILE metadata only: no transform, quality action, credentials or publication API. */
    FileInput fileInput() {
        if (httpInput != null) throw new IllegalStateException("INVALID_SOURCE_BOOTSTRAP");
        return new FileInput(assetId, sizeBytes, sha256, sourceStorageIdentity, sourceFormat,
                sourceSchema, sourceFields, sourceNodeId, maxRows, maxValueBytes, timeoutSeconds);
    }

    record FileInput(String assetId, long sizeBytes, String sha256, String storageIdentity,
                     FileRecordSource.Format format, RecordSchema schema, List<FieldSpec> fields,
                     String nodeId, long maxRows, int maxValueBytes, int timeoutSeconds) {
        FileInput { fields = List.copyOf(fields); }

        String root(JsonNode file) throws IOException {
            WorkerJson.fields(file, "root", "assetId", "sizeBytes", "sha256", "storageIdentity");
            if (!assetId.equals(FileOutputSnapshotPlan.assetId(file))
                    || sizeBytes != WorkerJson.integer(file, "sizeBytes", 1, RecordFileLimits.MAX_BYTES)
                    || !WorkerJson.same(sha256, lowerHash(file, "sha256"))
                    || !WorkerJson.same(storageIdentity, lowerHash(file, "storageIdentity"))) throw WorkerJson.invalid();
            return root(WorkerJson.text(file, "root", 4096, false));
        }

        String root(String value) throws IOException {
            String root = absoluteRoot(value);
            if (!WorkerJson.same(storageIdentity, WorkerJson.hash(root))) throw WorkerJson.invalid();
            return root;
        }

        RecordSource open(String root) {
            RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, maxRows,
                    maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
            return new FileRecordSource(root, assetId, sizeBytes, sha256, storageIdentity, schema, limits, format);
        }

        RecordSource source(String root, ExecutionHooks hooks, long startedNanos, Metrics metrics) throws IOException {
            root(root); // Check the frozen physical identity before allocating or opening any source.
            RecordSource observed = ObservedRecordSource.wrap(open(root), metrics.nodes, nodeId, "FILE_SOURCE");
            return protect(observed, hooks, startedNanos, metrics);
        }

        RecordSource protect(RecordSource observed, ExecutionHooks hooks, long startedNanos, Metrics metrics) {
            // The outer REJECT stager owns the only TransformChain.Execution and quality finish.
            // This pass-through gate retains raw-row validation, sticky callback failures and close.
            return ChainRecordSource.route(observed, (row, consumer) -> {
                metrics.readRows = Math.addExact(metrics.readRows, 1);
                if (metrics.readRows > maxRows) throw new IOException("FILE_SOURCE_ROW_LIMIT");
                RecordSnapshotSupport.checkRow(schema, fields, row, "FILE_FIELD_LIMIT");
                consumer.accept(row);
            }, hooks, startedNanos, timeoutSeconds);
        }
    }

    static final class Metrics {
        final NodeMetrics nodes;
        Metrics() { this(null); }
        Metrics(NodeMetrics nodes) { this.nodes = nodes; }
        long readRows;
        long outputRows;
        long valueBytes;
    }

    private static String absoluteRoot(String value) throws IOException {
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute() || !path.normalize().equals(path) || path.toString().length() > 4096) throw WorkerJson.invalid();
            return path.toString();
        } catch (RuntimeException failure) {
            throw WorkerJson.invalid();
        }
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
