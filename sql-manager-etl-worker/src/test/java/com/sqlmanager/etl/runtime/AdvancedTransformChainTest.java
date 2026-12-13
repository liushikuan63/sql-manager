package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class AdvancedTransformChainTest {
    private static final int BUDGET = 65_536;

    @Test
    void textTrimmingUsesUnicodeWhitespaceAndPreservesOtherColumnsAndNulls() throws Exception {
        ArrayNode fields = array(field("left", "STRING"), field("right", "STRING"),
                field("both", "STRING"), field("missing", "STRING"), field("id", "INT64"));
        ObjectNode config = policies(rule("left", "LTRIM"), rule("right", "RTRIM"),
                rule("both", "TRIM"), rule("missing", "PREFIX").put("value", "visible-"));
        TypedRecord input = row(fields, "\u2003 x \u2003", "\u2003 x \u2003", "\u2003 x \u2003", null, 0L);
        TypedRecord output = one(fields, "TEXT", config).apply(input);
        assertNotNull(output);
        assertEquals("x \u2003", output.get("left"));
        assertEquals("\u2003 x", output.get("right"));
        assertEquals("x", output.get("both"));
        assertNull(output.get("missing"));
        assertEquals(0L, output.get("id"));
        assertEquals(input.schema(), output.schema());
        assertEquals("\u2003 x \u2003", input.get("both"));
    }

    @Test
    void textCaseMappingRemainsIndependentOfTheProcessLocale() throws Exception {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            ArrayNode fields = array(field("lower", "STRING"), field("upper", "STRING"));
            TransformChain chain = one(fields, "TEXT", policies(rule("lower", "LOWER"), rule("upper", "UPPER")));
            TypedRecord result = chain.apply(row(fields, "I\u0130", "i\u00df"));
            assertEquals("ii\u0307", result.get("lower"));
            assertEquals("ISS", result.get("upper"));
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void textReplaceUsesLiteralNonOverlappingMatchesAndAllowsDeletion() throws Exception {
        ArrayNode fields = array(field("literal", "STRING"), field("overlap", "STRING"), field("delete", "STRING"));
        TransformChain chain = one(fields, "TEXT", policies(
                rule("literal", "REPLACE").put("search", ".").put("replacement", "$1\\"),
                rule("overlap", "REPLACE").put("search", "aa").put("replacement", "b"),
                rule("delete", "REPLACE").put("search", "x").put("replacement", "")));
        TypedRecord output = chain.apply(row(fields, "a.b.", "aaa", "xax"));
        assertEquals("a$1\\b$1\\", output.get("literal"));
        assertEquals("ba", output.get("overlap"));
        assertEquals("a", output.get("delete"));
    }

    @Test
    void textSubstringUsesCodePointsAndSupportsZeroAndOutOfRangeStarts() throws Exception {
        ArrayNode fields = array(field("v", "STRING"));
        assertEquals("\ud83d\ude00\ud801\udc37", applyText(fields, "A\ud83d\ude00\ud801\udc37Z", rule("v", "SUBSTRING").put("start", 1).put("length", 2)));
        assertEquals("A\ud83d\ude00", applyText(fields, "A\ud83d\ude00Z", rule("v", "SUBSTRING").put("start", 0).put("length", 2)));
        assertEquals("", applyText(fields, "\ud83d\ude00", rule("v", "SUBSTRING").put("start", 0).put("length", 0)));
        assertEquals("", applyText(fields, "\ud83d\ude00", rule("v", "SUBSTRING").put("start", 99).put("length", 2)));
        assertEquals("Z", applyText(fields, "A\ud83d\ude00Z", rule("v", "SUBSTRING").put("start", 2).put("length", 1_048_576)));
    }

    @Test
    void textAffixesAcceptEmptyValuesAndCompiledRulesRemainFrozen() throws Exception {
        ArrayNode fields = array(field("v", "STRING"));
        assertEquals("raw", applyText(fields, "raw", rule("v", "PREFIX").put("value", "")));
        assertEquals("raw", applyText(fields, "raw", rule("v", "SUFFIX").put("value", "")));
        assertEquals("before-raw", applyText(fields, "raw", rule("v", "PREFIX").put("value", "before-")));
        ObjectNode config = policies(rule("v", "SUFFIX").put("value", "-after"));
        ArrayNode steps = array(step("text", "TEXT", config, fields));
        TransformChain frozen = TransformChain.compile(fields, steps, BUDGET);
        ((ObjectNode) steps.at("/0/config/fields/0")).put("value", "-changed");
        fields.removeAll();
        assertEquals("raw-after", frozen.apply(row(array(field("v", "STRING")), "raw")).get("v"));
    }

    @Test
    void textExpansionChecksCodePointLengthAndUtf8BytesAtEachStage() throws Exception {
        ArrayNode shortField = array(field("v", "STRING").put("maxLength", 1));
        TransformChain codePoints = one(shortField, "TEXT", policies(rule("v", "PREFIX").put("value", "a")));
        assertValueRejected(() -> codePoints.apply(row(shortField, "\ud83d\ude00")));
        ArrayNode fields = array(field("v", "STRING"));
        for (ObjectNode operation : List.of(rule("v", "PREFIX").put("value", "a"),
                rule("v", "SUFFIX").put("value", "a"),
                rule("v", "REPLACE").put("search", "x").put("replacement", "\ud83d\ude00a"))) {
            TransformChain bytes = TransformChain.compile(fields, array(step("text", "TEXT", policies(operation), fields)), 4);
            assertValueRejected(() -> bytes.apply(row(fields, operation.path("action").asText().equals("REPLACE") ? "x" : "\ud83d\ude00")));
        }
        TransformChain lower = TransformChain.compile(fields,
                array(step("lower", "TEXT", policies(rule("v", "LOWER")), fields)), 2);
        assertValueRejected(() -> lower.apply(row(fields, "\u0130")));
        TransformChain noChange = one(fields, "TEXT", policies(rule("v", "TRIM")));
        assertValueRejected(() -> noChange.apply(row(fields, "\uD800")));
    }

    @Test
    void textRejectsInvalidRulesWithoutExposingTheirContent() {
        ArrayNode fields = array(field("v", "STRING"), field("id", "INT64"));
        List<ObjectNode> invalid = List.of(
                policies(rule("v", "REPLACE").put("search", "").put("replacement", "private-literal")),
                policies(rule("v", "PREFIX").put("value", "x".repeat(1025))),
                policies(rule("v", "REPLACE").put("search", "x".repeat(1025)).put("replacement", "")),
                policies(rule("v", "SUBSTRING").put("start", -1).put("length", 1)),
                policies(rule("v", "SUBSTRING").put("start", 0).put("length", 1_048_577)),
                policies(rule("v", "SUBSTRING").put("start", "0").put("length", 1)),
                policies(rule("v", "SUBSTRING").put("start", 0.5).put("length", 1)),
                policies(rule("id", "TRIM")), policies(rule("missing", "TRIM")),
                policies(rule("v", "SCRIPT")), policies(rule("v", "TRIM").put("expression", "private-expression")),
                policies(rule("v", "TRIM"), rule("v", "LOWER")), policies());
        for (ObjectNode config : invalid) assertCompileRejected(() -> one(fields, "TEXT", config));
    }

    @TestFactory
    Stream<DynamicTest> dateArithmeticAndTruncationPreserveTheDeclaredJavaType() {
        List<DateCase> cases = List.of(
                new DateCase("DATE", "ADD", "YEARS", 1, LocalDate.parse("2024-02-29"), LocalDate.parse("2025-02-28")),
                new DateCase("DATE", "ADD", "MONTHS", -1, LocalDate.parse("2024-03-31"), LocalDate.parse("2024-02-29")),
                new DateCase("DATE", "ADD", "DAYS", 1, LocalDate.parse("2024-02-28"), LocalDate.parse("2024-02-29")),
                new DateCase("DATE", "TRUNCATE", "YEARS", 0, LocalDate.parse("2024-07-08"), LocalDate.parse("2024-01-01")),
                new DateCase("DATE", "TRUNCATE", "MONTHS", 0, LocalDate.parse("2024-07-08"), LocalDate.parse("2024-07-01")),
                new DateCase("DATE", "TRUNCATE", "DAYS", 0, LocalDate.parse("2024-07-08"), LocalDate.parse("2024-07-08")),
                new DateCase("TIME", "ADD", "HOURS", 2, LocalTime.parse("23:30:45.123"), LocalTime.parse("01:30:45.123")),
                new DateCase("TIME", "ADD", "MINUTES", -1, LocalTime.parse("00:00:30"), LocalTime.parse("23:59:30")),
                new DateCase("TIME", "ADD", "SECONDS", 1, LocalTime.parse("23:59:59"), LocalTime.MIDNIGHT),
                new DateCase("TIME", "TRUNCATE", "HOURS", 0, LocalTime.parse("12:34:56.123"), LocalTime.parse("12:00:00")),
                new DateCase("TIME", "TRUNCATE", "MINUTES", 0, LocalTime.parse("12:34:56.123"), LocalTime.parse("12:34:00")),
                new DateCase("TIME", "TRUNCATE", "SECONDS", 0, LocalTime.parse("12:34:56.123"), LocalTime.parse("12:34:56")),
                new DateCase("LOCAL_DATETIME", "ADD", "YEARS", 1, LocalDateTime.parse("2024-02-29T12:34:56.123"), LocalDateTime.parse("2025-02-28T12:34:56.123")),
                new DateCase("LOCAL_DATETIME", "ADD", "MONTHS", 1, LocalDateTime.parse("2024-01-31T12:34:56.123"), LocalDateTime.parse("2024-02-29T12:34:56.123")),
                new DateCase("LOCAL_DATETIME", "ADD", "DAYS", -1, LocalDateTime.parse("2024-03-01T12:34:56.123"), LocalDateTime.parse("2024-02-29T12:34:56.123")),
                new DateCase("LOCAL_DATETIME", "ADD", "HOURS", 1, LocalDateTime.parse("2024-02-29T23:30:00"), LocalDateTime.parse("2024-03-01T00:30:00")),
                new DateCase("LOCAL_DATETIME", "ADD", "MINUTES", 1, LocalDateTime.parse("2024-02-29T23:59:00"), LocalDateTime.parse("2024-03-01T00:00:00")),
                new DateCase("LOCAL_DATETIME", "ADD", "SECONDS", -1, LocalDateTime.parse("2024-03-01T00:00:00"), LocalDateTime.parse("2024-02-29T23:59:59")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "YEARS", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-01-01T00:00:00")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "MONTHS", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-07-01T00:00:00")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "DAYS", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-07-08T00:00:00")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "HOURS", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-07-08T12:00:00")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "MINUTES", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-07-08T12:34:00")),
                new DateCase("LOCAL_DATETIME", "TRUNCATE", "SECONDS", 0, LocalDateTime.parse("2024-07-08T12:34:56.123"), LocalDateTime.parse("2024-07-08T12:34:56")),
                new DateCase("INSTANT", "ADD", "YEARS", 1, Instant.parse("2024-02-29T12:34:56.123Z"), Instant.parse("2025-02-28T12:34:56.123Z")),
                new DateCase("INSTANT", "ADD", "MONTHS", 1, Instant.parse("2024-01-31T12:34:56.123Z"), Instant.parse("2024-02-29T12:34:56.123Z")),
                new DateCase("INSTANT", "ADD", "DAYS", 1, Instant.parse("2024-02-28T12:34:56.123Z"), Instant.parse("2024-02-29T12:34:56.123Z")),
                new DateCase("INSTANT", "ADD", "HOURS", -1, Instant.parse("2024-03-01T00:30:00Z"), Instant.parse("2024-02-29T23:30:00Z")),
                new DateCase("INSTANT", "ADD", "MINUTES", 1, Instant.parse("2024-02-29T23:59:00Z"), Instant.parse("2024-03-01T00:00:00Z")),
                new DateCase("INSTANT", "ADD", "SECONDS", -1, Instant.parse("2024-03-01T00:00:00Z"), Instant.parse("2024-02-29T23:59:59Z")),
                new DateCase("INSTANT", "TRUNCATE", "YEARS", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-01-01T00:00:00Z")),
                new DateCase("INSTANT", "TRUNCATE", "MONTHS", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-07-01T00:00:00Z")),
                new DateCase("INSTANT", "TRUNCATE", "DAYS", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-07-08T00:00:00Z")),
                new DateCase("INSTANT", "TRUNCATE", "HOURS", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-07-08T12:00:00Z")),
                new DateCase("INSTANT", "TRUNCATE", "MINUTES", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-07-08T12:34:00Z")),
                new DateCase("INSTANT", "TRUNCATE", "SECONDS", 0, Instant.parse("2024-07-08T12:34:56.123Z"), Instant.parse("2024-07-08T12:34:56Z")));
        return cases.stream().map(test -> DynamicTest.dynamicTest(test.type() + " " + test.action() + " " + test.unit(), () -> {
            ArrayNode fields = array(field("v", test.type()));
            ObjectNode operation = rule("v", test.action()).put("unit", test.unit());
            if (test.action().equals("ADD")) operation.put("amount", test.amount());
            TransformChain chain = one(fields, "DATE", policies(operation));
            TypedRecord input = row(fields, test.input());
            TypedRecord output = chain.apply(input);
            assertNotNull(output);
            assertEquals(test.expected(), output.get("v"));
            assertEquals(test.input().getClass(), output.get("v").getClass());
            assertEquals(input.schema(), output.schema());
            assertEquals(test.input(), input.get("v"));
            assertNull(chain.apply(row(fields, (Object) null)).get("v"));
        }));
    }

    @Test
    void dateAddZeroPreservesBothFullRangeInstantEndpointsForEveryUnit() throws Exception {
        ArrayNode fields = array(field("v", "INSTANT"));
        for (String unit : List.of("YEARS", "MONTHS", "DAYS", "HOURS", "MINUTES", "SECONDS")) {
            TransformChain chain = one(fields, "DATE", policies(rule("v", "ADD").put("unit", unit).put("amount", 0)));
            assertEquals(Instant.MIN, chain.apply(row(fields, Instant.MIN)).get("v"), unit);
            assertEquals(Instant.MAX, chain.apply(row(fields, Instant.MAX)).get("v"), unit);
        }
    }

    @Test
    void instantDurationUnitsOperateBeyondTheLocalDateTimeRange() throws Exception {
        ArrayNode fields = array(field("v", "INSTANT"));
        for (String unit : List.of("DAYS", "HOURS", "MINUTES", "SECONDS")) {
            long seconds = switch (unit) {
                case "DAYS" -> 86_400L;
                case "HOURS" -> 3_600L;
                case "MINUTES" -> 60L;
                default -> 1L;
            };
            TransformChain add = one(fields, "DATE", policies(rule("v", "ADD").put("unit", unit).put("amount", 1)));
            TransformChain subtract = one(fields, "DATE", policies(rule("v", "ADD").put("unit", unit).put("amount", -1)));
            assertEquals(Instant.MIN.plusSeconds(seconds), add.apply(row(fields, Instant.MIN)).get("v"), unit);
            assertEquals(Instant.MAX.minusSeconds(seconds), subtract.apply(row(fields, Instant.MAX)).get("v"), unit);
            TransformChain truncate = one(fields, "DATE", policies(rule("v", "TRUNCATE").put("unit", unit)));
            assertEquals(Instant.MIN, truncate.apply(row(fields, Instant.MIN.plusNanos(123_456_789))).get("v"), unit);
        }
    }

    @Test
    void dateOverflowProducesTheBoundedValueError() throws Exception {
        ArrayNode dateFields = array(field("v", "DATE"));
        TransformChain dates = one(dateFields, "DATE", policies(rule("v", "ADD").put("unit", "DAYS").put("amount", 1)));
        assertValueRejected(() -> dates.apply(row(dateFields, LocalDate.MAX)));
        ArrayNode instantFields = array(field("v", "INSTANT"));
        TransformChain instants = one(instantFields, "DATE", policies(rule("v", "ADD").put("unit", "SECONDS").put("amount", 1)));
        assertValueRejected(() -> instants.apply(row(instantFields, Instant.MAX)));
    }

    @Test
    void dateRejectsWrongTypesUnitsAmountsDuplicateFieldsAndUnexpectedOptions() {
        ArrayNode dates = array(field("v", "DATE"));
        for (ObjectNode operation : List.of(rule("v", "ADD").put("unit", "HOURS").put("amount", 1),
                rule("v", "ADD").put("unit", "DAYS").put("amount", "0"),
                rule("v", "ADD").put("unit", "DAYS").put("amount", 0.5),
                rule("v", "ADD").put("unit", "DAYS").put("amount", 366_001),
                rule("v", "ADD").put("unit", "DAYS").put("amount", -366_001),
                rule("v", "ADD").put("unit", "WEEKS").put("amount", 1),
                rule("v", "TRUNCATE").put("unit", "DAYS").put("amount", 0),
                rule("v", "ADD").put("unit", "DAYS").put("amount", 0).put("zone", "private-zone"),
                rule("missing", "ADD").put("unit", "DAYS").put("amount", 1))) {
            assertCompileRejected(() -> one(dates, "DATE", policies(operation)));
        }
        ArrayNode time = array(field("v", "TIME"));
        assertCompileRejected(() -> one(time, "DATE", policies(rule("v", "ADD").put("unit", "DAYS").put("amount", 1))));
        ArrayNode string = array(field("v", "STRING"));
        assertCompileRejected(() -> one(string, "DATE", policies(rule("v", "ADD").put("unit", "DAYS").put("amount", 0))));
        assertCompileRejected(() -> one(dates, "DATE", policies(rule("v", "ADD").put("unit", "DAYS").put("amount", 0),
                rule("v", "TRUNCATE").put("unit", "DAYS"))));
    }

    @Test
    void assertAcceptsOnlyTrueAndFailsForFalseAndUnknown() throws Exception {
        ArrayNode fields = array(field("id", "INT64"));
        TransformChain chain = assertion(fields, compare("GE", "id", WorkerJson.JSON.getNodeFactory().numberNode(0)));
        TypedRecord zero = row(fields, 0L);
        TypedRecord accepted = chain.apply(zero);
        assertNotNull(accepted);
        assertEquals(0L, accepted.get("id"));
        assertEquals(zero.schema(), accepted.schema());
        assertValueRejected(() -> chain.apply(row(fields, -1L)));
        assertValueRejected(() -> chain.apply(row(fields, (Object) null)));
        TransformChain isNull = assertion(fields, unary("IS_NULL", "id"));
        assertNotNull(isNull.apply(row(fields, (Object) null)));
        assertValueRejected(() -> isNull.apply(row(fields, 0L)));
    }

    @Test
    void assertRetainsSqlThreeValuedLogicAcrossAndOrAndNot() throws Exception {
        ArrayNode fields = array(field("v", "INT64"), field("guard", "INT64"));
        JsonNode unknown = compare("EQ", "v", WorkerJson.JSON.getNodeFactory().numberNode(1));
        JsonNode yes = compare("EQ", "guard", WorkerJson.JSON.getNodeFactory().numberNode(1));
        JsonNode no = compare("EQ", "guard", WorkerJson.JSON.getNodeFactory().numberNode(2));
        TypedRecord input = row(fields, null, 1L);
        assertNotNull(assertion(fields, logical("OR", unknown, yes)).apply(input));
        assertValueRejected(() -> assertion(fields, logical("AND", unknown, yes)).apply(input));
        assertValueRejected(() -> assertion(fields, logical("OR", unknown, no)).apply(input));
        assertValueRejected(() -> assertion(fields, object().put("op", "NOT").set("arg", unknown)).apply(input));
        assertNotNull(assertion(fields, object().put("op", "NOT").set("arg", logical("AND", unknown, no))).apply(input));
    }

    @Test
    void assertComposesWithTextAndDateAndKeepsDecimalAndBinaryValuesTyped() throws Exception {
        ArrayNode fields = array(field("label", "STRING"), field("day", "DATE"), field("amount", "DECIMAL"), field("bytes", "BINARY"));
        ArrayNode steps = array(
                step("trim", "TEXT", policies(rule("label", "TRIM")), fields),
                step("advance", "DATE", policies(rule("day", "ADD").put("unit", "DAYS").put("amount", 1)), fields),
                step("guard", "ASSERT", object().set("predicate", logical("AND",
                        compare("EQ", "label", WorkerJson.JSON.getNodeFactory().textNode("valid")),
                        compare("EQ", "day", WorkerJson.JSON.getNodeFactory().textNode("2024-02-29")),
                        compare("GE", "amount", WorkerJson.JSON.getNodeFactory().numberNode(new BigDecimal("0.00"))),
                        compare("EQ", "bytes", WorkerJson.JSON.getNodeFactory().textNode("AQI=")))), fields));
        TransformChain chain = TransformChain.compile(fields, steps, BUDGET);
        TypedRecord input = row(fields, "  valid  ", LocalDate.parse("2024-02-28"), new BigDecimal("0.00"), new byte[]{1, 2});
        TypedRecord result = chain.apply(input);
        assertNotNull(result);
        assertEquals("valid", result.get("label"));
        assertEquals(LocalDate.parse("2024-02-29"), result.get("day"));
        assertEquals(new BigDecimal("0.00"), result.get("amount"));
        assertArrayEquals(new byte[]{1, 2}, (byte[]) result.get("bytes"));
        assertEquals("  valid  ", input.get("label"));
    }

    @Test
    void assertRejectsMalformedPredicatesAndSchemaForgeries() {
        ArrayNode fields = array(field("v", "INT64"));
        for (JsonNode predicate : List.of(object(), unary("SQL", "v"),
                compare("EQ", "v", WorkerJson.JSON.nullNode()),
                compare("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("0")),
                compare("EQ", "private-field", WorkerJson.JSON.getNodeFactory().numberNode(0)),
                object().put("op", "NOT"), logical("AND", unary("IS_NULL", "v")))) {
            assertCompileRejected(() -> assertion(fields, predicate));
        }
        ObjectNode forged = step("guard", "ASSERT", object().set("predicate", unary("IS_NOT_NULL", "v")), fields);
        ((ObjectNode) forged.at("/outputFields/0")).put("nullable", false);
        assertCompileRejected(() -> TransformChain.compile(fields, array(forged), BUDGET));
        ArrayNode string = array(field("v", "STRING"));
        ObjectNode text = step("text", "TEXT", policies(rule("v", "TRIM")), string);
        ((ObjectNode) text.at("/outputFields/0")).put("maxLength", 20);
        assertCompileRejected(() -> TransformChain.compile(string, array(text), BUDGET));
        ArrayNode instant = array(field("v", "INSTANT"));
        ObjectNode date = step("date", "DATE", policies(rule("v", "ADD").put("unit", "SECONDS").put("amount", 0)), instant);
        ((ObjectNode) date.at("/outputFields/0")).put("fractionalSecondPrecision", 3);
        assertCompileRejected(() -> TransformChain.compile(instant, array(date), BUDGET));
    }

    private static Object applyText(ArrayNode fields, String value, ObjectNode operation) throws Exception {
        return one(fields, "TEXT", policies(operation)).apply(row(fields, value)).get("v");
    }

    private static TransformChain assertion(ArrayNode fields, JsonNode predicate) throws IOException {
        return one(fields, "ASSERT", object().set("predicate", predicate.deepCopy()));
    }

    private static TransformChain one(ArrayNode fields, String kind, JsonNode config) throws IOException {
        return TransformChain.compile(fields, array(step("operator", kind, config, fields)), BUDGET);
    }

    private static ObjectNode field(String name, String type) {
        ObjectNode result = object().put("name", name).put("type", type).put("nullable", true);
        switch (type) {
            case "STRING", "BINARY" -> result.put("maxLength", 10_000);
            case "DECIMAL" -> result.put("precision", 20).put("scale", 2);
            case "TIME", "LOCAL_DATETIME", "INSTANT" -> result.put("fractionalSecondPrecision", 9);
            default -> { }
        }
        return result;
    }

    private static ObjectNode step(String id, String kind, JsonNode config, ArrayNode fields) {
        ObjectNode result = object().put("nodeId", id).put("kind", kind);
        result.set("config", config.deepCopy());
        result.set("inputFields", fields.deepCopy());
        result.set("outputFields", fields.deepCopy());
        return result;
    }

    private static ObjectNode policies(ObjectNode... rules) { return object().set("fields", array(rules)); }
    private static ObjectNode rule(String name, String action) { return object().put("name", name).put("action", action); }
    private static ObjectNode unary(String op, String field) { return object().put("op", op).put("field", field); }
    private static ObjectNode compare(String op, String field, JsonNode value) { return unary(op, field).set("value", value.deepCopy()); }
    private static ObjectNode logical(String op, JsonNode... args) { return object().put("op", op).set("args", array(args)); }
    private static ObjectNode object() { return WorkerJson.JSON.createObjectNode(); }

    private static ArrayNode array(JsonNode... nodes) {
        ArrayNode result = WorkerJson.JSON.createArrayNode();
        for (JsonNode node : nodes) result.add(node.deepCopy());
        return result;
    }

    private static TypedRecord row(ArrayNode fields, Object... values) throws IOException {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), Arrays.asList(values));
    }

    private static void assertCompileRejected(Executable action) {
        IOException failure = assertThrows(IOException.class, action);
        assertEquals("TRANSFORM_INVALID", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static void assertValueRejected(Executable action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action);
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private record DateCase(String type, String action, String unit, int amount, Object input, Object expected) { }
}
