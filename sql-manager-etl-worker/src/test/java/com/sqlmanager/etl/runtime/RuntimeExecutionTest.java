package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

    private static final String INPUT = "[{\"id\":1},{\"id\":-1}]";
    private static final String ENVELOPE = "{\"schemaVersion\":1,\"nodeId\":\"map\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"id\":-1}}\n";

    private ObjectNode jdbcReject(Database database, boolean threshold) throws Exception {
        return jdbcReject(database, threshold, temporary.resolve("input"), temporary.resolve("output"));
    }

    private ObjectNode jdbcReject(Database database, boolean threshold, Path input, Path output) throws Exception {
        database.file(input, INPUT, "JSON_ARRAY");
        ObjectNode frame = database.frame.put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "file-jdbc-quality-reject-v1");
        ((ObjectNode) snapshot.get("definition")).put("protocolVersion", 2);
        ObjectNode config = ((ObjectNode) snapshot.at("/definition/nodes/1")).put("kind", "ASSERT").putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", "id").put("value", 1);
        ObjectNode quality = config.putObject("quality").put("action", "REJECT");
        if (threshold) quality.put("maxFailures", 0);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ArrayNode fields = (ArrayNode) plan.at("/source/fields");
        ObjectNode step = plan.putArray("steps").addObject().put("nodeId", "map").put("kind", "ASSERT");
        step.set("config", config.deepCopy());
        step.set("inputFields", fields.deepCopy()); step.set("outputFields", fields.deepCopy());
        plan.set("outputFields", fields.deepCopy());
        String root = output.toString(), storage = WorkerJson.hash(root);
        ObjectNode reject = plan.putObject("reject").put("schemaVersion", 1).put("role", "REJECT")
                .put("format", "NDJSON_ENVELOPE_V1").put("nodeId", "map").put("ruleIndex", 0).put("fieldIndex", 0)
                .put("budgetPolicy", "server-reject-budget-v1").put("storageIdentity", storage)
                .put("recordSchemaHash", WorkerJson.snapshotHash(fields));
        reject.set("recordFields", fields.deepCopy());
        var budget = new RejectArtifactPlan.Budget(10, 65536, 4096, 8192);
        reject.putObject("budget").put("maxRows", 10).put("maxBytes", 65536)
                .put("maxFieldBytes", 4096).put("maxEnvelopeBytes", 8192);
        snapshot.withArray("targetKeys").add(WorkerJson.hash("file-output-root-v1\n" + storage));
        String hash = rehash(frame).path("snapshotHash").asText();
        String primary = WorkerJson.hash("file-artifact-v1\n" + RUN + "\n7\n" + hash + "\nwrite");
        var artifact = RejectArtifactPlan.create(RUN, 7, hash, primary, storage, "map", 0, 0, fields, budget);
        frame.putObject("rejectOutput").put("root", root).put("storageIdentity", storage).put("artifactId", artifact.artifactId());
        return frame;
    }

    @Test void jdbcRejectAcceptsOmittedInsertInDefinitionButRequiresFrozenModeAndBothKeys() throws Exception {
        try (Database database = new Database()) {
            ObjectNode snapshot = (ObjectNode) jdbcReject(database, false).get("snapshot");
            ObjectNode definition = (ObjectNode) snapshot.at("/definition/nodes/2/config");
            definition.remove("writeMode");
            assertEquals("INSERT", RejectFileOutputSnapshotPlan.parse(snapshot).jdbc().records().writeMode().name());
            for (String mutation : List.of("plan-missing", "mode", "foreign-key", "one-key", "aliased-storage")) {
                ObjectNode bad = snapshot.deepCopy();
                switch (mutation) {
                    case "plan-missing" -> ((ObjectNode) bad.at("/plan/budgets")).remove("writeMode");
                    case "mode" -> {
                        ((ObjectNode) bad.at("/plan/budgets")).put("writeMode", "UPSERT");
                        ((ObjectNode) bad.at("/definition/nodes/2/config")).put("writeMode", "UPSERT");
                    }
                    case "foreign-key" -> bad.withArray("targetKeys").set(0, snapshot.at("/targetKeys/1"));
                    case "one-key" -> bad.withArray("targetKeys").remove(1);
                    case "aliased-storage" -> {
                        String source = snapshot.at("/plan/source/storageIdentity").textValue();
                        ((ObjectNode) bad.at("/plan/reject")).put("storageIdentity", source);
                        bad.withArray("targetKeys").remove(1);
                        bad.withArray("targetKeys").add(WorkerJson.hash("file-output-root-v1\n" + source));
                    }
                }
                assertThrows(java.io.IOException.class, () -> RejectFileOutputSnapshotPlan.parse(bad), mutation);
            }
        }
    }

    @Test void jdbcRejectAdmitsOneSealedTargetOnlyAndChecksPhysicalIdentityBeforeIo() throws Exception {
        try (Database database = new Database()) {
            ObjectNode frame = jdbcReject(database, false);
            var keys = WorkerStart.newHandshakeKeyPair();
            ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic(), true, true));
            WorkerStart start = WorkerStart.parseSealed(sealed, keys.getPrivate(), true, true);
            assertEquals(java.util.Set.of(2L), start.connections.keySet());
            assertNull(start.filePlan); assertNull(start.fileOutputPlan);
            assertEquals(frame.at("/rejectOutput/artifactId").textValue(), start.rejectArtifactPlan.artifactId());
            for (String mutation : List.of("extra", "missing", "other", "wrong-root", "primary", "downgrade")) {
                ObjectNode bad = frame.deepCopy();
                switch (mutation) {
                    case "extra" -> bad.withArray("connections").add(frame.at("/connections/0"));
                    case "missing" -> bad.putArray("connections");
                    case "other" -> ((ObjectNode) bad.at("/connections/0")).put("id", 3);
                    case "wrong-root" -> ((ObjectNode) bad.get("rejectOutput")).put("root", temporary.toString());
                    case "primary" -> bad.set("output", frame.get("rejectOutput"));
                    case "downgrade" -> bad.remove("rejectArtifactVersion");
                }
                var invalid = sealForWorker(bad, WorkerStart.hello(keys.getPublic(), true, true));
                assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(invalid, keys.getPrivate(), true, true), mutation);
            }
            database.target.physicalId = "different";
            var out = new ByteArrayOutputStream();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, out, request -> "ACKNOWLEDGED"), out, System.err,
                    credentials -> database.target.connection, true, true);
            assertEquals(1, exit);
            var result = frames(out).getLast();
            assertEquals("SCHEMA_DRIFT", result.path("code").asText());
            assertEquals("NOT_STARTED", result.path("targetState").asText());
            assertEquals("NOT_PUBLISHED", result.at("/rejectArtifact/status").asText());
            assertEquals(1, database.target.closes);
            assertEquals(0, database.count());
        }
    }

    @Test void jdbcRejectNativeWorkerPublishesExactEnvelopeAndCommitsOnlyAcceptedRows() throws Exception {
        Path input = FileRuntimeTestSupport.posixRoot(temporary), output = FileRuntimeTestSupport.posixRoot(temporary);
        FileRuntimeTestSupport.writeAsset(input, INPUT);
        try (Database database = new Database()) {
            ObjectNode frame = jdbcReject(database, false, input, output);
            var wire = new ByteArrayOutputStream();
            var errors = new ByteArrayOutputStream();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, wire, request -> "ACKNOWLEDGED"), wire,
                    new PrintStream(errors), credentials -> {
                        assertEquals(2, credentials.id);
                        return database.target.connection;
                    }, true, true);
            Run run = new Run(exit, wire, errors);
            assertEquals(0, exit, errors.toString());
            assertEquals("COMMITTED", run.result().path("targetState").asText());
            assertEquals("CONFIRMED", run.result().at("/rejectArtifact/status").asText());
            assertEquals(2, run.result().path("readRows").intValue());
            assertEquals(1, run.result().path("batchedRows").intValue());
            assertEquals(1, database.target.commits); assertEquals(1, database.target.closes);
            assertAcceptedRow(database);
            try (var files = java.nio.file.Files.list(output)) {
                var actual = files.toList();
                assertEquals(List.of(output.resolve(frame.at("/rejectOutput/artifactId").textValue() + ".ndjson")), actual);
                assertEquals(ENVELOPE, java.nio.file.Files.readString(actual.getFirst()));
            }
        }
    }

    private static void assertAcceptedRow(Database database) throws SQLException {
        try (Statement sql = database.observer.createStatement();
             ResultSet rows = sql.executeQuery("SELECT \"id\" FROM \"PUBLIC\".\"OUTPUTROWS\"")) {
            assertTrue(rows.next()); assertEquals(1L, rows.getLong(1)); assertFalse(rows.next());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"OK", "threshold", "cancel", "timeout", "tail", "publish",
            "REJECT_PUBLISH", "REJECT_PUBLISHED", "BEFORE_COMMIT", "AFTER_COMMIT", "last-batch"})
    void jdbcRejectExecutesRealBatchesAndNeverRetriesAnAmbiguousEffect(String fault) throws Exception {
        try (Database database = new Database()) {
            if (fault.equals("last-batch")) {
                // Both accepted rows survive until batch.finish(), then collide in the same transaction.
                ((ObjectNode) database.frame.at("/snapshot/definition/nodes/2/config")).put("batchSize", 10);
                ((ObjectNode) database.frame.at("/snapshot/plan/budgets")).put("batchSize", 10);
            }
            ObjectNode frame = jdbcReject(database, fault.equals("threshold"));
            var reject = new RejectArtifactWriterTest.MemoryOutput();
            reject.publishFault = reject.effectBeforeFailure = fault.equals("publish");
            var wire = new ByteArrayOutputStream();
            long started = System.nanoTime();
            long[] now = {started};
            boolean[] confirmed = {false};
            ParentPipe parent = new ParentPipe(frame, wire, request -> {
                String type = request.get("type").textValue();
                if (type.equals(fault)) return null; // Simulated loss, including every later ACK.
                if (type.equals("REJECT_PUBLISHED")) {
                    assertTrue(reject.published); assertEquals(0, database.target.commits);
                    confirmed[0] = true;
                    if (fault.equals("timeout")) now[0] += 300_000_000_000L;
                }
                if (type.equals("MAY_WRITE") && confirmed[0] && fault.equals("cancel")) return "CANCELLED";
                return "ACKNOWLEDGED";
            });
            var keys = WorkerStart.newHandshakeKeyPair();
            wire.writeBytes(line(WorkerStart.hello(keys.getPublic(), true, true)));
            WorkerStart start = WorkerStart.parseSealed(WorkerJson.readFrame(parent, WorkerJson.START_BYTES),
                    keys.getPrivate(), true, true);
            PipeExecutionHooks hooks = new PipeExecutionHooks(start, parent, wire);
            PhysicalConnectionVerifier.verify(database.target.connection, start.rejectExecutionPlan.jdbc().sink());
            RejectJdbcArtifactExecutor executor = new RejectJdbcArtifactExecutor(
                    (destination, root, checkpoint) -> new RejectArtifactWriter(destination, reject, checkpoint),
                    (plan, root, checks, began, metrics) -> {
                        RecordSource raw = new RecordSource() {
                            public void read(RowConsumer consumer) throws Exception {
                                consumer.accept(new TypedRecord(plan.input().schema(), List.of(1L)));
                                consumer.accept(new TypedRecord(plan.input().schema(), List.of(-1L)));
                                if (fault.equals("last-batch")) consumer.accept(new TypedRecord(plan.input().schema(), List.of(1L)));
                            }
                            public void close() throws java.io.IOException {
                                if (fault.equals("tail")) throw new java.io.IOException("source close fault");
                            }
                        };
                        return plan.input().protect(ObservedRecordSource.wrap(raw, start.metrics, "read", "FILE_SOURCE"),
                                checks, began, metrics);
                    }, () -> now[0]);
            var result = executor.execute(start, database.target.connection, hooks, started);
            var types = frames(wire).stream().map(r -> r.get("type").textValue()).filter(t -> !t.equals("MAY_WRITE")).toList();
            boolean committed = fault.equals("OK") || fault.equals("AFTER_COMMIT");
            assertEquals(committed ? 1 : 0, database.target.commits);
            if (committed) assertAcceptedRow(database); else assertEquals(0, database.count());
            assertFalse(database.target.autoCommits.contains(true));
            assertEquals(1, reject.closes);
            assertTrue(reject.publishes <= 1);
            if (fault.equals("tail") || fault.equals("last-batch")) {
                assertEquals(List.of("AFTER_ROLLBACK"), types);
                assertEquals(0, reject.publishes); assertEquals(1, reject.discards);
                assertEquals("NOT_PUBLISHED", result.reject().status().name());
                assertEquals("ROLLED_BACK", result.primary().targetState().name());
                return;
            }
            assertEquals(2, result.primary().readRows());
            assertEquals(1, result.primary().batchedRows());
            assertEquals(ENVELOPE, reject.text());
            assertEquals(1, java.util.Collections.frequency(types, "REJECT_PUBLISH"));
            if (fault.startsWith("REJECT_") || fault.equals("publish")) {
                assertEquals("UNKNOWN", result.reject().status().name());
                assertFalse(types.contains("BEFORE_COMMIT")); assertEquals(1, database.target.rollbacks);
                assertEquals(fault.equals("publish") ? "ROLLED_BACK" : "UNKNOWN", result.primary().targetState().name());
                assertEquals(fault.equals("REJECT_PUBLISH") ? 0 : 1, reject.publishes);
                return;
            }
            assertEquals(1, reject.publishes);
            assertEquals("CONFIRMED", result.reject().status().name());
            assertEquals(WorkerJson.hash(ENVELOPE), result.reject().json().at("/artifact/sha256").textValue());
            if (fault.equals("OK")) {
                assertEquals("SUCCEEDED", result.primary().status().name());
                assertEquals(List.of("REJECT_PUBLISH", "REJECT_PUBLISHED", "BEFORE_COMMIT", "AFTER_COMMIT"), types);
                hooks.result(result.primary(), start.metrics, result.reject());
                var actual = frames(wire).getLast();
                assertEquals("RESULT", actual.path("type").asText());
                assertEquals("CONFIRMED", actual.at("/rejectArtifact/status").textValue());
                assertEquals(1, start.metrics.snapshots().stream().filter(n -> n.kind().equals("ASSERT")).findFirst().orElseThrow().rejected());
                assertTrue(frames(wire).stream().filter(r -> r.path("type").asText().equals("AFTER_COMMIT")).noneMatch(r -> r.has("artifact")));
            } else if (fault.equals("BEFORE_COMMIT") || fault.equals("AFTER_COMMIT")) {
                assertEquals("COMMIT_OUTCOME_UNKNOWN", result.primary().status().name());
                assertEquals("OUTCOME_UNKNOWN", types.getLast()); assertFalse(types.contains("AFTER_ROLLBACK"));
            } else {
                assertEquals(List.of("REJECT_PUBLISH", "REJECT_PUBLISHED", "AFTER_ROLLBACK"), types);
                assertEquals("ROLLED_BACK", result.primary().targetState().name());
                assertEquals(switch (fault) { case "cancel" -> "CANCELLED"; case "timeout" -> "TIMEOUT"; default -> "INVALID_VALUE"; },
                        result.primary().code().name());
            }
        }
    }

    private static ObjectNode incrementalStart(Database database, Long previous) {
        ObjectNode frame = database.frame;
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "jdbc-chain-v5-watermark-v1");
        ((ObjectNode) snapshot.get("definition")).put("protocolVersion", 2);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        for (String pointer : List.of("/definition/nodes/0/config", "/plan/source")) {
            ObjectNode source = (ObjectNode) snapshot.at(pointer);
            source.put("whereCondition", "id <= 3").put("watermarkMode", "APPEND_ONLY").putArray("watermarkColumns").add("id");
        }
        ArrayNode fields = plan.putArray("outputFields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ObjectNode step = plan.putArray("steps").addObject().put("nodeId", "map").put("kind", "MAP");
        step.set("config", snapshot.at("/definition/nodes/1/config").deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", fields.deepCopy());
        if (previous != null) {
            ObjectNode cursor = frame.putObject("watermark");
            cursor.putArray("cols").add("id");
            cursor.putArray("typeTags").add("INT64");
            cursor.putArray("values").add(previous);
        }
        return rehash(frame);
    }

    @ParameterizedTest @ValueSource(longs = {0, 2, 3})
    void appendOnlyChainUsesSealedCursorAndReportsOnlyReadRows(long previous) throws Exception {
        try (Database database = new Database(); Statement sql = database.observer.createStatement()) {
            // Source starts at 1,2. Row 3 is the only addition; 4 is excluded by the frozen predicate.
            sql.execute("INSERT INTO \"PUBLIC\".\"INPUTROWS\" VALUES (3),(4)");
            incrementalStart(database, previous == 0 ? null : previous);
            Run run = database.run(request -> "ACKNOWLEDGED");
            assertEquals(0, run.exit, run.errors.toString());
            ObjectNode result = run.result();
            if (Boolean.getBoolean("worker.test.reportDelta")) {
                System.out.println("delta-" + previous + ": " + result.deepCopy().retain("type", "status", "targetState",
                        "readRows", "batchedRows", "watermark"));
            }
            assertTrue(frames(run.output).stream().noneMatch(f -> !"RESULT".equals(f.path("type").asText()) && f.has("watermark")));
            assertEquals("COMMITTED", result.path("targetState").asText());
            assertEquals(3 - previous, result.path("readRows").asLong(-1));
            assertEquals(3 - previous, result.path("batchedRows").asLong(-1));
            try (ResultSet rows = sql.executeQuery("SELECT \"id\" FROM \"PUBLIC\".\"OUTPUTROWS\" ORDER BY \"id\"")) {
                for (long id = previous + 1; id <= 3; id++) {
                    assertTrue(rows.next());
                    assertEquals(id, rows.getLong(1));
                }
                assertFalse(rows.next());
            }
            if (previous < 3) {
                assertEquals("id", result.at("/watermark/cols/0").asText());
                assertEquals("INT64", result.at("/watermark/typeTags/0").asText());
                assertEquals(3, result.at("/watermark/values/0").longValue());
            } else assertFalse(result.has("watermark"));
            assertEquals(1, database.source.closes);
            assertEquals(1, database.target.closes);
        }
    }

    @Test void appendOnlyChainFirstEmptyReadAndRollbackDoNotPublishWatermarks() throws Exception {
        for (boolean empty : new boolean[]{true, false}) {
            try (Database database = new Database()) {
                ObjectNode frame = incrementalStart(database, null);
                if (empty) {
                    ((ObjectNode) frame.at("/snapshot/definition/nodes/0/config")).put("whereCondition", "id < 0");
                    ((ObjectNode) frame.at("/snapshot/plan/source")).put("whereCondition", "id < 0");
                    rehash(frame);
                }
                Run run = database.run(request -> !empty && "BEFORE_COMMIT".equals(request.path("type").asText())
                        ? "REJECTED" : "ACKNOWLEDGED");
                assertEquals(empty ? 0 : 1, run.exit);
                assertEquals(empty ? "COMMITTED" : "ROLLED_BACK", run.result().path("targetState").textValue());
                assertEquals(empty ? 0 : 2, run.result().path("readRows").asInt(-1));
                assertFalse(run.result().has("watermark"));
                assertEquals(0, database.count());
            }
        }
    }

    @Test void appendOnlyChainRejectsUndeclaredWrongOrLossyStartValues() throws Exception {
        try (Database database = new Database()) {
            var original = incrementalStart(database, 1L);
            assertNotNull(WorkerStart.parse(original));
            for (String mutation : List.of("column", "tag", "fraction", "overflow", "null", "arity", "legacy", "undeclared")) {
                ObjectNode frame = original.deepCopy();
                ObjectNode cursor = (ObjectNode) frame.get("watermark");
                switch (mutation) {
                    case "column" -> cursor.putArray("cols").add("other");
                    case "tag" -> cursor.putArray("typeTags").add("DECIMAL");
                    case "fraction" -> cursor.putArray("values").add(2.5);
                    case "overflow" -> cursor.putArray("values").add(java.math.BigInteger.ONE.shiftLeft(63));
                    case "null" -> frame.putNull("watermark");
                    case "arity" -> cursor.withArray("values").add(1);
                    case "legacy" -> ((ObjectNode) frame.get("snapshot")).put("capabilityVersion", "jdbc-chain-v1");
                    case "undeclared" -> {
                        ((ObjectNode) frame.get("snapshot")).put("capabilityVersion", "jdbc-chain-v1");
                        for (String path : List.of("/snapshot/definition/nodes/0/config", "/snapshot/plan/source")) {
                            ((ObjectNode) frame.at(path)).remove(List.of("watermarkMode", "watermarkColumns"));
                        }
                    }
                }
                assertThrows(java.io.IOException.class, () -> WorkerStart.parse(rehash(frame)), mutation);
            }
        }
    }

    @Test void appendOnlyChainOrdersByDeclaredTupleAndBindsItsDateBeforeMapDropsIt() throws Exception {
        try (Database database = new Database(); Statement sql = database.observer.createStatement()) {
            sql.execute("CREATE TABLE \"PUBLIC\".\"DELTA\" (\"id\" BIGINT, \"stamp\" DATE, PRIMARY KEY (\"id\",\"stamp\"))");
            sql.execute("INSERT INTO \"PUBLIC\".\"DELTA\" VALUES (1, DATE '2026-01-01'), (2, DATE '2026-01-01'), (1, DATE '2026-01-02')");
            ObjectNode frame = incrementalStart(database, 1L);
            ObjectNode plan = (ObjectNode) frame.at("/snapshot/plan");
            ObjectNode source = freeze(database.observer, "DELTA", true);
            ((ObjectNode) source.at("/columns/1")).put("type", "DATE");
            source.withArray("primaryKeys").add("stamp");
            source.put("whereCondition", "id <= 3");
            plan.set("source", source);
            ((ArrayNode) plan.at("/steps/0/inputFields")).addObject().put("name", "stamp").put("type", "DATE").put("nullable", false);
            for (ObjectNode node : List.of(source, (ObjectNode) frame.at("/snapshot/definition/nodes/0/config"))) {
                node.put("table", "DELTA").put("watermarkMode", "APPEND_ONLY").putArray("watermarkColumns").add("stamp").add("id");
            }
            ObjectNode cursor = frame.putObject("watermark");
            cursor.putArray("cols").add("stamp").add("id");
            cursor.putArray("typeTags").add("DATE").add("INT64");
            cursor.putArray("values").add("2026-01-01").add(1);
            rehash(frame);
            Run run = database.run(request -> "ACKNOWLEDGED");
            assertEquals(0, run.exit, run.errors.toString());
            assertEquals(2, database.count());
            assertEquals("2026-01-02", run.result().at("/watermark/values/0").textValue());
            assertEquals(1, run.result().at("/watermark/values/1").longValue());
        }
    }

    @Test void appendOnlyChainDoesNotEnableCursorsOnQuerySources() throws Exception {
        try (Database database = new Database()) {
            ObjectNode frame = incrementalStart(database, null);
            ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
            snapshot.put("capabilityVersion", "jdbc-query-chain-v1");
            String sql = "SELECT \"id\" FROM \"PUBLIC\".\"INPUTROWS\" WHERE \"id\" = 2";
            ((ObjectNode) snapshot.at("/definition/nodes/0")).putObject("config")
                    .put("dataSourceId", 2).put("sourceMode", "QUERY").put("querySql", sql);
            ObjectNode query = (ObjectNode) snapshot.at("/plan/source");
            query.remove(List.of("whereCondition", "table", "tableIdentity", "primaryKeys", "watermarkMode", "watermarkColumns"));
            query.put("connectionId", 2).put("configurationHash", CONFIG_SINK).put("sourceMode", "QUERY")
                    .put("querySql", sql).put("queryHash", WorkerJson.hash(sql))
                    .put("parameterSchemaHash", WorkerJson.snapshotHash(query.putArray("parameterSchema")))
                    .put("outputSchemaHash", WorkerJson.snapshotHash(query.get("columns")));
            query.putArray("parameterOrder");
            query.putObject("queryBudget").put("maxRows", 10000).put("timeoutSeconds", 300)
                    .put("maxValueBytes", 65536).put("maxTotalBytes", 8 * 1024 * 1024);
            snapshot.withArray("connections").remove(0);
            frame.withArray("connections").remove(0);
            rehash(frame);
            assertThrows(java.io.IOException.class, () -> WorkerStart.parse(frame)); // QUERY requires sealed START.
            var keys = WorkerStart.newHandshakeKeyPair();
            var sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
            assertNotNull(WorkerStart.parseSealed(sealed, keys.getPrivate()));
            var bad = sealed.deepCopy();
            var cursor = bad.putObject("watermark");
            cursor.putArray("cols").add("id");
            cursor.putArray("typeTags").add("INT64");
            cursor.putArray("values").add(2);
            assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(bad, keys.getPrivate()));
            var output = new ByteArrayOutputStream();
            var errors = new ByteArrayOutputStream();
            var connections = List.of(database.source.connection, database.target.connection).iterator();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> "ACKNOWLEDGED"), output,
                    new PrintStream(errors), credentials -> connections.next());
            assertEquals(0, exit, errors.toString());
            ObjectNode result = new Run(exit, output, errors).result();
            assertEquals(1, result.path("readRows").asInt(-1));
            assertFalse(result.has("watermark"));
            assertEquals(1, database.count());
        }
    }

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
