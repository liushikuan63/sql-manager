package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.security.KeyPair;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.line;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.sealForWorker;
import static org.junit.jupiter.api.Assertions.*;

/** START contracts and in-memory execution only. No JDBC, HTTP, or native file publication is opened. */
@Timeout(20)
class AdvancedCapabilityStartTest {
    private static final int BUDGET = 65_536;
    private static final BigDecimal NEGATIVE_AMOUNT = new BigDecimal("-3.50000000");
    private static final BigDecimal POSITIVE_AMOUNT = new BigDecimal("3.50000000");
    private static final String LABEL = "A\ud83d\ude00BC";
    private static final LocalDate DAY = LocalDate.parse("2024-02-28");
    private static KeyPair handshake;
    private static ObjectNode hello;

    @BeforeAll
    static void prepareHandshake() throws Exception {
        handshake = WorkerStart.newHandshakeKeyPair();
        hello = WorkerStart.hello(handshake.getPublic());
    }

    @TestFactory
    Stream<DynamicTest> allCapabilitiesAcceptEachOperatorAloneAndInCombinationInPlainAndSealedStarts() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            for (Mode mode : Mode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint.modern + " accepts " + mode, () -> {
                    ObjectNode frame = frame(endpoint, mode, true);
                    assertAccepted(frame, endpoint);
                    assertTransformResult(frame, endpoint, mode);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> priorCapabilitiesAcceptTheSameSchemasWithoutAdvancedOperatorsAndRejectTheirAddition() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            for (Mode mode : Mode.values()) {
                tests.add(DynamicTest.dynamicTest(endpoint.legacy + " isolates " + mode, () -> {
                    // NUMBER satisfies the prior capability's required value-operator contract.
                    ObjectNode legacy = frame(endpoint, mode, false);
                    assertAccepted(legacy, endpoint);
                    ObjectNode advanced = frame(endpoint, mode, true);
                    assertAccepted(advanced, endpoint);
                    assertEquals(legacy.at("/snapshot/plan/steps/0/inputFields"), advanced.at("/snapshot/plan/steps/0/inputFields"));
                    object(advanced, "/snapshot").put("capabilityVersion", endpoint.legacy);
                    rebind(advanced);
                    assertRejected(advanced, endpoint);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> everyAdvancedCapabilityRequiresAtLeastOneAdvancedOperatorEvenWhenNumberIsPresent() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            tests.add(DynamicTest.dynamicTest(endpoint.modern + " requires TEXT DATE or ASSERT", () -> {
                ObjectNode frame = frame(endpoint, Mode.MIXED, false);
                assertAccepted(frame, endpoint);
                object(frame, "/snapshot").put("capabilityVersion", endpoint.modern);
                rebind(frame);
                assertRejected(frame, endpoint);
            }));
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> advancedCapabilitiesRemainBoundToTheirSourceAndFileOutputFormat() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            List<Endpoint> mismatches = new ArrayList<>();
            mismatches.add(endpoint.withSource(endpoint.source.next()));
            if (endpoint.fileOutput()) mismatches.add(endpoint.withFormat("CSV".equals(endpoint.format) ? "JSON_ARRAY" : "CSV"));
            for (Endpoint mismatch : mismatches) {
                tests.add(DynamicTest.dynamicTest(endpoint.modern + " rejects " + mismatch.modern, () -> {
                    ObjectNode frame = frame(endpoint, Mode.MIXED, true);
                    assertAccepted(frame, endpoint);
                    object(frame, "/snapshot").put("capabilityVersion", mismatch.modern);
                    rebind(frame);
                    assertRejected(frame, endpoint);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> synchronizedValidChangesRequireAFreshSealForAllNineCapabilities() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            tests.add(DynamicTest.dynamicTest(endpoint.modern + " rejects a stale credential seal", () -> {
                ObjectNode frame = frame(endpoint, Mode.MIXED, true);
                assertAccepted(frame, endpoint);
                ObjectNode originalSeal = sealForWorker(frame, hello);
                ObjectNode changed = frame.deepCopy();
                object(node(changed, "advanced_text"), "/config/fields/0").put("length", 1);
                object(step(changed, "advanced_text"), "/config/fields/0").put("length", 1);
                rebind(changed);
                assertNotEquals(frame.get("snapshotHash"), changed.get("snapshotHash"));
                if (endpoint.fileOutput()) assertNotEquals(frame.at("/output/artifactId"), changed.at("/output/artifactId"));
                assertAccepted(changed, endpoint);
                ObjectNode stale = originalSeal.deepCopy();
                stale.set("snapshot", changed.get("snapshot").deepCopy());
                stale.set("snapshotHash", changed.get("snapshotHash").deepCopy());
                if (endpoint.fileOutput()) stale.set("output", changed.get("output").deepCopy());
                assertOuterBinding(stale);
                assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(stale)), handshake.getPrivate()));
            }));
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> allNineCapabilitiesRejectForgedTextOutputMetadataWithFreshOuterBindings() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Endpoint endpoint : Endpoint.values()) {
            tests.add(DynamicTest.dynamicTest(endpoint.modern + " checks every frozen output schema", () -> {
                ObjectNode frame = frame(endpoint, Mode.TEXT_ONLY, true);
                assertAccepted(frame, endpoint);
                object(step(frame, "advanced_text"), "/outputFields/2").put("maxLength", 31);
                rebind(frame);
                assertRejected(frame, endpoint);
            }));
        }
        return tests.stream();
    }

    /** Share valid frozen START fixtures with the isolated quality-contract tests. */
    static ObjectNode frameForQualityContract(String sourceKind, String format) {
        for (Endpoint endpoint : Endpoint.values()) {
            if (endpoint.source.kind.equals(sourceKind) && java.util.Objects.equals(endpoint.format, format)) {
                return frame(endpoint, Mode.ASSERT_ONLY, true);
            }
        }
        throw new AssertionError("Missing quality endpoint");
    }

    private static ObjectNode frame(Endpoint endpoint, Mode mode, boolean advanced) {
        ObjectNode frame = endpoint.baseline();
        ObjectNode plan = object(frame, "/snapshot/plan");
        ArrayNode fields = (ArrayNode) plan.at("/steps/0/inputFields");
        if (mode.text) addSourceField(frame, endpoint, fields,
                WorkerJson.JSON.createObjectNode().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 32));
        if (mode.date) addSourceField(frame, endpoint, fields,
                WorkerJson.JSON.createObjectNode().put("name", "day").put("type", "DATE").put("nullable", true));
        ArrayNode original = ((ArrayNode) plan.get("steps")).deepCopy();
        ArrayNode steps = plan.putArray("steps");
        if (advanced && mode.text) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "label").put("action", "SUBSTRING").put("start", 1).put("length", 2);
            addOperator(frame, steps, "advanced_text", "TEXT", config, fields);
        }
        if (advanced && mode.date) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putArray("fields").addObject().put("name", "day").put("action", "ADD").put("unit", "DAYS").put("amount", 1);
            addOperator(frame, steps, "advanced_date", "DATE", config, fields);
        }
        if (advanced && mode.assertion) {
            ObjectNode config = WorkerJson.JSON.createObjectNode();
            config.putObject("predicate").put("op", "GE").put("field", "id").put("value", 2);
            addOperator(frame, steps, "advanced_assert", "ASSERT", config, fields);
        }
        ObjectNode number = WorkerJson.JSON.createObjectNode();
        number.putArray("fields").addObject().put("name", "amount").put("action", "ABS").put("roundingMode", "UNNECESSARY");
        addOperator(frame, steps, "legacy_number", "NUMBER", number, fields);
        steps.addAll(original);
        object(frame, "/snapshot").put("capabilityVersion", advanced ? endpoint.modern : endpoint.legacy);
        rebuildEdges(frame);
        return rebind(frame);
    }

    private static void addSourceField(ObjectNode frame, Endpoint endpoint, ArrayNode inputFields, ObjectNode field) {
        inputFields.add(field.deepCopy());
        if (endpoint.source == Source.JDBC) {
            if (field.path("type").asText().equals("STRING")) {
                RuntimeTestSupport.column((ArrayNode) frame.at("/snapshot/plan/source/columns"),
                        field.path("name").asText(), Types.VARCHAR, "VARCHAR", 32, 0, true, "STRING");
            } else {
                RuntimeTestSupport.column((ArrayNode) frame.at("/snapshot/plan/source/columns"),
                        field.path("name").asText(), Types.DATE, "DATE", 10, 0, true, "DATE");
            }
        } else {
            ((ArrayNode) frame.at("/snapshot/plan/source/fields")).add(field.deepCopy());
            ((ArrayNode) node(frame, frame.at("/snapshot/plan/source/nodeId").asText()).at("/config/fields")).add(field.deepCopy());
        }
    }

    private static void addOperator(ObjectNode frame, ArrayNode steps, String id, String kind, ObjectNode config, ArrayNode fields) {
        ((ArrayNode) frame.at("/snapshot/definition/nodes")).addObject().put("id", id).put("kind", kind).set("config", config.deepCopy());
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
            edges.addObject().put("id", "advanced_e" + i).put("source", ids.get(i - 1)).put("sourcePort", "out")
                    .put("target", ids.get(i)).put("targetPort", "in");
        }
    }

    private static ObjectNode rebind(ObjectNode frame) {
        if (frame.has("output")) return HttpFileOutputTestSupport.rebind(frame);
        return RuntimeTestSupport.rehash(frame);
    }

    private static void assertOuterBinding(ObjectNode frame) {
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.path("snapshotHash").asText());
        if (frame.has("output")) {
            assertEquals(WorkerJson.hash("file-artifact-v1\n" + frame.path("runId").asText() + "\n"
                            + frame.path("generation").asLong() + "\n" + frame.path("snapshotHash").asText()
                            + "\n" + frame.at("/snapshot/plan/sink/nodeId").asText()), frame.at("/output/artifactId").asText());
        }
    }

    private static void assertAccepted(ObjectNode frame, Endpoint endpoint) throws Exception {
        assertOuterBinding(frame);
        assertDispatch(WorkerStart.parse(WorkerJson.parse(line(frame))), frame, endpoint);
        ObjectNode sealed = sealForWorker(frame, hello);
        assertFalse(sealed.has("connections"));
        assertTrue(sealed.has("sealedConnections"));
        assertDispatch(WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()), frame, endpoint);
    }

    private static void assertDispatch(WorkerStart parsed, ObjectNode frame, Endpoint endpoint) {
        assertNull(parsed.plan);
        assertNull(parsed.fileDagPlan);
        assertNull(parsed.fileDagRoots);
        assertEquals(endpoint.source == Source.FILE && !endpoint.fileOutput(), parsed.filePlan != null);
        assertEquals(endpoint.source == Source.HTTP && !endpoint.fileOutput(), parsed.httpPlan != null);
        assertEquals(endpoint.source == Source.JDBC && !endpoint.fileOutput(), parsed.jdbcChainPlan != null);
        assertEquals(endpoint.source != Source.JDBC && endpoint.fileOutput(), parsed.fileOutputPlan != null);
        assertEquals(endpoint.source == Source.JDBC && endpoint.fileOutput(), parsed.jdbcFileOutputPlan != null);
        assertEquals(endpoint.source == Source.FILE, parsed.fileRoot != null);
        assertEquals(endpoint.source == Source.HTTP, parsed.httpPolicy != null);
        assertEquals(endpoint.connections(), parsed.connections.keySet());
        assertEquals(frame.path("runId").asText(), parsed.runId);
        assertEquals(frame.path("generation").asLong(), parsed.generation);
        assertEquals(frame.path("nonce").asText(), parsed.nonce);
        assertEquals(frame.path("snapshotHash").asText(), parsed.snapshotHash);

        if (endpoint.fileOutput()) {
            if (endpoint.source == Source.JDBC) {
                assertEquals(FileOutputFormat.valueOf(endpoint.format), parsed.jdbcFileOutputPlan.outputFormat);
                assertEquals(List.of("row_id", "total"), names(parsed.jdbcFileOutputPlan.outputSchema));
                assertEquals(frame.at("/output/root").asText(), parsed.jdbcFileOutputRoot);
                assertEquals(frame.at("/output/artifactId").asText(), parsed.jdbcFileOutputArtifactId);
                assertNull(parsed.fileOutputRoot);
                assertNull(parsed.fileOutputArtifactId);
            } else {
                assertEquals(FileOutputFormat.valueOf(endpoint.format), parsed.fileOutputPlan.outputFormat);
                assertEquals(endpoint.source == Source.HTTP, parsed.fileOutputPlan.isHttpSource());
                assertEquals(List.of("row_id", "total"), names(parsed.fileOutputPlan.outputSchema));
                assertEquals(frame.at("/output/root").asText(), parsed.fileOutputRoot);
                assertEquals(frame.at("/output/artifactId").asText(), parsed.fileOutputArtifactId);
                assertNull(parsed.jdbcFileOutputRoot);
                assertNull(parsed.jdbcFileOutputArtifactId);
            }
        } else {
            RecordJdbcPlan records = switch (endpoint.source) {
                case FILE -> parsed.filePlan.records;
                case HTTP -> parsed.httpPlan.records;
                case JDBC -> parsed.jdbcChainPlan.records;
            };
            assertEquals(List.of("row_id", "total"), names(records.sourceSchema()));
            assertEquals(List.of("row_id", "total"), records.mappings().stream().map(mapping -> mapping.source()).toList());
            assertEquals(List.of("row_id", "total"), records.mappings().stream().map(mapping -> mapping.target()).toList());
            assertNull(parsed.fileOutputRoot);
            assertNull(parsed.fileOutputArtifactId);
            assertNull(parsed.jdbcFileOutputRoot);
            assertNull(parsed.jdbcFileOutputArtifactId);
        }
    }

    private static void assertRejected(ObjectNode frame, Endpoint endpoint) throws Exception {
        assertOuterBinding(frame);
        assertThrows(IOException.class, () -> {
            if (endpoint.fileOutput()) {
                if (endpoint.source == Source.JDBC) JdbcFileOutputSnapshotPlan.parse(frame.get("snapshot"));
                else FileOutputSnapshotPlan.parse(frame.get("snapshot"));
            } else {
                switch (endpoint.source) {
                    case FILE -> FileSnapshotPlan.parse(frame.get("snapshot"));
                    case HTTP -> HttpSnapshotPlan.parse(frame.get("snapshot"));
                    case JDBC -> JdbcChainSnapshotPlan.parse(frame.get("snapshot"));
                }
            }
        });
        assertThrows(IOException.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
        ObjectNode sealed = sealForWorker(frame, hello);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(WorkerJson.parse(line(sealed)), handshake.getPrivate()));
    }

    private static void assertTransformResult(ObjectNode frame, Endpoint endpoint, Mode mode) throws Exception {
        ArrayNode fields = (ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields");
        ArrayNode steps = (ArrayNode) frame.at("/snapshot/plan/steps");
        ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(frame.get("snapshot"), endpoint.source.kind,
                frame.at("/snapshot/capabilityVersion").asText(), endpoint.fileOutput() ? "FILE_SINK" : "JDBC_SINK");
        TransformChain chain = ChainSnapshotSupport.transform(graph, frame.at("/snapshot/plan"), fields);
        List<Object> values = new ArrayList<>(List.of(2L, NEGATIVE_AMOUNT));
        if (mode.text) values.add(LABEL);
        if (mode.date) values.add(DAY);
        RecordSchema schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields));
        TypedRecord input = new TypedRecord(schema, values);
        TypedRecord output = chain.apply(input);
        assertNotNull(output);
        assertEquals(2L, output.get("row_id"));
        assertEquals(POSITIVE_AMOUNT, output.get("total"));
        assertEquals(NEGATIVE_AMOUNT, input.get("amount"));

        // Inspect the new operators before the baseline MAP projects their fields away.
        ArrayNode prefix = WorkerJson.JSON.createArrayNode();
        for (JsonNode step : steps) {
            if (step.path("kind").asText().equals("MAP")) break;
            prefix.add(step.deepCopy());
        }
        TransformChain advanced = TransformChain.compile(fields, prefix, BUDGET);
        TypedRecord changed = advanced.apply(input);
        assertNotNull(changed);
        assertEquals(input.schema(), changed.schema());
        if (mode.text) {
            assertEquals("\ud83d\ude00B", changed.get("label"));
            assertEquals(LABEL, input.get("label"));
        }
        if (mode.date) {
            assertEquals(LocalDate.parse("2024-02-29"), changed.get("day"));
            assertEquals(DAY, input.get("day"));
        }
        if (mode.text || mode.date) {
            List<Object> nulls = new ArrayList<>(values);
            for (int index = 2; index < nulls.size(); index++) nulls.set(index, null);
            TypedRecord nullable = advanced.apply(new TypedRecord(schema, nulls));
            assertNotNull(nullable);
            if (mode.text) assertNull(nullable.get("label"));
            if (mode.date) assertNull(nullable.get("day"));
        }
        if (mode.assertion) {
            List<Object> rejected = new ArrayList<>(values);
            rejected.set(0, 1L);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> advanced.apply(new TypedRecord(schema, rejected)));
            assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        }
    }

    private static ObjectNode jdbcSinkBaseline(Source source) {
        String root = Path.of(System.getProperty("java.io.tmpdir"), "advanced-chain-input").toAbsolutePath().normalize().toString();
        ObjectNode frame = FileRuntimeTestSupport.fileChainFrame(RuntimeTestSupport.start(), root, "[]", "JSON_ARRAY", FileRuntimeTestSupport.defaultFields());
        if (source == Source.FILE) return frame;
        ObjectNode plan = object(frame, "/snapshot/plan");
        ObjectNode sourceNode = node(frame, plan.at("/source/nodeId").asText());
        if (source == Source.JDBC) {
            ObjectNode jdbc = RuntimeTestSupport.start();
            ObjectNode jdbcSource = object(jdbc, "/snapshot/plan/source").deepCopy();
            jdbcSource.put("whereCondition", "");
            ((ArrayNode) jdbcSource.get("columns")).remove(2);
            ObjectNode config = object(jdbc, "/snapshot/definition/nodes/0/config").deepCopy();
            config.put("whereCondition", "");
            sourceNode.put("kind", source.kind).set("config", config);
            plan.set("source", jdbcSource);
            object(frame, "/snapshot").set("connections", jdbc.at("/snapshot/connections").deepCopy());
            frame.set("connections", jdbc.get("connections").deepCopy());
        } else {
            ArrayNode fields = FileRuntimeTestSupport.defaultFields();
            ObjectNode config = sourceNode.put("kind", source.kind).putObject("config")
                    .put("url", HttpFileOutputTestSupport.URL).put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2);
            config.set("fields", fields.deepCopy());
            ArrayNode origins = WorkerJson.JSON.createArrayNode().add(HttpFileOutputTestSupport.ORIGIN);
            String policyHash = WorkerJson.snapshotHash(origins);
            plan.putObject("source").put("nodeId", sourceNode.path("id").asText())
                    .put("url", HttpFileOutputTestSupport.URL).put("origin", HttpFileOutputTestSupport.ORIGIN)
                    .put("policyId", "http-public-v1").put("policyHash", policyHash)
                    .put("format", "JSON_ARRAY").put("maxBytes", 4096).put("maxPages", 2).set("fields", fields.deepCopy());
            frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash).set("allowedOrigins", origins);
        }
        frame.remove("file");
        return frame;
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

    private static ObjectNode object(JsonNode node, String pointer) { return (ObjectNode) node.at(pointer); }
    private static List<String> names(RecordSchema schema) { return schema.fields().stream().map(field -> field.name()).toList(); }

    private enum Mode {
        TEXT_ONLY(true, false, false), DATE_ONLY(false, true, false), ASSERT_ONLY(false, false, true), MIXED(true, true, true);

        private final boolean text;
        private final boolean date;
        private final boolean assertion;

        Mode(boolean text, boolean date, boolean assertion) {
            this.text = text;
            this.date = date;
            this.assertion = assertion;
        }
    }

    private enum Source {
        FILE("FILE_SOURCE"), HTTP("HTTP_SOURCE"), JDBC("JDBC_SOURCE");

        private final String kind;

        Source(String kind) { this.kind = kind; }

        Source next() {
            return switch (this) {
                case FILE -> HTTP;
                case HTTP -> JDBC;
                case JDBC -> FILE;
            };
        }
    }

    private enum Endpoint {
        FILE_JDBC(Source.FILE, null, "file-chain-v4", "file-chain-v3"),
        HTTP_JDBC(Source.HTTP, null, "http-chain-v3", "http-chain-v2"),
        JDBC_JDBC(Source.JDBC, null, "jdbc-chain-v3", "jdbc-chain-v2"),
        FILE_CSV(Source.FILE, "CSV", "file-output-v5", "file-output-v3"),
        FILE_JSON(Source.FILE, "JSON_ARRAY", "file-output-v6", "file-output-v4"),
        HTTP_CSV(Source.HTTP, "CSV", "http-file-output-v5", "http-file-output-v3"),
        HTTP_JSON(Source.HTTP, "JSON_ARRAY", "http-file-output-v6", "http-file-output-v4"),
        JDBC_CSV(Source.JDBC, "CSV", "jdbc-file-output-v5", "jdbc-file-output-v3"),
        JDBC_JSON(Source.JDBC, "JSON_ARRAY", "jdbc-file-output-v6", "jdbc-file-output-v4"),
        FILE_NDJSON(Source.FILE, "NDJSON", "file-output-v9", "file-output-v8"),
        HTTP_NDJSON(Source.HTTP, "NDJSON", "http-file-output-v9", "http-file-output-v8"),
        JDBC_NDJSON(Source.JDBC, "NDJSON", "jdbc-file-output-v9", "jdbc-file-output-v8");

        private final Source source;
        private final String format;
        private final String modern;
        private final String legacy;

        Endpoint(Source source, String format, String modern, String legacy) {
            this.source = source;
            this.format = format;
            this.modern = modern;
            this.legacy = legacy;
        }

        boolean fileOutput() { return format != null; }

        ObjectNode baseline() {
            ObjectNode frame;
            if (!fileOutput()) frame = jdbcSinkBaseline(source);
            else frame = switch (source) {
                case FILE -> "CSV".equals(format) ? FileOutputTestSupport.startFrame()
                        : FileOutputTestSupport.output(FileOutputTestSupport.startFrame(), format);
                case HTTP -> HttpFileOutputTestSupport.startFrame(format);
                case JDBC -> JdbcFileOutputTestSupport.startFrame(format);
            };
            if (source == Source.JDBC) {
                node(frame, frame.at("/snapshot/plan/source/nodeId").asText()).with("config").put("whereCondition", "");
                object(frame, "/snapshot/plan/source").put("whereCondition", "");
            }
            return frame;
        }

        Set<Long> connections() {
            if (source == Source.JDBC) return fileOutput() ? Set.of(1L) : Set.of(1L, 2L);
            return fileOutput() ? Set.of() : Set.of(2L);
        }

        Endpoint withSource(Source replacement) {
            for (Endpoint candidate : values()) {
                if (candidate.source == replacement && java.util.Objects.equals(candidate.format, format)) return candidate;
            }
            throw new AssertionError("Missing source endpoint");
        }

        Endpoint withFormat(String replacement) {
            for (Endpoint candidate : values()) {
                if (candidate.source == source && replacement.equals(candidate.format)) return candidate;
            }
            throw new AssertionError("Missing output endpoint");
        }
    }
}
