package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Compiles a strictly read-only PreviewSnapshot (zero targetKeys, zero sink credentials)
 * for a selected source or linear transform node up to targetNodeId.
 */
@Component
public class EtlPreviewCompiler {
    private static final Set<String> SUPPORTED_Capabilities = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "file-preview-v1", "http-preview-v1", "http-preview-v1-retry-v1", "jdbc-preview-v1")));
    private static final Set<String> STEP_KINDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING", "NUMBER", "TEXT", "DATE", "ASSERT")));

    static final class CompiledPreview {
        final ObjectNode snapshot;
        final String snapshotHash;
        final String capabilityVersion;
        final String sourceKind;
        final String targetNodeId;
        final ObjectNode budgets;
        final ArrayNode outputFields;
        final Map<String, String> prefixNodes;
        final int maxReadRows;
        final int maxSampleRows;
        final int maxValueBytes;
        final int maxSampleTotalBytes;
        final int maxHttpPages;
        final int timeoutSeconds;

        CompiledPreview(ObjectNode snapshot, String capabilityVersion, String sourceKind, String targetNodeId,
                        ObjectNode budgets, ArrayNode outputFields, Map<String, String> prefixNodes) {
            this.snapshot = snapshot;
            this.snapshotHash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
            this.capabilityVersion = capabilityVersion;
            this.sourceKind = sourceKind;
            this.targetNodeId = targetNodeId;
            this.budgets = budgets.deepCopy();
            this.outputFields = outputFields.deepCopy();
            this.prefixNodes = Collections.unmodifiableMap(new LinkedHashMap<>(prefixNodes));
            this.maxReadRows = budgets.get("maxReadRows").intValue();
            this.maxSampleRows = budgets.get("maxSampleRows").intValue();
            this.maxValueBytes = budgets.get("maxValueBytes").intValue();
            this.maxSampleTotalBytes = budgets.get("maxSampleTotalBytes").intValue();
            this.maxHttpPages = budgets.get("maxHttpPages").intValue();
            this.timeoutSeconds = budgets.get("timeoutSeconds").intValue();
        }
    }

    private final EtlJdbcCompiler compiler;
    private final RuntimeExecutionGate gate;

    public EtlPreviewCompiler(EtlJdbcCompiler compiler, RuntimeExecutionGate gate) {
        this.compiler = compiler;
        this.gate = gate;
    }

    public static boolean supports(String capability) {
        return SUPPORTED_Capabilities.contains(capability);
    }

    public ObjectNode validateDraftSummary(JsonNode definition) {
        gate.assertReady();
        ObjectNode report = JsonNodeFactory.instance.objectNode();
        if (definition == null || !definition.isObject()) {
            report.put("valid", false);
            report.put("errorCode", "ETL_INVALID_DEFINITION");
            return report;
        }
        try {
            ObjectNode validated = EtlGraphContract.validate(definition);
            int protocolVersion = validated.path("protocolVersion").asInt(1);
            ArrayNode nodes = validated.withArray("nodes");
            ArrayNode edges = validated.withArray("edges");
            String mode = protocolVersion == EtlChainContract.PROTOCOL_VERSION && EtlDagContract.applies(validated)
                    ? "DAG"
                    : protocolVersion == EtlChainContract.PROTOCOL_VERSION ? "CHAIN" : "LEGACY";
            report.put("valid", true);
            report.put("protocolVersion", protocolVersion);
            report.put("mode", mode);
            report.put("nodeCount", nodes.size());
            report.put("edgeCount", edges.size());
            if ("DAG".equals(mode)) {
                report.put("capability", EtlDagPlanner.capability(validated));
            } else if ("CHAIN".equals(mode)) {
                report.put("capability", EtlRejectSnapshotContract.applies(validated)
                        ? EtlRejectSnapshotContract.capability(validated) : EtlChainPlanner.capability(validated));
            }
            ArrayNode nodeIds = report.putArray("nodeIds");
            for (JsonNode node : nodes) {
                nodeIds.add(node.path("id").asText());
            }
            return report;
        } catch (EtlGraphContract.ContractException ex) {
            report.put("valid", false);
            report.put("errorCode", ex.getCode());
            return report;
        } catch (EtlFlowException ex) {
            report.put("valid", false);
            report.put("errorCode", ex.getCode());
            return report;
        }
    }

    public ObjectNode compileSummary(JsonNode definition, String nodeId, JsonNode rawBudgets) {
        CompiledPreview compiled = compile(definition, nodeId, rawBudgets);
        ObjectNode summary = JsonNodeFactory.instance.objectNode();
        summary.put("capabilityVersion", compiled.capabilityVersion);
        summary.put("sourceKind", compiled.sourceKind);
        summary.put("targetNodeId", compiled.targetNodeId);
        summary.put("snapshotHash", compiled.snapshotHash);
        summary.set("budgets", compiled.budgets.deepCopy());
        summary.set("outputFields", compiled.outputFields.deepCopy());
        ObjectNode prefix = summary.putObject("prefixNodes");
        for (Map.Entry<String, String> entry : compiled.prefixNodes.entrySet()) {
            prefix.put(entry.getKey(), entry.getValue());
        }
        return summary;
    }

    public CompiledPreview compile(JsonNode definition, String nodeId, JsonNode rawBudgets) {
        gate.assertReady();
        if (nodeId == null || nodeId.trim().isEmpty() || !nodeId.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")) {
            throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
        }
        ObjectNode budgets = parseBudgets(rawBudgets);
        ObjectNode graph = EtlGraphContract.validate(definition);
        if (graph.get("protocolVersion").intValue() == EtlChainContract.PROTOCOL_VERSION && EtlDagContract.applies(graph)) {
            // EXP-11D: a v6 multi-sink flow has no single preview target.
            if (EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(EtlDagPlanner.capability(graph))) {
                throw new EtlFlowException("ETL_MULTI_SINK_UNAVAILABLE", 422);
            }
            throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
        }

        Map<String, JsonNode> nodes = new LinkedHashMap<>();
        JsonNode sourceNode = null;
        JsonNode sinkNode = null;
        for (JsonNode node : graph.withArray("nodes")) {
            String id = node.path("id").asText();
            String kind = node.path("kind").asText();
            nodes.put(id, node);
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) {
                sourceNode = node;
            } else if ("JDBC_SINK".equals(kind) || "FILE_SINK".equals(kind)) {
                sinkNode = node;
            } else if (!STEP_KINDS.contains(kind)) {
                throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
            }
        }
        if (sourceNode == null || sinkNode == null) {
            throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
        }
        String sourceId = sourceNode.get("id").textValue();
        String sinkId = sinkNode.get("id").textValue();
        if (sinkId.equals(nodeId) || !nodes.containsKey(nodeId)) {
            throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
        }

        Map<String, String> next = new LinkedHashMap<>();
        for (JsonNode edge : graph.withArray("edges")) {
            next.put(edge.get("source").textValue(), edge.get("target").textValue());
        }

        List<JsonNode> prefixStepNodes = new ArrayList<>();
        String current = sourceId;
        boolean reached = sourceId.equals(nodeId);
        Set<String> visited = new HashSet<>();
        while (!sinkId.equals(current)) {
            if (!visited.add(current)) throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
            String following = next.get(current);
            if (following == null) throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
            if (!sinkId.equals(following) && !reached) {
                JsonNode stepNode = nodes.get(following);
                if (stepNode == null) throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
                if ("ASSERT".equals(stepNode.path("kind").asText())
                        && "REJECT".equals(stepNode.path("config").path("quality").path("action").asText())) {
                    throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);
                }
                prefixStepNodes.add(stepNode);
                if (following.equals(nodeId)) reached = true;
            }
            current = following;
        }
        if (!reached) throw new EtlFlowException("ETL_PREVIEW_NODE_UNSUPPORTED", 422);

        String sourceKind = sourceNode.get("kind").textValue();
        Map<Long, String> references = new TreeMap<>();
        ObjectNode frozenSource;
        if ("FILE_SOURCE".equals(sourceKind)) {
            frozenSource = compiler.inspectFile(sourceNode);
        } else if ("HTTP_SOURCE".equals(sourceKind)) {
            if (sourceNode.path("config").has("retry")) {
                EtlHttpRetryContract.validate(sourceNode.path("config").get("retry"));
            }
            frozenSource = compiler.inspectHttp(sourceNode);
        } else {
            if ("QUERY".equals(sourceNode.path("config").path("sourceMode").asText())) {
                // jdbc-preview-v1 has no sealed run values or query descriptor. Never preview as a table.
                throw new EtlFlowException("ETL_QUERY_PREVIEW_UNSUPPORTED", 422);
            }
            frozenSource = compiler.inspect(sourceNode, false, references);
            compiler.validatePredicate(frozenSource, sourceNode.get("config"),
                    EtlChainPlanner.identityMappings(EtlChainPlanner.jdbcFields(frozenSource)));
        }

        ArrayNode currentFields = "JDBC_SOURCE".equals(sourceKind)
                ? EtlChainPlanner.jdbcFields(frozenSource)
                : EtlFileSchema.validateFields(sourceNode.get("config").get("fields")).deepCopy();
        int maxValueBytes = budgets.get("maxValueBytes").intValue();
        ArrayNode compiledSteps = JsonNodeFactory.instance.arrayNode();
        Map<String, String> prefixIdentities = new LinkedHashMap<>();
        prefixIdentities.put(sourceId, sourceKind);

        for (JsonNode stepNode : prefixStepNodes) {
            String stepKind = stepNode.get("kind").textValue();
            EtlChainContract.config(stepKind, stepNode.get("config"));
            ObjectNode step = EtlChainPlanner.step(stepNode, currentFields, maxValueBytes);
            compiledSteps.add(step);
            currentFields = (ArrayNode) step.get("outputFields");
            prefixIdentities.put(stepNode.get("id").textValue(), stepKind);
        }

        String capability = "FILE_SOURCE".equals(sourceKind) ? "file-preview-v1"
                : "JDBC_SOURCE".equals(sourceKind) ? "jdbc-preview-v1"
                : sourceNode.path("config").has("retry") ? "http-preview-v1-retry-v1" : "http-preview-v1";

        ObjectNode plan = JsonNodeFactory.instance.objectNode();
        plan.set("source", frozenSource);
        plan.put("targetNodeId", nodeId);
        plan.set("steps", compiledSteps);
        plan.set("outputFields", currentFields.deepCopy());
        plan.set("budgets", budgets);

        ObjectNode snapshot = JsonNodeFactory.instance.objectNode()
                .put("protocolVersion", 2)
                .put("capabilityVersion", capability);
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode connections = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            connections.addObject().put("id", ref.getKey())
                    .put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        snapshot.putArray("targetKeys");
        ObjectNode canonical = (ObjectNode) EtlGraphContract.canonical(snapshot);
        gate.assertReady();
        return new CompiledPreview(canonical, capability, sourceKind, nodeId, budgets, currentFields, prefixIdentities);
    }

    static ObjectNode parseBudgets(JsonNode raw) {
        ObjectNode result = JsonNodeFactory.instance.objectNode()
                .put("maxReadRows", 200)
                .put("maxSampleRows", 20)
                .put("maxValueBytes", 16384)
                .put("maxSampleTotalBytes", 131072)
                .put("maxHttpPages", 2)
                .put("timeoutSeconds", 10);
        if (raw == null) return result;
        if (!raw.isObject()) throw new EtlFlowException("ETL_PREVIEW_BUDGET_INVALID", 422);
        try {
            EtlGraphContract.fields(raw, "maxReadRows", "maxSampleRows", "maxValueBytes",
                    "maxSampleTotalBytes", "maxHttpPages", "timeoutSeconds");
            if (raw.has("maxReadRows")) result.put("maxReadRows", (int) EtlGraphContract.integer(raw, "maxReadRows", 1, 1000));
            if (raw.has("maxSampleRows")) result.put("maxSampleRows", (int) EtlGraphContract.integer(raw, "maxSampleRows", 1, 100));
            if (raw.has("maxValueBytes")) result.put("maxValueBytes", (int) EtlGraphContract.integer(raw, "maxValueBytes", 1024, 65536));
            if (raw.has("maxSampleTotalBytes")) result.put("maxSampleTotalBytes", (int) EtlGraphContract.integer(raw, "maxSampleTotalBytes", 4096, 131072));
            if (raw.has("maxHttpPages")) result.put("maxHttpPages", (int) EtlGraphContract.integer(raw, "maxHttpPages", 1, 5));
            if (raw.has("timeoutSeconds")) result.put("timeoutSeconds", (int) EtlGraphContract.integer(raw, "timeoutSeconds", 1, 30));
        } catch (EtlGraphContract.ContractException invalid) {
            throw new EtlFlowException("ETL_PREVIEW_BUDGET_INVALID", 422);
        }
        return result;
    }
}
