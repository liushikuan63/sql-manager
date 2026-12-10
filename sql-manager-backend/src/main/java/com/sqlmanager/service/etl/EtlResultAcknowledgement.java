package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;

/** Shared persistence boundary: no ACK byte is emitted before all selected observations commit. */
final class EtlResultAcknowledgement {
    private EtlResultAcknowledgement() { }

    static void persistAndAcknowledge(EtlFlowStore store, EtlWorkerProtocol protocol, String runId,
                                      long generation, String snapshotHash, ObjectNode frame,
                                      String decision, OutputStream output) throws IOException {
        persist(store, protocol, runId, generation, snapshotHash, frame, decision);
        protocol.acknowledge(frame, decision, output);
    }

    static void persist(EtlFlowStore store, EtlWorkerProtocol protocol, String runId,
                        long generation, String snapshotHash, ObjectNode frame, String decision) throws IOException {
        if (!"RESULT".equals(frame.path("type").asText()) || !"ACKNOWLEDGED".equals(decision)
                || protocol.rejectArtifactSelected() != frame.has("rejectArtifact")) {
            throw new IOException("ETL_WORKER_PROTOCOL_FAILED");
        }
        ObjectNode summary = EtlResultSummary.fromFrame(frame);
        if (protocol.multiSink()) {
            // EXP-11D: the summary, the diagnostics and every per-sink observation commit together.
            store.recordMultiSinkResultObservation(runId, generation, snapshotHash, summary, frame.get("diagnostics"),
                    frame.get("sinks"));
        } else if (protocol.rejectArtifactSelected()) {
            // D1 derives the plan again from the locked owning version; no caller/wire Plan.
            store.recordResultObservation(runId, generation, snapshotHash, summary,
                    frame.get("diagnostics"), frame.get("rejectArtifact"));
        } else if (frame.has("diagnostics")) {
            store.recordResultObservation(runId, generation, snapshotHash, summary, frame.get("diagnostics"));
        } else {
            store.recordResultSummary(runId, generation, snapshotHash, summary);
        }
    }
}
