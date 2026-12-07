package com.sqlmanager.etl.runtime;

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
final class PipeExecutionHooks implements ExecutionHooks {
    private static final Set<String> DECISIONS = Set.of("ACKNOWLEDGED", "REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED");
    private final WorkerStart start;
    private final InputStream input;
    private final OutputStream output;
    private long sequence;

    PipeExecutionHooks(WorkerStart start, InputStream input, OutputStream output) {
        this.start = start; this.input = input; this.output = output;
    }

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

    void fileOutputCommitted(ObjectNode artifact) throws Exception {
        if (!fileOutputEnabled() || artifact == null) throw WorkerJson.invalid();
        WorkerJson.fields(artifact, "artifactId", "nodeId", "format", "sizeBytes", "sha256", "rowCount");
        String artifactId = start.fileOutputPlan != null ? start.fileOutputArtifactId : start.jdbcFileOutputArtifactId;
        String nodeId = start.fileOutputPlan != null ? start.fileOutputPlan.nodeId : start.jdbcFileOutputPlan.nodeId;
        String format = start.fileOutputPlan != null ? start.fileOutputPlan.outputFormat.name() : start.jdbcFileOutputPlan.outputFormat.name();
        long minimumBytes = start.fileOutputPlan != null
                ? start.fileOutputPlan.outputFormat.minimumBytes() : start.jdbcFileOutputPlan.outputFormat.minimumBytes();
        long maxBytes = start.fileOutputPlan != null ? start.fileOutputPlan.maxBytes : start.jdbcFileOutputPlan.maxBytes;
        long maxRows = start.fileOutputPlan != null ? start.fileOutputPlan.maxRows : start.jdbcFileOutputPlan.maxRows;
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

    void result(ExecutionResult result) throws Exception {
        result(result, null);
    }

    void result(ExecutionResult result, NodeMetrics metrics) throws Exception {
        validateResult(result);
        if ((start.diagnosticsVersion == 0) != (metrics == null)) throw WorkerJson.invalid();
        ObjectNode diagnostics = metrics == null ? null : NodeDiagnostics.encode(metrics);
        if (!"ACKNOWLEDGED".equals(request("RESULT", result, null, diagnostics))) throw WorkerJson.invalid();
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
        if (artifact != null && (!"AFTER_COMMIT".equals(type) || !fileOutputEnabled())) throw WorkerJson.invalid();
        if (diagnostics != null && (!"RESULT".equals(type) || start.diagnosticsVersion != NodeMetrics.VERSION)) throw WorkerJson.invalid();
        if (sequence == Long.MAX_VALUE) throw WorkerJson.invalid();
        long seq = ++sequence;
        ObjectNode frame = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("type", type)
                .put("runId", start.runId).put("generation", start.generation).put("snapshotHash", start.snapshotHash)
                .put("nonce", start.nonce).put("seq", seq);
        if (result != null) {
            frame.put("status", result.status().name()).put("code", result.code().name())
                    .put("targetState", result.targetState().name()).put("readRows", result.readRows())
                    .put("batchedRows", result.batchedRows()).put("valueBytes", result.valueBytes())
                    .put("elapsedMillis", result.elapsedMillis());
        }
        if (artifact != null) frame.set("artifact", artifact.deepCopy());
        if (diagnostics != null) frame.set("diagnostics", diagnostics.deepCopy());
        byte[] bytes = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WorkerJson.FRAME_BYTES) throw WorkerJson.invalid();
        output.write(bytes);
        output.write('\n');
        output.flush();
        ObjectNode ack = WorkerJson.readFrame(input, WorkerJson.FRAME_BYTES);
        WorkerJson.fields(ack, "protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq", "decision");
        boolean valid = WorkerJson.same(WorkerJson.integer(ack, "protocolVersion", 1, Long.MAX_VALUE), 1L);
        valid &= WorkerJson.same(WorkerJson.text(ack, "type", 32, false), "ACK");
        valid &= WorkerJson.same(WorkerJson.text(ack, "runId", 36, false), start.runId);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "generation", 1, Long.MAX_VALUE), start.generation);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "snapshotHash"), start.snapshotHash);
        valid &= WorkerJson.same(WorkerJson.hex(ack, "nonce"), start.nonce);
        valid &= WorkerJson.same(WorkerJson.integer(ack, "seq", 1, Long.MAX_VALUE), seq);
        String decision = WorkerJson.text(ack, "decision", 32, false);
        if (!valid || !DECISIONS.contains(decision)) throw WorkerJson.invalid();
        return decision;
    }

    private boolean fileOutputEnabled() {
        return start.fileOutputPlan != null || start.jdbcFileOutputPlan != null;
    }

    private static void validateResult(ExecutionResult result) throws IOException {
        if (result == null || result.status() == null || result.code() == null || result.targetState() == null
                || result.readRows() < 0 || result.batchedRows() < 0 || result.valueBytes() < 0 || result.elapsedMillis() < 0) throw WorkerJson.invalid();
        boolean valid = switch (result.status()) {
            case SUCCEEDED -> result.targetState() == ExecutionResult.TargetState.COMMITTED && result.code() == FailureCode.NONE;
            case FAILED -> (result.targetState() == ExecutionResult.TargetState.NOT_STARTED
                    || result.targetState() == ExecutionResult.TargetState.ROLLED_BACK) && result.code() != FailureCode.NONE;
            case ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN -> result.targetState() == ExecutionResult.TargetState.UNKNOWN
                    && result.code() != FailureCode.NONE;
        };
        if (!valid) throw WorkerJson.invalid();
    }
}
