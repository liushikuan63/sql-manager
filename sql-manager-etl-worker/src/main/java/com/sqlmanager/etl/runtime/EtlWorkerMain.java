package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchExecutor;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcObservations;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import java.io.BufferedInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;

/**
 * Java 21 child-process entry. Its only control plane is its parent's private NDJSON pipes.
 * No arguments, HTTP listener, SQL-script runner, credential files or alternate driver path.
 */
public final class EtlWorkerMain {
    private EtlWorkerMain() { }

    public static void main(String[] args) {
        // Keep raw pipe IO: PrintStream would silently swallow a broken protocol stdout pipe.
        InputStream input = new FileInputStream(FileDescriptor.in);
        OutputStream output = new FileOutputStream(FileDescriptor.out);
        PrintStream errors = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        // Third-party drivers must never write diagnostics/SQL/URLs to either process stream.
        PrintStream discarded = new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
        System.setOut(discarded);
        System.setErr(discarded);
        int exit;
        try {
            if (args == null || args.length != 0) {
                errors.println("WORKER_PROTOCOL_ERROR");
                exit = 1;
            } else {
                exit = run(input, output, errors, EtlWorkerMain::openConnection,
                        "1".equals(System.getenv("SQL_MANAGER_ETL_NODE_DIAGNOSTICS")),
                        "1".equals(System.getenv("SQL_MANAGER_ETL_REJECT_ARTIFACT")),
                        "1".equals(System.getenv("SQL_MANAGER_ETL_PREVIEW")));
            }
        } catch (Throwable failure) {
            errors.println("WORKER_INTERNAL_ERROR");
            exit = 2;
        }
        System.exit(exit);
    }

    /** Package-private seams are tests only; production always uses DriverManager and the real executor. */
    static int run(InputStream input, OutputStream output, PrintStream errors, ConnectionOpener opener) {
        return run(input, output, errors, opener, false);
    }

    static int run(InputStream input, OutputStream output, PrintStream errors, ConnectionOpener opener, boolean diagnosticsRequested) {
        return run(input, output, errors, opener, diagnosticsRequested, false);
    }

    static int run(InputStream input, OutputStream output, PrintStream errors, ConnectionOpener opener,
                   boolean diagnosticsRequested, boolean rejectRequested) {
        return run(input, output, errors, opener, diagnosticsRequested, rejectRequested, false);
    }

    static int run(InputStream input, OutputStream output, PrintStream errors, ConnectionOpener opener,
                   boolean diagnosticsRequested, boolean rejectRequested, boolean previewRequested) {
        long started = System.nanoTime();
        BufferedInputStream pipe = new BufferedInputStream(input, 8192);
        WorkerStart start;
        try {
            KeyPair handshake = WorkerStart.newHandshakeKeyPair();
            byte[] hello = WorkerStart.hello(handshake.getPublic(), diagnosticsRequested, rejectRequested, previewRequested)
                    .toString().getBytes(StandardCharsets.UTF_8);
            if (hello.length > WorkerJson.FRAME_BYTES) throw WorkerJson.invalid();
            output.write(hello);
            output.write('\n');
            output.flush();
            start = WorkerStart.parseSealed(WorkerJson.readFrame(pipe, WorkerJson.START_BYTES),
                    handshake.getPrivate(), diagnosticsRequested, rejectRequested, previewRequested);
        } catch (Exception failure) {
            errors.println("WORKER_PROTOCOL_ERROR");
            return 1;
        }
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, pipe, output);
        NodeMetrics nodes = start.metrics;
        if (start.previewPlan != null) {
            return runPreview(start, hooks, opener, errors, started, nodes);
        }
        Connection source = null;
        Connection target = null;
        ExecutionResult result;
        ArrayNode sinkSection = null;
        RejectArtifactObservation reject = null;
        boolean executorEntered = false;
        try {
            hooks.checkMayWrite(); // No connection is opened without current ownership/admission.
            if (start.rejectExecutionPlan != null && start.rejectExecutionPlan.jdbc() != null) {
                SnapshotPlan.FrozenTable sink = start.rejectExecutionPlan.jdbc().sink();
                target = opener.open(start.connections.get(sink.connectionId));
                PhysicalConnectionVerifier.verify(target, sink);
                executorEntered = true;
                var outcome = new RejectJdbcArtifactExecutor().execute(start, target, hooks, started);
                result = outcome.primary();
                reject = outcome.reject();
            } else if (start.rejectExecutionPlan != null) {
                executorEntered = true;
                RejectFileArtifactExecutor.Outcome outcome = new RejectFileArtifactExecutor().execute(start.rejectExecutionPlan,
                        start.runId, start.generation, start.snapshotHash, start.rejectFileRoot, start.rejectOutputRoot,
                        hooks, started, nodes);
                result = outcome.primary();
                reject = outcome.reject();
            } else if (start.fileOutputPlan != null) {
                executorEntered = true;
                result = new FileArtifactExecutor().execute(start.fileOutputPlan, start.fileRoot, start.httpPolicy,
                        start.secrets, start.fileOutputRoot, start.fileOutputArtifactId, hooks, hooks, started, nodes);
            } else if (start.jdbcFileOutputPlan != null) {
                FileArtifactExecutor executor = new FileArtifactExecutor();
                source = opener.open(start.connections.get(start.jdbcFileOutputPlan.source.connectionId));
                PhysicalConnectionVerifier.verify(source, start.jdbcFileOutputPlan.source);
                hooks.checkMayWrite();
                FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics(nodes);
                RecordSource records = start.jdbcFileOutputPlan.source(source, hooks, started, metrics);
                source = null; // The source wrapper now owns the connection and the executor owns the wrapper.
                executorEntered = true;
                result = executor.execute(start.jdbcFileOutputPlan, records, metrics, start.jdbcFileOutputRoot,
                        start.jdbcFileOutputArtifactId, hooks, hooks, started);
            } else if (start.httpPlan != null) {
                target = opener.open(start.connections.get(start.httpPlan.sink.connectionId));
                PhysicalConnectionVerifier.verify(target, start.httpPlan.sink);
                RecordSource records = start.httpPlan.source(start.httpPolicy, start.secrets, hooks, started, nodes);
                executorEntered = true;
                result = new RecordJdbcExecutor().execute(records, target, start.httpPlan.records, hooks,
                        sinkObservations(nodes, start.httpPlan.sink.nodeId));
            } else if (start.filePlan != null) {
                target = opener.open(start.connections.get(start.filePlan.sink.connectionId));
                PhysicalConnectionVerifier.verify(target, start.filePlan.sink);
                RecordSource records = start.filePlan.source(start.fileRoot, hooks, started, nodes);
                executorEntered = true;
                result = new RecordJdbcExecutor().execute(records, target, start.filePlan.records, hooks,
                        sinkObservations(nodes, start.filePlan.sink.nodeId));
            } else if (start.fileDagPlan != null && start.fileDagPlan.multiSink()) {
                // EXP-11D / R5-B2: serial per-sink commit tours with single-pass shared source replay cache.
                executorEntered = true;
                MultiSinkExecutor.Connections dagConnections =
                        connectionId -> opener.open(start.connections.get(connectionId));
                try (var sources = start.fileDagPlan.replaySources(start.fileDagRoots, start.fileDagHttpPolicies,
                        dagConnections, start.secrets, hooks, started, nodes)) {
                    MultiSinkExecutor.Outcome outcome = new MultiSinkExecutor().execute(start.fileDagPlan,
                            sources, dagConnections, hooks, hooks, started, nodes,
                            start.fileDagOutputs, hooks, start.secrets);
                    result = outcome.primary;
                    sinkSection = outcome.sinks;
                }
            } else if (start.fileDagPlan != null) {
                target = opener.open(start.connections.get(start.fileDagPlan.sink.connectionId));
                PhysicalConnectionVerifier.verify(target, start.fileDagPlan.sink);
                RecordSource records = start.fileDagPlan.source(start.fileDagRoots, hooks, started, nodes);
                executorEntered = true;
                result = new RecordJdbcExecutor().execute(records, target, start.fileDagPlan.records, hooks,
                        sinkObservations(nodes, start.fileDagPlan.sink.nodeId));
            } else if (start.jdbcChainPlan != null) {
                source = opener.open(start.connections.get(start.jdbcChainPlan.sourceId()));
                start.jdbcChainPlan.verifySource(source);
                hooks.checkMayWrite();
                target = opener.open(start.connections.get(start.jdbcChainPlan.sink.connectionId));
                if (source == target) throw new PhysicalConnectionVerifier.PreflightFailure(FailureCode.INVALID_CONNECTION);
                PhysicalConnectionVerifier.verify(target, start.jdbcChainPlan.sink);
                RecordSource records = start.jdbcChainPlan.executeSource(source, hooks, started, nodes, start.queryParameters);
                executorEntered = true;
                result = new RecordJdbcExecutor().execute(records, target, start.jdbcChainPlan.records, hooks,
                        sinkObservations(nodes, start.jdbcChainPlan.sink.nodeId));
                hooks.resultWatermark(start.jdbcChainPlan.resultWatermark());
            } else {
                source = opener.open(start.connections.get(start.plan.source.connectionId));
                PhysicalConnectionVerifier.verify(source, start.plan.source);
                hooks.checkMayWrite();
                target = opener.open(start.connections.get(start.plan.sink.connectionId));
                if (source == target) throw new PhysicalConnectionVerifier.PreflightFailure(FailureCode.INVALID_CONNECTION);
                PhysicalConnectionVerifier.verify(target, start.plan.sink);
                executorEntered = true;
                result = new JdbcBatchExecutor().execute(source, target, start.plan.jdbc, hooks, nodes == null ? JdbcObservations.NONE
                        : nodes.jdbc(start.plan.source.nodeId, start.plan.mapNodeId, start.plan.sink.nodeId));
            }
        } catch (Exception failure) {
            if (executorEntered) {
                // There is no library result to assert a rollback/commit state from.
                bestEffortUnknown(hooks);
                errors.println("WORKER_INTERNAL_ERROR");
                return 2;
            }
            FailureCode code = failure instanceof ExecutionHooks.Halt halt ? halt.code()
                    : failure instanceof PhysicalConnectionVerifier.PreflightFailure preflight ? preflight.code
                    : failure instanceof java.io.IOException ? FailureCode.HOOK_FAILED : FailureCode.INVALID_CONNECTION;
            result = new ExecutionResult(ExecutionResult.Status.FAILED, code, ExecutionResult.TargetState.NOT_STARTED,
                    0, 0, 0, Math.max(0, (System.nanoTime() - started) / 1_000_000));
            if (start.rejectArtifactPlan != null) {
                try {
                    reject = RejectArtifactObservation.parse(start.rejectArtifactPlan, WorkerJson.JSON.createObjectNode()
                            .put("schemaVersion", 1).put("status", "NOT_PUBLISHED").putNull("artifact"));
                } catch (java.io.IOException impossible) {
                    errors.println("WORKER_INTERNAL_ERROR");
                    return 2;
                }
            }
        } catch (Throwable failure) {
            if (executorEntered) bestEffortUnknown(hooks);
            errors.println("WORKER_INTERNAL_ERROR");
            return 2;
        } finally {
            // Never restore autocommit=true: that could commit an ambiguous open transaction.
            close(target);
            if (source != target) close(source);
        }
        try {
            if ("1".equals(System.getenv("SQL_MANAGER_ETL_TELEMETRY"))) {
                try {
                    hooks.emitProgress("pipeline", result.readRows(), result.batchedRows(), result.elapsedMillis());
                    hooks.emitLog("INFO", "worker",
                            "Run finished status=" + result.status() + " rowsRead=" + result.readRows()
                                    + " rowsWritten=" + result.batchedRows() + " durationMs=" + result.elapsedMillis());
                } catch (Exception ignoredTelemetry) {
                    // Best-effort telemetry; never mask the authoritative RESULT frame.
                }
            }
            if (sinkSection != null) {
                hooks.result(result, nodes, sinkSection);
            } else {
                hooks.result(result, nodes, reject); // Exit 0 is impossible without the durable RESULT ACK.
            }
        } catch (Exception failure) {
            if (result.targetState() != ExecutionResult.TargetState.NOT_STARTED) bestEffortUnknown(hooks);
            errors.println("WORKER_ACK_FAILED");
            return 2; // Preserve the real library result; transport failure does not rewrite its targetState.
        }
        return switch (result.status()) {
            case SUCCEEDED -> 0;
            case FAILED -> 1;
            case ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN -> 2;
        };
    }

    private static int runPreview(WorkerStart start, PipeExecutionHooks hooks, ConnectionOpener opener,
                                  PrintStream errors, long started, NodeMetrics nodes) {
        Connection source = null;
        PreviewExecutor.PreviewOutcome outcome;
        try {
            hooks.checkMayWrite();
            if (start.previewPlan.jdbcSource != null) {
                source = opener.open(start.connections.get(start.previewPlan.jdbcSource.connectionId));
            }
            outcome = new PreviewExecutor().execute(start.previewPlan, start.fileRoot, start.httpPolicy,
                    source, hooks, started, nodes);
        } catch (Exception failure) {
            FailureCode code = failure instanceof ExecutionHooks.Halt halt ? halt.code()
                    : failure instanceof PhysicalConnectionVerifier.PreflightFailure preflight ? preflight.code
                    : failure instanceof java.io.IOException ? FailureCode.HOOK_FAILED : FailureCode.INVALID_CONNECTION;
            outcome = new PreviewExecutor.PreviewOutcome("FAILED", code, start.previewPlan.targetNodeId,
                    0L, 0, 0L, Math.max(0L, (System.nanoTime() - started) / 1_000_000L),
                    false, com.sqlmanager.etl.connector.jdbc.PreviewLimitReached.Reason.NONE,
                    start.previewPlan.outputFieldsJson.deepCopy(), WorkerJson.JSON.createArrayNode());
        } catch (Throwable failure) {
            errors.println("WORKER_INTERNAL_ERROR");
            return 2;
        } finally {
            close(source);
        }
        try {
            hooks.previewResult(outcome, nodes);
        } catch (Exception failure) {
            errors.println("WORKER_ACK_FAILED");
            return 2;
        }
        return "SUCCEEDED".equals(outcome.status()) ? 0 : 1;
    }

    private static Connection openConnection(WorkerStart.Credentials credentials) throws Exception {
        DriverManager.setLoginTimeout(10);
        Properties properties = new Properties();
        properties.setProperty("user", credentials.username);
        properties.setProperty("password", credentials.password);
        if (credentials.dialect == JdbcDialect.MYSQL8) {
            properties.setProperty("connectTimeout", "10000");
            properties.setProperty("socketTimeout", "10000");
            properties.setProperty("allowLoadLocalInfile", "false");
            properties.setProperty("autoDeserialize", "false");
        } else {
            properties.setProperty("connectTimeout", "10");
            properties.setProperty("socketTimeout", "10");
            properties.setProperty("loginTimeout", "10");
        }
        if (credentials.driverJarPath != null && !credentials.driverJarPath.isBlank()) {
            return com.sqlmanager.etl.connector.jdbc.DynamicJdbcDriverLoader.connect(
                    credentials.driverJarPath,
                    credentials.driverClass,
                    credentials.driverSha256,
                    credentials.url,
                    properties);
        }
        return DriverManager.getConnection(credentials.url, properties);
    }

    private static void bestEffortUnknown(PipeExecutionHooks hooks) {
        try { hooks.outcomeUnknown(); } catch (Exception ignored) { /* Parent retains its durable fencing state. */ }
    }

    private static JdbcObservations sinkObservations(NodeMetrics nodes, String sink) {
        return nodes == null ? JdbcObservations.NONE : nodes.jdbcSink(sink);
    }

    private static void close(Connection connection) {
        if (connection != null) try { connection.close(); } catch (Exception ignored) { /* Process exit discards the socket. */ }
    }

    @FunctionalInterface
    interface ConnectionOpener { Connection open(WorkerStart.Credentials credentials) throws Exception; }
}
