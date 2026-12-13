package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.core.RecordSchema;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** Internal prerequisite only. No external capability admits this destination yet. */
final class RejectArtifactPlan {
    static final int VERSION = 1;
    static final String ROLE = "REJECT";
    static final String FORMAT = "NDJSON_ENVELOPE_V1";
    private final ObjectNode identity;
    private final List<RecordSnapshotSupport.FieldSpec> fields;
    private final RecordSchema schema;
    private final Budget budget;

    private RejectArtifactPlan(ObjectNode identity, List<RecordSnapshotSupport.FieldSpec> fields, Budget budget) {
        this.identity = identity.deepCopy();
        this.fields = List.copyOf(fields);
        this.schema = RecordSnapshotSupport.schema(fields);
        this.budget = budget;
    }

    static RejectArtifactPlan create(String runId, long generation, String snapshotHash, String mainArtifactId,
                                     String storageIdentity, String nodeId, int ruleIndex, Integer fieldIndex,
                                     ArrayNode recordFields, Budget budget) throws IOException {
        try {
            if (runId == null || !UUID.fromString(runId).toString().equals(runId) || generation < 1
                    || !hash(snapshotHash) || !hash(mainArtifactId) || !hash(storageIdentity)
                    || nodeId == null || !nodeId.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}")
                    || ruleIndex != 0 || budget == null || recordFields == null
                    || recordFields.isEmpty() || recordFields.size() > 256) throw invalid();
            List<RecordSnapshotSupport.FieldSpec> fields = RecordSnapshotSupport.fields(recordFields);
            if (fieldIndex != null && (fieldIndex < 0 || fieldIndex >= fields.size())) throw invalid();
            ObjectNode identity = WorkerJson.JSON.createObjectNode().put("schemaVersion", VERSION).put("role", ROLE)
                    .put("format", FORMAT).put("runId", runId).put("generation", generation)
                    .put("snapshotHash", snapshotHash).put("storageIdentity", storageIdentity)
                    .put("nodeId", nodeId).put("ruleIndex", ruleIndex)
                    .put("recordSchemaHash", WorkerJson.snapshotHash(recordFields));
            if (fieldIndex == null) identity.putNull("fieldIndex"); else identity.put("fieldIndex", fieldIndex);
            // This namespace is independent of the primary sink's artifact identifier. The snapshot
            // already binds that sink; a role change must never alias an existing primary object.
            ObjectNode key = identity.deepCopy();
            key.set("budget", budget.json());
            String artifactId = WorkerJson.hash("etl-reject-artifact-v1\0" + WorkerJson.canonical(key));
            if (artifactId.equals(mainArtifactId)) throw invalid();
            identity.put("artifactId", artifactId).put("mainArtifactId", mainArtifactId);
            return new RejectArtifactPlan(identity, fields, budget);
        } catch (IOException | RuntimeException rejected) {
            throw invalid(); // Schema/UUID errors may contain configured data; never retain their causes.
        }
    }

    ObjectNode identity() { return identity.deepCopy(); }
    String artifactId() { return identity.get("artifactId").textValue(); }
    String storageIdentity() { return identity.get("storageIdentity").textValue(); }
    String nodeId() { return identity.get("nodeId").textValue(); }
    int ruleIndex() { return identity.get("ruleIndex").intValue(); }
    Integer fieldIndex() { return identity.get("fieldIndex").isNull() ? null : identity.get("fieldIndex").intValue(); }
    RecordSchema schema() { return schema; }
    Budget budget() { return budget; }
    boolean matches(TransformChain chain) {
        return chain != null && chain.matchesRejectDestination(nodeId(), ruleIndex(), fieldIndex(), fields);
    }

    void checkRow(String nodeId, int ruleIndex, Integer fieldIndex, com.sqlmanager.etl.core.TypedRecord row) {
        if (!nodeId().equals(nodeId) || ruleIndex() != ruleIndex || !java.util.Objects.equals(fieldIndex(), fieldIndex)) {
            throw new IllegalArgumentException("QUALITY_REJECT_IDENTITY_INVALID");
        }
        RecordSnapshotSupport.checkRow(schema, fields, row, "QUALITY_REJECT_RECORD_INVALID");
    }

    static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static IOException invalid() { return new IOException("QUALITY_REJECT_PLAN_INVALID"); }

    /** All bytes include envelope metadata and LF. A zero row allowance is a useful strict budget. */
    record Budget(long maxRows, long maxBytes, int maxFieldBytes, int maxEnvelopeBytes) {
        Budget {
            if (maxRows < 0 || maxRows > RecordFileLimits.MAX_ROWS) throw new IllegalArgumentException("QUALITY_REJECT_BUDGET");
            new RecordFileLimits(maxBytes, Math.max(1, maxRows), maxFieldBytes, maxEnvelopeBytes);
        }

        RecordFileLimits rowLimits() { return new RecordFileLimits(maxBytes, 1, maxFieldBytes, maxEnvelopeBytes); }
        private ObjectNode json() {
            return WorkerJson.JSON.createObjectNode().put("maxRows", maxRows).put("maxBytes", maxBytes)
                    .put("maxFieldBytes", maxFieldBytes).put("maxEnvelopeBytes", maxEnvelopeBytes);
        }
    }
}
