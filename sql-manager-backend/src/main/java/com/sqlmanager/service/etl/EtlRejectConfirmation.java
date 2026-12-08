package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Session-owned, one-candidate role collaborator. The protocol adapter calls permit after
 * MAY_WRITE and both stages are sealed,
 * mark permission as possibly delivered before ACK output, and publish only once.
 * The confirmation return boundary is after SQL commit. ACK output uses the existing envelope;
 * accepting/ordering selected role frames still belongs to the future protocol adapter.
 */
final class EtlRejectConfirmation {
    private final EtlFlowStore store;
    private final EtlRejectArtifactStore artifacts;
    private final EtlAdmissionGuard admission;
    private final RuntimeExecutionGate gate;
    private final String runId, snapshotHash, nonce;
    private final long generation;
    private final EtlWorkerProtocol acknowledgements;
    private EtlFlowStore.RejectPermit permit;
    private long permitSequence;
    private boolean permitAttempted, confirmationAttempted;
    private boolean permissionMayHaveReachedWorker;

    EtlRejectConfirmation(EtlFlowStore store, EtlRejectArtifactStore artifacts, EtlAdmissionGuard admission,
                          RuntimeExecutionGate gate, String runId, long generation, String snapshotHash, String nonce) {
        this.store = Objects.requireNonNull(store, "store");
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        this.admission = Objects.requireNonNull(admission, "admission");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.runId = runId; this.generation = generation; this.snapshotHash = snapshotHash; this.nonce = nonce;
        this.acknowledgements = new EtlWorkerProtocol(runId, generation, snapshotHash, nonce);
    }

    synchronized void permit(JsonNode descriptor, long requestSequence) throws IOException {
        if (permitAttempted) throw invalid();
        permitAttempted = true;
        permit = store.permitRejectPublication(runId, generation, snapshotHash, nonce, requestSequence,
                descriptor, artifacts, admission, gate);
        permitSequence = requestSequence;
    }

    synchronized void permitAndAcknowledge(JsonNode descriptor, long requestSequence, OutputStream output) throws IOException {
        Objects.requireNonNull(output, "output");
        permit(descriptor, requestSequence);
        // A partial write can already grant permission. Never retry or erase this fact on I/O loss.
        permissionMayReachWorker();
        acknowledge(requestSequence, output);
    }

    synchronized void permissionMayReachWorker() throws IOException {
        if (permit == null || permissionMayHaveReachedWorker) throw invalid();
        permissionMayHaveReachedWorker = true;
    }

    synchronized boolean permissionMayHaveReachedWorker() { return permissionMayHaveReachedWorker; }

    /** No ACK is written here or inside the transaction; the caller may acknowledge after return. */
    synchronized ObjectNode confirm() throws IOException {
        if (permit == null || confirmationAttempted) throw invalid();
        confirmationAttempted = true;
        return store.confirmRejectPublication(permit, nonce, permitSequence);
    }

    synchronized ObjectNode confirmAndAcknowledge(long factSequence, OutputStream output) throws IOException {
        Objects.requireNonNull(output, "output");
        if (permit == null || factSequence <= permitSequence) throw invalid();
        ObjectNode observation = confirm();
        // TransactionTemplate has committed before the first ACK byte. ACK loss preserves the fact.
        acknowledge(factSequence, output);
        return observation;
    }

    private void acknowledge(long sequence, OutputStream output) throws IOException {
        acknowledgements.acknowledge(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                .objectNode().put("seq", sequence), "ACKNOWLEDGED", output);
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
