package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real executor + real H2 transactions; advertised PostgreSQL/physical-identity shims are tests only. */
class RuntimeExecutionTest {
    @TempDir Path temporary;

    @Test void successfulExecutorResultNeedsEveryDurableAckAndClosesBothConnections() throws Exception {
        try (Database database = new Database()) {
            Run run = database.run(request -> "ACKNOWLEDGED");
            assertEquals(0, run.exit);
            assertEquals("SUCCEEDED", run.result().get("status").textValue());
            assertEquals("COMMITTED", run.result().get("targetState").textValue());
            assertEquals(2, database.count());
            assertEquals(1, database.target.commits);
            assertEquals(1, database.source.closes); assertEquals(1, database.target.closes);
            assertFalse(database.source.autoCommits.contains(true)); assertFalse(database.target.autoCommits.contains(true));
            assertEquals(0, run.errors.size());
            List<ObjectNode> frames = frames(run.output);
            for (int i = 0; i < frames.size(); i++) assertEquals(i + 1, frames.get(i).get("seq").longValue());
            assertEquals("RESULT", frames.get(frames.size() - 1).get("type").textValue());
        }
    }

    @Test void lostBeforeCommitAckNeverBecomesFailedOrAfterRollbackEvenIfLocalRollbackSucceeded() throws Exception {
        try (Database database = new Database()) {
            Run run = database.run(request -> request.get("type").textValue().equals("BEFORE_COMMIT") ? null : "ACKNOWLEDGED");
            assertEquals(2, run.exit);
            assertEquals("COMMIT_OUTCOME_UNKNOWN", run.result().get("status").textValue());
            assertEquals("UNKNOWN", run.result().get("targetState").textValue());
            assertEquals(0, database.target.commits); assertEquals(1, database.target.rollbacks);
            assertEquals(0, database.count());
            assertFalse(run.types().contains("AFTER_ROLLBACK"));
            assertTrue(run.types().contains("OUTCOME_UNKNOWN"));
            assertFalse(database.target.autoCommits.contains(true));
        }
    }

    @Test void onlyAnExplicitCommitRejectionAndDurableRollbackAckCanReportRolledBack() throws Exception {
        try (Database database = new Database()) {
            Run run = database.run(request -> request.get("type").textValue().equals("BEFORE_COMMIT") ? "REJECTED" : "ACKNOWLEDGED");
            assertEquals(1, run.exit);
            assertEquals("FAILED", run.result().get("status").textValue());
            assertEquals("ROLLED_BACK", run.result().get("targetState").textValue());
            assertEquals("COMMIT_REJECTED", run.result().get("code").textValue());
            assertEquals(0, database.count()); assertEquals(0, database.target.commits);
            assertTrue(run.types().contains("AFTER_ROLLBACK"));
        }
    }

    @Test void lostAfterCommitAckPreservesUnknownEvenThoughTheDatabaseCommitted() throws Exception {
        try (Database database = new Database()) {
            Run run = database.run(request -> request.get("type").textValue().equals("AFTER_COMMIT") ? null : "ACKNOWLEDGED");
            assertEquals(2, run.exit);
            assertEquals("COMMIT_OUTCOME_UNKNOWN", run.result().get("status").textValue());
            assertEquals("UNKNOWN", run.result().get("targetState").textValue());
            assertEquals(1, database.target.commits); assertEquals(2, database.count());
            assertFalse(run.types().contains("AFTER_ROLLBACK"));
        }
    }

    @Test void lostResultAckDoesNotRewriteTheRealCommittedResultOrReturnSuccess() throws Exception {
        try (Database database = new Database()) {
            Run run = database.run(request -> request.get("type").textValue().equals("RESULT") ? null : "ACKNOWLEDGED");
            assertEquals(2, run.exit);
            assertEquals("SUCCEEDED", run.result().get("status").textValue());
            assertEquals("COMMITTED", run.result().get("targetState").textValue());
            assertEquals(2, database.count());
            assertEquals("OUTCOME_UNKNOWN", run.types().get(run.types().size() - 1));
            assertEquals("WORKER_ACK_FAILED\n", run.errors.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
        }
    }

    @Test void failedIdentityPreflightIsNotStartedAndDoesNoTargetDml() throws Exception {
        try (Database database = new Database()) {
            database.target.physicalId = "other_physical_cluster";
            Run run = database.run(request -> "ACKNOWLEDGED");
            assertEquals(1, run.exit);
            assertEquals("NOT_STARTED", run.result().get("targetState").textValue());
            assertEquals("SCHEMA_DRIFT", run.result().get("code").textValue());
            assertEquals(0, database.target.commits); assertEquals(0, database.target.rollbacks);
            assertEquals(0, database.count());
            assertTrue(database.source.autoCommits.isEmpty()); assertTrue(database.target.autoCommits.isEmpty());
            assertEquals(1, database.source.closes); assertEquals(1, database.target.closes);
        }
    }

    @Test void fileDagCommitsBothInputsOnceAndLateSecondInputFailureRollsEverythingBack() throws Exception {
        for (boolean invalidTail : new boolean[]{false, true}) {
            Path first = FileRuntimeTestSupport.posixRoot(temporary), second = FileRuntimeTestSupport.posixRoot(temporary);
            String a = "[{\"id\":1},{\"id\":2}]";
            String b = "[{\"id\":3}]" + (invalidTail ? " trailing" : "");
            FileRuntimeTestSupport.writeAsset(first, a); FileRuntimeTestSupport.writeAsset(second, b);
            try (Database database = new Database()) {
                ObjectNode frame = FileDagTestSupport.idFrame(database.frame.deepCopy(), first.toString(), a, second.toString(), b);
                database.frame.removeAll(); database.frame.setAll(frame);
                Run run = database.runFile(request -> "ACKNOWLEDGED");
                assertEquals(invalidTail ? 1 : 0, run.exit);
                assertEquals(invalidTail ? "FAILED" : "SUCCEEDED", run.result().get("status").textValue());
                assertEquals(invalidTail ? "ROLLED_BACK" : "COMMITTED", run.result().get("targetState").textValue());
                assertEquals(invalidTail ? 0 : 3, database.count());
                assertEquals(invalidTail ? 0 : 1, database.target.commits);
                assertEquals(invalidTail ? 1 : 0, database.target.rollbacks);
                assertEquals(!invalidTail, run.types().contains("BEFORE_COMMIT"));
                assertEquals(List.of(2L), database.fileConnections);
                assertEquals(0, database.source.closes); assertEquals(1, database.target.closes);
                assertFalse(database.target.autoCommits.contains(true));
            }
        }
    }

    @Test void fileDagDoesNotRetryOrEraseAmbiguityWhenCommitOrResultAckIsLost() throws Exception {
        for (String lost : List.of("BEFORE_COMMIT", "AFTER_COMMIT", "RESULT")) {
            Path first = FileRuntimeTestSupport.posixRoot(temporary), second = FileRuntimeTestSupport.posixRoot(temporary);
            String a = "[{\"id\":1}]", b = "[{\"id\":2}]";
            FileRuntimeTestSupport.writeAsset(first, a); FileRuntimeTestSupport.writeAsset(second, b);
            try (Database database = new Database()) {
                ObjectNode frame = FileDagTestSupport.idFrame(database.frame.deepCopy(), first.toString(), a, second.toString(), b);
                database.frame.removeAll(); database.frame.setAll(frame);
                Run run = database.runFile(request -> request.get("type").textValue().equals(lost) ? null : "ACKNOWLEDGED");
                assertEquals(2, run.exit);
                assertEquals(lost.equals("BEFORE_COMMIT") ? 0 : 2, database.count());
                assertEquals(lost.equals("BEFORE_COMMIT") ? 0 : 1, database.target.commits);
                assertFalse(run.types().contains("AFTER_ROLLBACK")); assertTrue(run.types().contains("OUTCOME_UNKNOWN"));
                assertEquals(List.of(2L), database.fileConnections); assertFalse(database.target.autoCommits.contains(true));
            }
        }
    }

    @Test void fileExecutorUsesOnlySinkAndKeepsTheDurableResultHandshake() throws Exception {
        Path root = FileRuntimeTestSupport.posixRoot(temporary);
        String content = "[{\"id\":1},{\"id\":2}]";
        FileRuntimeTestSupport.writeAsset(root, content);
        try (Database database = new Database()) {
            database.file(root, content, "JSON_ARRAY");
            Run run = database.runFile(request -> "ACKNOWLEDGED");
            assertEquals(0, run.exit);
            assertEquals("SUCCEEDED", run.result().get("status").textValue());
            assertEquals("COMMITTED", run.result().get("targetState").textValue());
            assertEquals(2, database.count());
            assertEquals(List.of(2L), database.fileConnections);
            assertEquals(1, database.target.commits);
            assertEquals(0, database.source.closes);
            assertEquals(1, database.target.closes);
            assertTrue(database.source.autoCommits.isEmpty());
            assertFalse(database.target.autoCommits.contains(true));
            assertTrue(run.types().containsAll(List.of("MAY_WRITE", "BEFORE_COMMIT", "AFTER_COMMIT", "RESULT")));
            List<ObjectNode> emitted = frames(run.output);
            for (int i = 0; i < emitted.size(); i++) assertEquals(i + 1, emitted.get(i).get("seq").longValue());
            assertEquals(0, run.errors.size());
        }
    }

    @Test void fileHashMismatchAndInvalidJsonTailCannotEnterCommit() throws Exception {
        for (String failure : List.of("hash", "tail")) {
            Path root = FileRuntimeTestSupport.posixRoot(temporary);
            String content = failure.equals("tail") ? "[{\"id\":1},{\"id\":2}] trailing" : "[{\"id\":1},{\"id\":2}]";
            FileRuntimeTestSupport.writeAsset(root, content);
            try (Database database = new Database()) {
                database.file(root, content, "JSON_ARRAY");
                if (failure.equals("hash")) {
                    ((ObjectNode) database.frame.at("/snapshot/plan/source")).put("sha256", "0".repeat(64));
                    ((ObjectNode) database.frame.get("file")).put("sha256", "0".repeat(64));
                    rehash(database.frame);
                }
                Run run = database.runFile(request -> "ACKNOWLEDGED");
                assertEquals(1, run.exit);
                assertEquals("FAILED", run.result().get("status").textValue());
                assertEquals(failure.equals("hash") ? "READ_FAILED" : "INVALID_VALUE", run.result().get("code").textValue());
                assertEquals("ROLLED_BACK", run.result().get("targetState").textValue());
                assertEquals(0, database.count());
                assertEquals(0, database.target.commits);
                assertEquals(1, database.target.rollbacks);
                assertFalse(run.types().contains("BEFORE_COMMIT"));
                assertTrue(run.types().contains("AFTER_ROLLBACK"));
                assertEquals(List.of(2L), database.fileConnections);
                assertEquals(0, database.source.closes);
                assertEquals(1, database.target.closes);
                assertFalse(database.target.autoCommits.contains(true));
            }
        }
    }

    @Test void fileCommitAndResultAckLossRemainUnknownWithoutRetryOrUnlock() throws Exception {
        for (String lost : List.of("BEFORE_COMMIT", "AFTER_COMMIT", "RESULT")) {
            Path root = FileRuntimeTestSupport.posixRoot(temporary);
            String content = "[{\"id\":1},{\"id\":2}]";
            FileRuntimeTestSupport.writeAsset(root, content);
            try (Database database = new Database()) {
                database.file(root, content, "JSON_ARRAY");
                Run run = database.runFile(request -> request.get("type").textValue().equals(lost) ? null : "ACKNOWLEDGED");
                assertEquals(2, run.exit);
                assertEquals(lost.equals("BEFORE_COMMIT") ? 0 : 2, database.count());
                assertEquals(lost.equals("BEFORE_COMMIT") ? 0 : 1, database.target.commits);
                assertFalse(run.types().contains("AFTER_ROLLBACK"));
                assertTrue(run.types().contains("OUTCOME_UNKNOWN"));
                assertFalse(database.target.autoCommits.contains(true));
                assertEquals(List.of(2L), database.fileConnections);
                assertEquals(1, database.target.closes);
                if (lost.equals("RESULT")) {
                    assertEquals("SUCCEEDED", run.result().get("status").textValue());
                    assertEquals("COMMITTED", run.result().get("targetState").textValue());
                    assertEquals("WORKER_ACK_FAILED\n", run.errors.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
                } else {
                    assertEquals("COMMIT_OUTCOME_UNKNOWN", run.result().get("status").textValue());
                    assertEquals("UNKNOWN", run.result().get("targetState").textValue());
                }
            }
        }
    }

    @Test void fileCommitRejectionNeedsRollbackAckBeforeItIsSafe() throws Exception {
        for (boolean loseRollbackAck : new boolean[]{false, true}) {
            Path root = FileRuntimeTestSupport.posixRoot(temporary);
            String content = "[{\"id\":1}]";
            FileRuntimeTestSupport.writeAsset(root, content);
            try (Database database = new Database()) {
                database.file(root, content, "JSON_ARRAY");
                Run run = database.runFile(request -> switch (request.get("type").textValue()) {
                    case "BEFORE_COMMIT" -> "REJECTED";
                    case "AFTER_ROLLBACK" -> loseRollbackAck ? null : "ACKNOWLEDGED";
                    default -> "ACKNOWLEDGED";
                });
                assertEquals(loseRollbackAck ? 2 : 1, run.exit);
                assertEquals(loseRollbackAck ? "ROLLBACK_OUTCOME_UNKNOWN" : "FAILED", run.result().get("status").textValue());
                assertEquals(loseRollbackAck ? "UNKNOWN" : "ROLLED_BACK", run.result().get("targetState").textValue());
                assertEquals(0, database.target.commits);
                assertEquals(1, database.target.rollbacks);
                assertEquals(0, database.count());
                assertEquals(List.of(2L), database.fileConnections);
                assertFalse(database.target.autoCommits.contains(true));
            }
        }
    }

    @Test void fileOwnershipRejectionOpensNoConnectionAndPhysicalDriftOpensOnlySink() throws Exception {
        try (Database database = new Database()) {
            database.file(temporary.toAbsolutePath().normalize(), "[]", "JSON_ARRAY");
            Run run = database.runFile(request -> request.get("type").textValue().equals("MAY_WRITE") ? "REJECTED" : "ACKNOWLEDGED");
            assertEquals(1, run.exit);
            assertEquals("NOT_STARTED", run.result().get("targetState").textValue());
            assertTrue(database.fileConnections.isEmpty());
            assertEquals(0, database.target.commits);
            assertEquals(0, database.source.closes);
            assertEquals(0, database.target.closes);
        }
        try (Database database = new Database()) {
            database.file(temporary.toAbsolutePath().normalize(), "[]", "JSON_ARRAY");
            database.target.physicalId = "other_physical_cluster";
            Run run = database.runFile(request -> "ACKNOWLEDGED");
            assertEquals(1, run.exit);
            assertEquals("SCHEMA_DRIFT", run.result().get("code").textValue());
            assertEquals("NOT_STARTED", run.result().get("targetState").textValue());
            assertEquals(List.of(2L), database.fileConnections);
            assertTrue(database.target.autoCommits.isEmpty());
            assertEquals(0, database.target.commits);
            assertEquals(0, database.target.rollbacks);
            assertEquals(0, database.source.closes);
            assertEquals(1, database.target.closes);
        }
    }

    private static final class Run {
        final int exit;
        final ByteArrayOutputStream output;
        final ByteArrayOutputStream errors;
        Run(int exit, ByteArrayOutputStream output, ByteArrayOutputStream errors) { this.exit = exit; this.output = output; this.errors = errors; }
        ObjectNode result() { return frames(output).stream().filter(f -> f.get("type").textValue().equals("RESULT")).findFirst().orElseThrow(); }
        List<String> types() { return frames(output).stream().map(f -> f.get("type").textValue()).toList(); }
    }

    private static final class Database implements AutoCloseable {
        final Connection observer;
        final Probe source;
        final Probe target;
        final ObjectNode frame;
        final List<Long> fileConnections = new ArrayList<>();
        Database() throws Exception {
            String url = "jdbc:h2:mem:runtime_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
            observer = DriverManager.getConnection(url);
            try (Statement sql = observer.createStatement()) {
                sql.execute("CREATE TABLE \"PUBLIC\".\"INPUTROWS\" (\"id\" BIGINT PRIMARY KEY)");
                sql.execute("CREATE TABLE \"PUBLIC\".\"OUTPUTROWS\" (\"id\" BIGINT PRIMARY KEY)");
                sql.execute("INSERT INTO \"PUBLIC\".\"INPUTROWS\" VALUES (1),(2)");
            }
            source = new Probe(DriverManager.getConnection(url)); target = new Probe(DriverManager.getConnection(url));
            frame = start();
            ObjectNode definitionSource = (ObjectNode) frame.at("/snapshot/definition/nodes/0/config");
            definitionSource.put("schema", "PUBLIC").put("table", "INPUTROWS").put("whereCondition", "");
            ObjectNode definitionSink = (ObjectNode) frame.at("/snapshot/definition/nodes/2/config");
            definitionSink.put("schema", "PUBLIC").put("table", "OUTPUTROWS").put("batchSize", 1);
            ArrayNode mappings = (ArrayNode) frame.at("/snapshot/definition/nodes/1/config/mappings");
            mappings.removeAll(); mappings.addObject().put("source", "id").put("target", "id");
            ObjectNode plan = (ObjectNode) frame.at("/snapshot/plan");
            plan.set("source", freeze(observer, "INPUTROWS", true)); plan.set("sink", freeze(observer, "OUTPUTROWS", false));
            plan.set("mappings", mappings.deepCopy()); plan.set("budgets", definitionSink.deepCopy());
            ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0, plan.get("sink").get("tableIdentity"));
            ((ObjectNode) frame.at("/connections/0")).put("url", "jdbc:postgresql://not-opened/source");
            rehash(frame);
        }
        Run run(Function<ObjectNode, String> decision) {
            ByteArrayOutputStream output = new ByteArrayOutputStream(); ByteArrayOutputStream errors = new ByteArrayOutputStream();
            ParentPipe parent = new ParentPipe(frame, output, decision);
            int exit = EtlWorkerMain.run(parent, output, new PrintStream(errors, true, StandardCharsets.UTF_8),
                    credentials -> credentials.id == 1 ? source.connection : target.connection);
            return new Run(exit, output, errors);
        }
        void file(Path root, String content, String format) {
            ArrayNode fields = WorkerJson.JSON.createArrayNode();
            fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
            FileRuntimeTestSupport.fileFrame(frame, root.toString(), content, format, fields);
        }
        Run runFile(Function<ObjectNode, String> decision) {
            ByteArrayOutputStream output = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
            ParentPipe input = new ParentPipe(frame, output, decision);
            int exit = EtlWorkerMain.run(input, output, new PrintStream(errors), credentials -> {
                fileConnections.add(credentials.id);
                if (credentials.id != 2) throw new SQLException("UNEXPECTED_SOURCE_CONNECTION");
                return target.connection;
            });
            return new Run(exit, output, errors);
        }
        long count() throws SQLException {
            try (Statement sql = observer.createStatement(); ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM \"PUBLIC\".\"OUTPUTROWS\"")) {
                assertTrue(rows.next()); return rows.getLong(1);
            }
        }
        @Override public void close() throws Exception { source.raw.close(); target.raw.close(); observer.close(); }
    }

    private static ObjectNode freeze(Connection connection, String table, boolean source) throws Exception {
        ObjectNode frozen = frozen(false, source ? "read" : "write", source ? 1 : 2, connection.getCatalog(), "PUBLIC", table, PG_ID);
        DatabaseMetaData metadata = connection.getMetaData();
        frozen.put("driverName", metadata.getDriverName()).put("driverVersion", metadata.getDriverVersion());
        try (ResultSet rows = metadata.getColumns(connection.getCatalog(), "PUBLIC", table, null)) {
            while (rows.next()) column((ArrayNode) frozen.get("columns"), rows.getString("COLUMN_NAME"), rows.getInt("DATA_TYPE"),
                    rows.getString("TYPE_NAME"), rows.getInt("COLUMN_SIZE"), rows.getInt("DECIMAL_DIGITS"),
                    rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable, "INT64");
        }
        frozen.withArray("primaryKeys").add("id");
        if (source) frozen.put("whereCondition", "");
        return frozen;
    }

    private static final class Probe implements InvocationHandler {
        final Connection raw;
        final Connection connection;
        final List<Boolean> autoCommits = new ArrayList<>();
        String physicalId = PG_ID;
        int commits, rollbacks, closes, timeout;
        boolean readOnly;
        Probe(Connection raw) { this.raw = raw; connection = proxy(Connection.class, this); }
        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getMetaData": {
                    DatabaseMetaData metadata = raw.getMetaData();
                    return proxy(DatabaseMetaData.class, (p, m, a) -> switch (m.getName()) {
                        case "getDatabaseProductName" -> "PostgreSQL";
                        case "getDatabaseMajorVersion" -> 16;
                        default -> call(metadata, m, a);
                    });
                }
                case "unwrap": {
                    Class<?> api = (Class<?>) args[0];
                    if (api.getName().equals("org.postgresql.PGConnection")) {
                        return Proxy.newProxyInstance(RuntimeExecutionTest.class.getClassLoader(), new Class<?>[]{api}, (p, m, a) -> {
                            if (m.getName().equals("getPreferQueryMode")) {
                                return Class.forName("org.postgresql.jdbc.PreferQueryMode").getField("EXTENDED").get(null);
                            }
                            throw new SQLException("UNEXPECTED_PG_TEST_API");
                        });
                    }
                    break;
                }
                case "setReadOnly": readOnly = (Boolean) args[0]; return null;
                case "isReadOnly": return readOnly;
                case "setNetworkTimeout": timeout = (Integer) args[1]; return null;
                case "getNetworkTimeout": return timeout;
                case "setAutoCommit": autoCommits.add((Boolean) args[0]); break;
                case "commit": commits++; break;
                case "rollback": rollbacks++; break;
                case "close": closes++; break;
                case "createStatement": {
                    Statement statement = (Statement) call(raw, method, args);
                    return proxy(Statement.class, (p, m, a) -> {
                        if (m.getName().equals("executeQuery") && a != null && a.length == 1
                                && a[0].equals("SELECT system_identifier::text FROM pg_control_system()")) {
                            return statement.executeQuery("SELECT '" + physicalId + "'");
                        }
                        return call(statement, m, a);
                    });
                }
                default: break;
            }
            return call(raw, method, args);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(RuntimeExecutionTest.class.getClassLoader(), new Class<?>[]{type}, handler);
    }
    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); } catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
}
