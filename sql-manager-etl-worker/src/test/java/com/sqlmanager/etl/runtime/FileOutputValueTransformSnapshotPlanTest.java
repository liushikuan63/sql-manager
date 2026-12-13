package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.core.RecordSchema;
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

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.line;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.sealForWorker;
import static org.junit.jupiter.api.Assertions.*;

/** Strict START coverage for value transforms across every source and file output format. */
class FileOutputValueTransformSnapshotPlanTest {
    private static final List<String> FORMATS = List.of("CSV", "JSON_ARRAY", "NDJSON");
    private static final BigDecimal NEGATIVE_AMOUNT = new BigDecimal("-3.50000000");
    private static final BigDecimal POSITIVE_AMOUNT = new BigDecimal("3.50000000");
    private static final String RAW_LABEL = "  HeLLo  ";
    private static KeyPair handshake;
    private static ObjectNode hello;

    @BeforeAll
    static void prepareHandshake() throws Exception {
        handshake = WorkerStart.newHandshakeKeyPair();
        hello = WorkerStart.hello(handshake.getPublic());
    }

    @TestFactory
    Stream<DynamicTest> newCapabilitiesParsePlainAndSealedStartAndExecuteEveryOperatorMode() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (OperatorMode mode : OperatorMode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint.label() + " " + mode, () -> {
                    ObjectNode frame = valueTransformFrame(endpoint, mode);
                    assertPlainAndSealedAccepted(frame, endpoint, mode);
                    assertTransformResult(frame, mode);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> newCapabilitiesRequireAtLeastOneValueOperatorAfterRebinding() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            tests.add(DynamicTest.dynamicTest(endpoint.label() + " requires STRING or NUMBER", () -> {
                ObjectNode frame = endpoint.baseline();
                assertPlainAndSealedAccepted(frame, endpoint, null);
                object(frame, "/snapshot").put("capabilityVersion", endpoint.capability(true));
                rebind(frame);
                assertPlainAndSealedRejected(frame, endpoint);
            }));
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> oldCapabilitiesRejectWellTypedNewOperatorsAfterDowngrade() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (OperatorMode mode : OperatorMode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint.label() + " rejects downgraded " + mode, () -> {
                    ObjectNode frame = valueTransformFrame(endpoint, mode);
                    assertPlainAndSealedAccepted(frame, endpoint, mode);
                    assertTransformResult(frame, mode);
                    object(frame, "/snapshot").put("capabilityVersion", endpoint.capability(false));
                    rebind(frame);
                    assertPlainAndSealedRejected(frame, endpoint);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> newCapabilitiesRemainBoundToSourceAndOutputFormat() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            Endpoint wrongSource = new Endpoint(endpoint.source().next(), endpoint.format());
            String otherFormat = "CSV".equals(endpoint.format()) ? "JSON_ARRAY" : "CSV";
            Endpoint wrongFormat = new Endpoint(endpoint.source(), otherFormat);
            for (Endpoint replacement : List.of(wrongSource, wrongFormat)) {
                tests.add(DynamicTest.dynamicTest(endpoint.label() + " rejects " + replacement.capability(true), () -> {
                    ObjectNode frame = valueTransformFrame(endpoint, OperatorMode.MIXED);
                    assertPlainAndSealedAccepted(frame, endpoint, OperatorMode.MIXED);
                    object(frame, "/snapshot").put("capabilityVersion", replacement.capability(true));
                    rebind(frame);
                    assertPlainAndSealedRejected(frame, endpoint);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> validSynchronizedPlanChangesRequireAFreshSeal() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            tests.add(DynamicTest.dynamicTest(endpoint.label() + " rejects stale sealed identity", () -> {
                ObjectNode frame = valueTransformFrame(endpoint, OperatorMode.MIXED);
                assertPlainAndSealedAccepted(frame, endpoint, OperatorMode.MIXED);
                ObjectNode originalSeal = sealForWorker(frame, hello);

                ObjectNode changed = frame.deepCopy();
                object(node(changed, "value_number"), "/config/fields/0").put("roundingMode", "HALF_UP");
                object(step(changed, "value_number"), "/config/fields/0").put("roundingMode", "HALF_UP");
                rebind(changed);
                assertNotEquals(frame.get("snapshotHash"), changed.get("snapshotHash"));
                assertNotEquals(frame.at("/output/artifactId"), changed.at("/output/artifactId"));
                assertPlainAndSealedAccepted(changed, endpoint, OperatorMode.MIXED);
                assertTransformResult(changed, OperatorMode.MIXED);

                ObjectNode staleSeal = originalSeal.deepCopy();
                staleSeal.set("snapshot", changed.get("snapshot").deepCopy());
                staleSeal.set("snapshotHash", changed.get("snapshotHash").deepCopy());
                staleSeal.set("output", changed.get("output").deepCopy());
                assertOuterBinding(staleSeal);
                assertThrows(IOException.class, () -> WorkerStart.parseSealed(staleSeal, handshake.getPrivate()));
            }));
        }
        return tests.stream();
    }

    private static ObjectNode valueTransformFrame(Endpoint endpoint, OperatorMode mode) {
        ObjectNode frame = endpoint.baseline();
        ObjectNode snapshot = object(frame, "/snapshot");
        ObjectNode plan = object(frame, "/snapshot/plan");
        ArrayNode steps = (ArrayNode) plan.get("steps");
        assertEquals("MAP", steps.get(0).path("kind").asText());

        if (mode.string) addProjectedLabel(frame, endpoint);
        ArrayNode outputFields = (ArrayNode) plan.get("outputFields");
        if (mode.string) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "cleaned_label").put("action", "TRIM");
            appendOperator(frame, "value_string", "STRING", config, outputFields);
        }
        if (mode.number) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "total").put("action", "ABS")
                    .put("roundingMode", "UNNECESSARY");
            appendOperator(frame, "value_number", "NUMBER", config, outputFields);
        }

        snapshot.put("capabilityVersion", endpoint.capability(true));
        rebuildEdges(frame);
        return rebind(frame);
    }

    private static void addProjectedLabel(ObjectNode frame, Endpoint endpoint) {
        ObjectNode plan = object(frame, "/snapshot/plan");
        ArrayNode steps = (ArrayNode) plan.get("steps");
        ObjectNode map = (ObjectNode) steps.get(0);
        ObjectNode sourceLabel = labelField("label");
        ObjectNode outputLabel = labelField("cleaned_label");

        if (endpoint.source() == Source.JDBC) {
            RuntimeTestSupport.column((ArrayNode) frame.at("/snapshot/plan/source/columns"),
                    "label", Types.VARCHAR, "VARCHAR", 32, 0, true, "STRING");
        } else {
            ((ArrayNode) frame.at("/snapshot/plan/source/fields")).add(sourceLabel.deepCopy());
            ((ArrayNode) node(frame, frame.at("/snapshot/plan/source/nodeId").asText())
                    .at("/config/fields")).add(sourceLabel.deepCopy());
        }

        ((ArrayNode) map.get("inputFields")).add(sourceLabel.deepCopy());
        ((ArrayNode) map.get("outputFields")).add(outputLabel.deepCopy());
        ((ArrayNode) map.at("/config/mappings")).addObject().put("source", "label").put("target", "cleaned_label");
        node(frame, map.path("nodeId").asText()).set("config", map.get("config").deepCopy());
        for (int i = 1; i < steps.size(); i++) {
            ((ArrayNode) steps.get(i).get("inputFields")).add(outputLabel.deepCopy());
            ((ArrayNode) steps.get(i).get("outputFields")).add(outputLabel.deepCopy());
        }
        ((ArrayNode) plan.get("outputFields")).add(outputLabel.deepCopy());
        ((ArrayNode) plan.get("mappings")).addObject().put("source", "cleaned_label").put("target", "cleaned_label");
    }

    private static ObjectNode labelField(String name) {
        return WorkerJson.JSON.createObjectNode().put("name", name).put("type", "STRING")
                .put("nullable", true).put("maxLength", 32);
    }

    private static void appendOperator(ObjectNode frame, String id, String kind, ObjectNode config, ArrayNode fields) {
        ((ArrayNode) frame.at("/snapshot/definition/nodes")).addObject().put("id", id).put("kind", kind)
                .set("config", config.deepCopy());
        ObjectNode step = ((ArrayNode) frame.at("/snapshot/plan/steps")).addObject().put("nodeId", id).put("kind", kind);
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

    private static ObjectNode rebind(ObjectNode frame) {
        return HttpFileOutputTestSupport.rebind(frame);
    }

    private static void assertOuterBinding(ObjectNode frame) {
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
        assertEquals(WorkerJson.hash("file-artifact-v1\n" + frame.path("runId").asText() + "\n"
                        + frame.path("generation").asLong() + "\n" + frame.path("snapshotHash").asText()
                        + "\n" + frame.at("/snapshot/plan/sink/nodeId").asText()),
                frame.at("/output/artifactId").asText());
    }

    private static void assertPlainAndSealedAccepted(ObjectNode frame, Endpoint endpoint, OperatorMode mode) throws Exception {
        assertOuterBinding(frame);
        WorkerStart plain = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertDispatchAndBinding(plain, frame, endpoint, mode);
        ObjectNode sealed = sealForWorker(frame, hello);
        assertFalse(sealed.has("connections"));
        assertTrue(sealed.has("sealedConnections"));
        WorkerStart parsed = WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate());
        assertDispatchAndBinding(parsed, frame, endpoint, mode);
    }

    private static void assertDispatchAndBinding(WorkerStart parsed, ObjectNode frame, Endpoint endpoint, OperatorMode mode) {
        boolean jdbc = endpoint.source() == Source.JDBC;
        boolean http = endpoint.source() == Source.HTTP;
        assertNull(parsed.plan);
        assertNull(parsed.filePlan);
        assertNull(parsed.httpPlan);
        assertNull(parsed.jdbcChainPlan);
        assertNull(parsed.fileDagPlan);
        assertNull(parsed.fileDagRoots);
        assertEquals(frame.path("runId").asText(), parsed.runId);
        assertEquals(frame.path("generation").asLong(), parsed.generation);
        assertEquals(frame.path("nonce").asText(), parsed.nonce);
        assertEquals(frame.path("snapshotHash").asText(), parsed.snapshotHash);
        assertEquals(jdbc ? Set.of(1L) : Set.of(), parsed.connections.keySet());
        assertEquals(http, parsed.httpPolicy != null);
        assertEquals(endpoint.source() == Source.FILE, parsed.fileRoot != null);

        List<String> expectedInput = mode != null && mode.string
                ? List.of("id", "amount", "label") : List.of("id", "amount");
        List<String> expectedOutput = mode != null && mode.string
                ? List.of("row_id", "total", "cleaned_label") : List.of("row_id", "total");
        if (jdbc) {
            assertNull(parsed.fileOutputPlan);
            assertNull(parsed.fileOutputRoot);
            assertNull(parsed.fileOutputArtifactId);
            assertNotNull(parsed.jdbcFileOutputPlan);
            JdbcFileOutputSnapshotPlan plan = parsed.jdbcFileOutputPlan;
            assertEquals(FileOutputFormat.valueOf(endpoint.format()), plan.outputFormat);
            assertEquals(expectedInput, fieldNames(plan.sourceSchema));
            assertEquals(expectedOutput, fieldNames(plan.outputSchema));
            assertEquals(Set.of(1L), plan.connectionHashes.keySet());
            assertEquals(1L, plan.source.connectionId);
            assertEquals(frame.at("/snapshot/plan/source/configurationHash").asText(), plan.source.configurationHash);
            assertEquals(frame.at("/output/root").asText(), parsed.jdbcFileOutputRoot);
            assertEquals(frame.at("/output/artifactId").asText(), parsed.jdbcFileOutputArtifactId);
        } else {
            assertNull(parsed.jdbcFileOutputPlan);
            assertNull(parsed.jdbcFileOutputRoot);
            assertNull(parsed.jdbcFileOutputArtifactId);
            assertNotNull(parsed.fileOutputPlan);
            FileOutputSnapshotPlan plan = parsed.fileOutputPlan;
            assertEquals(http, plan.isHttpSource());
            assertEquals(FileOutputFormat.valueOf(endpoint.format()), plan.outputFormat);
            assertEquals(expectedInput, fieldNames(plan.sourceSchema));
            assertEquals(expectedOutput, fieldNames(plan.outputSchema));
            assertEquals(frame.at("/output/root").asText(), parsed.fileOutputRoot);
            assertEquals(frame.at("/output/artifactId").asText(), parsed.fileOutputArtifactId);
            if (http) assertNull(plan.assetId);
            else assertEquals(frame.at("/file/assetId").asText(), plan.assetId);
        }
    }

    private static List<String> fieldNames(RecordSchema schema) {
        return schema.fields().stream().map(field -> field.name()).toList();
    }

    private static void assertTransformResult(ObjectNode frame, OperatorMode mode) throws Exception {
        ArrayNode inputFields = (ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields");
        ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
        TransformChain transform = TransformChain.compile(inputFields, steps, 65_536);
        assertEquals(frame.at("/snapshot/plan/outputFields"), transform.outputFields());
        RecordSchema schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(inputFields));
        List<Object> values = new ArrayList<>(List.of(2L, NEGATIVE_AMOUNT));
        if (mode.string) values.add(RAW_LABEL);
        TypedRecord input = new TypedRecord(schema, values);
        TypedRecord output = transform.apply(input);
        assertNotNull(output);
        assertEquals(2L, output.get("row_id"));
        assertEquals(mode.number ? POSITIVE_AMOUNT : NEGATIVE_AMOUNT, output.get("total"));
        assertEquals(NEGATIVE_AMOUNT, input.get("amount"));
        if (mode.string) {
            assertEquals("HeLLo", output.get("cleaned_label"));
            assertEquals(RAW_LABEL, input.get("label"));
            values.set(2, null);
            TypedRecord nullLabel = new TypedRecord(schema, values);
            TypedRecord nullOutput = transform.apply(nullLabel);
            assertNotNull(nullOutput);
            assertNull(nullOutput.get("cleaned_label"));
        }
    }

    private static void assertPlainAndSealedRejected(ObjectNode frame, Endpoint endpoint) throws Exception {
        assertOuterBinding(frame);
        if (endpoint.source() == Source.JDBC) {
            assertThrows(IOException.class, () -> JdbcFileOutputSnapshotPlan.parse(frame.get("snapshot")));
        } else {
            assertThrows(IOException.class, () -> FileOutputSnapshotPlan.parse(frame.get("snapshot")));
        }
        assertThrows(IOException.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
        ObjectNode sealed = sealForWorker(frame, hello);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
    }

    private static ObjectNode node(ObjectNode frame, String id) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        throw new AssertionError("Missing fixture node " + id);
    }

    private static ObjectNode step(ObjectNode frame, String id) {
        for (JsonNode step : frame.at("/snapshot/plan/steps")) {
            if (id.equals(step.path("nodeId").asText())) return (ObjectNode) step;
        }
        throw new AssertionError("Missing fixture step " + id);
    }

    private static ObjectNode object(JsonNode node, String pointer) {
        return (ObjectNode) node.at(pointer);
    }

    private static List<Endpoint> endpoints() {
        List<Endpoint> endpoints = new ArrayList<>();
        for (Source source : Source.values()) {
            for (String format : FORMATS) endpoints.add(new Endpoint(source, format));
        }
        return endpoints;
    }

    private enum Source {
        FILE("file-output"), HTTP("http-file-output"), JDBC("jdbc-file-output");

        private final String capabilityPrefix;

        Source(String capabilityPrefix) {
            this.capabilityPrefix = capabilityPrefix;
        }

        Source next() {
            return switch (this) {
                case FILE -> HTTP;
                case HTTP -> JDBC;
                case JDBC -> FILE;
            };
        }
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

    private record Endpoint(Source source, String format) {
        String label() {
            return source + " to " + format;
        }

        String capability(boolean valueTransforms) {
            int version = "NDJSON".equals(format) ? 7 : "CSV".equals(format) ? 1 : 2;
            if (valueTransforms) version += "NDJSON".equals(format) ? 1 : 2;
            return source.capabilityPrefix + "-v" + version;
        }

        ObjectNode baseline() {
            ObjectNode frame = switch (source) {
                case FILE -> FileOutputTestSupport.output(FileOutputTestSupport.startFrame(), format);
                case HTTP -> HttpFileOutputTestSupport.startFrame(format);
                case JDBC -> JdbcFileOutputTestSupport.startFrame(format);
            };
            if (source == Source.JDBC) {
                node(frame, frame.at("/snapshot/plan/source/nodeId").asText()).with("config").put("whereCondition", "");
                object(frame, "/snapshot/plan/source").put("whereCondition", "");
            }
            return rebind(frame);
        }
    }
}
