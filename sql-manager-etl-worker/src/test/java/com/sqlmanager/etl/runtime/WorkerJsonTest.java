package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class WorkerJsonTest {
    private static ObjectNode parse(String text) throws IOException { return WorkerJson.parse(text.getBytes(StandardCharsets.UTF_8)); }

    @Test void acceptsStrictUtf8NdjsonAndCrLf() throws Exception {
        ObjectNode frame = WorkerJson.readFrame(new ByteArrayInputStream("{\"text\":\"中文\"}\r\n".getBytes(StandardCharsets.UTF_8)), 100);
        assertEquals("中文", frame.get("text").textValue());
    }

    @Test void refusesDuplicateKeysIncludingNestedKeys() {
        assertThrows(IOException.class, () -> parse("{\"a\":1,\"a\":2}"));
        assertThrows(IOException.class, () -> parse("{\"nested\":{\"a\":1,\"a\":2}}"));
        assertThrows(IOException.class, () -> parse("{\"a\":1,\"\\u0061\":2}"));
    }

    @Test void refusesTrailingRootsScalarsArraysAndEmptyFrames() {
        for (String input : new String[]{"{} {}", "{} null", "[]", "null", "true", "", "   "}) {
            assertThrows(IOException.class, () -> parse(input));
        }
    }

    @Test void refusesCommentsTrailingCommasAndUnquotedFields() {
        for (String input : new String[]{"{/*comment*/}", "{\"a\":1,}", "{'a':1}", "{a:1}"}) {
            assertThrows(IOException.class, () -> parse(input));
        }
    }

    @Test void lineLimitIsInBytesAndRequiresLf() throws Exception {
        byte[] frame = "{\"a\":\"中\"}\n".getBytes(StandardCharsets.UTF_8);
        assertNotNull(WorkerJson.readFrame(new ByteArrayInputStream(frame), frame.length - 1));
        assertThrows(IOException.class, () -> WorkerJson.readFrame(new ByteArrayInputStream(frame), frame.length - 2));
        assertThrows(IOException.class, () -> WorkerJson.readFrame(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)), 20));
        assertThrows(IOException.class, () -> WorkerJson.readFrame(new ByteArrayInputStream(new byte[0]), 20));
    }

    @Test void productionStartAndAckLimitsAreDistinct() throws Exception {
        String padded = "{\"pad\":\"" + "x".repeat(WorkerJson.FRAME_BYTES) + "\"}\n";
        byte[] bytes = padded.getBytes(StandardCharsets.UTF_8);
        assertNotNull(WorkerJson.readFrame(new ByteArrayInputStream(bytes), WorkerJson.START_BYTES));
        assertThrows(IOException.class, () -> WorkerJson.readFrame(new ByteArrayInputStream(bytes), WorkerJson.FRAME_BYTES));
        byte[] tooLarge = ("{\"pad\":\"" + "x".repeat(WorkerJson.START_BYTES) + "\"}\n").getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> WorkerJson.readFrame(new ByteArrayInputStream(tooLarge), WorkerJson.START_BYTES));
    }

    @Test void malformedUtf8AndUnpairedEscapedSurrogatesAreRejected() throws Exception {
        byte[] invalid = new byte[]{'{', '"', 'a', '"', ':', '"', (byte) 0xc3, (byte) 0x28, '"', '}'};
        assertThrows(IOException.class, () -> WorkerJson.parse(invalid));
        assertThrows(IOException.class, () -> parse("{\"a\":\"\\ud800\"}"));
        assertThrows(IOException.class, () -> parse("{\"a\":\"\\udc00\"}"));
        assertEquals("𝄞", parse("{\"a\":\"\\ud834\\udd1e\"}").get("a").textValue());
    }

    @Test void depthThirtyTwoIsAcceptedButThirtyThreeIsNot() throws Exception {
        assertNotNull(parse("{\"a\":" + "[".repeat(31) + "0" + "]".repeat(31) + "}"));
        assertThrows(IOException.class, () -> parse("{\"a\":" + "[".repeat(32) + "0" + "]".repeat(32) + "}"));
    }

    @Test void numericLexemesAreLimitedBeforeTreeMaterialization() throws Exception {
        assertNotNull(parse("{\"n\":" + "1".repeat(128) + "}"));
        assertThrows(IOException.class, () -> parse("{\"n\":" + "1".repeat(129) + "}"));
        assertThrows(IOException.class, () -> parse("{\"n\":0." + "1".repeat(127) + "}"));
    }

    @Test void exactDecimalScaleAndPrecisionSurviveCanonicalHash() throws Exception {
        String decimal = "123456789012345678901234567890.12340000000000000000";
        ObjectNode tree = parse("{\"z\":[{\"b\":1.2300,\"a\":" + decimal + "}],\"a\":0.0000}");
        assertTrue(tree.get("a").isBigDecimal());
        assertEquals(new BigDecimal("0.0000"), tree.get("a").decimalValue());
        String expected = "{\"a\":0.0000,\"z\":[{\"a\":" + decimal + ",\"b\":1.2300}]}";
        assertEquals(expected, WorkerJson.canonical(tree).toString());
        assertEquals(WorkerJson.hash(expected), WorkerJson.snapshotHash(tree));
        assertNotEquals(WorkerJson.snapshotHash(parse("{\"a\":1.23}")), WorkerJson.snapshotHash(parse("{\"a\":1.2300}")));
    }

    @Test void keyOrderDoesNotChangeHashButArrayOrderDoes() throws Exception {
        assertEquals(WorkerJson.snapshotHash(parse("{\"z\":1,\"a\":2}")), WorkerJson.snapshotHash(parse("{\"a\":2,\"z\":1}")));
        assertNotEquals(WorkerJson.snapshotHash(parse("{\"a\":[1,2]}")), WorkerJson.snapshotHash(parse("{\"a\":[2,1]}")));
    }

    @Test void fieldsWithParametersToleratesOnlyAnArrayValuedParametersKey() throws Exception {
        ObjectNode bare = parse("{\"protocolVersion\":2,\"nodes\":[],\"edges\":[]}");
        assertDoesNotThrow(() -> WorkerJson.fieldsWithParameters(bare, "protocolVersion", "nodes", "edges"));
        ObjectNode withArray = parse("{\"protocolVersion\":2,\"nodes\":[],\"edges\":[],\"parameters\":[{\"name\":\"p\"},1]}");
        assertDoesNotThrow(() -> WorkerJson.fieldsWithParameters(withArray, "protocolVersion", "nodes", "edges"));
        assertDoesNotThrow(() -> WorkerJson.fieldsWithParameters(
                parse("{\"protocolVersion\":2,\"nodes\":[],\"edges\":[],\"parameters\":[]}"), "protocolVersion", "nodes", "edges"));
        for (String invalid : new String[]{"{}", "\"p\"", "null", "1", "true"}) {
            ObjectNode object = parse("{\"protocolVersion\":2,\"nodes\":[],\"edges\":[],\"parameters\":" + invalid + "}");
            IOException failure = assertThrows(IOException.class,
                    () -> WorkerJson.fieldsWithParameters(object, "protocolVersion", "nodes", "edges"), invalid);
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = parse("{\"protocolVersion\":2,\"nodes\":[],\"edges\":[],\"parameterz\":[]}");
        assertThrows(IOException.class, () -> WorkerJson.fieldsWithParameters(unknown, "protocolVersion", "nodes", "edges"));
        ObjectNode missing = parse("{\"protocolVersion\":2,\"nodes\":[]}");
        assertThrows(IOException.class, () -> WorkerJson.fieldsWithParameters(missing, "protocolVersion", "nodes", "edges"));
        // fields() keeps its strict exact-field semantics for every other caller.
        assertThrows(IOException.class, () -> WorkerJson.fields(withArray, "protocolVersion", "nodes", "edges"));
    }

    @Test void bindingIdAcceptsExactlyOneSelectorAndNeverResolvesAReference() throws Exception {
        assertEquals(7L, WorkerJson.bindingId(parse("{\"dataSourceId\":7}")));
        assertEquals(-1L, WorkerJson.bindingId(parse("{\"dataSourceRef\":\"prod-main\"}")));
        assertEquals(-1L, WorkerJson.bindingId(parse("{\"dataSourceRef\":\"" + "r".repeat(128) + "\"}")));
        for (String invalid : new String[]{"{}", "{\"dataSourceId\":7,\"dataSourceRef\":\"prod-main\"}",
                "{\"dataSourceId\":null,\"dataSourceRef\":\"prod-main\"}", "{\"dataSourceRef\":null}",
                "{\"dataSourceRef\":\"\"}", "{\"dataSourceRef\":\" \"}", "{\"dataSourceRef\":7}",
                "{\"dataSourceRef\":\"" + "r".repeat(129) + "\"}", "{\"dataSourceId\":0}", "{\"dataSourceId\":\"7\"}"}) {
            IOException failure = assertThrows(IOException.class, () -> WorkerJson.bindingId(parse(invalid)), invalid);
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        assertTrue(WorkerJson.bindsConnection(parse("{\"dataSourceId\":7}"), 7));
        assertFalse(WorkerJson.bindsConnection(parse("{\"dataSourceId\":7}"), 8));
        assertTrue(WorkerJson.bindsConnection(parse("{\"dataSourceRef\":\"prod-main\"}"), 8));
    }

    @Test void fieldsWithBindingRequiresExactlyOneSelectorAndEveryDeclaredField() throws Exception {
        assertDoesNotThrow(() -> WorkerJson.fieldsWithBinding(parse("{\"dataSourceId\":2,\"schema\":\"\"}"), "schema"));
        assertDoesNotThrow(() -> WorkerJson.fieldsWithBinding(
                parse("{\"dataSourceRef\":\"prod-main\",\"schema\":\"\"}"), "schema"));
        for (String invalid : new String[]{"{\"schema\":\"\"}",
                "{\"dataSourceId\":2,\"dataSourceRef\":\"prod-main\",\"schema\":\"\"}",
                "{\"dataSourceId\":2}", "{\"dataSourceId\":2,\"schema\":\"\",\"unexpected\":true}",
                "{\"dataSourceRef\":\"\",\"schema\":\"\"}"}) {
            assertThrows(IOException.class, () -> WorkerJson.fieldsWithBinding(parse(invalid), "schema"), invalid);
        }
    }

    @Test void integerBooleanAndTextHelpersNeverCoerceOrDefaultNull() throws Exception {
        for (String text : new String[]{"{\"a\":\"1\"}", "{\"a\":1.0}", "{\"a\":null}", "{}", "{\"a\":9223372036854775808}"}) {
            ObjectNode object = parse(text);
            assertThrows(IOException.class, () -> WorkerJson.integer(object, "a", 0, Long.MAX_VALUE));
        }
        assertThrows(IOException.class, () -> WorkerJson.bool(parse("{\"a\":1}"), "a"));
        assertThrows(IOException.class, () -> WorkerJson.text(parse("{\"a\":1}"), "a", 10, false));
    }
}
