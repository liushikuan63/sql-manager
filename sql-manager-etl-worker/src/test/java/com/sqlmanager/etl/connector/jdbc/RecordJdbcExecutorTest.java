package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Same real-H2 transaction/proxy fault harness as P1; no external database or file source. */
class RecordJdbcExecutorTest {
    @Test void sinkObservationsWaitForBatchValidationAndDoNotDoubleCountInputs() throws Exception {
        try (Fixture f = new Fixture()) {
            List<Long> inputsAtFlush = new ArrayList<>(), outputsAtFlush = new ArrayList<>();
            long[] counts = new long[2];
            JdbcObservations observations = new JdbcObservations() {
                public void sinkInput() { counts[0]++; }
                public void sinkOutput(long count) { counts[1] += count; }
            };
            f.sink.onBatch = () -> { inputsAtFlush.add(counts[0]); outputsAtFlush.add(counts[1]); };
            ExecutionResult result = new RecordJdbcExecutor().execute(f.source(row(1, "one"), row(2, "two"), row(3, "three")),
                    f.sink.connection, f.plan(normal()), f.hooks, observations);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
            assertEquals(List.of(2L, 3L), inputsAtFlush); assertEquals(List.of(0L, 2L), outputsAtFlush);
            assertArrayEquals(new long[]{3, 3}, counts); assertEquals(3, f.targetRows());
        }
    }

    @Test void failedUnresolvedBatchRetainsInputsWithoutClaimingOutputs() throws Exception {
        try (Fixture f = new Fixture()) {
            long[] counts = new long[2];
            JdbcObservations observations = new JdbcObservations() {
                public void sinkInput() { counts[0]++; }
                public void sinkOutput(long count) { counts[1] += count; }
            };
            ExecutionResult result = new RecordJdbcExecutor().execute(f.source(row(1, "one"), row(1, "duplicate")),
                    f.sink.connection, f.plan(normal()), f.hooks, observations);
            assertEquals(ExecutionResult.Status.FAILED, result.status());
            assertArrayEquals(new long[]{2, 0}, counts); assertEquals(0, f.targetRows());
        }
    }

    @Test void warningAfterExecutedBatchDoesNotConfirmNodeOutputs() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sink.warnAfterBatch = true;
            long[] counts = new long[2];
            JdbcObservations observations = new JdbcObservations() {
                public void sinkInput() { counts[0]++; }
                public void sinkOutput(long count) { counts[1] += count; }
            };
            ExecutionResult result = new RecordJdbcExecutor().execute(f.source(row(1, "one"), row(2, "two")),
                    f.sink.connection, f.plan(normal()), f.hooks, observations);
            assertEquals(ExecutionResult.Status.FAILED, result.status());
            assertArrayEquals(new long[]{2, 0}, counts); assertEquals(0, f.targetRows());
        }
    }

    private static final RecordSchema SCHEMA = new RecordSchema(List.of(
            new FieldDefinition("id", ValueType.INT64, false), new FieldDefinition("v", ValueType.STRING, true)));
    private static final List<JdbcBatchPlan.Mapping> MAPPINGS = List.of(
            new JdbcBatchPlan.Mapping("id", "id"), new JdbcBatchPlan.Mapping("v", "v"));

    private static final class Source implements RecordSource {
        final List<TypedRecord> rows;
        final List<String> events;
        int reads, closes, delivered;
        Exception readFailure, closeFailure;
        RowConsumer retainedConsumer;
        boolean swallowConsumerFailure;
        Runnable onReadReturn = () -> { };
        Runnable onClose = () -> { };
        Source(List<String> events, TypedRecord... rows) {
            this.events = events;
            this.rows = new ArrayList<>(Arrays.asList(rows));
        }
        public void read(RowConsumer consumer) throws Exception {
            if (++reads != 1) throw new AssertionError("source reread");
            events.add("source-read");
            retainedConsumer = consumer;
            for (TypedRecord row : rows) {
                delivered++;
                try { consumer.accept(row); }
                catch (Exception failure) { if (!swallowConsumerFailure) throw failure; }
            }
            if (readFailure != null) throw readFailure;
            onReadReturn.run();
            events.add("source-return");
        }
        public void close() throws Exception {
            closes++;
            events.add("source-close");
            onClose.run();
            if (closeFailure != null) throw closeFailure;
            events.add("source-closed");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Connection admin = open(database());
        final Hooks hooks = new Hooks();
        final Probe sink;
        Fixture() throws SQLException { this("(\"id\" BIGINT PRIMARY KEY,\"v\" VARCHAR(200))"); }
        Fixture(String columns) throws SQLException {
            sql(admin, "CREATE TABLE " + table("dst") + " " + columns);
            sink = new Probe(java.sql.DriverManager.getConnection(admin.getMetaData().getURL()), hooks.events);
        }
        RecordJdbcPlan plan(JdbcBudgets budgets) throws SQLException { return plan(SCHEMA, budgets, MAPPINGS); }
        RecordJdbcPlan plan(RecordSchema schema, JdbcBudgets budgets, List<JdbcBatchPlan.Mapping> mappings) throws SQLException {
            return new RecordJdbcPlan(schema, snapshot(admin, "dst", sink.dialect), mappings, budgets);
        }
        Source source(TypedRecord... rows) { return new Source(hooks.events, rows); }
        ExecutionResult execute(Source source, RecordJdbcPlan plan) {
            return new RecordJdbcExecutor().execute(source, sink.connection, plan, hooks);
        }
        long targetRows() throws SQLException { return count(admin, "dst"); }
        @Override public void close() throws SQLException { sink.close(); admin.close(); }
    }

    private static JdbcBudgets normal() { return limits(2, 100, 65_536, 8 * 1024 * 1024); }
    private static TypedRecord row(long id, String value) { return new TypedRecord(SCHEMA, Arrays.asList(id, value)); }
    private static void rolledBack(Fixture f, Source source, ExecutionResult result, FailureCode code) throws SQLException {
        assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(code, result.code());
        assertEquals(0, result.committedRows());
        assertEquals(0, f.targetRows());
        assertEquals(0, f.sink.commits);
        assertEquals(1, f.sink.rollbacks);
        assertEquals(1, source.closes);
        assertTrue(source.reads <= 1);
        assertTrue(f.hooks.events.contains("rolled"));
        assertFalse(f.hooks.events.contains("unknown"));
        assertFalse(f.sink.connection.getAutoCommit());
        assertEquals(0, f.sink.closes);
        assertFalse(result.toString().contains("private"));
        assertFalse(result.toString().contains("jdbc:"));
    }
    private static void unknown(Fixture f, Source source, ExecutionResult result, ExecutionResult.Status status, FailureCode code) {
        assertEquals(status, result.status(), result::toString);
        assertEquals(ExecutionResult.TargetState.UNKNOWN, result.targetState());
        assertEquals(code, result.code());
        assertEquals(0, result.committedRows());
        assertEquals(1, source.reads);
        assertEquals(1, source.closes);
        assertTrue(f.hooks.events.contains("unknown"));
        assertFalse(result.toString().contains("private"));
        assertFalse(result.toString().contains("jdbc:"));
    }

    @Test void positiveGenericSourceMapsInOrderBatchesAndClosesBeforeSingleCommitHandshake() throws Exception {
        try (Fixture f = new Fixture()) {
            RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("text", ValueType.STRING, true),
                    new FieldDefinition("number", ValueType.INT64, false)));
            RecordJdbcPlan plan = f.plan(schema, normal(), List.of(new JdbcBatchPlan.Mapping("text", "v"),
                    new JdbcBatchPlan.Mapping("number", "id")));
            Source source = f.source(new TypedRecord(schema, List.of("one", 1L)),
                    new TypedRecord(schema, List.of("two", 2L)), new TypedRecord(schema, Arrays.asList(null, 3L)),
                    new TypedRecord(schema, List.of("four", 4L)), new TypedRecord(schema, List.of("five", 5L)));
            ExecutionResult result = f.execute(source, plan);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
            assertEquals(5, result.readRows()); assertEquals(5, result.batchedRows()); assertEquals(5, result.committedRows());
            assertEquals(54, result.valueBytes());
            assertEquals(5, f.targetRows()); assertEquals(3, f.sink.batches);
            assertEquals(1, source.reads); assertEquals(1, source.closes);
            assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks); assertEquals(0, f.sink.closes);
            assertFalse(f.sink.connection.getAutoCommit());
            assertTrue(f.sink.preparedSql.stream().anyMatch(s -> s.startsWith("INSERT") && s.contains("(\"v\",\"id\")")));
            assertTrue(f.sink.preparedSql.stream().filter(s -> s.startsWith("SELECT")).allMatch(s -> s.endsWith(" WHERE 1=0")));
            List<String> events = f.hooks.events;
            assertTrue(events.indexOf("source-return") < events.indexOf("source-closed"));
            assertTrue(events.indexOf("source-closed") < events.indexOf("before"));
            assertTrue(events.indexOf("before") < events.indexOf("commit"));
            assertTrue(events.indexOf("commit") < events.indexOf("after"));
            assertEquals("check", events.get(events.indexOf("commit") - 1));
            assertEquals(2 * f.sink.batches + 4, f.hooks.checks);
            try (Statement s = f.admin.createStatement(); ResultSet r = s.executeQuery("SELECT \"v\" FROM " + table("dst") + " ORDER BY \"id\"")) {
                for (String expected : Arrays.asList("one", "two", null, "four", "five")) {
                    assertTrue(r.next()); assertEquals(expected, r.getString(1));
                }
                assertFalse(r.next());
            }
        }
    }

    @Test void emptySourceStillMustReadAndCloseSuccessfullyBeforeCommit() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source();
            ExecutionResult result = f.execute(source, f.plan(normal()));
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
            assertEquals(0, result.readRows()); assertEquals(0, result.batchedRows()); assertEquals(0, f.sink.batches);
            assertEquals(1, source.reads); assertEquals(1, source.closes); assertEquals(1, f.sink.commits);
            assertTrue(f.hooks.events.indexOf("source-closed") < f.hooks.events.indexOf("before"));
        }
    }

    @Test void lateParseHashSizeOrIoFailureAfterConsumedRowsNeverAcknowledgesCommitting() throws Exception {
        List<Exception> failures = List.of(new IllegalArgumentException("private late parse"),
                new IOException("private hash mismatch"), new IOException("private size mismatch"),
                new IOException("private late IO"), new SQLTimeoutException("private source timeout"));
        for (Exception failure : failures) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"), row(3, "three"));
                source.readFailure = failure;
                ExecutionResult result = f.execute(source, f.plan(normal()));
                FailureCode code = failure instanceof IllegalArgumentException ? FailureCode.INVALID_VALUE
                        : failure instanceof SQLTimeoutException ? FailureCode.TIMEOUT : FailureCode.READ_FAILED;
                rolledBack(f, source, result, code);
                assertEquals(3, source.delivered); assertEquals(3, result.readRows());
                assertEquals(1, f.sink.batches); assertEquals(2, result.batchedRows());
                assertEquals(1, source.reads); assertFalse(f.hooks.events.contains("before"));
                assertTrue(f.hooks.events.indexOf("source-closed") < f.hooks.events.indexOf("rollback"));
            }
        }
    }

    @Test void closeFailureAfterSuccessfulReadAndFlushedBatchesRollsBackBeforeCommitting() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"), row(3, "three"));
            source.closeFailure = new IOException("private integrity failure on close");
            ExecutionResult result = f.execute(source, f.plan(normal()));
            rolledBack(f, source, result, FailureCode.READ_FAILED);
            assertEquals(2, f.sink.batches); assertEquals(3, result.batchedRows());
            assertEquals(1, source.reads); assertFalse(f.hooks.events.contains("before"));
            assertTrue(f.hooks.events.indexOf("source-close") < f.hooks.events.indexOf("rollback"));
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"));
            source.readFailure = new ExecutionHooks.Halt(FailureCode.CANCELLED);
            source.closeFailure = new IOException("private secondary close");
            rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.CANCELLED);
            assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void invalidArgumentsAndInvalidTargetStillCloseSuppliedSourceWithoutReadingOrTakingTransactionOwnership() throws Exception {
        Source orphan = new Source(new ArrayList<>());
        orphan.closeFailure = new IOException("private close on invalid target");
        ExecutionResult invalid = new RecordJdbcExecutor().execute(orphan, null, null, null);
        assertEquals(FailureCode.INVALID_CONNECTION, invalid.code());
        assertEquals(ExecutionResult.TargetState.NOT_STARTED, invalid.targetState());
        assertEquals(0, orphan.reads); assertEquals(1, orphan.closes);
        assertEquals(FailureCode.INVALID_CONNECTION, new RecordJdbcExecutor().execute(null, null, null, null).code());
        for (int fault = 0; fault < 4; fault++) {
            try (Fixture f = new Fixture()) {
                RecordJdbcPlan plan = f.plan(normal());
                if (fault == 0) f.sink.raw.setAutoCommit(false);
                if (fault == 1) f.sink.readOnly = true;
                if (fault == 2) f.sink.transactions = false;
                if (fault == 3) f.sink.advertisedProduct = "H2";
                Source source = f.source(row(1, "one"));
                ExecutionResult result = f.execute(source, plan);
                assertEquals(ExecutionResult.Status.FAILED, result.status());
                assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.targetState());
                assertEquals(fault < 2 ? FailureCode.INVALID_CONNECTION : fault == 2
                        ? FailureCode.TRANSACTION_SETUP_FAILED : FailureCode.UNSUPPORTED_DATABASE, result.code());
                assertEquals(0, source.reads); assertEquals(1, source.closes);
                assertEquals(0, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            }
        }
    }

    @Test void exactSchemaIncludesOrderNamesNullabilityAndDecimalMetadataAndNullRowsAreInvalid() throws Exception {
        List<TypedRecord> bad = Arrays.asList(null,
                new TypedRecord(new RecordSchema(List.of(SCHEMA.field("v"), SCHEMA.field("id"))), List.of("x", 3L)),
                new TypedRecord(new RecordSchema(List.of(SCHEMA.field("id"), new FieldDefinition("V", ValueType.STRING, true))), List.of(3L, "x")),
                new TypedRecord(new RecordSchema(List.of(SCHEMA.field("id"), new FieldDefinition("v", ValueType.STRING, false))), List.of(3L, "x")),
                new TypedRecord(new RecordSchema(List.of(SCHEMA.field("id"))), List.of(3L)));
        for (TypedRecord badRow : bad) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"), badRow);
                rolledBack(f, source, f.execute(source, f.plan(normal())), badRow == null ? FailureCode.INVALID_VALUE : FailureCode.SCHEMA_DRIFT);
                assertEquals(1, f.sink.batches); assertFalse(f.hooks.events.contains("before"));
            }
        }
        try (Fixture f = new Fixture("(\"id\" BIGINT,\"v\" DECIMAL(5,2))")) {
            RecordSchema expected = new RecordSchema(List.of(SCHEMA.field("id"), FieldDefinition.decimal("v", true, 5, 2)));
            RecordSchema changed = new RecordSchema(List.of(SCHEMA.field("id"), FieldDefinition.decimal("v", true, 6, 2)));
            Source source = f.source(new TypedRecord(changed, List.of(1L, new BigDecimal("1.00"))));
            rolledBack(f, source, f.execute(source, f.plan(expected, normal(), MAPPINGS)), FailureCode.SCHEMA_DRIFT);
        }
    }

    @Test void targetNullWidthIntegerDecimalAndTimestampNarrowingNeverCoerceValues() throws Exception {
        for (TypedRecord bad : List.of(row(3, null), row(40000, "ok"), row(3, "too long"))) {
            try (Fixture f = new Fixture("(\"id\" SMALLINT PRIMARY KEY,\"v\" VARCHAR(4) NOT NULL)")) {
                Source source = f.source(row(1, "one"), row(2, "two"), bad);
                rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.INVALID_VALUE);
                assertEquals(1, f.sink.batches); assertEquals(2, f.sink.addBatches);
            }
        }
        for (String value : List.of("9999.99", "1.234")) {
            try (Fixture f = new Fixture("(\"id\" BIGINT,\"v\" DECIMAL(5,2))")) {
                RecordSchema schema = new RecordSchema(List.of(SCHEMA.field("id"), FieldDefinition.decimal("v", true, 20, 3)));
                Source source = f.source(new TypedRecord(schema, List.of(1L, new BigDecimal(value))));
                rolledBack(f, source, f.execute(source, f.plan(schema, normal(), MAPPINGS)), FailureCode.INVALID_VALUE);
            }
        }
        try (Fixture f = new Fixture("(\"id\" BIGINT,\"v\" TIMESTAMP(3))")) {
            RecordSchema schema = new RecordSchema(List.of(SCHEMA.field("id"), new FieldDefinition("v", ValueType.LOCAL_DATETIME, true)));
            Source source = f.source(new TypedRecord(schema, List.of(1L, LocalDateTime.parse("2024-01-01T00:00:00.123456789"))));
            rolledBack(f, source, f.execute(source, f.plan(schema, normal(), MAPPINGS)), FailureCode.INVALID_VALUE);
        }
    }

    @Test void rowValueAndBatchLimitsAreEnforcedWithoutEarlyCommitOrDroppedRows() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"), row(3, "three"));
            ExecutionResult result = f.execute(source, f.plan(limits(2, 2, 100, 1000)));
            rolledBack(f, source, result, FailureCode.ROW_LIMIT_EXCEEDED);
            assertEquals(3, result.readRows()); assertEquals(1, f.sink.batches);
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"));
            rolledBack(f, source, f.execute(source, f.plan(limits(2, 0, 100, 1000))), FailureCode.ROW_LIMIT_EXCEEDED);
            assertEquals(0, f.sink.addBatches);
        }
        for (boolean mapped : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "中中中"));
                RecordJdbcPlan plan = f.plan(SCHEMA, limits(2, 100, 8, 1000), mapped ? MAPPINGS : List.of(MAPPINGS.getFirst()));
                rolledBack(f, source, f.execute(source, plan), FailureCode.VALUE_LIMIT_EXCEEDED);
                assertEquals(0, f.sink.addBatches);
            }
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"));
            rolledBack(f, source, f.execute(source, f.plan(limits(3, 100, 100, 20))), FailureCode.BATCH_LIMIT_EXCEEDED);
            assertEquals(1, f.sink.addBatches); assertEquals(0, f.sink.batches);
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "three"));
            rolledBack(f, source, f.execute(source, f.plan(limits(2, 100, 100, 12))), FailureCode.BATCH_LIMIT_EXCEEDED);
            assertEquals(0, f.sink.addBatches);
        }
    }

    @Test void invalidUnicodeAndBinaryValueLimitsApplyToGenericRecordsToo() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "bad\ud800"));
            rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.INVALID_VALUE);
        }
        try (Fixture f = new Fixture("(\"id\" BIGINT,\"v\" VARBINARY(100))")) {
            RecordSchema schema = new RecordSchema(List.of(SCHEMA.field("id"), new FieldDefinition("v", ValueType.BINARY, true)));
            Source source = f.source(new TypedRecord(schema, List.of(1L, new byte[9])));
            rolledBack(f, source, f.execute(source, f.plan(schema, limits(2, 100, 8, 1000), MAPPINGS)), FailureCode.VALUE_LIMIT_EXCEEDED);
        }
    }

    @Test void swallowedConsumerRejectionCannotTurnPartialSourceIntoSuccess() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"), row(3, "three"), row(4, "four"));
            source.swallowConsumerFailure = true;
            rolledBack(f, source, f.execute(source, f.plan(limits(2, 2, 100, 1000))), FailureCode.ROW_LIMIT_EXCEEDED);
            assertEquals(4, source.delivered); assertEquals(1, f.sink.batches); assertEquals(1, source.reads);
            assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void secondBatchSqlFailureRollsBackEarlierBatchAndNeverRereadsSource() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"), row(1, "duplicate"), row(4, "four"));
            ExecutionResult result = f.execute(source, f.plan(normal()));
            rolledBack(f, source, result, FailureCode.WRITE_FAILED);
            assertEquals(4, source.delivered); assertEquals(4, f.sink.addBatches);
            assertEquals(2, result.batchedRows()); assertEquals(1, f.sink.batches);
            assertEquals(1, source.reads); assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void callbackAfterReadOrFromAnotherThreadIsRejectedEvenIfSourceSwallowsIt() throws Exception {
        for (boolean duringClose : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"));
                Runnable late = () -> assertThrows(Exception.class, () -> source.retainedConsumer.accept(row(3, "three")));
                if (duringClose) source.onClose = late;
                else source.onReadReturn = () -> {
                    java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
                    Thread reader = new Thread(() -> {
                        try { late.run(); }
                        catch (Throwable failure) { error.set(failure); }
                    });
                    reader.start();
                    try { reader.join(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                    if (error.get() != null) throw new AssertionError(error.get());
                };
                rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.READ_FAILED);
                assertEquals(1, f.sink.batches); assertEquals(1, source.reads);
                assertFalse(f.hooks.events.contains("before"));
            }
        }
    }

    @Test void cancellationAdmissionAndLeaseLossStopBeforeFirstBatchAndBetweenBatches() throws Exception {
        for (FailureCode stop : List.of(FailureCode.CANCELLED, FailureCode.LEASE_LOST)) {
            for (boolean between : List.of(true, false)) {
                try (Fixture f = new Fixture()) {
                    Source source = f.source(row(1, "one"), row(2, "two"), row(3, "three"));
                    f.hooks.stop = stop;
                    if (between) f.sink.onBatch = () -> f.hooks.cancelled = true;
                    else f.hooks.stopCheck = 3;
                    rolledBack(f, source, f.execute(source, f.plan(normal())), stop);
                    assertEquals(between ? 1 : 0, f.sink.batches);
                    assertFalse(f.hooks.events.contains("before"));
                }
            }
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"));
            f.hooks.stopCheck = 1; f.hooks.stop = FailureCode.ADMISSION_DENIED;
            ExecutionResult result = f.execute(source, f.plan(normal()));
            assertEquals(FailureCode.ADMISSION_DENIED, result.code());
            assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.targetState());
            assertEquals(0, source.reads); assertEquals(1, source.closes); assertEquals(0, f.sink.rollbacks);
        }
    }

    @Test void interruptionAndDeadlineDuringReadCloseOrBatchPreventCommitAck() throws Exception {
        for (int stage = 0; stage < 3; stage++) {
            try (Fixture f = new Fixture()) {
                AtomicLong nanos = new AtomicLong();
                Source source = f.source(row(1, "one"), row(2, "two"));
                Runnable expire = () -> nanos.set(31_000_000_000L);
                if (stage == 0) source.onReadReturn = expire;
                if (stage == 1) source.onClose = expire;
                if (stage == 2) f.sink.onBatch = expire;
                ExecutionResult result = new RecordJdbcExecutor(nanos::get).execute(source, f.sink.connection, f.plan(normal()), f.hooks);
                rolledBack(f, source, result, FailureCode.TIMEOUT);
                assertFalse(f.hooks.events.contains("before"));
            }
        }
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"));
            source.onReadReturn = () -> Thread.currentThread().interrupt();
            ExecutionResult result;
            try { result = f.execute(source, f.plan(normal())); }
            finally { Thread.interrupted(); }
            rolledBack(f, source, result, FailureCode.CANCELLED);
            assertFalse(f.hooks.events.contains("before"));
        }
    }

    @Test void rejectedAckIsRollbackButExceptionOrMissingBeforeCommitAckIsUnknown() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"));
            f.hooks.reject = true;
            rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.COMMIT_REJECTED);
            assertTrue(f.hooks.events.indexOf("source-closed") < f.hooks.events.indexOf("before"));
        }
        for (boolean missing : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"));
                f.hooks.beforeThrow = !missing;
                ExecutionHooks hooks = proxy(ExecutionHooks.class, (p, method, args) -> {
                    Object answer = call(f.hooks, method, args);
                    return missing && method.getName().equals("beforeCommit") ? null : answer;
                });
                ExecutionResult result = new RecordJdbcExecutor().execute(source, f.sink.connection, f.plan(normal()), hooks);
                unknown(f, source, result, ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.COMMIT_ACK_FAILED);
                assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks); assertEquals(0, f.targetRows());
                assertFalse(f.hooks.events.contains("rolled"));
            }
        }
    }

    @Test void leaseLossAfterCommittingAckDoesNotReleaseLockEvenIfLocalRollbackSucceeds() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"), row(2, "two"));
            f.hooks.onCheck = hooks -> { if (hooks.events.contains("before")) hooks.lost = true; };
            ExecutionResult result = f.execute(source, f.plan(normal()));
            unknown(f, source, result, ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.LEASE_LOST);
            assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks); assertEquals(0, f.targetRows());
            assertFalse(f.hooks.events.contains("rolled"));
        }
    }

    @Test void commitFailureBeforeOrAfterExecutionIsUnknownAndNeverRetriedOrRollbackConfirmed() throws Exception {
        for (boolean after : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"));
                f.sink.commitBeforeThrow = !after; f.sink.commitAfterThrow = after;
                ExecutionResult result = f.execute(source, f.plan(normal()));
                unknown(f, source, result, ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.COMMIT_FAILED);
                assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
                assertEquals(after ? 2 : 0, f.targetRows());
                assertFalse(f.hooks.events.contains("after")); assertFalse(f.hooks.events.contains("rolled"));
                assertTrue(f.hooks.events.indexOf("source-closed") < f.hooks.events.indexOf("commit"));
            }
        }
    }

    @Test void afterCommitAckOrDeadlineFailureRemainsUnknownAfterOneCommit() throws Exception {
        for (boolean timeout : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                AtomicLong nanos = new AtomicLong();
                Source source = f.source(row(1, "one"), row(2, "two"));
                f.hooks.afterThrow = !timeout; f.hooks.unknownThrow = true;
                if (timeout) f.sink.onCommit = () -> nanos.set(31_000_000_000L);
                ExecutionResult result = new RecordJdbcExecutor(nanos::get).execute(source, f.sink.connection, f.plan(normal()), f.hooks);
                unknown(f, source, result, ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN,
                        timeout ? FailureCode.TIMEOUT : FailureCode.COMMIT_ACK_FAILED);
                assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks); assertEquals(2, f.targetRows());
                assertFalse(f.hooks.events.contains("rolled"));
            }
        }
    }

    @Test void targetRollbackOrItsAckFailureIsUnknownAndNoSourceRetryOccurs() throws Exception {
        for (boolean ack : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Source source = f.source(row(1, "one"), row(2, "two"));
                source.closeFailure = new IOException("private late close failure");
                f.sink.rollbackThrow = !ack; f.hooks.rollbackAckThrow = ack;
                ExecutionResult result = f.execute(source, f.plan(normal()));
                unknown(f, source, result, ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN,
                        ack ? FailureCode.ROLLBACK_ACK_FAILED : FailureCode.ROLLBACK_FAILED);
                assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks);
                assertFalse(f.hooks.events.contains("before"));
                assertEquals(ack, f.hooks.events.contains("rolled"));
            }
        }
    }

    @Test void targetWarningsOnBatchStatementOrAfterCloseAreFailClosedIncludingEmptySources() throws Exception {
        for (int fault = 0; fault < 3; fault++) {
            try (Fixture f = new Fixture()) {
                Source source = fault == 0 ? f.source(row(1, "one"), row(2, "two")) : f.source();
                Connection connection = f.sink.connection;
                if (fault == 0) f.sink.warnAfterBatch = true;
                if (fault == 1) connection = proxy(Connection.class, (p, method, args) -> {
                    Object value = call(f.sink.connection, method, args);
                    if (!method.getName().equals("prepareStatement") || !((String) args[0]).startsWith("INSERT")) return value;
                    PreparedStatement statement = (PreparedStatement) value;
                    return proxy(PreparedStatement.class, (sp, sm, sa) -> sm.getName().equals("getWarnings")
                            ? new SQLWarning("private statement truncation") : call(statement, sm, sa));
                });
                AtomicBoolean closed = new AtomicBoolean();
                if (fault == 2) {
                    source.onClose = () -> closed.set(true);
                    connection = proxy(Connection.class, (p, method, args) -> method.getName().equals("getWarnings") && closed.get()
                            ? new SQLWarning("private late warning") : call(f.sink.connection, method, args));
                }
                ExecutionResult result = new RecordJdbcExecutor().execute(source, connection, f.plan(normal()), f.hooks);
                rolledBack(f, source, result, FailureCode.INVALID_VALUE);
                assertFalse(f.hooks.events.contains("before"));
            }
        }
    }

    @Test void targetProbePrecedesFrozenMetadataAndDriftPreventsReadingSource() throws Exception {
        try (Fixture f = new Fixture()) {
            Source source = f.source(row(1, "one"));
            AtomicBoolean locked = new AtomicBoolean();
            Connection connection = requireProbe(f, locked, () -> { });
            ExecutionResult result = new RecordJdbcExecutor().execute(source, connection, f.plan(normal()), f.hooks);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertTrue(locked.get()); assertEquals(1, source.reads); assertEquals(1, source.closes);
        }
        for (boolean resultMetadata : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                RecordJdbcPlan plan = f.plan(normal());
                f.sink.resultDrift = resultMetadata; f.sink.metadataDrift = !resultMetadata;
                Source source = f.source(row(1, "one"));
                rolledBack(f, source, f.execute(source, plan), FailureCode.SCHEMA_DRIFT);
                assertEquals(0, source.reads); assertEquals(0, f.sink.addBatches);
            }
        }
        try (Fixture f = new Fixture("(\"id\" BIGINT,\"v\" VARCHAR(200) GENERATED ALWAYS AS ('generated'))")) {
            Source source = f.source(row(1, "one"));
            rolledBack(f, source, f.execute(source, f.plan(normal())), FailureCode.SCHEMA_DRIFT);
            assertEquals(0, source.reads); assertEquals(0, f.sink.addBatches);
        }
    }

    @Test void mysqlUsesUtcAndRejectsUnsafeSessionOrEngineThenRechecksAfterMdl() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sink.mysql();
            Source source = f.source(row(1, "one"));
            ExecutionResult result = f.execute(source, f.plan(normal()));
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertTrue(f.sink.setUtc); assertEquals(1, source.reads); assertEquals(1, source.closes);
        }
        for (int fault = 0; fault < 3; fault++) {
            try (Fixture f = new Fixture()) {
                f.sink.mysql();
                if (fault == 0) f.sink.engine = "MyISAM";
                if (fault == 1) f.sink.sqlMode = "NO_AUTO_VALUE_ON_ZERO";
                if (fault == 2) f.sink.zone = "SYSTEM";
                Source source = f.source(row(1, "one"));
                ExecutionResult result = f.execute(source, f.plan(normal()));
                assertEquals(ExecutionResult.Status.FAILED, result.status());
                assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.targetState());
                assertEquals(fault == 0 ? FailureCode.NON_TRANSACTIONAL_TABLE : fault == 1
                        ? FailureCode.UNSAFE_SQL_MODE : FailureCode.TRANSACTION_SETUP_FAILED, result.code());
                assertEquals(0, source.reads); assertEquals(1, source.closes);
                assertEquals(0, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            }
        }
        try (Fixture f = new Fixture()) {
            f.sink.mysql();
            Source source = f.source(row(1, "one"));
            AtomicBoolean locked = new AtomicBoolean();
            Connection connection = requireProbe(f, locked, () -> f.sink.engine = "MyISAM");
            ExecutionResult result = new RecordJdbcExecutor().execute(source, connection, f.plan(normal()), f.hooks);
            rolledBack(f, source, result, FailureCode.NON_TRANSACTIONAL_TABLE);
            assertTrue(locked.get()); assertEquals(0, source.reads);
        }
    }

    @Test void postgresIdentityOverrideAndMysqlExplicitZeroModeMatchP1() throws Exception {
        for (boolean mysql : List.of(true, false)) {
            try (Fixture f = new Fixture("(\"id\" BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,\"v\" VARCHAR(200))")) {
                if (mysql) f.sink.mysql();
                Source source = f.source(row(0, "zero"));
                ExecutionResult result = f.execute(source, f.plan(normal()));
                assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                try (Statement statement = f.admin.createStatement(); ResultSet r = statement.executeQuery("SELECT \"id\" FROM " + table("dst"))) {
                    assertTrue(r.next()); assertEquals(0, r.getLong(1)); assertFalse(r.next());
                }
                assertEquals(!mysql, f.sink.preparedSql.stream().anyMatch(s -> s.contains("OVERRIDING SYSTEM VALUE")));
            }
        }
        try (Fixture f = new Fixture("(\"id\" BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,\"v\" VARCHAR(200))")) {
            f.sink.mysql(); f.sink.sqlMode = "STRICT_TRANS_TABLES";
            Source source = f.source(row(0, "zero"));
            ExecutionResult result = f.execute(source, f.plan(normal()));
            assertEquals(FailureCode.UNSAFE_SQL_MODE, result.code());
            assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.targetState());
            assertEquals(0, source.reads); assertEquals(1, source.closes); assertEquals(0, f.sink.commits);
        }
    }

    private static Connection requireProbe(Fixture f, AtomicBoolean locked, Runnable afterProbe) {
        return proxy(Connection.class, (p, method, args) -> {
            Object value = call(f.sink.connection, method, args);
            if (method.getName().equals("getMetaData")) {
                DatabaseMetaData metadata = (DatabaseMetaData) value;
                return proxy(DatabaseMetaData.class, (mp, mm, ma) -> {
                    if (List.of("getTables", "getColumns", "getPrimaryKeys").contains(mm.getName()) && !locked.get()) {
                        throw new SQLException("private metadata queried before schema lock");
                    }
                    return call(metadata, mm, ma);
                });
            }
            if (method.getName().equals("prepareStatement") && ((String) args[0]).endsWith(" WHERE 1=0")) {
                PreparedStatement statement = (PreparedStatement) value;
                return proxy(PreparedStatement.class, (sp, sm, sa) -> {
                    if (sm.getName().equals("executeQuery")) assertFalse(f.sink.raw.getAutoCommit());
                    Object result = call(statement, sm, sa);
                    if (sm.getName().equals("executeQuery")) { locked.set(true); afterProbe.run(); }
                    return result;
                });
            }
            return value;
        });
    }
}
