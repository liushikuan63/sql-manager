package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EXP-11D section 2: serial multi-sink commits against real H2 transactions. Only the advertised
 * PostgreSQL identity is shimmed; storage, autocommit, rollback and commit are the real H2 ones.
 */
class MultiSinkExecutorTest {
    private static final String SERVER = "1234567890123456789";

    @Test
    void bothSinksCommitIndependentlyAndEachTableHoldsItsOwnRows() throws Exception {
        Harness harness = new Harness(2);
        try {
            MultiSinkExecutor.Outcome outcome = harness.run(null, null);
            assertEquals(ExecutionResult.Status.SUCCEEDED, outcome.primary.status());
            assertEquals(ExecutionResult.TargetState.COMMITTED, outcome.primary.targetState());
            assertEquals(List.of("SUCCEEDED", "SUCCEEDED"), values(outcome.sinks, "status"));
            assertEquals(List.of("NONE", "NONE"), values(outcome.sinks, "code"), "sink codes");
            assertEquals(ExecutionResult.TargetState.COMMITTED, outcome.primary.targetState());
            assertEquals(4L, outcome.primary.readRows());
            assertEquals(4L, outcome.primary.batchedRows());
            assertEquals(2, outcome.sinks.size());
            assertEquals(List.of("NONE", "NONE"), values(outcome.sinks, "code"));
            assertEquals(2L, harness.count("OUTA"));
            assertEquals(2L, harness.count("OUTB"));
            assertEquals(List.of("write_a", "write_b"), harness.selected);
            assertEquals(2, harness.commits, "Each sink commits exactly once");
        } finally {
            harness.close();
        }
    }

    @Test
    void aLaterSinkFailureKeepsTheCommittedPrefixAndSettlesAsPartialCommit() throws Exception {
        Harness harness = new Harness(3);
        try {
            MultiSinkExecutor.Outcome outcome = harness.run("write_b", null);
            assertEquals(ExecutionResult.Status.FAILED, outcome.primary.status());
            assertEquals(ExecutionResult.TargetState.PARTIALLY_COMMITTED, outcome.primary.targetState());
            assertEquals(List.of("SUCCEEDED", "FAILED", "NOT_STARTED"), values(outcome.sinks, "status"), "sink statuses");
            assertEquals(ExecutionResult.TargetState.PARTIALLY_COMMITTED, outcome.primary.targetState());
            assertEquals(FailureCode.READ_FAILED, outcome.primary.code());
            assertEquals(List.of("SUCCEEDED", "FAILED", "NOT_STARTED"), values(outcome.sinks, "status"));
            assertEquals(List.of("COMMITTED", "ROLLED_BACK", "NOT_STARTED"), values(outcome.sinks, "targetState"));
            assertEquals(List.of("NONE", "READ_FAILED", "NONE"), values(outcome.sinks, "code"));
            assertEquals(0L, outcome.sinks.get(2).get("readRows").longValue());
            assertEquals(0L, outcome.sinks.get(2).get("batchedRows").longValue());
            assertEquals(0L, outcome.sinks.get(2).get("elapsedMillis").longValue());
            // Only the first sink is durable; the failed and the never-started sinks wrote nothing.
            assertEquals(2L, harness.count("OUTA"));
            assertEquals(0L, harness.count("OUTB"));
            assertEquals(0L, harness.count("OUTC"));
            assertEquals(1, harness.commits);
            assertEquals(1, harness.rollbacks);
            assertEquals(List.of("write_a", "write_b"), harness.selected, "A sink after the failure never starts");
        } finally {
            harness.close();
        }
    }

    @Test
    void anUnknownSecondCommitNeverDowngradesToPartialCommit() throws Exception {
        Harness harness = new Harness(2);
        try {
            MultiSinkExecutor.Outcome outcome = harness.run(null, "write_b");
            assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, outcome.primary.status());
            assertEquals(ExecutionResult.TargetState.UNKNOWN, outcome.primary.targetState());
            assertEquals(List.of("SUCCEEDED", "COMMIT_OUTCOME_UNKNOWN"), values(outcome.sinks, "status"));
            assertEquals(List.of("COMMITTED", "UNKNOWN"), values(outcome.sinks, "targetState"));
            assertEquals(2L, harness.count("OUTA"), "The first sink is already durable");
            assertEquals(0L, harness.count("OUTB"));
        } finally {
            harness.close();
        }
    }

    private static List<String> values(ArrayNode sinks, String field) {        List<String> values = new ArrayList<>();
        for (var sink : sinks) values.add(sink.get(field).textValue());
        return values;
    }

    /** One H2 database, real target tables and a per-sink connection through the identity shim. */
    private static String suffix(int index) { return String.valueOf((char) ('a' + index)); }

    private static final class Harness implements AutoCloseable {
        final Connection observer;
        final String database;
        final FileDagSnapshotPlan plan;
        final List<String> selected = new ArrayList<>();
        String readFailure;
        String commitFailure;
        int commits;
        int networkTimeout = 10_000;
        int rollbacks;

        Harness(int sinks) throws Exception {
            database = "multi_" + UUID.randomUUID().toString().replace("-", "");
            observer = DriverManager.getConnection(url());
            try (Statement sql = observer.createStatement()) {
                for (int index = 0; index < sinks; index++) {
                    sql.execute("CREATE TABLE \"PUBLIC\".\"" + table(index) + "\" (\"id\" BIGINT PRIMARY KEY)");
                }
            }
            ObjectNode snapshot = MultiSinkDagTest.snapshot(sinks);
            ObjectNode definition = (ObjectNode) snapshot.at("/definition");
            for (int index = 0; index < sinks; index++) {
                String suffix = suffix(index);
                ((ObjectNode) definition.at("/nodes/" + (2 + index) + "/config")).put("table", table(index));
                ObjectNode frozen = freeze(table(index), "write_" + suffix, (char) ('d' + index));
                ObjectNode declared = (ObjectNode) snapshot.at("/plan/sinks/" + index);
                for (var fields = frozen.fields(); fields.hasNext(); ) { var field = fields.next(); declared.set(field.getKey(), field.getValue().deepCopy()); }
            }
            ArrayNode declaredTargets = (ArrayNode) snapshot.get("targetKeys");
            declaredTargets.removeAll();
            for (int index = 0; index < sinks; index++) {
                declaredTargets.add(snapshot.at("/plan/sinks/" + index).get("tableIdentity").textValue());
            }
            plan = FileDagSnapshotPlan.parse(snapshot);
        }

        MultiSinkExecutor.Outcome run(String readFailure, String commitFailure) throws Exception {
            this.readFailure = readFailure;
            this.commitFailure = commitFailure;
            ExecutionHooks hooks = new ExecutionHooks() {
                public void checkMayWrite() { }
                public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
                public void afterCommit() { }
                public void afterRollback() { }
                public void outcomeUnknown() { }
            };
            MultiSinkExecutor.SinkSelection selection = new MultiSinkExecutor.SinkSelection() {
                public void selectSink(String sinkNodeId) { selected.add(sinkNodeId); }
                public void clearSink() { }
            };
            return new MultiSinkExecutor().execute(plan,
                    sink -> readFailure != null && sink.nodeId.equals(readFailure) ? failingSource() : rows(sink),
                    connectionId -> shim(DriverManager.getConnection(url())),
                    hooks, selection, System.nanoTime(), null);
        }

        private RecordSource rows(FileDagSnapshotPlan.Sink sink) {
            var schema = sink.records.sourceSchema();
            List<TypedRecord> records = List.of(new TypedRecord(schema, List.of(1L)), new TypedRecord(schema, List.of(2L)));
            return new RecordSource() {
                public void read(RowConsumer consumer) throws Exception {
                    for (TypedRecord record : records) consumer.accept(record);
                }
                public void close() { }
            };
        }

        private RecordSource failingSource() {
            return new RecordSource() {
                public void read(RowConsumer consumer) throws Exception {
                    throw new java.io.IOException("READ_FAILED");
                }
                public void close() { }
            };
        }

        long count(String table) throws SQLException {
            try (Statement sql = observer.createStatement();
                 ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM \"PUBLIC\".\"" + table + "\"")) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }

        private ObjectNode freeze(String table, String nodeId, char identity) throws SQLException {
            DatabaseMetaData metadata = observer.getMetaData();
            String server = WorkerJson.hash("POSTGRESQL\u0000" + SERVER);
            ObjectNode frozen = WorkerJson.JSON.createObjectNode().put("nodeId", nodeId).put("connectionId", 2)
                    .put("configurationHash", MultiSinkDagTest.repeat('c')).put("dialect", "POSTGRESQL")
                    .put("catalog", observer.getCatalog()).put("schema", "PUBLIC").put("table", table)
                    .put("serverIdentity", server)
                    .put("tableIdentity", WorkerJson.hash("jdbc-target-v1\u0000" + server + "\u0000"
                            + observer.getCatalog() + "\u0000PUBLIC\u0000" + table))
                    .put("driverName", metadata.getDriverName()).put("driverVersion", metadata.getDriverVersion())
                    .put("serverMajorVersion", 16);
            ArrayNode columns = frozen.putArray("columns");
            try (ResultSet rows = metadata.getColumns(observer.getCatalog(), "PUBLIC", table, null)) {
                while (rows.next()) {
                    columns.addObject().put("name", rows.getString("COLUMN_NAME"))
                            .put("sqlType", rows.getInt("DATA_TYPE")).put("typeName", rows.getString("TYPE_NAME"))
                            .put("precision", rows.getInt("COLUMN_SIZE")).put("scale", rows.getInt("DECIMAL_DIGITS"))
                            .put("nullable", rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable)
                            .put("autoIncrement", false).put("generated", false).put("defaultPresent", false)
                            .put("unsigned", false).put("type", "INT64");
                }
            }
            frozen.putArray("primaryKeys").add("id");
            ArrayNode outputFields = frozen.putArray("outputFields");
            outputFields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
            frozen.putArray("mappings").addObject().put("source", "id").put("target", "id");
            return frozen;
        }

        private Connection shim(Connection raw) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getMetaData": return metadata(raw);
                            case "createStatement": return statement((Statement) call(raw, method, args));
                            case "setNetworkTimeout": networkTimeout = (Integer) args[1]; return null;
                            case "getNetworkTimeout": return networkTimeout;
                            case "setReadOnly": return null;
                            case "isReadOnly": return false;
                            case "commit":
                                commits++;
                                if (commitFailure != null && selected.size() > 0
                                        && selected.get(selected.size() - 1).equals(commitFailure)) {
                                    throw new SQLException("secret commit failure");
                                }
                                return call(raw, method, args);
                            case "rollback":
                                rollbacks++;
                                return call(raw, method, args);
                            default: return call(raw, method, args);
                        }
                    });
        }

        private DatabaseMetaData metadata(Connection raw) throws SQLException {
            DatabaseMetaData metadata = raw.getMetaData();
            return (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{DatabaseMetaData.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getDatabaseProductName": return "PostgreSQL";
                            case "getDatabaseMajorVersion": return 16;
                            case "supportsTransactions": return true;
                            default: return call(metadata, method, args);
                        }
                    });
        }

        private Statement statement(Statement delegate) {
            return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        if ("executeQuery".equals(method.getName()) && args != null && args.length == 1
                                && String.valueOf(args[0]).contains("pg_control_system")) {
                            return controlRow();
                        }
                        return call(delegate, method, args);
                    });
        }

        private ResultSet controlRow() {
            boolean[] consumed = {false};
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                if (consumed[0]) return false;
                                consumed[0] = true;
                                return true;
                            case "getString": return SERVER;
                            case "getInt": return 0;
                            case "wasNull": return false;
                            case "getWarnings": return null;
                            case "close": return null;
                            default: return null;
                        }
                    });
        }

        private static Object call(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException wrapped) {
                throw wrapped.getCause();
            }
        }

        private String url() {
            return "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=1000";
        }

        private static String table(int index) {
            return "OUT" + suffix(index).toUpperCase();
        }

        @Override public void close() throws Exception { observer.close(); }
    }
}
