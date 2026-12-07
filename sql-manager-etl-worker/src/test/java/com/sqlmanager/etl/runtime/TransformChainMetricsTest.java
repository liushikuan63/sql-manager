package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.LocalDate;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TransformChainMetricsTest {
    @Test void mapFilterAndAssertCountOnlyActualNodeArrivalsIncludingZeroDownstream() throws Exception {
        ArrayNode fields = array(field("v", "INT64"));
        var chain = TransformChain.compile(fields, array(
                step("m", "MAP", object().set("mappings", array(object().put("source", "v").put("target", "v"))), fields, fields),
                step("f", "FILTER", predicate("IS_NOT_NULL", "v"), fields, fields),
                step("a", "ASSERT", predicate("IS_NOT_NULL", "v"), fields, fields)), 1024);
        var metrics = new NodeMetrics(); chain.registerMetrics(metrics);
        assertEquals(3, metrics.snapshots().size());
        assertTrue(metrics.snapshots().stream().allMatch(n -> n.input() == 0 && n.firstError() == null));
        assertNull(chain.apply(row(fields, (Object) null), metrics));
        assertEquals(0, metrics.snapshots().get(2).input());
        assertEquals(4L, chain.apply(row(fields, 4L), metrics).get(0));
        assertCounts(metrics, 0, 2, 2, 0, 0);
        assertCounts(metrics, 1, 2, 1, 1, 0);
        assertCounts(metrics, 2, 1, 1, 0, 0);
    }

    @Test void castFailureUsesRuleAndInputFieldIndexesRatherThanSensitiveNamesOrValues() throws Exception {
        ArrayNode input = array(field("private_value", "STRING"), field("other", "STRING"));
        ArrayNode output = array(field("private_value", "INT64"), field("other", "INT64"));
        var config = object().set("fields", array(output.get(1), output.get(0)));
        var chain = one("TYPE_CAST", input, config, output, 1024);
        var metrics = new NodeMetrics();
        safe(() -> chain.apply(row(input, "secret-token", "1"), metrics));
        assertCounts(metrics, 0, 1, 0, 0, 1);
        assertEquals(new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 1, 0),
                metrics.snapshots().getFirst().firstError());
        String diagnostic = metrics.snapshots().toString();
        assertFalse(diagnostic.contains("secret-token")); assertFalse(diagnostic.contains("private_value"));
        assertEquals(7L, chain.apply(row(input, "7", "2"), metrics).get(0));
        assertCounts(metrics, 0, 2, 1, 0, 1);
    }

    @Test void assertionRejectsUnknownAndCompositeFieldAttributionRemainsUnknown() throws Exception {
        ArrayNode fields = array(field("v", "INT64"));
        var leaf = one("ASSERT", fields, predicate("IS_NOT_NULL", "v"), fields, 1024);
        var metrics = new NodeMetrics(); safe(() -> leaf.apply(row(fields, (Object) null), metrics));
        assertEquals(new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 0, 0),
                metrics.snapshots().getFirst().firstError());
        var composite = object().set("predicate", object().put("op", "AND").set("args",
                array(object().put("op", "IS_NOT_NULL").put("field", "v"), object().put("op", "IS_NULL").put("field", "v"))));
        var chain = one("ASSERT", fields, composite, fields, 1024);
        var other = new NodeMetrics(); safe(() -> chain.apply(row(fields, 1L), other));
        assertNull(other.snapshots().getFirst().firstError().fieldIndex());
        assertCounts(other, 0, 1, 0, 0, 1);
    }

    @Test void nullNumberDateAndTextFailuresKeepExactSafeRuleAttribution() throws Exception {
        ArrayNode integers = array(field("v", "INT64"));
        ArrayNode nonNull = array(field("v", "INT64").put("nullable", false));
        verifyFailure(one("NULL_POLICY", integers, object().set("fields", array(object().put("name", "v").put("action", "FAIL"))),
                nonNull, 1024), row(integers, (Object) null));
        verifyFailure(one("NUMBER", integers, object().set("fields", array(object().put("name", "v").put("action", "ADD")
                .put("operand", "1").put("roundingMode", "UNNECESSARY"))), integers, 1024), row(integers, Long.MAX_VALUE));
        ArrayNode dates = array(field("v", "DATE"));
        verifyFailure(one("DATE", dates, object().set("fields", array(object().put("name", "v").put("action", "ADD")
                .put("unit", "DAYS").put("amount", 1))), dates, 1024), row(dates, LocalDate.MAX));
        ArrayNode strings = array(field("v", "STRING"));
        verifyFailure(one("TEXT", strings, object().set("fields", array(object().put("name", "v").put("action", "PREFIX")
                .put("value", "xx"))), strings, 3), row(strings, "ok"));
    }

    @Test void outputValidationIsAttributedToNodeWithoutInventingRuleOrField() throws Exception {
        ArrayNode fields = array(field("v", "STRING").put("maxLength", 2));
        var chain = one("TEXT", fields, object().set("fields", array(object().put("name", "v").put("action", "PREFIX")
                .put("value", "x"))), fields, 1024);
        var metrics = new NodeMetrics(); safe(() -> chain.apply(row(fields, "ab"), metrics));
        assertCounts(metrics, 0, 1, 0, 0, 1);
        assertNull(metrics.snapshots().getFirst().firstError().ruleIndex());
        assertNull(metrics.snapshots().getFirst().firstError().fieldIndex());
    }

    @Test void invalidSourceIsNotReportedAsTransformRejectionAndReuseIsRunIsolated() throws Exception {
        ArrayNode fields = array(field("v", "STRING"));
        var chain = one("STRING", fields, object().set("fields", array(object().put("name", "v").put("action", "TRIM"))), fields, 3);
        var first = new NodeMetrics(); var second = new NodeMetrics();
        safe(() -> chain.apply(row(fields, "too-long"), first));
        assertCounts(first, 0, 0, 0, 0, 0);
        assertEquals("a", chain.apply(row(fields, " a "), first).get(0));
        assertEquals("b", chain.apply(row(fields, " b "), second).get(0));
        assertEquals("c", chain.apply(row(fields, " c ")).get(0));
        assertCounts(first, 0, 1, 1, 0, 0); assertCounts(second, 0, 1, 1, 0, 0);
    }

    private static void verifyFailure(TransformChain chain, TypedRecord row) {
        var metrics = new NodeMetrics(); safe(() -> chain.apply(row, metrics));
        assertCounts(metrics, 0, 1, 0, 0, 1);
        assertEquals(new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 0, 0),
                metrics.snapshots().getFirst().firstError());
    }
    private static void assertCounts(NodeMetrics metrics, int index, long in, long out, long drop, long reject) {
        var n = metrics.snapshots().get(index);
        assertEquals(in, n.input()); assertEquals(out, n.output()); assertEquals(drop, n.dropped()); assertEquals(reject, n.rejected());
        assertEquals(in, n.output() + n.dropped() + n.rejected());
    }
    private static void safe(org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(IllegalArgumentException.class, action);
        assertEquals("TRANSFORM_VALUE_INVALID", error.getMessage()); assertNull(error.getCause());
        assertEquals(0, error.getSuppressed().length);
    }
    private static TransformChain one(String kind, ArrayNode input, JsonNode config, ArrayNode output, int budget) throws Exception {
        return TransformChain.compile(input, array(step("node", kind, config, input, output)), budget);
    }
    private static ObjectNode predicate(String op, String field) {
        return object().set("predicate", object().put("op", op).put("field", field));
    }
    private static TypedRecord row(ArrayNode fields, Object... values) throws Exception {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), Arrays.asList(values));
    }
    private static ObjectNode field(String name, String type) {
        ObjectNode field = object().put("name", name).put("type", type).put("nullable", true);
        if (type.equals("STRING")) field.put("maxLength", 1024);
        return field;
    }
    private static ObjectNode step(String id, String kind, JsonNode config, ArrayNode in, ArrayNode out) {
        ObjectNode step = object().put("nodeId", id).put("kind", kind);
        step.set("config", config); step.set("inputFields", in); step.set("outputFields", out); return step;
    }
    private static ObjectNode object() { return WorkerJson.JSON.createObjectNode(); }
    private static ArrayNode array(JsonNode... nodes) {
        ArrayNode result = WorkerJson.JSON.createArrayNode(); for (JsonNode node : nodes) result.add(node.deepCopy()); return result;
    }
}
