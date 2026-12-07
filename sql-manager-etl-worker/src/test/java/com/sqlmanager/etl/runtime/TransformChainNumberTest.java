package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TransformChainNumberTest {
    private static final int BUDGET = 65_536;

    @Test void implementsEveryArithmeticActionWithoutMutatingTheInputRow() throws Exception {
        ArrayNode decimal = fields(field("amount", "DECIMAL", true, 8, 2));
        Object[][] cases = {
                {"ADD", "3.25", "HALF_EVEN", new BigDecimal("10.25")},
                {"SUBTRACT", "3.25", "HALF_EVEN", new BigDecimal("3.75")},
                {"MULTIPLY", "3.25", "HALF_EVEN", new BigDecimal("22.75")},
                {"DIVIDE", "2", "HALF_EVEN", new BigDecimal("3.50")},
                {"ABS", null, "UNNECESSARY", new BigDecimal("7.50")},
                {"NEGATE", null, "UNNECESSARY", new BigDecimal("7.50")}
        };
        for (Object[] test : cases) {
            String action = (String) test[0];
            TransformChain chain = compile(decimal, operation("amount", action, (String) test[1], (String) test[2]));
            TypedRecord original = row(decimal, new BigDecimal("-7.50"));
            if (action.equals("ADD") || action.equals("SUBTRACT") || action.equals("MULTIPLY") || action.equals("DIVIDE"))
                original = row(decimal, new BigDecimal("7.00"));
            TypedRecord output = chain.apply(original);
            assertEquals(test[3], output.get("amount"), action);
            BigDecimal expectedOriginal = action.equals("ABS") || action.equals("NEGATE")
                    ? new BigDecimal("-7.50") : new BigDecimal("7.00");
            assertEquals(expectedOriginal, original.get("amount"), action + " input unchanged");
            assertEquals(original.schema(), output.schema());
        }

        ArrayNode integer = fields(field("n", "INT64", true, null, null));
        assertEquals(8L, compile(integer, operation("n", "ADD", "0.5", "HALF_UP")).apply(row(integer, 7L)).get(0));
        assertEquals(Long.MIN_VALUE + 1L,
                compile(integer, operation("n", "ADD", "1", "UNNECESSARY")).apply(row(integer, Long.MIN_VALUE)).get(0));
    }

    @Test void allEightExplicitModesHandlePositiveAndNegativeTies() throws Exception {
        ArrayNode decimal = fields(field("n", "DECIMAL", false, 4, 0));
        Object[][] expected = {
                {"UP", 3L, -3L}, {"DOWN", 2L, -2L}, {"CEILING", 3L, -2L}, {"FLOOR", 2L, -3L},
                {"HALF_UP", 3L, -3L}, {"HALF_DOWN", 2L, -2L}, {"HALF_EVEN", 2L, -2L}
        };
        for (Object[] entry : expected) {
            String mode = (String) entry[0];
            TransformChain chain = compile(decimal, operation("n", "DIVIDE", "2", mode));
            assertEquals(new BigDecimal(entry[1].toString()), chain.apply(row(decimal, new BigDecimal("5"))).get(0), mode + " +tie");
            assertEquals(new BigDecimal(entry[2].toString()), chain.apply(row(decimal, new BigDecimal("-5"))).get(0), mode + " -tie");
        }
        TransformChain unnecessary = compile(decimal, operation("n", "DIVIDE", "2", "UNNECESSARY"));
        assertEquals(new BigDecimal("2"), unnecessary.apply(row(decimal, new BigDecimal("4"))).get(0));
        assertValueFailure(() -> unnecessary.apply(row(decimal, new BigDecimal("5"))));
        assertValueFailure(() -> unnecessary.apply(row(decimal, new BigDecimal("-5"))));
    }

    @Test void nullableValuesStayNullAndExtremeScaleZeroIsNormalizedBeforeEveryOperation() throws Exception {
        ArrayNode fields = fields(field("n", "DECIMAL", true, 1000, 0));
        for (String action : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "ABS", "NEGATE")) {
            String operand = action.equals("DIVIDE") ? "3" : action.equals("MULTIPLY") ? "9" : "0";
            String mode = action.equals("DIVIDE") ? "HALF_EVEN" : "UNNECESSARY";
            TransformChain chain = compile(fields, operation("n", action,
                    SetHolder.binary(action) ? operand : null, mode));
            assertNull(chain.apply(row(fields, (Object) null)).get(0), action);
            TypedRecord extremeZero = row(fields, new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE));
            assertEquals(new BigDecimal("0"), chain.apply(extremeZero).get(0), action);
            assertEquals(Integer.MIN_VALUE, ((BigDecimal) extremeZero.get(0)).scale());
        }
    }

    @Test void malformedShapesOperandsActionsAndModesAreCompileErrorsWithoutDiagnosticLeaks() {
        ArrayNode fields = fields(field("n", "INT64", true, null, null));
        List<Consumer<ObjectNode>> invalid = new ArrayList<>();
        for (String value : List.of("", " ", "+1", "01", "-01", ".1", "1.", "1e2", "NaN", "Infinity", " 1", "1 ", "-0e0"))
            invalid.add(config -> config.put("operand", value));
        invalid.add(config -> config.put("operand", "1".repeat(129)));
        invalid.add(config -> config.put("operand", 1));
        invalid.add(config -> config.put("extra", true));
        invalid.add(config -> config.put("roundingMode", ""));
        invalid.add(config -> config.put("roundingMode", "half_up"));
        invalid.add(config -> config.put("action", "EXPRESSION"));
        invalid.add(config -> config.put("name", "absent"));
        invalid.add(config -> config.put("name", "n").put("roundingMode", "HALF_EVEN").remove("operand"));
        invalid.add(config -> config.put("name", "n").put("action", "ABS").put("roundingMode", "UP").put("operand", "1"));
        invalid.add(config -> config.put("name", "n").put("action", "DIVIDE").put("operand", "-0.00"));
        invalid.add(config -> config.put("name", "n").put("action", "DIVIDE").put("operand", "0.000"));
        for (Consumer<ObjectNode> change : invalid) {
            ObjectNode operation = validOperation("n", "ADD", "1", "HALF_UP");
            change.accept(operation);
            ObjectNode config = config(WorkerJson.JSON.createArrayNode().add(operation));
            IOException failure = assertThrows(IOException.class, () -> compileConfig(fields, config));
            assertEquals("TRANSFORM_INVALID", failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(failure.toString().contains("absent"));
        }

        ObjectNode noOperand = config(operation("n", "ABS", null, "UNNECESSARY"));
        assertDoesNotThrow(() -> compileConfig(fields, noOperand));
        ObjectNode noMode = config(WorkerJson.JSON.createArrayNode().add(validOperation("n", "ABS", null, null)));
        IOException noModeFailure = assertThrows(IOException.class, () -> compileConfig(fields, noMode));
        assertEquals("TRANSFORM_INVALID", noModeFailure.getMessage());
        ObjectNode duplicate = WorkerJson.JSON.createObjectNode();
        ArrayNode operations = duplicate.putArray("fields");
        operations.add(validOperation("n", "ABS", null, "UNNECESSARY"));
        operations.add(validOperation("n", "NEGATE", null, "UP"));
        IOException duplicateFailure = assertThrows(IOException.class, () -> compileConfig(fields, duplicate));
        assertEquals("TRANSFORM_INVALID", duplicateFailure.getMessage());
        assertCompileFailure(fields("s", "STRING", 12), validOperation("s", "ABS", null, "UP"));
        assertDoesNotThrow(() -> compile(fields("d", "DECIMAL", 5, 2), operation("d", "ABS", null, "UP")));
    }

    @Test void roundsAfterEachDeclaredStepAndRequiresEachFrozenSchemaToMatch() throws Exception {
        ArrayNode decimal = fields(field("n", "DECIMAL", true, 6, 1));
        ObjectNode first = step("first", operation("n", "ADD", "0.26", "HALF_UP"), decimal, decimal);
        ArrayNode secondOutput = fields(field("n", "DECIMAL", true, 6, 1));
        ObjectNode second = step("second", operation("n", "MULTIPLY", "2", "HALF_EVEN"), decimal, secondOutput);
        ArrayNode steps = WorkerJson.JSON.createArrayNode().add(first).add(second);
        TransformChain chain = TransformChain.compile(decimal, steps, BUDGET);
        assertEquals(new BigDecimal("2.6"), chain.apply(row(decimal, new BigDecimal("1.0"))).get(0));
        ((ObjectNode) steps.get(1).get("inputFields").get(0)).put("scale", 2);
        IOException drift = assertThrows(IOException.class, () -> TransformChain.compile(decimal, steps, BUDGET));
        assertEquals("TRANSFORM_INVALID", drift.getMessage());
    }

    @Test void compiledOperationsAndReturnedRowsAreImmutableSnapshots() throws Exception {
        ArrayNode fields = fields(field("n", "DECIMAL", false, 8, 2));
        ArrayNode operations = operation("n", "ADD", "2.00", "UNNECESSARY");
        ArrayNode steps = WorkerJson.JSON.createArrayNode().add(step("n1", config(operations), fields, fields));
        TransformChain chain = TransformChain.compile(fields, steps, BUDGET);
        ((ObjectNode) steps.at("/0/config/fields/0")).put("operand", "99").put("action", "DIVIDE").put("roundingMode", "DOWN");
        ((ObjectNode) steps.at("/0/outputFields/0")).put("scale", 0);
        ((ObjectNode) steps.at("/0/inputFields/0")).put("precision", 1);
        fields.removeAll(); steps.removeAll(); ((ObjectNode) operations.get(0)).put("operand", "88");
        ArrayNode schema = fields(field("n", "DECIMAL", false, 8, 2));
        ArrayNode returnedFields = chain.outputFields(); returnedFields.removeAll();
        assertEquals(schema, chain.outputFields());
        assertEquals(new BigDecimal("4.00"), chain.apply(row(schema, new BigDecimal("2.00"))).get(0));
        TypedRecord input = row(schema, new BigDecimal("2.00"));
        assertThrows(UnsupportedOperationException.class, () -> chain.apply(input).values().clear());
        assertEquals(new BigDecimal("2.00"), input.get(0));
        assertThrows(UnsupportedOperationException.class, () -> chain.outputSpecs().clear());
    }

    @Test void operandZeroDivisionNullOverflowAndAllValueFailuresAreSafe() throws Exception {
        ArrayNode integer = fields(field("n", "INT64", true, null, null));
        assertCompileFailure(integer, validOperation("n", "DIVIDE", "-0", "DOWN"));
        assertValueFailure(() -> compile(integer, operation("n", "ADD", "1", "UNNECESSARY")).apply(row(integer, Long.MAX_VALUE)));
        assertValueFailure(() -> compile(integer, operation("n", "NEGATE", null, "UNNECESSARY")).apply(row(integer, Long.MIN_VALUE)));
        ArrayNode decimal = fields(field("n", "DECIMAL", true, 5, 2));
        assertValueFailure(() -> compile(decimal, operation("n", "MULTIPLY", "10", "UNNECESSARY"))
                .apply(row(decimal, new BigDecimal("999.99"))));
    }

    @Test void precisionScaleAndConfiguredByteBudgetBoundLargeNumbers() throws Exception {
        ArrayNode wide = fields(field("n", "DECIMAL", true, 1000, 0));
        TransformChain wideChain = compile(wide, operation("n", "ADD", "1", "UNNECESSARY"));
        BigDecimal large = new BigDecimal("9".repeat(999) + "8");
        assertEquals(new BigDecimal("9".repeat(1000)), wideChain.apply(row(wide, large)).get(0));
        assertValueFailure(() -> compile(wide, operation("n", "MULTIPLY", "9", "UNNECESSARY"))
                .apply(row(wide, new BigDecimal("9".repeat(1000)))));

        ArrayNode highScale = fields(field("n", "DECIMAL", true, 1000, 999));
        BigDecimal manyFractionalZeros = new BigDecimal("1." + "0".repeat(999));
        TransformChain enoughBudget = compile(highScale, operation("n", "ABS", null, "UNNECESSARY"), 1001);
        assertEquals(manyFractionalZeros, enoughBudget.apply(row(highScale, manyFractionalZeros)).get(0));
        TransformChain tooLittleBudget = compile(highScale, operation("n", "ABS", null, "UNNECESSARY"), 1000);
        assertValueFailure(() -> tooLittleBudget.apply(row(highScale, manyFractionalZeros)));
    }

    @Test void eachStepBudgetIsEnforcedAfterArithmeticAndErrorsNeverExposeValuesOrCauses() throws Exception {
        ArrayNode fields = fields(field("n", "DECIMAL", false, 10, 2));
        TransformChain chain = compile(fields, operation("n", "MULTIPLY", "100", "UNNECESSARY"), 5);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> chain.apply(row(fields, new BigDecimal("12.34"))));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("12.34"));
    }

    @TestFactory Stream<DynamicTest> everyBinaryActionUsesExplicitRoundingForBothNumericTypesSignsAndTieParities() {
        String[] modes = {"UP", "DOWN", "CEILING", "FLOOR", "HALF_UP", "HALF_DOWN", "HALF_EVEN", "UNNECESSARY"};
        int[][] integerPositive = {{3, 3, 3, 4}, {2, 2, 2, 3}, {3, 3, 3, 4}, {2, 2, 2, 3},
                {2, 3, 3, 4}, {2, 2, 3, 3}, {2, 2, 3, 4}};
        int[][] integerNegative = {{-3, -3, -3, -4}, {-2, -2, -2, -3}, {-2, -2, -2, -3}, {-3, -3, -3, -4},
                {-2, -3, -3, -4}, {-2, -2, -3, -3}, {-2, -2, -3, -4}};
        int[][] decimalPositiveTenths = {{22, 22, 22, 23}, {21, 21, 21, 22}, {22, 22, 22, 23}, {21, 21, 21, 22},
                {21, 22, 22, 23}, {21, 21, 22, 22}, {21, 22, 22, 22}};
        int[][] decimalNegativeTenths = {{-22, -22, -22, -23}, {-21, -21, -21, -22}, {-21, -21, -21, -22}, {-22, -22, -22, -23},
                {-21, -22, -22, -23}, {-21, -21, -22, -22}, {-21, -22, -22, -22}};
        List<DynamicTest> tests = new ArrayList<>();
        for (boolean decimal : List.of(false, true)) {
            int[] hundredths = decimal ? new int[]{211, 215, 216, 225} : new int[]{210, 250, 260, 350};
            for (int sign : List.of(-1, 1)) {
                for (String action : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE")) {
                    for (int mode = 0; mode < modes.length; mode++) {
                        for (int point = 0; point < hundredths.length; point++) {
                            String rounding = modes[mode];
                            BigDecimal exact = BigDecimal.valueOf((long) sign * hundredths[point], 2);
                            BigDecimal source = switch (action) {
                                case "ADD", "SUBTRACT" -> BigDecimal.ZERO;
                                case "MULTIPLY" -> BigDecimal.ONE;
                                default -> exact.multiply(BigDecimal.valueOf(100));
                            };
                            String operand = switch (action) {
                                case "ADD", "MULTIPLY" -> exact.toPlainString();
                                case "SUBTRACT" -> exact.negate().toPlainString();
                                default -> "100";
                            };
                            boolean mustFail = mode == modes.length - 1;
                            int rounded = mustFail ? 0 : decimal
                                    ? (sign > 0 ? decimalPositiveTenths[mode][point] : decimalNegativeTenths[mode][point])
                                    : (sign > 0 ? integerPositive[mode][point] : integerNegative[mode][point]);
                            String label = (decimal ? "DECIMAL" : "INT64") + " " + action + " " + rounding + " " + exact;
                            tests.add(DynamicTest.dynamicTest(label, () -> {
                                ArrayNode schema = decimal ? fields(field("n", "DECIMAL", false, 8, 1))
                                        : fields(field("n", "INT64", false, null, null));
                                Object value = decimal ? source.setScale(1) : source.longValueExact();
                                TypedRecord input = row(schema, value);
                                TransformChain chain = compile(schema, operation("n", action, operand, rounding));
                                if (mustFail) assertValueFailure(() -> chain.apply(input));
                                else {
                                    Object expected = decimal ? BigDecimal.valueOf(rounded, 1) : (long) rounded;
                                    assertEquals(expected, chain.apply(input).get(0));
                                }
                                assertEquals(value, input.get(0));
                            }));
                        }
                    }
                }
            }
        }
        return tests.stream();
    }

    @Test void exactResultsAllActionsModesSignsAndNegativeDivisorsRemainExact() throws Exception {
        for (boolean decimal : List.of(false, true)) {
            ArrayNode schema = decimal ? fields(field("n", "DECIMAL", true, 8, 2))
                    : fields(field("n", "INT64", true, null, null));
            for (String mode : List.of("UP", "DOWN", "CEILING", "FLOOR", "HALF_UP", "HALF_DOWN", "HALF_EVEN", "UNNECESSARY")) {
                for (int sign : List.of(-1, 1)) {
                    Object value = decimal ? new BigDecimal(sign * 8).setScale(2) : (long) sign * 8;
                    String[] actions = {"ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "ABS", "NEGATE"};
                    String[] operands = {"-2", "-2", "-2", "-2", null, null};
                    long[] expected = {sign * 8L - 2, sign * 8L + 2, sign * -16L, sign * -4L, 8, sign * -8L};
                    for (int i = 0; i < actions.length; i++) {
                        TransformChain chain = compile(schema, operation("n", actions[i], operands[i], mode));
                        Object result = decimal ? BigDecimal.valueOf(expected[i]).setScale(2) : expected[i];
                        assertEquals(result, chain.apply(row(schema, value)).get(0), actions[i] + mode + sign);
                        assertNull(chain.apply(row(schema, (Object) null)).get(0), actions[i] + " NULL");
                    }
                }
            }
        }
    }

    @Test void strictJsonShapesCannotSmuggleAnOperandModeActionOrConfiguration() {
        ArrayNode schema = fields(field("n", "INT64", false, null, null));
        List<Consumer<ObjectNode>> malformed = List.of(
                o -> o.putNull("operand"), o -> o.put("operand", true), o -> o.put("operand", 1.5),
                o -> o.putArray("operand"), o -> o.putObject("operand"),
                o -> o.put("operand", "1;System.exit(0)"), o -> o.put("operand", "1\n"),
                o -> o.put("operand", "١"), o -> o.put("operand", "--1"), o -> o.put("operand", "-"),
                o -> o.putNull("roundingMode"), o -> o.put("roundingMode", 1), o -> o.putArray("roundingMode"),
                o -> o.put("roundingMode", " HALF_UP"), o -> o.put("roundingMode", "HALF_UP "),
                o -> o.remove("roundingMode"), o -> o.remove("action"), o -> o.putNull("action"),
                o -> o.put("action", "add"), o -> o.put("action", " ADD"), o -> o.put("action", "MOD"),
                o -> o.put("action", 1), o -> o.remove("name"), o -> o.putNull("name"),
                o -> o.put("name", ""), o -> o.put("name", true), o -> o.put("name", " n"),
                o -> o.put("locale", "en-US"), o -> o.put("expression", "n+1"), o -> o.putObject("script"));
        for (Consumer<ObjectNode> change : malformed) {
            ObjectNode op = validOperation("n", "ADD", "1", "HALF_UP");
            change.accept(op);
            assertCompileFailure(schema, op);
        }
        for (String action : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE"))
            assertCompileFailure(schema, validOperation("n", action, null, "UP"));
        for (String action : List.of("ABS", "NEGATE")) {
            ObjectNode unary = validOperation("n", action, null, "UP");
            unary.putNull("operand");
            assertCompileFailure(schema, unary);
        }
        for (String zero : List.of("0", "-0", "0.0", "-0.0", "0." + "0".repeat(126)))
            assertCompileFailure(schema, validOperation("n", "DIVIDE", zero, "DOWN"));
        List<JsonNode> badFields = List.of(WorkerJson.JSON.getNodeFactory().nullNode(), WorkerJson.JSON.createObjectNode(),
                WorkerJson.JSON.getNodeFactory().textNode("fields"), WorkerJson.JSON.getNodeFactory().booleanNode(true),
                WorkerJson.JSON.createArrayNode(), WorkerJson.JSON.createArrayNode().addNull(),
                WorkerJson.JSON.createArrayNode().add(1));
        for (JsonNode bad : badFields) assertInvalidConfig(schema, WorkerJson.JSON.createObjectNode().set("fields", bad));
        assertInvalidConfig(schema, WorkerJson.JSON.createObjectNode());
        ObjectNode extra = config(operation("n", "ABS", null, "UP")).put("extra", true);
        assertInvalidConfig(schema, extra);
    }

    @Test void exactOperandAndOperationCountBoundariesAreAcceptedAndNonNumericFieldsRejected() throws Exception {
        ArrayNode wide = fields(field("n", "DECIMAL", false, 1000, 0));
        String maxOperand = "9".repeat(128);
        assertEquals(new BigDecimal(maxOperand), compile(wide, operation("n", "ADD", maxOperand, "UNNECESSARY"))
                .apply(row(wide, BigDecimal.ZERO)).get(0));
        for (String valid : List.of("0", "-0", "0.00", "-0.00", "-1", "-0.1", "0.1", "-" + "9".repeat(127)))
            assertDoesNotThrow(() -> compile(wide, operation("n", "ADD", valid, "DOWN")), valid);
        ArrayNode schema = WorkerJson.JSON.createArrayNode(), ops = WorkerJson.JSON.createArrayNode();
        Object[] values = new Object[256];
        for (int i = 0; i < 256; i++) {
            schema.add(field("n" + i, "INT64", false, null, null));
            ops.add(validOperation("n" + i, "ADD", "1", "UNNECESSARY")); values[i] = (long) i;
        }
        TypedRecord result = compile(schema, ops).apply(row(schema, values));
        assertEquals(256, result.size());
        for (int i = 0; i < 256; i++) assertEquals((long) i + 1, result.get(i));
        ops.add(validOperation("n0", "ABS", null, "DOWN"));
        assertCompileFailure(schema, ops);
        ArrayNode emptySchema = WorkerJson.JSON.createArrayNode();
        assertCompileFailure(emptySchema, operation("n", "ABS", null, "UP"));
        ArrayNode oversizedSchema = schema.deepCopy();
        oversizedSchema.add(field("n256", "INT64", false, null, null));
        assertCompileFailure(oversizedSchema, operation("n0", "ABS", null, "UP"));
        for (String type : List.of("STRING", "BINARY", "BOOLEAN", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ObjectNode declaration = field("n", type, true, null, null);
            if (List.of("STRING", "BINARY").contains(type)) declaration.put("maxLength", 32);
            if (List.of("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) declaration.put("fractionalSecondPrecision", 9);
            ArrayNode nonNumeric = fields(declaration);
            assertDoesNotThrow(() -> RecordSnapshotSupport.fields(nonNumeric), type + " must be a valid schema");
            assertCompileFailure(nonNumeric, operation("n", "ABS", null, "UP"));
        }
    }

    @Test void numberPreservesEveryFieldOrderAndMetadataAndCannotRebindAStaleStageSchema() throws Exception {
        ArrayNode schema = fields(field("n", "DECIMAL", true, 6, 2), field("i", "INT64", false, null, null),
                field("s", "STRING", true, null, null).put("maxLength", 20),
                field("b", "BINARY", true, null, null).put("maxLength", 20),
                field("t", "TIME", true, null, null).put("fractionalSecondPrecision", 3));
        ArrayNode ops = operation("i", "ADD", "1", "DOWN");
        ops.add(validOperation("n", "MULTIPLY", "2", "DOWN"));
        TransformChain chain = compile(schema, ops);
        assertEquals(schema, chain.outputFields());
        TypedRecord input = row(schema, new BigDecimal("1.23"), 4L, "stay", new byte[]{1, 2}, java.time.LocalTime.of(1, 2, 3, 123_000_000));
        TypedRecord output = chain.apply(input);
        assertEquals(new BigDecimal("2.46"), output.get(0)); assertEquals(5L, output.get(1));
        assertEquals("stay", output.get(2)); assertArrayEquals(new byte[]{1, 2}, (byte[]) output.get(3));
        assertEquals(input.get(4), output.get(4));
        ((byte[]) output.get(3))[0] = 9;
        assertArrayEquals(new byte[]{1, 2}, (byte[]) input.get(3));
        List<Consumer<ArrayNode>> changes = List.of(
                s -> ((ObjectNode) s.get(0)).put("name", "changed"),
                s -> { ((ObjectNode) s.get(0)).put("type", "INT64").remove(List.of("precision", "scale")); },
                s -> ((ObjectNode) s.get(0)).put("nullable", false),
                s -> ((ObjectNode) s.get(0)).put("precision", 7), s -> ((ObjectNode) s.get(0)).put("scale", 3),
                s -> ((ObjectNode) s.get(2)).put("maxLength", 21),
                s -> ((ObjectNode) s.get(4)).put("fractionalSecondPrecision", 4),
                s -> { JsonNode first = s.remove(0); s.insert(1, first); }, s -> s.remove(4));
        for (Consumer<ArrayNode> change : changes) {
            for (String key : List.of("inputFields", "outputFields")) {
                ObjectNode step = step("number", ops, schema, schema);
                change.accept((ArrayNode) step.get(key));
                assertSafeCompileFailure(() -> TransformChain.compile(schema, WorkerJson.JSON.createArrayNode().add(step), BUDGET));
            }
        }
        ArrayNode source = fields(field("text", "STRING", true, null, null).put("maxLength", 30));
        ArrayNode renamed = fields(field("n", "STRING", true, null, null).put("maxLength", 30));
        ArrayNode numeric = fields(field("n", "DECIMAL", true, 8, 2));
        ObjectNode mapConfig = WorkerJson.JSON.createObjectNode();
        mapConfig.putArray("mappings").addObject().put("source", "text").put("target", "n");
        ObjectNode map = step("map", mapConfig, source, renamed).put("kind", "MAP");
        ObjectNode cast = step("cast", config(numeric), renamed, numeric).put("kind", "TYPE_CAST");
        ObjectNode number = step("number", operation("n", "DIVIDE", "3", "HALF_UP"), numeric, numeric);
        ArrayNode stages = WorkerJson.JSON.createArrayNode().add(map).add(cast).add(number);
        assertEquals(new BigDecimal("0.33"), TransformChain.compile(source, stages, BUDGET).apply(row(source, "1.00")).get(0));
        ((ObjectNode) number.at("/config/fields/0")).put("name", "text");
        assertSafeCompileFailure(() -> TransformChain.compile(source, stages, BUDGET));
    }

    @Test void failuresCoverBothLongBoundariesRoundingCarryAndDoNotModifyTheInput() throws Exception {
        ArrayNode integers = fields(field("n", "INT64", false, null, null));
        Object[][] cases = {{Long.MIN_VALUE, "ABS", null}, {Long.MIN_VALUE, "NEGATE", null},
                {Long.MIN_VALUE, "SUBTRACT", "1"}, {Long.MAX_VALUE, "ADD", "1"},
                {Long.MAX_VALUE, "MULTIPLY", "2"}, {Long.MIN_VALUE, "DIVIDE", "-1"},
                {Long.MAX_VALUE, "ADD", "0.5"}, {Long.MIN_VALUE, "SUBTRACT", "0.5"}};
        for (Object[] test : cases) {
            TypedRecord input = row(integers, test[0]);
            TransformChain chain = compile(integers, operation("n", (String) test[1], (String) test[2], "HALF_UP"));
            assertValueFailure(() -> chain.apply(input)); assertEquals(test[0], input.get(0));
        }
        ArrayNode decimal = fields(field("n", "DECIMAL", false, 4, 2));
        TypedRecord input = row(decimal, new BigDecimal("99.99"));
        assertValueFailure(() -> compile(decimal, operation("n", "ADD", "0.005", "HALF_UP")).apply(input));
        assertEquals(new BigDecimal("99.99"), input.get(0));
        assertEquals(new BigDecimal("99.99"), compile(decimal, operation("n", "ADD", "0.005", "DOWN")).apply(input).get(0));
    }

    @Test void numberCannotHideAnOversizedSourceOrIntermediateResultBehindALaterShrink() throws Exception {
        long limit = com.sqlmanager.etl.connector.jdbc.JdbcBudgets.DEFAULT_BATCH_BYTES;
        int nearLimit = (int) (limit / 8);
        ArrayNode schema = fields(field("n", "DECIMAL", false, 5, 0));
        for (int i = 0; i < 8; i++) schema.add(field("s" + i, "STRING", false, null, null).put("maxLength", nearLimit));
        Object[] values = new Object[9]; values[0] = new BigDecimal("1");
        for (int i = 1; i < 8; i++) values[i] = "a".repeat(nearLimit);
        values[8] = "a".repeat(nearLimit - 1);
        TransformChain chain = compile(schema, operation("n", "MULTIPLY", "10", "UNNECESSARY"), nearLimit);
        assertValueFailure(() -> chain.apply(row(schema, values))); // source is within budget; arithmetic crosses it
        TransformChain identity = compile(schema, operation("n", "ABS", null, "UNNECESSARY"), nearLimit);
        assertEquals(new BigDecimal("1"), identity.apply(row(schema, values)).get(0));
        values[8] = "a".repeat(nearLimit);
        assertValueFailure(() -> identity.apply(row(schema, values)));
        ArrayNode decimal = fields(field("n", "DECIMAL", false, 10, 0));
        ObjectNode grow = step("grow", operation("n", "MULTIPLY", "10", "UNNECESSARY"), decimal, decimal);
        ObjectNode shrink = step("shrink", operation("n", "DIVIDE", "10", "UNNECESSARY"), decimal, decimal);
        TransformChain intermediate = TransformChain.compile(decimal, WorkerJson.JSON.createArrayNode().add(grow).add(shrink), 1);
        assertValueFailure(() -> intermediate.apply(row(decimal, BigDecimal.ONE)));
    }

    @Test void extremeZeroAndMaximumScaleArithmeticTerminateInABoundedChildHeap() throws Exception {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(executable, "-Xmx64m", "-cp", classPath, getClass().getName()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "NUMBER boundedness probe must terminate");
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), error); assertEquals("NUMBER_BOUNDED_OK\n", output); assertEquals("", error);
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    public static void main(String[] args) throws Exception {
        ArrayNode schema = fields(field("n", "DECIMAL", false, 1000, 1000));
        for (int zeroScale : List.of(Integer.MIN_VALUE, -1_000_000, 0, 1000)) {
            for (String action : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "ABS", "NEGATE")) {
                String operand = action.equals("DIVIDE") ? "3" : action.equals("MULTIPLY") ? "9".repeat(128) : "0";
                BigDecimal zero = new BigDecimal(BigInteger.ZERO, zeroScale);
                Object result = compile(schema, operation("n", action, SetHolder.binary(action) ? operand : null, "HALF_EVEN"))
                        .apply(row(schema, zero)).get(0);
                if (!BigDecimal.ZERO.setScale(1000).equals(result)) throw new AssertionError("ZERO_NORMALIZATION_FAILED");
            }
        }
        BigDecimal tiny = new BigDecimal(BigInteger.ONE, 1000);
        Object result = compile(schema, operation("n", "DIVIDE", "3", "DOWN")).apply(row(schema, tiny)).get(0);
        if (!BigDecimal.ZERO.setScale(1000).equals(result)) throw new AssertionError("BOUNDED_DIVISION_FAILED");
        ArrayNode wide = fields(field("n", "DECIMAL", false, 1000, 0));
        if (!new BigDecimal("9".repeat(1000)).equals(compile(wide, operation("n", "MULTIPLY", "1", "UNNECESSARY"))
                .apply(row(wide, new BigDecimal("9".repeat(1000)))).get(0))) throw new AssertionError("PRECISION_BOUNDARY_FAILED");
        System.out.println("NUMBER_BOUNDED_OK");
    }

    private static void assertInvalidConfig(ArrayNode schema, ObjectNode config) {
        assertSafeCompileFailure(() -> compileConfig(schema, config));
    }

    private static void assertSafeCompileFailure(ExecutableThatThrows action) {
        IOException failure = assertThrows(IOException.class, action::run);
        assertEquals("TRANSFORM_INVALID", failure.getMessage());
        assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
    }

    private static TransformChain compile(ArrayNode input, ArrayNode operation) throws IOException {
        return compile(input, operation, BUDGET);
    }

    private static TransformChain compile(ArrayNode input, ArrayNode operation, int budget) throws IOException {
        return compileConfig(input, config(operation), budget);
    }

    private static TransformChain compileConfig(ArrayNode input, ObjectNode config) throws IOException {
        return compileConfig(input, config, BUDGET);
    }

    private static TransformChain compileConfig(ArrayNode input, ObjectNode config, int budget) throws IOException {
        ArrayNode steps = WorkerJson.JSON.createArrayNode().add(step("number", config, input, input));
        return TransformChain.compile(input, steps, budget);
    }

    private static ArrayNode operation(String name, String action, String operand, String rounding) {
        return WorkerJson.JSON.createArrayNode().add(validOperation(name, action, operand, rounding));
    }

    private static ObjectNode validOperation(String name, String action, String operand, String rounding) {
        ObjectNode operation = WorkerJson.JSON.createObjectNode().put("name", name).put("action", action);
        if (operand != null) operation.put("operand", operand);
        if (rounding != null) operation.put("roundingMode", rounding);
        return operation;
    }

    private static ObjectNode config(ArrayNode operations) {
        return WorkerJson.JSON.createObjectNode().set("fields", operations);
    }

    private static ObjectNode step(String id, ArrayNode operations, ArrayNode input, ArrayNode output) {
        return step(id, config(operations), input, output);
    }

    private static ObjectNode step(String id, ObjectNode config, ArrayNode input, ArrayNode output) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", id).put("kind", "NUMBER");
        step.set("config", config.deepCopy()); step.set("inputFields", input.deepCopy()); step.set("outputFields", output.deepCopy());
        return step;
    }

    private static ArrayNode fields(ObjectNode... fields) {
        ArrayNode result = WorkerJson.JSON.createArrayNode();
        Arrays.stream(fields).forEach(result::add);
        return result;
    }

    private static ArrayNode fields(String name, String type, int precision, int scale) {
        return fields(field(name, type, true, precision, scale));
    }

    private static ArrayNode fields(String name, String type, int maxLength) {
        ObjectNode field = WorkerJson.JSON.createObjectNode().put("name", name).put("type", type).put("nullable", true).put("maxLength", maxLength);
        return fields(field);
    }

    private static ObjectNode field(String name, String type, boolean nullable, Integer precision, Integer scale) {
        ObjectNode field = WorkerJson.JSON.createObjectNode().put("name", name).put("type", type).put("nullable", nullable);
        if (type.equals("DECIMAL")) field.put("precision", precision).put("scale", scale);
        return field;
    }

    private static TypedRecord row(ArrayNode fields, Object... values) throws IOException {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields)), Arrays.asList(values));
    }

    private static void assertCompileFailure(ArrayNode input, ObjectNode operation) {
        IOException failure = assertThrows(IOException.class, () -> compileConfig(input, config(
                WorkerJson.JSON.createArrayNode().add(operation))));
        assertEquals("TRANSFORM_INVALID", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static void assertCompileFailure(ArrayNode input, ArrayNode operation) {
        IOException failure = assertThrows(IOException.class, () -> compile(input, operation));
        assertEquals("TRANSFORM_INVALID", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static void assertValueFailure(ExecutableThatThrows action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action::run);
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
    }

    @FunctionalInterface private interface ExecutableThatThrows { void run() throws Exception; }
    private static final class SetHolder {
        private static boolean binary(String action) { return List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE").contains(action); }
    }
}
