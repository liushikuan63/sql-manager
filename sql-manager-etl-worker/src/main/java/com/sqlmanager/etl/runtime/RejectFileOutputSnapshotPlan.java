package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;

/** Frozen FILE input and one primary sink. START stays closed until both roles are admitted. */
final class RejectFileOutputSnapshotPlan {
    static final String CAPABILITY = "file-output-v9-quality-reject-v1";
    static final String JDBC_CAPABILITY = "file-jdbc-quality-reject-v1";
    record JdbcTarget(SnapshotPlan.FrozenTable sink, RecordJdbcPlan records) { }

    // Created only after validating the dedicated REJECT topology, policy, step and transform.
    // Never tighten the source schema: the rejected branch must still encode the original nulls.
    static final class AcceptedRows {
        private final String nonNull;

        private AcceptedRows(JsonNode guard) {
            JsonNode predicate = guard.at("/config/predicate");
            nonNull = "REJECT".equals(guard.at("/config/quality/action").textValue())
                    && predicate.size() == 2 && "IS_NOT_NULL".equals(predicate.path("op").textValue())
                    ? predicate.path("field").textValue() : null;
        }

        boolean provesNonNull(String from, String to) { return from.equals(nonNull) && from.equals(to); }
    }

    private final JdbcTarget jdbc;
    private final ObjectNode snapshot;
    private final TransformChain transform;
    private final RejectArtifactPlan.Budget budget;
    private final FileOutputSnapshotPlan.FileInput input;
    private final FileArtifactExecutor.OutputSpec output;

    private RejectFileOutputSnapshotPlan(ObjectNode snapshot, TransformChain transform, RejectArtifactPlan.Budget budget,
                                         FileOutputSnapshotPlan.FileInput input, FileArtifactExecutor.OutputSpec output,
                                         JdbcTarget jdbc) {
        this.jdbc = jdbc;
        this.snapshot = snapshot.deepCopy();
        this.transform = transform;
        this.budget = budget;
        this.input = input;
        this.output = output;
    }

    static boolean supports(String capability) { return CAPABILITY.equals(capability) || JDBC_CAPABILITY.equals(capability); }

    static RejectFileOutputSnapshotPlan parse(JsonNode input) throws IOException {
        try {
            WorkerJson.fields(input, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
            if (!supports(WorkerJson.text(input, "capabilityVersion", 64, false))) throw WorkerJson.invalid();
            boolean jdbc = JDBC_CAPABILITY.equals(input.path("capabilityVersion").asText());
            ObjectNode snapshot = input.deepCopy();
            JsonNode definition = WorkerJson.object(snapshot, "definition");
            ArrayNode nodes = WorkerJson.array(definition, "nodes", 3, 3);
            WorkerJson.array(definition, "edges", 2, 2);
            JsonNode guard = null;
            boolean source = false, sink = false;
            for (JsonNode node : nodes) {
                switch (WorkerJson.text(node, "kind", 32, false)) {
                    case "FILE_SOURCE" -> { if (source) throw WorkerJson.invalid(); source = true; }
                    case "FILE_SINK" -> {
                        if (jdbc || sink || !"NDJSON".equals(node.at("/config/format").textValue())) throw WorkerJson.invalid();
                        sink = true;
                    }
                    case "JDBC_SINK" -> {
                        // Publication preserves the draft: omitted writeMode defaults to INSERT.
                        // FileSnapshotPlan checks that the original config agrees with frozen budgets.
                        if (!jdbc || sink || !"INSERT".equals(input.at("/plan/budgets/writeMode").textValue())) throw WorkerJson.invalid();
                        sink = true;
                    }
                    case "ASSERT" -> { if (guard != null) throw WorkerJson.invalid(); guard = node; }
                    default -> throw WorkerJson.invalid();
                }
            }
            if (!source || !sink || guard == null) throw WorkerJson.invalid();
            JsonNode quality = WorkerJson.object(WorkerJson.object(guard, "config"), "quality");
            if (!"REJECT".equals(WorkerJson.text(quality, "action", 16, false))) throw WorkerJson.invalid();
            AssertionQualityPolicy.parse(guard.get("config"));
            JsonNode plan = WorkerJson.object(snapshot, "plan");
            WorkerJson.fields(plan, "source", "sink", "steps", "outputFields", "mappings", "budgets", "reject");
            ArrayNode steps = WorkerJson.array(plan, "steps", 1, 1);
            JsonNode step = steps.get(0);
            WorkerJson.fields(step, "nodeId", "kind", "config", "inputFields", "outputFields");
            if (!SnapshotPlan.nodeId(guard, "id").equals(SnapshotPlan.nodeId(step, "nodeId"))
                    || !"ASSERT".equals(WorkerJson.text(step, "kind", 32, false))
                    || !same(guard.get("config"), step.get("config"))) throw WorkerJson.invalid();
            // A private DROP view reuses every legacy source/graph/sink binding check. Its
            // transform is never exposed to either executor, even for an empty input.
            ObjectNode view = snapshot.deepCopy();
            view.put("capabilityVersion", jdbc ? "file-chain-v4-quality-v1" : "file-output-v9-quality-v1");
            ((ObjectNode) view.get("plan")).remove("reject");
            for (JsonNode node : view.at("/definition/nodes")) if ("ASSERT".equals(node.path("kind").asText())) {
                ((ObjectNode) node.at("/config/quality")).put("action", "DROP");
            }
            ((ObjectNode) view.at("/plan/steps/0/config/quality")).put("action", "DROP");

            ArrayNode fields = WorkerJson.array(WorkerJson.object(plan, "source"), "fields", 1, 256);
            TransformChain transform = TransformChain.compileQuality(fields, steps,
                    (int) WorkerJson.integer(WorkerJson.object(plan, "budgets"), "maxValueBytes", 1024, 1048576));
            JsonNode reject = WorkerJson.object(plan, "reject");
            WorkerJson.fields(reject, "schemaVersion", "role", "format", "nodeId", "ruleIndex", "fieldIndex",
                    "recordFields", "recordSchemaHash", "storageIdentity", "budgetPolicy", "budget");
            if (WorkerJson.integer(reject, "schemaVersion", 1, 1) != 1
                    || !"REJECT".equals(WorkerJson.text(reject, "role", 16, false))
                    || !"NDJSON_ENVELOPE_V1".equals(WorkerJson.text(reject, "format", 32, false))
                    || !SnapshotPlan.nodeId(guard, "id").equals(SnapshotPlan.nodeId(reject, "nodeId"))
                    || WorkerJson.integer(reject, "ruleIndex", 0, 0) != 0
                    || !same(fields, WorkerJson.array(reject, "recordFields", 1, 256))
                    || !WorkerJson.snapshotHash(fields).equals(WorkerJson.text(reject, "recordSchemaHash", 64, false))
                    || (!jdbc && !plan.at("/sink/storageIdentity").equals(reject.get("storageIdentity")))
                    || !"server-reject-budget-v1".equals(WorkerJson.text(reject, "budgetPolicy", 64, false))) throw WorkerJson.invalid();
            JsonNode field = reject.get("fieldIndex");
            Integer index = field.isNull() ? null : (int) WorkerJson.integer(reject, "fieldIndex", 0, fields.size() - 1);
            JsonNode frozenBudget = WorkerJson.object(reject, "budget");
            WorkerJson.fields(frozenBudget, "maxRows", "maxBytes", "maxFieldBytes", "maxEnvelopeBytes");
            RejectArtifactPlan.Budget budget = new RejectArtifactPlan.Budget(
                    WorkerJson.integer(frozenBudget, "maxRows", 0, 100000),
                    WorkerJson.integer(frozenBudget, "maxBytes", 1, 67108864),
                    (int) WorkerJson.integer(frozenBudget, "maxFieldBytes", 1, 1048576),
                    (int) WorkerJson.integer(frozenBudget, "maxEnvelopeBytes", 1, 8388608));
            if (!transform.matchesRejectDestination(SnapshotPlan.nodeId(reject, "nodeId"), 0, index,
                    RecordSnapshotSupport.fields(fields))) throw WorkerJson.invalid();
            // Retain only immutable source/sink metadata. Never execute the private DROP view.
            if (jdbc) {
                String storage = WorkerJson.hex(reject, "storageIdentity");
                ArrayNode keys = WorkerJson.array(view, "targetKeys", 2, 2);
                if (!storage.matches("[0-9a-f]{64}") || storage.equals(plan.at("/source/storageIdentity").textValue())
                        || keys.get(0).equals(keys.get(1))
                        || !WorkerJson.hash("file-output-root-v1\n" + storage).equals(keys.get(1).textValue())) throw WorkerJson.invalid();
                keys.remove(1); // Legacy view checks the first key against the frozen physical table.
                FileSnapshotPlan checked = FileSnapshotPlan.parseChain(view, new AcceptedRows(guard));
                var limits = checked.records.budgets();
                var file = new FileOutputSnapshotPlan.FileInput(checked.assetId, checked.sizeBytes, checked.sha256,
                        checked.storageIdentity, checked.format, checked.schema, RecordSnapshotSupport.fields(fields),
                        checked.nodeId, limits.maxRows(), limits.maxValueBytes(), limits.timeoutSeconds());
                return new RejectFileOutputSnapshotPlan(snapshot, transform, budget, file, null,
                        new JdbcTarget(checked.sink, checked.records));
            }
            FileOutputSnapshotPlan checked = FileOutputSnapshotPlan.parse(view);
            return new RejectFileOutputSnapshotPlan(snapshot, transform, budget, checked.fileInput(),
                    FileArtifactExecutor.OutputSpec.from(checked), null);
        } catch (IOException | RuntimeException rejected) {
            throw new IOException("QUALITY_REJECT_SNAPSHOT_INVALID");
        }
    }

    RejectArtifactPlan derive(String runId, long generation, String snapshotHash) throws IOException {
        if (!WorkerJson.sameHash(snapshotHash, WorkerJson.snapshotHash(snapshot))) throw WorkerJson.invalid();
        JsonNode reject = snapshot.at("/plan/reject");
        String sinkId = SnapshotPlan.nodeId(snapshot.at("/plan/sink"), "nodeId");
        String mainId = WorkerJson.hash("file-artifact-v1\n" + runId + "\n" + generation + "\n" + snapshotHash + "\n" + sinkId);
        RejectArtifactPlan plan = RejectArtifactPlan.create(runId, generation, snapshotHash, mainId,
                WorkerJson.text(reject, "storageIdentity", 64, false), SnapshotPlan.nodeId(reject, "nodeId"), 0,
                reject.get("fieldIndex").isNull() ? null : reject.get("fieldIndex").intValue(),
                (ArrayNode) reject.get("recordFields"), budget);
        if (!plan.matches(transform)) throw WorkerJson.invalid();
        return plan;
    }

    String fileRoot(JsonNode file) throws IOException { return input.root(file); }
    String fileRoot(String root) throws IOException { return input.root(root); }
    String outputRoot(JsonNode value, String runId, long generation, String hash) throws IOException {
        return FileOutputSnapshotPlan.outputRoot(value, runId, generation, hash, output.nodeId(), output.outputStorageIdentity());
    }
    String outputRoot(String value) throws IOException {
        java.nio.file.Path root = java.nio.file.Path.of(value);
        if (!root.isAbsolute() || !root.normalize().equals(root) || !value.equals(root.toString())
                || !WorkerJson.same(snapshot.at("/plan/reject/storageIdentity").textValue(), WorkerJson.hash(value))) throw WorkerJson.invalid();
        return value;
    }
    RecordSource rawSource(String root, ExecutionHooks hooks, long startedNanos, FileOutputSnapshotPlan.Metrics metrics)
            throws IOException {
        return input.source(root, hooks, startedNanos, metrics);
    }
    FileOutputSnapshotPlan.FileInput input() { return input; }
    FileArtifactExecutor.OutputSpec output() { return output; }
    JdbcTarget jdbc() { return jdbc; }
    TransformChain transform() { return transform; }

    /** Both sealed and local START reject before credentials, source open, or any MAY_WRITE. */
    static void refuseStart(JsonNode frame) throws IOException {
        JsonNode snapshot = WorkerJson.object(frame, "snapshot");
        if (!supports(snapshot.path("capabilityVersion").asText())) return;
        RejectFileOutputSnapshotPlan.parse(snapshot).derive(WorkerJson.text(frame, "runId", 36, false),
                WorkerJson.integer(frame, "generation", 1, Long.MAX_VALUE), WorkerJson.hex(frame, "snapshotHash"));
        throw new IOException("QUALITY_REJECT_RUNTIME_UNAVAILABLE");
    }

    private static boolean same(JsonNode left, JsonNode right) {
        return left != null && right != null && WorkerJson.canonical(left).toString().equals(WorkerJson.canonical(right).toString());
    }
}
