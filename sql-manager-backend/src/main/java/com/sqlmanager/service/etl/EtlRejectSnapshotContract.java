package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Both dedicated REJECT routes bind a separate destination and a single primary sink. */
final class EtlRejectSnapshotContract {
    static final String CAPABILITY = "file-output-v9-quality-reject-v1";
    static final String JDBC_CAPABILITY = "file-jdbc-quality-reject-v1";
    static final String BUDGET_POLICY = "server-reject-budget-v1";
    private EtlRejectSnapshotContract() { }

    static boolean jdbc(String capability) { return JDBC_CAPABILITY.equals(capability); }
    static boolean supports(String capability) { return CAPABILITY.equals(capability) || jdbc(capability); }

    /** Only for a graph already validated by validateDefinition (including quality and topology). */
    static String capability(JsonNode graph) {
        return unique(graph, "JDBC_SINK") == null ? CAPABILITY : JDBC_CAPABILITY;
    }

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
            JsonNode source = unique(definition, "FILE_SOURCE"), guard = unique(definition, "ASSERT");
            JsonNode jdbcSink = unique(definition, "JDBC_SINK");
            String sinkKind = jdbcSink == null ? "FILE_SINK" : "JDBC_SINK";
            JsonNode sink = unique(definition, sinkKind);
            if (source == null || guard == null || sink == null
                    || (jdbcSink == null ? !"NDJSON".equals(sink.at("/config/format").asText())
                            : !"INSERT".equals(sink.at("/config/writeMode").asText("INSERT")))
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
                    (int) unique(validated, sinkKind).at("/config/maxValueBytes").longValue());
            return (ObjectNode) EtlGraphContract.canonical(validated);
        } catch (EtlGraphContract.ContractException parameter) {
            // A parameter schema defect keeps its precise code; only topology defects collapse here.
            if (parameter.getCode().startsWith("ETL_PARAMETER_")) throw parameter;
            throw invalid();
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static ObjectNode compile(JsonNode definition, ObjectNode source, String storage) {
        return compile(definition, source, storage, null);
    }

    static ObjectNode compile(JsonNode definition, ObjectNode source, String storage, ObjectNode inspectedSink) {
        ObjectNode graph = validateDefinition(definition);
        boolean jdbc = inspectedSink != null;
        JsonNode guard = unique(graph, "ASSERT"), sinkNode = unique(graph, jdbc ? "JDBC_SINK" : "FILE_SINK");
        if (sinkNode == null) throw invalid();
        ArrayNode fields = (ArrayNode) source.get("fields");
        ObjectNode snapshot = object().put("protocolVersion", 2).put("capabilityVersion", jdbc ? JDBC_CAPABILITY : CAPABILITY);
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", source.deepCopy());
        ArrayNode references = snapshot.putArray("connections"), targets = snapshot.putArray("targetKeys");
        ArrayNode mappings = EtlChainPlanner.identityMappings(fields);
        if (jdbc) {
            validateAcceptedMappings(guard, source, inspectedSink, mappings);
            plan.set("sink", inspectedSink.deepCopy());
            long id = inspectedSink.path("connectionId").longValue();
            references.addObject().put("id", id).put("configurationHash", inspectedSink.path("configurationHash").asText())
                    .put("credentialRef", "datasource:" + id);
            targets.add(inspectedSink.path("tableIdentity").asText());
        } else {
            plan.putObject("sink").put("nodeId", sinkNode.get("id").textValue())
                    .put("format", "NDJSON").put("storageIdentity", storage);
        }
        targets.add(EtlFileOutputContract.targetKey(storage));
        plan.putArray("steps").add(EtlChainPlanner.step(guard, fields,
                (int) sinkNode.at("/config/maxValueBytes").longValue()));
        plan.set("outputFields", fields.deepCopy());
        plan.set("mappings", mappings);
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
            boolean jdbc = jdbc(snapshot.path("capabilityVersion").asText());
            JsonNode sink = unique(graph, jdbc ? "JDBC_SINK" : "FILE_SINK");
            if (sink == null) throw invalid();
            ObjectNode expected = EtlChainPlanner.step(guard, fields, sink.at("/config/maxValueBytes").intValue());
            if (!plan.path("steps").isArray() || plan.get("steps").size() != 1
                    || !same(expected, plan.get("steps").get(0))) throw invalid();
            // This private view reuses all old file binding/graph/schema checks. It is never
            // returned or passed to an executor; the public old validator still rejects REJECT.
            ObjectNode view = snapshot.deepCopy();
            view.put("capabilityVersion", jdbc ? "file-chain-v4-quality-v1" : "file-output-v9-quality-v1");
            ((ObjectNode) view.get("plan")).remove("reject");
            ((ObjectNode) unique(view.get("definition"), "ASSERT").at("/config/quality")).put("action", "DROP");
            ((ObjectNode) view.at("/plan/steps/0/config/quality")).put("action", "DROP");
            JsonNode reject = plan.get("reject");
            if (jdbc) {
                String storage = EtlFileOutputContract.lowerHash(reject, "storageIdentity");
                JsonNode keys = view.get("targetKeys");
                if (!keys.isArray() || keys.size() != 2 || !EtlFileOutputContract.targetKey(storage).equals(keys.get(1).textValue())
                        || storage.equals(plan.at("/source/storageIdentity").textValue()) || keys.get(0).equals(keys.get(1))) throw invalid();
                ((ArrayNode) keys).remove(1); // The original snapshot must keep both reservations.
                EtlChainPlanner.validateSnapshot(view);
                validateJdbcSink(plan, guard);
            } else {
                EtlFileOutputContract.validateSnapshot(view);
                if (!plan.at("/sink/storageIdentity").equals(reject.get("storageIdentity"))) throw invalid();
            }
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
                    || !BUDGET_POLICY.equals(EtlGraphContract.text(reject, "budgetPolicy", 64, false))) throw invalid();
            Integer index = fieldIndex(guard, fields);
            if (index == null ? reject.get("fieldIndex") == null || !reject.get("fieldIndex").isNull()
                    : EtlGraphContract.integer(reject, "fieldIndex", 0, fields.size() - 1) != index) throw invalid();
            budget(reject.get("budget"));
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    private static void validateJdbcSink(JsonNode plan, JsonNode guard) {
        JsonNode sink = plan.get("sink");
        EtlGraphContract.fields(sink, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema",
                "table", "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion",
                "columns", "primaryKeys");
        boolean mysql = "MYSQL".equals(sink.path("dialect").asText());
        if (sink.size() != 14 || (!mysql && !"POSTGRESQL".equals(sink.path("dialect").asText()))
                || !"INSERT".equals(plan.at("/budgets/writeMode").asText())
                || !sink.path("columns").isArray() || !sink.path("primaryKeys").isArray()) throw invalid();
        int major = mysql ? 8 : 16;
        EtlGraphContract.integer(sink, "serverMajorVersion", major, major);
        String catalog = EtlGraphContract.identifier(sink, "catalog", false);
        String schema = EtlGraphContract.identifier(sink, "schema", mysql);
        if (mysql && !schema.isEmpty()) throw invalid();
        String namespace = mysql ? catalog : catalog + "\0" + schema;
        String table = EtlGraphContract.identifier(sink, "table", false);
        String prefix = "jdbc-target-v1\0" + EtlFileOutputContract.lowerHash(sink, "serverIdentity") + "\0";
        String qualified = namespace + "\0" + table;
        String identity = EtlFileOutputContract.lowerHash(sink, "tableIdentity");
        if (!identity.equals(EtlJdbcCompiler.hash(prefix + qualified))
                && !(mysql && identity.equals(EtlJdbcCompiler.hash(prefix + qualified.toLowerCase(java.util.Locale.ROOT))))) throw invalid();
        validateAcceptedMappings(guard, (ObjectNode) plan.get("source"), (ObjectNode) sink, (ArrayNode) plan.get("mappings"));
    }

    // Both callers have validated the single ASSERT and the identity mappings. This proof
    // belongs only to the accepted branch; the source and rejected records remain nullable.
    private static void validateAcceptedMappings(JsonNode guard, ObjectNode source, ObjectNode sink, ArrayNode mappings) {
        EtlJdbcCompiler.validateRecordMappings(source, sink, mappings, acceptedNonNull(guard));
    }

    static String acceptedNonNull(JsonNode guard) {
        JsonNode predicate = guard.at("/config/predicate");
        return "REJECT".equals(guard.at("/config/quality/action").textValue())
                && predicate.size() == 2 && "IS_NOT_NULL".equals(predicate.path("op").textValue())
                ? predicate.path("field").textValue() : null;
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
