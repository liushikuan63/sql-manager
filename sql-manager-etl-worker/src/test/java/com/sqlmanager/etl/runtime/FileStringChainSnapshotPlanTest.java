package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FileStringChainSnapshotPlanTest {
    @Test void fileV2RecompilesTheFrozenStringStepsAndPreservesInputAndNulls() throws Exception {
        ObjectNode frame = frame();
        WorkerStart start = WorkerStart.parse(rehash(frame));
        assertNotNull(start.filePlan);
        assertNull(start.plan); assertNull(start.httpPlan); assertNull(start.fileOutputPlan);
        assertEquals(1, start.connections.size());
        assertEquals(List.of("row_id", "label"), start.filePlan.records.sourceSchema().fields().stream().map(f -> f.name()).toList());
        TransformChain transform = transform(frame);
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())), List.of(7L, " Iİ "));
        assertEquals(List.of(7L, "ii̇"), transform.apply(input).values());
        assertEquals(" Iİ ", input.get("label"));
        assertNull(transform.apply(new TypedRecord(input.schema(), Arrays.asList(8L, null))).get("label"));
        assertEquals(10000, start.filePlan.records.budgets().maxRows());
    }

    @Test void sealedStartUsesTheSameV2DispatchAndRejectsReboundIdentity() throws Exception {
        ObjectNode frame = frame();
        var keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
        assertFalse(sealed.has("connections"));
        assertNotNull(WorkerStart.parseSealed(sealed, keys.getPrivate()).filePlan);
        sealed.put("generation", 8);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
    }

    @Test void rootCaseRulesRemainIndependentOfTheProcessLocale() throws Exception {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            TransformChain transform = transform(frame());
            var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields()));
            assertEquals("i", transform.apply(new TypedRecord(schema, List.of(1L, " I "))).get("label"));
        } finally { Locale.setDefault(previous); }
    }

    @TestFactory Stream<DynamicTest> recomputedHashesDoNotAuthorizeInvalidCapabilitiesOrTamperedSteps() {
        List<Consumer<ObjectNode>> edits = List.of(
                f -> obj(f, "/snapshot").put("capabilityVersion", "file-chain-v1"),
                f -> obj(f, "/snapshot").put("capabilityVersion", "http-chain-v1"),
                f -> obj(f, "/snapshot").put("capabilityVersion", "jdbc-chain-v1"),
                f -> obj(f, "/snapshot").put("protocolVersion", 1),
                f -> obj(f, "/snapshot/definition").put("protocolVersion", 1),
                f -> obj(f, "/snapshot/plan/steps/0/config/fields/0").put("action", "UPPER"),
                f -> both(f, 0, config -> obj(config, "/fields/0").put("action", "SCRIPT")),
                f -> both(f, 0, config -> obj(config, "/fields/0").put("name", "id")),
                f -> both(f, 0, config -> obj(config, "/fields/0").put("name", "missing")),
                f -> both(f, 0, config -> ((ArrayNode) config.get("fields")).add(config.at("/fields/0").deepCopy())),
                f -> both(f, 0, config -> config.put("locale", "tr")),
                f -> obj(f, "/snapshot/plan/steps/0/inputFields/1").put("nullable", false),
                f -> obj(f, "/snapshot/plan/steps/1/outputFields/1").put("maxLength", 9),
                f -> obj(f, "/snapshot/plan/outputFields/1").put("name", "different"),
                f -> obj(f, "/snapshot/plan/mappings/1").put("target", "different"),
                f -> obj(f, "/snapshot/plan/budgets").put("maxRows", 1),
                f -> obj(f, "/snapshot/definition/edges/0").put("target", "write"),
                f -> obj(f, "/snapshot/definition/nodes/0").put("kind", "HTTP_SOURCE"),
                f -> obj(f, "/snapshot/definition/nodes/4").put("kind", "FILE_SINK"));
        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < edits.size(); i++) {
            Consumer<ObjectNode> edit = edits.get(i);
            tests.add(DynamicTest.dynamicTest("reject v2 tamper " + i, () -> {
                ObjectNode frame = frame(); edit.accept(frame);
                assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
            }));
        }
        return tests.stream();
    }

    @Test void unchangedLegacyFileChainCannotMasqueradeAsV2() throws Exception {
        ObjectNode legacy = fileChainFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", defaultFields());
        assertNotNull(WorkerStart.parse(legacy).filePlan);
        obj(legacy, "/snapshot").put("capabilityVersion", "file-chain-v2");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(legacy)));
    }

    @TestFactory Stream<DynamicTest> otherwiseValidUnsupportedGraphsCannotAuthorizeString() {
        return List.of("JDBC_SOURCE", "HTTP_SOURCE", "FILE_SINK").stream().map(kind ->
                DynamicTest.dynamicTest(kind + " rejects a well-typed STRING step", () -> {
                    ObjectNode frame = unsupportedStringFrame(kind);
                    WorkerStart baseline = WorkerStart.parse(frame);
                    switch (kind) {
                        case "JDBC_SOURCE" -> assertNotNull(baseline.jdbcChainPlan);
                        case "HTTP_SOURCE" -> assertNotNull(baseline.httpPlan);
                        case "FILE_SINK" -> assertNotNull(baseline.fileOutputPlan);
                        default -> fail("Unexpected fixture kind");
                    }
                    injectString(frame);
                    assertDoesNotThrow(() -> TransformChain.compile(fields(),
                            (ArrayNode) frame.at("/snapshot/plan/steps"), 65_536));
                    assertThrows(IOException.class, () -> WorkerStart.parse(rebind(frame)));
                    obj(frame, "/snapshot").put("capabilityVersion", "file-chain-v2");
                    assertThrows(IOException.class, () -> WorkerStart.parse(rebind(frame)));
                }));
    }

    @Test void upperRejectsUtf8ExpansionOnlyAfterTheExactFrozenByteBudget() throws Exception {
        ObjectNode frame = frame();
        both(frame, 0, config -> obj(config, "/fields/0").put("action", "UPPER"));
        both(frame, 1, config -> obj(config, "/fields/0").put("action", "TRIM"));
        for (String path : List.of("/snapshot/definition/nodes/0/config/fields", "/snapshot/plan/source/fields",
                "/snapshot/plan/outputFields")) obj(frame.at(path), "/1").put("maxLength", 2048);
        for (JsonNode step : frame.at("/snapshot/plan/steps")) {
            obj(step, "/inputFields/1").put("maxLength", 2048);
            obj(step, "/outputFields/1").put("maxLength", 2048);
        }
        obj(frame, "/snapshot/plan/sink/columns/1").put("precision", 2048);
        obj(frame, "/snapshot/definition/nodes/4/config").put("maxValueBytes", 1024);
        obj(frame, "/snapshot/plan/budgets").put("maxValueBytes", 1024);
        assertNotNull(WorkerStart.parse(rehash(frame)).filePlan);
        ArrayNode source = (ArrayNode) frame.at("/snapshot/plan/source/fields");
        TransformChain transform = ChainSnapshotSupport.transform(
                ChainSnapshotSupport.graph(frame.get("snapshot"), "FILE_SOURCE"), frame.at("/snapshot/plan"), source);
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(source));
        // U+0149 is two UTF-8 bytes; ROOT uppercase U+02BC + N is three.
        String input = "ŉ".repeat(341) + "a";
        String expected = "ʼN".repeat(341) + "A";
        assertTrue(input.getBytes(StandardCharsets.UTF_8).length < 1024);
        assertEquals(1024, expected.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(expected, transform.apply(new TypedRecord(schema, List.of(1L, input))).get("label"));
        TypedRecord oversized = new TypedRecord(schema, List.of(2L, input + "b"));
        assertTrue((input + "b").getBytes(StandardCharsets.UTF_8).length < 1024);
        assertEquals(1025, (expected + "B").getBytes(StandardCharsets.UTF_8).length);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> transform.apply(oversized));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
        assertEquals(input + "b", oversized.get("label"));
    }

    private static ObjectNode unsupportedStringFrame(String kind) {
        ObjectNode frame = frame();
        ObjectNode snapshot = obj(frame, "/snapshot"), plan = obj(frame, "/snapshot/plan");
        ArrayNode nodes = (ArrayNode) frame.at("/snapshot/definition/nodes");
        nodes.remove(2); nodes.remove(1);
        ArrayNode steps = (ArrayNode) plan.get("steps"); steps.remove(1); steps.remove(0);
        edges(frame, "read", "project", "write");
        ObjectNode sourceNode = (ObjectNode) nodes.get(0);
        if (kind.equals("JDBC_SOURCE")) {
            ObjectNode jdbc = start();
            ObjectNode source = obj(jdbc, "/snapshot/plan/source").deepCopy(); source.put("whereCondition", "");
            ArrayNode columns = (ArrayNode) source.get("columns"); columns.removeAll();
            column(columns, "id", Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
            column(columns, "label", Types.VARCHAR, "VARCHAR", 40, 0, true, "STRING");
            ObjectNode config = obj(jdbc, "/snapshot/definition/nodes/0/config").deepCopy(); config.remove("whereCondition");
            sourceNode.put("kind", kind).set("config", config); plan.set("source", source);
            snapshot.put("capabilityVersion", "jdbc-chain-v1").set("connections", jdbc.at("/snapshot/connections").deepCopy());
            frame.set("connections", jdbc.get("connections").deepCopy()); frame.remove("file");
        } else if (kind.equals("HTTP_SOURCE")) {
            snapshot.put("capabilityVersion", "http-chain-v1");
            ObjectNode config = sourceNode.put("kind", kind).putObject("config")
                    .put("url", "https://api.example.test/rows").put("format", "JSON_ARRAY").put("maxBytes", 4096);
            config.set("fields", fields());
            ArrayNode origins = WorkerJson.JSON.createArrayNode().add("https://api.example.test/");
            String hash = WorkerJson.snapshotHash(origins);
            plan.putObject("source").put("nodeId", "read").put("url", "https://api.example.test/rows")
                    .put("origin", "https://api.example.test/").put("policyId", "http-public-v1")
                    .put("policyHash", hash).put("format", "JSON_ARRAY").put("maxBytes", 4096).set("fields", fields());
            frame.remove("file");
            frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", hash).set("allowedOrigins", origins);
        } else if (kind.equals("FILE_SINK")) {
            ObjectNode output = FileOutputTestSupport.startFrame();
            obj(frame, "/file").set("root", output.at("/file/root").deepCopy());
            obj(frame, "/file").set("storageIdentity", output.at("/file/storageIdentity").deepCopy());
            obj(frame, "/snapshot/plan/source").set("storageIdentity", output.at("/file/storageIdentity").deepCopy());
            snapshot.put("capabilityVersion", "file-output-v1");
            ((ObjectNode) nodes.get(2)).put("kind", kind).set("config", output.at("/snapshot/definition/nodes/0/config").deepCopy());
            plan.set("sink", output.at("/snapshot/plan/sink").deepCopy());
            plan.set("budgets", output.at("/snapshot/plan/budgets").deepCopy());
            snapshot.set("connections", WorkerJson.JSON.createArrayNode()); frame.set("connections", WorkerJson.JSON.createArrayNode());
            snapshot.set("targetKeys", output.at("/snapshot/targetKeys").deepCopy());
            frame.set("output", output.get("output").deepCopy());
        } else throw new AssertionError("Unexpected fixture kind");
        return rebind(frame);
    }

    private static void injectString(ObjectNode frame) {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        config.putArray("fields").addObject().put("name", "label").put("action", "TRIM");
        ((ArrayNode) frame.at("/snapshot/definition/nodes")).addObject().put("id", "string").put("kind", "STRING")
                .set("config", config.deepCopy());
        ArrayNode original = ((ArrayNode) frame.at("/snapshot/plan/steps")).deepCopy();
        ArrayNode steps = obj(frame, "/snapshot/plan").putArray("steps");
        ObjectNode step = steps.addObject().put("nodeId", "string").put("kind", "STRING");
        step.set("config", config); step.set("inputFields", fields()); step.set("outputFields", fields());
        steps.addAll(original);
        edges(frame, "read", "string", "project", "write");
    }

    private static void edges(ObjectNode frame, String... ids) {
        ArrayNode edges = obj(frame, "/snapshot/definition").putArray("edges");
        for (int i = 1; i < ids.length; i++) edges.addObject().put("id", "e" + i).put("source", ids[i - 1])
                .put("sourcePort", "out").put("target", ids[i]).put("targetPort", "in");
    }

    private static ObjectNode rebind(ObjectNode frame) {
        rehash(frame);
        if (frame.has("output")) obj(frame, "/output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                + frame.path("snapshotHash").asText() + "\nwrite"));
        return frame;
    }

    private static TransformChain transform(ObjectNode frame) throws IOException {
        return ChainSnapshotSupport.transform(ChainSnapshotSupport.graph(frame.get("snapshot"), "FILE_SOURCE"),
                frame.at("/snapshot/plan"), fields());
    }

    private static void both(ObjectNode frame, int index, Consumer<ObjectNode> change) {
        change.accept(obj(frame, "/snapshot/plan/steps/" + index + "/config"));
        obj(frame, "/snapshot/definition/nodes/" + (index + 1)).set("config",
                frame.at("/snapshot/plan/steps/" + index + "/config").deepCopy());
    }

    private static ArrayNode fields() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 40);
        return fields;
    }

    private static ObjectNode frame() {
        ObjectNode frame = fileFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", fields());
        ObjectNode snapshot = obj(frame, "/snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "file-chain-v2");
        ObjectNode definition = obj(frame, "/snapshot/definition"); definition.put("protocolVersion", 2);
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        ObjectNode source = ((ObjectNode) nodes.get(0)).deepCopy(), sink = ((ObjectNode) nodes.get(2)).deepCopy();
        nodes.removeAll(); nodes.add(source);
        ArrayNode steps = obj(frame, "/snapshot/plan").putArray("steps");
        for (String action : List.of("TRIM", "LOWER")) {
            String id = action.toLowerCase(Locale.ROOT);
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "label").put("action", action);
            nodes.addObject().put("id", id).put("kind", "STRING").set("config", config.deepCopy());
            ObjectNode step = steps.addObject().put("nodeId", id).put("kind", "STRING");
            step.set("config", config); step.set("inputFields", fields()); step.set("outputFields", fields());
        }
        ObjectNode map = nodes.addObject().put("id", "project").put("kind", "MAP");
        ArrayNode mappings = map.putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "row_id");
        mappings.addObject().put("source", "label").put("target", "label");
        ArrayNode output = fields(); ((ObjectNode) output.get(0)).put("name", "row_id");
        ObjectNode step = steps.addObject().put("nodeId", "project").put("kind", "MAP");
        step.set("config", map.get("config").deepCopy()); step.set("inputFields", fields()); step.set("outputFields", output.deepCopy());
        nodes.add(sink);
        ArrayNode edges = definition.putArray("edges");
        String[] order = {"read", "trim", "lower", "project", "write"};
        for (int i = 1; i < order.length; i++) edges.addObject().put("id", "e" + i).put("source", order[i - 1])
                .put("sourcePort", "out").put("target", order[i]).put("targetPort", "in");
        ObjectNode plan = obj(frame, "/snapshot/plan"); plan.set("outputFields", output);
        ArrayNode identity = plan.putArray("mappings");
        identity.addObject().put("source", "row_id").put("target", "row_id");
        identity.addObject().put("source", "label").put("target", "label");
        ArrayNode columns = (ArrayNode) plan.at("/sink/columns"); columns.removeAll();
        column(columns, "row_id", Types.BIGINT, "int8", 19, 0, false, "INT64");
        column(columns, "label", Types.VARCHAR, "varchar", 40, 0, true, "STRING");
        return rehash(frame);
    }

    private static ObjectNode obj(JsonNode node, String path) { return (ObjectNode) node.at(path); }
}
