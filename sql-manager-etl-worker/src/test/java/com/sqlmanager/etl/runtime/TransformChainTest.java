package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.TextValueCodec;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TransformChainTest {
    private static final int BUDGET = 65_536;

    @Test void mapProjectsInArrayOrderReadsOriginalInputsAndCopiesBinary() throws Exception {
        ArrayNode source = array(field("a", "INT64"), field("b", "INT64"), field("bytes", "BINARY"), field("drop", "STRING"));
        ArrayNode output = array(field("b", "INT64"), field("a", "INT64"), field("copy", "INT64"), field("blob", "BINARY"));
        ObjectNode config = object();
        config.set("mappings", array(mapping("a", "b"), mapping("b", "a"), mapping("a", "copy"), mapping("bytes", "blob")));
        TransformChain chain = one(source, "MAP", config, output);
        byte[] bytes = {1, 2};
        TypedRecord input = row(source, 10L, 20L, bytes, "unused");
        bytes[0] = 9;
        TypedRecord result = chain.apply(input);
        assertEquals(List.of("b", "a", "copy", "blob"), result.schema().fields().stream().map(f -> f.name()).toList());
        assertEquals(10L, result.get(0)); assertEquals(20L, result.get(1)); assertEquals(10L, result.get(2));
        ((byte[]) result.get(3))[0] = 8;
        ((byte[]) result.values().get(3))[0] = 7;
        assertArrayEquals(new byte[]{1, 2}, (byte[]) result.get(3));
        assertArrayEquals(new byte[]{1, 2}, (byte[]) input.get("bytes"));
    }

    @Test void mapPreservesEveryMetadataDimensionAndRejectsDuplicateTargetsOrSequentialReferences() throws Exception {
        ArrayNode source = array(field("d", "DECIMAL").put("precision", 7).put("scale", 3),
                field("s", "STRING").put("maxLength", 7), field("b", "BINARY").put("maxLength", 8),
                field("t", "TIME").put("fractionalSecondPrecision", 2),
                field("l", "LOCAL_DATETIME").put("fractionalSecondPrecision", 5),
                field("i", "INSTANT").put("fractionalSecondPrecision", 8));
        ArrayNode output = source.deepCopy();
        ArrayNode mappings = array();
        for (int i = 0; i < source.size(); i++) {
            String name = source.get(i).get("name").asText();
            ((ObjectNode) output.get(i)).put("name", "out" + i);
            mappings.add(mapping(name, "out" + i));
        }
        TransformChain chain = one(source, "MAP", object().set("mappings", mappings), output);
        assertEquals(RecordSnapshotSupport.fields(output), chain.outputSpecs());
        safeCompile(() -> one(source, "MAP", object().set("mappings", array(mapping("s", "x"), mapping("b", "x"))), output));
        safeCompile(() -> one(source, "MAP", object().set("mappings", array(mapping("s", "new"), mapping("new", "x"))), output));
    }

    @Test void frozenSchemasAreComparedAtEveryStageIncludingOrderNamesAndAllMetadata() throws Exception {
        ArrayNode source = array(field("v", "STRING"));
        ObjectNode config = object().set("mappings", array(mapping("v", "x")));
        ArrayNode output = array(field("x", "STRING"));
        ObjectNode step = step("m", "MAP", config, source, output);
        for (String side : List.of("inputFields", "outputFields")) {
            for (String dimension : List.of("name", "type", "nullable", "maxLength")) {
                ObjectNode changed = step.deepCopy();
                ObjectNode declaration = (ObjectNode) changed.at("/" + side + "/0");
                switch (dimension) {
                    case "name" -> declaration.put("name", "forged");
                    case "type" -> { declaration.put("type", "BINARY"); }
                    case "nullable" -> declaration.put("nullable", false);
                    default -> declaration.put("maxLength", 2);
                }
                safeCompile(() -> TransformChain.compile(source, array(changed), BUDGET));
            }
        }
        for (String type : List.of("DECIMAL", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ArrayNode fields = array(field("v", type));
            ObjectNode identity = step("m", "MAP", object().set("mappings", array(mapping("v", "v"))), fields, fields);
            for (String side : List.of("inputFields", "outputFields")) {
                for (String key : type.equals("DECIMAL") ? List.of("precision", "scale") : List.of("fractionalSecondPrecision")) {
                    ObjectNode forged = identity.deepCopy();
                    ObjectNode declaration = (ObjectNode) forged.at("/" + side + "/0");
                    declaration.put(key, key.equals("precision") ? 21 : key.equals("scale") ? 3 : 8);
                    safeCompile(() -> TransformChain.compile(fields, array(forged), BUDGET));
                }
            }
        }
        ArrayNode pair = array(field("a", "INT64"), field("b", "INT64"));
        ObjectNode reordered = step("m", "MAP", object().set("mappings", array(mapping("a", "a"), mapping("b", "b"))),
                array(pair.get(1), pair.get(0)), pair);
        safeCompile(() -> TransformChain.compile(pair, array(reordered), BUDGET));
        ObjectNode second = step("m2", "FILTER", object().set("predicate", unary("IS_NOT_NULL", "x")), output, output);
        ((ObjectNode) second.at("/inputFields/0")).put("maxLength", 1);
        safeCompile(() -> TransformChain.compile(source, array(step, second), BUDGET));
    }

    @Test void compiledSchemasAndConfigurationsAreDefensiveSnapshots() throws Exception {
        ArrayNode source = array(field("v", "INT64"));
        ArrayNode steps = array(step("m", "MAP", object().set("mappings", array(mapping("v", "x"))), source, array(field("x", "INT64"))));
        TransformChain chain = TransformChain.compile(source, steps, BUDGET);
        source.removeAll(); steps.removeAll();
        chain.outputFields().removeAll();
        assertEquals("x", chain.outputFields().get(0).get("name").asText());
        assertThrows(UnsupportedOperationException.class, () -> chain.outputSpecs().clear());
        assertEquals(7L, chain.apply(row(array(field("v", "INT64")), 7L)).get("x"));
    }

    @Test void everyOneOfThe81CastPairsIsEitherExplicitlySupportedOrRejected() throws Exception {
        for (ValueType from : ValueType.values()) {
            for (ValueType to : ValueType.values()) {
                ArrayNode input = array(field("v", from.name()));
                ArrayNode output = array(field("v", to.name()));
                ObjectNode config = object().set("fields", output.deepCopy());
                boolean allowed = from == to || from == ValueType.STRING || to == ValueType.STRING
                        || from == ValueType.INT64 && to == ValueType.DECIMAL || from == ValueType.DECIMAL && to == ValueType.INT64;
                if (!allowed) {
                    safeCompile(() -> one(input, "TYPE_CAST", config, output));
                    continue;
                }
                TransformChain chain = one(input, "TYPE_CAST", config, output);
                Object value = from == ValueType.STRING && to != ValueType.STRING
                        ? TextValueCodec.format(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(output)).field(0), sample(to))
                        : sample(from);
                Object expected = from != ValueType.STRING && to == ValueType.STRING
                        ? TextValueCodec.format(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(input)).field(0), value)
                        : to == ValueType.DECIMAL ? new BigDecimal("42.0000")
                        : to == ValueType.INT64 ? 42L : sample(to);
                if (from == ValueType.STRING && to == ValueType.DECIMAL) expected = sample(to);
                Object actual = chain.apply(row(input, value)).get(0);
                assertEquals(to.javaType(), actual.getClass(), from + " -> " + to);
                if (expected instanceof byte[] bytes) assertArrayEquals(bytes, (byte[]) actual);
                else assertEquals(expected, actual, from + " -> " + to);
                assertNull(chain.apply(row(input, (Object) null)).get(0));
            }
        }
    }

    @Test void castDeclarationsCannotAddDuplicateReorderOrChangeNullability() throws Exception {
        ArrayNode input = array(field("a", "INT64"), field("b", "STRING"));
        ArrayNode casts = array(field("b", "INT64"), field("a", "STRING"));
        ArrayNode output = array(field("a", "STRING"), field("b", "INT64"));
        TypedRecord result = one(input, "TYPE_CAST", object().set("fields", casts), output).apply(row(input, 9L, "8"));
        assertEquals(List.of("9", 8L), result.values());
        safeCompile(() -> one(input, "TYPE_CAST", object().set("fields", array(field("missing", "STRING"))), output));
        safeCompile(() -> one(input, "TYPE_CAST", object().set("fields", array(field("a", "STRING"), field("a", "STRING"))), output));
        safeCompile(() -> one(input, "TYPE_CAST", object().set("fields", array(field("a", "STRING").put("nullable", false))), output));
        safeCompile(() -> one(input, "TYPE_CAST", object().set("fields", casts), array(output.get(1), output.get(0))));
    }

    @Test void decimalRescaleIsExactAndZeroWithExtremeNegativeScaleIsBounded() throws Exception {
        ArrayNode input = array(field("v", "DECIMAL"));
        ArrayNode output = array(field("v", "DECIMAL").put("precision", 5).put("scale", 2));
        TransformChain chain = one(input, "TYPE_CAST", object().set("fields", output), output);
        assertEquals(new BigDecimal("1.23"), chain.apply(row(input, new BigDecimal("1.2300"))).get(0));
        assertEquals(new BigDecimal("0.00"), chain.apply(row(input, new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE))).get(0));
        safeValue(() -> chain.apply(row(input, new BigDecimal("1.2340"))));
        safeValue(() -> chain.apply(row(input, new BigDecimal("1000.00"))));
        ArrayNode integer = array(field("v", "INT64"));
        TransformChain fromInteger = one(integer, "TYPE_CAST", object().set("fields", output), output);
        assertEquals(new BigDecimal("42.00"), fromInteger.apply(row(integer, 42L)).get(0));
        safeValue(() -> fromInteger.apply(row(integer, 1000L)));
    }

    @Test void stringToDecimalDoesNotStripTrailingZerosAndDecimalToLongIsExact() throws Exception {
        ArrayNode string = array(field("v", "STRING"));
        ArrayNode decimal = array(field("v", "DECIMAL").put("precision", 5).put("scale", 2));
        TransformChain parse = one(string, "TYPE_CAST", object().set("fields", decimal), decimal);
        assertEquals(new BigDecimal("1.20"), parse.apply(row(string, "1.20")).get(0));
        safeValue(() -> parse.apply(row(string, "1.200")));
        ArrayNode wide = array(field("v", "DECIMAL").put("precision", 30));
        ArrayNode integer = array(field("v", "INT64"));
        TransformChain toLong = one(wide, "TYPE_CAST", object().set("fields", integer), integer);
        assertEquals(Long.MAX_VALUE, toLong.apply(row(wide, new BigDecimal("9223372036854775807"))).get(0));
        assertEquals(Long.MIN_VALUE, toLong.apply(row(wide, new BigDecimal("-9223372036854775808"))).get(0));
        assertEquals(0L, toLong.apply(row(wide, new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE))).get(0));
        safeValue(() -> toLong.apply(row(wide, new BigDecimal("9223372036854775808"))));
        safeValue(() -> toLong.apply(row(wide, new BigDecimal("-9223372036854775809"))));
        safeValue(() -> toLong.apply(row(wide, new BigDecimal("1.0001"))));
    }

    @Test void textCastsReuseStrictNumericBooleanBinaryAndTemporalCodecRules() throws Exception {
        ArrayNode string = array(field("v", "STRING"));
        for (String type : List.of("INT64", "BOOLEAN", "BINARY", "INSTANT", "LOCAL_DATETIME", "TIME", "DATE")) {
            ArrayNode output = array(field("v", type));
            TransformChain chain = one(string, "TYPE_CAST", object().set("fields", output), output);
            for (String bad : switch (type) {
                case "INT64" -> List.of("01", "+1", "-0", "1.0", "9223372036854775808");
                case "BOOLEAN" -> List.of("1", "TRUE", " true");
                case "BINARY" -> List.of("AQ", "AR==", "_w==");
                case "INSTANT" -> List.of("2024-01-01T00:00:00", "2016-12-31T23:59:60Z", "2024-01-01T24:00:00Z");
                case "LOCAL_DATETIME" -> List.of("2024-01-01T00:00:00Z", "2024-01-01T00:00:00+08:00");
                case "TIME" -> List.of("24:00:00", "23:59:60", "12:00:00Z");
                default -> List.of("2023-02-29", "2024-02-30");
            }) safeValue(() -> chain.apply(row(string, bad)));
        }
    }

    @Test void narrowingStringBinaryAndFspRequiresExactRepresentationWithoutTruncation() throws Exception {
        for (String type : List.of("STRING", "BINARY", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ArrayNode input = array(field("v", type));
            ObjectNode target = field("v", type);
            if (type.equals("STRING") || type.equals("BINARY")) target.put("maxLength", 1);
            else target.put("fractionalSecondPrecision", 3);
            ArrayNode output = array(target);
            TransformChain chain = one(input, "TYPE_CAST", object().set("fields", output), output);
            Object good = switch (type) {
                case "STRING" -> "😀";
                case "BINARY" -> new byte[]{1};
                case "TIME" -> LocalTime.parse("12:00:00.123");
                case "LOCAL_DATETIME" -> LocalDateTime.parse("2024-01-01T12:00:00.123");
                default -> Instant.parse("2024-01-01T12:00:00.123Z");
            };
            Object bad = switch (type) {
                case "STRING" -> "😀a";
                case "BINARY" -> new byte[]{1, 2};
                case "TIME" -> LocalTime.parse("12:00:00.123000001");
                case "LOCAL_DATETIME" -> LocalDateTime.parse("2024-01-01T12:00:00.123000001");
                default -> Instant.parse("2024-01-01T12:00:00.123000001Z");
            };
            assertNotNull(chain.apply(row(input, good)));
            safeValue(() -> chain.apply(row(input, bad)));
        }
    }

    @Test void utf8BudgetChecksOriginalUnmappedValuesAndExpandedCastResults() throws Exception {
        ArrayNode string = array(field("v", "STRING"));
        TransformChain utf8 = TransformChain.compile(string, array(identityStep(string)), 4);
        assertEquals("😀", utf8.apply(row(string, "😀")).get(0));
        safeValue(() -> utf8.apply(row(string, "😀a")));
        safeValue(() -> utf8.apply(row(string, "\uD800")));
        ArrayNode input = array(field("v", "INT64"), field("drop", "STRING"));
        TransformChain projected = TransformChain.compile(input, array(step("m", "MAP",
                object().set("mappings", array(mapping("v", "v"))), input, array(field("v", "INT64")))), 8);
        safeValue(() -> projected.apply(row(input, 1L, "x".repeat(9))));
        ArrayNode binary = array(field("v", "BINARY"));
        TransformChain expanded = TransformChain.compile(binary, array(step("c", "TYPE_CAST", object().set("fields", string), binary, string)), 4);
        assertEquals("AQID", expanded.apply(row(binary, new byte[]{1, 2, 3})).get(0));
        safeValue(() -> expanded.apply(row(binary, new byte[]{1, 2, 3, 4})));
        ArrayNode integer = array(field("v", "INT64"));
        TransformChain formatted = TransformChain.compile(integer, array(step("c", "TYPE_CAST", object().set("fields", string), integer, string)), 8);
        safeValue(() -> formatted.apply(row(integer, Long.MAX_VALUE)));
    }

    @Test void sourceLengthFspAndSchemaAreCheckedEvenBeforeARejectingFilter() throws Exception {
        ArrayNode input = array(field("v", "STRING").put("maxLength", 1));
        TransformChain chain = filtering(input, comparison("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("z")));
        safeValue(() -> chain.apply(row(input, "aa")));
        safeValue(() -> chain.apply(null));
        safeValue(() -> chain.apply(row(array(field("other", "STRING")), "a")));
        ArrayNode temporal = array(field("v", "TIME").put("fractionalSecondPrecision", 0));
        TransformChain time = filtering(temporal, unary("IS_NULL", "v"));
        safeValue(() -> time.apply(row(temporal, LocalTime.parse("12:00:00.1"))));
    }

    @Test void nullDefaultsAreTypedImmutableAndOnlyChangeSelectedNullability() throws Exception {
        for (ValueType type : ValueType.values()) {
            ArrayNode input = array(field("v", type.name()), field("other", "INT64"));
            ArrayNode output = input.deepCopy(); ((ObjectNode) output.get(0)).put("nullable", false);
            JsonNode literal = literal(type);
            ObjectNode config = object().set("fields", array(policy("v", "DEFAULT", literal)));
            TransformChain chain = one(input, "NULL_POLICY", config, output);
            TypedRecord result = chain.apply(row(input, null, 8L));
            Object expected = sample(type);
            if (expected instanceof byte[] bytes) {
                assertArrayEquals(bytes, (byte[]) result.get(0));
                ((byte[]) result.get(0))[0] = 9;
                assertArrayEquals(bytes, (byte[]) chain.apply(row(input, null, 8L)).get(0));
            } else assertEquals(expected, result.get(0));
            assertFalse(result.schema().field("v").nullable()); assertTrue(result.schema().field("other").nullable());
            assertEquals(8L, result.get(1));
            assertNotNull(chain.apply(row(input, sample(type), 9L)));
        }
    }

    @Test void failNullPolicyRejectsInsteadOfDroppingAndPreservesNonNullValues() throws Exception {
        ArrayNode input = array(field("v", "INT64"));
        ArrayNode output = array(field("v", "INT64").put("nullable", false));
        TransformChain chain = one(input, "NULL_POLICY", object().set("fields", array(policy("v", "FAIL", null))), output);
        assertEquals(4L, chain.apply(row(input, 4L)).get(0));
        safeValue(() -> chain.apply(row(input, (Object) null)));
    }

    @Test void nullPoliciesAndFilterLiteralsRejectCoercionContainersNullAndOversizedText() throws Exception {
        for (String type : List.of("INT64", "DECIMAL", "BOOLEAN", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ArrayNode input = array(field("v", type));
            ArrayNode output = array(field("v", type).put("nullable", false));
            List<JsonNode> bad = new ArrayList<>(List.of(WorkerJson.JSON.nullNode(), array(), object()));
            bad.add(type.equals("STRING") || type.equals("BINARY") || type.equals("DATE") || type.equals("TIME")
                    || type.equals("LOCAL_DATETIME") || type.equals("INSTANT")
                    ? WorkerJson.JSON.getNodeFactory().numberNode(1) : WorkerJson.JSON.getNodeFactory().textNode("1"));
            for (JsonNode value : bad) {
                safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy("v", "DEFAULT", value))), output));
                safeCompile(() -> filtering(input, comparison("EQ", "v", value)));
            }
        }
        ArrayNode input = array(field("v", "STRING").put("maxLength", 10_000));
        JsonNode huge = WorkerJson.JSON.getNodeFactory().textNode("x".repeat(4097));
        safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy("v", "DEFAULT", huge))),
                array(field("v", "STRING").put("maxLength", 10_000).put("nullable", false))));
        safeCompile(() -> filtering(input, comparison("EQ", "v", huge)));
    }

    @Test void strictLiteralsApplyScaleCanonicalBase64FspAndInstantRulesAtCompileTime() throws Exception {
        String[][] examples = {{"DECIMAL", "1.23000"}, {"INT64", "1.5"}, {"INT64", "9223372036854775808"},
                {"BINARY", "\"AR==\""}, {"TIME", "\"24:00:00\""},
                {"LOCAL_DATETIME", "\"2024-01-01T00:00:00Z\""},
                {"INSTANT", "\"2016-12-31T23:59:60Z\""}, {"INSTANT", "\"2024-01-01T24:00:00Z\""}};
        for (String[] example : examples) {
            ArrayNode input = array(field("v", example[0]));
            JsonNode value = WorkerJson.JSON.readTree(example[1]);
            safeCompile(() -> filtering(input, comparison("EQ", "v", value)));
            safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy("v", "DEFAULT", value))),
                    array(field("v", example[0]).put("nullable", false))));
        }
        ArrayNode time = array(field("v", "TIME").put("fractionalSecondPrecision", 0));
        safeCompile(() -> filtering(time, comparison("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("12:00:00.1"))));
        ArrayNode text = array(field("v", "STRING"));
        safeCompile(() -> TransformChain.compile(text, array(step("f", "FILTER", object().set("predicate",
                comparison("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("😀a"))), text, text)), 4));
    }

    @Test void nullPolicyShapesNamesDuplicatesAndFrozenNullabilityAreStrict() throws Exception {
        ArrayNode input = array(field("v", "STRING"));
        ArrayNode output = array(field("v", "STRING").put("nullable", false));
        for (ObjectNode policy : List.of(policy("v", "FAIL", WorkerJson.JSON.nullNode()),
                policy("v", "DEFAULT", null), policy("v", "DROP", null), policy("missing", "FAIL", null),
                policy("v", "FAIL", null).put("extra", true))) {
            safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy)), output));
        }
        safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy("v", "FAIL", null), policy("v", "FAIL", null))), output));
        safeCompile(() -> one(input, "NULL_POLICY", object().set("fields", array(policy("v", "FAIL", null))), input));
    }

    @Test void sqlThreeValuedAndOrAndNotCoverAllNinePairsIncludingNestedUnknown() throws Exception {
        ArrayNode input = array(field("a", "INT64"), field("b", "INT64"));
        ObjectNode a = comparison("EQ", "a", WorkerJson.JSON.getNodeFactory().numberNode(1));
        ObjectNode b = comparison("EQ", "b", WorkerJson.JSON.getNodeFactory().numberNode(1));
        Long[] values = {1L, 0L, null}; // TRUE, FALSE, UNKNOWN
        for (Long left : values) for (Long right : values) {
            int l = left == null ? -1 : left.intValue(), r = right == null ? -1 : right.intValue();
            int and = l == 0 || r == 0 ? 0 : l == -1 || r == -1 ? -1 : 1;
            int or = l == 1 || r == 1 ? 1 : l == -1 || r == -1 ? -1 : 0;
            TypedRecord row = row(input, left, right);
            assertEquals(and == 1, filtering(input, logical("AND", a, b)).apply(row) != null);
            assertEquals(or == 1, filtering(input, logical("OR", a, b)).apply(row) != null);
            assertEquals(and == 0, filtering(input, not(logical("AND", a, b))).apply(row) != null);
            assertEquals(or == 0, filtering(input, not(logical("OR", a, b))).apply(row) != null);
            assertEquals(and == 1, filtering(input, not(not(logical("AND", a, b)))).apply(row) != null);
        }
        for (String op : List.of("EQ", "NE", "LT", "LE", "GT", "GE")) {
            assertNull(filtering(input, comparison(op, "a", WorkerJson.JSON.getNodeFactory().numberNode(1))).apply(row(input, null, 1L)));
        }
        assertNotNull(filtering(input, unary("IS_NULL", "a")).apply(row(input, null, 1L)));
        assertNull(filtering(input, unary("IS_NOT_NULL", "a")).apply(row(input, null, 1L)));
    }

    @Test void filterDecimalEqualityIgnoresScaleBinaryEqualityUsesContentsAndStringOrderUsesCodePoints() throws Exception {
        ArrayNode decimal = array(field("v", "DECIMAL"));
        ObjectNode equal = comparison("EQ", "v", WorkerJson.JSON.readTree("42.0"));
        assertNotNull(filtering(decimal, equal).apply(row(decimal, new BigDecimal("42.0000"))));
        assertNull(filtering(decimal, comparison("NE", "v", WorkerJson.JSON.readTree("42.00"))).apply(row(decimal, new BigDecimal("42.0"))));
        ArrayNode binary = array(field("v", "BINARY"));
        assertNotNull(filtering(binary, comparison("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("AQI="))).apply(row(binary, new byte[]{1, 2})));
        assertNotNull(filtering(binary, comparison("NE", "v", WorkerJson.JSON.getNodeFactory().textNode("AQI="))).apply(row(binary, new byte[]{1, 3})));
        ArrayNode text = array(field("v", "STRING"));
        assertNotNull(filtering(text, comparison("GT", "v", WorkerJson.JSON.getNodeFactory().textNode(""))).apply(row(text, "😀")));
        assertNotNull(filtering(text, comparison("LT", "v", WorkerJson.JSON.getNodeFactory().textNode("😀a"))).apply(row(text, "😀")));
        assertNull(filtering(text, comparison("LT", "v", WorkerJson.JSON.getNodeFactory().textNode(""))).apply(row(text, "😀")));
    }

    @Test void allSortableTypesSupportAllSixComparisonsAndBooleanBinaryRejectOrdering() throws Exception {
        for (ValueType type : ValueType.values()) {
            ArrayNode input = array(field("v", type.name()));
            for (String op : List.of("EQ", "NE", "LT", "LE", "GT", "GE")) {
                ObjectNode predicate = comparison(op, "v", literal(type));
                if ((type == ValueType.BOOLEAN || type == ValueType.BINARY) && !op.equals("EQ") && !op.equals("NE")) {
                    safeCompile(() -> filtering(input, predicate));
                } else {
                    boolean passes = List.of("EQ", "LE", "GE").contains(op);
                    assertEquals(passes, filtering(input, predicate).apply(row(input, sample(type))) != null, type + " " + op);
                }
            }
        }
    }

    @Test void astDepthNodeCountAndBooleanArityEnforceInclusiveBoundaries() throws Exception {
        ArrayNode input = array(field("v", "INT64"));
        ObjectNode predicate = unary("IS_NULL", "v");
        for (int i = 0; i < 7; i++) predicate = not(predicate);
        assertNotNull(filtering(input, predicate));
        ObjectNode tooDeep = not(predicate);
        safeCompile(() -> filtering(input, tooDeep));
        // 1 OR + 8 ANDs + 119 leaves = 128 nodes, with depth only 3.
        ArrayNode children = array();
        for (int i = 0; i < 8; i++) {
            ArrayNode leaves = array();
            for (int j = 0; j < (i == 7 ? 14 : 15); j++) leaves.add(unary("IS_NULL", "v"));
            children.add(object().put("op", "AND").set("args", leaves));
        }
        ObjectNode atLimit = object().put("op", "OR").set("args", children);
        assertNotNull(filtering(input, atLimit));
        ((ArrayNode) children.get(7).get("args")).add(unary("IS_NULL", "v"));
        safeCompile(() -> filtering(input, atLimit));
        for (int arity : new int[]{0, 1, 17}) {
            ArrayNode args = array(); for (int i = 0; i < arity; i++) args.add(unary("IS_NULL", "v"));
            safeCompile(() -> filtering(input, object().put("op", "AND").set("args", args)));
            safeCompile(() -> filtering(input, object().put("op", "OR").set("args", args)));
        }
    }

    @Test void predicateShapesAreClosedAndNeverAcceptSqlRegexScriptsOrUnknownFields() throws Exception {
        ArrayNode input = array(field("v", "STRING"));
        for (JsonNode bad : List.of(object().put("op", "SQL").put("sql", "secret"),
                object().put("op", "REGEX").put("field", "v").put("value", ".*"),
                unary("IS_NULL", "missing"), unary("IS_NULL", "v").put("value", "secret"),
                comparison("EQ", "v", WorkerJson.JSON.getNodeFactory().textNode("x")).put("script", "secret"),
                object().put("op", "NOT"), object().put("op", "AND").set("arg", unary("IS_NULL", "v")),
                WorkerJson.JSON.nullNode(), WorkerJson.JSON.getNodeFactory().textNode("secret"))) {
            safeCompile(() -> filtering(input, bad));
        }
    }

    @Test void repeatedKindsAreAllowedButDuplicateIdsAndUnknownStepOrConfigKeysAreRejected() throws Exception {
        ArrayNode input = array(field("v", "INT64"));
        ObjectNode first = identityStep(input);
        ObjectNode second = first.deepCopy().put("nodeId", "second");
        TransformChain chain = TransformChain.compile(input, array(first, second), BUDGET);
        assertEquals(2L, chain.apply(row(input, 2L)).get(0));
        safeCompile(() -> TransformChain.compile(input, array(first, first.deepCopy()), BUDGET));
        safeCompile(() -> TransformChain.compile(input, array(first.deepCopy().put("unexpected", 1)), BUDGET));
        safeCompile(() -> TransformChain.compile(input, array(first.deepCopy().put("kind", "SCRIPT")), BUDGET));
        ObjectNode unknownConfig = first.deepCopy(); ((ObjectNode) unknownConfig.get("config")).put("extra", true);
        safeCompile(() -> TransformChain.compile(input, array(unknownConfig), BUDGET));
        ObjectNode unknownField = first.deepCopy(); ((ObjectNode) unknownField.at("/outputFields/0")).put("maxLength", 1);
        safeCompile(() -> TransformChain.compile(input, array(unknownField), BUDGET));
    }

    @Test void arrayBudgetsAreEnforcedForSourceStepsAndAllOperatorConfigurations() throws Exception {
        ArrayNode input = array(field("v", "INT64"));
        safeCompile(() -> TransformChain.compile(input, array(), BUDGET));
        safeCompile(() -> TransformChain.compile(input, array(identityStep(input)), 0));
        safeCompile(() -> TransformChain.compile(array(), array(identityStep(input)), BUDGET));
        ArrayNode steps = array();
        for (int i = 0; i < 16; i++) steps.add(identityStep(input).put("nodeId", "n" + i));
        assertNotNull(TransformChain.compile(input, steps, BUDGET));
        steps.add(identityStep(input).put("nodeId", "n16"));
        safeCompile(() -> TransformChain.compile(input, steps, BUDGET));
        ArrayNode tooMany = array();
        for (int i = 0; i < 257; i++) tooMany.add(field("f" + i, "INT64"));
        safeCompile(() -> TransformChain.compile(tooMany, array(identityStep(input)), BUDGET));
        for (String kind : List.of("MAP", "TYPE_CAST", "NULL_POLICY")) {
            String key = kind.equals("MAP") ? "mappings" : "fields";
            safeCompile(() -> one(input, kind, object().set(key, array()), input));
            ArrayNode oversized = array();
            for (int i = 0; i < 257; i++) oversized.add(kind.equals("MAP") ? mapping("v", "f" + i)
                    : kind.equals("TYPE_CAST") ? field("f" + i, "INT64") : policy("f" + i, "FAIL", null));
            safeCompile(() -> one(input, kind, object().set(key, oversized), input));
        }
    }

    @Test void numericByteBudgetsAreBoundedWithoutExpandingExtremeDecimalExponents() throws Exception {
        ArrayNode integer = array(field("v", "INT64"));
        TransformChain small = TransformChain.compile(integer, array(identityStep(integer)), 7);
        safeValue(() -> small.apply(row(integer, 1L)));
        ArrayNode decimal = array(field("v", "DECIMAL").put("precision", 1000).put("scale", 0));
        BigDecimal thousandDigits = new BigDecimal("1E+999");
        TransformChain atLimit = TransformChain.compile(decimal, array(identityStep(decimal)), 1000);
        assertEquals(thousandDigits, atLimit.apply(row(decimal, thousandDigits)).get(0));
        TransformChain tooSmall = TransformChain.compile(decimal, array(identityStep(decimal)), 999);
        safeValue(() -> tooSmall.apply(row(decimal, thousandDigits)));
        TransformChain zero = TransformChain.compile(decimal, array(identityStep(decimal)), 1);
        BigDecimal extremeZero = new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE);
        assertEquals(extremeZero, zero.apply(row(decimal, extremeZero)).get(0));
    }

    @Test void operatorsAcceptThe256EntryBoundaryAndRejectAdditionalConfigKeys() throws Exception {
        ArrayNode source = array(field("v", "INT64"));
        ArrayNode projections = array(), mapped = array(), casts = array(), required = array(), policies = array();
        for (int i = 0; i < 256; i++) {
            String name = "f" + i;
            projections.add(mapping("v", name)); mapped.add(field(name, "INT64")); casts.add(field(name, "STRING"));
            required.add(field(name, "INT64").put("nullable", false)); policies.add(policy(name, "FAIL", null));
        }
        TypedRecord projected = one(source, "MAP", object().set("mappings", projections), mapped).apply(row(source, 7L));
        assertEquals(256, projected.size()); assertEquals(7L, projected.get(255));
        TypedRecord converted = one(mapped, "TYPE_CAST", object().set("fields", casts), casts).apply(projected);
        assertEquals("7", converted.get(0)); assertEquals("7", converted.get(255));
        assertEquals(256, one(mapped, "NULL_POLICY", object().set("fields", policies), required).apply(projected).size());
        for (String kind : List.of("MAP", "TYPE_CAST", "NULL_POLICY", "FILTER")) {
            ObjectNode config = object();
            switch (kind) {
                case "MAP" -> config.set("mappings", array(mapping("v", "v")));
                case "TYPE_CAST" -> config.set("fields", source.deepCopy());
                case "NULL_POLICY" -> config.set("fields", array(policy("v", "FAIL", null)));
                default -> config.set("predicate", unary("IS_NULL", "v"));
            }
            config.put("unexpected", true);
            safeCompile(() -> one(source, kind, config, source));
        }
    }

    @Test void chainedMapCastNullPolicyAndFilterUseEachDerivedSchemaInSequence() throws Exception {
        ArrayNode s0 = array(field("raw", "STRING"));
        ArrayNode s1 = array(field("v", "STRING"));
        ArrayNode s2 = array(field("v", "INT64"));
        ArrayNode s3 = array(field("v", "INT64").put("nullable", false));
        ArrayNode steps = array(step("m", "MAP", object().set("mappings", array(mapping("raw", "v"))), s0, s1),
                step("c", "TYPE_CAST", object().set("fields", s2), s1, s2),
                step("n", "NULL_POLICY", object().set("fields", array(policy("v", "DEFAULT", WorkerJson.JSON.getNodeFactory().numberNode(5)))), s2, s3),
                step("f", "FILTER", object().set("predicate", comparison("GE", "v", WorkerJson.JSON.getNodeFactory().numberNode(5))), s3, s3));
        TransformChain chain = TransformChain.compile(s0, steps, BUDGET);
        assertEquals(5L, chain.apply(row(s0, (Object) null)).get(0));
        assertEquals(9L, chain.apply(row(s0, "9")).get(0));
        assertNull(chain.apply(row(s0, "4")));
        safeValue(() -> chain.apply(row(s0, "secret-invalid")));
    }

    @Test void stringPreservesSchemasNullsAndUnchangedValuesWhileTrimmingUnicodeWhitespace() throws Exception {
        ArrayNode source = array(field("名称", "STRING").put("maxLength", 40), field("keep", "STRING"), field("id", "INT64"));
        ObjectNode config = object().set("fields", array(policy("名称", "TRIM", null)));
        TransformChain chain = one(source, "STRING", config, source);
        TypedRecord original = row(source, " Hello ", "same", 7L);
        assertEquals(source, chain.outputFields());
        assertEquals(List.of("Hello", "same", 7L), chain.apply(original).values());
        assertEquals(" Hello ", original.get(0));
        assertNull(chain.apply(row(source, null, "same", 7L)).get(0));
        assertEquals(" x ", chain.apply(row(source, " x ", "same", 7L)).get(0));
    }

    @Test void stringCaseConversionUsesRootRulesAndRejectsLengthOrByteExpansionWithoutTruncating() throws Exception {
        ArrayNode source = array(field("v", "STRING").put("maxLength", 50));
        TransformChain lower = one(source, "STRING", object().set("fields", array(policy("v", "LOWER", null))), source);
        TransformChain upper = one(source, "STRING", object().set("fields", array(policy("v", "UPPER", null))), source);
        assertEquals("ii̇", lower.apply(row(source, "Iİ")).get(0));
        assertEquals("SS中", upper.apply(row(source, "ß中")).get(0));
        ArrayNode narrow = array(field("v", "STRING").put("maxLength", 1));
        TransformChain constrained = one(narrow, "STRING", object().set("fields", array(policy("v", "UPPER", null))), narrow);
        safeValue(() -> constrained.apply(row(narrow, "ß")));
        ArrayNode wide = array(field("v", "STRING"));
        TransformChain bytes = TransformChain.compile(wide,
                array(step("lower", "STRING", object().set("fields", array(policy("v", "LOWER", null))), wide, wide)), 1024);
        safeValue(() -> bytes.apply(row(wide, "İ".repeat(400))));
    }

    @Test void stringRejectsUnknownActionsDuplicateFieldsMissingNamesAndNonStringInputs() {
        ArrayNode source = array(field("v", "STRING"), field("id", "INT64"));
        List<JsonNode> configs = List.of(object(), object().set("fields", array()),
                object().set("fields", array(policy("v", "SCRIPT", null))),
                object().set("fields", array(policy("missing", "TRIM", null))),
                object().set("fields", array(policy("id", "TRIM", null))),
                object().set("fields", array(policy("v", "TRIM", null), policy("v", "UPPER", null))),
                object().set("fields", array(policy("v", "TRIM", null).put("expression", "private-expression"))),
                object().put("locale", "tr").set("fields", array(policy("v", "LOWER", null))));
        for (JsonNode config : configs) safeCompile(() -> one(source, "STRING", config, source));
        ArrayNode changed = source.deepCopy();
        ((ObjectNode) changed.get(0)).put("maxLength", 20);
        safeCompile(() -> one(source, "STRING", object().set("fields", array(policy("v", "TRIM", null))), changed));
    }

    private static ObjectNode field(String name, String type) {
        ObjectNode field = object().put("name", name).put("type", type).put("nullable", true);
        switch (type) {
            case "DECIMAL" -> field.put("precision", 20).put("scale", 4);
            case "STRING", "BINARY" -> field.put("maxLength", 10_000);
            case "TIME", "LOCAL_DATETIME", "INSTANT" -> field.put("fractionalSecondPrecision", 9);
            default -> { }
        }
        return field;
    }
    private static Object sample(ValueType type) {
        return switch (type) {
            case BOOLEAN -> true;
            case INT64 -> 42L;
            case DECIMAL -> new BigDecimal("42.00");
            case STRING -> "42";
            case BINARY -> new byte[]{1, 2};
            case DATE -> LocalDate.parse("2024-02-29");
            case TIME -> LocalTime.parse("12:34:56.123456789");
            case LOCAL_DATETIME -> LocalDateTime.parse("2024-02-29T12:34:56.123456789");
            case INSTANT -> Instant.parse("2024-02-29T12:34:56.123456789Z");
        };
    }
    private static JsonNode literal(ValueType type) {
        return switch (type) {
            case INT64 -> WorkerJson.JSON.getNodeFactory().numberNode(42L);
            case DECIMAL -> WorkerJson.JSON.getNodeFactory().numberNode((BigDecimal) sample(type));
            case BOOLEAN -> WorkerJson.JSON.getNodeFactory().booleanNode(true);
            default -> WorkerJson.JSON.getNodeFactory().textNode(switch (type) {
                case BINARY -> "AQI=";
                case STRING -> "42";
                default -> sample(type).toString();
            });
        };
    }
    private static ObjectNode object() { return WorkerJson.JSON.createObjectNode(); }
    private static ArrayNode array(JsonNode... nodes) {
        ArrayNode array = WorkerJson.JSON.createArrayNode(); for (JsonNode node : nodes) array.add(node.deepCopy()); return array;
    }
    private static ObjectNode mapping(String source, String target) { return object().put("source", source).put("target", target); }
    private static ObjectNode policy(String field, String action, JsonNode value) {
        ObjectNode result = object().put("name", field).put("action", action);
        if (value != null) result.set("value", value.deepCopy());
        return result;
    }
    private static ObjectNode step(String id, String kind, JsonNode config, ArrayNode input, ArrayNode output) {
        ObjectNode step = object().put("nodeId", id).put("kind", kind);
        step.set("config", config.deepCopy()); step.set("inputFields", input.deepCopy()); step.set("outputFields", output.deepCopy());
        return step;
    }
    private static ObjectNode identityStep(ArrayNode fields) {
        ArrayNode mappings = array(); for (JsonNode field : fields) mappings.add(mapping(field.get("name").asText(), field.get("name").asText()));
        return step("identity", "MAP", object().set("mappings", mappings), fields, fields);
    }
    private static TransformChain one(ArrayNode input, String kind, JsonNode config, ArrayNode output) throws IOException {
        return TransformChain.compile(input, array(step("one", kind, config, input, output)), BUDGET);
    }
    private static TransformChain filtering(ArrayNode input, JsonNode predicate) throws IOException {
        return one(input, "FILTER", object().set("predicate", predicate), input);
    }
    private static ObjectNode unary(String op, String field) { return object().put("op", op).put("field", field); }
    private static ObjectNode comparison(String op, String field, JsonNode value) { return unary(op, field).set("value", value.deepCopy()); }
    private static ObjectNode logical(String op, JsonNode... args) { return object().put("op", op).set("args", array(args)); }
    private static ObjectNode not(JsonNode arg) { return object().put("op", "NOT").set("arg", arg.deepCopy()); }
    private static TypedRecord row(ArrayNode fields, Object... values) throws IOException {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), Arrays.asList(values));
    }
    private static void safeCompile(Executable action) {
        IOException failure = assertThrows(IOException.class, action);
        assertEquals("TRANSFORM_INVALID", failure.getMessage()); assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
    }
    private static void safeValue(Executable action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action);
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage()); assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
    }
}
