package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Frozen prerequisite for a separate rejection destination. Runtime admission remains closed. */
final class EtlRejectSnapshotContract {
    static final String CAPABILITY = "file-output-v9-quality-reject-v1";
    static final String BUDGET_POLICY = "server-reject-budget-v1";
    private EtlRejectSnapshotContract() { }

    static boolean supports(String capability) { return CAPABILITY.equals(capability); }

    static boolean applies(JsonNode definition) {
        for (JsonNode node : definition.path("nodes")) {
            if ("REJECT".equals(node.at("/config/quality/action").asText())) return true;
        }
        return false;
    }

    static ObjectNode validateDefinition(JsonNode definition) {
        try {
            EtlGraphContract.fields(definition, EtlParameterContract.definitionFields());
            EtlParameterContract.validateSchema(definition);
            if (definition.size() != (definition.has(EtlParameterContract.FIELD) ? 4 : 3)
                    || EtlGraphContract.integer(definition, "protocolVersion", 2, 2) != 2
                    || !definition.path("nodes").isArray() || definition.get("nodes").size() != 3
                    || !definition.path("edges").isArray() || definition.get("edges").size() != 2) throw invalid();
            JsonNode source = unique(definition, "FILE_SOURCE"), guard = unique(definition, "ASSERT"), sink = unique(definition, "FILE_SINK");
            if (source == null || guard == null || sink == null || !"NDJSON".equals(sink.at("/config/format").asText())
                    || !"REJECT".equals(guard.at("/config/quality/action").asText())) throw invalid();
            // Only this exact topology can use the local DROP validation view. The original
            // REJECT quality (including both thresholds) is validated and preserved separately.
            JsonNode quality = guard.at("/config/quality");
            EtlGraphContract.fields(quality, "action", "maxFailures", "maxFailureRatioBps");
            if (quality.has("maxFailures")) EtlGraphContract.integer(quality, "maxFailures", 0, Long.MAX_VALUE);
            if (quality.has("maxFailureRatioBps")) EtlGraphContract.integer(quality, "maxFailureRatioBps", 0, 10000);
            ObjectNode view = definition.deepCopy();
            ((ObjectNode) unique(view, "ASSERT").at("/config/quality")).put("action", "DROP");
            ObjectNode validated = EtlChainContract.validate(view);
            ((ObjectNode) unique(validated, "ASSERT").get("config")).set("quality", quality.deepCopy());
            ArrayNode fields = (ArrayNode) source.at("/config/fields");
            EtlChainPlanner.step(unique(validated, "ASSERT"), fields,
                    (int) unique(validated, "FILE_SINK").at("/config/maxValueBytes").longValue());
            return (ObjectNode) EtlGraphContract.canonical(validated);
        } catch (EtlGraphContract.ContractException parameter) {
            // A parameter schema defect keeps its precise code; only topology defects collapse here.
            if (parameter.getCode().startsWith("ETL_PARAMETER_")) throw parameter;
            throw invalid();
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static ObjectNode compile(JsonNode definition, ObjectNode source, String storage) {
        ObjectNode graph = validateDefinition(definition);
        JsonNode guard = unique(graph, "ASSERT"), sinkNode = unique(graph, "FILE_SINK");
        ArrayNode fields = (ArrayNode) source.get("fields");
        ObjectNode snapshot = object().put("protocolVersion", 2).put("capabilityVersion", CAPABILITY);
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", source.deepCopy());
        plan.putObject("sink").put("nodeId", sinkNode.get("id").textValue())
                .put("format", "NDJSON").put("storageIdentity", storage);
        plan.putArray("steps").add(EtlChainPlanner.step(guard, fields,
                (int) sinkNode.at("/config/maxValueBytes").longValue()));
        plan.set("outputFields", fields.deepCopy());
        plan.set("mappings", EtlChainPlanner.identityMappings(fields));
        plan.set("budgets", sinkNode.get("config").deepCopy());
        ObjectNode reject = plan.putObject("reject").put("schemaVersion", 1).put("role", "REJECT")
                .put("format", "NDJSON_ENVELOPE_V1").put("nodeId", guard.get("id").textValue()).put("ruleIndex", 0)
                .put("recordSchemaHash", EtlJdbcCompiler.hash(EtlGraphContract.canonical(fields).toString()))
                .put("storageIdentity", storage).put("budgetPolicy", BUDGET_POLICY);
        Integer index = fieldIndex(guard, fields);
        if (index == null) reject.putNull("fieldIndex"); else reject.put("fieldIndex", index);
        reject.set("recordFields", fields.deepCopy());
        // Server publication defaults are independent of the ASSERT failure threshold. Replay
        // reads these four frozen numbers; changing defaults must not change an existing Plan.
        reject.putObject("budget").put("maxRows", 10000L).put("maxBytes", 67108864L)
                .put("maxFieldBytes", 65536).put("maxEnvelopeBytes", 1048576);
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(EtlFileOutputContract.targetKey(storage));
        validateSnapshot(snapshot);
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }

    static void validateSnapshot(JsonNode snapshot) {
        try {
            EtlGraphContract.fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
            if (snapshot.size() != 6 || !supports(EtlGraphContract.text(snapshot, "capabilityVersion", 64, false))) throw invalid();
            ObjectNode graph = validateDefinition(snapshot.get("definition"));
            JsonNode plan = snapshot.get("plan");
            EtlGraphContract.fields(plan, "source", "sink", "steps", "outputFields", "mappings", "budgets", "reject");
            if (plan.size() != 7) throw invalid();
            JsonNode guard = unique(graph, "ASSERT");
            ArrayNode fields = (ArrayNode) plan.at("/source/fields");
            ObjectNode expected = EtlChainPlanner.step(guard, fields,
                    (int) unique(graph, "FILE_SINK").at("/config/maxValueBytes").longValue());
            if (!plan.path("steps").isArray() || plan.get("steps").size() != 1
                    || !same(expected, plan.get("steps").get(0))) throw invalid();
            // This private view reuses all old file binding/graph/schema checks. It is never
            // returned or passed to an executor; the public old validator still rejects REJECT.
            ObjectNode view = snapshot.deepCopy();
            view.put("capabilityVersion", "file-output-v9-quality-v1");
            ((ObjectNode) view.get("plan")).remove("reject");
            ((ObjectNode) unique(view.get("definition"), "ASSERT").at("/config/quality")).put("action", "DROP");
            ((ObjectNode) view.at("/plan/steps/0/config/quality")).put("action", "DROP");
            EtlFileOutputContract.validateSnapshot(view);
            JsonNode reject = plan.get("reject");
            EtlGraphContract.fields(reject, "schemaVersion", "role", "format", "nodeId", "ruleIndex", "fieldIndex",
                    "recordFields", "recordSchemaHash", "storageIdentity", "budgetPolicy", "budget");
            if (reject.size() != 11 || EtlGraphContract.integer(reject, "schemaVersion", 1, 1) != 1
                    || !"REJECT".equals(EtlGraphContract.text(reject, "role", 16, false))
                    || !"NDJSON_ENVELOPE_V1".equals(EtlGraphContract.text(reject, "format", 32, false))
                    || !guard.get("id").equals(reject.get("nodeId"))
                    || EtlGraphContract.integer(reject, "ruleIndex", 0, 0) != 0
                    || !same(fields, reject.get("recordFields"))
                    || !EtlJdbcCompiler.hash(EtlGraphContract.canonical(fields).toString()).equals(
                            EtlFileOutputContract.lowerHash(reject, "recordSchemaHash"))
                    || !plan.at("/sink/storageIdentity").equals(reject.get("storageIdentity"))
                    || !BUDGET_POLICY.equals(EtlGraphContract.text(reject, "budgetPolicy", 64, false))) throw invalid();
            Integer index = fieldIndex(guard, fields);
            if (index == null ? reject.get("fieldIndex") == null || !reject.get("fieldIndex").isNull()
                    : EtlGraphContract.integer(reject, "fieldIndex", 0, fields.size() - 1) != index) throw invalid();
            budget(reject.get("budget"));
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    /** The caller must obtain snapshot from the owning persisted version, not from a request. */
    static EtlRejectArtifactContract.Plan derive(JsonNode snapshot, String runId, long generation, String snapshotHash) {
        validateSnapshot(snapshot);
        if (!EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()).equals(snapshotHash)) throw invalid();
        JsonNode plan = snapshot.get("plan"), reject = plan.get("reject");
        return EtlRejectArtifactContract.plan(runId, generation, snapshotHash,
                EtlFileOutputContract.artifactId(runId, generation, snapshotHash, plan.at("/sink/nodeId").textValue()),
                reject.get("storageIdentity").textValue(), reject.get("nodeId").textValue(), 0,
                reject.get("fieldIndex").isNull() ? null : reject.get("fieldIndex").intValue(),
                (ArrayNode) reject.get("recordFields"), budget(reject.get("budget")));
    }

    private static ObjectNode budget(JsonNode budget) {
        EtlGraphContract.fields(budget, "maxRows", "maxBytes", "maxFieldBytes", "maxEnvelopeBytes");
        if (budget.size() != 4) throw invalid();
        long rows = EtlGraphContract.integer(budget, "maxRows", 0, 100000);
        long bytes = EtlGraphContract.integer(budget, "maxBytes", 1, 67108864);
        long field = EtlGraphContract.integer(budget, "maxFieldBytes", 1, 1048576);
        long envelope = EtlGraphContract.integer(budget, "maxEnvelopeBytes", 1, 8388608);
        if (field > envelope || envelope > bytes) throw invalid();
        return object().put("maxRows", rows).put("maxBytes", bytes).put("maxFieldBytes", field).put("maxEnvelopeBytes", envelope);
    }

    private static JsonNode unique(JsonNode graph, String kind) {
        JsonNode selected = null;
        for (JsonNode node : graph.path("nodes")) if (kind.equals(node.path("kind").asText())) {
            if (selected != null) throw invalid();
            selected = node;
        }
        return selected;
    }

    private static Integer fieldIndex(JsonNode guard, ArrayNode fields) {
        JsonNode name = guard.at("/config/predicate").get("field");
        if (name == null) return null; // Composite predicates report the rule, without a synthetic field.
        for (int i = 0; i < fields.size(); i++) if (fields.get(i).get("name").equals(name)) return i;
        throw invalid();
    }
    private static boolean same(JsonNode left, JsonNode right) {
        return left != null && right != null && EtlGraphContract.canonical(left).toString().equals(EtlGraphContract.canonical(right).toString());
    }
    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    private static EtlGraphContract.ContractException invalid() { return EtlGraphContract.invalid("ETL_REJECT_SNAPSHOT_INVALID"); }
}
