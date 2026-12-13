package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Backend freezing/replay tests; numeric row execution belongs to the independent worker suite. */
class EtlFileNumberChainTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";
    private static final String HASH = EtlJdbcCompiler.hash("synthetic-number-chain-binding");
    private static final String TARGET = EtlJdbcCompiler.hash("synthetic-number-chain-target");
    private static final String PRECISE = "9007199254740993.000000000000000001";
    private static final String[] ACTIONS = {"ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "ABS", "NEGATE"};
    private static final String[] ROUNDING = {"UP", "DOWN", "CEILING", "FLOOR", "HALF_UP", "HALF_DOWN", "HALF_EVEN", "UNNECESSARY"};
    private static final String[] TAMPERING = {"stepAction", "definitionAction", "stepOperand", "definitionOperand",
            "operandAsNumber", "bothOperandsAsNumber", "rounding", "missingRounding", "bothDivideZero", "extraRule",
            "stepKind", "stepId", "inputType", "inputNullable", "inputPrecision", "inputScale", "inputOrder",
            "outputNullable", "outputPrecision", "outputScale", "outputLength", "outputFractional", "outputOrder",
            "finalSchema", "mapping", "budget", "sourceFields", "sourceAsset", "sourceSize", "sourceHash",
            "sinkTable", "reference", "referenceHash", "target", "protocol", "definitionProtocol", "extraRoot", "extraPlan"};

    static Stream<Arguments> actionsRoundingAndTypes() {
        List<Arguments> cases = new ArrayList<>();
        for (String action : ACTIONS) {
            for (String rounding : ROUNDING) {
                for (String type : Arrays.asList("INT64", "DECIMAL")) cases.add(Arguments.of(action, rounding, type));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}/{1}/{2}")
    @MethodSource("actionsRoundingAndTypes")
    void freezesAllSixActionsAndEightExplicitRoundingModesWithoutChangingInput(String action, String rounding, String type) {
        String name = "INT64".equals(type) ? "id" : "amount";
        ObjectNode definition = graph(number(name, action, PRECISE, rounding));
        ObjectNode before = definition.deepCopy();
        ObjectNode derived = EtlChainPlanner.compile(definition);
        JsonNode step = derived.at("/steps/0");
        assertEquals("op0", step.path("nodeId").textValue());
        assertEquals("NUMBER", step.path("kind").textValue());
        assertEquals(action, step.at("/config/fields/0/action").textValue());
        assertEquals(rounding, step.at("/config/fields/0/roundingMode").textValue());
        assertEquals(binary(action), step.at("/config/fields/0").has("operand"));
        if (binary(action)) {
            assertTrue(step.at("/config/fields/0/operand").isTextual());
            assertEquals(PRECISE, step.at("/config/fields/0/operand").textValue());
        }
        assertEquals(before.at("/nodes/0/config/fields"), step.get("inputFields"));
        assertEquals(step.get("inputFields"), step.get("outputFields"));
        assertEquals(step.get("outputFields"), derived.get("outputFields"));
        assertEquals(before, definition);
        assertFalse(definition.at("/nodes/2/config").has("batchSize"));
    }

    @Test
    void preservesAllNineOrderedFieldDeclarationsAndIndependentConfigAndSchemaCopies() {
        ObjectNode definition = numberGraph();
        ObjectNode before = definition.deepCopy();
        ObjectNode plan = EtlChainPlanner.compile(definition);
        assertEquals(9, plan.at("/steps/0/inputFields").size());
        assertEquals(before.at("/nodes/0/config/fields"), plan.at("/steps/0/outputFields"));
        object(definition, "/nodes/1/config/fields/0").put("operand", "2");
        object(definition, "/nodes/0/config/fields/1").put("precision", 1).put("scale", 0);
        object(definition, "/nodes/0/config/fields/2").put("maxLength", 1);
        object(definition, "/nodes/0/config/fields/6").put("fractionalSecondPrecision", 0);
        assertEquals(PRECISE, plan.at("/steps/0/config/fields/0/operand").textValue());
        assertEquals(before.at("/nodes/0/config/fields"), plan.at("/steps/0/inputFields"));
        object(plan, "/steps/0/inputFields/1").put("nullable", false).put("scale", 0);
        object(plan, "/steps/0/inputFields/2").put("maxLength", 1);
        object(plan, "/steps/0/inputFields/6").put("fractionalSecondPrecision", 0);
        assertEquals(before.at("/nodes/0/config/fields"), plan.at("/steps/0/outputFields"));
        assertEquals(1000, plan.at("/outputFields/1/precision").intValue());
        assertEquals(18, plan.at("/outputFields/1/scale").intValue());
        assertEquals(9, plan.at("/outputFields/6/fractionalSecondPrecision").intValue());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 256})
    void acceptsTheExactOneTo256UniqueRuleBounds(int count) {
        ObjectNode definition = numberGraph();
        ArrayNode fields = object(definition, "/nodes/0/config").putArray("fields");
        ArrayNode rules = object(definition, "/nodes/1/config").putArray("fields");
        for (int i = 0; i < count; i++) {
            fields.add(field("n" + i, i % 2 == 0 ? "INT64" : "DECIMAL", i % 2 == 1));
            rules.add(rule("n" + i, "ADD", "1", "HALF_EVEN"));
        }
        ObjectNode before = definition.deepCopy();
        ObjectNode plan = EtlChainPlanner.compile(definition);
        assertEquals(count, plan.at("/steps/0/config/fields").size());
        assertEquals(fields, plan.get("outputFields"));
        assertEquals(before, definition);
        if (count == 256) {
            // Keep the 256-column source valid: the 257th rule is rejected by the rule budget itself.
            rules.add(rule("extra_rule", "ADD", "1", "HALF_EVEN"));
            assertEquals("ETL_INVALID_ARRAY", rejectGraph(definition).getCode());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 16})
    void retainsTheExistingOneToSixteenStepBudget(int count) {
        ObjectNode[] steps = new ObjectNode[count];
        for (int i = 0; i < count; i++) steps[i] = number("amount", "ABS", null, "UNNECESSARY");
        assertEquals(count, EtlChainPlanner.compile(graph(steps)).path("steps").size());
        if (count == 16) {
            ObjectNode[] tooMany = Arrays.copyOf(steps, 17);
            tooMany[16] = number("amount", "NEGATE", null, "DOWN");
            rejectGraph(graph(tooMany));
        }
    }

    @Test
    void removingTheOnlyStepDoesNotCreateAnEmptyNumberChain() {
        ObjectNode definition = numberGraph();
        EtlChainPlanner.compile(definition);
        ((ArrayNode) definition.get("nodes")).remove(1);
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "source", "sink", "in");
        rejectGraph(definition);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0", "0.0000", "-0.0000", "1", "-1", "0.1", "-0.01",
            "9007199254740993", "9007199254740993.000000000000000001", "123456789012345678901234567890.00100"})
    void textualOperandsKeepTheirExactLexicalValueIncludingBeyondJsSafePrecision(String operand) throws Exception {
        ObjectNode definition = graph(number("amount", "ADD", operand, "HALF_EVEN"));
        ObjectNode snapshot = snapshot(definition);
        ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        JsonNode roundTrip = persisted.readTree(snapshot.toString());
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(roundTrip));
        assertTrue(roundTrip.at("/plan/steps/0/config/fields/0/operand").isTextual());
        assertEquals(operand, roundTrip.at("/plan/steps/0/config/fields/0/operand").textValue());
        assertEquals(operand, roundTrip.at("/definition/nodes/1/config/fields/0/operand").textValue());
    }

    @Test
    void operandLengthIncludesItsSignAndDecimalPointAndStopsAt128Characters() {
        for (String operand : Arrays.asList(repeat('9', 128), "-" + repeat('9', 127), "0." + repeat('1', 126))) {
            assertEquals(128, operand.length());
            ObjectNode definition = graph(number("amount", "MULTIPLY", operand, "UP"));
            assertEquals(operand, EtlChainPlanner.compile(definition).at("/steps/0/config/fields/0/operand").textValue());
            operation(definition).put("operand", operand + "1");
            assertEquals("ETL_INVALID_TEXT", rejectGraph(definition).getCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "1e2", "1E2", "-1e-2", "+1", "01", "-01", "00", "1.", ".1", "-.1",
            "NaN", "Infinity", "-Infinity", " 1", "1 ", "1\n", "1\r\n", "1\t", "1 0", "1_000", "1,5", "0x10",
            "1/2", "${amount}", "１２", "1\u0000"})
    void rejectsMalformedTextWithoutTrimmingParsingExpressionsOrLeakingDiagnostics(String operand) {
        ObjectNode definition = numberGraph();
        EtlChainPlanner.compile(definition);
        operation(definition).put("operand", operand);
        rejectGraph(definition);
    }

    @ParameterizedTest
    @ValueSource(strings = {"number", "largeInteger", "decimal", "null", "boolean", "array", "object"})
    void rejectsEveryNonStringOperandJsonShape(String shape) {
        ObjectNode definition = numberGraph();
        EtlChainPlanner.compile(definition);
        JsonNode operand;
        switch (shape) {
            case "number": operand = JSON.getNodeFactory().numberNode(1); break;
            case "largeInteger": operand = JSON.getNodeFactory().numberNode(new BigInteger("9007199254740993")); break;
            case "decimal": operand = JSON.getNodeFactory().numberNode(new BigDecimal("0.1")); break;
            case "null": operand = JSON.nullNode(); break;
            case "boolean": operand = JSON.getNodeFactory().booleanNode(true); break;
            case "array": operand = JSON.createArrayNode().add("1"); break;
            case "object": operand = JSON.createObjectNode().put("value", "1"); break;
            default: throw new AssertionError(shape);
        }
        operation(definition).set("operand", operand);
        assertEquals("ETL_INVALID_TEXT", rejectGraph(definition).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADD", "SUBTRACT", "MULTIPLY", "DIVIDE"})
    void allBinaryActionsRequireAnOperand(String action) {
        ObjectNode definition = graph(number("amount", action, "1", "HALF_EVEN"));
        EtlChainPlanner.compile(definition);
        operation(definition).remove("operand");
        assertEquals("ETL_INVALID_TEXT", rejectGraph(definition).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ABS", "NEGATE"})
    void unaryActionsForbidEvenANullOrEmptyOperand(String action) {
        ObjectNode definition = graph(number("amount", action, null, "UNNECESSARY"));
        EtlChainPlanner.compile(definition);
        for (JsonNode operand : Arrays.asList(JSON.nullNode(), JSON.getNodeFactory().textNode(""),
                JSON.getNodeFactory().textNode("0"), JSON.getNodeFactory().numberNode(0))) {
            ObjectNode changed = definition.deepCopy();
            operation(changed).set("operand", operand);
            assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(changed).getCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0", "0.0", "-0.0", "0.000000000000000000", "-0.000000000000000000"})
    void divideRejectsEveryPositiveAndNegativeZeroOperand(String operand) {
        ObjectNode definition = graph(number("amount", "DIVIDE", "1", "HALF_EVEN"));
        EtlChainPlanner.compile(definition);
        operation(definition).put("operand", operand);
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(definition).getCode());
        operation(definition).put("action", "MULTIPLY");
        assertDoesNotThrow(() -> EtlChainPlanner.compile(definition));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingConfig", "nullConfig", "arrayConfig", "missingFields", "nullFields", "objectFields",
            "emptyFields", "nullRule", "arrayRule", "duplicate", "missingName", "nullName", "unknownName", "emptyName",
            "missingAction", "nullAction", "lowerAction", "unknownAction", "missingRounding", "nullRounding", "numberRounding",
            "emptyRounding", "lowerRounding", "unknownRounding", "extraConfig", "expression", "script", "locale", "extraRule"})
    void rejectsMalformedMissingDuplicateAndExtraConfigurationKeys(String change) {
        ObjectNode definition = numberGraph();
        ObjectNode before = definition.deepCopy();
        EtlChainPlanner.compile(definition);
        ObjectNode node = object(definition, "/nodes/1");
        ObjectNode config = object(node, "/config");
        ObjectNode op = operation(definition);
        switch (change) {
            case "missingConfig": node.remove("config"); break;
            case "nullConfig": node.putNull("config"); break;
            case "arrayConfig": node.putArray("config"); break;
            case "missingFields": config.remove("fields"); break;
            case "nullFields": config.putNull("fields"); break;
            case "objectFields": config.putObject("fields"); break;
            case "emptyFields": config.putArray("fields"); break;
            case "nullRule": config.putArray("fields").addNull(); break;
            case "arrayRule": config.putArray("fields").addArray(); break;
            case "duplicate": ((ArrayNode) config.get("fields")).add(op.deepCopy()); break;
            case "missingName": op.remove("name"); break;
            case "nullName": op.putNull("name"); break;
            case "unknownName": op.put("name", "synthetic_private_marker"); break;
            case "emptyName": op.put("name", ""); break;
            case "missingAction": op.remove("action"); break;
            case "nullAction": op.putNull("action"); break;
            case "lowerAction": op.put("action", "add"); break;
            case "unknownAction": op.put("action", "POW"); break;
            case "missingRounding": op.remove("roundingMode"); break;
            case "nullRounding": op.putNull("roundingMode"); break;
            case "numberRounding": op.put("roundingMode", 6); break;
            case "emptyRounding": op.put("roundingMode", ""); break;
            case "lowerRounding": op.put("roundingMode", "half_even"); break;
            case "unknownRounding": op.put("roundingMode", "HALF_ODD"); break;
            case "extraConfig": config.put("expression", "synthetic_private_marker"); break;
            case "expression": op.put("expression", "synthetic_private_marker"); break;
            case "script": op.put("script", "synthetic_private_marker"); break;
            case "locale": op.put("locale", "synthetic_private_marker"); break;
            case "extraRule": op.put("scale", 0); break;
            default: throw new AssertionError(change);
        }
        assertNotEquals(before, definition, "counterexample must actually change its valid baseline");
        ObjectNode invalidBefore = definition.deepCopy();
        rejectGraph(definition);
        assertEquals(invalidBefore, definition, "validation failure must not rewrite the draft");
    }

    @ParameterizedTest
    @ValueSource(strings = {"label", "flag", "bytes", "day", "time", "local", "instant", "absent"})
    void numberOnlyBindsInt64AndDecimalFields(String name) {
        ObjectNode definition = numberGraph();
        EtlChainPlanner.compile(definition);
        operation(definition).put("name", name);
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(definition).getCode());
    }

    @Test
    void mapRenameAndDropAreResolvedAgainstTheNumberStepsActualInput() {
        ObjectNode map = step("MAP", JSON.createObjectNode().set("mappings", JSON.createArrayNode()
                .add(mapping("amount", "renamed")).add(mapping("id", "id")).add(mapping("label", "label"))));
        ObjectNode definition = graph(map, number("renamed", "DIVIDE", "3", "HALF_EVEN"));
        ObjectNode plan = EtlChainPlanner.compile(definition);
        assertEquals("renamed", plan.at("/steps/1/inputFields/0/name").textValue());
        assertEquals(1000, plan.at("/steps/1/inputFields/0/precision").intValue());
        assertEquals(plan.at("/steps/1/inputFields"), plan.at("/steps/1/outputFields"));
        ObjectNode stale = definition.deepCopy();
        object(stale, "/nodes/2/config/fields/0").put("name", "amount");
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(stale).getCode());
        ObjectNode dropped = definition.deepCopy();
        ((ArrayNode) dropped.at("/nodes/1/config/mappings")).remove(0);
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(dropped).getCode());
    }

    @Test
    void castCanEnableNumberOnAStringButCannotEnableItAtAnEarlierOrLaterStringStep() {
        ObjectNode cast = step("TYPE_CAST", JSON.createObjectNode().set("fields", JSON.createArrayNode()
                .add(field("label", "DECIMAL", true))));
        ObjectNode definition = graph(cast, number("label", "ADD", "0.1", "HALF_UP"));
        ObjectNode plan = EtlChainPlanner.compile(definition);
        assertEquals("STRING", plan.at("/steps/0/inputFields/2/type").textValue());
        assertEquals("DECIMAL", plan.at("/steps/1/inputFields/2/type").textValue());
        ObjectNode beforeCast = definition.deepCopy();
        ArrayNode nodes = (ArrayNode) beforeCast.get("nodes");
        ObjectNode first = object(nodes, "/1").deepCopy();
        ObjectNode second = object(nodes, "/2").deepCopy();
        first.put("id", "op1");
        second.put("id", "op0");
        nodes.set(1, second);
        nodes.set(2, first);
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(beforeCast).getCode());
        ObjectNode castToString = definition.deepCopy();
        ((ArrayNode) castToString.at("/nodes/1/config/fields")).set(0, field("amount", "STRING", true));
        object(castToString, "/nodes/2/config/fields/0").put("name", "amount");
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", rejectGraph(castToString).getCode());
    }

    @Test
    void mixesNumberStringAndAllFourBaseOperatorsWithoutReorderingOrInventingMetadata() {
        ObjectNode definition = mixedGraph();
        ObjectNode before = definition.deepCopy();
        ObjectNode plan = EtlChainPlanner.compile(definition);
        assertEquals(6, plan.get("steps").size());
        assertEquals("MAP", plan.at("/steps/0/kind").textValue());
        assertEquals("FILTER", plan.at("/steps/1/kind").textValue());
        assertEquals("NULL_POLICY", plan.at("/steps/2/kind").textValue());
        assertEquals("TYPE_CAST", plan.at("/steps/3/kind").textValue());
        assertEquals("STRING", plan.at("/steps/4/kind").textValue());
        assertEquals("NUMBER", plan.at("/steps/5/kind").textValue());
        assertEquals("normalized", plan.at("/steps/5/inputFields/0/name").textValue());
        assertEquals("amount", plan.at("/steps/5/inputFields/1/name").textValue());
        assertFalse(plan.at("/steps/5/inputFields/1/nullable").booleanValue());
        assertEquals(30, plan.at("/steps/5/outputFields/1/precision").intValue());
        assertEquals(4, plan.at("/steps/5/outputFields/1/scale").intValue());
        assertEquals(plan.at("/steps/5/inputFields"), plan.at("/steps/5/outputFields"));
        assertEquals("file-chain-v3", EtlChainPlanner.capability(EtlGraphContract.validate(definition)));
        assertEquals(before, definition);
    }

    @ParameterizedTest
    @ValueSource(strings = {"JDBC_SOURCE", "HTTP_SOURCE", "FILE_SINK", "HTTP_FILE_SINK", "PROTOCOL_ONE"})
    void permitsLinearEndpointCombinationsAndKeepsProtocolOneClosed(String boundary) {
        ObjectNode definition = graph(identityStep(allFields()));
        if ("PROTOCOL_ONE".equals(boundary)) definition.put("protocolVersion", 1);
        if ("JDBC_SOURCE".equals(boundary)) {
            object(definition, "/nodes/0").put("kind", "JDBC_SOURCE").putObject("config")
                    .put("dataSourceId", 1).put("schema", "public").put("table", "source_table");
        }
        if ("HTTP_SOURCE".equals(boundary) || "HTTP_FILE_SINK".equals(boundary)) {
            ObjectNode config = object(definition, "/nodes/0").put("kind", "HTTP_SOURCE").putObject("config")
                    .put("url", "https://synthetic.example.invalid/records").put("format", "CSV").put("maxBytes", 1024);
            config.set("fields", allFields());
        }
        if (boundary.endsWith("FILE_SINK")) {
            object(definition, "/nodes/2").put("kind", "FILE_SINK").putObject("config").put("format", "CSV");
        }
        assertDoesNotThrow(() -> EtlGraphContract.validate(definition));
        ObjectNode before = definition.deepCopy();
        ObjectNode changedStep = number("amount", "ADD", "1", "DOWN").put("id", "op0");
        ((ArrayNode) definition.get("nodes")).set(1, changedStep);
        assertNotEquals(before, definition);
        if ("PROTOCOL_ONE".equals(boundary)) {
            assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlGraphContract.validate(definition)).getCode());
        } else {
            assertDoesNotThrow(() -> EtlGraphContract.validate(definition));
        }
    }

    @Test
    void aValidTwoSourceFileDagCannotGainNumberByReplacingItsValidMap() {
        ObjectNode dag = fileDag();
        assertDoesNotThrow(() -> EtlGraphContract.validate(dag));
        assertEquals(2, EtlDagPlanner.compile(dag).get("steps").size());
        ObjectNode before = dag.deepCopy();
        ((ArrayNode) dag.get("nodes")).set(3, number("amount", "ADD", "1", "DOWN").put("id", "op0"));
        assertNotEquals(before, dag);
        assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(dag)).getCode());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(dag));
    }

    @Test
    void capabilitySelectionRequiresAnActualNumberAndPreservesLegacyV1AndStringOnlyV2() throws Exception {
        ObjectNode base = graph(identityStep(allFields()));
        ObjectNode string = graph(step("STRING", JSON.createObjectNode().set("fields", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("name", "label").put("action", "TRIM")))));
        ObjectNode numeric = numberGraph();
        ObjectNode mixed = mixedGraph();
        for (ObjectNode definition : Arrays.asList(base, string, numeric, mixed)) {
            String expected = definition == base ? "file-chain-v1" : definition == string ? "file-chain-v2" : "file-chain-v3";
            assertEquals(expected, EtlChainPlanner.capability(EtlGraphContract.validate(definition)));
            ObjectNode frozen = snapshot(definition);
            assertEquals(expected, frozen.get("capabilityVersion").textValue());
            assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(frozen));
            ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
            assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(persisted.readTree(frozen.toString())));
            if (definition == base || definition == string) {
                ObjectNode upgraded = frozen.deepCopy().put("capabilityVersion", "file-chain-v3");
                assertNotEquals(frozen, upgraded);
                assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(upgraded));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file-chain-v1", "file-chain-v2", "jdbc-chain-v1", "http-chain-v1", "file-output-v1",
            "file-output-v2", "http-file-output-v1", "http-file-output-v2", "file-dag-v1", "file-dag-v2", "FILE-CHAIN-V3"})
    void aNumberSnapshotCannotBeRelabeledAsAnyOtherCapability(String capability) {
        ObjectNode frozen = snapshot(numberGraph());
        EtlChainPlanner.validateSnapshot(frozen);
        ObjectNode before = frozen.deepCopy();
        frozen.put("capabilityVersion", capability);
        assertNotEquals(before, frozen, "a same-value relabel is not a counterexample");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(frozen));
        if (EtlFileOutputContract.supports(capability)) {
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(frozen));
        }
        if (EtlDagPlanner.supports(capability)) {
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(frozen));
        }
    }

    static Stream<String> snapshotChanges() {
        return Arrays.stream(TAMPERING);
    }

    @ParameterizedTest(name = "recompile rejects {0}")
    @MethodSource("snapshotChanges")
    void recomputingTheHashCannotAuthorizeChangedStepsSchemasBindingsOrIllegalRules(String change) {
        ObjectNode frozen = snapshot(numberGraph());
        EtlChainPlanner.validateSnapshot(frozen);
        String before = snapshotHash(frozen);
        tamper(frozen, change);
        assertNotEquals(before, snapshotHash(frozen), "counterexample must actually alter canonical bytes");
        ObjectNode invalidBefore = frozen.deepCopy();
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.validateSnapshot(frozen));
        assertSafe(failure);
        assertEquals(invalidBefore, frozen);
    }

    @Test
    void actualCompilerSelectsV3WithMockedFileAndJdbcMetadataAndFreezesTextExactly() throws Exception {
        CompilerFixture fixture = new CompilerFixture();
        ObjectNode definition = fixture.definition();
        ObjectNode before = definition.deepCopy();
        ObjectNode frozen = fixture.compiler.compile(definition);
        assertEquals("file-chain-v3", frozen.get("capabilityVersion").textValue());
        assertEquals(2, frozen.get("protocolVersion").intValue());
        assertEquals(PRECISE, frozen.at("/plan/steps/0/config/fields/0/operand").textValue());
        assertEquals(frozen.at("/plan/steps/0/inputFields"), frozen.at("/plan/steps/0/outputFields"));
        assertEquals(2L, frozen.at("/connections/0/id").longValue());
        assertEquals(1, frozen.get("connections").size());
        assertEquals(before, definition);
        EtlChainPlanner.validateSnapshot(frozen);
        verify(fixture.factory).getConnection(fixture.sink);
        verify(fixture.files).inspect(ASSET);
        assertFalse(frozen.toString().contains("password"));
        assertFalse(frozen.toString().contains("synthetic-test-user"));
        assertFalse(frozen.toString().contains("synthetic-test-encrypted-reference"));
    }

    @Test
    void runBootstrapAcceptsV3BeforeAnyProcessLaunchAndKeepsProtocolOneEnvelope() throws Exception {
        try (RunFixture fixture = new RunFixture()) {
            ObjectNode frozen = fixture.snapshot();
            ObjectNode before = frozen.deepCopy();
            ObjectNode start = fixture.start(frozen);
            assertEquals("START", start.get("type").textValue());
            assertEquals(1, start.get("protocolVersion").intValue());
            assertEquals(2, start.at("/snapshot/protocolVersion").intValue());
            assertEquals("file-chain-v3", start.at("/snapshot/capabilityVersion").textValue());
            assertEquals(PRECISE, start.at("/snapshot/plan/steps/0/config/fields/0/operand").textValue());
            assertEquals(1, start.get("connections").size());
            assertEquals(ASSET, start.at("/file/assetId").textValue());
            assertFalse(start.has("files"));
            assertFalse(start.has("http"));
            assertFalse(start.has("output"));
            assertEquals(before, frozen);
            object(start, "/snapshot/plan/steps/0/config/fields/0").put("operand", "2");
            assertEquals(PRECISE, frozen.at("/plan/steps/0/config/fields/0/operand").textValue());
            verify(fixture.files).bootstrap(ASSET, 20L, HASH, HASH);
            verify(fixture.mapper).selectById(2L);
            verify(fixture.cipher).decrypt("synthetic-test-encrypted-reference");
        }
    }

    @ParameterizedTest(name = "START rejects rebound {0}")
    @MethodSource("snapshotChanges")
    void runBootstrapRejectsRehashedTamperingBeforeFileOrCredentialAccess(String change) throws Exception {
        try (RunFixture fixture = new RunFixture()) {
            ObjectNode frozen = fixture.snapshot();
            EtlChainPlanner.validateSnapshot(frozen);
            String before = snapshotHash(frozen);
            tamper(frozen, change);
            assertNotEquals(before, snapshotHash(frozen));
            EtlFlowException failure = assertThrows(EtlFlowException.class, () -> fixture.start(frozen));
            assertEquals("ETL_SNAPSHOT_CORRUPT", failure.getCode());
            assertEquals(503, failure.getStatus());
            assertNull(failure.getCause());
            verifyNoInteractions(fixture.files, fixture.mapper, fixture.cipher);
        }
    }

    @Test
    void h2PublicationPreservesTextAndUnknownCommitRetainsEveryStepAndTheReservation() {
        try (StoreFixture fixture = new StoreFixture(mixedGraph())) {
            JsonNode persisted = (JsonNode) fixture.store.getVersion(fixture.flow, fixture.version).get("snapshot");
            EtlChainPlanner.validateSnapshot(persisted);
            assertEquals("file-chain-v3", persisted.get("capabilityVersion").textValue());
            assertEquals(PRECISE, persisted.at("/plan/steps/5/config/fields/0/operand").textValue());
            assertEquals(PRECISE, persisted.at("/definition/nodes/6/config/fields/0/operand").textValue());
            assertEquals(snapshotHash(fixture.frozen), fixture.jdbc.queryForObject(
                    "SELECT snapshot_hash FROM t_etl_flow_version WHERE id=?", String.class, fixture.version));
            Map<String, Object> run = fixture.running();
            String id = (String) run.get("id");
            assertEquals(2L, ((Number) run.get("protocolVersion")).longValue());
            assertEquals(8, ((List<?>) run.get("steps")).size());
            assertEquals("RUNNING", fixture.store.checkExecutionLease(id, 2, (String) run.get("snapshotHash")).get("status"));
            fixture.store.transitionRun(id, 2, "RUNNING", "COMMITTING", NONE);
            fixture.store.transitionRun(id, 2, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
            assertTrue(fixture.store.isTargetLocked(TARGET));
            assertEquals(8, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? "
                    + "AND status='COMMIT_OUTCOME_UNKNOWN' AND execution_generation=2", Integer.class, id));
            assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class,
                    () -> fixture.store.createRun(7, fixture.flow, fixture.version, "second", () -> { })).getCode());
            assertEquals("ETL_ILLEGAL_TRANSITION", assertThrows(EtlFlowException.class,
                    () -> fixture.store.transitionRun(id, 2, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", NONE)).getCode());
            assertEquals("COMMIT_OUTCOME_UNKNOWN", fixture.store.getRun(id).get("status"));
            assertTrue(fixture.store.isTargetLocked(TARGET));
            fixture.store.transitionRun(id, 2, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", COMMIT_CONFIRMED);
            assertFalse(fixture.store.hasTargetLocks());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file-chain-v1", "file-chain-v2", "stepOperand", "bothOperandsAsNumber", "bothDivideZero",
            "missingRounding", "inputScale", "outputPrecision", "mapping", "reference", "target"})
    void h2HashReboundTamperingCannotObtainALeaseOrReleaseTheReservation(String change) {
        try (StoreFixture fixture = new StoreFixture(numberGraph())) {
            Map<String, Object> run = fixture.running();
            String id = (String) run.get("id");
            ObjectNode changed = fixture.frozen.deepCopy();
            EtlChainPlanner.validateSnapshot(changed);
            if (change.startsWith("file-chain-")) changed.put("capabilityVersion", change);
            else tamper(changed, change);
            String reboundHash = snapshotHash(changed);
            assertNotEquals(run.get("snapshotHash"), reboundHash);
            String encoded = EtlGraphContract.canonical(changed).toString();
            assertEquals(1, fixture.jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=?,snapshot_hash=? WHERE id=?",
                    encoded, reboundHash, fixture.version));
            assertEquals(1, fixture.jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", reboundHash, id));
            EtlFlowException lease = assertThrows(EtlFlowException.class,
                    () -> fixture.store.checkExecutionLease(id, 2, reboundHash));
            assertEquals("ETL_SNAPSHOT_CORRUPT", lease.getCode());
            assertEquals(503, lease.getStatus());
            assertNull(lease.getCause());
            assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                    () -> fixture.store.transitionRun(id, 2, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED)).getCode());
            assertEquals("RUNNING", fixture.store.getRun(id).get("status"));
            assertTrue(fixture.store.isTargetLocked(TARGET));
            assertEquals(3, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? "
                    + "AND status='RUNNING' AND execution_generation=2", Integer.class, id));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=? "
                    + "AND execution_generation=2", Integer.class, id));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"t_etl_flow_version", "t_etl_run"})
    void h2PersistedProtocolMismatchCannotAuthorizeV3OrReleaseItsReservation(String table) {
        try (StoreFixture fixture = new StoreFixture(numberGraph())) {
            Map<String, Object> run = fixture.running();
            String id = (String) run.get("id");
            assertEquals(1, fixture.jdbc.update("UPDATE " + table + " SET protocol_version=1 WHERE id=?",
                    "t_etl_run".equals(table) ? id : fixture.version));
            assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                    () -> fixture.store.checkExecutionLease(id, 2, (String) run.get("snapshotHash"))).getCode());
            assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                    () -> fixture.store.transitionRun(id, 2, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED)).getCode());
            assertTrue(fixture.store.isTargetLocked(TARGET));
            assertEquals("RUNNING", fixture.store.getRun(id).get("status"));
        }
    }

    private static EtlGraphContract.ContractException rejectGraph(ObjectNode definition) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(definition));
        assertSafe(failure);
        return failure;
    }

    private static void assertSafe(EtlGraphContract.ContractException failure) {
        assertTrue(failure.getCode().matches("ETL_[A-Z0-9_]+"));
        assertEquals(failure.getCode(), failure.getMessage());
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains("synthetic_private_marker"));
        assertFalse(failure.getMessage().contains(PRECISE));
    }

    private static ObjectNode numberGraph() {
        return graph(number("amount", "ADD", PRECISE, "HALF_EVEN"));
    }

    private static ObjectNode graph(ObjectNode... steps) {
        ObjectNode definition = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        source(nodes, "source");
        ArrayNode edges = definition.putArray("edges");
        String previous = "source";
        for (int i = 0; i < steps.length; i++) {
            String id = "op" + i;
            nodes.add(steps[i].deepCopy().put("id", id));
            edge(edges, previous, id, "in");
            previous = id;
        }
        sink(nodes);
        edge(edges, previous, "sink", "in");
        return definition;
    }

    private static void source(ArrayNode nodes, String id) {
        ObjectNode config = nodes.addObject().put("id", id).put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "CSV");
        config.set("fields", allFields());
    }

    private static void sink(ArrayNode nodes) {
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "result");
    }

    private static ObjectNode step(String kind, ObjectNode config) {
        return JSON.createObjectNode().put("kind", kind).set("config", config);
    }

    private static ObjectNode number(String name, String action, String operand, String rounding) {
        return step("NUMBER", JSON.createObjectNode().set("fields", JSON.createArrayNode().add(rule(name, action, operand, rounding))));
    }

    private static ObjectNode rule(String name, String action, String operand, String rounding) {
        ObjectNode rule = JSON.createObjectNode().put("name", name).put("action", action).put("roundingMode", rounding);
        if (binary(action)) rule.put("operand", operand);
        return rule;
    }

    private static boolean binary(String action) {
        return Arrays.asList("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE").contains(action);
    }

    private static ArrayNode allFields() {
        return JSON.createArrayNode().add(field("id", "INT64", false)).add(field("amount", "DECIMAL", true))
                .add(field("label", "STRING", true)).add(field("flag", "BOOLEAN", false)).add(field("bytes", "BINARY", true))
                .add(field("day", "DATE", true)).add(field("time", "TIME", true)).add(field("local", "LOCAL_DATETIME", true))
                .add(field("instant", "INSTANT", true));
    }

    private static ObjectNode field(String name, String type, boolean nullable) {
        ObjectNode field = JSON.createObjectNode().put("name", name).put("type", type).put("nullable", nullable);
        if ("DECIMAL".equals(type)) field.put("precision", 1000).put("scale", 18);
        if ("STRING".equals(type) || "BINARY".equals(type)) field.put("maxLength", 1048576);
        if ("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)) field.put("fractionalSecondPrecision", 9);
        return field;
    }

    private static ObjectNode mapping(String from, String to) {
        return JSON.createObjectNode().put("source", from).put("target", to);
    }

    private static ObjectNode identityStep(ArrayNode fields) {
        return step("MAP", JSON.createObjectNode().set("mappings", EtlChainPlanner.identityMappings(fields)));
    }

    private static ObjectNode mixedGraph() {
        ObjectNode map = step("MAP", JSON.createObjectNode().set("mappings", JSON.createArrayNode()
                .add(mapping("label", "normalized")).add(mapping("amount", "amount")).add(mapping("id", "id"))));
        ObjectNode filter = step("FILTER", JSON.createObjectNode().set("predicate", JSON.createObjectNode()
                .put("op", "GE").put("field", "id").put("value", 1)));
        ObjectNode nulls = step("NULL_POLICY", JSON.createObjectNode().set("fields", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("name", "amount").put("action", "FAIL"))));
        ObjectNode cast = step("TYPE_CAST", JSON.createObjectNode().set("fields", JSON.createArrayNode()
                .add(field("amount", "DECIMAL", false).put("precision", 30).put("scale", 4))));
        ObjectNode string = step("STRING", JSON.createObjectNode().set("fields", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("name", "normalized").put("action", "TRIM"))));
        return graph(map, filter, nulls, cast, string, number("amount", "ADD", PRECISE, "HALF_EVEN"));
    }

    private static ObjectNode fileDag() {
        ObjectNode dag = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = dag.putArray("nodes");
        source(nodes, "source");
        source(nodes, "source2");
        nodes.addObject().put("id", "union").put("kind", "UNION_ALL").putObject("config");
        nodes.add(identityStep(allFields()).put("id", "op0"));
        sink(nodes);
        ArrayNode edges = dag.putArray("edges");
        edge(edges, "source", "union", "in0");
        edge(edges, "source2", "union", "in1");
        edge(edges, "union", "op0", "in");
        edge(edges, "op0", "sink", "in");
        return dag;
    }

    private static void edge(ArrayNode edges, String source, String target, String port) {
        edges.addObject().put("id", source + "_" + target).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", port);
    }

    private static ObjectNode snapshot(ObjectNode definition) {
        ObjectNode graph = EtlChainContract.validate(definition);
        ObjectNode derived = EtlChainPlanner.compile(graph);
        ObjectNode frozen = JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlChainPlanner.capability(graph));
        frozen.set("definition", definition.deepCopy());
        ObjectNode plan = frozen.putObject("plan");
        ObjectNode source = plan.putObject("source").put("nodeId", "source").put("assetId", ASSET)
                .put("sizeBytes", 20).put("sha256", HASH).put("storageIdentity", HASH).put("format", "CSV");
        source.set("fields", definition.at("/nodes/0/config/fields").deepCopy());
        plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2).put("configurationHash", HASH)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", "result").put("tableIdentity", TARGET);
        plan.set("steps", derived.get("steps").deepCopy());
        plan.set("outputFields", derived.get("outputFields").deepCopy());
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        for (JsonNode node : graph.get("nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").textValue())) plan.set("budgets", node.get("config").deepCopy());
        }
        frozen.putArray("connections").addObject().put("id", 2).put("configurationHash", HASH).put("credentialRef", "datasource:2");
        frozen.putArray("targetKeys").add(TARGET);
        EtlChainPlanner.validateSnapshot(frozen);
        return frozen;
    }

    private static String snapshotHash(JsonNode frozen) {
        return EtlJdbcCompiler.hash(EtlGraphContract.canonical(frozen).toString());
    }

    private static ObjectNode operation(JsonNode definition) {
        return object(definition, "/nodes/1/config/fields/0");
    }

    private static ObjectNode object(JsonNode root, String pointer) {
        return (ObjectNode) root.at(pointer);
    }

    private static String repeat(char c, int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void tamper(ObjectNode frozen, String change) {
        ObjectNode step = object(frozen, "/plan/steps/0");
        ObjectNode op = object(step, "/config/fields/0");
        ObjectNode definitionOp = object(frozen, "/definition/nodes/1/config/fields/0");
        switch (change) {
            case "stepAction": op.put("action", "SUBTRACT"); break;
            case "definitionAction": definitionOp.put("action", "MULTIPLY"); break;
            case "stepOperand": op.put("operand", "2"); break;
            case "definitionOperand": definitionOp.put("operand", "2"); break;
            case "operandAsNumber": op.put("operand", new BigInteger("9007199254740993")); break;
            case "bothOperandsAsNumber":
                op.put("operand", new BigInteger("9007199254740993"));
                definitionOp.put("operand", new BigInteger("9007199254740993"));
                break;
            case "rounding": op.put("roundingMode", "DOWN"); break;
            case "missingRounding": op.remove("roundingMode"); definitionOp.remove("roundingMode"); break;
            case "bothDivideZero":
                op.put("action", "DIVIDE").put("operand", "-0.000");
                definitionOp.put("action", "DIVIDE").put("operand", "-0.000");
                break;
            case "extraRule": op.put("locale", "synthetic_private_marker"); definitionOp.put("locale", "synthetic_private_marker"); break;
            case "stepKind": step.put("kind", "STRING"); break;
            case "stepId": step.put("nodeId", "other"); break;
            case "inputType": object(step, "/inputFields/1").put("type", "STRING"); break;
            case "inputNullable": object(step, "/inputFields/1").put("nullable", false); break;
            case "inputPrecision": object(step, "/inputFields/1").put("precision", 999); break;
            case "inputScale": object(step, "/inputFields/1").put("scale", 17); break;
            case "inputOrder": ((ArrayNode) step.get("inputFields")).add(((ArrayNode) step.get("inputFields")).remove(0)); break;
            case "outputNullable": object(step, "/outputFields/1").put("nullable", false); break;
            case "outputPrecision": object(step, "/outputFields/1").put("precision", 999); break;
            case "outputScale": object(step, "/outputFields/1").put("scale", 17); break;
            case "outputLength": object(step, "/outputFields/2").put("maxLength", 1); break;
            case "outputFractional": object(step, "/outputFields/6").put("fractionalSecondPrecision", 0); break;
            case "outputOrder": ((ArrayNode) step.get("outputFields")).add(((ArrayNode) step.get("outputFields")).remove(0)); break;
            case "finalSchema": object(frozen, "/plan/outputFields/1").put("scale", 17); break;
            case "mapping": object(frozen, "/plan/mappings/1").put("target", "other"); break;
            case "budget": object(frozen, "/plan/budgets").put("maxRows", 1); break;
            case "sourceFields": object(frozen, "/plan/source/fields/1").put("scale", 17); break;
            case "sourceAsset": object(frozen, "/plan/source").put("assetId", "80000000-0000-8000-8000-000000000002"); break;
            case "sourceSize": object(frozen, "/plan/source").put("sizeBytes", 0); break;
            case "sourceHash": object(frozen, "/plan/source").put("sha256", "bad"); break;
            case "sinkTable": object(frozen, "/plan/sink").put("table", "other"); break;
            case "reference": object(frozen, "/connections/0").put("credentialRef", "datasource:3"); break;
            case "referenceHash": object(frozen, "/connections/0").put("configurationHash", EtlJdbcCompiler.hash("different binding")); break;
            case "target": ((ArrayNode) frozen.get("targetKeys")).set(0, JSON.getNodeFactory().textNode(HASH)); break;
            case "protocol": frozen.put("protocolVersion", 1); break;
            case "definitionProtocol": object(frozen, "/definition").put("protocolVersion", 1); break;
            case "extraRoot": frozen.put("other", true); break;
            case "extraPlan": object(frozen, "/plan").put("other", true); break;
            default: throw new AssertionError(change);
        }
    }

    private static final class StoreFixture implements AutoCloseable {
        final JdbcTemplate jdbc;
        final EtlFlowStore store;
        final ObjectNode frozen;
        final String flow;
        final String version;

        StoreFixture(ObjectNode definition) {
            JdbcDataSource dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:etl-number-chain-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
            jdbc = new JdbcTemplate(dataSource);
            store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), JSON);
            frozen = snapshot(definition);
            flow = (String) store.create(7, "create", "number chain", "", definition).get("id");
            version = (String) store.publish(7, flow, 1, "publish", ignored -> frozen.deepCopy()).get("id");
        }

        Map<String, Object> running() {
            Map<String, Object> run = store.createRun(7, flow, version, "run", () -> { });
            String id = (String) run.get("id");
            store.transitionRun(id, 1, "QUEUED", "STARTING", NONE);
            store.transitionRun(id, 2, "STARTING", "RUNNING", NONE);
            return store.getRun(id);
        }

        @Override
        public void close() {
            // JdbcTemplate inspects warnings after execution; SHUTDOWN has already closed that connection.
            try (Connection connection = jdbc.getDataSource().getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            } catch (java.sql.SQLException failure) {
                throw new AssertionError("Synthetic H2 fixture could not close", failure);
            }
        }
    }

    /** No external JDBC connection: all metadata and asset inspection are Mockito results. */
    private static final class CompilerFixture {
        final DataSourceMapper mapper = mock(DataSourceMapper.class);
        final JdbcConnectionFactory factory = mock(JdbcConnectionFactory.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final DataSource sink = dataSource();
        final EtlJdbcCompiler compiler = new EtlJdbcCompiler(mapper, factory, gate, files, new EtlHttpPolicy(""));

        CompilerFixture() throws Exception {
            when(mapper.selectById(2L)).thenReturn(sink);
            when(files.inspect(ASSET)).thenReturn(asset());
            Connection connection = mock(Connection.class);
            DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(factory.getConnection(sink)).thenReturn(connection);
            when(connection.getMetaData()).thenReturn(metadata);
            when(connection.getCatalog()).thenReturn("warehouse");
            when(connection.getSchema()).thenReturn("public");
            when(metadata.supportsTransactions()).thenReturn(true);
            when(metadata.getDatabaseMajorVersion()).thenReturn(16);
            when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(metadata.getDriverName()).thenReturn("PostgreSQL JDBC Driver");
            when(metadata.getDriverVersion()).thenReturn("synthetic-test-driver");
            when(metadata.getSearchStringEscape()).thenReturn("\\");
            when(metadata.getTables(anyString(), anyString(), anyString(), any(String[].class))).thenAnswer(call ->
                    rows(Collections.singletonList(values("TABLE_CAT", "warehouse", "TABLE_SCHEM", "public", "TABLE_NAME", "result"))));
            when(metadata.getColumns(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> rows(Arrays.asList(
                    column("id", Types.BIGINT, "int8", 19, 0, false), column("amount", Types.NUMERIC, "numeric", 40, 18, true))));
            when(metadata.getPrimaryKeys(anyString(), anyString(), anyString())).thenAnswer(call ->
                    rows(Collections.singletonList(values("KEY_SEQ", 1, "COLUMN_NAME", "id"))));
            Statement statement = mock(Statement.class);
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenAnswer(call -> rows(Collections.singletonList(values("1", "7311122334"))));
            PreparedStatement prepared = mock(PreparedStatement.class);
            when(connection.prepareStatement(anyString())).thenReturn(prepared);
            when(prepared.executeQuery()).thenAnswer(call -> rows(Collections.emptyList()));
        }

        ObjectNode definition() {
            ObjectNode definition = numberGraph();
            ArrayNode fields = object(definition, "/nodes/0/config").putArray("fields");
            fields.add(field("id", "INT64", false));
            fields.add(field("amount", "DECIMAL", true).put("precision", 40));
            return definition;
        }
    }

    /** Calls the real pre-START validator only; never launches an executor, worker, or service. */
    private static final class RunFixture implements AutoCloseable {
        final EtlFileStore files = mock(EtlFileStore.class);
        final DataSourceMapper mapper = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final DataSource sink = dataSource();
        final EtlRunService service = new EtlRunService(mock(EtlFlowStore.class), files, new EtlHttpPolicy(""),
                mock(EtlAdmissionGuard.class), mapper, cipher, mock(RuntimeExecutionGate.class), JSON, "", "");

        RunFixture() {
            Map<String, Object> bootstrap = new LinkedHashMap<>(asset());
            bootstrap.put("root", "D:/synthetic-number-fixture-only");
            when(files.bootstrap(ASSET, 20L, HASH, HASH)).thenReturn(bootstrap);
            when(mapper.selectById(2L)).thenReturn(sink);
            when(cipher.decrypt("synthetic-test-encrypted-reference")).thenReturn("");
            clearInvocations(files, mapper, cipher);
        }

        ObjectNode snapshot() {
            ObjectNode frozen = EtlFileNumberChainTest.snapshot(numberGraph());
            String hash = EtlJdbcCompiler.configurationHash(sink);
            object(frozen, "/plan/sink").put("configurationHash", hash);
            object(frozen, "/connections/0").put("configurationHash", hash);
            EtlChainPlanner.validateSnapshot(frozen);
            return frozen;
        }

        ObjectNode start(ObjectNode frozen) throws Exception {
            Map<String, Object> run = values("id", "10000000-0000-4000-8000-000000000001", "executionGeneration", 2L,
                    "snapshotHash", snapshotHash(frozen));
            Method method = EtlRunService.class.getDeclaredMethod("start", Map.class, JsonNode.class, String.class);
            method.setAccessible(true);
            try {
                return (ObjectNode) method.invoke(service, run, frozen, repeat('c', 64));
            } catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof RuntimeException) throw (RuntimeException) failure.getCause();
                if (failure.getCause() instanceof Error) throw (Error) failure.getCause();
                throw failure;
            }
        }

        @Override
        public void close() {
            service.close();
        }
    }

    private static DataSource dataSource() {
        DataSource sink = new DataSource();
        sink.setId(2L);
        sink.setDbType("POSTGRESQL");
        sink.setHost("synthetic-db.example.invalid");
        sink.setPort(5432);
        sink.setDbName("warehouse");
        sink.setUsername("synthetic-test-user");
        sink.setPassword("synthetic-test-encrypted-reference");
        sink.setCharset("UTF-8");
        sink.setDeleted(0);
        return sink;
    }

    private static Map<String, Object> asset() {
        return values("assetId", ASSET, "sizeBytes", 20L, "sha256", HASH, "storageIdentity", HASH);
    }

    private static Map<String, Object> column(String name, int type, String typeName, int precision, int scale, boolean nullable) {
        return values("TABLE_NAME", "result", "COLUMN_NAME", name, "DATA_TYPE", type, "TYPE_NAME", typeName,
                "COLUMN_SIZE", precision, "DECIMAL_DIGITS", scale,
                "NULLABLE", nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                "IS_AUTOINCREMENT", "NO", "IS_GENERATEDCOLUMN", "NO");
    }

    private static Map<String, Object> values(Object... entries) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) values.put((String) entries[i], entries[i + 1]);
        return values;
    }

    private static ResultSet rows(List<Map<String, Object>> values) throws Exception {
        ResultSet rows = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(rows.next()).thenAnswer(call -> index.incrementAndGet() < values.size());
        when(rows.getString(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? null : value.toString();
        });
        when(rows.getString(anyInt())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(String.valueOf((Integer) call.getArgument(0)));
            return value == null ? null : value.toString();
        });
        when(rows.getInt(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? 0 : ((Number) value).intValue();
        });
        return rows;
    }
}
