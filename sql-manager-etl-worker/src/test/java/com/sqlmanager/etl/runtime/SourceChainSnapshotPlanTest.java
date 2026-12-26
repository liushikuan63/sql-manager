package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceChainSnapshotPlanTest {
    @Test void jdbcChainDerivesItsTypedInputFromFrozenMetadataAndUsesIdentitySinkMappings() throws Exception {
        ObjectNode frame = jdbcFrame();
        WorkerStart start = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertNotNull(start.jdbcChainPlan); assertNull(start.plan); assertNull(start.filePlan); assertNull(start.httpPlan);
        assertEquals(Set.of(1L, 2L), start.connections.keySet());
        assertEquals(Set.of(1L, 2L), start.jdbcChainPlan.connectionHashes.keySet());
        checkRecords(start.jdbcChainPlan.records);
        assertEquals(defaultFields(), JdbcChainSnapshotPlan.fields(start.jdbcChainPlan.source));
    }

    @Test void toleratesDataSourceRefBindingsOnBothChainJdbcNodesAndMirroredBudgets() throws Exception {
        ObjectNode base = jdbcFrame();
        String source = bindingConfig(base, "read");
        String sink = bindingConfig(base, "write");

        WorkerStart parsed = WorkerStart.parse(refBindings(base, source, sink, PLAN_BUDGETS));
        assertNotNull(parsed.jdbcChainPlan);
        assertEquals(1L, parsed.jdbcChainPlan.source.connectionId);
        assertEquals(2L, parsed.jdbcChainPlan.sink.connectionId);
        assertEquals(10_000, parsed.jdbcChainPlan.records.budgets().maxRows());
        assertNotNull(WorkerStart.parse(jdbcFrame()).jdbcChainPlan); // Legacy ID-only frame stays unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(source, sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(jdbcFrame(), source, sink, PLAN_BUDGETS);
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
        for (String pointer : List.of(source, sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(jdbcFrame(), source, sink, PLAN_BUDGETS);
            unknownBindingKey(pointer).accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), pointer);
        }
    }

    @Test void httpChainKeepsOriginalInputSchemaAndCompilesRenamedSinkSchemaWithoutOpeningTransport() throws Exception {
        ObjectNode frame = httpFrame();
        WorkerStart start = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertNull(start.jdbcChainPlan); assertNull(start.plan); assertNull(start.filePlan); assertNotNull(start.httpPlan);
        assertEquals(Set.of(2L), start.connections.keySet());
        checkRecords(start.httpPlan.records);
        assertEquals(List.of("id", "amount"), start.httpPlan.schema.fields().stream().map(field -> field.name()).toList());
        var hooks = new PipeExecutionHooks(start, java.io.InputStream.nullInputStream(), java.io.OutputStream.nullOutputStream());
        assertDoesNotThrow(() -> start.httpPlan.source(start.httpPolicy, hooks, System.nanoTime()).close());
        var graph = ChainSnapshotSupport.graph(frame.get("snapshot"), "HTTP_SOURCE");
        TransformChain transform = ChainSnapshotSupport.transform(graph, frame.at("/snapshot/plan"), defaultFields());
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        assertNull(transform.apply(new TypedRecord(schema, List.of(1L, new BigDecimal("1.23000000")))));
        TypedRecord output = transform.apply(new TypedRecord(schema, List.of(2L, new BigDecimal("-2.50000000"))));
        assertEquals(2L, output.get("row_id"));
        assertEquals(new BigDecimal("-2.50000000"), output.get("total"));
    }

    @Test void bothChainsKeepCredentialsSealedAndRequireTheExactFrameBinding() throws Exception {
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        for (ObjectNode frame : List.of(jdbcFrame(), httpFrame())) {
            ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
            assertFalse(sealed.has("connections"));
            assertFalse(sealed.toString().contains("private-source-password"));
            assertFalse(sealed.toString().contains("private-sink-password"));
            WorkerStart parsed = WorkerStart.parseSealed(sealed, keys.getPrivate());
            assertEquals(frame.get("snapshotHash").textValue(), parsed.snapshotHash);
            sealed.put("generation", 8);
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
        }
    }

    @TestFactory Stream<DynamicTest> tamperedPlansAreRecompiledAndRejectedEvenWithARecomputedHash() {
        List<Consumer<ObjectNode>> edits = List.of(
                f -> object(f, "/snapshot").put("protocolVersion", 1),
                f -> object(f, "/snapshot/definition").put("protocolVersion", 1),
                f -> object(f, "/snapshot").put("capabilityVersion", "file-chain-v1"),
                f -> object(f, "/snapshot/plan/steps/0/config/mappings/0").put("source", "amount"),
                f -> object(f, "/snapshot/plan/steps/0/inputFields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/steps/1/outputFields/0").put("name", "wrong"),
                f -> object(f, "/snapshot/plan/outputFields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/mappings/0").put("source", "id"),
                f -> object(f, "/snapshot/plan/budgets").put("maxRows", 1),
                f -> object(f, "/snapshot/plan/sink").put("connectionId", 99),
                f -> ((ArrayNode) f.at("/snapshot/connections")).removeAll(),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).add("a".repeat(64)),
                f -> object(f, "/snapshot/definition/edges/0").put("target", "write"),
                f -> object(f, "/snapshot/plan/source").put("unknown", true));
        List<DynamicTest> tests = new ArrayList<>();
        for (String kind : List.of("JDBC", "HTTP")) {
            for (int i = 0; i < edits.size(); i++) {
                Consumer<ObjectNode> edit = edits.get(i);
                tests.add(DynamicTest.dynamicTest(kind + " tamper " + i, () -> {
                    ObjectNode frame = kind.equals("JDBC") ? jdbcFrame() : httpFrame();
                    edit.accept(frame);
                    assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
                }));
            }
        }
        return tests.stream();
    }

    @Test void optionalDefinitionParametersArrayIsAcceptedByBothChainParsers() throws Exception {
        WorkerStart jdbc = WorkerStart.parse(parameters(jdbcFrame(), definitionParameters()));
        assertNotNull(jdbc.jdbcChainPlan); assertNull(jdbc.plan);
        assertEquals(List.of("row_id", "total"),
                jdbc.jdbcChainPlan.records.sourceSchema().fields().stream().map(field -> field.name()).toList());
        assertNotNull(WorkerStart.parse(parameters(jdbcFrame(), WorkerJson.JSON.createArrayNode())).jdbcChainPlan);
        WorkerStart http = WorkerStart.parse(parameters(httpFrame(), definitionParameters()));
        assertNotNull(http.httpPlan); assertNull(http.jdbcChainPlan);
        assertEquals(List.of("id", "amount"),
                http.httpPlan.schema.fields().stream().map(field -> field.name()).toList());
    }

    @Test void bothChainsRejectNonArrayDefinitionParametersAndUnrelatedUnknownKeys() {
        for (ObjectNode frame : List.of(jdbcFrame(), httpFrame())) {
            for (JsonNode invalid : nonArrayParameters()) {
                ObjectNode bad = parameters(frame.deepCopy(), invalid);
                IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(bad), invalid.toString());
                assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
            }
            ObjectNode unknown = frame.deepCopy();
            ((ObjectNode) unknown.at("/snapshot/definition")).put("parameterz", definitionParameters());
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown)));
        }
    }

    @Test void jdbcChainAcceptsTheV6UpsertModeAndRejectsItUnderOlderCapabilities() throws Exception {
        ObjectNode frame = jdbcFrame();
        object(frame, "/snapshot").put("capabilityVersion", "jdbc-chain-v6-upsert-v1");
        object(frame, "/snapshot/plan/budgets").put("writeMode", "UPSERT");
        object(frame, bindingConfig(frame, "write")).put("writeMode", "UPSERT");
        WorkerStart parsed = WorkerStart.parse(rehash(frame));
        assertNotNull(parsed.jdbcChainPlan);
        assertEquals(RecordJdbcPlan.WriteMode.UPSERT, parsed.jdbcChainPlan.records.writeMode());

        for (String capability : List.of("jdbc-chain-v5-watermark-v1", "jdbc-chain-v4", "jdbc-chain-v1")) {
            ObjectNode old = frame.deepCopy();
            object(old, "/snapshot").put("capabilityVersion", capability);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(old)), capability);
        }
    }

    @Test void deleteMarkedNeedsAFrozenBooleanFlagAndTheV6Capability() throws Exception {
        ObjectNode frame = jdbcFrame();
        object(frame, "/snapshot").put("capabilityVersion", "jdbc-chain-v6-upsert-v1");
        object(frame, "/snapshot/plan/budgets").put("writeMode", "DELETE_MARKED");
        object(frame, bindingConfig(frame, "write")).put("writeMode", "DELETE_MARKED");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), "missing flag");

        ObjectNode renamed = withDeleteFlag(frame);
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(renamed)), "renamed primary key");
        ObjectNode flagged = identityDeleteFrame(frame);
        WorkerStart accepted = WorkerStart.parse(rehash(flagged));
        assertNotNull(accepted.jdbcChainPlan);
        assertEquals(RecordJdbcPlan.WriteMode.DELETE_MARKED, accepted.jdbcChainPlan.records.writeMode());
        assertEquals("deleted", accepted.jdbcChainPlan.source.deleteFlagColumn);

        ObjectNode wrongCapability = flagged.deepCopy();
        object(wrongCapability, "/snapshot").put("capabilityVersion", "jdbc-chain-v5-watermark-v1");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(wrongCapability)));
    }

    private static ObjectNode withDeleteFlag(ObjectNode frame) {
        ObjectNode flagged = frame.deepCopy();
        ObjectNode frozenSource = object(flagged, "/snapshot/plan/source");
        column((ArrayNode) frozenSource.get("columns"), "deleted", java.sql.Types.BOOLEAN, "BOOLEAN", 1, 0, true, "BOOLEAN");
        frozenSource.put("deleteFlagColumn", "deleted");
        object(flagged, bindingConfig(flagged, "read")).put("deleteFlagColumn", "deleted");
        ArrayNode fields = defaultFields().deepCopy();
        fields.addObject().put("name", "deleted").put("type", "BOOLEAN").put("nullable", true);
        object(flagged, "/snapshot/plan/steps/0").set("inputFields", fields.deepCopy());
        return flagged;
    }

    private static ObjectNode identityDeleteFrame(ObjectNode frame) {
        ObjectNode flagged = withDeleteFlag(frame);
        object(flagged, "/snapshot/plan/source/columns/0").put("name", "row_id");
        object(flagged, "/snapshot/plan/source").putArray("primaryKeys").add("row_id");
        object(flagged, "/snapshot/plan/steps/0/inputFields/0").put("name", "row_id");
        setKeySource(flagged, "row_id");
        return flagged;
    }

    private static void setKeySource(ObjectNode frame, String source) {
        object(frame, bindingConfig(frame, "project") + "/mappings/0").put("source", source);
        object(frame, "/snapshot/plan/steps/0/config/mappings/0").put("source", source);
    }

    private static ObjectNode deleteFrame() {
        ObjectNode frame = jdbcFrame();
        object(frame, "/snapshot").put("capabilityVersion", "jdbc-chain-v6-upsert-v1");
        object(frame, "/snapshot/plan/budgets").put("writeMode", "DELETE_MARKED");
        object(frame, bindingConfig(frame, "write")).put("writeMode", "DELETE_MARKED");
        return identityDeleteFrame(frame);
    }

    @Test void deleteMarkedValidatesTheSecondKeyAndItsOrder() throws Exception {
        ObjectNode frame = deleteFrame();
        ObjectNode plan = object(frame, "/snapshot/plan");
        column((ArrayNode) plan.at("/source/columns"), "tenant", java.sql.Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
        column((ArrayNode) plan.at("/sink/columns"), "tenant", java.sql.Types.BIGINT, "int8", 19, 0, false, "INT64");
        for (String side : List.of("source", "sink")) {
            ((ArrayNode) plan.at("/" + side + "/primaryKeys")).add("tenant");
        }
        for (String fields : List.of("/steps/0/inputFields", "/steps/0/outputFields", "/steps/1/inputFields",
                "/steps/1/outputFields", "/outputFields")) {
            ((ArrayNode) plan.at(fields)).addObject().put("name", "tenant").put("type", "INT64").put("nullable", false);
        }
        for (String path : List.of(bindingConfig(frame, "project"), "/snapshot/plan/steps/0/config", "/snapshot/plan")) {
            ((ArrayNode) frame.at(path + "/mappings")).addObject().put("source", "tenant").put("target", "tenant");
        }
        assertNotNull(WorkerStart.parse(rehash(frame)));
        ObjectNode reversed = frame.deepCopy();
        object(reversed, "/snapshot/plan/sink").putArray("primaryKeys").add("tenant").add("row_id");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(reversed)));
        object(frame, bindingConfig(frame, "project") + "/mappings/2").put("source", "row_id");
        object(plan, "/steps/0/config/mappings/2").put("source", "row_id");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void deleteMarkedAllowsKeyAssertionsButNoKeyDefaultsOrCasts() throws Exception {
        ObjectNode frame = deleteFrame();
        ObjectNode node = object(frame, "/snapshot/definition/nodes/1");
        ObjectNode step = object(frame, "/snapshot/plan/steps/1");
        for (ObjectNode view : List.of(node, step)) {
            ArrayNode rules = view.put("kind", "NULL_POLICY").putObject("config").putArray("fields");
            rules.addObject().put("name", "total").put("action", "DEFAULT").put("value", 0);
            rules.addObject().put("name", "row_id").put("action", "FAIL");
        }
        assertNotNull(WorkerStart.parse(rehash(frame)));
        for (ObjectNode view : List.of(node, step)) {
            object(view, "/config/fields/1").put("action", "DEFAULT").put("value", 0);
        }
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        for (ObjectNode view : List.of(node, step)) {
            view.put("kind", "TYPE_CAST").putObject("config").putArray("fields").addObject()
                    .put("name", "row_id").put("type", "INT64").put("nullable", false);
        }
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void deleteMarkedChecksActualInputEvenWhenBothSnapshotsAgreeOnTheMap() throws Exception {
        ObjectNode flagged = deleteFrame();
        column((ArrayNode) flagged.at("/snapshot/plan/source/columns"), "replacement",
                java.sql.Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
        ((ArrayNode) flagged.at("/snapshot/plan/steps/0/inputFields")).addObject()
                .put("name", "replacement").put("type", "INT64").put("nullable", false);
        assertNotNull(WorkerStart.parse(rehash(flagged)));
        setKeySource(flagged, "replacement");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(flagged)));
    }

    @Test void jdbcChainRejectsUnsignedUnsupportedColumnsAndUnboundPredicates() {
        List<Consumer<ObjectNode>> edits = List.of(
                f -> object(f, "/snapshot/plan/source/columns/0").put("unsigned", true),
                f -> object(f, "/snapshot/plan/source/columns/0").put("type", "UNSUPPORTED"),
                f -> object(f, "/snapshot/plan/source").put("whereCondition", "id >= 999"),
                f -> object(f, "/snapshot/connections/0").put("configurationHash", CONFIG_SINK));
        for (Consumer<ObjectNode> edit : edits) {
            ObjectNode frame = jdbcFrame();
            edit.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void httpChainRejectsPrivateTargetsExtraCredentialsAndPolicyRebinding() {
        for (Consumer<ObjectNode> edit : List.<Consumer<ObjectNode>>of(
                f -> object(f, "/http").put("policyHash", CONFIG_SOURCE),
                f -> ((ArrayNode) f.at("/http/allowedOrigins")).add("http://127.0.0.1/"),
                f -> ((ArrayNode) f.get("connections")).add(start().at("/connections/0").deepCopy()),
                f -> object(f, "/snapshot/plan/source").put("url", "http://127.0.0.1/"))) {
            ObjectNode frame = httpFrame();
            edit.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    private static void checkRecords(RecordJdbcPlan plan) {
        assertEquals(List.of("row_id", "total"), plan.sourceSchema().fields().stream().map(field -> field.name()).toList());
        assertEquals("row_id", plan.mappings().getFirst().source());
        assertEquals("row_id", plan.mappings().getFirst().target());
        assertEquals(10000, plan.budgets().maxRows());
    }

    private static ObjectNode jdbcFrame() {
        ObjectNode original = start();
        ObjectNode source = object(original, "/snapshot/plan/source").deepCopy();
        ((ArrayNode) source.get("columns")).remove(2);
        JsonNode config = original.at("/snapshot/definition/nodes/0/config").deepCopy();
        JsonNode references = original.at("/snapshot/connections").deepCopy();
        JsonNode credentials = original.get("connections").deepCopy();
        ObjectNode frame = chainFrame();
        object(frame, "/snapshot").put("capabilityVersion", "jdbc-chain-v1").set("connections", references);
        object(frame, "/snapshot/plan").set("source", source);
        sourceNode(frame).put("kind", "JDBC_SOURCE").set("config", config);
        frame.remove("file"); frame.set("connections", credentials);
        return rehash(frame);
    }

    private static ObjectNode httpFrame() {
        ObjectNode frame = chainFrame();
        object(frame, "/snapshot").put("capabilityVersion", "http-chain-v1");
        ObjectNode config = sourceNode(frame).put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", "https://api.example.test/rows").put("format", "JSON_ARRAY").put("maxBytes", 4096);
        config.set("fields", defaultFields());
        ArrayNode origins = WorkerJson.JSON.createArrayNode().add("https://api.example.test/");
        String hash = WorkerJson.snapshotHash(origins);
        ObjectNode source = object(frame, "/snapshot/plan").putObject("source").put("nodeId", "read")
                .put("url", "https://api.example.test/rows").put("origin", "https://api.example.test/")
                .put("policyId", "http-public-v1").put("policyHash", hash).put("format", "JSON_ARRAY").put("maxBytes", 4096);
        source.set("fields", defaultFields());
        frame.remove("file");
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", hash).set("allowedOrigins", origins);
        return rehash(frame);
    }

    private static ObjectNode object(ObjectNode frame, String path) { return (ObjectNode) frame.at(path); }

    private static ObjectNode chainFrame() {
        return fileChainFrame(start(), "/synthetic/owned/assets", "[]", "JSON_ARRAY", defaultFields());
    }

    private static ObjectNode sourceNode(ObjectNode frame) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) if (node.get("id").textValue().equals("read")) return (ObjectNode) node;
        throw new AssertionError("missing source fixture");
    }
}
