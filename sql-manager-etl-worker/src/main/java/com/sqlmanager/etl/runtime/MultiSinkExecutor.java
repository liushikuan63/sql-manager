package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcObservations;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * EXP-11D: serial multi-sink execution. Each sink tour owns its subgraph read, its own connection,
 * its own transaction and exactly one commit; the next tour only starts after the previous
 * AFTER_COMMIT was acknowledged. There is no compensation, retry, XA or parallel commit.
 */
final class MultiSinkExecutor {
    private final OutboundSinkExecutor outboundExecutor;

    MultiSinkExecutor() {
        this(new OutboundSinkExecutor());
    }

    MultiSinkExecutor(OutboundSinkExecutor outboundExecutor) {
        this.outboundExecutor = outboundExecutor == null ? new OutboundSinkExecutor() : outboundExecutor;
    }
    /** Opens one frozen target connection by its trusted connection id. */
    interface Connections { Connection open(long connectionId) throws Exception; }

    /** Builds the source of one sink tour; tests substitute an in-memory reader. */
    interface Sources {
        default void prepare() throws Exception { }
        RecordSource open(FileDagSnapshotPlan.Sink sink);
    }

    /** Names the sink whose commit boundary is in flight, so the protocol frame can bind it. */
    interface SinkSelection {
        void selectSink(String sinkNodeId);
        void clearSink();
    }

    static final class Outcome {
        final ExecutionResult primary;
        final ArrayNode sinks;

        Outcome(ExecutionResult primary, ArrayNode sinks) {
            this.primary = primary;
            this.sinks = sinks;
        }
    }

    /** One sink's observation; an aborted sink has no execution result at all. */
    private static final class Observed {
        final String status;
        final String code;
        final String targetState;
        final long readRows, batchedRows, valueBytes, elapsedMillis;

        Observed(String status, String code, String targetState, long readRows, long batchedRows, long valueBytes,
                 long elapsedMillis) {
            this.status = status;
            this.code = code;
            this.targetState = targetState;
            this.readRows = readRows;
            this.batchedRows = batchedRows;
            this.valueBytes = valueBytes;
            this.elapsedMillis = elapsedMillis;
        }

        static Observed of(ExecutionResult result) {
            return new Observed(result.status().name(), result.code().name(), result.targetState().name(),
                    result.readRows(), result.batchedRows(), result.valueBytes(), result.elapsedMillis());
        }

        static Observed notStarted() {
            return new Observed("NOT_STARTED", FailureCode.NONE.name(), ExecutionResult.TargetState.NOT_STARTED.name(),
                    0L, 0L, 0L, 0L);
        }

        boolean succeeded() { return "SUCCEEDED".equals(status); }
        boolean unknown() {
            return "COMMIT_OUTCOME_UNKNOWN".equals(status) || "ROLLBACK_OUTCOME_UNKNOWN".equals(status);
        }
    }

    Outcome execute(FileDagSnapshotPlan plan, Sources sources, Connections connections, ExecutionHooks hooks,
                    SinkSelection selection, long started, NodeMetrics metrics) {
        return execute(plan, sources, connections, hooks, selection, started, metrics, Map.of(), null, Map.of());
    }

    Outcome execute(FileDagSnapshotPlan plan, Sources sources, Connections connections, ExecutionHooks hooks,
                    SinkSelection selection, long started, NodeMetrics metrics,
                    Map<String, FileDagSnapshotPlan.OutputTarget> fileOutputs,
                    PipeExecutionHooks pipeHooks, Map<String, String> secrets) {
        List<String> nodeIds = new ArrayList<>(plan.sinks.keySet());
        ArrayNode observations = WorkerJson.JSON.createArrayNode();
        long readRows = 0L;
        long batchedRows = 0L;
        long valueBytes = 0L;
        boolean abort = false;
        boolean anyCommitted = false;
        boolean anyUncommitted = false;
        boolean anyUnknown = false;
        String firstFailure = null;
        String firstFailureTarget = null;
        // A shared input may belong only to later tours. Read, bound and close all such inputs
        // before opening even the first target; do not fabricate a rollback for this failure.
        try {
            sources.prepare();
        } catch (Exception failure) {
            FailureCode code = failure instanceof PhysicalConnectionVerifier.PreflightFailure preflight
                    ? preflight.code : RecordJdbcExecutor.readFailureCode(failure);
            ExecutionResult primary = new ExecutionResult(ExecutionResult.Status.FAILED, code,
                    ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0,
                    Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
            for (String nodeId : nodeIds) {
                observations.add(observation(nodeId, observations.isEmpty() ? Observed.of(primary) : Observed.notStarted()));
            }
            return new Outcome(primary, observations);
        }
        for (String nodeId : nodeIds) {
            FileDagSnapshotPlan.Sink sink = plan.sink(nodeId);
            Observed observed;
            if (abort) {
                // Nothing after the first failure starts: no connection, no write, zero counters.
                observed = Observed.notStarted();
            } else if (sink.isFileSink()) {
                ExecutionResult executed;
                try {
                    FileDagSnapshotPlan.OutputTarget outTarget = fileOutputs == null ? null : fileOutputs.get(nodeId);
                    if (outTarget == null || pipeHooks == null) {
                        throw new IllegalArgumentException("DAG_FILE_SINK_OUTPUT_MISSING");
                    }
                    selection.selectSink(nodeId);
                    RecordSource records = sources.open(sink);
                    executed = new FileArtifactExecutor().execute(sink.fileOutputSpec, records,
                            outTarget.root(), outTarget.artifactId(), hooks, pipeHooks, started, metrics);
                } catch (Exception failure) {
                    executed = notStarted(failure, started);
                } finally {
                    selection.clearSink();
                }
                observed = Observed.of(executed);
            } else if (sink.isOutbound()) {
                ExecutionResult executed;
                try {
                    selection.selectSink(nodeId);
                    RecordSource records = sources.open(sink);
                    executed = outboundExecutor.execute(nodeId, sink.kind, sink.outboundConfig,
                            sink.outboundSchema, records, sink.outboundBudgets, hooks, started, metrics,
                            secrets == null ? Map.of() : secrets);
                } catch (Exception failure) {
                    executed = notStarted(failure, started);
                } finally {
                    selection.clearSink();
                }
                observed = Observed.of(executed);
            } else {
                Connection target = null;
                ExecutionResult executed;
                try {
                    target = connections.open(sink.table.connectionId);
                    PhysicalConnectionVerifier.verify(target, sink.table);
                    selection.selectSink(nodeId);
                    RecordSource records = sources.open(sink);
                    executed = new RecordJdbcExecutor().execute(records, target, sink.records, hooks,
                            metrics == null ? JdbcObservations.NONE : metrics.jdbcSink(nodeId));
                } catch (Exception failure) {
                    executed = notStarted(failure, started);
                    selection.clearSink();
                } finally {
                    close(target);
                }
                observed = Observed.of(executed);
            }
            observations.add(observation(nodeId, observed));
            readRows += observed.readRows;
            batchedRows += observed.batchedRows;
            valueBytes += observed.valueBytes;
            if (observed.succeeded()) {
                anyCommitted = true;
            } else if (observed.unknown()) {
                anyUnknown = true;
                if (firstFailure == null) firstFailure = observed.code;
                abort = true;
            } else {
                anyUncommitted = true;
                if (firstFailure == null && !FailureCode.NONE.name().equals(observed.code)) {
                    firstFailure = observed.code;
                    firstFailureTarget = observed.targetState;
                }
                abort = true;
            }
        }
        long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        ExecutionResult primary;
        if (anyUnknown) {
            primary = new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN,
                    FailureCode.valueOf(firstFailure == null ? FailureCode.COMMIT_FAILED.name() : firstFailure),
                    ExecutionResult.TargetState.UNKNOWN, readRows, batchedRows, valueBytes, elapsed);
        } else if (anyUncommitted && anyCommitted) {
            // At least one durable commit and at least one definitely uncommitted sink.
            primary = new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.valueOf(firstFailure),
                    ExecutionResult.TargetState.PARTIALLY_COMMITTED, readRows, batchedRows, valueBytes, elapsed);
        } else if (anyUncommitted) {
            primary = new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.valueOf(firstFailure),
                    ExecutionResult.TargetState.valueOf(firstFailureTarget), readRows, batchedRows, valueBytes, elapsed);
        } else {
            primary = new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                    ExecutionResult.TargetState.COMMITTED, readRows, batchedRows, valueBytes, elapsed);
        }
        return new Outcome(primary, observations);
    }

    private static ExecutionResult notStarted(Exception failure, long started) {
        FailureCode code = failure instanceof ExecutionHooks.Halt halt ? halt.code()
                : failure instanceof PhysicalConnectionVerifier.PreflightFailure preflight ? preflight.code
                : FailureCode.INVALID_CONNECTION;
        if (code == FailureCode.NONE) code = FailureCode.INVALID_CONNECTION;
        return new ExecutionResult(ExecutionResult.Status.FAILED, code, ExecutionResult.TargetState.NOT_STARTED,
                0, 0, 0, Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
    }

    private static ObjectNode observation(String nodeId, Observed result) {
        return WorkerJson.JSON.createObjectNode().put("nodeId", nodeId)
                .put("status", result.status).put("code", result.code)
                .put("targetState", result.targetState).put("readRows", result.readRows)
                .put("batchedRows", result.batchedRows).put("valueBytes", result.valueBytes)
                .put("elapsedMillis", result.elapsedMillis);
    }

    private static void close(Connection connection) {
        if (connection != null) try { connection.close(); } catch (Exception ignored) { /* Process exit discards it. */ }
    }
}
