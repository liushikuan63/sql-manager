package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

import static com.sqlmanager.etl.runtime.TransformOperatorsP5.extractJsonPath;
import static org.junit.jupiter.api.Assertions.*;

class JsonExtractWildcardTest {
    private static final String DOC = "{\"items\":[{\"id\":1,\"qty\":30},{\"id\":2,\"qty\":40}]}";

    @Test void projectsOnlyRequestedValuesInSourceOrder() {
        assertEquals("[1,2]", extractJsonPath(DOC, "$.items[*].id", "REJECT", null));
        assertEquals("[30,40]", extractJsonPath(DOC, "items[ * ].qty", "NULL", null));
        assertEquals("[\"two\",false,{\"k\":1}]", extractJsonPath(
                "[{\"v\":\"two\"},{\"v\":false},{\"v\":{\"k\":1}}]", "$[*].v", "NULL", null));
    }

    @Test void scalarAndWildcardProjectionsKeepDistinctDecimalsAndScale() throws Exception {
        String doc = "{\"items\":[{\"id\":9007199254740992.0},{\"id\":9007199254740993.0},"
                + "{\"id\":0.123456789012345678900}]}";
        String expected = "[9007199254740992.0,9007199254740993.0,0.123456789012345678900]";
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                List.of(doc, 9L));
        assertEquals(expected, chain("ids", "STRING", 1024).apply(input).get(2));
        assertEquals(expected, extractJsonPath(doc, "$.items[*].id", "REJECT", null));
        assertEquals(expected, extractJsonPath(expected, "$[*]", "REJECT", null));
        assertEquals("9007199254740993.0", extractJsonPath(doc, "$.items[1].id", "REJECT", null));
        assertEquals("0.123456789012345678900", extractJsonPath(doc, "$.items[2].id", "REJECT", null));
        assertEquals("9007199254740993.0", chain("ids", "STRING", 1024, "$.items[1].id", 65536).apply(input).get(2));
    }

    @Test void unnestKeepsExactNumbersInScalarsAndNestedObjects() throws Exception {
        String doc = "[9007199254740993.0,{\"price\":0.123456789012345678900},null]";
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                List.of(doc, 9L));
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "expand").put("kind", "UNNEST");
        step.putObject("config").put("sourceField", "doc").put("targetField", "item");
        step.set("inputFields", fields());
        ArrayNode output = fields();
        output.addObject().put("name", "item").put("type", "STRING").put("nullable", true).put("maxLength", 1024);
        step.set("outputFields", output);
        TransformChain chain = TransformChain.compile(fields(), WorkerJson.JSON.createArrayNode().add(step), 65536);
        List<TypedRecord> rows = chain.applyExpanded(input, new NodeMetrics());
        assertEquals(3, rows.size());
        assertEquals("9007199254740993.0", rows.get(0).get("item"));
        assertEquals("{\"price\":0.123456789012345678900}", rows.get(1).get("item"));
        assertNull(rows.get(2).get("item"));
    }

    @Test void decimalExtractionAndUnnestPreserveFullPrecisionAndTrailingZeros() throws Exception {
        String amount = "90071992547409931234.123456789012345600";
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                List.of("[" + amount + ",null]", 9L));
        TransformChain extract = decimalChain("JSON_EXTRACT", 38, 18);
        assertEquals(new BigDecimal(amount), extract.apply(input).get("amount"));
        TransformChain unnest = decimalChain("UNNEST", 38, 18);
        List<TypedRecord> rows = unnest.applyExpanded(input, new NodeMetrics());
        assertEquals(2, rows.size());
        assertEquals(new BigDecimal(amount), rows.getFirst().get("amount"));
        assertNull(rows.getLast().get("amount"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"JSON_EXTRACT", "UNNEST"})
    void decimalFieldsEnforceP5BoundsAndKeepLegacyDefaults(String kind) throws Exception {
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields()));
        TransformChain defaults = decimalChain(kind, null, null);
        TypedRecord legacy = new TypedRecord(schema, List.of("[12345678901234.5600]", 9L));
        assertEquals(new BigDecimal("12345678901234.5600"), defaults.applyExpanded(legacy, null).getFirst().get("amount"));
        TransformChain integer = decimalChain(kind, 1, 0);
        TypedRecord digit = new TypedRecord(schema, List.of("[9]", 9L));
        assertEquals(new BigDecimal("9"), integer.applyExpanded(digit, null).getFirst().get("amount"));
        for (String value : List.of("[10]", "[9.0]")) {
            TypedRecord invalid = new TypedRecord(schema, List.of(value, 9L));
            assertEquals("TRANSFORM_VALUE_INVALID", assertThrows(IllegalArgumentException.class,
                    () -> integer.applyExpanded(invalid, null)).getMessage());
        }
        assertThrows(IOException.class, () -> decimalChain(kind, 39, 18));
        assertThrows(IOException.class, () -> decimalChain(kind, 38, 19));
        assertThrows(IOException.class, () -> decimalChain(kind, 2, 3));
    }

    @Test void nestedArraysKeepEmptyAndMissingSlotsRatherThanFlatteningOrApplyingDefaults() {
        String input = "[{\"items\":[{\"id\":3},{},null,{\"id\":null}]},{\"items\":[]},{},null,{\"items\":1}]";
        assertEquals("[[3,null,null,null],[],null,null,null]",
                extractJsonPath(input, "$[*].items[*].id", "DEFAULT", "fallback"));
        assertEquals("[3,null,null,null,null]", extractJsonPath(input, "$[*].items[0].id", "REJECT", null));
        assertEquals("[[2,1],[]]", extractJsonPath("[[{\"n\":2},{\"n\":1}],[]]", "$[*][*].n", "NULL", null));
        assertEquals("[1,null]", extractJsonPath("[[2,1],[]]", "$[*][1]", "NULL", null));
        assertEquals("[]", extractJsonPath("[]", "$[*].name", "REJECT", null));
    }

    @Test void scalarTerminalWildcardAndWholePathErrorPoliciesAreUnchanged() {
        assertEquals("2", extractJsonPath(DOC, "$.items[1].id", "NULL", null));
        assertEquals("[1,null]", extractJsonPath("[1,null]", "$[*]", "NULL", null));
        assertNull(extractJsonPath(DOC, "$.items[3].id", "REJECT", null));
        assertEquals("missing", extractJsonPath(DOC, "$.absent[*].id", "DEFAULT", "missing"));
        assertNull(extractJsonPath(DOC, "$[*].id", "NULL", null));
        assertNull(extractJsonPath("{", "items[*].id", "NULL", null));
        assertEquals("fallback", extractJsonPath("{", "items[*].id", "DEFAULT", "fallback"));
        assertEquals("JSON_EXTRACT_ERROR", assertThrows(IllegalArgumentException.class,
                () -> extractJsonPath("{", "items[*].id", "REJECT", null)).getMessage());
    }

    @Test void laterRuleReadsTheEarlierProjectionForEachRowButCannotReadAFutureColumn() throws Exception {
        ArrayNode rules = WorkerJson.JSON.createArrayNode();
        rules.addObject().put("path", "items[*].id").put("targetField", "ids");
        rules.addObject().put("sourceField", "ids").put("path", "$[0]")
                .put("targetField", "first").put("type", "INT64");
        ArrayNode output = fields();
        output.addObject().put("name", "ids").put("type", "STRING").put("nullable", true).put("maxLength", 1024);
        output.addObject().put("name", "first").put("type", "INT64").put("nullable", true);
        TransformChain chain = compile(rules, output, 65536);
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields()));
        TypedRecord projected = chain.apply(new TypedRecord(schema, List.of(DOC, 9L)));
        assertEquals("[1,2]", projected.get(2));
        assertEquals(1L, projected.get(3));
        TypedRecord empty = chain.apply(new TypedRecord(schema, List.of("{\"items\":[]}", 8L)));
        assertEquals("[]", empty.get(2));
        assertNull(empty.get(3));
        rules.add(rules.remove(0));
        assertThrows(IOException.class, () -> compile(rules, output, 65536));
    }

    @Test void replacingAnInputColumnDoesNotChangeOtherRulesReadingTheOriginalDocument() throws Exception {
        ArrayNode rules = WorkerJson.JSON.createArrayNode();
        rules.addObject().put("path", "items[*].id").put("targetField", "doc");
        rules.addObject().put("path", "items[0].qty").put("targetField", "numeric").put("type", "INT64");
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields()));
        TypedRecord row = compile(rules, fields(), 65536).apply(new TypedRecord(schema, List.of(DOC, 9L)));
        assertEquals("[1,2]", row.get(0));
        assertEquals(30L, row.get(1));
    }

    @Test void adjacentScalarIndexesKeepLegacyOnErrorSemanticsEvenInFrozenRules() throws Exception {
        String doc = "[[1,2]]";
        assertEquals("fallback", extractJsonPath(doc, "[0][1]", "DEFAULT", "fallback"));
        assertNull(extractJsonPath(doc, "$[0][1]", "NULL", null));
        assertEquals("JSON_EXTRACT_ERROR", assertThrows(IllegalArgumentException.class,
                () -> extractJsonPath(doc, "$[0][1]", "REJECT", null)).getMessage());
        assertEquals("2", extractJsonPath(doc, "$[0].[1]", "REJECT", null));
        assertEquals("[2]", extractJsonPath(doc, "$[*][1]", "REJECT", null));
        ArrayNode rules = WorkerJson.JSON.createArrayNode();
        rules.addObject().put("path", "[0][1]").put("targetField", "doc")
                .put("onError", "DEFAULT").put("defaultValue", "fallback");
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields()));
        TypedRecord row = compile(rules, fields(), 65536).apply(new TypedRecord(schema, List.of(doc, 9L)));
        assertEquals("fallback", row.get(0));
    }

    @Test void validatesTheProjectedArrayAgainstTheFrozenLengthLimit() throws Exception {
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                List.of(DOC, 9L));
        assertEquals("[1,2]", chain("ids", "STRING", 5).apply(input).get(2));
        TransformChain tooShort = chain("ids", "STRING", 4);
        assertEquals("TRANSFORM_VALUE_INVALID", assertThrows(IllegalArgumentException.class,
                () -> tooShort.apply(input)).getMessage());
    }

    @Test void rejectsInvalidWildcardSuffixesEvenWhenTheArrayIsEmpty() {
        for (String path : List.of("items[*].", "items[*]..id", "items[*]id", "items[*][bad]",
                "items[*].v[-1]", "items[*].v[2147483648]", "items[*].*")) {
            assertThrows(IOException.class, () -> chain("ids", "STRING", 1024, path, 65536), path);
            assertEquals("fallback", extractJsonPath("{\"items\":[]}", path, "DEFAULT", "fallback"), path);
        }
    }

    @Test void expandedMissingSlotsStillCountAgainstTheValueByteBudget() throws Exception {
        TypedRecord input = new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())),
                List.of("[0,0,0,0]", 9L));
        assertEquals("[null,null,null,null]", chain("ids", "STRING", 1024, "$[*].id", 21).apply(input).get(2));
        TransformChain limited = chain("ids", "STRING", 1024, "$[*].id", 20);
        assertEquals("TRANSFORM_VALUE_INVALID", assertThrows(IllegalArgumentException.class,
                () -> limited.apply(input)).getMessage());
    }

    @Test void refusesFrozenWildcardRulesThatWouldCoerceArraysToScalars() {
        assertThrows(IOException.class, () -> chain("ids", "BOOLEAN", 0));
        assertThrows(IOException.class, () -> chain("numeric", "STRING", 1024));
    }

    private static ArrayNode fields() {
        ArrayNode input = WorkerJson.JSON.createArrayNode();
        input.addObject().put("name", "doc").put("type", "STRING").put("nullable", false).put("maxLength", 1024);
        input.addObject().put("name", "numeric").put("type", "INT64").put("nullable", false);
        return input;
    }

    private static TransformChain decimalChain(String kind, Integer precision, Integer scale) throws IOException {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "amounts").put("kind", kind);
        ObjectNode config = step.putObject("config").put("sourceField", "doc");
        ObjectNode rule = "JSON_EXTRACT".equals(kind)
                ? config.putArray("extractions").addObject().put("path", "$[0]").put("type", "DECIMAL")
                : config.put("targetType", "DECIMAL");
        rule.put("targetField", "amount");
        if (precision != null) rule.put("precision", precision);
        if (scale != null) rule.put("scale", scale);
        ArrayNode output = fields();
        output.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true)
                .put("precision", precision == null ? 18 : precision).put("scale", scale == null ? 4 : scale);
        step.set("inputFields", fields());
        step.set("outputFields", output);
        return TransformChain.compile(fields(), WorkerJson.JSON.createArrayNode().add(step), 65536);
    }

    private static TransformChain chain(String target, String type, int maxLength) throws IOException {
        return chain(target, type, maxLength, "$.items[ * ].id", 65536);
    }

    private static TransformChain chain(String target, String type, int maxLength, String path, int budget) throws IOException {
        ArrayNode rules = WorkerJson.JSON.createArrayNode();
        ObjectNode rule = rules.addObject().put("path", path).put("targetField", target).put("type", type);
        ArrayNode output = fields();
        if (target.equals("ids")) {
            ObjectNode field = output.addObject().put("name", target).put("type", type).put("nullable", true);
            if (maxLength > 0) {
                rule.put("maxLength", maxLength);
                field.put("maxLength", maxLength);
            }
        }
        return compile(rules, output, budget);
    }

    private static TransformChain compile(ArrayNode rules, ArrayNode output, int budget) throws IOException {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "extract").put("kind", "JSON_EXTRACT");
        step.putObject("config").put("sourceField", "doc").set("extractions", rules);
        step.set("inputFields", fields());
        step.set("outputFields", output);
        return TransformChain.compile(fields(), WorkerJson.JSON.createArrayNode().add(step), budget);
    }
}
