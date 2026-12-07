package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.*;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class JdbcBatchExecutorTest {
    @Test void independentWriteStatementCloseFailureBelongsToSinkAfterSourceEof() throws Exception {
        try (Fixture f = basic(3)) {
            List<JdbcObservations.Stage> failures = new ArrayList<>();
            Connection target = (Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        Object value;
                        try { value = method.invoke(f.sink.connection, args); }
                        catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                        if (method.getName().equals("prepareStatement") && ((String) args[0]).startsWith("INSERT")) {
                            PreparedStatement write = (PreparedStatement) value;
                            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                                    new Class<?>[]{PreparedStatement.class}, (statement, call, parameters) -> {
                                        try {
                                            Object result = call.invoke(write, parameters);
                                            if (call.getName().equals("close")) throw new SQLException("private-write-close");
                                            return result;
                                        } catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                                    });
                        }
                        return value;
                    });
            ExecutionResult result = new JdbcBatchExecutor().execute(f.source.connection, target, f.plan(normal(), ""), f.hooks,
                    new JdbcObservations() { public void failed(Stage stage, FailureCode code) { failures.add(stage); } });
            assertEquals(ExecutionResult.Status.FAILED, result.status());
            assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
            assertEquals(List.of(JdbcObservations.Stage.SINK), failures);
            assertEquals(0, f.targetRows()); assertEquals(0, f.sink.commits);
        }
    }

    @Test void legacyDirectJdbcCollectsActualSourceMapAndConfirmedSinkWork() throws Exception {
        try (Fixture f = basic(3)) {
            long[] counts = new long[5];
            JdbcObservations observations = new JdbcObservations() {
                public void sourceOutput() { counts[0]++; }
                public void mappingInput() { counts[1]++; }
                public void mappingOutput() { counts[2]++; }
                public void sinkInput() { counts[3]++; }
                public void sinkOutput(long count) { counts[4] += count; }
            };
            f.sink.onBatch = () -> assertTrue(counts[4] < counts[3]);
            ExecutionResult result = new JdbcBatchExecutor().execute(f.source.connection, f.sink.connection,
                    f.plan(normal(), ""), f.hooks, observations);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
            assertArrayEquals(new long[]{3, 3, 3, 3, 3}, counts); assertEquals(3, f.targetRows());
        }
    }

    static final class Fixture implements AutoCloseable {
        final String db = database();
        final Connection admin = open(db);
        final Hooks hooks = new Hooks();
        final Probe source = new Probe(open(db));
        final Probe sink = new Probe(open(db), hooks.events);
        Fixture() throws SQLException { }
        JdbcBatchPlan plan(JdbcBudgets b, String filter, JdbcBatchPlan.Mapping... map) throws SQLException {
            return JdbcTestSupport.plan(admin, "src", "dst", b, filter, map);
        }
        ExecutionResult execute(JdbcBatchPlan plan) {
            ExecutionResult r = new JdbcBatchExecutor().execute(source.connection, sink.connection, plan, hooks);
            ExecutionResult.TargetState expected = switch (r.status()) {
                case SUCCEEDED -> ExecutionResult.TargetState.COMMITTED;
                case FAILED -> sink.rollbacks == 0 ? ExecutionResult.TargetState.NOT_STARTED : ExecutionResult.TargetState.ROLLED_BACK;
                case ROLLBACK_OUTCOME_UNKNOWN, COMMIT_OUTCOME_UNKNOWN -> ExecutionResult.TargetState.UNKNOWN;
            };
            assertEquals(expected, r.targetState());
            return r;
        }
        long targetRows() throws SQLException { return count(admin, "dst"); }
        @Override public void close() throws SQLException { source.close(); sink.close(); admin.close(); }
    }
    static Fixture basic(int rows) throws SQLException {
        Fixture f = new Fixture();
        sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(200))");
        sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(200))");
        for (int i = 1; i <= rows; i++) sql(f.admin, "INSERT INTO " + table("src") + " VALUES (" + i + ",'值" + i + "')");
        return f;
    }
    static JdbcBudgets normal() { return limits(2, 100, 65_536, 8 * 1024 * 1024); }
    static void failedRollback(Fixture f, ExecutionResult r, FailureCode code) throws SQLException {
        assertEquals(ExecutionResult.Status.FAILED, r.status());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, r.targetState());
        assertEquals(code, r.code());
        assertEquals(0, f.targetRows());
        assertEquals(0, f.sink.commits);
        assertEquals(1, f.sink.rollbacks);
        assertTrue(f.hooks.events.contains("rolled"));
        assertFalse(f.hooks.events.contains("unknown"));
        assertFalse(f.sink.connection.getAutoCommit());
        assertEquals(0, f.source.closes);
        assertEquals(0, f.sink.closes);
    }

    @Test void resultModelRejectsUnknownDisguisedAsConfirmedRollback() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN,
                FailureCode.COMMIT_FAILED, ExecutionResult.TargetState.ROLLED_BACK, 1, 1, 8, 0));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionResult(ExecutionResult.Status.SUCCEEDED,
                FailureCode.NONE, ExecutionResult.TargetState.NOT_STARTED, 0, 0, 0, 0));
        assertEquals(ExecutionResult.TargetState.NOT_STARTED, new JdbcBatchExecutor().execute(null, null, null, null).targetState());
    }

    @Test void realH2PreservesEveryCoreTypeNullPrecisionBinaryUnicodeAndNanos() throws Exception {
        try (Fixture f = new Fixture()) {
            String columns = " (\"id\" BIGINT PRIMARY KEY, \"flag\" BOOLEAN, \"amount\" DECIMAL(20,4),"
                    + " \"text\" VARCHAR(500), \"bytes\" VARBINARY(500), \"day\" DATE, \"time\" TIME(9),"
                    + " \"local\" TIMESTAMP(9), \"instant\" TIMESTAMP(9) WITH TIME ZONE)";
            sql(f.admin, "CREATE TABLE " + table("src") + columns);
            sql(f.admin, "CREATE TABLE " + table("dst") + columns);
            LocalDate day = LocalDate.of(2024, 2, 29);
            LocalTime time = LocalTime.of(23, 59, 58, 123456789);
            LocalDateTime local = LocalDateTime.of(day, time);
            Instant instant = Instant.parse("2024-02-29T15:59:58.123456789Z");
            byte[] bytes = {0, 1, -1, 80};
            try (PreparedStatement p = f.admin.prepareStatement("INSERT INTO " + table("src") + " VALUES (?,?,?,?,?,?,?,?,?)")) {
                p.setLong(1, Long.MIN_VALUE); p.setBoolean(2, true); p.setBigDecimal(3, new BigDecimal("1234567890123456.7800"));
                p.setString(4, "中文 ' 引号 \\ 和𐀀"); p.setBytes(5, bytes); p.setObject(6, day); p.setObject(7, time);
                p.setObject(8, local); p.setObject(9, instant.atOffset(ZoneOffset.ofHours(8))); p.executeUpdate();
                p.setLong(1, Long.MAX_VALUE);
                for (int i = 2; i <= 9; i++) p.setNull(i, Types.NULL);
                p.executeUpdate();
            }
            ExecutionResult result = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(2, result.committedRows()); assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            assertEquals(1, f.source.rollbacks); assertEquals(0, f.source.commits);
            assertFalse(f.source.connection.getAutoCommit()); assertFalse(f.sink.connection.getAutoCommit());
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, f.source.raw.getTransactionIsolation());
            assertEquals(ResultSet.CLOSE_CURSORS_AT_COMMIT, f.source.requestedHoldability);
            assertEquals(2, f.source.fetchSize); assertEquals(101, f.source.maxRows); assertEquals(0, f.source.maxFieldSizeCalls);
            try (Statement s = f.admin.createStatement(); ResultSet r = s.executeQuery("SELECT * FROM " + table("dst") + " ORDER BY \"id\"")) {
                assertTrue(r.next()); assertEquals(Long.MIN_VALUE, r.getLong(1)); assertTrue(r.getBoolean(2));
                assertEquals(new BigDecimal("1234567890123456.7800"), r.getBigDecimal(3));
                assertEquals("中文 ' 引号 \\ 和𐀀", r.getString(4)); assertArrayEquals(bytes, r.getBytes(5));
                assertEquals(day, r.getObject(6, LocalDate.class)); assertEquals(time, r.getObject(7, LocalTime.class));
                assertEquals(local, r.getObject(8, LocalDateTime.class)); assertEquals(instant, r.getObject(9, OffsetDateTime.class).toInstant());
                assertTrue(r.next()); for (int i = 2; i <= 9; i++) assertNull(r.getObject(i)); assertFalse(r.next());
            }
            int before = f.hooks.events.indexOf("before"), commit = f.hooks.events.indexOf("commit"), after = f.hooks.events.indexOf("after");
            assertEquals("check", f.hooks.events.get(commit - 1)); assertTrue(before < commit && commit < after);
            assertTrue(f.source.statementsClosed > 0); assertTrue(f.sink.statementsClosed > 0); assertTrue(f.source.resultsClosed > 0);
        }
    }

    @Test void mappingFilterAndZeroRowsUseBoundLiteralsAndOrderedOutput() throws Exception {
        try (Fixture f = basic(5)) {
            sql(f.admin, "ALTER TABLE " + table("dst") + " ALTER COLUMN \"v\" RENAME TO \"重命名\"");
            JdbcBatchPlan plan = f.plan(normal(), "(id BETWEEN 2 AND 5 AND id IN (2,4,5)) AND v IS NOT NULL",
                    new JdbcBatchPlan.Mapping("v", "重命名"), new JdbcBatchPlan.Mapping("id", "id"));
            ExecutionResult r = f.execute(plan);
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString); assertEquals(3, f.targetRows());
            assertTrue(f.sink.preparedSql.stream().anyMatch(s -> s.startsWith("INSERT") && s.contains("(\"重命名\",\"id\")")));
            assertEquals(2, f.sink.batches); assertEquals(1, f.sink.commits);
        }
        try (Fixture f = basic(2)) {
            ExecutionResult r = f.execute(f.plan(normal(), "id < 0 OR (v IS NULL AND id > 100)"));
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status()); assertEquals(0, f.targetRows());
            assertEquals(0, r.readRows()); assertEquals(0, f.sink.batches); assertEquals(1, f.sink.commits);
        }
    }

    @Test void allBatchesRollbackOnDuplicatePrimaryKey() throws Exception {
        try (Fixture f = basic(5)) {
            sql(f.admin, "INSERT INTO " + table("dst") + " VALUES (4,'existing')");
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.FAILED, r.status()); assertEquals(FailureCode.WRITE_FAILED, r.code());
            assertEquals(1, f.targetRows()); assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks);
            assertTrue(f.hooks.events.contains("rolled")); assertTrue(f.sink.batches >= 1);
            assertFalse(r.toString().contains("existing"));
        }
    }

    @Test void mappedNullViolationRollsBackEarlierBatch() throws Exception {
        try (Fixture f = basic(3)) {
            sql(f.admin, "ALTER TABLE " + table("dst") + " ALTER COLUMN \"v\" SET NOT NULL");
            sql(f.admin, "UPDATE " + table("src") + " SET \"v\"=NULL WHERE \"id\"=3");
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            failedRollback(f, r, FailureCode.INVALID_VALUE); assertEquals(1, f.sink.batches);
        }
    }

    @Test void decimalOverflowAndScaleAreNotRounded() throws Exception {
        for (String bad : List.of("9999.99", "1.234")) {
            try (Fixture f = new Fixture()) {
                sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY, \"v\" DECIMAL(20,3))");
                sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY, \"v\" DECIMAL(5,2))");
                sql(f.admin, "INSERT INTO " + table("src") + " VALUES (1," + bad + ")");
                failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
            }
        }
    }

    @Test void int64OverflowFromDriverCannotWrapAndTypeCannotBeSilentlyConverted() throws Exception {
        try (Fixture f = basic(2)) {
            f.source.rowWrapper = r -> proxy(ResultSet.class, (p, m, a) -> m.getName().equals("getBigDecimal")
                    ? new BigDecimal("9223372036854775808") : call(r, m, a));
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
        }
        try (Fixture f = basic(2)) {
            JdbcTable source = snapshot(f.admin, "src"), target = snapshot(f.admin, "dst");
            assertThrows(IllegalArgumentException.class, () -> new JdbcBatchPlan(source, target,
                    List.of(new JdbcBatchPlan.Mapping("id", "v")), JdbcPredicate.parse("", source.recordSchema()), normal()));
            assertEquals(0, f.targetRows()); assertEquals(0, f.sink.commits);
        }
    }

    @Test void narrowedIntegerAndTemporalPrecisionRejectRatherThanTruncate() throws Exception {
        try (Fixture f = basic(2)) {
            sql(f.admin, "ALTER TABLE " + table("dst") + " ALTER COLUMN \"id\" SMALLINT");
            sql(f.admin, "INSERT INTO " + table("src") + " VALUES (40000,'too large')");
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
        }
        try (Fixture f = new Fixture()) {
            sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY, \"v\" TIMESTAMP(9))");
            sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY, \"v\" TIMESTAMP(3))");
            sql(f.admin, "INSERT INTO " + table("src") + " VALUES (1,TIMESTAMP '2024-01-01 01:02:03.123456789')");
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
        }
    }

    @Test void rowLimitDetectsExtraRowAndRollsBackAllBatches() throws Exception {
        try (Fixture f = basic(5)) {
            ExecutionResult r = f.execute(f.plan(limits(2, 4, 1000, 10000), ""));
            failedRollback(f, r, FailureCode.ROW_LIMIT_EXCEEDED); assertEquals(5, r.readRows()); assertEquals(2, f.sink.batches);
        }
    }

    @Test void maxZeroRowsDoesNotPretendSourceWasEmpty() throws Exception {
        try (Fixture f = basic(1)) { failedRollback(f, f.execute(f.plan(limits(2, 0, 1000, 10000), "")), FailureCode.ROW_LIMIT_EXCEEDED); }
    }

    @Test void utf8SingleValueLimitIsAppliedWhileStreaming() throws Exception {
        try (Fixture f = basic(1)) {
            sql(f.admin, "UPDATE " + table("src") + " SET \"v\"=REPEAT('中',100)");
            AtomicInteger readChars = new AtomicInteger();
            f.source.rowWrapper = r -> proxy(ResultSet.class, (p, m, a) -> {
                Object result = call(r, m, a);
                if (!m.getName().equals("getCharacterStream") || result == null) return result;
                return new FilterReader((Reader) result) {
                    @Override public int read(char[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len); if (n > 0) readChars.addAndGet(n); return n;
                    }
                };
            });
            failedRollback(f, f.execute(f.plan(limits(2, 100, 12, 10000), "")), FailureCode.VALUE_LIMIT_EXCEEDED);
            assertTrue(readChars.get() <= 13); assertEquals(0, f.source.maxFieldSizeCalls);
        }
    }

    @Test void binaryLimitIsAppliedBeforeReadingWholeValue() throws Exception {
        try (Fixture f = new Fixture()) {
            sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARBINARY(500))");
            sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARBINARY(500))");
            try (PreparedStatement s = f.admin.prepareStatement("INSERT INTO " + table("src") + " VALUES(1,?)")) { s.setBytes(1, new byte[400]); s.executeUpdate(); }
            AtomicInteger readBytes = new AtomicInteger();
            f.source.rowWrapper = r -> proxy(ResultSet.class, (p, m, a) -> {
                Object result = call(r, m, a);
                if (!m.getName().equals("getBinaryStream") || result == null) return result;
                return new FilterInputStream((InputStream) result) {
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len); if (n > 0) readBytes.addAndGet(n); return n;
                    }
                };
            });
            failedRollback(f, f.execute(f.plan(limits(2, 100, 12, 10000), "")), FailureCode.VALUE_LIMIT_EXCEEDED);
            assertEquals(13, readBytes.get());
        }
    }

    @Test void accumulatedBatchBytesAbortRatherThanDropOrEarlyCommit() throws Exception {
        try (Fixture f = basic(3)) {
            // Each row is 8-byte id + 4-byte UTF-8 value; 2 rows exceed the 20-byte pending batch cap.
            failedRollback(f, f.execute(f.plan(limits(3, 100, 100, 20), "")), FailureCode.BATCH_LIMIT_EXCEEDED);
            assertEquals(0, f.sink.batches);
        }
    }

    @Test void mappedGeneratedTargetIsRejectedFromLockedMetadataBeforeAnyBatchBinding() throws Exception {
        try (Fixture f = new Fixture()) {
            sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(200))");
            sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(200) GENERATED ALWAYS AS ('generated'))");
            sql(f.admin, "INSERT INTO " + table("src") + " VALUES(1,'input')");
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.SCHEMA_DRIFT);
            assertEquals(0, f.sink.addBatches); assertEquals(0, f.sink.batches);
        }
    }

    @Test void frozenTableAndPrimaryKeyChecksOccurAfterTransactionHeldSchemaProbes() throws Exception {
        try (Fixture f = basic(3)) {
            AtomicBoolean sourceLocked = new AtomicBoolean(), targetLocked = new AtomicBoolean();
            ExecutionResult r = new JdbcBatchExecutor().execute(requireSchemaProbe(f.source, sourceLocked),
                    requireSchemaProbe(f.sink, targetLocked), f.plan(normal(), ""), f.hooks);
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString);
            assertEquals(ExecutionResult.TargetState.COMMITTED, r.targetState());
            assertTrue(sourceLocked.get()); assertTrue(targetLocked.get()); assertEquals(3, f.targetRows());
        }
    }

    private static Connection requireSchemaProbe(Probe probe, AtomicBoolean locked) {
        return proxy(Connection.class, (p, method, args) -> {
            Object value = call(probe.connection, method, args);
            if (method.getName().equals("getMetaData")) {
                DatabaseMetaData metadata = (DatabaseMetaData) value;
                return proxy(DatabaseMetaData.class, (mp, mm, ma) -> {
                    if (List.of("getTables", "getColumns", "getPrimaryKeys").contains(mm.getName()) && !locked.get()) {
                        throw new SQLException("schema metadata checked before the schema lock");
                    }
                    return call(metadata, mm, ma);
                });
            }
            if (method.getName().equals("prepareStatement") && ((String) args[0]).endsWith(" WHERE 1=0")) {
                PreparedStatement statement = (PreparedStatement) value;
                return proxy(PreparedStatement.class, (sp, sm, sa) -> {
                    Object result = call(statement, sm, sa);
                    if (sm.getName().equals("executeQuery")) locked.set(true);
                    return result;
                });
            }
            return value;
        });
    }

    @Test void admissionRoundTripsScaleWithBatchesNotRowsOrStreamChunks() throws Exception {
        for (int rows : List.of(0, 1, 7)) {
            try (Fixture f = basic(rows)) {
                f.source.rowWrapper = r -> proxy(ResultSet.class, (p, m, a) -> {
                    Object value = call(r, m, a);
                    if (!m.getName().equals("getCharacterStream") || value == null) return value;
                    return new FilterReader((Reader) value) {
                        @Override public int read(char[] buffer, int off, int len) throws IOException {
                            return super.read(buffer, off, Math.min(1, len));
                        }
                    };
                });
                ExecutionResult r = f.execute(f.plan(limits(3, 100, 65_536, 8 * 1024 * 1024), ""));
                int batches = (rows + 2) / 3;
                assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString);
                assertEquals(rows, f.targetRows()); assertEquals(batches, f.sink.batches);
                assertEquals(2 * batches + 4, f.hooks.checks, "checks belong at admission, transaction, batches and commit boundaries");
                for (int i = 0; i < f.hooks.events.size(); i++) {
                    if (List.of("batch", "before", "commit").contains(f.hooks.events.get(i))) {
                        assertTrue(i > 0); assertEquals("check", f.hooks.events.get(i - 1));
                    }
                }
                assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            }
        }
    }

    @Test void cancellationAndLostLeaseBeforeFirstBatchAndBetweenBatches() throws Exception {
        for (FailureCode stop : List.of(FailureCode.CANCELLED, FailureCode.LEASE_LOST)) {
            try (Fixture f = basic(4)) {
                f.hooks.stopCheck = 3; f.hooks.stop = stop;
                failedRollback(f, f.execute(f.plan(normal(), "")), stop); assertEquals(0, f.sink.batches);
            }
            try (Fixture f = basic(4)) {
                f.sink.onBatch = () -> { f.hooks.cancelled = true; f.hooks.stop = stop; };
                failedRollback(f, f.execute(f.plan(normal(), "")), stop); assertEquals(1, f.sink.batches);
                assertFalse(f.hooks.events.contains("before"));
            }
        }
    }

    @Test void admissionRefusedBeforeAnyTransactionDoesNotTouchConnections() throws Exception {
        try (Fixture f = basic(2)) {
            f.hooks.stopCheck = 1; f.hooks.stop = FailureCode.ADMISSION_DENIED;
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(FailureCode.ADMISSION_DENIED, r.code()); assertEquals(ExecutionResult.Status.FAILED, r.status());
            assertEquals(0, f.sink.batches); assertEquals(0, f.sink.rollbacks); assertTrue(f.sink.raw.getAutoCommit()); assertEquals(0, f.targetRows());
        }
    }

    @Test void timeoutBetweenBatchesRollsBack() throws Exception {
        try (Fixture f = basic(5)) {
            AtomicLong nanos = new AtomicLong();
            f.sink.onBatch = () -> nanos.set(31_000_000_000L);
            ExecutionResult r = new JdbcBatchExecutor(nanos::get).execute(f.source.connection, f.sink.connection, f.plan(normal(), ""), f.hooks);
            failedRollback(f, r, FailureCode.TIMEOUT); assertEquals(1, f.sink.batches);
        }
    }

    @Test void deadlineExceededInsideCommitIsUnknownNotSuccessOrRollback() throws Exception {
        try (Fixture f = basic(3)) {
            AtomicLong nanos = new AtomicLong();
            f.sink.onCommit = () -> nanos.set(31_000_000_000L);
            ExecutionResult r = new JdbcBatchExecutor(nanos::get).execute(f.source.connection, f.sink.connection, f.plan(normal(), ""), f.hooks);
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, r.status()); assertEquals(ExecutionResult.TargetState.UNKNOWN, r.targetState()); assertEquals(FailureCode.TIMEOUT, r.code());
            assertEquals(3, f.targetRows()); assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            assertFalse(f.hooks.events.contains("after")); assertFalse(f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
        }
    }

    @Test void sourceConversionWarningCannotDisappearOnNextRowAndBeCommitted() throws Exception {
        try (Fixture f = basic(3)) {
            AtomicInteger rows = new AtomicInteger();
            f.source.rowWrapper = r -> proxy(ResultSet.class, (p, m, a) -> {
                if (m.getName().equals("next")) rows.incrementAndGet();
                if (m.getName().equals("getWarnings") && rows.get() == 1) return new SQLWarning("private truncation");
                return call(r, m, a);
            });
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
            assertEquals(0, f.sink.addBatches);
        }
    }

    @Test void explicitBeforeCommitRejectionIsConfirmedRollback() throws Exception {
        try (Fixture f = basic(3)) {
            f.hooks.reject = true;
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.COMMIT_REJECTED);
            assertTrue(f.hooks.events.indexOf("before") < f.hooks.events.indexOf("rollback"));
        }
    }

    @Test void missingBeforeCommitAckIsUnknownEvenWhenLocalRollbackSucceeded() throws Exception {
        try (Fixture f = basic(3)) {
            f.hooks.beforeThrow = true;
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, r.status()); assertEquals(ExecutionResult.TargetState.UNKNOWN, r.targetState()); assertEquals(FailureCode.COMMIT_ACK_FAILED, r.code());
            assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks); assertEquals(0, f.targetRows());
            assertFalse(f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
        }
    }

    @Test void leaseLossAfterDurableCommitAckCannotCommitOrReleaseLock() throws Exception {
        try (Fixture f = basic(2)) {
            f.hooks.onCheck = h -> { if (h.events.contains("before")) h.lost = true; };
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, r.status()); assertEquals(ExecutionResult.TargetState.UNKNOWN, r.targetState()); assertEquals(FailureCode.LEASE_LOST, r.code());
            assertEquals(0, f.sink.commits); assertEquals(0, f.targetRows());
            assertFalse(f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
        }
    }

    @Test void commitThrowsBeforeExecutionIsStillUnknownAndNeverRollbackConfirmed() throws Exception {
        try (Fixture f = basic(3)) {
            f.sink.commitBeforeThrow = true;
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, r.status()); assertEquals(ExecutionResult.TargetState.UNKNOWN, r.targetState()); assertEquals(FailureCode.COMMIT_FAILED, r.code());
            assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks); assertEquals(0, f.targetRows());
            assertEquals(3, count(f.sink.raw, "dst"));
            assertFalse(f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
            assertFalse(r.toString().contains("secret")); assertFalse(r.toString().contains("jdbc:"));
        }
    }

    @Test void commitSucceededThenDriverThrowsAndAfterCommitAckFailureAreUnknown() throws Exception {
        for (boolean driver : List.of(true, false)) {
            try (Fixture f = basic(3)) {
                f.sink.commitAfterThrow = driver; f.hooks.afterThrow = !driver; f.hooks.unknownThrow = true;
                ExecutionResult r = f.execute(f.plan(normal(), ""));
                assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, r.status()); assertEquals(ExecutionResult.TargetState.UNKNOWN, r.targetState());
                assertEquals(driver ? FailureCode.COMMIT_FAILED : FailureCode.COMMIT_ACK_FAILED, r.code());
                assertEquals(3, f.targetRows()); assertEquals(1, f.sink.commits); assertEquals(0, f.sink.rollbacks);
                assertFalse(f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
                assertEquals(!driver, f.hooks.events.contains("after"));
            }
        }
    }

    @Test void rollbackOrRollbackAckFailureNeverClaimsConfirmedRollback() throws Exception {
        for (boolean driver : List.of(true, false)) {
            try (Fixture f = basic(3)) {
                f.hooks.reject = true; f.sink.rollbackThrow = driver; f.hooks.rollbackAckThrow = !driver;
                ExecutionResult r = f.execute(f.plan(normal(), ""));
                assertEquals(ExecutionResult.Status.ROLLBACK_OUTCOME_UNKNOWN, r.status());
                assertEquals(driver ? FailureCode.ROLLBACK_FAILED : FailureCode.ROLLBACK_ACK_FAILED, r.code());
                assertEquals(0, f.targetRows()); assertEquals(0, f.sink.commits); assertEquals(1, f.sink.rollbacks);
                assertEquals(!driver, f.hooks.events.contains("rolled")); assertTrue(f.hooks.events.contains("unknown"));
            }
        }
    }

    @Test void samePhysicalTableWithDifferentConnectionObjectsIsRejected() throws Exception {
        try (Fixture f = basic(2)) {
            JdbcBatchPlan p = JdbcTestSupport.plan(f.admin, "src", "src", normal(), "");
            ExecutionResult r = f.execute(p);
            assertEquals(FailureCode.SAME_PHYSICAL_TABLE, r.code()); assertEquals(0, f.sink.commits); assertEquals(0, f.sink.rollbacks);
            assertEquals(2, count(f.admin, "src"));
        }
    }

    @Test void schemaAndResultMetadataDriftAreRejectedBeforeAnyWrite() throws Exception {
        for (boolean result : List.of(true, false)) {
            try (Fixture f = basic(2)) {
                f.source.resultDrift = result; f.source.metadataDrift = !result;
                failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.SCHEMA_DRIFT);
                assertEquals(0, f.sink.addBatches);
            }
        }
        try (Fixture f = basic(2)) {
            JdbcBatchPlan p = f.plan(normal(), "");
            sql(f.admin, "ALTER TABLE " + table("dst") + " ADD \"new\" INTEGER");
            failedRollback(f, f.execute(p), FailureCode.SCHEMA_DRIFT); assertEquals(0, f.sink.addBatches);
        }
    }

    @Test void unsupportedUnmappedColumnRemainsInFrozenSchemaButNotProjection() throws Exception {
        try (Fixture f = basic(2)) {
            sql(f.admin, "ALTER TABLE " + table("src") + " ADD \"unsupported\" DOUBLE PRECISION");
            JdbcBatchPlan p = f.plan(normal(), "");
            assertNull(p.source().columns().get(2).field());
            ExecutionResult r = f.execute(p);
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString); assertEquals(2, f.targetRows());
            assertTrue(f.source.preparedSql.stream().filter(s -> s.startsWith("SELECT")).noneMatch(s -> s.contains("unsupported")));
        }
    }

    @Test void missingPrimaryKeyAndUnsupportedSqlTypesAreNotGuessed() throws Exception {
        try (Fixture f = basic(2)) {
            JdbcTable from = snapshot(f.admin, "src");
            JdbcTable without = new JdbcTable(PG, from.schema(), from.table(), from.columns(), List.of());
            assertThrows(IllegalArgumentException.class, () -> new JdbcBatchPlan(without, snapshot(f.admin, "dst"),
                    List.of(new JdbcBatchPlan.Mapping("id", "id")), JdbcPredicate.parse("", without.recordSchema()), normal()));
            assertEquals(0, f.targetRows());
        }
        for (int sqlType : List.of(Types.FLOAT, Types.REAL, Types.DOUBLE, Types.TIME_WITH_TIMEZONE, Types.OTHER)) {
            JdbcColumn column = new JdbcColumn(new FieldDefinition("x", ValueType.STRING, true), sqlType, "unsupported", 10, 0, false);
            assertFalse(column.supported(PG));
        }
    }

    @Test void actualProductTransactionsAutocommitAndWarningsAreFailClosed() throws Exception {
        try (Fixture f = basic(2)) {
            f.sink.advertisedProduct = "H2";
            assertEquals(FailureCode.UNSUPPORTED_DATABASE, f.execute(f.plan(normal(), "")).code()); assertEquals(0, f.targetRows());
        }
        try (Fixture f = basic(2)) {
            f.sink.transactions = false;
            assertEquals(FailureCode.TRANSACTION_SETUP_FAILED, f.execute(f.plan(normal(), "")).code()); assertEquals(0, f.targetRows());
        }
        try (Fixture f = basic(2)) {
            f.sink.raw.setAutoCommit(false);
            assertEquals(FailureCode.INVALID_CONNECTION, f.execute(f.plan(normal(), "")).code()); assertEquals(0, f.sink.rollbacks); assertEquals(0, f.targetRows());
        }
        try (Fixture f = basic(2)) {
            f.sink.warnAfterBatch = true;
            failedRollback(f, f.execute(f.plan(normal(), "")), FailureCode.INVALID_VALUE);
        }
    }

    @Test void postgresGeneratedAlwaysIdentityAcceptsExplicitZeroWithoutGeneratingAnotherValue() throws Exception {
        try (Fixture f = new Fixture()) {
            sql(f.admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT PRIMARY KEY,\"v\" VARCHAR(20))");
            sql(f.admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,\"v\" VARCHAR(20))");
            sql(f.admin, "INSERT INTO " + table("src") + " VALUES (0,'zero'),(99,'ninety-nine')");
            ExecutionResult r = f.execute(f.plan(normal(), ""));
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString);
            try (Statement s = f.admin.createStatement(); ResultSet rows = s.executeQuery("SELECT \"id\" FROM " + table("dst") + " ORDER BY \"id\"")) {
                assertTrue(rows.next()); assertEquals(0, rows.getLong(1)); assertTrue(rows.next()); assertEquals(99, rows.getLong(1));
            }
            assertTrue(f.sink.preparedSql.stream().anyMatch(s -> s.contains("OVERRIDING SYSTEM VALUE")));
        }
    }

    @Test void compositePrimaryKeyDeterminesStableFullOrdering() throws Exception {
        try (Fixture f = new Fixture()) {
            sql(f.admin, "CREATE TABLE " + table("src") + " (\"a\" BIGINT NOT NULL,\"b\" BIGINT NOT NULL,\"v\" VARCHAR(20),PRIMARY KEY(\"a\",\"b\"))");
            sql(f.admin, "CREATE TABLE " + table("dst") + " (\"seq\" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,\"v\" VARCHAR(20))");
            sql(f.admin, "INSERT INTO " + table("src") + " VALUES(1,2,'third'),(1,1,'second'),(0,9,'first')");
            ExecutionResult r = f.execute(f.plan(normal(), "", new JdbcBatchPlan.Mapping("v", "v")));
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString);
            try (Statement s = f.admin.createStatement(); ResultSet rows = s.executeQuery("SELECT \"v\" FROM " + table("dst") + " ORDER BY \"seq\"")) {
                for (String value : List.of("first", "second", "third")) { assertTrue(rows.next()); assertEquals(value, rows.getString(1)); }
            }
            assertTrue(f.source.preparedSql.stream().anyMatch(s -> s.endsWith("ORDER BY \"a\",\"b\"")));
        }
    }

    @Test void identifiersWithQuotesSpacesChineseAndWildcardsAreEscapedExactly() throws Exception {
        try (Fixture f = new Fixture()) {
            String from = "源 表\"_%", to = "目标` 表", key = "主\" 键", value = "值` 字段";
            String columns = " (" + q(key) + " BIGINT PRIMARY KEY," + q(value) + " VARCHAR(100))";
            sql(f.admin, "CREATE TABLE " + table(from) + columns); sql(f.admin, "CREATE TABLE " + table(to) + columns);
            sql(f.admin, "INSERT INTO " + table(from) + " VALUES(1,'safe')");
            JdbcBatchPlan p = JdbcTestSupport.plan(f.admin, from, to, normal(), q(key) + "=1");
            ExecutionResult r = f.execute(p);
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString); assertEquals(1, count(f.admin, to));
            assertEquals("`a``b`", JdbcDialect.MYSQL8.quoteIdentifier("a`b"));
            assertEquals("\"a\"\"b\"", PG.quoteIdentifier("a\"b"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"id=1;DROP TABLE dst", "id=1 --x", "id=1/*x*/", "id IN (SELECT id FROM dst)",
            "LOWER(v)='x'", "id=1 UNION SELECT 1", "id=1 OR 1=1", "id=9223372036854775808", "v=1", "id=NULL", "id IN ()", "id=1#comment", "id=1 AND SLEEP(5)=0"})
    void maliciousOrUntypedPredicatesCannotReachJdbc(String input) throws Exception {
        try (Fixture f = basic(1)) {
            assertThrows(IllegalArgumentException.class, () -> JdbcPredicate.parse(input, snapshot(f.admin, "src").recordSchema()));
            assertEquals(0, f.targetRows()); assertEquals(0, f.sink.addBatches);
        }
    }

    @Test void sqlLookingTextIsOnlyAParameterAndNotAScript() throws Exception {
        try (Fixture f = basic(1)) {
            String literal = "x' OR 1=1 --";
            try (PreparedStatement s = f.admin.prepareStatement("UPDATE " + table("src") + " SET \"v\"=?")) { s.setString(1, literal); s.executeUpdate(); }
            JdbcBatchPlan p = f.plan(normal(), "v = 'x'' OR 1=1 --' AND id NOT IN (2,3) AND id NOT BETWEEN 5 AND 8");
            ExecutionResult r = f.execute(p);
            assertEquals(ExecutionResult.Status.SUCCEEDED, r.status(), r::toString); assertEquals(1, f.targetRows());
            assertTrue(f.source.preparedSql.stream().noneMatch(s -> s.contains(literal)));
        }
    }

    @Test void predicateDepthSizeAndImmutableInputBudgetsCannotBeBypassed() {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));
        assertThrows(IllegalArgumentException.class, () -> JdbcPredicate.parse("(".repeat(34) + "id=1" + ")".repeat(34), schema));
        assertThrows(IllegalArgumentException.class, () -> JdbcPredicate.parse(" ".repeat(16385), schema));
        assertThrows(IllegalArgumentException.class, () -> new JdbcBudgets(501, 100, 30, 100, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new JdbcBudgets(1, 100001, 30, 100, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new JdbcBudgets(1, 1, 601, 100, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new JdbcBudgets(1, 1, 30, 1048577, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new JdbcBudgets(1, 1, 30, 100, 8388609, 1));
    }
}
