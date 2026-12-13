package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.count;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.database;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.limits;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.open;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.snapshot;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.sql;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EXP-13B B1-B5: UPSERT SQL shape and DELETE_MARKED semantics against real H2 transactions. */
@Timeout(20)
class JdbcUpsertExecutorTest {
    private static final RecordSchema SOURCE = new RecordSchema(Arrays.asList(
            new FieldDefinition("id", ValueType.INT64, false),
            new FieldDefinition("amount", ValueType.DECIMAL, true, 18, 4),
            new FieldDefinition("deleted", ValueType.BOOLEAN, true)));
    private static final List<JdbcBatchPlan.Mapping> MAPPINGS = Arrays.asList(
            new JdbcBatchPlan.Mapping("id", "id"),
            new JdbcBatchPlan.Mapping("amount", "amount"));
    private static final JdbcBudgets BUDGETS = limits(3, 100, 65_536, 8 * 1024 * 1024);

    @Test
    void postgresUpsertSqlUsesTheConflictTargetAndExcludedValues() throws Exception {
        try (Connection admin = open(database())) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY,\"amount\" DECIMAL(18,4))");
            JdbcTable target = snapshot(admin, "dst");
            RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, target, MAPPINGS, BUDGETS, RecordJdbcPlan.WriteMode.UPSERT);
            String sql = RecordJdbcExecutor.writeSql(plan, outputs(target), "");
            assertTrue(sql.contains("ON CONFLICT (\"id\") DO UPDATE SET \"amount\"=EXCLUDED.\"amount\""), sql);

            RecordJdbcPlan keyOnly = new RecordJdbcPlan(SOURCE, target,
                    List.of(new JdbcBatchPlan.Mapping("id", "id")), BUDGETS, RecordJdbcPlan.WriteMode.UPSERT);
            String noUpdate = RecordJdbcExecutor.writeSql(keyOnly, List.of(target.columns().get(0)), "");
            assertTrue(noUpdate.endsWith("ON CONFLICT (\"id\") DO NOTHING"), noUpdate);
        }
    }

    @Test
    void mysqlUpsertSqlUsesValuesAndDuplicateKeyUpdate() throws Exception {
        try (Connection admin = mysql(database())) {
            sql(admin, "CREATE TABLE \"dst\" (\"id\" BIGINT PRIMARY KEY, \"amount\" DECIMAL(18,4))");
            JdbcTable target = snapshot(admin, "dst", JdbcDialect.MYSQL8);
            RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, target, MAPPINGS, BUDGETS, RecordJdbcPlan.WriteMode.UPSERT);
            String sql = RecordJdbcExecutor.writeSql(plan, outputs(target), "");
            assertTrue(sql.contains("ON DUPLICATE KEY UPDATE `amount`=VALUES(`amount`)"), sql);

            RecordJdbcPlan keyOnly = new RecordJdbcPlan(SOURCE, target,
                    List.of(new JdbcBatchPlan.Mapping("id", "id")), BUDGETS, RecordJdbcPlan.WriteMode.UPSERT);
            String noUpdate = RecordJdbcExecutor.writeSql(keyOnly, List.of(target.columns().get(0)), "");
            assertTrue(noUpdate.endsWith("ON DUPLICATE KEY UPDATE `id`=`id`"), noUpdate);
        }
    }

    @Test
    void mysqlUpsertUpdatesTheExistingRowWithoutGrowingTheTable() throws Exception {
        try (Connection admin = mysql(database())) {
            sql(admin, "CREATE TABLE \"dst\" (\"id\" BIGINT PRIMARY KEY, \"amount\" DECIMAL(18,4))");
            sql(admin, "INSERT INTO \"dst\" VALUES (1, 10.0000)");
            JdbcTestSupport.Probe sink = new JdbcTestSupport.Probe(
                    DriverManager.getConnection(admin.getMetaData().getURL()));
            sink.mysql();
            try (sink) {
                JdbcTable target = snapshot(admin, "dst", JdbcDialect.MYSQL8);
                RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, target, MAPPINGS, BUDGETS,
                        RecordJdbcPlan.WriteMode.UPSERT);
                JdbcTestSupport.Hooks hooks = new JdbcTestSupport.Hooks();
                ExecutionResult result = new RecordJdbcExecutor().execute(
                        new Rows(row(1, "20"), row(1, "30")), sink.connection, plan, hooks);
                assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
                assertEquals(FailureCode.NONE, result.code());
                assertEquals(2, result.committedRows());
                assertEquals(1, count(admin, "dst"), "an UPSERT must converge instead of duplicating the key");
                assertEquals(0, new BigDecimal("30.0000").compareTo(amount(admin, 1)));
                assertEquals(1, sink.commits);
                assertEquals(0, sink.rollbacks);
            }
        }
    }

    @Test
    void deleteMarkedTrueDeletesTheTargetRowAndFalseInsertsIt() throws Exception {
        try (Connection admin = open(database())) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY,\"amount\" DECIMAL(18,4))");
            sql(admin, "INSERT INTO " + table("dst") + " VALUES (1, 10.0000), (2, 20.0000)");
            JdbcTestSupport.Probe sink = new JdbcTestSupport.Probe(
                    DriverManager.getConnection(admin.getMetaData().getURL()));
            try (sink) {
                JdbcTable target = snapshot(admin, "dst");
                RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, target, MAPPINGS, BUDGETS,
                        RecordJdbcPlan.WriteMode.DELETE_MARKED);
                JdbcTestSupport.Hooks hooks = new JdbcTestSupport.Hooks();
                ExecutionResult result = new RecordJdbcExecutor().execute(
                        new Rows(row(1, "99", true), row(3, "30", false)), sink.connection, plan, hooks);
                assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                assertEquals(FailureCode.NONE, result.code());
                assertEquals(2, result.committedRows());
                assertEquals(2, count(admin, "dst"));
                assertEquals(List.of(2L, 3L), ids(admin));
                assertEquals(0, new BigDecimal("30.0000").compareTo(amount(admin, 3)));
            }
        }
    }

    @Test
    void duplicatePrimaryKeyInOneDeleteBatchIsRejectedBeforeAnyWrite() throws Exception {
        try (Connection admin = open(database())) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY,\"amount\" DECIMAL(18,4))");
            sql(admin, "INSERT INTO " + table("dst") + " VALUES (1, 10.0000)");
            JdbcTestSupport.Probe sink = new JdbcTestSupport.Probe(
                    DriverManager.getConnection(admin.getMetaData().getURL()));
            try (sink) {
                JdbcTable target = snapshot(admin, "dst");
                RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, target, MAPPINGS, BUDGETS,
                        RecordJdbcPlan.WriteMode.DELETE_MARKED);
                JdbcTestSupport.Hooks hooks = new JdbcTestSupport.Hooks();
                ExecutionResult result = new RecordJdbcExecutor().execute(
                        new Rows(row(1, "20", true), row(1, "30", false)), sink.connection, plan, hooks);
                assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
                assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
                assertEquals(FailureCode.UPSERT_DUPLICATE_KEY, result.code());
                assertEquals(1, count(admin, "dst"));
                assertEquals(0, new BigDecimal("10.0000").compareTo(amount(admin, 1)));
            }
        }
    }

    @Test
    void upsertAndDeleteMarkedRequireEveryTargetPrimaryKeyToBeMapped() throws Exception {
        try (Connection admin = open(database())) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY,\"amount\" DECIMAL(18,4))");
            JdbcTable target = snapshot(admin, "dst");
            List<JdbcBatchPlan.Mapping> partial = List.of(new JdbcBatchPlan.Mapping("amount", "amount"));
            assertThrows(IllegalArgumentException.class, () -> new RecordJdbcPlan(
                    SOURCE, target, partial, BUDGETS, RecordJdbcPlan.WriteMode.UPSERT));
            assertThrows(IllegalArgumentException.class, () -> new RecordJdbcPlan(
                    SOURCE, target, partial, BUDGETS, RecordJdbcPlan.WriteMode.DELETE_MARKED));
            new RecordJdbcPlan(SOURCE, target, partial, BUDGETS);
        }
    }

    private static List<JdbcColumn> outputs(JdbcTable target) {
        List<JdbcColumn> outputs = new ArrayList<>();
        for (JdbcColumn column : target.columns()) {
            if (column.name().equals("id") || column.name().equals("amount")) outputs.add(column);
        }
        return outputs;
    }

    private static Connection mysql(String database) throws Exception {
        return DriverManager.getConnection("jdbc:h2:mem:" + database
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;LOCK_TIMEOUT=1000");
    }

    private static TypedRecord row(long id, String amount) {
        return new TypedRecord(SOURCE, Arrays.asList(id, new BigDecimal(amount), null));
    }

    private static TypedRecord row(long id, String amount, boolean deleted) {
        return new TypedRecord(SOURCE, Arrays.asList(id, new BigDecimal(amount), deleted));
    }

    private static BigDecimal amount(Connection connection, long id) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT \"amount\" FROM " + table("dst") + " WHERE \"id\"=" + id)) {
            assertTrue(rows.next());
            return rows.getBigDecimal(1);
        }
    }

    private static List<Long> ids(Connection connection) throws Exception {
        List<Long> ids = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT \"id\" FROM " + table("dst") + " ORDER BY \"id\"")) {
            while (rows.next()) ids.add(rows.getLong(1));
        }
        return ids;
    }

    /** A frozen row stream that carries each row's delete flag before the consumer sees it. */
    private static final class Rows implements DeleteMarkedSource {
        private final List<TypedRecord> rows;
        private boolean flag;

        Rows(TypedRecord... rows) { this.rows = List.of(rows); }

        @Override public void read(RowConsumer consumer) throws Exception {
            for (TypedRecord row : rows) {
                flag = Boolean.TRUE.equals(row.get("deleted"));
                consumer.accept(row);
            }
        }

        @Override public void close() { }
        @Override public boolean markedForDelete() { return flag; }
    }
}
