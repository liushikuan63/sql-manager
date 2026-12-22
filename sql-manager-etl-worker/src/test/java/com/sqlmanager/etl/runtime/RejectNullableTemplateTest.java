package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.JsonRecordCodec;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.QualityJdbcSourceTestSupport;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Types;
import java.util.List;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class RejectNullableTemplateTest {
    private static final String INPUT = "{\"id\":1}\n{\"id\":null}\n{\"id\":null}\n";
    private static final String ENVELOPE = "{\"schemaVersion\":1,\"nodeId\":\"quality_guard\",\"ruleIndex\":0,"
            + "\"fieldIndex\":0,\"record\":{\"id\":null}}\n";
    @TempDir Path temporary;

    @Test void sealedStartRoutesNullableNdjsonIntoOneCommittedPrimaryAndTwoOriginalRejects() throws Exception {
        // H2 supplies the actual transaction, metadata and independent readback; no native file root required.
        try (var db = new QualityJdbcSourceTestSupport(); var sql = db.connection().createStatement()) {
            sql.execute("CREATE SCHEMA \"public\"");
            sql.execute("CREATE TABLE \"public\".\"accepted_rows\" (\"id\" BIGINT PRIMARY KEY)");
            ObjectNode frame = template(db.catalog(), false);
            ObjectNode sink = node(frame, "/snapshot/plan/sink");
            var metadata = db.connection().getMetaData();
            sink.put("driverName", metadata.getDriverName()).put("driverVersion", metadata.getDriverVersion());
            try (var column = metadata.getColumns(db.catalog(), "public", "accepted_rows", "id")) {
                assertTrue(column.next());
                node(sink, "/columns/0").put("typeName", column.getString("TYPE_NAME")).put("precision", column.getInt("COLUMN_SIZE"));
            }
            var snapshot = node(frame, "/snapshot");
            var plan = RejectFileOutputSnapshotPlan.parse(snapshot);
            assertTrue(plan.input().schema().field("id").nullable());
            assertEquals(plan.input().schema(), plan.jdbc().records().sourceSchema());
            assertFalse(plan.jdbc().records().target().recordSchema().field("id").nullable());
            var destination = plan.derive(RUN, 7, rehash(frame).get("snapshotHash").textValue());
            frame.putObject("rejectOutput").put("root", temporary.resolve("out").toString())
                    .put("storageIdentity", snapshot.at("/plan/reject/storageIdentity").textValue())
                    .put("artifactId", destination.artifactId());
            var output = new RejectArtifactWriterTest.MemoryOutput();
            var wire = new ByteArrayOutputStream();
            var parent = new ParentPipe(frame, wire, request -> "ACKNOWLEDGED");
            var keys = WorkerStart.newHandshakeKeyPair();
            wire.writeBytes(line(WorkerStart.hello(keys.getPublic(), true, true)));
            WorkerStart start = WorkerStart.parseSealed(WorkerJson.readFrame(parent, WorkerJson.START_BYTES),
                    keys.getPrivate(), true, true);
            var executor = new RejectJdbcArtifactExecutor(
                    (artifact, root, checkpoint) -> new RejectArtifactWriter(artifact, output, checkpoint),
                    (checked, root, hooks, began, metrics) -> {
                        RecordSource raw = new RecordSource() {
                            public void read(RowConsumer next) throws Exception {
                                var data = new ByteArrayInputStream(INPUT.getBytes(StandardCharsets.UTF_8));
                                new JsonRecordCodec().read(data, checked.input().schema(), RecordFileLimits.defaults(),
                                        JsonRecordCodec.InputFormat.NDJSON, next::accept);
                            }
                            public void close() { }
                        };
                        return checked.input().protect(ObservedRecordSource.wrap(raw, start.metrics, "read", "FILE_SOURCE"),
                                hooks, began, metrics);
                    }, System::nanoTime);
            var outcome = executor.execute(start, db.connection(), new PipeExecutionHooks(start, parent, wire), System.nanoTime());
            assertEquals("COMMITTED", outcome.primary().targetState().name(), outcome.primary().toString());
            assertEquals(3, outcome.primary().readRows());
            assertEquals(1, outcome.primary().batchedRows());
            assertEquals("CONFIRMED", outcome.reject().status().name());
            assertEquals(ENVELOPE.repeat(2), output.text());
            assertEquals(List.of("REJECT_PUBLISH", "REJECT_PUBLISHED", "BEFORE_COMMIT", "AFTER_COMMIT"),
                    frames(wire).stream().map(r -> r.get("type").textValue()).filter(t -> !t.equals("MAY_WRITE")).toList());
            try (var observer = DriverManager.getConnection(metadata.getURL()); var read = observer.createStatement();
                 var rows = read.executeQuery("SELECT \"id\" FROM \"public\".\"accepted_rows\"")) {
                assertTrue(rows.next()); assertEquals(1L, rows.getLong(1)); assertFalse(rows.next());
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"IS_NULL", "GE", "OR", "NOT", "wrong-field", "other-required", "bad-policy",
            "changed-target", "precision", "DROP", "extra"})
    void neverInfersFromOtherPredicatesColumnsOrThePrivateDropView(String variant) {
        ObjectNode snapshot = node(template("warehouse", variant.equals("wrong-field") || variant.equals("other-required")), "/snapshot");
        ObjectNode config = node(snapshot, "/definition/nodes/1/config");
        ObjectNode predicate = node(config, "/predicate");
        switch (variant) {
            case "IS_NULL" -> predicate.put("op", "IS_NULL");
            case "GE" -> predicate.put("op", "GE").put("value", 1);
            case "OR" -> {
                ArrayNode args = predicate.removeAll().put("op", "OR").putArray("args");
                args.addObject().put("op", "IS_NOT_NULL").put("field", "id");
                args.addObject().put("op", "IS_NULL").put("field", "id");
                node(snapshot, "/plan/reject").putNull("fieldIndex");
            }
            case "NOT" -> {
                predicate.removeAll().put("op", "NOT").putObject("arg").put("op", "IS_NULL").put("field", "id");
                node(snapshot, "/plan/reject").putNull("fieldIndex");
            }
            case "wrong-field" -> {
                predicate.put("field", "other");
                node(snapshot, "/plan/reject").put("fieldIndex", 1);
            }
            case "other-required" -> { /* id is guarded; other is still nullable. */ }
            case "bad-policy" -> node(config, "/quality").put("maxFailures", -1);
            case "changed-target" -> node(snapshot, "/plan/mappings/0").put("target", "other");
            case "precision" -> node(snapshot, "/plan/sink/columns/0").put("typeName", "int4")
                    .put("sqlType", Types.INTEGER).put("precision", 10);
            case "extra" -> predicate.put("value", 1);
            case "DROP" -> node(config, "/quality").put("action", "DROP");
            default -> fail(variant);
        }
        node(snapshot, "/plan/steps/0").set("config", config.deepCopy());
        assertThrows(IOException.class, () -> RejectFileOutputSnapshotPlan.parse(snapshot));
        if (variant.equals("DROP")) {
            node(snapshot, "/plan").remove("reject");
            snapshot.withArray("targetKeys").remove(1);
            snapshot.put("capabilityVersion", "file-chain-v4-quality-v1");
            assertThrows(IOException.class, () -> FileSnapshotPlan.parse(snapshot));
            for (String pointer : new String[]{"/definition/nodes/0/config/fields", "/plan/source/fields",
                    "/plan/steps/0/inputFields", "/plan/steps/0/outputFields", "/plan/outputFields"}) {
                node(snapshot, pointer + "/0").put("nullable", false);
            }
            assertDoesNotThrow(() -> FileSnapshotPlan.parse(snapshot));
        }
    }

    private ObjectNode template(String catalog, boolean other) {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", true);
        if (other) fields.addObject().put("name", "other").put("type", "INT64").put("nullable", true);
        ObjectNode frame = FileRuntimeTestSupport.fileFrame(start(), temporary.resolve("in").toString(), INPUT, "NDJSON", fields)
                .put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1);
        ObjectNode snapshot = node(frame, "/snapshot").put("protocolVersion", 2).put("capabilityVersion", "file-jdbc-quality-reject-v1");
        node(snapshot, "/definition").put("protocolVersion", 2);
        node(snapshot, "/definition/edges/0").put("target", "quality_guard");
        node(snapshot, "/definition/edges/1").put("source", "quality_guard");
        ObjectNode config = node(snapshot, "/definition/nodes/1").put("id", "quality_guard").put("kind", "ASSERT").putObject("config");
        config.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id");
        config.putObject("quality").put("action", "REJECT");
        ObjectNode plan = node(snapshot, "/plan");
        ObjectNode step = plan.putArray("steps").addObject().put("nodeId", "quality_guard").put("kind", "ASSERT");
        step.set("config", config.deepCopy());
        step.set("inputFields", fields.deepCopy()); step.set("outputFields", fields.deepCopy());
        plan.set("outputFields", fields.deepCopy());
        ObjectNode sink = frozen(false, "write", 2, catalog, "public", "accepted_rows", PG_ID);
        sink.withArray("primaryKeys").add("id");
        node(snapshot, "/definition/nodes/2/config").put("table", "accepted_rows");
        node(plan, "/budgets").put("table", "accepted_rows");
        plan.set("sink", sink);
        ArrayNode mappings = plan.putArray("mappings");
        fields.forEach(field -> {
            String name = field.path("name").textValue();
            mappings.addObject().put("source", name).put("target", name);
            column(sink.withArray("columns"), name, Types.BIGINT, "int8", 19, 0, false, "INT64");
        });
        String storage = WorkerJson.hash(temporary.resolve("out").toString());
        ObjectNode reject = plan.putObject("reject").put("schemaVersion", 1).put("role", "REJECT")
                .put("format", "NDJSON_ENVELOPE_V1").put("nodeId", "quality_guard").put("ruleIndex", 0).put("fieldIndex", 0)
                .put("budgetPolicy", "server-reject-budget-v1").put("storageIdentity", storage)
                .put("recordSchemaHash", WorkerJson.snapshotHash(fields));
        reject.set("recordFields", fields.deepCopy());
        reject.putObject("budget").put("maxRows", 10000).put("maxBytes", 67108864)
                .put("maxFieldBytes", 65536).put("maxEnvelopeBytes", 1048576);
        snapshot.putArray("targetKeys").add(sink.get("tableIdentity")).add(WorkerJson.hash("file-output-root-v1\n" + storage));
        return frame;
    }

    private static ObjectNode node(ObjectNode root, String path) { return (ObjectNode) root.at(path); }
}
