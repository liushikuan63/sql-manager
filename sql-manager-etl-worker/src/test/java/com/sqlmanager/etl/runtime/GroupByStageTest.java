package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.StatefulChainSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** GROUP BY with exact COUNT/SUM/MIN/MAX, zero-input rules, budgets and cancellation. */
@Timeout(20)
class GroupByStageTest {
    private static final ArrayNode SOURCE = array(field("g", "INT64"), field("v", "INT64"));

    private static ObjectNode groupConfig(ArrayNode groupBy, ArrayNode aggregates) {
        ObjectNode config = object();
        config.set("groupBy", groupBy.deepCopy());
        config.set("aggregates", aggregates.deepCopy());
        return config;
    }

    private static ArrayNode strings(String... names) {
        ArrayNode result = array();
        for (String name : names) result.add(name);
        return result;
    }

    private static TransformChain grouped(ArrayNode source, ArrayNode groupBy, ArrayNode aggregates,
                                          ArrayNode output) throws java.io.IOException {
        return chain(source, step("g", "GROUP_BY", groupConfig(groupBy, aggregates), source, output));
    }

    private static ArrayNode output(String... declarations) {
        ArrayNode result = array();
        for (int i = 0; i < declarations.length; i += 2) {
            String name = declarations[i];
            String type = declarations[i + 1];
            ObjectNode field = field(name, type);
            field.put("nullable", type.equals("INT64") && name.startsWith("cnt") ? false : true);
            result.add(field);
        }
        return result;
    }

    @Test void zeroInputGlobalAggregateEmitsOneRowWithZeroCountAndNullAggregates() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null), aggregate("s", "SUM", "v"),
                aggregate("mn", "MIN", "v"), aggregate("mx", "MAX", "v"));
        ArrayNode out = array(
                field("cnt", "INT64").put("nullable", false),
                field("s", "INT64").put("nullable", true),
                field("mn", "INT64").put("nullable", true),
                field("mx", "INT64").put("nullable", true));
        TransformChain chain = grouped(SOURCE, array(), aggregates, out);
        List<TypedRecord> output = run(chain, List.of());
        assertEquals(1, output.size());
        assertEquals(0L, output.get(0).get("cnt"));
        assertNull(output.get(0).get("s"));
        assertNull(output.get(0).get("mn"));
        assertNull(output.get(0).get("mx"));
    }

    @Test void zeroInputGroupedAggregateEmitsNoRows() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        TransformChain chain = grouped(SOURCE, strings("g"), aggregates, out);
        assertEquals(List.of(), run(chain, List.of()));
    }

    @Test void countStarCountsEveryRowWhileCountFieldSkipsNulls() throws Exception {
        ArrayNode source = array(field("g", "INT64"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("star", "COUNT", null), aggregate("field", "COUNT", "v"));
        ArrayNode out = array(field("g", "INT64"),
                field("star", "INT64").put("nullable", false), field("field", "INT64").put("nullable", false));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        List<TypedRecord> output = run(chain, List.of(
                row(source, 1L, 10L), row(source, 1L, null), row(source, 1L, 20L)));
        assertEquals(1, output.size());
        assertEquals(3L, output.get(0).get("star"), "COUNT(*) counts every row of the group");
        assertEquals(2L, output.get(0).get("field"), "COUNT(field) skips NULL values");
    }

    @Test void anAllNullGroupStillExistsAndOnlyCountStarSeesItsRows() throws Exception {
        ArrayNode source = array(field("g", "INT64"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("star", "COUNT", null), aggregate("s", "SUM", "v"),
                aggregate("mn", "MIN", "v"));
        ArrayNode out = array(field("g", "INT64"),
                field("star", "INT64").put("nullable", false),
                field("s", "INT64").put("nullable", true), field("mn", "INT64").put("nullable", true));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        List<TypedRecord> output = run(chain, List.of(
                row(source, 7L, null), row(source, 7L, null)));
        assertEquals(1, output.size());
        assertEquals(7L, output.get(0).get("g"));
        assertEquals(2L, output.get(0).get("star"));
        assertNull(output.get(0).get("s"));
        assertNull(output.get(0).get("mn"));
    }

    @Test void zeroValuesAreRetainedInsteadOfTreatedAsAbsent() throws Exception {
        ArrayNode source = array(field("g", "INT64"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("s", "SUM", "v"), aggregate("mn", "MIN", "v"),
                aggregate("mx", "MAX", "v"));
        ArrayNode out = array(field("g", "INT64"),
                field("s", "INT64").put("nullable", true), field("mn", "INT64").put("nullable", true),
                field("mx", "INT64").put("nullable", true));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        List<TypedRecord> output = run(chain, List.of(row(source, 1L, 0L)));
        assertEquals(1, output.size());
        assertEquals(0L, output.get(0).get("s"), "A zero SUM is 0, not NULL");
        assertEquals(0L, output.get(0).get("mn"));
        assertEquals(0L, output.get(0).get("mx"));
    }

    @Test void minAndMaxUseNaturalOrderForEverySupportedType() throws Exception {
        for (String type : List.of("INT64", "STRING", "BOOLEAN", "DATE")) {
            ArrayNode source = array(field("g", "INT64"), field("v", type));
            ArrayNode aggregates = array(aggregate("mn", "MIN", "v"), aggregate("mx", "MAX", "v"));
            ObjectNode mn = field("mn", type).put("nullable", true);
            ObjectNode mx = field("mx", type).put("nullable", true);
            ArrayNode out = array(field("g", "INT64"), mn, mx);
            TransformChain chain = grouped(source, strings("g"), aggregates, out);
            Object low = switch (type) {
                case "INT64" -> -5L;
                case "STRING" -> "aaa";
                case "BOOLEAN" -> false;
                default -> java.time.LocalDate.parse("2020-01-01");
            };
            Object high = switch (type) {
                case "INT64" -> 9L;
                case "STRING" -> "zzz";
                case "BOOLEAN" -> true;
                default -> java.time.LocalDate.parse("2025-01-01");
            };
            List<TypedRecord> output = run(chain, List.of(row(source, 1L, high), row(source, 1L, low)));
            assertEquals(low, output.get(0).get("mn"), type + " MIN");
            assertEquals(high, output.get(0).get("mx"), type + " MAX");
        }
    }

    @Test void int64SumOverflowIsADataErrorNotABudgetError() throws Exception {
        ArrayNode source = array(field("g", "INT64"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("s", "SUM", "v"));
        ArrayNode out = array(field("g", "INT64"), field("s", "INT64").put("nullable", true));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(source, 1L, Long.MAX_VALUE), ignored -> fail("buffered"));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> execution.accept(row(source, 1L, 1L), ignored -> fail("buffered")));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
    }

    @Test void decimalSumIsExactAndUsesTheDeclaredSourceScale() throws Exception {
        ArrayNode source = array(field("g", "INT64"),
                field("v", "DECIMAL").put("precision", 20).put("scale", 4));
        ArrayNode aggregates = array(aggregate("s", "SUM", "v"));
        ArrayNode out = array(field("g", "INT64"),
                field("s", "DECIMAL").put("precision", 38).put("scale", 4).put("nullable", true));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        List<BigDecimal> inputs = List.of(new BigDecimal("0.1000"), new BigDecimal("0.2000"),
                new BigDecimal("1.2345"), new BigDecimal("0.0001"));
        List<TypedRecord> rows = new ArrayList<>();
        for (BigDecimal value : inputs) rows.add(row(source, 1L, value));
        // Independent expectation: plain BigDecimal addition, then the declared scale.
        BigDecimal expected = BigDecimal.ZERO;
        for (BigDecimal value : inputs) expected = expected.add(value);
        List<TypedRecord> output = run(chain, rows);
        assertEquals(expected.setScale(4), output.get(0).get("s"));
        assertEquals(new BigDecimal("1.5346"), output.get(0).get("s"));
        assertEquals(4, ((BigDecimal) output.get(0).get("s")).scale());
    }

    @Test void sumOfDecimalDeclaresPrecision38AndTheSourceScale() throws Exception {
        ArrayNode source = array(field("g", "INT64"),
                field("v", "DECIMAL").put("precision", 12).put("scale", 3));
        ArrayNode aggregates = array(aggregate("s", "SUM", "v"));
        ArrayNode out = array(field("g", "INT64"),
                field("s", "DECIMAL").put("precision", 38).put("scale", 3).put("nullable", true));
        TransformChain chain = grouped(source, strings("g"), aggregates, out);
        assertEquals(38, chain.outputSchema().field("s").precision());
        assertEquals(3, chain.outputSchema().field("s").scale());
        assertTrue(chain.outputSchema().field("s").nullable());
    }

    @Test void outputSchemaOrderIsGroupByFieldsThenAggregatesInDeclarationOrder() throws Exception {
        ArrayNode source = array(field("a", "INT64"), field("b", "STRING"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("mx", "MAX", "v"), aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("b", "STRING"), field("a", "INT64"),
                field("mx", "INT64").put("nullable", true), field("cnt", "INT64").put("nullable", false));
        TransformChain chain = grouped(source, strings("b", "a"), aggregates, out);
        assertEquals(List.of("b", "a", "mx", "cnt"),
                chain.outputSchema().fields().stream().map(f -> f.name()).toList());
        // MIN/MAX reuse the source constraints; COUNT is a non-nullable INT64.
        assertEquals(RecordSnapshotSupport.FieldSpec.class,
                chain.outputSpecs().get(2).getClass());
        assertEquals("mx", chain.outputSpecs().get(2).field().name());
        assertEquals("INT64", chain.outputSpecs().get(2).field().type().name());
        assertTrue(chain.outputSpecs().get(2).field().nullable(), "MAX is nullable even over a required source");
        assertFalse(chain.outputSpecs().get(3).field().nullable(), "COUNT is never nullable");
    }

    @Test void globalAggregateProducesExactlyOneRowRegardlessOfInputSize() throws Exception {
        ArrayNode source = array(field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null), aggregate("s", "SUM", "v"));
        ArrayNode out = array(field("cnt", "INT64").put("nullable", false),
                field("s", "INT64").put("nullable", true));
        TransformChain chain = grouped(source, array(), aggregates, out);
        List<TypedRecord> output = run(chain, List.of(row(source, 1L), row(source, 2L), row(source, 3L)));
        assertEquals(1, output.size());
        assertEquals(3L, output.get(0).get("cnt"));
        assertEquals(6L, output.get(0).get("s"));
    }

    @Test void multipleGroupsAreEmittedOnceEachInFirstSeenOrder() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        TransformChain chain = grouped(SOURCE, strings("g"), aggregates, out);
        List<TypedRecord> output = run(chain, List.of(
                row(SOURCE, 2L, 0L), row(SOURCE, 1L, 0L), row(SOURCE, 2L, 0L), row(SOURCE, 3L, 0L)));
        assertEquals(List.of(2L, 1L, 3L), values(output, "g"));
        assertEquals(List.of(2L, 1L, 1L), values(output, "cnt"));
    }

    @Test void maxGroupsBreachIsAStateLimit() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        ObjectNode config = groupConfig(strings("g"), aggregates).put("maxGroups", 2);
        TransformChain chain = chain(SOURCE, step("g", "GROUP_BY", config, SOURCE, out));
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(SOURCE, 1L, 0L), ignored -> fail("buffered"));
        execution.accept(row(SOURCE, 2L, 0L), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(SOURCE, 3L, 0L), ignored -> fail("buffered")));
        assertThrows(IllegalStateException.class, () -> execution.finish(ignored -> fail("no partial groups")));
    }

    @Test void maxStateBytesBreachIsAStateLimit() throws Exception {
        ArrayNode source = array(field("g", "STRING"), field("v", "INT64"));
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "STRING"), field("cnt", "INT64").put("nullable", false));
        ObjectNode config = groupConfig(strings("g"), aggregates).put("maxStateBytes", 1024);
        TransformChain chain = chain(source, step("g", "GROUP_BY", config, source, out));
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(source, "x".repeat(900), 0L), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(source, "y".repeat(900), 0L), ignored -> fail("buffered")));
    }

    @Test void cancellationBeforeFlushEmitsNoPartialGroups() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        TransformChain chain = grouped(SOURCE, strings("g"), aggregates, out);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(SOURCE, 1L, 0L), ignored -> fail("buffered"));
        List<TypedRecord> output = new ArrayList<>();
        try {
            Thread.currentThread().interrupt();
            assertEquals(FailureCode.CANCELLED, cancelledCode(() -> execution.finish(output::add)));
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), output);
    }

    @Test void groupByConfigShapesAreStrictlyValidated() {
        ArrayNode source = array(field("a", "INT64"), field("b", "INT64"), field("s", "STRING"));
        ArrayNode out = array(field("a", "INT64"), field("cnt", "INT64").put("nullable", false));
        ArrayNode count = array(aggregate("cnt", "COUNT", null));
        // names may not collide, must exist, groupBy at most 8 and aggregates 1..16
        assertInvalid(() -> grouped(source, strings("a"), array(aggregate("a", "COUNT", null)), out));
        assertInvalid(() -> grouped(source, strings("missing"), count, out));
        assertInvalid(() -> grouped(source, strings("a", "a"), count, out));
        assertInvalid(() -> grouped(source, strings("a"), array(), out));
        ArrayNode nine = array();
        for (int i = 0; i < 9; i++) nine.add("a");
        assertInvalid(() -> grouped(source, nine, count, out));
        ArrayNode seventeen = array();
        for (int i = 0; i < 17; i++) seventeen.add(aggregate("c" + i, "COUNT", null));
        assertInvalid(() -> grouped(source, strings("a"), seventeen, out));
        assertInvalid(() -> grouped(source, strings("a"),
                array(aggregate("cnt", "MEDIAN", "b")), out));
        assertInvalid(() -> grouped(source, strings("a"),
                array(aggregate("cnt", "SUM", null)), out));
        assertInvalid(() -> grouped(source, strings("a"),
                array(aggregate("cnt", "SUM", "s")), out));
        assertInvalid(() -> grouped(source, strings("a"),
                array(aggregate("cnt", "MIN", "missing")), out));
        assertInvalid(() -> grouped(source, strings("a"),
                array(aggregate("cnt", "COUNT", "b"), aggregate("cnt", "COUNT", null)), out));
        ObjectNode extra = groupConfig(strings("a"), count).put("unexpected", true);
        assertInvalid(() -> chain(source, step("g", "GROUP_BY", extra, source, out)));
        ObjectNode badGroups = groupConfig(strings("a"), count).put("maxGroups", 0);
        assertInvalid(() -> chain(source, step("g", "GROUP_BY", badGroups, source, out)));
        ObjectNode badBytes = groupConfig(strings("a"), count).put("maxStateBytes", 1023);
        assertInvalid(() -> chain(source, step("g", "GROUP_BY", badBytes, source, out)));
    }

    @Test void minAndMaxRejectBinarySourcesWhileCountAcceptsThem() {
        ArrayNode source = array(field("g", "INT64"), field("blob", "BINARY"));
        ArrayNode out = array(field("g", "INT64"), field("mn", "BINARY").put("nullable", true));
        assertInvalid(() -> grouped(source, strings("g"), array(aggregate("mn", "MIN", "blob")), out));
        ArrayNode countOut = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        assertDoesNotThrow(() -> grouped(source, strings("g"),
                array(aggregate("cnt", "COUNT", "blob")), countOut));
    }

    @Test void sumAcceptsOnlyInt64AndDecimal() {
        ArrayNode source = array(field("g", "INT64"), field("s", "STRING"));
        ArrayNode out = array(field("g", "INT64"), field("s", "STRING").put("nullable", true));
        assertInvalid(() -> grouped(source, strings("g"), array(aggregate("s", "SUM", "s")), out));
    }

    @Test void inputEqualsOutputPlusDroppedForGroupedAggregates() throws Exception {
        ArrayNode aggregates = array(aggregate("cnt", "COUNT", null));
        ArrayNode out = array(field("g", "INT64"), field("cnt", "INT64").put("nullable", false));
        TransformChain chain = grouped(SOURCE, strings("g"), aggregates, out);
        NodeMetrics metrics = new NodeMetrics();
        TransformChain.Execution execution = chain.execution(metrics);
        List<TypedRecord> output = new ArrayList<>();
        for (long value : new long[]{1, 1, 2, 2, 2}) execution.accept(row(SOURCE, value, 0L), output::add);
        execution.finish(output::add);
        NodeMetrics.Snapshot snapshot = metrics.snapshots().getFirst();
        assertEquals(5, snapshot.input());
        assertEquals(2, snapshot.output());
        assertEquals(3, snapshot.dropped());
        assertEquals(0, snapshot.rejected());
        assertEquals(snapshot.input(), snapshot.output() + snapshot.dropped() + snapshot.rejected());
    }

    @Test void sumDeclaresNullableTrueEvenForANonNullableSource() throws Exception {
        ArrayNode source = array(field("g", "INT64"));
        ObjectNode required = field("v", "INT64").put("nullable", false);
        ArrayNode withValue = array(source.get(0), required);
        ArrayNode aggregates = array(aggregate("s", "SUM", "v"));
        ArrayNode out = array(field("g", "INT64"), field("s", "INT64").put("nullable", true));
        TransformChain chain = grouped(withValue, strings("g"), aggregates, out);
        assertTrue(chain.outputSchema().field("s").nullable(), "An empty SUM must be expressible as NULL");
        assertEquals(List.of(), run(chain, List.of()));
    }
}
