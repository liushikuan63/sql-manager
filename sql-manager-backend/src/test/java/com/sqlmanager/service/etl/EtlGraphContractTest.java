package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class EtlGraphContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void validGraphGetsBoundedDefaultsWithoutChangingDraft() {
        ObjectNode draft = graph();
        ObjectNode compiled = EtlGraphContract.validate(draft);
        JsonNode limits = compiled.path("nodes").get(2).path("config");
        assertEquals(200, limits.path("batchSize").asInt());
        assertEquals(10000, limits.path("maxRows").asInt());
        assertEquals(300, limits.path("timeoutSeconds").asInt());
        assertEquals(65536, limits.path("maxValueBytes").asInt());
        assertEquals("INSERT", limits.path("writeMode").asText());
        assertFalse(draft.path("nodes").get(2).path("config").has("batchSize"));
        assertEquals(compiled, EtlGraphContract.validate(compiled));
    }

    @Test
    void canonicalObjectOrderDoesNotChangeArrayOrder() throws Exception {
        assertEquals("{\"a\":[{\"x\":1,\"y\":2},3],\"z\":null}",
                EtlGraphContract.canonical(JSON.readTree("{\"z\":null,\"a\":[{\"y\":2,\"x\":1},3]}")).toString());
    }

    @Test
    void graphRequiresExactImplementedKindsAndShape() {
        ObjectNode node = graph();
        ((ObjectNode) node.withArray("nodes").get(1)).put("kind", "JOIN");
        reject("ETL_OPERATOR_UNAVAILABLE", node);
        node = graph();
        node.withArray("nodes").remove(1);
        reject("ETL_INVALID_ARRAY", node);
        node = graph();
        ((ObjectNode) node.withArray("nodes").get(1)).put("kind", "JDBC_SOURCE");
        reject("ETL_P1_LINEAR_GRAPH_REQUIRED", node);
    }

    @Test
    void graphRejectsDuplicateAndMissingEndpoints() {
        ObjectNode node = graph();
        ((ObjectNode) node.withArray("nodes").get(1)).put("id", "source");
        reject("ETL_DUPLICATE_NODE", node);
        node = graph();
        ((ObjectNode) node.withArray("edges").get(1)).put("target", "missing");
        reject("ETL_UNKNOWN_NODE", node);
        node = graph();
        ((ObjectNode) node.withArray("edges").get(1)).put("id", "e1");
        reject("ETL_DUPLICATE_EDGE", node);
    }

    @Test
    void graphRejectsCyclesPortsAndDisconnectedNodes() {
        ObjectNode node = graph();
        ((ObjectNode) node.withArray("edges").get(0)).put("source", "map").put("target", "map");
        reject("ETL_CYCLE", node);
        node = graph();
        ((ObjectNode) node.withArray("edges").get(0)).put("sourcePort", "OUT");
        reject("ETL_INVALID_PORT", node);
        node = graph();
        ((ObjectNode) node.withArray("edges").get(0)).put("source", "sink");
        reject("ETL_INVALID_PORT", node);
        node = graph();
        ((ObjectNode) node.withArray("edges").get(0)).put("target", "sink");
        reject("ETL_INVALID_CARDINALITY", node);
    }

    @Test
    void graphRejectsDuplicateMappingAndEmbeddedCredentials() {
        ObjectNode node = graph();
        ArrayNode mappings = (ArrayNode) node.path("nodes").get(1).path("config").get("mappings");
        mappings.addObject().put("source", "other").put("target", "id");
        reject("ETL_DUPLICATE_MAPPING", node);
        node = graph();
        ((ObjectNode) node.path("nodes").get(0).path("config")).put("url", "not-allowed");
        reject("ETL_UNKNOWN_FIELD", node);
        node = graph();
        ((ObjectNode) node.path("nodes").get(0).path("config")).put("password", "not-allowed");
        reject("ETL_UNKNOWN_FIELD", node);
        node = graph();
        node.putObject("snapshot").put("status", "SUCCEEDED");
        reject("ETL_UNKNOWN_FIELD", node);
    }

    @Test
    void graphRejectsUnsafeOrOversizedPredicates() {
        ObjectNode node = graph();
        ObjectNode source = (ObjectNode) node.path("nodes").get(0).path("config");
        source.put("whereCondition", "status = 'active' OR status = 'pending'");
        assertDoesNotThrow(() -> EtlGraphContract.validate(node));
        for (String predicate : new String[]{"id IN (SELECT id FROM other)", "id=1 -- comment", "NOW() > 0"}) {
            source.put("whereCondition", predicate);
            reject("ETL_PREDICATE_UNSUPPORTED", node);
        }
        source.put("whereCondition", repeat(" ", 1025));
        reject("ETL_INVALID_TEXT", node);
    }

    @Test
    void graphRejectsLossyNumericCoercionAndBudgetBypass() {
        ObjectNode node = graph();
        ObjectNode source = (ObjectNode) node.path("nodes").get(0).path("config");
        source.put("dataSourceId", "1");
        reject("ETL_INVALID_INTEGER", node);
        source.put("dataSourceId", 1.1);
        reject("ETL_INVALID_INTEGER", node);
        source.put("dataSourceId", 0);
        reject("ETL_INVALID_INTEGER", node);
        node = graph();
        ((ObjectNode) node.path("nodes").get(2).path("config")).put("batchSize", 501);
        reject("ETL_INVALID_INTEGER", node);
        node = graph();
        ((ObjectNode) node.path("nodes").get(2).path("config")).put("writeMode", "UPSERT");
        reject("ETL_WRITE_MODE_UNAVAILABLE", node);
    }

    @Test
    void identifiersPreserveQuotedNamesButRejectControlCharacters() {
        ObjectNode node = graph();
        ObjectNode source = (ObjectNode) node.path("nodes").get(0).path("config");
        source.put("table", "订单 \"line-items\"");
        assertDoesNotThrow(() -> EtlGraphContract.validate(node));
        source.put("table", "orders\u0000");
        reject("ETL_INVALID_IDENTIFIER", node);
    }

    @Test
    void boundedJsonReaderRejectsDuplicatesTrailingRootsAndDeepNesting() {
        assertEquals("ok", read("{\"name\":\"ok\"}").path("name").asText());
        assertThrows(EtlGraphContract.ContractException.class, () -> read("{\"name\":1,\"name\":2}"));
        assertThrows(EtlGraphContract.ContractException.class, () -> read("{} {}"));
        assertThrows(EtlGraphContract.ContractException.class, () -> read("[]"));
        assertThrows(EtlGraphContract.ContractException.class, () -> read(""));
        assertEquals("ETL_JSON_DEPTH", assertThrows(EtlGraphContract.ContractException.class,
                () -> read("{\"a\":" + repeat("[", 33) + "0" + repeat("]", 33) + "}")).getCode());
    }

    @Test
    void boundedJsonReaderRejectsMalformedUtf8AndOversizedInput() {
        assertEquals("ETL_INVALID_UTF8", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.readObject(new ByteArrayInputStream(new byte[]{(byte) 0xc3, 0x28}))).getCode());
        assertEquals("ETL_REQUEST_TOO_LARGE", assertThrows(EtlGraphContract.ContractException.class,
                () -> read(repeat(" ", EtlGraphContract.MAX_JSON_BYTES + 1))).getCode());
        assertEquals("ETL_STRING_TOO_LONG", assertThrows(EtlGraphContract.ContractException.class,
                () -> read("{\"name\":\"" + repeat("a", 4097) + "\"}")).getCode());
        assertEquals("ETL_NUMBER_TOO_LONG", assertThrows(EtlGraphContract.ContractException.class,
                () -> read("{\"id\":" + repeat("1", 129) + "}")).getCode());
    }

    @Test
    void httpDecimalsRetainPrecisionScaleAndLargeIntegers() {
        ObjectNode body = read("{\"amount\":12345678901234567890.123456789012345678900,"
                + "\"tiny\":0.0000000000000000000000012300,\"large\":9223372036854775808}");
        assertTrue(body.path("amount").isBigDecimal());
        assertEquals(new java.math.BigDecimal("12345678901234567890.123456789012345678900"),
                body.path("amount").decimalValue());
        assertEquals(new java.math.BigDecimal("0.0000000000000000000000012300"),
                body.path("tiny").decimalValue());
        assertEquals(new java.math.BigInteger("9223372036854775808"), body.path("large").bigIntegerValue());
        assertEquals(body, EtlGraphContract.canonical(body));
    }

    @Test
    void fileGraphsPreserveEachImplementedFormatAndTypedSchema() {
        for (String format : new String[]{"CSV", "JSON_ARRAY", "NDJSON"}) {
            ObjectNode draft = fileGraph();
            ObjectNode config = (ObjectNode) draft.at("/nodes/0/config");
            config.put("format", format);
            ArrayNode fields = config.withArray("fields");
            fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 1000).put("scale", 1000);
            fields.addObject().put("name", "title").put("type", "STRING").put("nullable", true).put("maxLength", 1048576);
            fields.addObject().put("name", "payload").put("type", "BINARY").put("nullable", true).put("maxLength", 1);
            fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", false);
            fields.addObject().put("name", "day").put("type", "DATE").put("nullable", false);
            for (String type : new String[]{"TIME", "LOCAL_DATETIME", "INSTANT"}) {
                fields.addObject().put("name", type).put("type", type).put("nullable", false).put("fractionalSecondPrecision", 9);
            }
            ObjectNode before = draft.deepCopy();
            ObjectNode validated = EtlGraphContract.validate(draft);
            assertEquals(before, draft);
            assertEquals(config, validated.at("/nodes/0/config"));
            assertEquals(validated, EtlGraphContract.validate(validated));
            assertEquals(9, validated.at("/nodes/0/config/fields").size());
        }
    }

    @Test
    void fileGraphsRejectPathsCredentialsUnknownFormatsAndInvalidAssetIds() {
        for (String key : new String[]{"root", "path", "fileName", "url", "password", "dataSourceId", "whereCondition"}) {
            ObjectNode draft = fileGraph();
            ((ObjectNode) draft.at("/nodes/0/config")).put(key, "synthetic-private-value");
            reject("ETL_UNKNOWN_FIELD", draft);
        }
        ObjectNode draft = fileGraph();
        ObjectNode config = (ObjectNode) draft.at("/nodes/0/config");
        for (String id : new String[]{"../sample", "00000000-0000-4000-8000-000000000001", "00000000-0000-8000-C000-000000000001"}) {
            config.put("assetId", id);
            reject("ETL_FILE_ID_INVALID", draft);
        }
        config.put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "json");
        reject("ETL_FILE_FORMAT_UNAVAILABLE", draft);
    }

    @Test
    void fileFieldsRejectMissingUnknownAndTypeInappropriateProperties() {
        for (String key : new String[]{"name", "type", "nullable"}) {
            ObjectNode draft = fileGraph();
            ((ObjectNode) draft.at("/nodes/0/config/fields/0")).remove(key);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(draft));
        }
        for (String key : new String[]{"precision", "scale", "maxLength", "fractionalSecondPrecision", "defaultValue"}) {
            ObjectNode draft = fileGraph();
            ((ObjectNode) draft.at("/nodes/0/config/fields/0")).put(key, 1);
            reject("ETL_UNKNOWN_FIELD", draft);
        }
        ObjectNode draft = fileGraph();
        ObjectNode field = (ObjectNode) draft.at("/nodes/0/config/fields/0");
        field.put("nullable", "false");
        reject("ETL_FILE_SCHEMA_INVALID", draft);
        field.put("nullable", false).put("type", "INTEGER");
        reject("ETL_FILE_TYPE_UNAVAILABLE", draft);
    }

    @Test
    void fileFieldsRejectUnboundedLossyDuplicateAndEmptySchemas() {
        ObjectNode draft = fileGraph();
        ArrayNode fields = (ArrayNode) draft.at("/nodes/0/config/fields");
        fields.add(fields.get(0).deepCopy());
        reject("ETL_FILE_DUPLICATE_FIELD", draft);
        fields.removeAll();
        reject("ETL_INVALID_ARRAY", draft);
        for (int i = 0; i < 257; i++) fields.addObject().put("name", "id" + i).put("type", "INT64").put("nullable", false);
        reject("ETL_INVALID_ARRAY", draft);
        for (String type : new String[]{"DECIMAL", "STRING", "BINARY", "TIME", "LOCAL_DATETIME", "INSTANT"}) {
            ObjectNode candidate = fileGraph();
            ObjectNode field = (ObjectNode) candidate.at("/nodes/0/config/fields/0");
            field.put("type", type);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(candidate));
            if ("DECIMAL".equals(type)) field.put("precision", 2).put("scale", 3);
            else if ("STRING".equals(type) || "BINARY".equals(type)) field.put("maxLength", 1048577);
            else field.put("fractionalSecondPrecision", 10);
            reject("ETL_INVALID_INTEGER", candidate);
        }
    }

    @Test
    void fileGraphsStillRejectMixedSourcesAndIncomingSourceEdges() {
        ObjectNode mixed = fileGraph();
        ObjectNode node = (ObjectNode) mixed.withArray("nodes").get(1);
        node.put("kind", "JDBC_SOURCE");
        node.set("config", graph().at("/nodes/0/config").deepCopy());
        reject("ETL_P1_LINEAR_GRAPH_REQUIRED", mixed);
        ObjectNode incoming = fileGraph();
        ((ObjectNode) incoming.withArray("edges").get(0)).put("source", "map").put("target", "source");
        reject("ETL_INVALID_PORT", incoming);
    }

    private static ObjectNode fileGraph() {
        ObjectNode graph = graph();
        ObjectNode source = (ObjectNode) graph.withArray("nodes").get(0);
        source.put("kind", "FILE_SOURCE");
        source.putObject("config").put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        return graph;
    }

    private static ObjectNode graph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "e1", "source", "map");
        edge(edges, "e2", "map", "sink");
        return graph;
    }

    private static void edge(ArrayNode edges, String id, String source, String target) {
        edges.addObject().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static void reject(String code, ObjectNode graph) {
        assertEquals(code, assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(graph)).getCode());
    }

    private static ObjectNode read(String json) {
        return EtlGraphContract.readObject(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static String repeat(String value, int count) {
        StringBuilder repeated = new StringBuilder();
        for (int i = 0; i < count; i++) repeated.append(value);
        return repeated.toString();
    }
}
