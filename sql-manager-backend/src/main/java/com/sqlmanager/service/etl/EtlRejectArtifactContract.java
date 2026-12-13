package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/**
 * Non-activated counterpart of the worker's rejection plan/observation. A validated descriptor
 * is a candidate fact, never a file confirmation, a primary commit, or download authorization.
 */
final class EtlRejectArtifactContract {
    static final int VERSION = 1;
    static final int MAX_BYTES = 4096;
    private EtlRejectArtifactContract() { }

    static Plan plan(String runId, long generation, String snapshotHash, String mainArtifactId,
                     String storageIdentity, String nodeId, int ruleIndex, Integer fieldIndex,
                     ArrayNode recordFields, JsonNode budget) {
        try {
            if (runId == null || !UUID.fromString(runId).toString().equals(runId) || generation < 1
                    || !hash(snapshotHash) || !hash(mainArtifactId) || !hash(storageIdentity)
                    || nodeId == null || !nodeId.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}") || ruleIndex != 0) throw invalid();
            EtlFileSchema.validateFields(recordFields);
            for (JsonNode declaration : recordFields) {
                if (workerBlank(declaration.get("name").textValue())) throw invalid();
            }
            if (fieldIndex != null && (fieldIndex < 0 || fieldIndex >= recordFields.size())) throw invalid();
            EtlGraphContract.fields(budget, "maxRows", "maxBytes", "maxFieldBytes", "maxEnvelopeBytes");
            if (budget.size() != 4) throw invalid();
            long rows = EtlGraphContract.integer(budget, "maxRows", 0, 100000);
            long bytes = EtlGraphContract.integer(budget, "maxBytes", 1, 67108864);
            long field = EtlGraphContract.integer(budget, "maxFieldBytes", 1, 1048576);
            long envelope = EtlGraphContract.integer(budget, "maxEnvelopeBytes", 1, 8388608);
            if (field > envelope || envelope > bytes) throw invalid();
            ObjectNode normalizedBudget = object().put("maxRows", rows).put("maxBytes", bytes)
                    .put("maxFieldBytes", field).put("maxEnvelopeBytes", envelope);
            ObjectNode identity = object().put("schemaVersion", VERSION).put("role", "REJECT")
                    .put("format", "NDJSON_ENVELOPE_V1").put("runId", runId).put("generation", generation)
                    .put("snapshotHash", snapshotHash).put("storageIdentity", storageIdentity)
                    .put("nodeId", nodeId).put("ruleIndex", ruleIndex)
                    .put("recordSchemaHash", EtlJdbcCompiler.hash(EtlGraphContract.canonical(recordFields).toString()));
            if (fieldIndex == null) identity.putNull("fieldIndex"); else identity.put("fieldIndex", fieldIndex);
            ObjectNode key = identity.deepCopy(); key.set("budget", normalizedBudget);
            String artifactId = EtlJdbcCompiler.hash("etl-reject-artifact-v1\0" + EtlGraphContract.canonical(key).toString());
            if (artifactId.equals(mainArtifactId)) throw invalid();
            identity.put("artifactId", artifactId).put("mainArtifactId", mainArtifactId);
            return new Plan(identity, normalizedBudget, recordFields, rows, bytes);
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static ObjectNode descriptor(JsonNode input, Plan plan) {
        try {
            if (plan == null) throw invalid();
            EtlGraphContract.fields(input, "schemaVersion", "role", "format", "runId", "generation", "snapshotHash",
                    "storageIdentity", "nodeId", "ruleIndex", "fieldIndex", "recordSchemaHash", "artifactId",
                    "mainArtifactId", "rowCount", "sizeBytes", "sha256");
            if (input.size() != 16) throw invalid();
            long rows = EtlGraphContract.integer(input, "rowCount", 0, plan.maxRows);
            long bytes = EtlGraphContract.integer(input, "sizeBytes", 0, plan.maxBytes);
            String digest = EtlFileOutputContract.lowerHash(input, "sha256");
            if ((rows == 0) != (bytes == 0) || rows == 0 && !digest.equals(EtlJdbcCompiler.hash(""))) throw invalid();
            ObjectNode identity = input.deepCopy(); identity.remove(Arrays.asList("rowCount", "sizeBytes", "sha256"));
            if (!EtlGraphContract.canonical(identity).toString().equals(EtlGraphContract.canonical(plan.identity).toString())) throw invalid();
            return ((ObjectNode) input).deepCopy();
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static ObjectNode normalize(JsonNode input, Plan plan) {
        try {
            if (plan == null) throw invalid();
            EtlGraphContract.fields(input, "schemaVersion", "status", "artifact");
            if (input.size() != 3 || EtlGraphContract.integer(input, "schemaVersion", VERSION, VERSION) != VERSION) throw invalid();
            String status = EtlGraphContract.text(input, "status", 32, false);
            if (!Arrays.asList("NOT_PUBLISHED", "CONFIRMED", "UNKNOWN").contains(status)) throw invalid();
            JsonNode artifact = input.get("artifact");
            if (artifact == null || "NOT_PUBLISHED".equals(status) && !artifact.isNull()
                    || "CONFIRMED".equals(status) && artifact.isNull()) throw invalid();
            ObjectNode result = object().put("schemaVersion", VERSION).put("status", status);
            if (artifact.isNull()) result.putNull("artifact"); else result.set("artifact", descriptor(artifact, plan));
            if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid();
            return result;
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static ObjectNode read(byte[] bytes, Plan plan) {
        try {
            if (bytes == null || bytes.length > MAX_BYTES) throw invalid();
            return normalize(EtlGraphContract.readObject(new ByteArrayInputStream(bytes), MAX_BYTES), plan);
        } catch (RuntimeException rejected) { throw invalid(); }
    }

    static final class Plan {
        private final ObjectNode identity;
        private final ObjectNode budget;
        private final ArrayNode recordFields;
        private final long maxRows, maxBytes;
        private Plan(ObjectNode identity, ObjectNode budget, ArrayNode recordFields, long maxRows, long maxBytes) {
            this.identity = identity.deepCopy(); this.budget = budget.deepCopy();
            this.recordFields = recordFields.deepCopy();
            this.maxRows = maxRows; this.maxBytes = maxBytes;
        }
        ObjectNode identity() { return identity.deepCopy(); }
        ObjectNode budget() { return budget.deepCopy(); }
        ArrayNode recordFields() { return recordFields.deepCopy(); }
        /** Internal storage binding, including raw normalized budgets even when observation.artifact is null. */
        String storageBindingHash() {
            ObjectNode binding = identity.deepCopy(); binding.set("budget", budget.deepCopy());
            return EtlJdbcCompiler.hash("etl-reject-storage-plan-v1\0" + EtlGraphContract.canonical(binding).toString());
        }
    }

    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    private static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static boolean workerBlank(String value) {
        // Match Java 21 String.isBlank without Java 8's older Unicode classification (U+180E).
        // Identifiers already reject surrogates/control characters; pin the remaining BMP set.
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c >= '\u0009' && c <= '\r' || c >= '\u001c' && c <= '\u0020'
                    || c == '\u1680' || c >= '\u2000' && c <= '\u2006' || c >= '\u2008' && c <= '\u200a'
                    || c == '\u2028' || c == '\u2029' || c == '\u205f' || c == '\u3000')) return false;
        }
        return true;
    }
    private static EtlGraphContract.ContractException invalid() { return EtlGraphContract.invalid("ETL_REJECT_ARTIFACT_INVALID"); }
}
