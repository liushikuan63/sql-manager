package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.http.HttpRecordSource;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.runtime.RecordSnapshotSupport.FieldSpec;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Strict read-only snapshot plan for EXP-07 node sample preview.
 * Zero targetKeys, zero sink credentials, and independent prefix recomputation.
 */
final class PreviewSnapshotPlan {
    static final int VERSION = 1;
    static final int PREVIEW_FRAME_BYTES = 262_144;
    private static final Set<String> CAPABILITIES = Set.of(
            "file-preview-v1", "http-preview-v1", "http-preview-v1-retry-v1", "jdbc-preview-v1");
    private static final Set<String> STEP_KINDS = Set.of(
            "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING", "NUMBER", "TEXT", "DATE", "ASSERT");

    record Budgets(int maxReadRows, int maxSampleRows, int maxValueBytes,
                   int maxSampleTotalBytes, int maxHttpPages, int timeoutSeconds) { }

    record FileSourceSpec(String nodeId, String assetId, long sizeBytes, String sha256,
                          String storageIdentity, FileRecordSource.Format format,
                          List<FieldSpec> fields, RecordSchema schema) { }

    record HttpSourceSpec(String nodeId, String url, String origin, String policyId, String policyHash,
                          long maxBytes, int maxPages, int maxRetries, FileRecordSource.Format format,
                          List<FieldSpec> fields, RecordSchema schema) { }

    final String capabilityVersion;
    final String sourceKind;
    final String sourceNodeId;
    final String targetNodeId;
    final FileSourceSpec fileSource;
    final HttpSourceSpec httpSource;
    final SnapshotPlan.FrozenTable jdbcSource;
    final JdbcPredicate jdbcPredicate;
    final Map<Long, String> connectionHashes;
    final TransformChain transform;
    final ArrayNode outputFieldsJson;
    final List<FieldSpec> outputFields;
    final RecordSchema outputSchema;
    final Budgets budgets;
    final Map<String, String> prefixNodes;

    private PreviewSnapshotPlan(String capabilityVersion, String sourceKind, String sourceNodeId, String targetNodeId,
                                FileSourceSpec fileSource, HttpSourceSpec httpSource,
                                SnapshotPlan.FrozenTable jdbcSource, JdbcPredicate jdbcPredicate,
                                Map<Long, String> connectionHashes, TransformChain transform,
                                ArrayNode outputFieldsJson, List<FieldSpec> outputFields,
                                Budgets budgets, Map<String, String> prefixNodes) {
        this.capabilityVersion = capabilityVersion;
        this.sourceKind = sourceKind;
        this.sourceNodeId = sourceNodeId;
        this.targetNodeId = targetNodeId;
        this.fileSource = fileSource;
        this.httpSource = httpSource;
        this.jdbcSource = jdbcSource;
        this.jdbcPredicate = jdbcPredicate;
        this.connectionHashes = Map.copyOf(connectionHashes);
        this.transform = transform;
        this.outputFieldsJson = outputFieldsJson.deepCopy();
        this.outputFields = List.copyOf(outputFields);
        this.outputSchema = RecordSnapshotSupport.schema(outputFields);
        this.budgets = budgets;
        this.prefixNodes = Map.copyOf(prefixNodes);
    }

    static boolean supports(String capability) {
        return CAPABILITIES.contains(capability);
    }

    static PreviewSnapshotPlan parse(JsonNode snapshot) throws IOException {
        try {
            WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
            if (WorkerJson.integer(snapshot, "protocolVersion", 2, 2) != 2) throw WorkerJson.invalid();
            String capability = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
            if (!supports(capability)) throw WorkerJson.invalid();
            WorkerJson.array(snapshot, "targetKeys", 0, 0);

            JsonNode plan = WorkerJson.object(snapshot, "plan");
            WorkerJson.fields(plan, "source", "targetNodeId", "steps", "outputFields", "budgets");
            Budgets budgets = parseBudgets(WorkerJson.object(plan, "budgets"));
            String targetNodeId = SnapshotPlan.nodeId(plan, "targetNodeId");

            String expectedSourceKind = switch (capability) {
                case "file-preview-v1" -> "FILE_SOURCE";
                case "http-preview-v1", "http-preview-v1-retry-v1" -> "HTTP_SOURCE";
                case "jdbc-preview-v1" -> "JDBC_SOURCE";
                default -> throw WorkerJson.invalid();
            };

            PrefixGraph prefix = parseDefinitionPrefix(WorkerJson.object(snapshot, "definition"),
                    expectedSourceKind, capability, targetNodeId);

            JsonNode sourceJson = WorkerJson.object(plan, "source");
            FileSourceSpec fileSpec = null;
            HttpSourceSpec httpSpec = null;
            SnapshotPlan.FrozenTable jdbcTable = null;
            JdbcPredicate jdbcPredicate = null;
            ArrayNode sourceFieldsJson;
            Map<Long, String> hashes = new HashMap<>();

            switch (expectedSourceKind) {
                case "FILE_SOURCE" -> {
                    WorkerJson.array(snapshot, "connections", 0, 0);
                    fileSpec = parseFileSource(sourceJson, prefix.sourceNode);
                    sourceFieldsJson = WorkerJson.array(sourceJson, "fields", 1, 256);
                }
                case "HTTP_SOURCE" -> {
                    WorkerJson.array(snapshot, "connections", 0, 0);
                    boolean requiresRetry = "http-preview-v1-retry-v1".equals(capability);
                    httpSpec = parseHttpSource(sourceJson, prefix.sourceNode, requiresRetry);
                    sourceFieldsJson = WorkerJson.array(sourceJson, "fields", 1, 256);
                }
                case "JDBC_SOURCE" -> {
                    jdbcTable = SnapshotPlan.table(sourceJson, true);
                    SnapshotPlan.checkNode(jdbcTable, prefix.sourceNode, true);
                    jdbcPredicate = JdbcPredicate.parse(jdbcTable.whereCondition, jdbcTable.jdbc.recordSchema());
                    sourceFieldsJson = JdbcChainSnapshotPlan.fields(jdbcTable);
                    JsonNode ref = WorkerJson.array(snapshot, "connections", 1, 1).get(0);
                    WorkerJson.fields(ref, "id", "configurationHash", "credentialRef");
                    long id = WorkerJson.integer(ref, "id", 1, Long.MAX_VALUE);
                    String configHash = WorkerJson.hex(ref, "configurationHash");
                    if (id != jdbcTable.connectionId
                            || !configHash.equals(jdbcTable.configurationHash)
                            || !("datasource:" + id).equals(WorkerJson.text(ref, "credentialRef", 64, false))) {
                        throw WorkerJson.invalid();
                    }
                    hashes.put(id, configHash);
                }
                default -> throw WorkerJson.invalid();
            }

            List<FieldSpec> sourceSpecs = RecordSnapshotSupport.fields(sourceFieldsJson);
            ArrayNode stepsJson = WorkerJson.array(plan, "steps", 0, 16);
            if (stepsJson.size() != prefix.stepNodes.size()) throw WorkerJson.invalid();

            boolean hasQuality = false;
            for (int i = 0; i < stepsJson.size(); i++) {
                JsonNode step = stepsJson.get(i);
                WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
                JsonNode stageNode = prefix.stepNodes.get(i);
                String kind = WorkerJson.text(stageNode, "kind", 32, false);
                if (!SnapshotPlan.nodeId(stageNode, "id").equals(WorkerJson.text(step, "nodeId", 128, false))
                        || !kind.equals(WorkerJson.text(step, "kind", 32, false))
                        || !stageNode.get("config").equals(step.get("config"))) {
                    throw WorkerJson.invalid();
                }
                if ("ASSERT".equals(kind) && stageNode.get("config").has("quality")) {
                    String action = WorkerJson.text(WorkerJson.object(stageNode.get("config"), "quality"), "action", 16, false);
                    if ("REJECT".equals(action)) throw WorkerJson.invalid();
                    hasQuality = true;
                }
            }

            ArrayNode outputFieldsJson = WorkerJson.array(plan, "outputFields", 1, 256);
            TransformChain chain = null;
            List<FieldSpec> outputSpecs;
            if (stepsJson.isEmpty()) {
                if (!sourceFieldsJson.equals(outputFieldsJson)) throw WorkerJson.invalid();
                outputSpecs = sourceSpecs;
            } else {
                chain = hasQuality
                        ? TransformChain.compileQuality(sourceFieldsJson, stepsJson, budgets.maxValueBytes)
                        : TransformChain.compile(sourceFieldsJson, stepsJson, budgets.maxValueBytes);
                if (!chain.outputFields().equals(outputFieldsJson)) throw WorkerJson.invalid();
                outputSpecs = chain.outputSpecs();
            }

            Map<String, String> prefixIdentities = new LinkedHashMap<>();
            String sourceId = SnapshotPlan.nodeId(prefix.sourceNode, "id");
            prefixIdentities.put(sourceId, expectedSourceKind);
            for (JsonNode stepNode : prefix.stepNodes) {
                prefixIdentities.put(SnapshotPlan.nodeId(stepNode, "id"), WorkerJson.text(stepNode, "kind", 32, false));
            }

            return new PreviewSnapshotPlan(capability, expectedSourceKind, sourceId, targetNodeId,
                    fileSpec, httpSpec, jdbcTable, jdbcPredicate, hashes, chain,
                    outputFieldsJson, outputSpecs, budgets, prefixIdentities);
        } catch (IOException | RuntimeException failure) {
            throw WorkerJson.invalid();
        }
    }

    NodeMetrics createMetrics() {
        NodeMetrics metrics = new NodeMetrics();
        for (Map.Entry<String, String> entry : prefixNodes.entrySet()) {
            metrics.register(entry.getKey(), entry.getValue());
        }
        return metrics;
    }

    String fileRoot(JsonNode file) throws IOException {
        if (fileSource == null) throw WorkerJson.invalid();
        WorkerJson.fields(file, "assetId", "sizeBytes", "sha256", "storageIdentity", "root");
        if (!fileSource.assetId.equals(WorkerJson.text(file, "assetId", 36, false))
                || fileSource.sizeBytes != WorkerJson.integer(file, "sizeBytes", 1, RecordFileLimits.MAX_BYTES)
                || !WorkerJson.sameHash(fileSource.sha256, lowerHash(file, "sha256"))
                || !WorkerJson.sameHash(fileSource.storageIdentity, lowerHash(file, "storageIdentity"))) {
            throw WorkerJson.invalid();
        }
        String root = WorkerJson.text(file, "root", 4096, false);
        Path normalized = Path.of(root);
        if (!normalized.isAbsolute() || !normalized.equals(normalized.normalize()) || !root.equals(normalized.toString())
                || !WorkerJson.sameHash(fileSource.storageIdentity, WorkerJson.hash(root))) {
            throw WorkerJson.invalid();
        }
        return root;
    }

    HttpEndpointPolicy httpPolicy(JsonNode http) throws IOException {
        if (httpSource == null) throw WorkerJson.invalid();
        WorkerJson.fields(http, "policyId", "policyHash", "allowedOrigins");
        if (!httpSource.policyId.equals(WorkerJson.text(http, "policyId", 64, false))
                || !WorkerJson.sameHash(httpSource.policyHash, lowerHash(http, "policyHash"))) {
            throw WorkerJson.invalid();
        }
        ArrayNode allowed = WorkerJson.array(http, "allowedOrigins", 1, HttpEndpointPolicy.MAX_ORIGINS);
        List<String> origins = new ArrayList<>(allowed.size());
        String previous = null;
        for (JsonNode item : allowed) {
            if (!item.isTextual()) throw WorkerJson.invalid();
            String current = item.textValue();
            if (!current.equals(HttpEndpointPolicy.canonicalOrigin(current))
                    || previous != null && previous.compareTo(current) >= 0) {
                throw WorkerJson.invalid();
            }
            origins.add(current);
            previous = current;
        }
        if (!origins.contains(httpSource.origin) || !WorkerJson.sameHash(httpSource.policyHash, WorkerJson.snapshotHash(allowed))) {
            throw WorkerJson.invalid();
        }
        return new HttpEndpointPolicy(new LinkedHashSet<>(origins), InetAddress::getAllByName);
    }

    RecordSource rawSource(String fileRoot, HttpEndpointPolicy httpPolicy, Connection jdbcConnection,
                           ExecutionHooks hooks, long startedNanos, BooleanSupplier sampleFull) {
        return switch (sourceKind) {
            case "FILE_SOURCE" -> {
                RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES,
                        RecordFileLimits.MAX_ROWS, budgets.maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
                FileRecordSource delegate = new FileRecordSource(fileRoot, fileSource.assetId, fileSource.sizeBytes,
                        fileSource.sha256, fileSource.storageIdentity, fileSource.schema, limits, fileSource.format);
                yield checkedSource(delegate, fileSource.schema, fileSource.fields, "FILE_FIELD_LIMIT");
            }
            case "HTTP_SOURCE" -> {
                RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES,
                        RecordFileLimits.MAX_ROWS, budgets.maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
                long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(budgets.timeoutSeconds);
                int effectivePages = Math.min(httpSource.maxPages, budgets.maxHttpPages);
                int pageCap = httpSource.maxPages > budgets.maxHttpPages ? budgets.maxHttpPages : 0;
                int maxPagesArg = pageCap > 0 ? httpSource.maxPages : effectivePages;
                HttpRecordSource delegate = new HttpRecordSource(httpSource.url, httpSource.schema, limits,
                        httpSource.format, httpSource.maxBytes, maxPagesArg, httpSource.maxRetries,
                        httpPolicy, hooks, deadlineNanos, pageCap, sampleFull);
                yield checkedSource(delegate, httpSource.schema, httpSource.fields, "HTTP_FIELD_LIMIT");
            }
            case "JDBC_SOURCE" -> {
                int fetch = Math.min(budgets.maxReadRows, 200);
                JdbcBudgets jdbcBudgets = new JdbcBudgets(Math.max(1, fetch), budgets.maxReadRows,
                        budgets.timeoutSeconds, budgets.maxValueBytes, 8L * 1024 * 1024, Math.max(1, fetch));
                yield new JdbcRecordSource(jdbcConnection, jdbcSource.jdbc, jdbcPredicate, jdbcBudgets, hooks, true);
            }
            default -> throw new IllegalStateException("UNSUPPORTED_PREVIEW_SOURCE");
        };
    }

    private static RecordSource checkedSource(RecordSource delegate, RecordSchema schema, List<FieldSpec> specs, String code) {
        return new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                delegate.read(row -> {
                    RecordSnapshotSupport.checkRow(schema, specs, row, code);
                    consumer.accept(row);
                });
            }
            @Override public void close() throws Exception { delegate.close(); }
        };
    }

    private static Budgets parseBudgets(JsonNode budgets) throws IOException {
        WorkerJson.fields(budgets, "maxReadRows", "maxSampleRows", "maxValueBytes",
                "maxSampleTotalBytes", "maxHttpPages", "timeoutSeconds");
        int maxReadRows = (int) WorkerJson.integer(budgets, "maxReadRows", 1, 1000);
        int maxSampleRows = (int) WorkerJson.integer(budgets, "maxSampleRows", 1, 100);
        int maxValueBytes = (int) WorkerJson.integer(budgets, "maxValueBytes", 1024, 65_536);
        int maxSampleTotalBytes = (int) WorkerJson.integer(budgets, "maxSampleTotalBytes", 4096, 131_072);
        int maxHttpPages = (int) WorkerJson.integer(budgets, "maxHttpPages", 1, 5);
        int timeoutSeconds = (int) WorkerJson.integer(budgets, "timeoutSeconds", 1, 30);
        return new Budgets(maxReadRows, maxSampleRows, maxValueBytes, maxSampleTotalBytes, maxHttpPages, timeoutSeconds);
    }

    private record PrefixGraph(JsonNode sourceNode, List<JsonNode> stepNodes) { }

    private static PrefixGraph parseDefinitionPrefix(JsonNode definition, String expectedSourceKind,
                                                     String capability, String targetNodeId) throws IOException {
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        long protocol = WorkerJson.integer(definition, "protocolVersion", 1, 2);
        ArrayNode nodesArray = WorkerJson.array(definition, "nodes", 3, protocol == 1 ? 3 : 18);
        ArrayNode edgesArray = WorkerJson.array(definition, "edges", 2, protocol == 1 ? 2 : 17);
        if (edgesArray.size() != nodesArray.size() - 1) throw WorkerJson.invalid();

        Map<String, JsonNode> nodes = new HashMap<>();
        JsonNode sourceNode = null;
        JsonNode sinkNode = null;
        for (JsonNode node : nodesArray) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            WorkerJson.object(node, "config");
            if (nodes.put(id, node) != null) throw WorkerJson.invalid();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) {
                if (sourceNode != null || !expectedSourceKind.equals(kind)) throw WorkerJson.invalid();
                sourceNode = node;
            } else if ("JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind)) {
                if (sinkNode != null || (protocol == 1 && !"JDBC_SINK".equals(kind))) throw WorkerJson.invalid();
                sinkNode = node;
            } else if (protocol == 1 ? !"MAP".equals(kind) : !STEP_KINDS.contains(kind)) {
                throw WorkerJson.invalid();
            }
        }
        if (sourceNode == null || sinkNode == null) throw WorkerJson.invalid();
        String sourceId = SnapshotPlan.nodeId(sourceNode, "id");
        String sinkId = SnapshotPlan.nodeId(sinkNode, "id");
        if (sinkId.equals(targetNodeId) || !nodes.containsKey(targetNodeId)) throw WorkerJson.invalid();

        Map<String, String> next = new HashMap<>();
        Map<String, String> prev = new HashMap<>();
        Set<String> edgeIds = new HashSet<>();
        for (JsonNode edge : edgesArray) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            String from = WorkerJson.text(edge, "source", 128, false);
            String to = WorkerJson.text(edge, "target", 128, false);
            if (!edgeIds.add(SnapshotPlan.nodeId(edge, "id")) || !nodes.containsKey(from) || !nodes.containsKey(to)
                    || from.equals(to) || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))
                    || !"in".equals(WorkerJson.text(edge, "targetPort", 16, false))
                    || next.put(from, to) != null || prev.put(to, from) != null) {
                throw WorkerJson.invalid();
            }
        }
        if (prev.containsKey(sourceId) || next.containsKey(sinkId)) throw WorkerJson.invalid();

        List<JsonNode> prefixSteps = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String current = sourceId;
        boolean reachedTarget = sourceId.equals(targetNodeId);
        while (!sinkId.equals(current)) {
            if (!visited.add(current)) throw WorkerJson.invalid();
            String following = next.get(current);
            if (following == null) throw WorkerJson.invalid();
            if (!sinkId.equals(following) && !reachedTarget) {
                JsonNode stepNode = nodes.get(following);
                prefixSteps.add(stepNode);
                if (following.equals(targetNodeId)) reachedTarget = true;
            }
            current = following;
        }
        if (!visited.add(current) || visited.size() != nodes.size() || !reachedTarget) throw WorkerJson.invalid();
        if ("HTTP_SOURCE".equals(expectedSourceKind)) {
            boolean hasRetry = sourceNode.get("config").has("retry");
            if (hasRetry != "http-preview-v1-retry-v1".equals(capability)) throw WorkerJson.invalid();
        }
        return new PrefixGraph(sourceNode, List.copyOf(prefixSteps));
    }

    private static FileSourceSpec parseFileSource(JsonNode source, JsonNode sourceNode) throws IOException {
        WorkerJson.fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
        JsonNode config = WorkerJson.object(sourceNode, "config");
        WorkerJson.fields(config, "assetId", "format", "fields");
        String nodeId = SnapshotPlan.nodeId(source, "nodeId");
        String assetId = WorkerJson.text(source, "assetId", 36, false);
        if (!assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || !nodeId.equals(SnapshotPlan.nodeId(sourceNode, "id"))
                || !assetId.equals(WorkerJson.text(config, "assetId", 36, false))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                || !source.get("fields").equals(config.get("fields"))) {
            throw WorkerJson.invalid();
        }
        long sizeBytes = WorkerJson.integer(source, "sizeBytes", 1, RecordFileLimits.MAX_BYTES);
        String sha256 = lowerHash(source, "sha256");
        String storageIdentity = lowerHash(source, "storageIdentity");
        FileRecordSource.Format format = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        List<FieldSpec> fields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        return new FileSourceSpec(nodeId, assetId, sizeBytes, sha256, storageIdentity, format, fields,
                RecordSnapshotSupport.schema(fields));
    }

    private static HttpSourceSpec parseHttpSource(JsonNode source, JsonNode sourceNode, boolean requiresRetry) throws IOException {
        WorkerJson.allowed(source, "nodeId", "url", "origin", "policyId", "policyHash", "format", "maxBytes", "maxPages", "fields", "retry");
        JsonNode config = WorkerJson.object(sourceNode, "config");
        WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry");
        if (source.has("retry") != requiresRetry || config.has("retry") != requiresRetry) throw WorkerJson.invalid();
        int maxRetries = 0;
        if (requiresRetry) {
            JsonNode retry = WorkerJson.object(source, "retry");
            JsonNode cfgRetry = WorkerJson.object(config, "retry");
            WorkerJson.fields(retry, "policyId", "maxRetries");
            WorkerJson.fields(cfgRetry, "policyId", "maxRetries");
            if (!"http-status-retry-v1".equals(WorkerJson.text(retry, "policyId", 64, false))
                    || !retry.equals(cfgRetry)) {
                throw WorkerJson.invalid();
            }
            maxRetries = (int) WorkerJson.integer(retry, "maxRetries", 0, 3);
        }
        String nodeId = SnapshotPlan.nodeId(source, "nodeId");
        String url = WorkerJson.text(source, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        if (!nodeId.equals(SnapshotPlan.nodeId(sourceNode, "id"))
                || !url.equals(HttpEndpointPolicy.canonicalUrl(url))
                || !url.equals(HttpEndpointPolicy.canonicalUrl(WorkerJson.text(config, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false)))
                || !WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false).equals(HttpEndpointPolicy.canonicalOrigin(url))
                || !"http-public-v1".equals(WorkerJson.text(source, "policyId", 64, false))
                || !WorkerJson.text(source, "format", 32, false).equals(WorkerJson.text(config, "format", 32, false))
                || WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES) != WorkerJson.integer(config, "maxBytes", 1, RecordFileLimits.MAX_BYTES)
                || SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100) != SnapshotPlan.optionalInteger(config, "maxPages", 1, 1, 100)
                || !WorkerJson.array(source, "fields", 1, 256).equals(WorkerJson.array(config, "fields", 1, 256))) {
            throw WorkerJson.invalid();
        }
        String origin = WorkerJson.text(source, "origin", HttpEndpointPolicy.MAX_URL_LENGTH, false);
        String policyId = WorkerJson.text(source, "policyId", 64, false);
        String policyHash = lowerHash(source, "policyHash");
        long maxBytes = WorkerJson.integer(source, "maxBytes", 1, RecordFileLimits.MAX_BYTES);
        int maxPages = (int) SnapshotPlan.optionalInteger(source, "maxPages", 1, 1, 100);
        FileRecordSource.Format format = FileRecordSource.Format.valueOf(WorkerJson.text(source, "format", 32, false));
        List<FieldSpec> fields = RecordSnapshotSupport.fields(WorkerJson.array(source, "fields", 1, 256));
        return new HttpSourceSpec(nodeId, url, origin, policyId, policyHash, maxBytes, maxPages, maxRetries, format,
                fields, RecordSnapshotSupport.schema(fields));
    }

    private static String lowerHash(JsonNode node, String field) throws IOException {
        String hash = WorkerJson.text(node, field, 64, false);
        if (!hash.matches("[0-9a-f]{64}")) throw WorkerJson.invalid();
        return hash;
    }
}
