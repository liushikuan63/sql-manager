package com.sqlmanager.etl.connector.jdbc;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** H2 executes the locks, reads and writes; only expose pgjdbc's two different metadata views. */
class JdbcIdentityMetadataTest {
    @ParameterizedTest
    @CsvSource({"BIGINT,int8,bigserial,19", "INTEGER,int4,serial,10", "SMALLINT,int2,smallserial,5"})
    void postgresIdentityIsVerifiedBeforeWritingTheExplicitId(String sqlType, String base, String alias,
                                                              int precision) throws Exception {
        String db = database();
        try (Connection admin = open(db); Probe sink = new Probe(open(db))) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" " + sqlType + " GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
            sql(admin, "CREATE TABLE " + table("src") + " (\"id\" " + sqlType + " PRIMARY KEY)");
            sql(admin, "INSERT INTO " + table("src") + " VALUES (73)");
            Connection target = pgView(sink, base, alias, precision);
            JdbcTable frozen = snapshot(target, "dst");
            assertTrue(frozen.columns().getFirst().identity());
            assertEquals(base, frozen.columns().getFirst().databaseTypeName());
            try (Probe input = new Probe(open(db))) {
                Hooks hooks = new Hooks();
                JdbcTable src = snapshot(admin, "src");
                JdbcRecordSource rows = new JdbcRecordSource(input.connection, src, JdbcPredicate.parse("", src.recordSchema()),
                        JdbcBudgets.defaults(), hooks);
                RecordJdbcPlan plan = new RecordJdbcPlan(src.recordSchema(), frozen,
                        List.of(new JdbcBatchPlan.Mapping("id", "id")), JdbcBudgets.defaults());
                ExecutionResult result = new RecordJdbcExecutor().execute(rows, target, plan, hooks);
                assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                assertEquals(1, result.committedRows());
                assertEquals(1, sink.commits);
                assertTrue(sink.preparedSql.stream().anyMatch(s -> s.contains("OVERRIDING SYSTEM VALUE")));
                assertId(admin, "dst");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothSourceProbesAndStreamingReadsUseTheSourceDialect(boolean batch) throws Exception {
        String db = database();
        try (Connection admin = open(db); Probe input = new Probe(open(db)); Probe sink = new Probe(open(db))) {
            sql(admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
            sql(admin, "INSERT INTO " + table("src") + " OVERRIDING SYSTEM VALUE VALUES (73)");
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY)");
            Connection from = pgView(input, "int8", "bigserial", 19);
            JdbcTable src = snapshot(from, "src");
            sink.mysql();
            JdbcTable dst = snapshot(admin, "dst", JdbcDialect.MYSQL8);
            JdbcPredicate predicate = JdbcPredicate.parse("", src.recordSchema());
            JdbcBudgets budgets = JdbcBudgets.defaults();
            Hooks hooks = new Hooks();
            List<JdbcBatchPlan.Mapping> mapping = List.of(new JdbcBatchPlan.Mapping("id", "id"));
            ExecutionResult result = batch
                    ? new JdbcBatchExecutor().execute(from, sink.connection, new JdbcBatchPlan(src, dst, mapping, predicate, budgets), hooks)
                    : new RecordJdbcExecutor().execute(new JdbcRecordSource(from, src, predicate, budgets, hooks), sink.connection,
                            new RecordJdbcPlan(src.recordSchema(), dst, mapping, budgets), hooks);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(1, sink.commits);
            assertId(admin, "dst");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void physicalGetColumnsMustStillMatchEvenWhenTheResultAliasIsValid(boolean drift) throws Exception {
        String db = database();
        try (Connection admin = open(db); Probe input = new Probe(open(db)); Probe sink = new Probe(open(db))) {
            sql(admin, "CREATE TABLE " + table("src") + " (\"id\" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
            sql(admin, "INSERT INTO " + table("src") + " OVERRIDING SYSTEM VALUE VALUES (73)");
            JdbcTable dst = snapshot(pgView(sink, "int8", "bigserial", 19), "dst");
            Connection target = pgView(sink, drift ? "bigserial" : "int8", "bigserial", 19);
            JdbcTable src = snapshot(admin, "src");
            JdbcBatchPlan plan = new JdbcBatchPlan(src, dst, List.of(new JdbcBatchPlan.Mapping("id", "id")),
                    JdbcPredicate.parse("", src.recordSchema()), JdbcBudgets.defaults());
            ExecutionResult result = new JdbcBatchExecutor().execute(input.connection, target, plan, new Hooks());
            if (drift) {
                assertEquals(FailureCode.SCHEMA_DRIFT, result.code());
                assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
                assertEquals(0, sink.commits); assertEquals(0, sink.addBatches);
                assertEquals(0, count(admin, "dst"));
            } else {
                assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                assertEquals(1, sink.commits);
                assertId(admin, "dst");
            }
        }
    }

    @Test void queryAndNonPgResultsNeverAcceptTableAliases() {
        JdbcColumn frozen = column("int8", Types.BIGINT, 19, 0, true);
        ResultSetMetaData alias = metadata(column("bigserial", Types.BIGINT, 19, 0, true));
        assertEquals(FailureCode.SCHEMA_DRIFT,
                assertThrows(JdbcProblem.class, () -> JdbcMetadata.result(alias, List.of(frozen))).code);
        for (JdbcDialect dialect : JdbcDialect.values()) {
            if (dialect == PG) continue;
            assertEquals(FailureCode.SCHEMA_DRIFT,
                    assertThrows(JdbcProblem.class, () -> JdbcMetadata.result(alias, List.of(frozen), dialect)).code);
        }
    }

    @Test void pgAliasesDoNotHideDriftOrMalformedFrozenMetadata() {
        JdbcColumn frozen = column("int8", Types.BIGINT, 19, 0, true);
        JdbcColumn alias = column("bigserial", Types.BIGINT, 19, 0, true);
        drift(column("int8", Types.BIGINT, 19, 0, false), alias);
        drift(frozen, column("bigserial", Types.BIGINT, 19, 0, false));
        drift(frozen, column("bigserial", Types.INTEGER, 19, 0, true));
        drift(frozen, column("bigserial", Types.BIGINT, 18, 0, true));
        drift(frozen, column("bigserial", Types.BIGINT, 19, 1, true));
        drift(frozen, new JdbcColumn("id", true, null, Types.BIGINT, "bigserial", 19, 0, true));
        drift(frozen, column("serial", Types.BIGINT, 19, 0, true));
        drift(column("int4", Types.BIGINT, 19, 0, true), alias);
        drift(alias, frozen);
        drift(column("int8", Types.INTEGER, 19, 0, true), column("bigserial", Types.INTEGER, 19, 0, true));
        drift(column("int8", Types.BIGINT, 18, 0, true), column("bigserial", Types.BIGINT, 18, 0, true));
        drift(column("int8", Types.BIGINT, 19, 1, true), column("bigserial", Types.BIGINT, 19, 1, true));
    }

    private static JdbcColumn column(String name, int jdbc, int precision, int scale, boolean identity) {
        return new JdbcColumn("id", false, null, jdbc, name, precision, scale, identity);
    }

    private static void drift(JdbcColumn frozen, JdbcColumn observed) {
        assertEquals(FailureCode.SCHEMA_DRIFT, assertThrows(JdbcProblem.class,
                () -> JdbcMetadata.result(metadata(observed), List.of(frozen), PG)).code);
    }

    private static ResultSetMetaData metadata(JdbcColumn column) {
        return proxy(ResultSetMetaData.class, (p, m, a) -> switch (m.getName()) {
            case "getColumnCount" -> 1;
            case "getColumnLabel" -> column.name();
            case "getColumnType" -> column.jdbcType();
            case "getColumnTypeName" -> column.databaseTypeName();
            case "getPrecision" -> column.precision();
            case "getScale" -> column.scale();
            case "isAutoIncrement" -> column.identity();
            case "isNullable" -> column.nullable() ? ResultSetMetaData.columnNullable : ResultSetMetaData.columnNoNulls;
            default -> throw new AssertionError(m.getName());
        });
    }

    private static void assertId(Connection admin, String name) throws Exception {
        try (Statement s = admin.createStatement(); ResultSet rows = s.executeQuery("SELECT \"id\" FROM " + table(name))) {
            assertTrue(rows.next()); assertEquals(73L, rows.getLong(1)); assertFalse(rows.next());
        }
    }

    private static Connection pgView(Probe probe, String base, String alias, int precision) {
        probe.rowWrapper = rows -> proxy(ResultSet.class, (p, method, args) -> {
            if (!method.getName().equals("getMetaData")) return call(rows, method, args);
            ResultSetMetaData actual = rows.getMetaData();
            return proxy(ResultSetMetaData.class, (mp, m, a) -> switch (m.getName()) {
                case "getColumnTypeName" -> alias;
                case "getPrecision" -> precision;
                default -> call(actual, m, a);
            });
        });
        return proxy(Connection.class, (p, method, args) -> {
            if (!method.getName().equals("getMetaData")) return call(probe.connection, method, args);
            DatabaseMetaData actual = probe.connection.getMetaData();
            return proxy(DatabaseMetaData.class, (mp, m, a) -> {
                if (!m.getName().equals("getColumns")) return call(actual, m, a);
                ResultSet columns = (ResultSet) call(actual, m, a);
                return proxy(ResultSet.class, (rp, rm, ra) -> {
                    if (rm.getName().equals("getString") && "TYPE_NAME".equals(ra[0])) return base;
                    if (rm.getName().equals("getInt") && "COLUMN_SIZE".equals(ra[0])) return precision;
                    return call(columns, rm, ra);
                });
            });
        });
    }
}
