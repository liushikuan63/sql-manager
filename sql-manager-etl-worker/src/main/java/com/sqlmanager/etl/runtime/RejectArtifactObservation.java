package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

/**
 * Independent rejection outcome, never a primary commit outcome. This value object validates
 * shape and identity only: a CONFIRMED value must still come from a fenced, durable parent ACK.
 * It is not yet admitted by START or RESULT and cannot grant access to a file.
 */
final class RejectArtifactObservation {
    static final int VERSION = 1;
    static final int MAX_BYTES = 4096;
    enum Status { NOT_PUBLISHED, CONFIRMED, UNKNOWN }
    private final ObjectNode value;

    private RejectArtifactObservation(ObjectNode value) { this.value = value.deepCopy(); }

    static RejectArtifactObservation parse(RejectArtifactPlan plan, JsonNode input) throws IOException {
        try {
            if (plan == null) throw invalid();
            WorkerJson.fields(input, "schemaVersion", "status", "artifact");
            if (input.size() != 3 || WorkerJson.integer(input, "schemaVersion", VERSION, VERSION) != VERSION) throw invalid();
            Status status = Status.valueOf(WorkerJson.text(input, "status", 32, false));
            JsonNode artifact = input.get("artifact");
            if (artifact == null || status == Status.NOT_PUBLISHED && !artifact.isNull()
                    || status == Status.CONFIRMED && artifact.isNull()) throw invalid();
            ObjectNode result = WorkerJson.JSON.createObjectNode().put("schemaVersion", VERSION).put("status", status.name());
            if (artifact.isNull()) result.putNull("artifact");
            else result.set("artifact", RejectArtifactWriter.Descriptor.parse(plan, artifact).json());
            if (WorkerJson.JSON.writeValueAsBytes(result).length > MAX_BYTES) throw invalid();
            return new RejectArtifactObservation(result);
        } catch (IOException | RuntimeException rejected) { throw invalid(); }
    }

    static RejectArtifactObservation read(RejectArtifactPlan plan, byte[] bytes) throws IOException {
        try {
            if (bytes == null || bytes.length > MAX_BYTES) throw invalid();
            return parse(plan, WorkerJson.parse(bytes));
        } catch (IOException | RuntimeException rejected) { throw invalid(); }
    }

    /** Only completed cleanup proves absence. Sealed/local-published files are still unconfirmed. */
    static RejectArtifactObservation fromLocal(RejectArtifactPlan plan, RejectArtifactWriter.Observation local) throws IOException {
        if (local == null || local.state() == null) throw invalid();
        ObjectNode result = WorkerJson.JSON.createObjectNode().put("schemaVersion", VERSION);
        if (local.state() == RejectArtifactWriter.State.DISCARDED) {
            result.put("status", Status.NOT_PUBLISHED.name()).putNull("artifact");
        } else {
            result.put("status", Status.UNKNOWN.name());
            if (local.descriptor() == null) result.putNull("artifact");
            else result.set("artifact", local.descriptor().json());
        }
        return parse(plan, result);
    }

    Status status() { return Status.valueOf(value.get("status").textValue()); }
    ObjectNode json() { return value.deepCopy(); }
    private static IOException invalid() { return new IOException("QUALITY_REJECT_OBSERVATION_INVALID"); }
}
