package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class JdbcRecordSourceTest {
    private static final class Fixture implements AutoCloseable {
        final Connection admin = open(database());
        final Hooks hooks = new Hooks();
        final Probe source;
        final Probe sink;

        Fixture() throws Exception {
            String columns = " (\"id\" BIGINT PRIMARY KEY,\"v\" VARCHAR(200),\"amount\" NUMERIC(18,4))";
            sql(admin, "CREATE TABLE " + table("src") + columns);
            sql(admin, "CREATE TABLE " + table("dst") + columns);
            sql(admin, "INSERT INTO " + table("src") + " VALUES (1,'discard',1.2300),(2,'中文',-2.5000),(3,NULL,NULL)");
            source = new Probe(DriverManager.getConnection(admin.getMetaData().getURL()), hooks.events);
            sink = new Probe(DriverManager.getConnection(admin.getMetaData().getURL()), hooks.events);
        }

        JdbcRecordSource source(JdbcBudgets budgets, String predicate) throws Exception {
            JdbcTable frozen = snapshot(admin, "src");
            return new JdbcRecordSource(source.connection, frozen, JdbcPredicate.parse(predicate, frozen.recordSchema()), budgets, hooks);
        }

        RecordJdbcPlan plan(JdbcBudgets budgets) throws Exception {
            JdbcTable input = snapshot(admin, "src");
            return new RecordJdbcPlan(input.recordSchema(), snapshot(admin, "dst"), List.of(
                    new JdbcBatchPlan.Mapping("id", "id"), new JdbcBatchPlan.Mapping("v", "v"),
                    new JdbcBatchPlan.Mapping("amount", "amount")), budgets);
        }

        ExecutionResult execute(RecordSource input, JdbcBudgets budgets) throws Exception {
            return new RecordJdbcExecutor().execute(input, sink.connection, plan(budgets), hooks);
        }

        @Override public void close() throws Exception { source.close(); sink.close(); admin.close(); }
    }

    private static JdbcBudgets normal() { return limits(2, 100, 65536, 8 * 1024 * 1024); }

    @Test void emptyDeltaReadsNothingAndReportsNoCursor() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcTable frozen = snapshot(f.admin, "src");
            JdbcPredicate base = JdbcPredicate.parse("", frozen.recordSchema());
            JdbcPredicate effective = base.withTupleGreater(List.of("id"), List.of("INT64"), List.of(99L));
            JdbcRecordSource source = new JdbcRecordSource(f.source.connection, frozen, effective, normal(), f.hooks,
                    false, List.of("id"));
            List<TypedRecord> rows = new ArrayList<>();
            source.read(rows::add);
            assertTrue(rows.isEmpty());
            assertNull(source.resultWatermark(), "an empty delta must not advance the cursor");
            source.close();
        }
    }

    @Test void watermarkTupleFiltersStrictlyAfterAndReportsTheMaxRead() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcTable frozen = snapshot(f.admin, "src");
            JdbcPredicate base = JdbcPredicate.parse("", frozen.recordSchema());
            JdbcPredicate effective = base.withTupleGreater(List.of("id"), List.of("INT64"), List.of(1L));
            JdbcRecordSource source = new JdbcRecordSource(f.source.connection, frozen, effective, normal(), f.hooks,
                    false, List.of("id"));
            List<TypedRecord> rows = new ArrayList<>();
            source.read(rows::add);
            assertEquals(2, rows.size());
            assertEquals(2L, rows.get(0).get("id"));
            assertEquals(3L, rows.get(1).get("id"));
            assertEquals(new JdbcWatermark(List.of("id"), List.of("INT64"), List.of(3L)), source.resultWatermark());
            source.close();
        }
    }

    @Test void typedPredicateStreamsExactValuesAndClosesReadSnapshotBeforeTargetCommit() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcRecordSource source = f.source(normal(), "id >= 2");
            List<TypedRecord> rows = new ArrayList<>();
            RecordSource recording = new RecordSource() {
                public void read(RowConsumer consumer) throws Exception { source.read(row -> { rows.add(row); consumer.accept(row); }); }
                public void close() throws Exception { source.close(); }
            };
            ExecutionResult result = f.execute(recording, normal());
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(2, result.committedRows());
            assertEquals(2L, rows.get(0).get("id"));
            assertEquals("中文", rows.get(0).get("v"));
            assertEquals(new BigDecimal("-2.5000"), rows.get(0).get("amount"));
            assertNull(rows.get(1).get("v")); assertNull(rows.get(1).get("amount"));
            assertEquals(1, f.source.rollbacks); assertEquals(0, f.source.commits);
            assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            assertTrue(f.source.readOnly);
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, f.source.connection.getTransactionIsolation());
            assertFalse(f.source.connection.getAutoCommit()); assertFalse(f.sink.connection.getAutoCommit());
            assertEquals(2, f.source.fetchSize); assertEquals(101, f.source.maxRows);
            assertTrue(f.source.preparedSql.getLast().contains("?"));
            assertTrue(f.hooks.events.indexOf("rollback") < f.hooks.events.indexOf("before"));
            assertTrue(f.hooks.events.indexOf("before") < f.hooks.events.indexOf("commit"));
            assertEquals(2, count(f.admin, "dst"));
            source.close();
            assertEquals(1, f.source.rollbacks);
        }
    }

    @Test void filteringEveryRowCannotHideAnExceededRawSourceBudget() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcBudgets limits = limits(2, 2, 65536, 8 * 1024 * 1024);
            JdbcRecordSource source = f.source(limits, "");
            AtomicInteger delivered = new AtomicInteger();
            RecordSource discardAll = new RecordSource() {
                public void read(RowConsumer consumer) throws Exception { source.read(row -> delivered.incrementAndGet()); }
                public void close() throws Exception { source.close(); }
            };
            ExecutionResult result = f.execute(discardAll, limits);
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(FailureCode.ROW_LIMIT_EXCEEDED, result.code());
            assertEquals(2, delivered.get()); assertEquals(3, f.source.maxRows);
            assertEquals(0, result.readRows()); assertEquals(0, result.committedRows());
            assertEquals(0, count(f.admin, "dst")); assertEquals(0, f.sink.commits);
            assertEquals(1, f.source.rollbacks); assertEquals(1, f.sink.rollbacks);
            assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void readSnapshotRollbackFailurePreventsCommitEvenAfterAllBatchesWereWritten() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcRecordSource source = f.source(normal(), "");
            f.source.rollbackThrow = true;
            ExecutionResult result = f.execute(source, normal());
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
            assertEquals(0, result.committedRows()); assertEquals(0, count(f.admin, "dst"));
            assertEquals(1, f.source.rollbacks); assertEquals(1, f.sink.rollbacks);
            assertEquals(0, f.sink.commits); assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void metadataDriftAbortsBeforeAnyRowIsWritten() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcRecordSource source = f.source(normal(), "");
            f.source.metadataDrift = true;
            ExecutionResult result = f.execute(source, normal());
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(FailureCode.SCHEMA_DRIFT, result.code());
            assertEquals(0, result.readRows()); assertEquals(0, count(f.admin, "dst"));
            assertEquals(0, f.sink.commits); assertEquals(1, f.source.rollbacks);
        }
    }

    @Test void lateCursorWarningsAbortPreviouslyBatchedRows() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicBoolean end = new AtomicBoolean();
            f.source.rowWrapper = row -> proxy(ResultSet.class, (p, method, args) -> {
                if (method.getName().equals("getWarnings") && end.get()) return new SQLWarning("private late truncation");
                Object value = call(row, method, args);
                if (method.getName().equals("next") && Boolean.FALSE.equals(value)) end.set(true);
                return value;
            });
            ExecutionResult result = f.execute(f.source(normal(), ""), normal());
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(FailureCode.INVALID_VALUE, result.code());
            assertEquals(0, count(f.admin, "dst")); assertEquals(0, f.sink.commits);
            assertEquals(1, f.source.rollbacks); assertEquals(1, f.sink.rollbacks);
            assertFalse(result.toString().contains("private"));
        }
    }

    @Test void cancellationDuringSourceReadRollsBackBothTransactionsWithoutCommitHandshake() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicInteger delivered = new AtomicInteger();
            JdbcRecordSource source = f.source(normal(), "");
            RecordSource cancellation = new RecordSource() {
                public void read(RowConsumer consumer) throws Exception {
                    source.read(row -> { consumer.accept(row); if (delivered.incrementAndGet() == 2) f.hooks.cancelled = true; });
                }
                public void close() throws Exception { source.close(); }
            };
            ExecutionResult result = f.execute(cancellation, normal());
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(FailureCode.CANCELLED, result.code()); assertEquals(3, delivered.get());
            assertEquals(3, result.readRows()); assertEquals(2, result.batchedRows());
            assertEquals(0, count(f.admin, "dst")); assertEquals(0, f.sink.commits);
            assertEquals(1, f.source.rollbacks); assertEquals(1, f.sink.rollbacks);
            assertFalse(f.hooks.events.contains("before"));
        }
    }
}
