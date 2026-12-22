package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ChainSnapshotSupport {
    private ChainSnapshotSupport() { }

    record Graph(Map<String, JsonNode> nodes, JsonNode source, JsonNode sink, List<String> stepIds,
                 boolean qualityEnabled, boolean statefulEnabled) { }

    static boolean fileChain(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "file-chain-v1".equals(capability) || "file-chain-v2".equals(capability)
                || "file-chain-v3".equals(capability) || "file-chain-v4".equals(capability)
                || "file-chain-v5".equals(capability);
    }

    static boolean httpChain(String capability) {
        capability = HttpRetryContract.baseCapability(capability);
        return "http-chain-v1".equals(capability) || "http-chain-v2".equals(capability)
                || "http-chain-v3".equals(capability) || "http-chain-v4".equals(capability);
    }

    static boolean jdbcChain(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "jdbc-chain-v1".equals(capability) || "jdbc-chain-v2".equals(capability)
                || "jdbc-chain-v3".equals(capability) || "jdbc-chain-v4".equals(capability)
                || "jdbc-chain-v5-watermark-v1".equals(capability)
                || "jdbc-chain-v6-upsert-v1".equals(capability)
                || queryChain(capability);
    }

    static boolean queryChain(String capability) {
        capability = QualityCapability.baseCapability(capability);
        return "jdbc-query-chain-v1".equals(capability) || "jdbc-query-chain-v2".equals(capability)
                || "jdbc-query-chain-v3".equals(capability) || "jdbc-query-chain-v4".equals(capability);
    }

    /**
     * The only capabilities that admit SORT / DEDUP / GROUP_BY. The capability and the graph must
     * agree exactly: a stateful capability requires at least one such node, an older one rejects it.
     */
    static boolean stateful(String capability) {
        String base = HttpRetryContract.baseCapability(capability);
        return "file-chain-v5".equals(base) || "http-chain-v4".equals(base) || "jdbc-chain-v4".equals(base)
                || "jdbc-query-chain-v4".equals(base);
    }

    static boolean advanced(String capability) {
        return Set.of("file-chain-v4", "file-chain-v5", "http-chain-v3", "http-chain-v4",
                "jdbc-chain-v3", "jdbc-chain-v4", "jdbc-query-chain-v3", "jdbc-query-chain-v4",
                "file-output-v5", "file-output-v6",
                "http-file-output-v5", "http-file-output-v6", "jdbc-file-output-v5", "jdbc-file-output-v6",
                "file-output-v9", "http-file-output-v9", "jdbc-file-output-v9",
                "file-output-v12", "http-file-output-v12", "jdbc-file-output-v12").contains(HttpRetryContract.baseCapability(capability));
    }

    static Graph graph(JsonNode snapshot, String sourceKind) throws IOException {
        String capability = switch (sourceKind) {
            case "FILE_SOURCE" -> {
                String selected = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
                if (!fileChain(selected)) throw WorkerJson.invalid();
                yield selected;
            }
            case "HTTP_SOURCE" -> {
                String selected = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
                if (!httpChain(selected)) throw WorkerJson.invalid();
                yield selected;
            }
            case "JDBC_SOURCE" -> {
                String selected = WorkerJson.text(snapshot, "capabilityVersion", 64, false);
                if (!jdbcChain(selected)) throw WorkerJson.invalid();
                yield selected;
            }
            default -> throw WorkerJson.invalid();
        };
        return graph(snapshot, sourceKind, capability, "JDBC_SINK");
    }

    static Graph graph(JsonNode snapshot, String sourceKind, String capability, String sinkKind) throws IOException {
        WorkerJson.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        if (WorkerJson.integer(snapshot, "protocolVersion", 2, 2) != 2
                || !capability.equals(WorkerJson.text(snapshot, "capabilityVersion", 64, false))) throw WorkerJson.invalid();
        JsonNode definition = WorkerJson.object(snapshot, "definition");
        QualityCapability.bind(capability, definition);
        WorkerJson.fieldsWithParameters(definition, "protocolVersion", "nodes", "edges");
        if (WorkerJson.integer(definition, "protocolVersion", 2, 2) != 2) throw WorkerJson.invalid();
        WorkerJson.fields(WorkerJson.object(snapshot, "plan"), "source", "sink", "steps", "outputFields", "mappings", "budgets");
        Map<String, JsonNode> nodes = new HashMap<>();
        JsonNode source = null;
        JsonNode sink = null;
        boolean fileJdbcChain = "FILE_SOURCE".equals(sourceKind) && "JDBC_SINK".equals(sinkKind);
        // A stateful capability inherits every earlier operator but requires its own buffered node
        // instead of the v4 advanced-operator requirement.
        boolean advanced = advanced(capability);
        boolean requiresAdvanced = advanced && !stateful(capability);
        boolean extended = "JDBC_SINK".equals(sinkKind) && ("HTTP_SOURCE".equals(sourceKind) && "http-chain-v2".equals(HttpRetryContract.baseCapability(capability))
                || "JDBC_SOURCE".equals(sourceKind) && ("jdbc-chain-v2".equals(capability)
                        || "jdbc-query-chain-v2".equals(capability)))
                || "FILE_SINK".equals(sinkKind) && ("JDBC_SOURCE".equals(sourceKind) && JdbcFileOutputSnapshotPlan.valueTransforms(capability)
                || ("FILE_SOURCE".equals(sourceKind) || "HTTP_SOURCE".equals(sourceKind)) && FileOutputSnapshotPlan.valueTransforms(capability));
        boolean stringEnabled = ("file-chain-v2".equals(capability) || "file-chain-v3".equals(capability))
                && fileJdbcChain || extended || advanced;
        boolean numberEnabled = "file-chain-v3".equals(capability) && fileJdbcChain || extended || advanced;
        boolean statefulEnabled = stateful(capability) && "JDBC_SINK".equals(sinkKind);
        boolean hasString = false;
        boolean hasNumber = false;
        boolean hasAdvanced = false;
        boolean hasStateful = false;
        String writeMode = "INSERT";
        boolean deleteFlag = false;
        for (JsonNode node : WorkerJson.array(definition, "nodes", 3, 18)) {
            WorkerJson.fields(node, "id", "kind", "config");
            String id = SnapshotPlan.nodeId(node, "id");
            String kind = WorkerJson.text(node, "kind", 32, false);
            JsonNode config = WorkerJson.object(node, "config");
            if (nodes.put(id, node) != null) throw WorkerJson.invalid();
            if (sourceKind.equals(kind)) {
                if (source != null) throw WorkerJson.invalid();
                source = node;
                switch (kind) {
                    case "FILE_SOURCE" -> {
                        WorkerJson.fields(config, "assetId", "format", "fields");
                        if (!WorkerJson.text(config, "assetId", 36, false).matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw WorkerJson.invalid();
                        FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                        RecordSnapshotSupport.fields(WorkerJson.array(config, "fields", 1, 256));
                    }
                    case "HTTP_SOURCE" -> {
                        WorkerJson.allowed(config, "url", "format", "fields", "maxBytes", "maxPages", "retry", "secretRef", "authType", "authHeader");
                        HttpRetryContract.maxRetries(config, capability);
                        HttpEndpointPolicy.canonicalUrl(WorkerJson.text(config, "url", HttpEndpointPolicy.MAX_URL_LENGTH, false));
                        FileRecordSource.Format.valueOf(WorkerJson.text(config, "format", 32, false));
                        WorkerJson.integer(config, "maxBytes", 1, RecordFileLimits.MAX_BYTES);
                        SnapshotPlan.optionalInteger(config, "maxPages", 1, 1, 100);
                        RecordSnapshotSupport.fields(WorkerJson.array(config, "fields", 1, 256));
                    }
                    case "JDBC_SOURCE" -> {
                        if (queryChain(capability)) {
                            WorkerJson.fieldsWithBinding(config, "sourceMode", "querySql");
                            if (!"QUERY".equals(WorkerJson.text(config, "sourceMode", 16, false))) throw WorkerJson.invalid();
                            WorkerJson.text(config, "querySql", 16384, false);
                        } else {
                            WorkerJson.allowed(config, "dataSourceId", "dataSourceRef", "schema", "table", "whereCondition",
                                    "deleteFlagColumn", "sourceMode", "watermarkMode", "watermarkColumns");
                            boolean incremental = config.has("watermarkMode") || config.has("watermarkColumns");
                            if (incremental && !"jdbc-chain-v5-watermark-v1".equals(capability)
                                    && !"jdbc-chain-v6-upsert-v1".equals(capability)) throw WorkerJson.invalid();
                            if (config.has("sourceMode") && !"TABLE".equals(WorkerJson.text(config, "sourceMode", 16, false))) throw WorkerJson.invalid();
                            WorkerJson.bindingId(config);
                            WorkerJson.identifier(config, "schema", true);
                            WorkerJson.identifier(config, "table", false);
                            if (config.has("whereCondition")) WorkerJson.text(config, "whereCondition", 1024, true);
                            if (config.has("deleteFlagColumn")) {
                                WorkerJson.identifier(config, "deleteFlagColumn", false);
                                deleteFlag = true;
                            }
                        }
                    }
                    default -> throw WorkerJson.invalid();
                }
            } else if (sinkKind.equals(kind)) {
                if (sink != null) throw WorkerJson.invalid();
                sink = node;
                if ("JDBC_SINK".equals(sinkKind)) {
                    JdbcSinkContract.configFields(config, false);
                    WorkerJson.bindingId(config);
                    WorkerJson.identifier(config, "schema", true);
                    WorkerJson.identifier(config, "table", false);
                    if (config.has("writeMode")) {
                        String mode = WorkerJson.text(config, "writeMode", 16, false);
                        if (!Set.of("INSERT", "UPSERT", "DELETE_MARKED").contains(mode)) throw WorkerJson.invalid();
                        writeMode = mode;
                    }
                    SnapshotPlan.optionalInteger(config, "batchSize", 200, 1, 500);
                    SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, 100_000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576);
                } else if ("FILE_SINK".equals(sinkKind)) {
                    WorkerJson.allowed(config, "format", "maxRows", "timeoutSeconds", "maxValueBytes", "maxBytes");
                    String format = WorkerJson.text(config, "format", 16, false);
                    if (JdbcFileOutputSnapshotPlan.supports(capability)) {
                        JdbcFileOutputSnapshotPlan.outputFormat(capability, format);
                    } else {
                        FileOutputSnapshotPlan.outputFormat(capability, format);
                    }
                    SnapshotPlan.optionalInteger(config, "maxRows", 10_000, 1, 100_000);
                    SnapshotPlan.optionalInteger(config, "timeoutSeconds", 300, 1, 600);
                    SnapshotPlan.optionalInteger(config, "maxValueBytes", 65_536, 1024, 1_048_576);
                    SnapshotPlan.optionalInteger(config, "maxBytes", 67_108_864, 8L * 1024 * 1024, 64L * 1024 * 1024);
                } else throw WorkerJson.invalid();
            } else if ("STRING".equals(kind) && stringEnabled) {
                hasString = true;
            } else if ("NUMBER".equals(kind) && numberEnabled) {
                hasNumber = true;
            } else if (advanced && Set.of("TEXT", "DATE", "ASSERT").contains(kind)) {
                hasAdvanced = true;
            } else if (Set.of("SORT", "DEDUP", "GROUP_BY").contains(kind)) {
                // FILE_SINK graphs and every older capability must reject these operators outright.
                if (!statefulEnabled) throw WorkerJson.invalid();
                hasStateful = true;
            } else if (!Set.of("MAP", "FILTER", "TYPE_CAST", "NULL_POLICY").contains(kind)) {
                throw WorkerJson.invalid();
            }
        }
        // EXP-13B: a non-INSERT write mode and the delete flag exist only under the upsert capability.
        boolean upsertCapability = "jdbc-chain-v6-upsert-v1".equals(capability);
        if ((!"INSERT".equals(writeMode) || deleteFlag) && !upsertCapability) throw WorkerJson.invalid();
        if ("DELETE_MARKED".equals(writeMode) != deleteFlag) throw WorkerJson.invalid();
        if (source == null || sink == null
                || statefulEnabled != hasStateful
                // The stateful capability inherits the advanced operator set without requiring one.
                || requiresAdvanced && !hasAdvanced
                || extended && !advanced && !hasString && !hasNumber
                || "file-chain-v2".equals(capability) && !hasString
                || "file-chain-v3".equals(capability) && !hasNumber
                || "file-chain-v1".equals(capability) && (hasString || hasNumber)) throw WorkerJson.invalid();
        String sourceId = SnapshotPlan.nodeId(source, "id");
        String sinkId = SnapshotPlan.nodeId(sink, "id");
        Map<String, String> next = new HashMap<>();
        Map<String, String> previous = new HashMap<>();
        Set<String> edgeIds = new HashSet<>();
        ArrayNode edges = WorkerJson.array(definition, "edges", 2, 17);
        if (edges.size() != nodes.size() - 1) throw WorkerJson.invalid();
        for (JsonNode edge : edges) {
            WorkerJson.fields(edge, "id", "source", "sourcePort", "target", "targetPort");
            String from = WorkerJson.text(edge, "source", 128, false);
            String to = WorkerJson.text(edge, "target", 128, false);
            if (!edgeIds.add(SnapshotPlan.nodeId(edge, "id")) || !nodes.containsKey(from) || !nodes.containsKey(to)
                    || from.equals(to) || !"out".equals(WorkerJson.text(edge, "sourcePort", 16, false))
                    || !"in".equals(WorkerJson.text(edge, "targetPort", 16, false))
                    || next.put(from, to) != null || previous.put(to, from) != null) throw WorkerJson.invalid();
        }
        if (previous.containsKey(sourceId) || next.containsKey(sinkId)) throw WorkerJson.invalid();
        List<String> ordered = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String current = sourceId;
        while (!sinkId.equals(current)) {
            if (!visited.add(current)) throw WorkerJson.invalid();
            String following = next.get(current);
            if (following == null) throw WorkerJson.invalid();
            if (!sinkId.equals(following)) ordered.add(following);
            current = following;
        }
        if (!visited.add(current) || visited.size() != nodes.size() || ordered.isEmpty() || ordered.size() > 16) throw WorkerJson.invalid();
        return new Graph(Map.copyOf(nodes), source, sink, List.copyOf(ordered), QualityCapability.enabled(capability),
                statefulEnabled);
    }

    static TransformChain transform(Graph graph, JsonNode plan, ArrayNode sourceFields) throws IOException {
        ArrayNode steps = WorkerJson.array(plan, "steps", 1, 16);
        if (graph.stepIds().size() != steps.size()) throw WorkerJson.invalid();
        for (int i = 0; i < steps.size(); i++) {
            JsonNode step = steps.get(i);
            WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
            JsonNode stage = graph.nodes().get(graph.stepIds().get(i));
            if (!graph.stepIds().get(i).equals(WorkerJson.text(step, "nodeId", 128, false))
                    || !WorkerJson.text(stage, "kind", 32, false).equals(WorkerJson.text(step, "kind", 32, false))
                    || !stage.get("config").equals(step.get("config"))) throw WorkerJson.invalid();
        }
        int maxValueBytes = (int) SnapshotPlan.optionalInteger(graph.sink().get("config"), "maxValueBytes", 65_536, 1024, 1_048_576);
        TransformChain transform = graph.statefulEnabled()
                ? TransformChain.compileQuality(sourceFields, steps, maxValueBytes, true)
                : graph.qualityEnabled() ? TransformChain.compileQuality(sourceFields, steps, maxValueBytes)
                : TransformChain.compile(sourceFields, steps, maxValueBytes);
        ArrayNode outputFields = WorkerJson.array(plan, "outputFields", 1, 256);
        if (!transform.outputFields().equals(outputFields)) throw WorkerJson.invalid();
        ArrayNode mappings = WorkerJson.array(plan, "mappings", 1, 256);
        ArrayNode expected = WorkerJson.JSON.createArrayNode();
        for (JsonNode field : outputFields) {
            String name = WorkerJson.text(field, "name", 128, false);
            expected.addObject().put("source", name).put("target", name);
        }
        if (!expected.equals(mappings)) throw WorkerJson.invalid();
        return transform;
    }
}
