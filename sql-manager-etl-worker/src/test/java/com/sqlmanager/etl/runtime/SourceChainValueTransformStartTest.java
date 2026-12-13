package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.fileChainFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.line;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.rehash;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.sealForWorker;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.start;
import static org.junit.jupiter.api.Assertions.*;

/** New HTTP/JDBC chain START routes reuse the frozen JDBC sink and its existing mappings. */
class SourceChainValueTransformStartTest {
    private static final BigDecimal NEGATIVE_AMOUNT = new BigDecimal("-3.50000000");
    private static KeyPair handshake;
    private static ObjectNode hello;

    @BeforeAll
    static void prepareHandshake() throws Exception {
        handshake = WorkerStart.newHandshakeKeyPair();
        hello = WorkerStart.hello(handshake.getPublic());
    }

    @TestFactory
    Stream<DynamicTest> v2ParsesPlainAndSealedStartAndExecutesEveryOperatorMode() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            for (OperatorMode mode : OperatorMode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint + " v2 accepts " + mode, () -> {
                    ObjectNode frame = frame(endpoint, mode);
                    assertAccepted(frame, endpoint);
                    assertExecutable(frame, endpoint, mode);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> v1RejectsWellTypedValueOperatorsAfterDowngradeWithARecomputedHash() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            for (OperatorMode mode : OperatorMode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint + " v1 rejects " + mode, () -> {
                    ObjectNode frame = frame(endpoint, mode);
                    assertAccepted(frame, endpoint);
                    assertExecutable(frame, endpoint, mode);
                    object(frame, "/snapshot").put("capabilityVersion", endpoint.capability(1));
                    rehash(frame);
                    assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
                    assertThrows(IOException.class, () -> ChainSnapshotSupport.graph(frame.get("snapshot"), endpoint.sourceKind));
                    assertThrows(IOException.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
                    ObjectNode sealed = sealForWorker(frame, hello);
                    assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
                }));
            }
        }
        return tests.stream();
    }

    private static ObjectNode frame(Endpoint endpoint, OperatorMode mode) {
        ArrayNode fields = defaultFields();
        if (mode.string) fields.addObject().put("name", "label").put("type", "STRING")
                .put("nullable", true).put("maxLength", 32);
        ObjectNode frame = fileChainFrame(start(), "/synthetic/source-chain", "[]", "JSON_ARRAY", fields);
        ObjectNode snapshot = object(frame, "/snapshot");
        ObjectNode plan = object(frame, "/snapshot/plan");
        snapshot.put("capabilityVersion", endpoint.capability(2));
        ObjectNode sourceNode = node(frame, plan.at("/source/nodeId").asText());

        if (endpoint == Endpoint.JDBC) {
            ObjectNode jdbc = start();
            ObjectNode source = object(jdbc, "/snapshot/plan/source").deepCopy();
            source.put("whereCondition", "");
            ArrayNode columns = (ArrayNode) source.get("columns");
            columns.remove(2);
            if (mode.string) RuntimeTestSupport.column(columns, "label", Types.VARCHAR, "VARCHAR", 32, 0, true, "STRING");
            ObjectNode config = object(jdbc, "/snapshot/definition/nodes/0/config").deepCopy();
            config.put("whereCondition", "");
            sourceNode.put("kind", endpoint.sourceKind).set("config", config);
            plan.set("source", source);
            snapshot.set("connections", jdbc.at("/snapshot/connections").deepCopy());
            frame.set("connections", jdbc.get("connections").deepCopy());
        } else {
            ObjectNode config = sourceNode.put("kind", endpoint.sourceKind).putObject("config")
                    .put("url", HttpFileOutputTestSupport.URL).put("format", "JSON_ARRAY")
                    .put("maxBytes", 4096).put("maxPages", 2);
            config.set("fields", fields.deepCopy());
            ArrayNode origins = WorkerJson.JSON.createArrayNode().add(HttpFileOutputTestSupport.ORIGIN);
            String policyHash = WorkerJson.snapshotHash(origins);
            plan.putObject("source").put("nodeId", sourceNode.path("id").asText())
                    .put("url", HttpFileOutputTestSupport.URL).put("origin", HttpFileOutputTestSupport.ORIGIN)
                    .put("policyId", "http-public-v1").put("policyHash", policyHash)
                    .put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2)
                    .set("fields", fields.deepCopy());
            frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash)
                    .set("allowedOrigins", origins);
        }
        frame.remove("file");

        ArrayNode original = ((ArrayNode) plan.get("steps")).deepCopy();
        ArrayNode steps = plan.putArray("steps");
        if (mode.string) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "label").put("action", "TRIM");
            addOperator(frame, steps, "value_string", "STRING", config, fields);
        }
        steps.addAll(original);
        if (mode.number) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "total").put("action", "ABS")
                    .put("roundingMode", "UNNECESSARY");
            addOperator(frame, steps, "value_number", "NUMBER", config, (ArrayNode) plan.get("outputFields"));
        }
        rebuildEdges(frame);
        return rehash(frame);
    }

    private static void addOperator(ObjectNode frame, ArrayNode steps, String id, String kind, ObjectNode config, ArrayNode fields) {
        ((ArrayNode) frame.at("/snapshot/definition/nodes")).addObject().put("id", id).put("kind", kind)
                .set("config", config.deepCopy());
        ObjectNode step = steps.addObject().put("nodeId", id).put("kind", kind);
        step.set("config", config.deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", fields.deepCopy());
    }

    private static void rebuildEdges(ObjectNode frame) {
        List<String> ids = new ArrayList<>();
        ids.add(frame.at("/snapshot/plan/source/nodeId").asText());
        for (JsonNode step : frame.at("/snapshot/plan/steps")) ids.add(step.path("nodeId").asText());
        ids.add(frame.at("/snapshot/plan/sink/nodeId").asText());
        ArrayNode edges = (ArrayNode) frame.at("/snapshot/definition/edges");
        edges.removeAll();
        for (int i = 1; i < ids.size(); i++) {
            edges.addObject().put("id", "value-e" + i).put("source", ids.get(i - 1)).put("sourcePort", "out")
                    .put("target", ids.get(i)).put("targetPort", "in");
        }
    }

    private static void assertAccepted(ObjectNode frame, Endpoint endpoint) throws Exception {
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
        assertDispatch(WorkerStart.parse(WorkerJson.parse(line(frame))), frame, endpoint);
        ObjectNode sealed = sealForWorker(frame, hello);
        assertFalse(sealed.has("connections"));
        assertDispatch(WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()), frame, endpoint);
    }

    private static void assertDispatch(WorkerStart parsed, ObjectNode frame, Endpoint endpoint) throws Exception {
        assertNull(parsed.plan);
        assertNull(parsed.filePlan);
        assertNull(parsed.fileDagPlan);
        assertNull(parsed.fileOutputPlan);
        assertNull(parsed.jdbcFileOutputPlan);
        assertNull(parsed.fileRoot);
        assertNull(parsed.fileOutputRoot);
        assertNull(parsed.jdbcFileOutputRoot);
        assertEquals(endpoint.connections, parsed.connections.keySet());
        assertEquals(frame.path("runId").asText(), parsed.runId);
        assertEquals(frame.path("generation").asLong(), parsed.generation);
        assertEquals(frame.path("nonce").asText(), parsed.nonce);
        assertEquals(frame.path("snapshotHash").asText(), parsed.snapshotHash);

        RecordJdbcPlan records;
        if (endpoint == Endpoint.JDBC) {
            assertNotNull(parsed.jdbcChainPlan);
            assertNull(parsed.httpPlan);
            assertNull(parsed.httpPolicy);
            assertEquals(endpoint.connections, parsed.jdbcChainPlan.connectionHashes.keySet());
            assertEquals(frame.at("/snapshot/plan/steps/0/inputFields"), JdbcChainSnapshotPlan.fields(parsed.jdbcChainPlan.source));
            records = parsed.jdbcChainPlan.records;
        } else {
            assertNotNull(parsed.httpPlan);
            assertNull(parsed.jdbcChainPlan);
            assertNotNull(parsed.httpPolicy);
            assertEquals(endpoint.connections, parsed.httpPlan.connectionHashes.keySet());
            records = parsed.httpPlan.records;
        }
        assertEquals(List.of("row_id", "total"), records.sourceSchema().fields().stream().map(field -> field.name()).toList());
        assertEquals(List.of("row_id", "total"), records.mappings().stream().map(mapping -> mapping.source()).toList());
        assertEquals(List.of("row_id", "total"), records.mappings().stream().map(mapping -> mapping.target()).toList());
    }

    private static void assertExecutable(ObjectNode frame, Endpoint endpoint, OperatorMode mode) throws Exception {
        ArrayNode fields = (ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields");
        ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
        TransformChain transform = ChainSnapshotSupport.transform(
                ChainSnapshotSupport.graph(frame.get("snapshot"), endpoint.sourceKind), frame.at("/snapshot/plan"), fields);
        List<Object> values = new ArrayList<>(List.of(2L, NEGATIVE_AMOUNT));
        if (mode.string) values.add("  HeLLo  ");
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), values);
        TypedRecord output = transform.apply(input);
        assertNotNull(output);
        assertEquals(2L, output.get("row_id"));
        assertEquals(mode.number ? new BigDecimal("3.50000000") : NEGATIVE_AMOUNT, output.get("total"));
        assertEquals(NEGATIVE_AMOUNT, input.get("amount"));
        if (mode.string) {
            // The existing MAP projects label away. Check its STRING result before that projection.
            ArrayNode prefix = WorkerJson.JSON.createArrayNode().add(steps.get(0).deepCopy());
            TypedRecord cleaned = TransformChain.compile(fields, prefix, 65_536).apply(input);
            assertNotNull(cleaned);
            assertEquals("HeLLo", cleaned.get("label"));
            assertEquals("  HeLLo  ", input.get("label"));
        }
    }

    private static ObjectNode node(ObjectNode frame, String id) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        throw new AssertionError("Missing fixture node " + id);
    }

    private static ObjectNode object(JsonNode node, String pointer) {
        return (ObjectNode) node.at(pointer);
    }

    private enum OperatorMode {
        STRING_ONLY(true, false), NUMBER_ONLY(false, true), MIXED(true, true);

        private final boolean string;
        private final boolean number;

        OperatorMode(boolean string, boolean number) {
            this.string = string;
            this.number = number;
        }
    }

    private enum Endpoint {
        HTTP("HTTP_SOURCE", "http-chain", Set.of(2L)),
        JDBC("JDBC_SOURCE", "jdbc-chain", Set.of(1L, 2L));

        private final String sourceKind;
        private final String capabilityPrefix;
        private final Set<Long> connections;

        Endpoint(String sourceKind, String capabilityPrefix, Set<Long> connections) {
            this.sourceKind = sourceKind;
            this.capabilityPrefix = capabilityPrefix;
            this.connections = connections;
        }

        String capability(int version) {
            return capabilityPrefix + "-v" + version;
        }
    }
}
