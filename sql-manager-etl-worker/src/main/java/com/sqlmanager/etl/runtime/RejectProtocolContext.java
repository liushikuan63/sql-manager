package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.UUID;

/** Selected protocol metadata only: no credentials, source factory or execution admission. */
final class RejectProtocolContext {
    final String runId;
    final long generation;
    final String snapshotHash;
    final String nonce;
    final RejectArtifactPlan plan;
    private final JsonNode snapshot;

    private RejectProtocolContext(String runId, long generation, String snapshotHash, String nonce,
                                  RejectArtifactPlan plan, JsonNode snapshot) {
        this.runId = runId; this.generation = generation; this.snapshotHash = snapshotHash;
        this.nonce = nonce; this.plan = plan; this.snapshot = snapshot.deepCopy();
    }

    static RejectProtocolContext select(JsonNode start, boolean diagnosticsOffered, boolean rejectOffered) throws IOException {
        try {
            if (!diagnosticsOffered || !rejectOffered
                    || WorkerJson.integer(start, "protocolVersion", 1, 1) != 1
                    || !"START".equals(WorkerJson.text(start, "type", 32, false))
                    || WorkerJson.integer(start, "diagnosticsVersion", 1, 1) != NodeMetrics.VERSION
                    || WorkerJson.integer(start, "rejectArtifactVersion", 1, 1) != RejectArtifactObservation.VERSION) throw WorkerJson.invalid();
            String run = WorkerJson.text(start, "runId", 36, false);
            if (!UUID.fromString(run).toString().equals(run)) throw WorkerJson.invalid();
            long generation = WorkerJson.integer(start, "generation", 1, Long.MAX_VALUE);
            String hash = WorkerJson.hex(start, "snapshotHash"), nonce = WorkerJson.hex(start, "nonce");
            JsonNode snapshot = WorkerJson.object(start, "snapshot");
            RejectArtifactPlan plan = RejectFileOutputSnapshotPlan.parse(snapshot).derive(run, generation, hash);
            return new RejectProtocolContext(run, generation, hash, nonce, plan, snapshot);
        } catch (IOException | RuntimeException rejected) { throw WorkerJson.invalid(); }
    }

    NodeMetrics metrics() throws IOException { return NodeMetrics.fromSnapshot(snapshot); }
}
