package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Publication and replay contracts. Runtime value transforms are exercised by worker tests. */
class EtlAdvancedChainContractCompilerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> TYPES = Arrays.asList("BOOLEAN", "INT64", "DECIMAL", "STRING", "BINARY",
            "DATE", "TIME", "LOCAL_DATETIME", "INSTANT");
    private static final List<String> SOURCES = Arrays.asList("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE");
    private static final List<String> ADVANCED = Arrays.asList("TEXT", "DATE", "ASSERT", "MIXED");
    private static final List<String> FORMATS = Arrays.asList("CSV", "JSON_ARRAY", "NDJSON");
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";
    private static final String SOURCE_HASH = EtlJdbcCompiler.hash("advanced-transform-test-source");
    private static final String TARGET_HASH = EtlJdbcCompiler.hash("advanced-transform-test-target");
    private static final String URL = "https://export.example/records";

    @TestFactory
    Collection<DynamicTest> textActionsBindOnlyStringFieldsAndPreserveDeclaredConstraints() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : TYPES) {
            for (String action : Arrays.asList("TRIM", "LOWER", "UPPER", "LTRIM", "RTRIM", "REPLACE",
                    "PREFIX", "SUFFIX", "SUBSTRING")) {
                tests.add(DynamicTest.dynamicTest(type + " " + action, () -> {
                    ArrayNode fields = fields(field("v", type));
                    ObjectNode config = operations(textRule("v", action));
                    ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", fields, step("TEXT", config));
                    if (!"STRING".equals(type)) {
                        assertRejected(definition);
                        return;
                    }
                    ObjectNode before = definition.deepCopy();
                    ObjectNode plan = EtlChainPlanner.compile(definition);
                    assertEquals(config, plan.at("/steps/0/config"));
                    assertEquals(fields, plan.at("/steps/0/inputFields"));
                    assertEquals(fields, plan.at("/steps/0/outputFields"));
                    assertEquals(fields, plan.get("outputFields"));
                    assertEquals(before, definition);
                    object(definition, "/nodes/1/config/fields/0").put("action", "UNAVAILABLE");
                    object(definition, "/nodes/0/config/fields/0").put("maxLength", 1);
                    assertEquals(config, plan.at("/steps/0/config"));
                    assertEquals(2048, plan.at("/steps/0/outputFields/0/maxLength").intValue());
                }));
            }
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> textRejectsInvalidActionsParametersAndFieldReferences() {
        Collection<DynamicTest> tests = new ArrayList<>();
        tests.add(badRule("empty search", "TEXT", textRule("label", "REPLACE").put("search", "")));
        tests.add(badRule("missing replacement", "TEXT", without(textRule("label", "REPLACE"), "replacement")));
        tests.add(badRule("numeric replacement", "TEXT", textRule("label", "REPLACE").put("replacement", 0)));
        tests.add(badRule("search over limit", "TEXT", textRule("label", "REPLACE").put("search", repeat('x', 1025))));
        tests.add(badRule("replacement over limit", "TEXT", textRule("label", "REPLACE").put("replacement", repeat('x', 1025))));
        tests.add(badRule("missing affix", "TEXT", without(textRule("label", "PREFIX"), "value")));
        tests.add(badRule("null affix", "TEXT", textRule("label", "PREFIX").putNull("value")));
        tests.add(badRule("affix over limit", "TEXT", textRule("label", "SUFFIX").put("value", repeat('x', 1025))));
        tests.add(badRule("negative start", "TEXT", textRule("label", "SUBSTRING").put("start", -1)));
        tests.add(badRule("start over limit", "TEXT", textRule("label", "SUBSTRING").put("start", 1048577)));
        tests.add(badRule("fractional start", "TEXT", textRule("label", "SUBSTRING").put("start", new BigDecimal("0.5"))));
        tests.add(badRule("string start", "TEXT", textRule("label", "SUBSTRING").put("start", "0")));
        tests.add(badRule("negative length", "TEXT", textRule("label", "SUBSTRING").put("length", -1)));
        tests.add(badRule("length over limit", "TEXT", textRule("label", "SUBSTRING").put("length", 1048577)));
        tests.add(badRule("unknown action", "TEXT", textRule("label", "TRIM").put("action", "REGEX")));
        tests.add(badRule("unknown field", "TEXT", textRule("missing", "TRIM")));
        tests.add(badRule("numeric field", "TEXT", textRule("id", "TRIM")));
        tests.add(badRule("unexpected parameter", "TEXT", textRule("label", "TRIM").put("start", 0)));
        tests.add(badConfig("duplicate field", "TEXT", operations(textRule("label", "LOWER"), textRule("label", "UPPER"))));
        tests.add(badConfig("empty operations", "TEXT", operations()));
        tests.add(badConfig("unexpected config", "TEXT", operations(textRule("label", "TRIM")).put("locale", "tr")));
        return tests;
    }

    @Test
    void textPreservesEmptyStringsUnicodeAndInclusiveIntegerLimits() {
        for (ObjectNode rule : Arrays.asList(
                textRule("label", "PREFIX").put("value", ""),
                textRule("label", "SUFFIX").put("value", repeat('x', 1024)),
                textRule("label", "REPLACE").put("search", "😀中").put("replacement", ""),
                textRule("label", "REPLACE").put("search", repeat('x', 1024)).put("replacement", repeat('y', 1024)),
                textRule("label", "SUBSTRING").put("start", 0).put("length", 0),
                textRule("label", "SUBSTRING").put("start", 1048576).put("length", 1048576))) {
            ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", allFields(), step("TEXT", operations(rule)));
            assertEquals(rule, EtlChainPlanner.compile(definition).at("/steps/0/config/fields/0"));
        }
    }

    @TestFactory
    Collection<DynamicTest> dateActionsValidateEveryLogicalTypeAndUnit() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : TYPES) {
            for (String unit : Arrays.asList("YEARS", "MONTHS", "DAYS", "HOURS", "MINUTES", "SECONDS")) {
                for (String action : Arrays.asList("ADD", "TRUNCATE")) {
                    tests.add(DynamicTest.dynamicTest(type + " " + action + " " + unit, () -> {
                        ArrayNode fields = fields(field("v", type));
                        ObjectNode config = operations(dateRule("v", action, unit));
                        ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", fields, step("DATE", config));
                        boolean allowed = "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)
                                || "DATE".equals(type) && Arrays.asList("YEARS", "MONTHS", "DAYS").contains(unit)
                                || "TIME".equals(type) && Arrays.asList("HOURS", "MINUTES", "SECONDS").contains(unit);
                        if (!allowed) {
                            assertRejected(definition);
                            return;
                        }
                        ObjectNode plan = EtlChainPlanner.compile(definition);
                        assertEquals(fields, plan.get("outputFields"));
                        assertEquals(config, plan.at("/steps/0/config"));
                        assertEquals(fields, plan.at("/steps/0/inputFields"));
                    }));
                }
            }
        }
        return tests;
    }

    @Test
    void dateFreezesZeroAndBothInclusiveAmountBoundsAsIntegralNumbers() throws Exception {
        ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
        for (long amount : new long[]{-366000, 0, 366000}) {
            ObjectNode rule = dateRule("instant", "ADD", "SECONDS").put("amount", amount);
            ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", allFields(), step("DATE", operations(rule)));
            JsonNode roundTrip = persisted.readTree(definition.toString());
            JsonNode frozen = EtlChainPlanner.compile(roundTrip).at("/steps/0/config/fields/0/amount");
            assertTrue(frozen.isIntegralNumber());
            assertEquals(amount, frozen.longValue());
        }
    }

    @TestFactory
    Collection<DynamicTest> dateRejectsMalformedAmountsUnitsAndConfigsBeforePublishing() {
        Collection<DynamicTest> tests = new ArrayList<>();
        tests.add(badRule("amount below bound", "DATE", dateRule("instant", "ADD", "DAYS").put("amount", -366001)));
        tests.add(badRule("amount above bound", "DATE", dateRule("instant", "ADD", "DAYS").put("amount", 366001)));
        tests.add(badRule("fractional amount", "DATE", dateRule("instant", "ADD", "DAYS").put("amount", new BigDecimal("0.1"))));
        tests.add(badRule("text amount", "DATE", dateRule("instant", "ADD", "DAYS").put("amount", "0")));
        tests.add(badRule("missing amount", "DATE", without(dateRule("instant", "ADD", "DAYS"), "amount")));
        tests.add(badRule("null amount", "DATE", dateRule("instant", "ADD", "DAYS").putNull("amount")));
        tests.add(badRule("amount on truncate", "DATE", dateRule("instant", "TRUNCATE", "DAYS").put("amount", 0)));
        tests.add(badRule("unsupported unit", "DATE", dateRule("instant", "ADD", "WEEKS")));
        tests.add(badRule("unit case", "DATE", dateRule("instant", "ADD", "days")));
        tests.add(badRule("unknown action", "DATE", dateRule("instant", "ADD", "DAYS").put("action", "ROUND")));
        tests.add(badRule("unknown field", "DATE", dateRule("missing", "ADD", "DAYS")));
        tests.add(badConfig("duplicate date field", "DATE", operations(dateRule("instant", "ADD", "DAYS"),
                dateRule("instant", "TRUNCATE", "MONTHS"))));
        tests.add(badConfig("empty date config", "DATE", operations()));
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> assertionUsesTypedLiteralsAndPreservesNullableSchema() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : TYPES) {
            for (String op : Arrays.asList("EQ", "NE", "IS_NULL", "IS_NOT_NULL")) {
                tests.add(DynamicTest.dynamicTest(type + " " + op, () -> {
                    ArrayNode fields = fields(field("v", type));
                    ObjectNode predicate = predicate(op, "v", literal(type));
                    ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", fields, assertion(predicate));
                    ObjectNode plan = EtlChainPlanner.compile(definition);
                    assertEquals(fields, plan.get("outputFields"));
                    assertTrue(plan.at("/outputFields/0/nullable").booleanValue());
                    assertEquals(predicate, plan.at("/steps/0/config/predicate"));
                }));
            }
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> assertionRejectsWrongLiteralTypesAndUnorderedComparisons() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : TYPES) {
            tests.add(DynamicTest.dynamicTest(type + " wrong literal", () -> {
                JsonNode wrong = "BOOLEAN".equals(type) ? JSON.getNodeFactory().textNode("true")
                        : JSON.getNodeFactory().booleanNode(true);
                ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", fields(field("v", type)),
                        assertion(predicate("EQ", "v", wrong)));
                assertRejected(definition);
            }));
        }
        for (String type : Arrays.asList("BOOLEAN", "BINARY")) {
            for (String op : Arrays.asList("LT", "LE", "GT", "GE")) {
                tests.add(DynamicTest.dynamicTest(type + " rejects " + op, () -> assertRejected(
                        graph("FILE_SOURCE", "JDBC_SINK", fields(field("v", type)),
                                assertion(predicate(op, "v", literal(type)))))));
            }
        }
        tests.add(badConfig("null comparison literal", "ASSERT", predicateConfig(
                predicate("EQ", "id", JSON.getNodeFactory().nullNode()))));
        tests.add(badConfig("unknown predicate field", "ASSERT", predicateConfig(
                predicate("IS_NULL", "missing", null))));
        tests.add(badConfig("missing predicate", "ASSERT", JSON.createObjectNode()));
        tests.add(badConfig("extra assertion config", "ASSERT", predicateConfig(
                predicate("IS_NULL", "label", null)).put("onFailure", "SKIP")));
        return tests;
    }

    @Test
    void assertionPreservesExactIntegerAndDecimalConstantsAndRejectsOverflow() {
        ObjectNode integer = graph("FILE_SOURCE", "JDBC_SINK", fields(field("v", "INT64")),
                assertion(predicate("EQ", "v", JSON.getNodeFactory().numberNode(Long.MAX_VALUE))));
        assertEquals(Long.MAX_VALUE, EtlChainPlanner.compile(integer).at("/steps/0/config/predicate/value").longValue());
        object(integer, "/nodes/1/config/predicate").put("value", new BigInteger("9223372036854775808"));
        assertRejected(integer);

        BigDecimal exact = new BigDecimal("12345678901234567890.123456789012345678");
        ObjectNode decimal = graph("FILE_SOURCE", "JDBC_SINK", fields(field("v", "DECIMAL")),
                assertion(predicate("EQ", "v", JSON.getNodeFactory().numberNode(exact))));
        assertEquals(0, exact.compareTo(EtlChainPlanner.compile(decimal).at("/steps/0/config/predicate/value").decimalValue()));
        object(decimal, "/nodes/1/config/predicate").put("value", new BigDecimal("0.1234567890123456789"));
        assertRejected(decimal);
    }

    @Test
    void assertionLiteralBudgetUsesUtf8AndKeepsZeroAndFalse() {
        ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", fields(field("v", "STRING")),
                assertion(predicate("EQ", "v", JSON.getNodeFactory().textNode(repeat('中', 341)))));
        object(definition, "/nodes/2/config").put("maxValueBytes", 1024);
        assertDoesNotThrow(() -> EtlChainPlanner.compile(definition));
        object(definition, "/nodes/1/config/predicate").put("value", repeat('中', 342));
        assertRejected(definition);
        for (String type : Arrays.asList("INT64", "DECIMAL", "BOOLEAN")) {
            assertDoesNotThrow(() -> EtlChainPlanner.compile(graph("FILE_SOURCE", "JDBC_SINK",
                    fields(field("v", type)), assertion(predicate("EQ", "v", literal(type))))));
        }
    }

    @Test
    void assertionsEnforcePredicateDepthAndBindThePrecedingProjectedSchema() {
        ObjectNode atLimit = predicate("EQ", "id", JSON.getNodeFactory().numberNode(0));
        for (int i = 0; i < 7; i++) atLimit = JSON.createObjectNode().put("op", "NOT").set("arg", atLimit);
        ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", allFields(), assertion(atLimit));
        assertDoesNotThrow(() -> EtlChainPlanner.compile(definition));
        object(definition, "/nodes/1/config").set("predicate",
                JSON.createObjectNode().put("op", "NOT").set("arg", atLimit));
        assertRejected(definition);

        ObjectNode map = step("MAP", JSON.createObjectNode().set("mappings", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("source", "label").put("target", "normalized"))));
        ObjectNode and = JSON.createObjectNode().put("op", "AND");
        and.putArray("args").add(predicate("IS_NOT_NULL", "normalized", null))
                .add(JSON.createObjectNode().put("op", "NOT").set("arg",
                        predicate("EQ", "normalized", JSON.getNodeFactory().textNode("skip"))));
        ObjectNode projected = graph("FILE_SOURCE", "JDBC_SINK", allFields(), map,
                step("TEXT", operations(textRule("normalized", "LOWER"))), assertion(and));
        ObjectNode plan = EtlChainPlanner.compile(projected);
        assertEquals("normalized", plan.at("/steps/2/inputFields/0/name").textValue());
        assertEquals(1, plan.get("outputFields").size());
        object(projected, "/nodes/3/config/predicate/args/0").put("field", "label");
        assertRejected(projected);
    }

    @TestFactory
    Collection<DynamicTest> advancedCapabilitySelectionCoversAllSourcesAndPreservesMixedChains() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String source : SOURCES) {
            for (String scenario : ADVANCED) {
                tests.add(DynamicTest.dynamicTest(source + " " + scenario, () -> {
                    ObjectNode definition = graph(source, "JDBC_SINK", allFields(), advancedSteps(scenario));
                    ObjectNode validated = EtlChainContract.validate(definition);
                    String prefix = sourcePrefix(source);
                    assertEquals(prefix + "-chain-v" + ("FILE_SOURCE".equals(source) ? "4" : "3"),
                            EtlChainPlanner.capability(validated));
                    assertTrue(EtlChainPlanner.hasAdvancedTransforms(validated));
                    for (String format : FORMATS) {
                        String expected = prefix + "-" + ("FILE_SOURCE".equals(source) ? "output-v" : "file-output-v")
                                + ("NDJSON".equals(format) ? "9" : "CSV".equals(format) ? "5" : "6");
                        EtlArtifactFormat artifact = EtlArtifactFormat.fromName(format);
                        assertEquals(expected, artifact.capability(source, validated));
                        assertEquals(artifact, EtlArtifactFormat.fromCapability(expected));
                        assertTrue(EtlArtifactFormat.supports(expected, source));
                    }
                }));
            }
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> advancedNodesRemainUnavailableThroughTheProtocolOneEntryPoint() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String kind : Arrays.asList("TEXT", "DATE", "ASSERT")) {
            tests.add(DynamicTest.dynamicTest("protocol one rejects " + kind, () -> {
                ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", allFields(), advancedSteps(kind))
                        .put("protocolVersion", 1);
                assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(definition));
            }));
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> fileAndHttpCompilersFreezeAdvancedCapabilitiesAndRejectLegacyRelabeling() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String source : Arrays.asList("FILE_SOURCE", "HTTP_SOURCE")) {
            for (String format : FORMATS) {
                for (String scenario : ADVANCED) {
                    tests.add(DynamicTest.dynamicTest(source + " " + format + " " + scenario, () -> {
                        CompilerFixture fixture = new CompilerFixture();
                        ObjectNode definition = graph(source, "FILE_SINK", allFields(), advancedSteps(scenario));
                        sinkConfig(definition).put("format", format);
                        ObjectNode before = definition.deepCopy();
                        ObjectNode snapshot = fixture.compiler.compile(definition);
                        String expected = ("FILE_SOURCE".equals(source) ? "file-output-v" : "http-file-output-v")
                                + ("NDJSON".equals(format) ? "9" : "CSV".equals(format) ? "5" : "6");
                        assertEquals(expected, snapshot.path("capabilityVersion").textValue());
                        assertEquals(before, definition);
                        assertEquals(format, snapshot.at("/plan/sink/format").textValue());
                        assertEquals(format, snapshot.at("/plan/budgets/format").textValue());
                        assertEquals(0, snapshot.path("connections").size());
                        assertEquals(1, snapshot.path("targetKeys").size());
                        assertEquals(EtlFileOutputContract.targetKey(TARGET_HASH), snapshot.path("targetKeys").get(0).textValue());
                        ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
                        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(persisted.readTree(snapshot.toString())));
                        for (int version = 1; version <= 9; version++) {
                            String capability = ("FILE_SOURCE".equals(source) ? "file-output-v" : "http-file-output-v") + version;
                            if (expected.equals(capability)) continue;
                            ObjectNode changed = snapshot.deepCopy().put("capabilityVersion", capability);
                            assertThrows(EtlGraphContract.ContractException.class,
                                    () -> EtlFileOutputContract.validateSnapshot(changed));
                        }
                        verifyNoInteractions(fixture.dataSources, fixture.connections);
                    }));
                }
            }
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> legacyGraphsKeepTheirCapabilitiesAndCannotClaimAdvancedSupport() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String source : SOURCES) {
            for (String kind : Arrays.asList("MAP", "STRING", "NUMBER")) {
                tests.add(DynamicTest.dynamicTest(source + " legacy " + kind, () -> {
                    ObjectNode definition = graph(source, "JDBC_SINK", allFields(), legacyStep(kind));
                    int version = "MAP".equals(kind) ? 1 : "FILE_SOURCE".equals(source) && "NUMBER".equals(kind) ? 3 : 2;
                    assertEquals(sourcePrefix(source) + "-chain-v" + version, EtlChainPlanner.capability(definition));
                    assertFalse(EtlChainPlanner.hasAdvancedTransforms(definition));
                }));
            }
        }
        for (String source : Arrays.asList("FILE_SOURCE", "HTTP_SOURCE")) {
            for (String format : FORMATS) {
                for (String kind : Arrays.asList("MAP", "STRING", "NUMBER")) {
                    tests.add(DynamicTest.dynamicTest(source + " legacy " + format + " " + kind, () -> {
                        CompilerFixture fixture = new CompilerFixture();
                        ObjectNode definition = graph(source, "FILE_SINK", allFields(), legacyStep(kind));
                        sinkConfig(definition).put("format", format);
                        ObjectNode snapshot = fixture.compiler.compile(definition);
                        int version = "NDJSON".equals(format) ? ("MAP".equals(kind) ? 7 : 8)
                                : ("CSV".equals(format) ? 1 : 2) + ("MAP".equals(kind) ? 0 : 2);
                        String prefix = "FILE_SOURCE".equals(source) ? "file-output-v" : "http-file-output-v";
                        assertEquals(prefix + version, snapshot.path("capabilityVersion").textValue());
                        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(snapshot));
                        snapshot.put("capabilityVersion", prefix + ("NDJSON".equals(format) ? 9 : "CSV".equals(format) ? 5 : 6));
                        assertThrows(EtlGraphContract.ContractException.class,
                                () -> EtlFileOutputContract.validateSnapshot(snapshot));
                    }));
                }
            }
        }
        return tests;
    }

    @TestFactory
    Collection<DynamicTest> jdbcSinkSnapshotRecompilationRejectsCapabilityAndAdvancedStepDrift() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String scenario : ADVANCED) {
            tests.add(DynamicTest.dynamicTest("advanced snapshot " + scenario, () -> {
                ObjectNode snapshot = fileJdbcSnapshot(advancedSteps(scenario));
                assertEquals("file-chain-v4", snapshot.path("capabilityVersion").textValue());
                assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
                ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
                assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(persisted.readTree(snapshot.toString())));
                for (String capability : Arrays.asList("file-chain-v1", "file-chain-v2", "file-chain-v3",
                        "http-chain-v3", "jdbc-chain-v3")) {
                    ObjectNode changed = snapshot.deepCopy().put("capabilityVersion", capability);
                    assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(changed));
                }
                ObjectNode changed = snapshot.deepCopy();
                object(changed, "/plan/steps/0/config").put("unapproved", true);
                assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(changed));
            }));
        }
        for (String kind : Arrays.asList("MAP", "STRING", "NUMBER")) {
            tests.add(DynamicTest.dynamicTest("legacy snapshot " + kind, () -> {
                ObjectNode snapshot = fileJdbcSnapshot(legacyStep(kind));
                assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
                snapshot.put("capabilityVersion", "file-chain-v4");
                assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
            }));
        }
        return tests;
    }

    private static DynamicTest badRule(String name, String kind, ObjectNode rule) {
        return badConfig(name, kind, operations(rule));
    }

    private static DynamicTest badConfig(String name, String kind, ObjectNode config) {
        return DynamicTest.dynamicTest(name, () -> assertRejected(
                graph("FILE_SOURCE", "JDBC_SINK", allFields(), step(kind, config))));
    }

    private static void assertRejected(ObjectNode definition) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(definition));
        assertTrue(failure.getCode().startsWith("ETL_"));
        assertEquals(failure.getCode(), failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static ObjectNode graph(String sourceKind, String sinkKind, ArrayNode declarations, ObjectNode... steps) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "source").put("kind", sourceKind).putObject("config");
        if ("JDBC_SOURCE".equals(sourceKind)) {
            source.put("dataSourceId", 1).put("schema", "public").put("table", "source_table");
        } else {
            source.put("format", "CSV").set("fields", declarations.deepCopy());
            if ("FILE_SOURCE".equals(sourceKind)) source.put("assetId", ASSET);
            else source.put("url", URL).put("maxBytes", 4096).put("maxPages", 3);
        }
        ArrayNode edges = graph.putArray("edges");
        String previous = "source";
        for (int i = 0; i < steps.length; i++) {
            String id = "op" + i;
            nodes.add(steps[i].deepCopy().put("id", id));
            edge(edges, previous, id);
            previous = id;
        }
        ObjectNode sink = nodes.addObject().put("id", "sink").put("kind", sinkKind).putObject("config");
        if ("FILE_SINK".equals(sinkKind)) sink.put("format", "CSV");
        else sink.put("dataSourceId", 2).put("schema", "public").put("table", "result");
        edge(edges, previous, "sink");
        return graph;
    }

    private static ObjectNode[] advancedSteps(String scenario) {
        ObjectNode text = step("TEXT", operations(textRule("label", "PREFIX")));
        ObjectNode date = step("DATE", operations(dateRule("instant", "ADD", "DAYS")));
        ObjectNode assertion = assertion(predicate("IS_NOT_NULL", "id", null));
        if ("TEXT".equals(scenario)) return new ObjectNode[]{text};
        if ("DATE".equals(scenario)) return new ObjectNode[]{date};
        if ("ASSERT".equals(scenario)) return new ObjectNode[]{assertion};
        return new ObjectNode[]{legacyStep("STRING"), legacyStep("NUMBER"), text, date, assertion};
    }

    private static ObjectNode legacyStep(String kind) {
        if ("MAP".equals(kind)) return step("MAP", JSON.createObjectNode()
                .set("mappings", EtlChainPlanner.identityMappings(allFields())));
        if ("STRING".equals(kind)) return step("STRING", operations(textRule("label", "TRIM")));
        return step("NUMBER", operations(JSON.createObjectNode().put("name", "id").put("action", "ADD")
                .put("operand", "0").put("roundingMode", "UNNECESSARY")));
    }

    private static ObjectNode textRule(String name, String action) {
        ObjectNode rule = JSON.createObjectNode().put("name", name).put("action", action);
        if ("REPLACE".equals(action)) rule.put("search", "😀中").put("replacement", "x");
        if ("PREFIX".equals(action) || "SUFFIX".equals(action)) rule.put("value", "前😀");
        if ("SUBSTRING".equals(action)) rule.put("start", 0).put("length", 0);
        return rule;
    }

    private static ObjectNode dateRule(String name, String action, String unit) {
        ObjectNode rule = JSON.createObjectNode().put("name", name).put("action", action).put("unit", unit);
        if ("ADD".equals(action)) rule.put("amount", 0);
        return rule;
    }

    private static ObjectNode operations(ObjectNode... rules) {
        ObjectNode config = JSON.createObjectNode();
        ArrayNode fields = config.putArray("fields");
        for (ObjectNode rule : rules) fields.add(rule.deepCopy());
        return config;
    }

    private static ObjectNode step(String kind, ObjectNode config) {
        return JSON.createObjectNode().put("kind", kind).set("config", config.deepCopy());
    }

    private static ObjectNode assertion(ObjectNode predicate) {
        return step("ASSERT", predicateConfig(predicate));
    }

    private static ObjectNode predicateConfig(ObjectNode predicate) {
        return JSON.createObjectNode().set("predicate", predicate.deepCopy());
    }

    private static ObjectNode predicate(String op, String field, JsonNode literal) {
        ObjectNode predicate = JSON.createObjectNode().put("op", op).put("field", field);
        if (!"IS_NULL".equals(op) && !"IS_NOT_NULL".equals(op)) predicate.set("value", literal);
        return predicate;
    }

    private static JsonNode literal(String type) {
        switch (type) {
            case "BOOLEAN": return JSON.getNodeFactory().booleanNode(false);
            case "INT64": return JSON.getNodeFactory().numberNode(0);
            case "DECIMAL": return JSON.getNodeFactory().numberNode(new BigDecimal("0.000000000000000000"));
            case "STRING": return JSON.getNodeFactory().textNode("前😀");
            case "BINARY": return JSON.getNodeFactory().textNode("AQI=");
            case "DATE": return JSON.getNodeFactory().textNode("2024-02-29");
            case "TIME": return JSON.getNodeFactory().textNode("23:59:59.123456789");
            case "LOCAL_DATETIME": return JSON.getNodeFactory().textNode("2024-02-29T23:59:59.123456789");
            case "INSTANT": return JSON.getNodeFactory().textNode("2024-02-29T23:59:59.123456789Z");
            default: throw new IllegalArgumentException(type);
        }
    }

    private static ObjectNode field(String name, String type) {
        ObjectNode field = JSON.createObjectNode().put("name", name).put("type", type).put("nullable", true);
        if ("STRING".equals(type) || "BINARY".equals(type)) field.put("maxLength", 2048);
        if ("DECIMAL".equals(type)) field.put("precision", 38).put("scale", 18);
        if (Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) field.put("fractionalSecondPrecision", 9);
        return field;
    }

    private static ArrayNode allFields() {
        return fields(field("label", "STRING"), field("id", "INT64"), field("amount", "DECIMAL"),
                field("d", "DATE"), field("at", "TIME"), field("stamp", "LOCAL_DATETIME"),
                field("instant", "INSTANT"), field("active", "BOOLEAN"), field("bytes", "BINARY"));
    }

    private static ArrayNode fields(ObjectNode... declarations) {
        ArrayNode fields = JSON.createArrayNode();
        for (ObjectNode field : declarations) fields.add(field.deepCopy());
        return fields;
    }

    private static ObjectNode fileJdbcSnapshot(ObjectNode... steps) {
        ObjectNode definition = graph("FILE_SOURCE", "JDBC_SINK", allFields(), steps);
        ObjectNode derived = EtlChainPlanner.compile(definition);
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlChainPlanner.capability(definition));
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        plan.putObject("source").put("nodeId", "source").put("assetId", ASSET).put("sizeBytes", 20)
                .put("sha256", SOURCE_HASH).put("storageIdentity", SOURCE_HASH).put("format", "CSV")
                .set("fields", allFields());
        plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2).put("configurationHash", TARGET_HASH)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", "result").put("tableIdentity", TARGET_HASH);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        plan.set("budgets", sinkConfig(EtlChainContract.validate(definition)).deepCopy());
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", TARGET_HASH)
                .put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(TARGET_HASH);
        return snapshot;
    }

    private static ObjectNode sinkConfig(ObjectNode graph) {
        ArrayNode nodes = (ArrayNode) graph.get("nodes");
        return (ObjectNode) nodes.get(nodes.size() - 1).get("config");
    }

    private static String sourcePrefix(String source) {
        if ("FILE_SOURCE".equals(source)) return "file";
        if ("HTTP_SOURCE".equals(source)) return "http";
        return "jdbc";
    }

    private static void edge(ArrayNode edges, String source, String target) {
        edges.addObject().put("id", source + "_" + target).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static ObjectNode without(ObjectNode value, String name) {
        value.remove(name);
        return value;
    }

    private static ObjectNode object(JsonNode root, String pointer) {
        return (ObjectNode) root.at(pointer);
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static final class CompilerFixture {
        final DataSourceMapper dataSources = mock(DataSourceMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final EtlJdbcCompiler compiler;

        CompilerFixture() {
            Map<String, Object> asset = new LinkedHashMap<>();
            asset.put("assetId", ASSET);
            asset.put("sizeBytes", 20L);
            asset.put("sha256", SOURCE_HASH);
            asset.put("storageIdentity", SOURCE_HASH);
            when(files.inspect(ASSET)).thenReturn(asset);
            when(artifacts.storageIdentity()).thenReturn(TARGET_HASH);
            compiler = new EtlJdbcCompiler(dataSources, connections, TestExecutionGate.ready(), files,
                    new EtlHttpPolicy("https://export.example"), artifacts);
        }
    }
}
