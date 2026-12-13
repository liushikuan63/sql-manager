package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlSchemaDiff.Result;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EXP-14A A1/A2: schema-policy-v1 verdicts, exact (code, path) sets and display semantics. */
class EtlSchemaDiffTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private static final String ID = "id";
    private static final String AMOUNT = "amount";
    private static final String NAME = "name";

    // ------------------------------------------------------------------ field order and identity

    @Test
    void trailingFieldIsCompatibleAndOnlyReportsTheAppend() {
        Result result = compare(
                sink(column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2),
                        column(NAME, "STRING", true, 64)));
        assertEquals(EtlSchemaDiff.COMPATIBLE, result.verdict);
        assertEquals(Arrays.asList("FIELD_ADDED@/2"), codes(result.changes));
        assertEquals(EtlSchemaDiff.MISSING, result.changes.get(0).get("before"));
        assertTrue(String.valueOf(result.changes.get(0).get("after")).contains("\"name\":\"name\""));
        assertFalse(result.truncated);
    }

    @Test
    void middleInsertRequiresReviewWithBothCodesAtTheSamePath() {
        Result result = compare(
                sink(column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(ID, "INT64", false), column(NAME, "STRING", true, 64),
                        column(AMOUNT, "DECIMAL", false, 10, 2)));
        assertEquals(EtlSchemaDiff.REVIEW_REQUIRED, result.verdict);
        assertEquals(Arrays.asList("FIELD_ADDED@/1", "ORDER_CHANGED@/1"), codes(result.changes));
    }

    @Test
    void removedFieldIsIncompatibleAndShowsTheWholeDescriptor() {
        Result result = compare(
                sink(column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(ID, "INT64", false)));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict);
        assertEquals(Arrays.asList("FIELD_REMOVED@/1"), codes(result.changes));
        assertEquals(EtlSchemaDiff.MISSING, result.changes.get(0).get("after"));
        assertTrue(String.valueOf(result.changes.get(0).get("before"))
                .contains("\"precision\":10,\"scale\":2"));
    }

    @Test
    void pureReorderRequiresReviewWithoutAnyFieldCode() {
        Result result = compare(
                sink(column(ID, "INT64", false), column(NAME, "STRING", true, 64)),
                sink(column(NAME, "STRING", true, 64), column(ID, "INT64", false)));
        assertEquals(EtlSchemaDiff.REVIEW_REQUIRED, result.verdict);
        assertEquals(Arrays.asList("ORDER_CHANGED@/0"), codes(result.changes));
        // The reported pair is the baseline field at that position and the candidate field now there.
        assertTrue(String.valueOf(result.changes.get(0).get("before")).contains("\"name\":\"id\""));
        assertTrue(String.valueOf(result.changes.get(0).get("after")).contains("\"name\":\"name\""));
    }

    @Test
    void identicalSchemasHaveEqualHashAndNoChanges() {
        Map<String, EtlSchemaDiff.NodeSchema> base = sink(column(ID, "INT64", false));
        Map<String, EtlSchemaDiff.NodeSchema> candidate = sink(column(ID, "INT64", false));
        assertEquals(base.get("sink").schemaHash, candidate.get("sink").schemaHash);
        Result result = EtlSchemaDiff.compare(base, candidate, EtlSchemaDiff.DEFAULT_LIMIT);
        assertEquals(EtlSchemaDiff.COMPATIBLE, result.verdict);
        assertTrue(result.changes.isEmpty());
        assertEquals(0, result.changeCount());
        // Both schema-bearing nodes of the fixture are reported; the sink has a single field.
        assertEquals(2, result.nodes.size());
        assertEquals("sink", result.nodes.get(0).get("nodeId"));
        assertEquals(1, result.nodes.get(0).get("fieldCount"));
    }

    @Test
    void reorderChangesTheSchemaHashWithoutChangingFieldCount() {
        Map<String, EtlSchemaDiff.NodeSchema> first = sink(
                column(ID, "INT64", false), column(NAME, "STRING", true, 8));
        Map<String, EtlSchemaDiff.NodeSchema> second = sink(
                column(NAME, "STRING", true, 8), column(ID, "INT64", false));
        assertNotEquals(first.get("sink").schemaHash, second.get("sink").schemaHash);
        assertEquals(first.get("sink").fieldCount(), second.get("sink").fieldCount());
        assertTrue(first.get("sink").schemaHash.matches("[0-9a-f]{64}"));
        assertEquals(EtlJdbcCompiler.hash(first.get("sink").fieldsJson()), first.get("sink").schemaHash);
    }

    // ------------------------------------------------------------------ attributes

    @Test
    void typeChangeIsIncompatibleAndSuppressesAttributeNoise() {
        Result result = compare(
                sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "STRING", false, 64)));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict);
        assertEquals(Arrays.asList("TYPE_CHANGED@/0"), codes(result.changes));
    }

    @Test
    void nullabilityIsRelaxedToCompatibleAndTightenedToIncompatible() {
        Result relaxed = compare(sink(column(NAME, "STRING", false, 8)), sink(column(NAME, "STRING", true, 8)));
        assertEquals(EtlSchemaDiff.COMPATIBLE, relaxed.verdict);
        assertEquals(Arrays.asList("NULLABILITY_RELAXED@/0"), codes(relaxed.changes));
        Result tightened = compare(sink(column(NAME, "STRING", true, 8)), sink(column(NAME, "STRING", false, 8)));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, tightened.verdict);
        assertEquals(Arrays.asList("NULLABILITY_TIGHTENED@/0"), codes(tightened.changes));
    }

    @Test
    void decimalWideningKeepsIntegerDigitsAndStaysCompatible() {
        Result widened = compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 12, 2)));
        assertEquals(EtlSchemaDiff.COMPATIBLE, widened.verdict);
        assertEquals(Arrays.asList("PRECISION_WIDENED@/0"), codes(widened.changes));
        // Precision and scale growing by the same amount keeps the integer digits identical.
        assertEquals(Arrays.asList("PRECISION_WIDENED@/0"),
                codes(compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                        sink(column(AMOUNT, "DECIMAL", false, 13, 5))).changes));
    }

    @Test
    void decimalNarrowingIsIncompatibleInEveryDirection() {
        for (int[] candidate : new int[][]{{9, 2}, {10, 1}, {10, 4}}) {
            Result result = compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                    sink(column(AMOUNT, "DECIMAL", false, candidate[0], candidate[1])));
            assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict,
                    "candidate precision=" + candidate[0] + " scale=" + candidate[1]);
            assertTrue(codes(result.changes).contains("PRECISION_NARROWED@/0"),
                    codes(result.changes).toString());
        }
    }

    @Test
    void scaleGrowthThatShrinksIntegerDigitsReportsBothPolicyRows() {
        Result result = compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 10, 4)));
        // Both policy rows match, so both codes appear and the verdict is the maximum severity.
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict);
        assertEquals(Arrays.asList("PRECISION_NARROWED@/0", "SCALE_WIDENED@/0"), codes(result.changes));
    }

    @Test
    void precisionAboveTheSupportedCeilingRequiresReview() {
        Result result = compare(sink(column(AMOUNT, "DECIMAL", false, 38, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 1001, 2)));
        assertEquals(EtlSchemaDiff.REVIEW_REQUIRED, result.verdict);
        assertEquals(Arrays.asList("PRECISION_LIMIT@/0", "PRECISION_WIDENED@/0"), codes(result.changes));
    }

    @Test
    void stringLengthWidensCompatiblyAndNarrowsIncompatibly() {
        assertEquals(Arrays.asList("LENGTH_WIDENED@/0"),
                codes(compare(sink(column(NAME, "STRING", true, 64)),
                        sink(column(NAME, "STRING", true, 128))).changes));
        Result narrowed = compare(sink(column(NAME, "STRING", true, 64)),
                sink(column(NAME, "STRING", true, 32)));
        assertEquals(Arrays.asList("LENGTH_NARROWED@/0"), codes(narrowed.changes));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, narrowed.verdict);
        // BINARY obeys the same maxLength rule.
        assertEquals(Arrays.asList("LENGTH_NARROWED@/0"),
                codes(compare(sink(column(NAME, "BINARY", true, 64)),
                        sink(column(NAME, "BINARY", true, 8))).changes));
    }

    @Test
    void fractionalSecondsFollowTheCompilerDigitsRuleOnBothDialects() {
        // MYSQL keeps fractional digits inside COLUMN_SIZE: LOCAL_DATETIME base is 19.
        assertEquals(Arrays.asList("FRACTION_WIDENED@/0"),
                codes(compare(mysqlTime(0), mysqlTime(3)).changes));
        Result narrowed = compare(mysqlTime(3), mysqlTime(0));
        assertEquals(Arrays.asList("FRACTION_NARROWED@/0"), codes(narrowed.changes));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, narrowed.verdict);
        // PostgreSQL reads DECIMAL_DIGITS directly.
        assertEquals(Arrays.asList("FRACTION_WIDENED@/0"),
                codes(compare(postgresTime(3), postgresTime(6)).changes));
        Result dropped = compare(postgresTime(6), postgresTime(0));
        assertEquals(Arrays.asList("FRACTION_NARROWED@/0"), codes(dropped.changes));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, dropped.verdict);
    }

    @Test
    void primaryKeyIsOnlyDeclaredForSinkAndFollowsThePositionRule() {
        // Trailing key addition on the last field is compatible.
        Result trailing = compare(
                sink(new String[]{}, column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(new String[]{AMOUNT}, column(ID, "INT64", false),
                        column(AMOUNT, "DECIMAL", false, 10, 2)));
        assertEquals(Arrays.asList("PRIMARY_KEY_ADDED@/1"), codes(trailing.changes));
        assertEquals(EtlSchemaDiff.COMPATIBLE, trailing.verdict);
        // The same addition on a non-trailing field needs review.
        Result nonTrailing = compare(
                sink(new String[]{}, column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(new String[]{ID}, column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2)));
        assertEquals(Arrays.asList("PRIMARY_KEY_ADDED@/0"), codes(nonTrailing.changes));
        assertEquals(EtlSchemaDiff.REVIEW_REQUIRED, nonTrailing.verdict);
        Result removed = compare(
                sink(new String[]{ID}, column(ID, "INT64", false)),
                sink(new String[]{}, column(ID, "INT64", false)));
        assertEquals(Arrays.asList("PRIMARY_KEY_REMOVED@/0"), codes(removed.changes));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, removed.verdict);
        // A SOURCE never carries a primaryKey descriptor, so the same key list changes nothing there.
        assertEquals(EtlSchemaDiff.COMPATIBLE, compare(
                source(new String[]{"id"}, column(ID, "INT64", false)),
                source(new String[]{"id"}, column(ID, "INT64", false))).verdict);
    }

    @Test
    void unsignedAndGeneratedAttributesAreUnsupported() {
        ObjectNode base = column(ID, "INT64", false);
        ObjectNode unsigned = column(ID, "INT64", false).put("unsigned", true);
        Result result = compare(sink(base), sink(unsigned));
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict);
        assertEquals(Arrays.asList("UNSUPPORTED_ATTRIBUTE@/0"), codes(result.changes));
        ObjectNode generated = column(ID, "INT64", false).put("generated", true);
        assertEquals(Arrays.asList("UNSUPPORTED_ATTRIBUTE@/0"), codes(compare(sink(base), sink(generated)).changes));
    }

    // ------------------------------------------------------------------ nodes

    @Test
    void removedNodeIsIncompatibleAndAddedNodeIsCompatible() {
        Map<String, EtlSchemaDiff.NodeSchema> both = EtlSchemaDiff.schemas(
                snapshot(new String[]{}, column(ID, "INT64", false)), true);
        Map<String, EtlSchemaDiff.NodeSchema> sinkOnly = EtlSchemaDiff.schemas(
                snapshotWithoutSource(column(ID, "INT64", false)), true);
        Result removed = EtlSchemaDiff.compare(both, sinkOnly, EtlSchemaDiff.DEFAULT_LIMIT);
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, removed.verdict);
        assertEquals(Arrays.asList("NODE_REMOVED@/"), codes(removed.changes));
        Result added = EtlSchemaDiff.compare(sinkOnly, both, EtlSchemaDiff.DEFAULT_LIMIT);
        assertEquals(EtlSchemaDiff.COMPATIBLE, added.verdict);
        assertEquals(Arrays.asList("NODE_ADDED@/"), codes(added.changes));
        assertEquals(EtlSchemaDiff.MISSING, added.changes.get(0).get("before"));
    }

    @Test
    void everySchemaBearingNodeIsComparedWithItsOwnRole() {
        Map<String, EtlSchemaDiff.NodeSchema> base = EtlSchemaDiff.schemas(
                snapshot(new String[]{"id"}, column(ID, "INT64", false)), true);
        assertEquals(new LinkedHashSet<String>(Arrays.asList("sink", "source")),
                new LinkedHashSet<String>(base.keySet()));
        assertEquals(EtlSchemaDiff.SOURCE, base.get("source").nodeRole);
        assertEquals(EtlSchemaDiff.SINK, base.get("sink").nodeRole);
    }

    @Test
    void fileSinkFallsBackToTheFrozenOutputFields() {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 2);
        snapshot.set("definition", definition(2));
        ObjectNode plan = snapshot.putObject("plan");
        plan.putObject("sink").put("nodeId", "sink").put("format", "CSV");
        plan.putArray("outputFields").add(column(ID, "INT64", false));
        plan.putArray("steps");
        plan.putArray("mappings");
        plan.putObject("budgets");
        Map<String, EtlSchemaDiff.NodeSchema> schemas = EtlSchemaDiff.schemas(snapshot, true);
        assertEquals(1, schemas.size());
        assertEquals(EtlSchemaDiff.SINK, schemas.get("sink").nodeRole);
        assertEquals(1, schemas.get("sink").fieldCount());
    }

    @Test
    void unresolvableSnapshotIsUnsupportedOnlyInStrictMode() {
        ObjectNode empty = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        empty.set("definition", definition(1));
        EtlFlowException strict = assertThrows(EtlFlowException.class, () -> EtlSchemaDiff.schemas(empty, true));
        assertEquals("ETL_SCHEMA_DIFF_UNSUPPORTED", strict.getCode());
        assertEquals(422, strict.getStatus());
        // Publication passes strict=false so a legacy snapshot still publishes without schema rows.
        assertTrue(EtlSchemaDiff.schemas(empty, false).isEmpty());
    }

    // ------------------------------------------------------------------ display, limit, exactness

    @Test
    void undeclaredDisplaysAsMissingAndJsonNullDisplaysAsNull() {
        assertEquals(EtlSchemaDiff.MISSING, EtlSchemaDiff.text(null));
        assertEquals("null", EtlSchemaDiff.text(JsonNodeFactory.instance.nullNode()));
        assertEquals("true", EtlSchemaDiff.text(JsonNodeFactory.instance.booleanNode(true)));
        assertEquals("64", EtlSchemaDiff.text(JSON.getNodeFactory().numberNode(64)));
        assertEquals("\u2205", EtlSchemaDiff.MISSING);
        assertEquals(EtlPromotionDiff.MISSING, EtlSchemaDiff.MISSING);
    }

    @Test
    void exactDecimalTextNeverPassesThroughADouble() {
        String text = EtlSchemaDiff.text(column(AMOUNT, "DECIMAL", false, 38, 18));
        assertTrue(text.contains("\"precision\":38"), text);
        assertTrue(text.contains("\"scale\":18"), text);
        // No exponent form: an exact decimal is never re-encoded through a double.
        assertFalse(text.matches(".*\\dE[+-]?\\d.*"), text);
    }

    @Test
    void limitTruncatesTheDisplayButNotTheVerdict() {
        Map<String, EtlSchemaDiff.NodeSchema> base = sink(
                column("a", "INT64", false), column("b", "INT64", false), column("c", "INT64", false));
        Map<String, EtlSchemaDiff.NodeSchema> candidate = sink();
        Result result = EtlSchemaDiff.compare(base, candidate, 2);
        assertTrue(result.truncated);
        assertEquals(2, result.changes.size());
        assertEquals(3, result.changeCount());
        assertEquals(EtlSchemaDiff.INCOMPATIBLE, result.verdict);
        assertEquals(3, result.byNode.get("sink").size());
        Result complete = EtlSchemaDiff.compare(base, candidate, EtlSchemaDiff.MAX_LIMIT);
        assertFalse(complete.truncated);
        assertEquals(3, complete.changes.size());
    }

    @Test
    void limitOutsideTheSupportedRangeIsRejected() {
        Map<String, EtlSchemaDiff.NodeSchema> schemas = sink(column(ID, "INT64", false));
        assertThrows(IllegalArgumentException.class, () -> EtlSchemaDiff.compare(schemas, schemas, 0));
        assertThrows(IllegalArgumentException.class, () -> EtlSchemaDiff.compare(schemas, schemas, 501));
        assertEquals(200, EtlSchemaDiff.DEFAULT_LIMIT);
        assertEquals(500, EtlSchemaDiff.MAX_LIMIT);
        assertEquals("schema-policy-v1", EtlSchemaDiff.POLICY_VERSION);
    }

    @Test
    void everyCodeOfThePolicyTableIsReachable() {
        Set<String> produced = new LinkedHashSet<String>();
        produced.addAll(codeSet(compare(sink(column(ID, "INT64", false)),
                sink(column(ID, "INT64", false), column(NAME, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(sink(column(ID, "INT64", false), column(NAME, "STRING", true, 8)),
                sink(column(ID, "INT64", false), column(AMOUNT, "DECIMAL", false, 10, 2),
                        column(NAME, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(sink(column(ID, "INT64", false), column(NAME, "STRING", true, 8)),
                sink(column(ID, "INT64", false)))));
        produced.addAll(codeSet(compare(sink(column(ID, "INT64", false)),
                sink(column(ID, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(sink(column(NAME, "STRING", true, 8)),
                sink(column(NAME, "STRING", false, 8)))));
        produced.addAll(codeSet(compare(sink(column(NAME, "STRING", false, 8)),
                sink(column(NAME, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 12, 2)))));
        produced.addAll(codeSet(compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 10, 4)))));
        produced.addAll(codeSet(compare(sink(column(AMOUNT, "DECIMAL", false, 38, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 1001, 2)))));
        produced.addAll(codeSet(compare(sink(column(AMOUNT, "DECIMAL", false, 10, 2)),
                sink(column(AMOUNT, "DECIMAL", false, 9, 2)))));
        produced.addAll(codeSet(compare(sink(column(NAME, "STRING", true, 64)),
                sink(column(NAME, "STRING", true, 128)))));
        produced.addAll(codeSet(compare(sink(column(NAME, "STRING", true, 64)),
                sink(column(NAME, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(postgresTime(3), postgresTime(6))));
        produced.addAll(codeSet(compare(postgresTime(6), postgresTime(3))));
        produced.addAll(codeSet(compare(
                sink(new String[]{}, column(ID, "INT64", false), column(NAME, "STRING", true, 8)),
                sink(new String[]{NAME}, column(ID, "INT64", false), column(NAME, "STRING", true, 8)))));
        produced.addAll(codeSet(compare(
                sink(new String[]{ID}, column(ID, "INT64", false)),
                sink(new String[]{}, column(ID, "INT64", false)))));
        produced.addAll(codeSet(compare(sink(column(ID, "INT64", false)),
                sink(column(ID, "INT64", false).put("unsigned", true)))));
        Set<String> expected = new LinkedHashSet<String>(Arrays.asList(
                "FIELD_ADDED", "ORDER_CHANGED", "FIELD_REMOVED", "TYPE_CHANGED",
                "NULLABILITY_RELAXED", "NULLABILITY_TIGHTENED", "PRECISION_WIDENED", "SCALE_WIDENED",
                "PRECISION_LIMIT", "PRECISION_NARROWED", "LENGTH_WIDENED", "LENGTH_NARROWED",
                "FRACTION_WIDENED", "FRACTION_NARROWED", "PRIMARY_KEY_ADDED", "PRIMARY_KEY_REMOVED",
                "UNSUPPORTED_ATTRIBUTE"));
        assertEquals(expected, produced);
        // NODE_ADDED and NODE_REMOVED are covered by the node tests above.
    }

    // ------------------------------------------------------------------ fixtures

    private static Result compare(Map<String, EtlSchemaDiff.NodeSchema> base,
                                  Map<String, EtlSchemaDiff.NodeSchema> candidate) {
        return EtlSchemaDiff.compare(base, candidate, EtlSchemaDiff.DEFAULT_LIMIT);
    }

    private static Map<String, EtlSchemaDiff.NodeSchema> sink(ObjectNode... columns) {
        return sink(new String[]{}, columns);
    }

    private static Map<String, EtlSchemaDiff.NodeSchema> sink(String[] primaryKeys, ObjectNode... columns) {
        return EtlSchemaDiff.schemas(snapshot(primaryKeys, columns), true);
    }

    private static Map<String, EtlSchemaDiff.NodeSchema> source(String[] primaryKeys, ObjectNode... columns) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition(1));
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", "POSTGRESQL", primaryKeys, columns));
        plan.set("sink", table("sink", "POSTGRESQL", new String[]{}, new ObjectNode[]{
                column(ID, "INT64", false)}));
        return EtlSchemaDiff.schemas(snapshot, true);
    }

    /** MYSQL LOCAL_DATETIME: fractional digits live in COLUMN_SIZE, base 19 for DATETIME. */
    private static Map<String, EtlSchemaDiff.NodeSchema> mysqlTime(int digits) {
        int columnSize = digits == 0 ? 19 : 19 + digits + 1;
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition(1));
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", "MYSQL", new String[]{}, new ObjectNode[]{
                column(ID, "INT64", false)}));
        plan.set("sink", table("sink", "MYSQL", new String[]{}, new ObjectNode[]{
                timeColumn(columnSize, 0)}));
        return EtlSchemaDiff.schemas(snapshot, true);
    }
    /** POSTGRESQL reads DECIMAL_DIGITS directly as the fractional precision. */
    private static Map<String, EtlSchemaDiff.NodeSchema> postgresTime(int digits) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition(1));
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", "POSTGRESQL", new String[]{}, new ObjectNode[]{
                column(ID, "INT64", false)}));
        plan.set("sink", table("sink", "POSTGRESQL", new String[]{}, new ObjectNode[]{
                timeColumn(19, digits)}));
        return EtlSchemaDiff.schemas(snapshot, true);
    }

    private static ObjectNode timeColumn(int columnSize, int decimalDigits) {
        return JSON.createObjectNode().put("name", "created_at").put("type", "LOCAL_DATETIME")
                .put("typeName", "DATETIME").put("nullable", false)
                .put("precision", columnSize).put("scale", decimalDigits);
    }

    private static ObjectNode snapshot(String[] primaryKeys, ObjectNode... columns) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition(1));
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", "POSTGRESQL", new String[]{"id"}, new ObjectNode[]{
                column(ID, "INT64", false)}));
        plan.set("sink", table("sink", "POSTGRESQL", primaryKeys, columns));
        return snapshot;
    }

    private static ObjectNode snapshotWithoutSource(ObjectNode... sinkColumns) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        ObjectNode definition = JsonNodeFactory.instance.objectNode().put("protocolVersion", 1);
        definition.putArray("nodes").addObject().put("id", "sink").put("kind", "JDBC_SINK");
        definition.putArray("edges");
        snapshot.set("definition", definition);
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("sink", table("sink", "POSTGRESQL", new String[]{}, sinkColumns));
        return snapshot;
    }

    private static ObjectNode definition(int protocolVersion) {
        ObjectNode definition = JsonNodeFactory.instance.objectNode().put("protocolVersion", protocolVersion);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE");
        nodes.addObject().put("id", "map").put("kind", "MAP");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK");
        definition.putArray("edges");
        return definition;
    }

    private static ObjectNode table(String nodeId, String dialect, String[] primaryKeys, ObjectNode[] columns) {
        ObjectNode table = JSON.createObjectNode().put("nodeId", nodeId).put("dialect", dialect)
                .put("schema", "public").put("table", nodeId).put("tableIdentity", repeat('a'));
        ArrayNode array = table.putArray("columns");
        for (ObjectNode column : columns) { array.add(column); }
        ArrayNode keys = table.putArray("primaryKeys");
        for (String key : primaryKeys) { keys.add(key); }
        return table;
    }

    private static ObjectNode column(String name, String type, boolean nullable) {
        return JSON.createObjectNode().put("name", name).put("type", type).put("nullable", nullable);
    }

    private static ObjectNode column(String name, String type, boolean nullable, int precision) {
        return column(name, type, nullable).put("precision", precision);
    }

    private static ObjectNode column(String name, String type, boolean nullable, int precision, int scale) {
        return column(name, type, nullable, precision).put("scale", scale);
    }

    /** {@code CODE@path} in report order, which makes the exact set assertion readable. */
    private static List<String> codes(List<Map<String, Object>> changes) {
        List<String> codes = new ArrayList<String>();
        for (Map<String, Object> change : changes) {
            codes.add(change.get("code") + "@" + change.get("path"));
        }
        return codes;
    }

    private static Set<String> codeSet(Result result) {
        Set<String> codes = new LinkedHashSet<String>();
        for (Map<String, Object> change : result.changes) { codes.add((String) change.get("code")); }
        return codes;
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }
}
