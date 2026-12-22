package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import java.sql.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Blocking, single-use-connection JDBC_SOURCE -> MAP -> INSERT library; no process or REST entry.
 * Both connections must be fresh, exclusive, autocommit=true, writable and transaction-capable.
 * The caller owns and MUST discard/close both connections afterwards; this class never closes
 * them, never restores autocommit=true, never commits source, and never retries target writes.
 * MySQL sessions are pinned to UTC; no global/session sql_mode changes are made.
 * Deadline checkpoints plus JDBC query timeouts bound cooperative drivers; a driver stuck inside
 * commit cannot be forcibly fenced by Java. The authenticated adapter must retain its durable lock.
 */
public final class JdbcBatchExecutor {
    private final LongSupplier clock;
    public JdbcBatchExecutor() { this(System::nanoTime); }
    JdbcBatchExecutor(LongSupplier clock) { this.clock = java.util.Objects.requireNonNull(clock); }

    public ExecutionResult execute(Connection source, Connection target, JdbcBatchPlan plan, ExecutionHooks hooks) {
        return execute(source, target, plan, hooks, JdbcObservations.NONE);
    }

    public ExecutionResult execute(Connection source, Connection target, JdbcBatchPlan plan, ExecutionHooks hooks,
                                   JdbcObservations observations) {
        java.util.Objects.requireNonNull(observations);
        if (source == null || target == null || plan == null || hooks == null) {
            return new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_CONNECTION,
                    ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, 0);
        }
        Run run = new Run(plan.budgets(), hooks, clock);
        boolean sourceStarted = false;
        boolean targetStarted = false;
        boolean commitBoundary = false;
        boolean commitInvoked = false;
        FailureCode phase = FailureCode.TRANSACTION_SETUP_FAILED;
        JdbcObservations.Stage observationStage = JdbcObservations.Stage.OTHER;
        try {
            run.admit();
            JdbcMetadata.connection(source, plan.source());
            JdbcMetadata.connection(target, plan.target());
            JdbcMetadata.sourceCursor(source, plan.source().dialect());
            JdbcMetadata.rejectSameTable(source, target, plan);
            List<JdbcColumn> outputs = plan.mappings().stream().map(mapping -> column(plan.target(), mapping.target())).toList();
            Set<String> selected = plan.mappings().stream().map(JdbcBatchPlan.Mapping::source).collect(Collectors.toCollection(HashSet::new));
            List<JdbcColumn> inputs = plan.source().columns().stream().filter(c -> selected.contains(c.name())).toList();
            for (JdbcColumn c : inputs) if (!c.supported(plan.source().dialect())) throw new JdbcProblem(FailureCode.UNSUPPORTED_COLUMN);
            for (JdbcColumn c : outputs) if (!c.supported(plan.target().dialect())) throw new JdbcProblem(FailureCode.UNSUPPORTED_COLUMN);
            // Predicate fields must be supported too, including fields not projected into the source record.
            JdbcPredicate.Compiled predicate = plan.predicate().compile(plan.source().dialect());
            for (JdbcPredicate.Parameter p : predicate.parameters()) {
                JdbcColumn c = column(plan.source(), p.field().name());
                if (!c.supported(plan.source().dialect())) throw new JdbcProblem(FailureCode.UNSUPPORTED_COLUMN);
                JdbcValues.validate(c, p.value(), plan.source().dialect(), run);
            }
            if (plan.source().dialect() == JdbcDialect.MYSQL8) JdbcMetadata.mysqlSession(source, run);
            if (plan.target().dialect() == JdbcDialect.MYSQL8) {
                JdbcMetadata.mysqlSession(target, run);
                JdbcMetadata.mysqlTarget(target, plan.target(), outputs, run);
            }
            source.setReadOnly(true);
            source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            if (!source.isReadOnly() || source.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) {
                throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            }
            sourceStarted = true;
            source.setAutoCommit(false);
            if (source.getAutoCommit()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            run.admit();
            targetStarted = true;
            target.setAutoCommit(false);
            if (target.getAutoCommit() || target.isReadOnly()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            phase = FailureCode.SCHEMA_DRIFT;
            // Acquire transaction-held table/schema locks before checking frozen PK/identity metadata.
            // The source probe projects no unsupported values and finishes before MySQL row streaming.
            lockAndVerify(source, plan.source(), inputs, run);
            if (plan.source().dialect() == JdbcDialect.MYSQL8) JdbcMetadata.mysqlBaseTable(source, plan.source(), run);
            JdbcMetadata.table(source, plan.source(), Set.of(), run);
            lockAndVerify(target, plan.target(), plan.target().columns(), run);
            JdbcMetadata.table(target, plan.target(), outputs.stream().map(JdbcColumn::name).collect(Collectors.toSet()), run);
            if (plan.target().dialect() == JdbcDialect.MYSQL8) {
                // Recheck AFTER the real table read acquires MDL, so an intervening engine change cannot escape.
                JdbcMetadata.mysqlTarget(target, plan.target(), outputs, run);
            }
            String sourceSql = "SELECT " + names(inputs, plan.source().dialect()) + " FROM " + plan.source().qualifiedName()
                    + " WHERE " + predicate.sql() + " ORDER BY " + plan.source().primaryKey().stream()
                    .map(plan.source().dialect()::quoteIdentifier).collect(Collectors.joining(","));
            String identity = plan.target().dialect() == JdbcDialect.POSTGRESQL16 && outputs.stream().anyMatch(JdbcColumn::identity)
                    ? " OVERRIDING SYSTEM VALUE" : "";
            String targetSql = "INSERT INTO " + plan.target().qualifiedName() + " (" + names(outputs, plan.target().dialect()) + ")"
                    + identity + " VALUES (" + String.join(",", java.util.Collections.nCopies(outputs.size(), "?")) + ")";
            phase = FailureCode.READ_FAILED;
            observationStage = JdbcObservations.Stage.SOURCE;
            try (PreparedStatement read = plan.source().dialect() == JdbcDialect.POSTGRESQL16
                    ? source.prepareStatement(sourceSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT)
                    : source.prepareStatement(sourceSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                observationStage = JdbcObservations.Stage.SINK;
                try (PreparedStatement write = target.prepareStatement(targetSql)) {
                    observationStage = JdbcObservations.Stage.SOURCE;
                    // Connector/J's positive fetch size alone buffers the complete result unless URL flags opt in.
                    // Its documented forward-only/read-only MIN_VALUE mode guarantees row streaming independently.
                    read.setFetchSize(plan.source().dialect() == JdbcDialect.MYSQL8 ? Integer.MIN_VALUE : plan.budgets().fetchSize());
                    read.setMaxRows(Math.toIntExact(plan.budgets().maxRows() + 1));
                    read.setQueryTimeout(run.remainingSeconds());
                    int parameterIndex = 1;
                    for (JdbcPredicate.Parameter parameter : predicate.parameters()) {
                        JdbcColumn c = column(plan.source(), parameter.field().name());
                        JdbcValues.bind(read, parameterIndex++, parameter.field(), parameter.value(), plan.source().dialect(), c.jdbcType());
                    }
                    try (ResultSet rows = read.executeQuery()) {
                        JdbcMetadata.result(rows.getMetaData(), inputs, plan.source().dialect());
                        int queued = 0;
                        long batchBytes = 0;
                        RecordSchema outputSchema = new RecordSchema(outputs.stream().map(JdbcColumn::field).toList());
                        while (true) {
                            observationStage = JdbcObservations.Stage.SOURCE;
                            run.checkpoint();
                            if (!rows.next()) break;
                            if (++run.readRows > plan.budgets().maxRows()) throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                            phase = FailureCode.READ_FAILED;
                            TypedRecord input = JdbcValues.read(rows, inputs, plan.source().dialect(), run);
                            if (rows.getWarnings() != null || (plan.source().dialect() != JdbcDialect.MYSQL8
                                    && (read.getWarnings() != null || source.getWarnings() != null))) {
                                throw new JdbcProblem(FailureCode.INVALID_VALUE);
                            }
                            observations.sourceOutput();
                            observationStage = JdbcObservations.Stage.MAP;
                            observations.mappingInput();
                            List<Object> values = new ArrayList<>(outputs.size());
                            long rowBytes = 0;
                            for (int i = 0; i < outputs.size(); i++) {
                                Object value = input.get(plan.mappings().get(i).source());
                                rowBytes += JdbcValues.validate(outputs.get(i), value, plan.target().dialect(), run);
                                if (rowBytes > plan.budgets().maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                                values.add(value);
                            }
                            TypedRecord output = new TypedRecord(outputSchema, values);
                            observations.mappingOutput();
                            observationStage = JdbcObservations.Stage.SINK;
                            observations.sinkInput();
                            if (batchBytes + rowBytes > plan.budgets().maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                            run.checkpoint();
                            phase = FailureCode.WRITE_FAILED;
                            for (int i = 0; i < outputs.size(); i++) {
                                JdbcColumn c = outputs.get(i);
                                JdbcValues.bind(write, i + 1, c.field(), output.get(i), plan.target().dialect(), c.jdbcType());
                            }
                            write.addBatch();
                            queued++;
                            batchBytes += rowBytes;
                            run.valueBytes += rowBytes;
                            if (queued == plan.budgets().batchSize()) {
                                flush(write, target, queued, run, observations);
                                queued = 0; batchBytes = 0;
                            }
                        }
                        if (queued > 0) { observationStage = JdbcObservations.Stage.SINK; phase = FailureCode.WRITE_FAILED; flush(write, target, queued, run, observations); }
                        observationStage = JdbcObservations.Stage.SOURCE;
                        // Connector/J may query SHOW WARNINGS: only ask after its streaming cursor is exhausted.
                        if (rows.getWarnings() != null || read.getWarnings() != null || source.getWarnings() != null) {
                            throw new JdbcProblem(FailureCode.INVALID_VALUE);
                        }
                    }
                    // Close each resource under its owning stage; an independent write close
                    // failure after source EOF must not be attributed to the source.
                    observationStage = JdbcObservations.Stage.SINK;
                }
                observationStage = JdbcObservations.Stage.SOURCE;
            }
            phase = FailureCode.READ_FAILED;
            source.rollback(); // End the read-only snapshot BEFORE entering the commit handshake.
            sourceStarted = false;
            observationStage = JdbcObservations.Stage.OTHER;
            run.admit();
            phase = FailureCode.COMMIT_ACK_FAILED;
            commitBoundary = true; // An exception in beforeCommit does NOT prove a durable ACK was absent.
            ExecutionHooks.CommitDecision decision = hooks.beforeCommit();
            if (decision == ExecutionHooks.CommitDecision.REJECTED) {
                commitBoundary = false;
                throw new JdbcProblem(FailureCode.COMMIT_REJECTED);
            }
            if (decision != ExecutionHooks.CommitDecision.ACKNOWLEDGED) throw new JdbcProblem(FailureCode.COMMIT_ACK_FAILED);
            run.admit(); // Re-prove ownership after the durable COMMITTING ACK, immediately before commit.
            phase = FailureCode.COMMIT_FAILED;
            if (target.getAutoCommit()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            commitInvoked = true;
            target.commit(); // Exactly one attempt, never a retry or per-batch commit.
            run.checkpoint();
            phase = FailureCode.COMMIT_ACK_FAILED;
            hooks.afterCommit();
            run.checkpoint();
            return run.result(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE, ExecutionResult.TargetState.COMMITTED);
        } catch (Exception failure) {
            FailureCode code = code(failure, phase);
            observations.failed(observationStage, code);
            if (commitBoundary || commitInvoked) {
                // If commit was never called we may still abort locally, but cannot release COMMITTING's lock.
                if (!commitInvoked && targetStarted) try { target.rollback(); } catch (Exception ignored) { }
                unknown(hooks);
                return run.result(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, code, ExecutionResult.TargetState.UNKNOWN);
            }
            if (targetStarted) {
                try { target.rollback(); }
                catch (Exception ignored) {
                    unknown(hooks);
                    return run.result(ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN, FailureCode.ROLLBACK_FAILED, ExecutionResult.TargetState.UNKNOWN);
                }
                try { hooks.afterRollback(); }
                catch (Exception ignored) {
                    unknown(hooks);
                    return run.result(ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN, FailureCode.ROLLBACK_ACK_FAILED, ExecutionResult.TargetState.UNKNOWN);
                }
            }
            return run.result(ExecutionResult.Status.FAILED, code, targetStarted
                    ? ExecutionResult.TargetState.ROLLED_BACK : ExecutionResult.TargetState.NOT_STARTED);
        } finally {
            if (sourceStarted) try { source.rollback(); } catch (Exception ignored) { /* Read-only connection is discarded by its owner. */ }
        }
    }

    private static void lockAndVerify(Connection connection, JdbcTable table, List<JdbcColumn> projected, Run run) throws Exception {
        run.checkpoint();
        try (PreparedStatement probe = connection.prepareStatement("SELECT " + names(projected, table.dialect())
                + " FROM " + table.qualifiedName() + " WHERE 1=0")) {
            probe.setQueryTimeout(run.remainingSeconds());
            try (ResultSet metadata = probe.executeQuery()) {
                JdbcMetadata.result(metadata.getMetaData(), projected, table.dialect());
            }
        }
    }
    private static JdbcColumn column(JdbcTable table, String name) {
        return table.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }
    private static String names(List<JdbcColumn> columns, JdbcDialect dialect) {
        return columns.stream().map(c -> dialect.quoteIdentifier(c.name())).collect(Collectors.joining(","));
    }
    private static void flush(PreparedStatement write, Connection target, int queued, Run run, JdbcObservations observations) throws Exception {
        run.admit();
        if (target.getAutoCommit() || target.isReadOnly()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
        write.setQueryTimeout(run.remainingSeconds());
        int[] counts = write.executeBatch();
        if (counts == null || counts.length != queued) throw new JdbcProblem(FailureCode.WRITE_FAILED);
        for (int count : counts) if (count != 1 && count != Statement.SUCCESS_NO_INFO) throw new JdbcProblem(FailureCode.WRITE_FAILED);
        if (write.getWarnings() != null || target.getWarnings() != null) throw new JdbcProblem(FailureCode.INVALID_VALUE);
        observations.sinkOutput(queued);
        run.batchedRows += queued;
        write.clearBatch();
        run.admit();
    }
    private static FailureCode code(Exception failure, FailureCode phase) {
        if (failure instanceof JdbcProblem p) return p.code;
        // Buffered-operator budget exhaustion is pre-commit and distinct from source limits.
        if (failure instanceof StateLimitExceeded) return FailureCode.STATE_LIMIT_EXCEEDED;
        if (failure instanceof ExecutionHooks.Halt halt) return halt.code();
        if (failure instanceof SQLTimeoutException) return FailureCode.TIMEOUT;
        if (failure instanceof IllegalArgumentException || failure instanceof ArithmeticException) return FailureCode.INVALID_VALUE;
        return phase;
    }
    private static void unknown(ExecutionHooks hooks) { try { hooks.outcomeUnknown(); } catch (Exception ignored) { } }

    static final class Run {
        final JdbcBudgets budgets;
        final ExecutionHooks hooks;
        final LongSupplier clock;
        final long started;
        long readRows, batchedRows, valueBytes;
        Run(JdbcBudgets budgets, ExecutionHooks hooks, LongSupplier clock) {
            this.budgets = budgets; this.hooks = hooks; this.clock = clock; this.started = clock.getAsLong();
        }
        void checkpoint() throws JdbcProblem {
            if (Thread.currentThread().isInterrupted()) throw new JdbcProblem(FailureCode.CANCELLED);
            if (clock.getAsLong() - started >= budgets.timeoutSeconds() * 1_000_000_000L) throw new JdbcProblem(FailureCode.TIMEOUT);
        }
        void admit() throws Exception {
            checkpoint();
            try { hooks.checkMayWrite(); }
            catch (ExecutionHooks.Halt halt) { throw halt; }
            catch (Exception failure) { throw new JdbcProblem(FailureCode.HOOK_FAILED); }
            checkpoint();
        }
        int remainingSeconds() throws JdbcProblem {
            checkpoint();
            long remaining = budgets.timeoutSeconds() * 1_000_000_000L - (clock.getAsLong() - started);
            return Math.max(1, (int) ((remaining + 999_999_999L) / 1_000_000_000L));
        }
        ExecutionResult result(ExecutionResult.Status status, FailureCode code, ExecutionResult.TargetState targetState) {
            return new ExecutionResult(status, code, targetState, readRows, batchedRows, valueBytes,
                    Math.max(0, (clock.getAsLong() - started) / 1_000_000));
        }
    }
}
