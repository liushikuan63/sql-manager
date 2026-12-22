package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.TypedRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Blocking generic-record -> mapped JDBC INSERT sink. The caller supplies a fresh, exclusive,
 * writable, transaction-capable target connection and MUST discard/close it afterwards. This
 * executor owns the source, never closes the target, never restores autocommit and never retries.
 * Every batch belongs to one target transaction; source EOF, integrity checks and close must all
 * succeed before entering the durable commit handshake. Limits are cooperative: a stuck source,
 * JDBC call or commit cannot be forcibly fenced here; the adapter must retain its durable lock.
 */
public final class RecordJdbcExecutor {
    private final LongSupplier clock;

    public RecordJdbcExecutor() { this(System::nanoTime); }
    RecordJdbcExecutor(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    public ExecutionResult execute(RecordSource source, Connection target, RecordJdbcPlan plan, ExecutionHooks hooks) {
        return execute(source, target, plan, hooks, JdbcObservations.NONE);
    }

    public ExecutionResult execute(RecordSource source, Connection target, RecordJdbcPlan plan, ExecutionHooks hooks,
                                   JdbcObservations observations) {
        return execute(source, target, plan, hooks, observations, null);
    }

    /** Optional independent artifact fence, after EOF/close and final batch, before COMMITTING. */
    @FunctionalInterface public interface BeforeCommitCheck { void verify() throws Exception; }

    public ExecutionResult execute(RecordSource source, Connection target, RecordJdbcPlan plan, ExecutionHooks hooks,
                                   JdbcObservations observations, BeforeCommitCheck check) {
        Objects.requireNonNull(observations);
        if (source == null || target == null || plan == null || hooks == null) {
            if (source != null) try { source.close(); } catch (Exception ignored) { }
            return new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_CONNECTION,
                    ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, 0);
        }
        JdbcBatchExecutor.Run run = new JdbcBatchExecutor.Run(plan.budgets(), hooks, clock);
        boolean targetStarted = false;
        boolean commitBoundary = false;
        boolean commitInvoked = false;
        FailureCode phase = FailureCode.TRANSACTION_SETUP_FAILED;
        Batch batch = null;
        try {
            // This scope ends BEFORE beforeCommit. A late read/parse/hash/close failure cannot
            // acknowledge COMMITTING, even if earlier full batches already executed locally.
            try (source) {
                run.admit();
                JdbcMetadata.connection(target, plan.target());
                List<JdbcColumn> outputs = plan.mappings().stream()
                        .map(mapping -> column(plan.target(), mapping.target())).toList();
                for (JdbcColumn output : outputs) {
                    if (!output.supported(plan.target().dialect())) throw new JdbcProblem(FailureCode.UNSUPPORTED_COLUMN);
                }
                if (plan.target().dialect() == JdbcDialect.MYSQL8) {
                    JdbcMetadata.mysqlSession(target, run);
                    JdbcMetadata.mysqlTarget(target, plan.target(), outputs, run);
                }
                run.admit();
                targetStarted = true;
                target.setAutoCommit(false);
                if (target.getAutoCommit() || target.isReadOnly()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
                phase = FailureCode.SCHEMA_DRIFT;
                lockAndVerify(target, plan.target(), run);
                JdbcMetadata.table(target, plan.target(), outputs.stream().map(JdbcColumn::name).collect(Collectors.toSet()), run);
                if (plan.target().dialect() == JdbcDialect.MYSQL8) {
                    // The real table probe now holds MDL: recheck the engine/session after it.
                    JdbcMetadata.mysqlTarget(target, plan.target(), outputs, run);
                }
                String identity = plan.target().dialect() == JdbcDialect.POSTGRESQL16 && outputs.stream().anyMatch(JdbcColumn::identity)
                        ? " OVERRIDING SYSTEM VALUE" : "";
                String sql = writeSql(plan, outputs, identity);
                phase = FailureCode.WRITE_FAILED;
                BooleanSupplier marked = source instanceof DeleteMarkedSource deleteMarked
                        ? deleteMarked::markedForDelete : () -> false;
                try (PreparedStatement write = target.prepareStatement(sql)) {
                    try (PreparedStatement delete = plan.writeMode() == RecordJdbcPlan.WriteMode.DELETE_MARKED
                            ? target.prepareStatement(deleteSql(plan)) : null) {
                        batch = new Batch(target, write, delete, plan, outputs, run, observations, marked);
                        phase = FailureCode.READ_FAILED;
                        try {
                            source.read(batch::accept);
                        } catch (Exception failure) {
                            if (batch.failure != null) throw batch.failure;
                            throw failure;
                        } finally {
                            batch.accepting = false;
                        }
                        // Do not let a source swallow a consumer rejection and commit a partial stream.
                        batch.checkFailure();
                        run.checkpoint();
                        phase = FailureCode.WRITE_FAILED;
                        batch.finish();
                        warnings(write, target);
                        if (delete != null) warnings(delete, target);
                    }
                }
                phase = FailureCode.READ_FAILED;
            }
            if (batch != null) batch.checkFailure();
            run.admit();
            if (target.getWarnings() != null) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            if (check != null) {
                // Failure here is pre-commit. No JDBC intent has been requested, even if an
                // independent artifact has already been published or its ACK was lost.
                phase = FailureCode.HOOK_FAILED;
                check.verify();
                run.admit();
            }
            phase = FailureCode.COMMIT_ACK_FAILED;
            commitBoundary = true; // An exception/missing ACK does not prove no durable ACK exists.
            ExecutionHooks.CommitDecision decision = hooks.beforeCommit();
            if (decision == ExecutionHooks.CommitDecision.REJECTED) {
                commitBoundary = false;
                throw new JdbcProblem(FailureCode.COMMIT_REJECTED);
            }
            if (decision != ExecutionHooks.CommitDecision.ACKNOWLEDGED) throw new JdbcProblem(FailureCode.COMMIT_ACK_FAILED);
            run.admit();
            phase = FailureCode.COMMIT_FAILED;
            if (target.getAutoCommit()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            commitInvoked = true;
            target.commit(); // Exactly one attempt, never per batch.
            run.checkpoint();
            phase = FailureCode.COMMIT_ACK_FAILED;
            hooks.afterCommit();
            run.checkpoint();
            return run.result(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE, ExecutionResult.TargetState.COMMITTED);
        } catch (Exception failure) {
            FailureCode code = code(failure, phase);
            if (batch != null && batch.failure != null || phase == FailureCode.WRITE_FAILED) {
                observations.failed(JdbcObservations.Stage.SINK, code);
            }
            if (commitBoundary || commitInvoked) {
                if (!commitInvoked && targetStarted) try { target.rollback(); } catch (Exception ignored) { }
                unknown(hooks);
                return run.result(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, code, ExecutionResult.TargetState.UNKNOWN);
            }
            if (targetStarted) {
                try { target.rollback(); }
                catch (Exception ignored) {
                    unknown(hooks);
                    return run.result(ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN, FailureCode.ROLLBACK_FAILED,
                            ExecutionResult.TargetState.UNKNOWN);
                }
                try { hooks.afterRollback(); }
                catch (Exception ignored) {
                    unknown(hooks);
                    return run.result(ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN, FailureCode.ROLLBACK_ACK_FAILED,
                            ExecutionResult.TargetState.UNKNOWN);
                }
            }
            return run.result(ExecutionResult.Status.FAILED, code, targetStarted
                    ? ExecutionResult.TargetState.ROLLED_BACK : ExecutionResult.TargetState.NOT_STARTED);
        }
    }

    private static final class Batch {
        private final Connection target;
        private final PreparedStatement write;
        private final PreparedStatement delete;
        private final RecordJdbcPlan plan;
        private final List<JdbcColumn> outputs;
        private final JdbcBatchExecutor.Run run;
        private final JdbcObservations observations;
        private final BooleanSupplier markedForDelete;
        private final Thread reader = Thread.currentThread();
        private final int[] inputs;
        private final int[] keys;
        private final Set<String> batchKeys = new HashSet<>();
        private int queued;
        private int deleteQueued;
        private long batchBytes;
        private volatile boolean accepting = true;
        private volatile JdbcProblem failure;

        Batch(Connection target, PreparedStatement write, PreparedStatement delete, RecordJdbcPlan plan,
              List<JdbcColumn> outputs, JdbcBatchExecutor.Run run, JdbcObservations observations,
              BooleanSupplier markedForDelete) {
            this.target = target;
            this.write = write;
            this.delete = delete;
            this.plan = plan;
            this.outputs = outputs;
            this.run = run;
            this.observations = observations;
            this.markedForDelete = markedForDelete;
            inputs = plan.mappings().stream().mapToInt(mapping -> plan.sourceSchema().indexOf(mapping.source())).toArray();
            keys = plan.writeMode() == RecordJdbcPlan.WriteMode.DELETE_MARKED ? plan.primaryKeyIndexes() : new int[0];
        }

        void accept(TypedRecord row) throws Exception {
            checkFailure();
            try {
                if (!accepting || Thread.currentThread() != reader) throw new JdbcProblem(FailureCode.READ_FAILED);
                observations.sinkInput();
                run.checkpoint();
                if (++run.readRows > plan.budgets().maxRows()) throw new JdbcProblem(FailureCode.ROW_LIMIT_EXCEEDED);
                if (row == null) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                if (!plan.sourceSchema().equals(row.schema())) throw new JdbcProblem(FailureCode.SCHEMA_DRIFT);
                List<Object> input = row.values();
                long sourceBytes = 0;
                for (Object value : input) {
                    run.checkpoint();
                    sourceBytes += sourceBytes(value, run);
                    if (sourceBytes > plan.budgets().maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                }
                List<Object> values = new ArrayList<>(outputs.size());
                long rowBytes = 0;
                for (int i = 0; i < outputs.size(); i++) {
                    Object value = input.get(inputs[i]);
                    rowBytes += JdbcValues.validate(outputs.get(i), value, plan.target().dialect(), run);
                    if (rowBytes > plan.budgets().maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                    values.add(value);
                }
                if (batchBytes + rowBytes > plan.budgets().maxBatchBytes()) throw new JdbcProblem(FailureCode.BATCH_LIMIT_EXCEEDED);
                run.checkpoint();
                boolean marked = plan.writeMode() == RecordJdbcPlan.WriteMode.DELETE_MARKED && markedForDelete.getAsBoolean();
                if (plan.writeMode() == RecordJdbcPlan.WriteMode.DELETE_MARKED
                        && !batchKeys.add(rowKey(values))) {
                    // The same key twice in one batch has no defensible delete/insert order.
                    throw new JdbcProblem(FailureCode.UPSERT_DUPLICATE_KEY);
                }
                if (marked) {
                    for (int i = 0; i < keys.length; i++) {
                        JdbcColumn output = outputs.get(keys[i]);
                        JdbcValues.bind(delete, i + 1, output.field(), values.get(keys[i]), plan.target().dialect(), output.jdbcType());
                    }
                    delete.addBatch();
                    deleteQueued++;
                } else {
                    for (int i = 0; i < outputs.size(); i++) {
                        JdbcColumn output = outputs.get(i);
                        JdbcValues.bind(write, i + 1, output.field(), values.get(i), plan.target().dialect(), output.jdbcType());
                    }
                    write.addBatch();
                    queued++;
                }
                batchBytes += rowBytes;
                run.valueBytes += rowBytes;
                if (queued + deleteQueued == plan.budgets().batchSize()) flush();
            } catch (Exception rejected) {
                failure = new JdbcProblem(code(rejected, FailureCode.WRITE_FAILED));
                throw failure;
            }
        }

        void checkFailure() throws JdbcProblem { if (failure != null) throw failure; }

        void finish() throws Exception {
            checkFailure();
            if (queued > 0 || deleteQueued > 0) flush();
        }

        private void flush() throws Exception {
            run.admit();
            if (target.getAutoCommit() || target.isReadOnly()) throw new JdbcProblem(FailureCode.TRANSACTION_SETUP_FAILED);
            // Fixed order: deletes precede inserts, so a key removed and re-inserted across batches
            // converges to the last observed row.
            if (deleteQueued > 0) {
                delete.setQueryTimeout(run.remainingSeconds());
                int[] counts = delete.executeBatch();
                if (counts == null || counts.length != deleteQueued) throw new JdbcProblem(FailureCode.WRITE_FAILED);
                for (int count : counts) {
                    if (count != 0 && count != 1 && count != Statement.SUCCESS_NO_INFO) {
                        throw new JdbcProblem(FailureCode.WRITE_FAILED);
                    }
                }
                warnings(delete, target);
                observations.sinkOutput(deleteQueued);
                run.batchedRows += deleteQueued;
                delete.clearBatch();
                deleteQueued = 0;
            }
            if (queued > 0) {
                write.setQueryTimeout(run.remainingSeconds());
                int[] counts = write.executeBatch();
                if (counts == null || counts.length != queued) throw new JdbcProblem(FailureCode.WRITE_FAILED);
                boolean upsert = plan.writeMode() == RecordJdbcPlan.WriteMode.UPSERT;
                for (int count : counts) {
                    if (count == Statement.SUCCESS_NO_INFO) continue;
                    // MySQL reports 1 for an insert and 2 for an update; PostgreSQL reports 1.
                    if (upsert ? count < 0 || count > 2 : count != 1) throw new JdbcProblem(FailureCode.WRITE_FAILED);
                }
                warnings(write, target);
                observations.sinkOutput(queued);
                run.batchedRows += queued;
                write.clearBatch();
                queued = 0;
            }
            batchKeys.clear();
            batchBytes = 0;
            run.admit();
        }

        private String rowKey(List<Object> values) {
            StringBuilder key = new StringBuilder();
            for (int index : keys) {
                Object value = values.get(index);
                String text = value == null ? "N" : value instanceof byte[] bytes
                        ? "B" + Base64.getEncoder().encodeToString(bytes)
                        : value.getClass().getSimpleName() + ":" + value;
                key.append(text.length()).append(':').append(text).append(';');
            }
            return key.toString();
        }
    }

    static String writeSql(RecordJdbcPlan plan, List<JdbcColumn> outputs, String identity) {
        JdbcDialect dialect = plan.target().dialect();
        String insert = "INSERT INTO " + plan.target().qualifiedName() + " (" + names(outputs, dialect) + ")"
                + identity + " VALUES (" + String.join(",", java.util.Collections.nCopies(outputs.size(), "?")) + ")";
        if (plan.writeMode() != RecordJdbcPlan.WriteMode.UPSERT) return insert;
        List<String> outputNames = outputs.stream().map(JdbcColumn::name).toList();
        return dialect.upsertSql(plan.target().qualifiedName(), outputNames, plan.target().primaryKey(), identity);
    }

    static String deleteSql(RecordJdbcPlan plan) {
        return "DELETE FROM " + plan.target().qualifiedName() + " WHERE " + plan.target().primaryKey().stream()
                .map(plan.target().dialect()::quoteIdentifier).collect(Collectors.joining("=? AND ")) + "=?";
    }

    private static long sourceBytes(Object value, JdbcBatchExecutor.Run run) throws JdbcProblem {
        long bytes = 0;
        if (value instanceof String text) {
            // Count bounded UTF-8 without allocating an oversized encoded copy or replacing bad surrogates.
            for (int i = 0; i < text.length(); i++) {
                if ((i & 2047) == 0) run.checkpoint();
                char c = text.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                    bytes += 4;
                } else if (Character.isLowSurrogate(c)) throw new JdbcProblem(FailureCode.INVALID_VALUE);
                else bytes += c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
                if (bytes > run.budgets.maxValueBytes()) throw new JdbcProblem(FailureCode.VALUE_LIMIT_EXCEEDED);
            }
        } else bytes = JdbcValues.bytes(value);
        if (bytes > run.budgets.maxValueBytes()) throw new JdbcProblem(FailureCode.VALUE_LIMIT_EXCEEDED);
        return bytes;
    }

    private static void lockAndVerify(Connection target, JdbcTable table, JdbcBatchExecutor.Run run) throws Exception {
        run.checkpoint();
        try (PreparedStatement probe = target.prepareStatement("SELECT " + names(table.columns(), table.dialect())
                + " FROM " + table.qualifiedName() + " WHERE 1=0")) {
            probe.setQueryTimeout(run.remainingSeconds());
            try (ResultSet metadata = probe.executeQuery()) {
                JdbcMetadata.result(metadata.getMetaData(), table.columns(), table.dialect());
                if (metadata.getWarnings() != null) throw new JdbcProblem(FailureCode.INVALID_VALUE);
            }
            warnings(probe, target);
        }
    }

    private static JdbcColumn column(JdbcTable table, String name) {
        return table.columns().stream().filter(column -> column.name().equals(name)).findFirst().orElseThrow();
    }
    private static String names(List<JdbcColumn> columns, JdbcDialect dialect) {
        return columns.stream().map(column -> dialect.quoteIdentifier(column.name())).collect(Collectors.joining(","));
    }
    private static void warnings(Statement statement, Connection target) throws Exception {
        if (statement.getWarnings() != null || target.getWarnings() != null) throw new JdbcProblem(FailureCode.INVALID_VALUE);
    }
    /** Same safe classification for shared source preflight, before a target transaction exists. */
    public static FailureCode readFailureCode(Exception failure) {
        return code(failure, FailureCode.READ_FAILED);
    }

    private static FailureCode code(Exception failure, FailureCode phase) {
        if (failure instanceof JdbcProblem problem) return problem.code;
        if (failure instanceof RecordSource.LimitExceeded limit) return limit.code();
        // Buffered-operator budget exhaustion is pre-commit and distinct from source limits.
        if (failure instanceof StateLimitExceeded) return FailureCode.STATE_LIMIT_EXCEEDED;
        if (failure instanceof DagOperatorFailure dag) return dag.code();
        if (failure instanceof ExecutionHooks.Halt halt) return halt.code();
        if (failure instanceof SQLTimeoutException) return FailureCode.TIMEOUT;
        if (failure instanceof IllegalArgumentException || failure instanceof ArithmeticException) return FailureCode.INVALID_VALUE;
        return phase;
    }
    private static void unknown(ExecutionHooks hooks) { try { hooks.outcomeUnknown(); } catch (Exception ignored) { } }
}
