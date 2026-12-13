package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtlChainPlannerTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final List<String> TYPES = Arrays.asList("BOOLEAN", "INT64", "DECIMAL", "STRING", "BINARY",
            "DATE", "TIME", "LOCAL_DATETIME", "INSTANT");

    @TestFactory
    Collection<DynamicTest> explicitCastMatrixDoesNotInferConversions() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String from : TYPES) {
            for (String to : TYPES) {
                tests.add(DynamicTest.dynamicTest(from + "_TO_" + to, () -> {
                    ObjectNode graph = graph(fields(field("v", from, true)), "TYPE_CAST",
                            JSON.objectNode().set("fields", fields(field("v", to, true))));
                    boolean allowed = from.equals(to) || "STRING".equals(from) || "STRING".equals(to)
                            || "INT64".equals(from) && "DECIMAL".equals(to)
                            || "DECIMAL".equals(from) && "INT64".equals(to);
                    if (allowed) {
                        ObjectNode plan = EtlChainPlanner.compile(graph);
                        assertEquals(fields(field("v", to, true)), plan.get("outputFields"));
                    } else {
                        assertCode("ETL_CHAIN_CAST_UNSUPPORTED", graph);
                    }
                }));
            }
        }
        return tests;
    }

    @Test
    void mapUsesInputSnapshotAndPreservesOrderedFieldConstraints() {
        ObjectNode time = field("at", "TIME", true);
        ObjectNode amount = field("amount", "DECIMAL", false);
        ObjectNode note = field("note", "STRING", true);
        ObjectNode config = JSON.objectNode();
        config.set("mappings", JSON.arrayNode()
                .add(mapping("note", "amount"))
                .add(mapping("amount", "note"))
                .add(mapping("at", "time_copy"))
                .add(mapping("note", "note_copy")));
        ObjectNode graph = graph(fields(time, amount, note), "MAP", config);
        ObjectNode untouched = graph.deepCopy();
        ObjectNode result = EtlChainPlanner.compile(graph);
        ArrayNode expected = fields(renamed(note, "amount"), renamed(amount, "note"),
                renamed(time, "time_copy"), renamed(note, "note_copy"));
        assertEquals(expected, result.get("outputFields"));
        assertEquals(graph, untouched);
        assertEquals(fields(time, amount, note), result.get("steps").get(0).get("inputFields"));
        assertEquals(expected, result.get("steps").get(0).get("outputFields"));
    }

    @Test
    void repeatedMapStagesPropagateOnlyTheirPrecedingSchema() {
        ObjectNode graph = graph(fields(field("v", "INT64", false)), "MAP", map("v", "renamed"));
        append(graph, "MAP", map("renamed", "final_name"));
        ObjectNode result = EtlChainPlanner.compile(graph);
        assertEquals(2, result.get("steps").size());
        assertEquals("renamed", result.get("steps").get(1).get("inputFields").get(0).get("name").textValue());
        assertEquals("final_name", result.get("outputFields").get(0).get("name").textValue());
        ((ObjectNode) graph.get("nodes").get(3).get("config").get("mappings").get(0)).put("source", "v");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph);
    }

    @Test
    void castDoesNotReorderUnselectedFieldsOrInventNullability() {
        ObjectNode graph = graph(fields(field("id", "INT64", false), field("v", "STRING", true),
                field("tail", "DATE", true)), "TYPE_CAST",
                JSON.objectNode().set("fields", fields(field("v", "DECIMAL", true))));
        assertEquals(fields(field("id", "INT64", false), field("v", "DECIMAL", true), field("tail", "DATE", true)),
                EtlChainPlanner.compile(graph).get("outputFields"));
        ((ObjectNode) graph.get("nodes").get(1).get("config").get("fields").get(0)).put("nullable", false);
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph);
    }

    @Test
    void castMustNameAnExistingColumn() {
        ObjectNode graph = graph(fields(field("v", "STRING", true)), "TYPE_CAST",
                JSON.objectNode().set("fields", fields(field("missing", "INT64", true))));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph);
    }

    @TestFactory
    Collection<DynamicTest> typedDefaultsPreserveAllNineFieldDeclarations() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : TYPES) {
            tests.add(DynamicTest.dynamicTest(type, () -> {
                ObjectNode declaration = field("v", type, true);
                ObjectNode policy = JSON.objectNode().put("name", "v").put("action", "DEFAULT");
                policy.set("value", literal(type));
                ObjectNode graph = graph(fields(declaration), "NULL_POLICY",
                        JSON.objectNode().set("fields", JSON.arrayNode().add(policy)));
                assertEquals(fields(field("v", type, false)), EtlChainPlanner.compile(graph).get("outputFields"));
                assertTrue(declaration.get("nullable").booleanValue());
                assertFalse(EtlChainPlanner.compile(graph).get("steps").get(0).get("outputFields")
                        .get(0).get("nullable").booleanValue());
            }));
        }
        return tests;
    }

    @Test
    void failPolicyNarrowsOnlyTheNamedNullableColumns() {
        ObjectNode graph = graph(fields(field("v", "STRING", true), field("other", "INT64", true)),
                "NULL_POLICY", JSON.objectNode().set("fields", JSON.arrayNode()
                        .add(JSON.objectNode().put("name", "v").put("action", "FAIL"))));
        assertEquals(fields(field("v", "STRING", false), field("other", "INT64", true)),
                EtlChainPlanner.compile(graph).get("outputFields"));
    }

    @TestFactory
    Collection<DynamicTest> invalidDefaultsAreRejectedBeforePublishing() {
        Collection<DynamicTest> tests = new ArrayList<>();
        tests.add(badDefault("integer_string", "INT64", JSON.textNode("123")));
        tests.add(badDefault("integer_fraction", "INT64", JSON.numberNode(new BigDecimal("1.5"))));
        tests.add(badDefault("integer_overflow", "INT64", JSON.numberNode(new java.math.BigInteger("9223372036854775808"))));
        tests.add(badDefault("boolean_string", "BOOLEAN", JSON.textNode("true")));
        tests.add(badDefault("decimal_string", "DECIMAL", JSON.textNode("1.0")));
        tests.add(badDefault("decimal_scale", "DECIMAL", JSON.numberNode(new BigDecimal("1.00001"))));
        tests.add(badDefault("decimal_digits", "DECIMAL", JSON.numberNode(new BigDecimal("12345678901234567"))));
        tests.add(badDefault("decimal_extreme_scale", "DECIMAL", JSON.numberNode(new BigDecimal("1e-2147483647"))));
        tests.add(badDefault("decimal_nonfinite", "DECIMAL", JSON.numberNode(Double.NaN)));
        tests.add(badDefault("string_wrong_type", "STRING", JSON.numberNode(12)));
        tests.add(badDefault("string_surrogate", "STRING", JSON.textNode("\ud800")));
        tests.add(badDefault("binary_noncanonical", "BINARY", JSON.textNode("Zh==")));
        tests.add(badDefault("binary_invalid", "BINARY", JSON.textNode("not base64")));
        tests.add(badDefault("date_invalid", "DATE", JSON.textNode("2026-02-30")));
        tests.add(badDefault("time_precision", "TIME", JSON.textNode("12:00:00.1234567")));
        tests.add(badDefault("local_zone", "LOCAL_DATETIME", JSON.textNode("2026-11-29T12:00:00Z")));
        tests.add(badDefault("instant_leap", "INSTANT", JSON.textNode("2016-12-31T23:59:60Z")));
        tests.add(badDefault("instant_midnight", "INSTANT", JSON.textNode("2026-11-29T24:00:00Z")));
        tests.add(badDefault("instant_precision", "INSTANT", JSON.textNode("2026-11-29T12:00:00.1234567Z")));
        return tests;
    }

    @Test
    void literalBudgetCountsUtf8BytesNotCharacters() {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < 600; i++) value.append("😀");
        ObjectNode declaration = field("v", "STRING", true).put("maxLength", 1000);
        ObjectNode policy = JSON.objectNode().put("name", "v").put("action", "DEFAULT").put("value", value.toString());
        ObjectNode graph = graph(fields(declaration), "NULL_POLICY",
                JSON.objectNode().set("fields", JSON.arrayNode().add(policy)));
        ((ObjectNode) graph.get("nodes").get(2).get("config")).put("maxValueBytes", 1024);
        assertCode("ETL_CHAIN_LITERAL_INVALID", graph);
    }

    @Test
    void malformedFieldReferencesAndLiteralValuesCannotEscapeSafeErrorCodes() {
        String marker = "private-example-marker";
        ObjectNode graph = graph(fields(field("v", "INT64", true)), "NULL_POLICY",
                JSON.objectNode().set("fields", JSON.arrayNode().add(JSON.objectNode()
                        .put("name", marker).put("action", "DEFAULT").put("value", marker))));
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(graph));
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", failure.getMessage());
        assertFalse(failure.getMessage().contains(marker));
        assertNull(failure.getCause());
    }

    @Test
    void filterKeepsInputSchemaAndBindsFieldsAfterProjection() {
        ObjectNode graph = graph(fields(field("v", "DECIMAL", true)), "MAP", map("v", "value"));
        ObjectNode predicate = JSON.objectNode().put("op", "AND");
        predicate.set("args", JSON.arrayNode()
                .add(JSON.objectNode().put("op", "IS_NOT_NULL").put("field", "value"))
                .add(JSON.objectNode().put("op", "GE").put("field", "value")
                        .set("value", JSON.numberNode(new BigDecimal("1.00")))));
        append(graph, "FILTER", JSON.objectNode().set("predicate", predicate));
        ObjectNode plan = EtlChainPlanner.compile(graph);
        assertEquals(plan.get("steps").get(1).get("inputFields"), plan.get("steps").get(1).get("outputFields"));
        assertEquals(fields(field("value", "DECIMAL", true)), plan.get("outputFields"));
        ((ObjectNode) predicate.get("args").get(1)).put("field", "v");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph);
    }

    @TestFactory
    Collection<DynamicTest> unorderedTypesAllowEqualityButNotOrdering() {
        Collection<DynamicTest> tests = new ArrayList<>();
        for (String type : Arrays.asList("BOOLEAN", "BINARY")) {
            for (String op : Arrays.asList("EQ", "NE", "LT", "LE", "GT", "GE")) {
                tests.add(DynamicTest.dynamicTest(type + "_" + op, () -> {
                    ObjectNode predicate = JSON.objectNode().put("op", op).put("field", "v");
                    predicate.set("value", literal(type));
                    ObjectNode graph = graph(fields(field("v", type, true)), "FILTER",
                            JSON.objectNode().set("predicate", predicate));
                    if ("EQ".equals(op) || "NE".equals(op)) assertDoesNotThrow(() -> EtlChainPlanner.compile(graph));
                    else assertCode("ETL_CHAIN_FILTER_INVALID", graph);
                }));
            }
        }
        return tests;
    }

    @Test
    void filterRejectsAValueOfTheWrongLogicalType() {
        ObjectNode predicate = JSON.objectNode().put("op", "EQ").put("field", "v").put("value", "12");
        assertCode("ETL_CHAIN_LITERAL_INVALID", graph(fields(field("v", "INT64", false)), "FILTER",
                JSON.objectNode().set("predicate", predicate)));
    }

    private static DynamicTest badDefault(String name, String type, JsonNode value) {
        return DynamicTest.dynamicTest(name, () -> {
            ObjectNode policy = JSON.objectNode().put("name", "v").put("action", "DEFAULT");
            policy.set("value", value);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.compile(
                    graph(fields(field("v", type, true)), "NULL_POLICY",
                            JSON.objectNode().set("fields", JSON.arrayNode().add(policy)))));
        });
    }

    private static void assertCode(String code, ObjectNode graph) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(graph));
        assertEquals(code, failure.getCode());
        assertNull(failure.getCause());
    }

    private static ObjectNode graph(ArrayNode fields, String kind, ObjectNode config) {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "file").put("kind", "FILE_SOURCE")
                .set("config", JSON.objectNode().put("assetId", "80000000-0000-8000-8000-000000000001")
                        .put("format", "CSV").set("fields", fields));
        nodes.addObject().put("id", "step0").put("kind", kind).set("config", config);
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK")
                .set("config", JSON.objectNode().put("dataSourceId", 1).put("schema", "public").put("table", "result"));
        graph.putArray("edges").add(edge("e0", "file", "step0")).add(edge("e1", "step0", "sink"));
        return graph;
    }

    private static void append(ObjectNode graph, String kind, ObjectNode config) {
        ArrayNode edges = (ArrayNode) graph.get("edges");
        String previous = edges.get(edges.size() - 1).get("source").textValue();
        String id = "step" + (graph.get("nodes").size() - 2);
        ((ObjectNode) edges.get(edges.size() - 1)).put("target", id);
        edges.add(edge("e" + edges.size(), id, "sink"));
        ((ArrayNode) graph.get("nodes")).addObject().put("id", id).put("kind", kind).set("config", config);
        assertNotEquals(previous, id);
    }

    private static ObjectNode edge(String id, String source, String target) {
        return JSON.objectNode().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static ObjectNode field(String name, String type, boolean nullable) {
        ObjectNode field = JSON.objectNode().put("name", name).put("type", type).put("nullable", nullable);
        if ("STRING".equals(type) || "BINARY".equals(type)) field.put("maxLength", 256);
        if ("DECIMAL".equals(type)) field.put("precision", 20).put("scale", 4);
        if ("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)) {
            field.put("fractionalSecondPrecision", 6);
        }
        return field;
    }

    private static ObjectNode renamed(ObjectNode field, String name) {
        return field.deepCopy().put("name", name);
    }

    private static ArrayNode fields(ObjectNode... values) {
        ArrayNode fields = JSON.arrayNode();
        for (ObjectNode value : values) fields.add(value);
        return fields;
    }

    private static ObjectNode mapping(String source, String target) {
        return JSON.objectNode().put("source", source).put("target", target);
    }

    private static ObjectNode map(String source, String target) {
        return JSON.objectNode().set("mappings", JSON.arrayNode().add(mapping(source, target)));
    }

    private static JsonNode literal(String type) {
        switch (type) {
            case "INT64": return JSON.numberNode(9007199254740993L);
            case "DECIMAL": return JSON.numberNode(new BigDecimal("12345678901234.5678"));
            case "BOOLEAN": return JSON.booleanNode(true);
            case "BINARY": return JSON.textNode(Base64.getEncoder().encodeToString(new byte[]{0, 1, 127, -128, -1}));
            case "DATE": return JSON.textNode("2026-11-29");
            case "TIME": return JSON.textNode("12:34:56.123456");
            case "LOCAL_DATETIME": return JSON.textNode("2026-11-29T12:34:56.123456");
            case "INSTANT": return JSON.textNode("2026-11-29T12:34:56.123456Z");
            default: return JSON.textNode("中文😀");
        }
    }
}
