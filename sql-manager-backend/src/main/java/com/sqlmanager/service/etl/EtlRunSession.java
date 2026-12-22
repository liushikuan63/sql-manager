package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

final class EtlRunSession {
    private static final Set<String> PRE_COMMIT = new HashSet<>(Arrays.asList("QUEUED", "STARTING", "RUNNING", "CANCEL_REQUESTED"));
    private static final Set<String> TERMINAL = new HashSet<>(Arrays.asList("SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED"));
    private final EtlFlowStore store;
    private final EtlAdmissionGuard admission;
    private final RuntimeExecutionGate gate;
    private final EtlWorkerProtocol protocol;
    private final String runId;
    private final long generation;
    private final String snapshotHash;
    private final JsonNode fileOutputSnapshot;
    private final EtlArtifactStore artifacts;
    private final EtlRejectArtifactContract.Plan rejectPlan;
    private final EtlRejectConfirmation rejectConfirmation;
    /** EXP-11D: ascending frozen sink node ids of a v6/v7 run, otherwise null. */
    private final java.util.List<String> sinkNodeIds;
    /** R5-B6: per-sink FILE_SINK artifact formats in a file-dag-v7 run (empty when none). */
    private final java.util.Map<String, EtlArtifactFormat> dagFileSinkFormats;
    /** EXP-13A: the bounded cursor reported by the worker, null when absent. */
    private JsonNode resultWatermark;
    private ObjectNode confirmedArtifact;
    private ObjectNode rejectDescriptor;
    private ObjectNode confirmedReject;
    private boolean writesPossible;
    private boolean completed;
    private boolean exchanging;
    private boolean processExited;
    private Process owningProcess;
    private TelemetrySink telemetrySink;

    interface TelemetrySink {
        void onLog(String runId, String level, String nodeId, String message);
        void onProgress(String runId, String nodeId, long rowsRead, long rowsWritten, long durationMs);
    }

    void bindTelemetry(TelemetrySink telemetrySink) {
        this.telemetrySink = telemetrySink;
    }

    EtlRunSession(EtlFlowStore store, EtlAdmissionGuard admission, RuntimeExecutionGate gate,
                  String runId, long generation, String snapshotHash, String nonce) {
        this(store, admission, gate, runId, generation, snapshotHash, nonce, null, null);
    }

    EtlRunSession(EtlFlowStore store, EtlAdmissionGuard admission, RuntimeExecutionGate gate,
                  String runId, long generation, String snapshotHash, String nonce,
                  JsonNode snapshot, EtlArtifactStore artifacts) {
        this(store, admission, gate, runId, generation, snapshotHash, nonce, snapshot, artifacts, null);
    }

    EtlRunSession(EtlFlowStore store, EtlAdmissionGuard admission, RuntimeExecutionGate gate,
                  String runId, long generation, String snapshotHash, String nonce,
                  JsonNode snapshot, EtlArtifactStore artifacts, EtlRejectArtifactStore rejected) {
        this.store = store;
        this.admission = admission;
        this.gate = gate;
        this.runId = runId;
        this.generation = generation;
        this.snapshotHash = snapshotHash;
        boolean reject = snapshot != null && EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText());
        this.rejectPlan = reject ? store.rejectPlan(runId, generation, snapshotHash) : null;
        if (reject && (artifacts == null || rejected == null)) throw new EtlFlowException("ETL_REJECT_RUNTIME_UNAVAILABLE", 422);
        if (reject && !rejectPlan.storageBindingHash().equals(
                EtlRejectSnapshotContract.derive(snapshot, runId, generation, snapshotHash).storageBindingHash())) {
            throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        this.rejectConfirmation = reject ? new EtlRejectConfirmation(store, rejected, admission, gate,
                runId, generation, snapshotHash, nonce) : null;
        boolean fileOutput = snapshot != null
                && EtlFileOutputContract.supports(snapshot.path("capabilityVersion").asText());
        if (fileOutput) {
            EtlFileOutputContract.validateSnapshot(snapshot);
            if (artifacts == null || !snapshotHash.equals(EtlJdbcCompiler.hash(
                    EtlGraphContract.canonical(snapshot).toString()))) {
                throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        String cap = snapshot == null ? "" : snapshot.path("capabilityVersion").asText();
        this.sinkNodeIds = (EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(cap)
                || EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(cap)) ? sinkNodeIds(snapshot, cap) : null;
        this.dagFileSinkFormats = EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(cap)
                ? sinkFileFormats(snapshot) : java.util.Collections.<String, EtlArtifactFormat>emptyMap();
        if (!this.dagFileSinkFormats.isEmpty()) {
            if (artifacts == null || !snapshotHash.equals(EtlJdbcCompiler.hash(
                    EtlGraphContract.canonical(snapshot).toString()))) {
                throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            }
        }
        boolean rejectFile = EtlRejectSnapshotContract.CAPABILITY.equals(cap);
        this.fileOutputSnapshot = fileOutput || rejectFile || !this.dagFileSinkFormats.isEmpty() ? snapshot.deepCopy() : null;
        this.artifacts = fileOutput || rejectFile || !this.dagFileSinkFormats.isEmpty() ? artifacts : null;
        this.protocol = new EtlWorkerProtocol(runId, generation, snapshotHash, nonce,
                rejectFile ? EtlArtifactFormat.NDJSON : fileOutput ? EtlFileOutputContract.format(this.fileOutputSnapshot) : null,
                EtlWorkerProtocol.cardinalityExpectation(snapshot), sinkNodeIds,
                snapshot != null && snapshot.path("plan").path("source").has("watermarkMode"),
                this.dagFileSinkFormats);
    }

    private static java.util.Map<String, EtlArtifactFormat> sinkFileFormats(JsonNode snapshot) {
        java.util.Map<String, EtlArtifactFormat> formats = new java.util.LinkedHashMap<String, EtlArtifactFormat>();
        JsonNode sinks = snapshot == null ? null : snapshot.path("plan").path("sinks");
        if (sinks == null || !sinks.isArray()) return formats;
        for (JsonNode sink : sinks) {
            if ("FILE_SINK".equals(sink.path("kind").asText())) {
                String nodeId = sink.path("nodeId").asText("");
                if (nodeId.isEmpty()) throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
                formats.put(nodeId, EtlArtifactFormat.fromName(sink.path("format").asText("")));
            }
        }
        return java.util.Collections.unmodifiableMap(formats);
    }

    /** The trusted v6/v7 plan freezes sinks in ascending nodeId order; nothing is guessed. */
    private static java.util.List<String> sinkNodeIds(JsonNode snapshot, String capability) {
        JsonNode sinks = snapshot.path("plan").path("sinks");
        boolean v7 = EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(capability);
        int minSinks = v7 ? 1 : 2;
        int maxSinks = v7 ? EtlRouteOutboundContract.MAX_V7_SINKS : EtlDagContract.MAX_SINKS;
        if (!sinks.isArray() || sinks.size() < minSinks || sinks.size() > maxSinks) {
            throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (JsonNode sink : sinks) {
            String nodeId = sink.path("nodeId").asText("");
            if (nodeId.isEmpty()) throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
            ids.add(nodeId);
        }
        return java.util.Collections.unmodifiableList(ids);
    }

    void enableDiagnostics(JsonNode snapshot) throws IOException {
        protocol.enableDiagnostics(snapshot);
    }

    void enableRejectArtifact(EtlWorkerProtocol.Handshake hello, JsonNode start) throws IOException {
        if (rejectPlan == null) throw invalid();
        protocol.enableRejectArtifact(hello, start);
    }

    void bindProcess(Process process) {
        if (owningProcess != null || process == null || exchanging || completed) throw new IllegalStateException("ETL_WORKER_PROCESS_BOUND");
        owningProcess = process;
    }

    boolean executionExited() {
        if (owningProcess == null || exchanging) return false;
        try {
            processExited = owningProcess.waitFor(0L, TimeUnit.SECONDS) && !owningProcess.isAlive();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        return processExited;
    }

    ClosedExecution closedExecution() {
        if ((rejectPlan == null && sinkNodeIds == null) || !completed || exchanging || !processExited
                || owningProcess == null || owningProcess.isAlive()) return null;
        return new ClosedExecution(this);
    }

    /** Only this completed, process-bound Session can mint a release proof. */
    static final class ClosedExecution {
        private final EtlFlowStore owner;
        private final String runId, snapshotHash;
        private final long generation;
        private final Process process;
        private final boolean neverPermitted;
        private final boolean rejectRole;
        private ClosedExecution(EtlRunSession session) {
            owner = session.store; runId = session.runId; snapshotHash = session.snapshotHash;
            generation = session.generation; process = session.owningProcess;
            rejectRole = session.rejectPlan != null;
            neverPermitted = session.rejectConfirmation == null
                    || !session.rejectConfirmation.permissionMayHaveReachedWorker();
        }
        boolean belongsTo(EtlFlowStore store) { return owner == store; }
        String runId() { return runId; }
        long generation() { return generation; }
        String snapshotHash() { return snapshotHash; }
        Process process() { return process; }
        boolean neverPermitted() { return neverPermitted; }
        boolean rejectRole() { return rejectRole; }
    }

    JsonNode resultWatermark() { return resultWatermark; }

    void exchange(InputStream input, OutputStream output) throws IOException {
        if (exchanging || completed) throw invalid();
        exchanging = true;
        try {
        for (;;) {
            ObjectNode frame = protocol.read(input);
            if (frame == null) throw new IOException("ETL_WORKER_PROTOCOL_INCOMPLETE");
            String type = frame.path("type").textValue();
            String decision = decide(frame, type);
            if ("MAY_WRITE".equals(type) && "ACKNOWLEDGED".equals(decision)) {
                // A failed flush does not prove that the worker missed the permit.
                writesPossible = true;
            }
            if ("RESULT".equals(type)) {
                this.resultWatermark = frame.get("watermark");
                EtlResultAcknowledgement.persist(store, protocol, runId, generation, snapshotHash, frame, decision);
                protocol.acknowledge(frame, decision, output);
                completed = true;
                return;
            }
            if ("REJECT_PUBLISH".equals(type) && "ACKNOWLEDGED".equals(decision)) {
                rejectConfirmation.permissionMayReachWorker();
            }
            protocol.acknowledge(frame, decision, output);
        }
        } finally { exchanging = false; }
    }

    private String decide(ObjectNode frame, String type) throws IOException {
        Map<String, Object> run = current();
        String status = (String) run.get("status");
        if ("LOG".equals(type)) {
            if (telemetrySink != null) {
                try {
                    telemetrySink.onLog(
                            runId,
                            frame.path("level").asText("INFO"),
                            frame.path("nodeId").asText(""),
                            frame.path("message").asText(""));
                } catch (RuntimeException ignored) {
                }
            }
            return "ACKNOWLEDGED";
        }
        if ("PROGRESS".equals(type)) {
            if (telemetrySink != null) {
                try {
                    telemetrySink.onProgress(
                            runId,
                            frame.path("nodeId").asText("pipeline"),
                            frame.path("rowsRead").asLong(0L),
                            frame.path("rowsWritten").asLong(0L),
                            frame.path("durationMs").asLong(0L));
                } catch (RuntimeException ignored) {
                }
            }
            return "ACKNOWLEDGED";
        }
        if ("MAY_WRITE".equals(type)) {
            if (rejectPlan != null && !protocol.rejectArtifactSelected()) throw invalid();
            if ("CANCEL_REQUESTED".equals(status) || "CANCELLED".equals(status)) return "CANCELLED";
            if (!"STARTING".equals(status) && !"RUNNING".equals(status) && !"COMMITTING".equals(status)) return "ADMISSION_DENIED";
            try {
                admission.checkWorkerMayWrite();
                if ("STARTING".equals(status)) transition(run, "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
            } catch (RuntimeException denied) {
                return gate.isReady() ? "ADMISSION_DENIED" : "LEASE_LOST";
            }
            try {
                store.recordWritePermit(runId, generation);
            } catch (RuntimeException persistenceFailure) {
                return "ADMISSION_DENIED";
            }
            return "ACKNOWLEDGED";
        }
        if ("REJECT_PUBLISH".equals(type)) {
            if (rejectPlan == null || !protocol.rejectArtifactSelected() || !writesPossible
                    || !"RUNNING".equals(status) || rejectDescriptor != null) throw invalid();
            rejectDescriptor = EtlRejectArtifactContract.descriptor(frame.get("artifact"), rejectPlan);
            rejectConfirmation.permit(rejectDescriptor, frame.get("seq").longValue());
            return "ACKNOWLEDGED";
        }
        if ("REJECT_PUBLISHED".equals(type)) {
            if (rejectPlan == null || rejectDescriptor == null || confirmedReject != null
                    || !rejectConfirmation.permissionMayHaveReachedWorker()
                    || !same(rejectDescriptor, frame.get("artifact"))) throw invalid();
            // Retain the committed fact before attempting any ACK byte. Lost ACK never retries it.
            confirmedReject = rejectConfirmation.confirm();
            return "ACKNOWLEDGED";
        }
        if ("BEFORE_COMMIT".equals(type)) {
            if ("CANCEL_REQUESTED".equals(status)) return "REJECTED";
            // EXP-11D: the second and later sinks enter their boundary while the run is already
            // COMMITTING from the previous sink's durable commit.
            boolean firstSink = sinkNodeIds == null
                    || sinkNodeIds.get(0).equals(frame.path("sinkNodeId").asText(""));
            boolean eligible = "RUNNING".equals(status)
                    || (sinkNodeIds != null && "COMMITTING".equals(status));
            if (!eligible || !writesPossible) throw invalid();
            if (sinkNodeIds != null && !sinkNodeIds.contains(frame.path("sinkNodeId").asText(""))) throw invalid();
            if (rejectPlan != null && confirmedReject == null) throw invalid();
            try {
                admission.checkWorkerMayWrite();
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
            } catch (RuntimeException denied) {
                return "REJECTED";
            }
            if ("RUNNING".equals(status)) transition(run, "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
            gate.assertReady();
            return "ACKNOWLEDGED";
        }
        if ("AFTER_COMMIT".equals(type)) {
            if (!"COMMITTING".equals(status) || !writesPossible) throw invalid();
            if (fileOutputSnapshot != null && sinkNodeIds == null) {
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
                // Publication is not success until the server has verified and durably confirmed the bytes.
                confirmedArtifact = rejectPlan == null
                        ? artifacts.confirm(fileOutputSnapshot, runId, generation, snapshotHash, frame.get("artifact"))
                        : artifacts.confirmRejectPrimary(fileOutputSnapshot, runId, generation, snapshotHash, frame.get("artifact"));
                run = current();
                if (!"COMMITTING".equals(run.get("status"))) throw invalid();
                gate.assertReady();
            }
            if (sinkNodeIds != null) {
                // EXP-11D / R5-B6: a per-sink commit is a durable fact of its own; FILE_SINK branches
                // must also verify and durably confirm their artifact bytes before recording commit.
                String sinkNodeId = frame.path("sinkNodeId").asText("");
                int order = sinkNodeIds.indexOf(sinkNodeId);
                if (order < 0) throw invalid();
                store.checkExecutionLease(runId, generation, snapshotHash);
                gate.assertReady();
                if (dagFileSinkFormats.containsKey(sinkNodeId)) {
                    confirmedArtifact = artifacts.confirmDagFileSink(
                            fileOutputSnapshot, runId, generation, snapshotHash, sinkNodeId, frame.get("artifact"));
                    run = current();
                    if (!"COMMITTING".equals(run.get("status"))) throw invalid();
                    gate.assertReady();
                }
                store.recordSinkCommit(runId, generation, snapshotHash, sinkNodeId, order + 1);
                run = current();
                if (!"COMMITTING".equals(run.get("status"))) throw invalid();
                gate.assertReady();
                if (order + 1 < sinkNodeIds.size()) return "ACKNOWLEDGED";
            }
            transition(run, "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
            return "ACKNOWLEDGED";
        }
        if ("AFTER_ROLLBACK".equals(type)) {
            // EXP-11D: a later sink's rollback cannot settle a run that already committed one
            // sink; the RESULT frame alone describes the partial outcome.
            if (sinkNodeIds != null && "COMMITTING".equals(status)) {
                if (!writesPossible) throw invalid();
                return "ACKNOWLEDGED";
            }
            if (!PRE_COMMIT.contains(status) || !writesPossible) throw invalid();
            try {
                transition(run, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED",
                        EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
            } catch (EtlFlowException conflict) {
                if (!"ETL_STATE_CONFLICT".equals(conflict.getCode()) || !"RUNNING".equals(status)) throw conflict;
                // Cancellation may win after the status read. Reuse this rollback proof once,
                // only for the same fenced execution; no worker operation is retried.
                Map<String, Object> cancelled = current();
                if (!"CANCEL_REQUESTED".equals(cancelled.get("status"))) throw conflict;
                transition(cancelled, "CANCELLED", EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
            }
            return "ACKNOWLEDGED";
        }
        if ("OUTCOME_UNKNOWN".equals(type)) {
            if (!TERMINAL.contains(status)) transition(run, "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
            return "ACKNOWLEDGED";
        }
        if (!"RESULT".equals(type)) throw invalid();
        EtlWorkerProtocol.validateResult(frame, protocol.cardinalityVersion());
        if (rejectPlan != null) {
            ObjectNode observed = EtlRejectArtifactContract.normalize(frame.get("rejectArtifact"), rejectPlan);
            String role = observed.path("status").asText();
            if ("CONFIRMED".equals(role) && (confirmedReject == null || !same(observed, confirmedReject))) throw invalid();
            if ("NOT_PUBLISHED".equals(role) && rejectConfirmation.permissionMayHaveReachedWorker()) throw invalid();
        }
        String target = frame.path("targetState").textValue();
        if ("COMMITTED".equals(target)) {
            if (!"SUCCEEDED".equals(status)) throw invalid();
            if (fileOutputSnapshot != null && (confirmedArtifact == null
                    || frame.get("batchedRows").longValue() != confirmedArtifact.path("rowCount").longValue())) {
                throw invalid();
            }
        } else if ("UNKNOWN".equals(target)) {
            if (!TERMINAL.contains(status)) transition(run, "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
        } else if ("PARTIALLY_COMMITTED".equals(target)) {
            // EXP-11D: the only legal entry is COMMITTING with a durable per-sink prefix.
            if (sinkNodeIds == null || !"COMMITTING".equals(status)) throw invalid();
            transition(run, "PARTIALLY_COMMITTED", EtlFlowStore.OutcomeEvidence.NONE);
        } else if (PRE_COMMIT.contains(status)) {
            EtlFlowStore.OutcomeEvidence evidence = "NOT_STARTED".equals(target)
                    ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED
                    : EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED;
            transition(run, "CANCEL_REQUESTED".equals(status) ? "CANCELLED" : "FAILED", evidence);
        } else if (!"FAILED".equals(status) && !"CANCELLED".equals(status)) {
            throw invalid();
        }
        return "ACKNOWLEDGED";
    }

    /** Trusted control-plane cause, never a worker RESULT or evidence about commit outcome. */
    enum SupervisorStop { TIMEOUT, WORKER_EXITED }

    void interrupted() { interrupted(null); }

    void interrupted(SupervisorStop stop) {
        if (completed) return;
        Map<String, Object> run = current();
        String status = (String) run.get("status");
        if (TERMINAL.contains(status)) return;
        boolean cancelled = "CANCEL_REQUESTED".equals(status);
        boolean noWrite = !writesPossible && PRE_COMMIT.contains(status);
        String next = noWrite ? (cancelled ? "CANCELLED" : "FAILED") : "COMMIT_OUTCOME_UNKNOWN";
        EtlFlowStore.OutcomeEvidence evidence = noWrite ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED
                : EtlFlowStore.OutcomeEvidence.NONE;
        if (stop == null || cancelled) {
            transition(run, next, evidence);
            return;
        }
        try {
            store.transitionRun(runId, generation, status, next, evidence, snapshotHash, stop);
        } catch (EtlFlowException conflict) {
            // A concurrent cancellation wins. Re-read the same generation, never retry the worker.
            if (!"ETL_STATE_CONFLICT".equals(conflict.getCode())) throw conflict;
            Map<String, Object> latest = current();
            if (!"CANCEL_REQUESTED".equals(latest.get("status"))) throw conflict;
            transition(latest, noWrite ? "CANCELLED" : "COMMIT_OUTCOME_UNKNOWN", evidence);
        }
    }

    private Map<String, Object> current() {
        Map<String, Object> run = store.getRun(runId);
        Object foundGeneration = run.get("executionGeneration");
        if (!Objects.equals(runId, run.get("id")) || !(foundGeneration instanceof Number)
                || ((Number) foundGeneration).longValue() != generation
                || !Objects.equals(snapshotHash, run.get("snapshotHash"))) {
            throw new EtlFlowException("ETL_EXECUTION_LEASE_LOST", 409);
        }
        return run;
    }

    private void transition(Map<String, Object> run, String next, EtlFlowStore.OutcomeEvidence evidence) {
        store.transitionRun(runId, generation, (String) run.get("status"), next, evidence);
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }

    private static boolean same(JsonNode left, JsonNode right) {
        return left != null && right != null && EtlGraphContract.canonical(left).toString().equals(EtlGraphContract.canonical(right).toString());
    }
}
