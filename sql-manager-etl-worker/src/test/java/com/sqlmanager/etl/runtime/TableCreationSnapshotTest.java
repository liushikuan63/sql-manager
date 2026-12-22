package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static com.sqlmanager.etl.runtime.FileDagTestSupport.node;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.object;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Creation is a declaration about the frozen target, not a second execution plan. */
class TableCreationSnapshotTest {
    private static final String OPTION = "tableCreation";

    @ParameterizedTest
    @ValueSource(strings = {"BEFORE_PUBLISH", "ON_RUN"})
    void readsMappedKeyFromSealedLinearPlanWithoutChangingWritePlan(String mode) throws Exception {
        ObjectNode frame = start();
        var old = parse(frame).plan;
        configure(frame, creation(mode, "row_id"));
        var keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(rehash(frame), WorkerStart.hello(keys.getPublic()));
        var plan = WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), keys.getPrivate()).plan;
        assertEquals(old.sink.tableIdentity, plan.sink.tableIdentity);
        assertEquals(old.sink.jdbc.primaryKey(), plan.sink.jdbc.primaryKey());
        assertEquals(old.jdbc.budgets(), plan.jdbc.budgets());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILE_SOURCE", "JDBC_SOURCE", "HTTP_SOURCE"})
    void sharedChainAndQualityParsersRequireTheExactDeclaration(String source) throws Exception {
        ObjectNode frame = AdvancedCapabilityStartTest.frameForQualityContract(source, null);
        assertNotNull(parse(frame));
        configure(frame, creation("BEFORE_PUBLISH", "row_id"));
        assertNotNull(parse(frame));
        ObjectNode snapshot = object(frame, "/snapshot");
        snapshot.put("capabilityVersion", snapshot.path("capabilityVersion").asText() + "-quality-v1");
        for (String path : List.of("/definition/nodes", "/plan/steps")) {
            for (JsonNode step : snapshot.at(path)) {
                if ("ASSERT".equals(step.path("kind").asText())) {
                    object(step, "/config").putObject("quality").put("action", "WARN").put("maxFailures", 0);
                }
            }
        }
        assertNotNull(parse(frame));
        object(frame, "/snapshot/plan/budgets/tableCreation").put("mode", "ON_RUN");
        reject(frame);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http", "dag"})
    void fileHttpAndSingleDagKeepTheSameBindingAndOrderedCompositeKey(String type) throws Exception {
        ObjectNode frame = switch (type) {
            case "file" -> FileRuntimeTestSupport.fileStart();
            case "http" -> httpFrame();
            default -> FileDagTestSupport.frame(start(), "/tmp/dag-a", "[]", "/tmp/dag-b", "[]");
        };
        frame = refBindings(frame, bindingConfig(frame, "write"), PLAN_BUDGETS);
        object(frame, "/snapshot/plan/sink").putArray("primaryKeys").add("total").add("row_id");
        assertNotNull(parse(frame));
        configure(frame, creation("ON_RUN", "total", "row_id"));
        assertNotNull(parse(frame));
        configure(frame, creation("ON_RUN", "row_id", "total"));
        reject(frame);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file-dag-v6", "file-dag-v7"})
    void mixedTargetsValidateLocallyAndKeepLegacyDefaults(String capability) throws Exception {
        ObjectNode snapshot = MultiSinkDagTest.snapshot(3).put("capabilityVersion", capability);
        if (capability.endsWith("v7")) {
            for (JsonNode sink : snapshot.at("/plan/sinks")) ((ObjectNode) sink).put("kind", "JDBC_SINK");
            config(snapshot, "write_a").remove(List.of("batchSize", "maxRows", "writeMode", "timeoutSeconds", "maxValueBytes"));
        }
        assertEquals(3, FileDagSnapshotPlan.parse(snapshot).sinks.size());
        for (int i = 0; i < 2; i++) {
            ObjectNode sink = object(snapshot, "/plan/sinks/" + i);
            ObjectNode option = creation(i == 0 ? "ON_RUN" : "BEFORE_PUBLISH", "id");
            config(snapshot, sink.path("nodeId").asText()).set(OPTION, option);
            object(sink, "/budgets").set(OPTION, option.deepCopy());
        }
        assertEquals(3, FileDagSnapshotPlan.parse(snapshot).sinks.size());
        object(snapshot, "/plan/sinks/1/budgets").remove(OPTION);
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
        object(snapshot, "/plan/sinks/1/budgets").set(OPTION, creation("ON_RUN", "id"));
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
        config(snapshot, "write_b").set(OPTION, creation("ON_RUN", "wrong"));
        object(snapshot, "/plan/sinks/1/budgets").set(OPTION, creation("ON_RUN", "wrong"));
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
    }

    @Test void rejectQualityUsesTheSameVerifiedJdbcTargetAndKeepsRejectDestinationSeparate() throws Exception {
        ObjectNode frame = RejectSnapshotPlanTest.frame(false);
        ObjectNode snapshot = object(frame, "/snapshot").put("capabilityVersion", RejectFileOutputSnapshotPlan.JDBC_CAPABILITY);
        ObjectNode jdbc = object(FileRuntimeTestSupport.fileStart(), "/snapshot");
        ObjectNode plan = object(snapshot, "/plan");
        // Reject contracts have one ASSERT, not a MAP; their output aliases are identities.
        for (String key : List.of("sink", "budgets")) plan.set(key, jdbc.at("/plan/" + key));
        object(plan, "/sink/columns/0").put("name", "id");
        object(plan, "/sink/columns/1").put("name", "amount");
        object(plan, "/sink").putArray("primaryKeys").add("id");
        snapshot.set("connections", jdbc.get("connections"));
        node(snapshot.get("definition"), "write").put("kind", "JDBC_SINK").set("config", config(jdbc, "write"));
        snapshot.withArray("targetKeys").insert(0, jdbc.at("/targetKeys/0"));
        assertNotNull(RejectFileOutputSnapshotPlan.parse(snapshot).jdbc());
        configure(frame, creation("ON_RUN", "id"));
        assertNotNull(RejectFileOutputSnapshotPlan.parse(snapshot).jdbc());
        object(snapshot, "/plan/reject/budget").set(OPTION, creation("ON_RUN", "id"));
        assertThrows(IOException.class, () -> RejectFileOutputSnapshotPlan.parse(snapshot));
        object(snapshot, "/plan/reject/budget").remove(OPTION);
        object(snapshot, "/plan/budgets").remove(OPTION);
        assertThrows(IOException.class, () -> RejectFileOutputSnapshotPlan.parse(snapshot));
    }

    @Test void subflowAuditAndExpandedSinkCannotDisagree() throws Exception {
        ObjectNode frame = FileDagTestSupport.frame(start(), "/tmp/a", "[]", "/tmp/b", "[]");
        configure(frame, creation("ON_RUN", "row_id"));
        ObjectNode snapshot = object(frame, "/snapshot").put("capabilityVersion", "file-dag-v5");
        snapshot.set("expandedDefinition", snapshot.get("definition").deepCopy());
        snapshot.putArray("subflowRefs").addObject().put("flowId", "00000000-0000-0000-0000-000000000000")
                .put("versionNo", 1).put("snapshotHash", "a".repeat(64));
        node(snapshot.get("definition"), "project").put("kind", "SUBFLOW").putObject("config");
        assertNotNull(parse(frame).fileDagPlan);
        config(snapshot, "write").set(OPTION, creation("BEFORE_PUBLISH", "row_id"));
        reject(frame);
        config(snapshot, "write").remove(OPTION);
        reject(frame);
        config(snapshot, "write").set(OPTION, creation("ON_RUN", "row_id"));
        config(snapshot, "project").set(OPTION, creation("ON_RUN", "row_id"));
        reject(frame);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP_SINK", "FILE_SINK"})
    void nonJdbcTargetsCannotCarryCreationInEitherCopy(String kind) throws Exception {
        ObjectNode graph = MultiSinkDagTest.snapshot(2).put("capabilityVersion", "file-dag-v7");
        object(graph, "/plan/sinks/0").put("kind", "JDBC_SINK");
        ObjectNode sink = object(graph, "/plan/sinks/1");
        sink.retain("nodeId", "outputFields", "mappings").put("kind", kind).put("targetKey", graph.at("/targetKeys/1").asText());
        ObjectNode draft = node(graph.get("definition"), "write_b").put("kind", kind).putObject("config");
        String slot;
        if ("HTTP_SINK".equals(kind)) {
            draft.put("url", "https://api.example.test/rows").put("timeoutSeconds", 10);
            slot = "config";
        } else {
            sink.put("format", "CSV").put("storageIdentity", "1".repeat(64));
            draft.put("format", "CSV").put("maxRows", 100).put("maxBytes", 8388608)
                    .put("maxValueBytes", 65536).put("timeoutSeconds", 30);
            slot = "budgets";
        }
        sink.set(slot, draft.deepCopy());
        assertEquals(2, FileDagSnapshotPlan.parse(graph).sinks.size());
        draft.set(OPTION, creation("ON_RUN", "id"));
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(graph));
        draft.remove(OPTION);
        ((ObjectNode) sink.get(slot)).set(OPTION, creation("ON_RUN", "id"));
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(graph));
    }

    @Test void strictShapeAndExactFrozenBinding() throws Exception {
        ObjectNode frame = start();
        ObjectNode valid = creation("ON_RUN", "row_id");
        config(frame.get("snapshot"), "write").set(OPTION, valid);
        reject(frame);
        config(frame.get("snapshot"), "write").remove(OPTION);
        object(frame, "/snapshot/plan/budgets").set(OPTION, valid);
        reject(frame);
        configure(frame, valid);
        object(frame, "/snapshot/plan/budgets/tableCreation").put("mode", "BEFORE_PUBLISH");
        reject(frame);
        for (JsonNode bad : List.of(WorkerJson.JSON.nullNode(), WorkerJson.JSON.createArrayNode(),
                WorkerJson.JSON.createObjectNode(), valid.deepCopy().put("ddl", "unexpected"),
                valid.deepCopy().putNull("mode"), valid.deepCopy().put("mode", true),
                valid.deepCopy().put("primaryKeys", "row_id"), valid.deepCopy().put("mode", "on_run"),
                creation("BEFORE_PUBLISH"), creation("ON_RUN", "row_id", "row_id"), creation("ON_RUN", ""),
                creation("ON_RUN", "id"), creation("ON_RUN", "total"), creation("ON_RUN", "ROW_ID"))) {
            configure(frame, bad);
            reject(frame);
        }
        configure(frame, valid);
        assertNotNull(parse(frame));
        object(frame, "/snapshot/plan/sink/columns/0").put("nullable", true);
        reject(frame);
        object(frame, "/snapshot/plan/sink/columns/0").put("nullable", false).put("generated", true);
        reject(frame);
    }

    @Test void creationOnlyOnJdbcSinkWithExplicitNamespaceAndExactDialect() throws Exception {
        ObjectNode valid = creation("ON_RUN", "row_id");
        for (String pointer : List.of("/snapshot/plan/sink", "/snapshot/plan/source", "/snapshot/plan",
                "/snapshot/definition/nodes/0/config", "/snapshot/definition/nodes/1/config")) {
            ObjectNode frame = start();
            object(frame, pointer).set(OPTION, valid);
            reject(frame);
        }
        ObjectNode frame = start();
        object(frame, "/snapshot/plan/sink").put("dialect", "OPENGAUSS");
        assertNotNull(parse(frame));
        configure(frame, valid);
        reject(frame);
        object(frame, "/snapshot/plan/sink").put("dialect", "POSTGRESQL");
        for (ObjectNode cfg : configs(frame)) cfg.put("schema", "");
        reject(frame);
        for (ObjectNode cfg : configs(frame)) cfg.put("schema", "public");
        object(frame, "/snapshot/plan/budgets").remove("dataSourceId");
        object(frame, "/snapshot/plan/budgets").put("dataSourceRef", "different");
        reject(frame);
    }

    @Test void followsDialectSpecificIdentifierLimitsAndRejectsConflictingColumns() throws Exception {
        ObjectNode frame = start();
        configure(frame, creation("ON_RUN", "row_id"));
        String name = "表".repeat(21);
        rename(frame, name);
        assertNotNull(parse(frame));
        for (String bad : List.of(name + "a", "has space", "bad.name", "a;", "1digit")) {
            rename(frame, bad);
            reject(frame);
        }
        rename(frame, "_target1");
        for (String bad : List.of("ROW_ID", "ctid", "TableOid", "xmax")) {
            object(frame, "/snapshot/plan/sink/columns/1").put("name", bad);
            object(frame, "/snapshot/plan/mappings/0").put("target", bad);
            object(frame, "/snapshot/definition/nodes/1/config/mappings/0").put("target", bad);
            reject(frame);
        }
        ObjectNode graph = MultiSinkDagTest.snapshot(2);
        for (int i = 0; i < 2; i++) {
            ObjectNode sink = object(graph, "/plan/sinks/" + i);
            sink.put("dialect", "MYSQL").put("serverMajorVersion", 8).put("catalog", "PUBLIC").put("schema", "");
            config(graph, sink.path("nodeId").asText()).set(OPTION, creation("ON_RUN", "id"));
            object(sink, "/budgets").set(OPTION, creation("ON_RUN", "id"));
        }
        for (ObjectNode item : List.of(config(graph, "write_a"), object(graph, "/plan/sinks/0"),
                object(graph, "/plan/sinks/0/budgets"))) item.put("table", "表".repeat(64));
        assertEquals(2, FileDagSnapshotPlan.parse(graph).sinks.size());
        for (ObjectNode item : List.of(config(graph, "write_a"), object(graph, "/plan/sinks/0"),
                object(graph, "/plan/sinks/0/budgets"))) item.put("table", "表".repeat(65));
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(graph));
    }

    private static ObjectNode creation(String mode, String... keys) {
        ObjectNode option = WorkerJson.JSON.createObjectNode().put("mode", mode);
        ArrayNode array = option.putArray("primaryKeys");
        for (String key : keys) array.add(key);
        return option;
    }

    private static ObjectNode config(JsonNode snapshot, String id) {
        return object(node(snapshot.get("definition"), id), "/config");
    }

    private static List<ObjectNode> configs(ObjectNode frame) {
        return List.of(config(frame.get("snapshot"), "write"), object(frame, "/snapshot/plan/budgets"));
    }

    private static void configure(ObjectNode frame, JsonNode option) {
        for (ObjectNode cfg : configs(frame)) cfg.set(OPTION, option.deepCopy());
    }

    private static void rename(ObjectNode frame, String name) {
        for (ObjectNode cfg : configs(frame)) cfg.put("table", name);
        object(frame, "/snapshot/plan/sink").put("table", name);
    }

    private static WorkerStart parse(ObjectNode frame) throws IOException {
        return WorkerStart.parse(WorkerJson.parse(line(rehash(frame))));
    }

    private static void reject(ObjectNode frame) {
        assertEquals("WORKER_PROTOCOL_ERROR", assertThrows(IOException.class, () -> parse(frame)).getMessage());
    }

    private static ObjectNode httpFrame() {
        ObjectNode frame = FileRuntimeTestSupport.fileStart();
        ObjectNode http = AdvancedCapabilityStartTest.frameForQualityContract("HTTP_SOURCE", null);
        object(frame, "/snapshot").put("capabilityVersion", "http-jdbc-v1");
        ObjectNode source = node(http.at("/snapshot/definition"), "read");
        object(frame, "/snapshot/definition/nodes/0").put("kind", "HTTP_SOURCE").set("config", source.get("config"));
        object(frame, "/snapshot/plan").set("source", http.at("/snapshot/plan/source"));
        frame.remove("file");
        frame.set("http", http.get("http"));
        return frame;
    }
}
