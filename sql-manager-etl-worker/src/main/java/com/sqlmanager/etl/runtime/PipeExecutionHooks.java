package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** One request, one identity-bound ACK; no write/commit request is ever retried. */
final class PipeExecutionHooks implements ExecutionHooks, MultiSinkExecutor.SinkSelection {
    private static final Set<String> DECISIONS = Set.of("ACKNOWLEDGED", "REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED");
    private final WorkerStart start;
    private final InputStream input;
    private final OutputStream output;
    private final String runId, snapshotHash, nonce;
    private final long generation;
    private final int diagnosticsVersion;
    private final RejectArtifactPlan rejectPlan;
    /** Derived from the admitted snapshot, never asserted by the caller. 0 means absent. */
    private final int cardinalityVersion;
    /** EXP-11D: the sink whose commit boundary is currently in flight, null otherwise. */
    private String currentSink;
    private long sequence;
    /** EXP-13A: max cursor read by the JDBC chain, emitted only in RESULT. */
    private com.sqlmanager.etl.connector.jdbc.JdbcWatermark resultWatermark;

    PipeExecutionHooks(WorkerStart start, InputStream input, OutputStream output) {
        this.start = start; this.input = input; this.output = output;
        this.runId = start.runId; this.generation = start.generation;
        this.snapshotHash = start.snapshotHash; this.nonce = start.nonce;
        this.diagnosticsVersion = start.diagnosticsVersion; this.rejectPlan = start.rejectArtifactPlan;
        this.cardinalityVersion = start.cardinalityVersion;
    }

    /** Protocol-only context cannot issue execution permits or open sources. */
    PipeExecutionHooks(RejectProtocolContext context, InputStream input, OutputStream output) {
        this.start = null; this.input = input; this.output = output;
        this.runId = context.runId; this.generation = context.generation;
        this.snapshotHash = context.snapshotHash; this.nonce = context.nonce;
        this.diagnosticsVersion = NodeMetrics.VERSION; this.rejectPlan = context.plan;
        this.cardinalityVersion = 0;
    }

    void resultWatermark(com.sqlmanager.etl.connector.jdbc.JdbcWatermark value) { this.resultWatermark = value; }

    @Override public void checkMayWrite() throws Exception {
        String decision = request("MAY_WRITE", null);
        switch (decision) {
            case "ACKNOWLEDGED" -> { }
            case "CANCELLED" -> throw new Halt(FailureCode.CANCELLED);
            case "LEASE_LOST" -> throw new Halt(FailureCode.LEASE_LOST);
            case "ADMISSION_DENIED" -> throw new Halt(FailureCode.ADMISSION_DENIED);
            default -> throw WorkerJson.invalid();
        }
    }

    @Override public CommitDecision beforeCommit() throws Exception {
        return switch (request("BEFORE_COMMIT", null)) {
            case "ACKNOWLEDGED" -> CommitDecision.ACKNOWLEDGED;
            case "REJECTED" -> CommitDecision.REJECTED;
            // In particular, an EOF/invalid ACK never becomes REJECTED.
            default -> throw WorkerJson.invalid();
        };
    }

    @Override public void afterCommit() throws Exception { acknowledged("AFTER_COMMIT", null); }
    @Override public void afterRollback() throws Exception { acknowledged("AFTER_ROLLBACK", null); }
    @Override public void outcomeUnknown() throws Exception { acknowledged("OUTCOME_UNKNOWN", null); }

    /** R8-B5: emits a real-time LOG telemetry frame bound to this run's protocol sequence. */
    void emitLog(String level, String nodeId, String message) throws IOException {
        ObjectNode extra = WorkerJson.JSON.createObjectNode();
        String safeLevel = (level == null || level.isBlank()) ? "INFO" : level.trim().toUpperCase(java.util.Locale.ROOT);
        String safeNode = nodeId == null ? "" : (nodeId.length() > 128 ? nodeId.substring(0, 128) : nodeId);
        String safeMsg = message == null ? "" : (message.length() > 2048 ? message.substring(0, 2048) : message);
        extra.put("level", safeLevel);
        extra.put("nodeId", safeNode);
        extra.put("message", safeMsg);
        sendTelemetryFrame("LOG", extra);
    }

    /** R8-B5: emits a real-time PROGRESS telemetry frame with per-node counters and duration. */
    void emitProgress(String nodeId, long rowsRead, long rowsWritten, long durationMs) throws IOException {
        ObjectNode extra = WorkerJson.JSON.createObjectNode();
        String safeNode = (nodeId == null || nodeId.isBlank()) ? "pipeline" : (nodeId.length() > 128 ? nodeId.substring(0, 128) : nodeId);
        extra.put("nodeId", safeNode);
        extra.put("rowsRead", Math.max(0L, rowsRead));
        extra.put("rowsWritten", Math.max(0L, rowsWritten));
        extra.put("durationMs", Math.max(0L, durationMs));
        sendTelemetryFrame("PROGRESS", extra);
    }

    private synchronized void sendTelemetryFrame(String type, ObjectNode payload) throws IOException {
        if (sequence == Long.MAX_VALUE) throw WorkerJson.invalid();
        long seq = sequence + 1;
        ObjectNode frame = WorkerJson.JSON.createObjectNode()
                .put("protocolVersion", 1)
                .put("type", type)
                .put("runId", runId)
                .put("generation", generation)
                .put("snapshotHash", snapshotHash)
                .put("nonce", nonce)
                .put("seq", seq);
        frame.setAll(payload);
        byte[] bytes = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WorkerJson.FRAME_BYTES) throw WorkerJson.invalid();
        sequence = seq;
        output.write(bytes);
        output.write('\n');
        output.flush();
        ObjectNode ack = WorkerJson.readFrame(input, WorkerJson.FRAME_BYTES);
        WorkerJson.fields(ack, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "decision");
        boolean valid = WorkerJson.same(WorkerJson.integer(ack, "protocolVersion", 1, Long.MAX_VALUE), 1L);
        valid &= WorkerJson.same(WorkerJson.text(ack, "type", 32, false), "ACK");
        valid &= WorkerJson.same(WorkerJson.text(ack, "runId", 36, false), runId);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "generation", 1, Long.MAX_VALUE), generation);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "snapshotHash"), snapshotHash);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "nonce"), nonce);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "seq", 1, Long.MAX_VALUE), seq);
        String decision = WorkerJson.text(ack, "decision", 32, false);
        if (!valid || !"ACKNOWLEDGED".equals(decision)) throw WorkerJson.invalid();
    }

    /** EXP-11D: every BEFORE_COMMIT/AFTER_COMMIT names the sink whose transaction is at its boundary. */
    @Override public void selectSink(String sinkNodeId) {
        if (sinkNodeId == null || sinkNodeId.isEmpty()) throw new IllegalArgumentException("DAG_SINK_ARGUMENT");
        currentSink = sinkNodeId;
    }

    @Override public void clearSink() { currentSink = null; }

    boolean multiSink() { return start != null && start.fileDagPlan != null && start.fileDagPlan.multiSink(); }

    void fileOutputCommitted(ObjectNode artifact) throws Exception {
        if (!fileOutputEnabled() || artifact == null) throw WorkerJson.invalid();
        WorkerJson.fields(artifact, "artifactId", "nodeId", "format", "sizeBytes", "sha256", "rowCount");
        FileDagSnapshotPlan.Sink dagFileSink = (start.fileDagPlan != null && currentSink != null
                && start.fileDagOutputs != null && start.fileDagOutputs.containsKey(currentSink))
                ? start.fileDagPlan.sinks.get(currentSink) : null;
        FileArtifactExecutor.OutputSpec dagSpec = dagFileSink != null && dagFileSink.isFileSink()
                ? dagFileSink.fileOutputSpec : null;
        FileArtifactExecutor.OutputSpec rejectPrimary = start.rejectExecutionPlan == null ? null : start.rejectExecutionPlan.output();
        String artifactId = dagSpec != null ? start.fileDagOutputs.get(currentSink).artifactId()
                : rejectPrimary != null ? rejectPlan.identity().path("mainArtifactId").textValue()
                : start.fileOutputPlan != null ? start.fileOutputArtifactId : start.jdbcFileOutputArtifactId;
        String nodeId = dagSpec != null ? dagSpec.nodeId()
                : rejectPrimary != null ? rejectPrimary.nodeId()
                : start.fileOutputPlan != null ? start.fileOutputPlan.nodeId : start.jdbcFileOutputPlan.nodeId;
        String format = dagSpec != null ? dagSpec.outputFormat().name()
                : rejectPrimary != null ? rejectPrimary.outputFormat().name()
                : start.fileOutputPlan != null ? start.fileOutputPlan.outputFormat.name() : start.jdbcFileOutputPlan.outputFormat.name();
        long minimumBytes = dagSpec != null ? dagSpec.outputFormat().minimumBytes()
                : rejectPrimary != null ? rejectPrimary.outputFormat().minimumBytes() : start.fileOutputPlan != null
                ? start.fileOutputPlan.outputFormat.minimumBytes() : start.jdbcFileOutputPlan.outputFormat.minimumBytes();
        long maxBytes = dagSpec != null ? dagSpec.maxBytes()
                : rejectPrimary != null ? rejectPrimary.maxBytes() : start.fileOutputPlan != null ? start.fileOutputPlan.maxBytes : start.jdbcFileOutputPlan.maxBytes;
        long maxRows = dagSpec != null ? dagSpec.maxRows()
                : rejectPrimary != null ? rejectPrimary.maxRows() : start.fileOutputPlan != null ? start.fileOutputPlan.maxRows : start.jdbcFileOutputPlan.maxRows;
        if (!WorkerJson.same(WorkerJson.text(artifact, "artifactId", 64, false), artifactId)
                || !WorkerJson.same(WorkerJson.text(artifact, "nodeId", 128, false), nodeId)
                || !WorkerJson.same(WorkerJson.text(artifact, "format", 16, false), format)
                || WorkerJson.integer(artifact, "sizeBytes", minimumBytes, maxBytes) < minimumBytes
                || !WorkerJson.text(artifact, "sha256", 64, false).matches("[0-9a-f]{64}")
                || WorkerJson.integer(artifact, "rowCount", 0, maxRows) < 0) {
            throw WorkerJson.invalid();
        }
        if ("NDJSON".equals(format)
                && (artifact.get("sizeBytes").longValue() == 0) != (artifact.get("rowCount").longValue() == 0)) {
            throw WorkerJson.invalid();
        }
        if (!"ACKNOWLEDGED".equals(request("AFTER_COMMIT", null, artifact))) throw WorkerJson.invalid();
    }

    void rejectPublish(ObjectNode descriptor) throws Exception {
        ObjectNode artifact = selectedRejectDescriptor(descriptor);
        if (!"ACKNOWLEDGED".equals(request("REJECT_PUBLISH", null, artifact))) throw WorkerJson.invalid();
    }

    RejectArtifactObservation rejectPublished(ObjectNode descriptor) throws Exception {
        ObjectNode artifact = selectedRejectDescriptor(descriptor);
        if (!"ACKNOWLEDGED".equals(request("REJECT_PUBLISHED", null, artifact))) throw WorkerJson.invalid();
        ObjectNode observation = WorkerJson.JSON.createObjectNode().put("schemaVersion", 1).put("status", "CONFIRMED");
        observation.set("artifact", artifact);
        return RejectArtifactObservation.parse(rejectPlan, observation);
    }

    private ObjectNode selectedRejectDescriptor(ObjectNode descriptor) throws IOException {
        if (start == null || start.rejectExecutionPlan == null || rejectPlan == null) throw WorkerJson.invalid();
        return RejectArtifactWriter.Descriptor.parse(rejectPlan, descriptor).json();
    }

    void result(ExecutionResult result) throws Exception {
        result(result, null);
    }

    void result(ExecutionResult result, NodeMetrics metrics) throws Exception {
        result(result, metrics, (RejectArtifactObservation) null);
    }

    void result(ExecutionResult result, NodeMetrics metrics, RejectArtifactObservation reject) throws Exception {
        validateResult(result);
        if ((diagnosticsVersion == 0) != (metrics == null) || (rejectPlan == null) != (reject == null)) throw WorkerJson.invalid();
        ObjectNode diagnostics = metrics == null ? null : NodeDiagnostics.encode(metrics);
        ObjectNode observation = reject == null ? null : RejectArtifactObservation.parse(rejectPlan, reject.json()).json();
        if (!"ACKNOWLEDGED".equals(request("RESULT", result, null, diagnostics, observation, null))) throw WorkerJson.invalid();
    }

    /** EXP-11D: the v6 RESULT carries the per-sink section beside the run-level summary. */
    void result(ExecutionResult result, NodeMetrics metrics, ArrayNode sinks) throws Exception {
        validateResult(result);
        if (sinks == null || (diagnosticsVersion == 0) != (metrics == null)) throw WorkerJson.invalid();
        ObjectNode diagnostics = metrics == null ? null : NodeDiagnostics.encode(metrics);
        if (!"ACKNOWLEDGED".equals(request("RESULT", result, null, diagnostics, null, sinks))) throw WorkerJson.invalid();
    }

    synchronized void previewResult(PreviewExecutor.PreviewOutcome outcome, NodeMetrics metrics) throws Exception {
        if (start == null || start.previewPlan == null || start.previewVersion != PreviewSnapshotPlan.VERSION
                || diagnosticsVersion != NodeMetrics.VERSION || metrics == null || outcome == null) {
            throw WorkerJson.invalid();
        }
        if (sequence == Long.MAX_VALUE) throw WorkerJson.invalid();
        boolean succeeded = "SUCCEEDED".equals(outcome.status());
        boolean failed = "FAILED".equals(outcome.status());
        if ((!succeeded && !failed)
                || (succeeded != (outcome.code() == FailureCode.NONE))
                || (!succeeded && (outcome.sampleRows() != 0 || !outcome.rows().isEmpty()
                        || outcome.truncated() || outcome.truncationReason() != com.sqlmanager.etl.connector.jdbc.PreviewLimitReached.Reason.NONE))
                || (outcome.truncated() == (outcome.truncationReason() == com.sqlmanager.etl.connector.jdbc.PreviewLimitReached.Reason.NONE))
                || outcome.readRows() < 0 || outcome.sampleRows() < 0 || outcome.rows().size() != outcome.sampleRows()
                || outcome.valueBytes() < 0 || outcome.elapsedMillis() < 0) {
            throw WorkerJson.invalid();
        }
        ObjectNode diagnostics = NodeDiagnostics.encode(metrics);
        long seq = sequence + 1;
        ObjectNode frame = WorkerJson.JSON.createObjectNode()
                .put("protocolVersion", 1)
                .put("type", "PREVIEW_RESULT")
                .put("runId", runId)
                .put("generation", generation)
                .put("snapshotHash", snapshotHash)
                .put("nonce", nonce)
                .put("seq", seq)
                .put("status", outcome.status())
                .put("code", outcome.code().name())
                .put("targetNodeId", outcome.targetNodeId())
                .put("readRows", outcome.readRows())
                .put("sampleRows", outcome.sampleRows())
                .put("valueBytes", outcome.valueBytes())
                .put("elapsedMillis", outcome.elapsedMillis())
                .put("truncated", outcome.truncated())
                .put("truncationReason", outcome.truncationReason().name());
        frame.set("fields", outcome.fields().deepCopy());
        frame.set("rows", outcome.rows().deepCopy());
        frame.set("diagnostics", diagnostics);
        byte[] bytes = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > PreviewSnapshotPlan.PREVIEW_FRAME_BYTES) throw WorkerJson.invalid();
        sequence = seq;
        output.write(bytes);
        output.write('\n');
        output.flush();
        ObjectNode ack = WorkerJson.readFrame(input, WorkerJson.FRAME_BYTES);
        WorkerJson.fields(ack, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "decision");
        boolean valid = WorkerJson.same(WorkerJson.integer(ack, "protocolVersion", 1, Long.MAX_VALUE), 1L);
        valid &= WorkerJson.same(WorkerJson.text(ack, "type", 32, false), "ACK");
        valid &= WorkerJson.same(WorkerJson.text(ack, "runId", 36, false), runId);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "generation", 1, Long.MAX_VALUE), generation);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "snapshotHash"), snapshotHash);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "nonce"), nonce);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "seq", 1, Long.MAX_VALUE), seq);
        String decision = WorkerJson.text(ack, "decision", 32, false);
        if (!valid || !"ACKNOWLEDGED".equals(decision)) throw WorkerJson.invalid();
    }

    private void acknowledged(String type, ExecutionResult result) throws Exception {
        if (!"ACKNOWLEDGED".equals(request(type, result))) throw WorkerJson.invalid();
    }

    private String request(String type, ExecutionResult result) throws IOException {
        return request(type, result, null);
    }

    private synchronized String request(String type, ExecutionResult result, ObjectNode artifact) throws IOException {
        return request(type, result, artifact, null);
    }

    private synchronized String request(String type, ExecutionResult result, ObjectNode artifact, ObjectNode diagnostics) throws IOException {
        return request(type, result, artifact, diagnostics, null);
    }

    private synchronized String request(String type, ExecutionResult result, ObjectNode artifact, ObjectNode diagnostics,
                                        ObjectNode reject) throws IOException {
        return request(type, result, artifact, diagnostics, reject, null);
    }

    private synchronized String request(String type, ExecutionResult result, ObjectNode artifact, ObjectNode diagnostics,
                                        ObjectNode reject, ArrayNode sinks) throws IOException {
        if (start == null && !"RESULT".equals(type)) throw WorkerJson.invalid();
        boolean role = "REJECT_PUBLISH".equals(type) || "REJECT_PUBLISHED".equals(type);
        if (role && (rejectPlan == null || start == null || artifact == null)) throw WorkerJson.invalid();
        if (artifact != null && !role && (!"AFTER_COMMIT".equals(type) || !fileOutputEnabled())) throw WorkerJson.invalid();
        if (diagnostics != null && (!"RESULT".equals(type) || diagnosticsVersion != NodeMetrics.VERSION)) throw WorkerJson.invalid();
        if ((rejectPlan == null) != (reject == null) && "RESULT".equals(type)) throw WorkerJson.invalid();
        if (sinks != null && !"RESULT".equals(type)) throw WorkerJson.invalid();
        if (sequence == Long.MAX_VALUE) throw WorkerJson.invalid();
        long seq = sequence + 1;
        ObjectNode frame = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("type", type)
                .put("runId", runId).put("generation", generation).put("snapshotHash", snapshotHash)
                .put("nonce", nonce).put("seq", seq);
        if (result != null) {
            frame.put("status", result.status().name()).put("code", result.code().name())
                    .put("targetState", result.targetState().name()).put("readRows", result.readRows())
                    .put("batchedRows", result.batchedRows()).put("valueBytes", result.valueBytes())
                    .put("elapsedMillis", result.elapsedMillis());
            // Only a stateful snapshot may widen cardinality (batchedRows > readRows, or 0 -> 1).
            if (cardinalityVersion != 0) frame.put("cardinalityVersion", cardinalityVersion);
        }
        if ("RESULT".equals(type) && resultWatermark != null && result.status() == ExecutionResult.Status.SUCCEEDED) {
            ObjectNode cursor = frame.putObject("watermark");
            cursor.set("cols", WorkerJson.JSON.valueToTree(resultWatermark.columns()));
            cursor.set("typeTags", WorkerJson.JSON.valueToTree(resultWatermark.typeTags()));
            // The wire format permits only JSON scalars. Use ISO text for JDBC time values.
            cursor.set("values", WorkerJson.JSON.valueToTree(resultWatermark.values().stream()
                    .map(v -> v instanceof java.time.temporal.TemporalAccessor ? v.toString() : v).toList()));
        }
        if (multiSink() && ("BEFORE_COMMIT".equals(type) || "AFTER_COMMIT".equals(type))) {
            // EXP-11D: the commit boundary is always bound to exactly one frozen sink.
            if (currentSink == null) throw WorkerJson.invalid();
            frame.put("sinkNodeId", currentSink);
        }
        if (artifact != null) frame.set("artifact", artifact.deepCopy());
        if (diagnostics != null) frame.set("diagnostics", diagnostics.deepCopy());
        if (reject != null) frame.set("rejectArtifact", reject.deepCopy());
        if (sinks != null) frame.set("sinks", sinks.deepCopy());
        byte[] bytes = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WorkerJson.FRAME_BYTES) throw WorkerJson.invalid();
        if ("RESULT".equals(type) && (sinks != null || rejectPlan != null)) {
            int expected = (sinks != null ? 1 : 0) + (diagnostics != null ? 1 : 0) + (reject != null ? 1 : 0);
            ResultFrameBudget.validate(bytes, expected);
        }
        if (role) RejectRoleFrameBudget.validate(bytes);
        // Local rejection is still invisible to the parent. Once any write can begin, even
        // a partial write/flush/lost ACK may have been observed: never roll this value back.
        sequence = seq;
        output.write(bytes);
        output.write('\n');
        output.flush();
        ObjectNode ack = WorkerJson.readFrame(input, WorkerJson.FRAME_BYTES);
        WorkerJson.fields(ack, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "decision");
        boolean valid = WorkerJson.same(WorkerJson.integer(ack, "protocolVersion", 1, Long.MAX_VALUE), 1L);
        valid &= WorkerJson.same(WorkerJson.text(ack, "type", 32, false), "ACK");
        valid &= WorkerJson.same(WorkerJson.text(ack, "runId", 36, false), runId);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "generation", 1, Long.MAX_VALUE), generation);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "snapshotHash"), snapshotHash);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "nonce"), nonce);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "seq", 1, Long.MAX_VALUE), seq);
        String decision = WorkerJson.text(ack, "decision", 32, false);
        if (!valid || !DECISIONS.contains(decision)) throw WorkerJson.invalid();
        return decision;
    }

    private boolean fileOutputEnabled() {
        return start != null && (start.fileOutputPlan != null || start.jdbcFileOutputPlan != null
                || (start.rejectExecutionPlan != null && start.rejectExecutionPlan.output() != null)
                || (start.fileDagPlan != null && start.fileDagOutputs != null && !start.fileDagOutputs.isEmpty()));
    }

    private static void validateResult(ExecutionResult result) throws IOException {
        if (result == null || result.status() == null || result.code() == null || result.targetState() == null
                || result.readRows() < 0 || result.batchedRows() < 0 || result.valueBytes() < 0 || result.elapsedMillis() < 0) throw WorkerJson.invalid();
        boolean valid = switch (result.status()) {
            case SUCCEEDED -> result.targetState() == ExecutionResult.TargetState.COMMITTED && result.code() == FailureCode.NONE;
            case FAILED -> (result.targetState() == ExecutionResult.TargetState.NOT_STARTED
                    || result.targetState() == ExecutionResult.TargetState.ROLLED_BACK
                    || result.targetState() == ExecutionResult.TargetState.PARTIALLY_COMMITTED) && result.code() != FailureCode.NONE;
            case ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN -> result.targetState() == ExecutionResult.TargetState.UNKNOWN
                    && result.code() != FailureCode.NONE;
        };
        if (!valid) throw WorkerJson.invalid();
    }
}
