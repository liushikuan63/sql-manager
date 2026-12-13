package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EtlHttpGraphContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String URL = "https://export.example/orders?batch=1";

    @ParameterizedTest
    @CsvSource({"CSV,1", "JSON_ARRAY,67108864", "NDJSON,4096"})
    void httpGraphKeepsExplicitNineTypeSchemaAndBoundedDefaults(String format, long maxBytes) {
        ObjectNode draft = graph();
        ObjectNode config = config(draft);
        config.put("format", format).put("maxBytes", maxBytes);
        ArrayNode fields = config.withArray("fields");
        for (String type : new String[]{"BOOLEAN", "DECIMAL", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT"}) {
            fields.add(field(type).put("name", type.toLowerCase(java.util.Locale.ROOT)));
        }
        ObjectNode before = draft.deepCopy();

        ObjectNode validated = EtlGraphContract.validate(draft);

        assertEquals(before, draft);
        assertEquals(1, validated.path("protocolVersion").intValue());
        assertEquals("HTTP_SOURCE", validated.at("/nodes/0/kind").textValue());
        assertEquals(config, validated.at("/nodes/0/config"));
        assertEquals(4, validated.at("/nodes/0/config").size());
        assertEquals(9, validated.at("/nodes/0/config/fields").size());
        assertEquals(maxBytes, validated.at("/nodes/0/config/maxBytes").longValue());
        assertEquals(URL, validated.at("/nodes/0/config/url").textValue());
        assertEquals(format, validated.at("/nodes/0/config/format").textValue());
        assertEquals(200, validated.at("/nodes/2/config/batchSize").intValue());
        assertEquals(10000, validated.at("/nodes/2/config/maxRows").intValue());
        assertEquals(300, validated.at("/nodes/2/config/timeoutSeconds").intValue());
        assertEquals(65536, validated.at("/nodes/2/config/maxValueBytes").intValue());
        assertEquals("INSERT", validated.at("/nodes/2/config/writeMode").textValue());
        assertEquals(validated, EtlGraphContract.validate(validated));
        ((ObjectNode) fields.get(0)).put("name", "changed");
        assertEquals("id", validated.at("/nodes/0/config/fields/0/name").textValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "true", "false", "\"1\"", "1.0", "1.5", "0", "-1", "67108865",
            "9223372036854775808", "18446744073709551616", "[]", "{}"})
    void maxBytesRejectsMissingTypesFractionsOverflowAndOutOfRangeValues(String value) throws Exception {
        ObjectNode draft = graph();
        config(draft).set("maxBytes", JSON.readTree(value));
        reject("ETL_INVALID_INTEGER", draft);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "true", "false", "\"7\"", "1.0", "0", "101",
            "9223372036854775808", "[]", "{}"})
    void maxPagesRejectsMissingTypesFractionsOverflowAndOutOfRangeValues(String value) throws Exception {
        ObjectNode draft = graph();
        config(draft).set("maxPages", JSON.readTree(value));
        reject("ETL_INVALID_INTEGER", draft);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void maxPagesIsOptionalAndFrozenWhenPresent(int maxPages) {
        ObjectNode draft = graph();
        config(draft).put("maxPages", maxPages);
        ObjectNode before = draft.deepCopy();
        ObjectNode validated = EtlGraphContract.validate(draft);
        assertEquals(before, draft);
        assertEquals(maxPages, validated.at("/nodes/0/config/maxPages").intValue());
        assertEquals(validated, EtlGraphContract.validate(validated));
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "format", "maxBytes", "fields"})
    void httpConfigRequiresEveryExplicitProperty(String property) {
        ObjectNode draft = graph();
        config(draft).remove(property);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(draft));
    }

    @ParameterizedTest
    @ValueSource(strings = {"csv", "json", "XML", "PARQUET", "", "CSV "})
    void formatsAreAnExactImplementedAllowlist(String format) {
        ObjectNode draft = graph();
        config(draft).put("format", format);
        reject(format.isEmpty() ? "ETL_INVALID_TEXT" : "ETL_HTTP_FORMAT_UNAVAILABLE", draft);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "1", "true", "[]", "{}", "\"\""})
    void urlMustBeExplicitNonblankText(String value) throws Exception {
        ObjectNode draft = graph();
        config(draft).set("url", JSON.readTree(value));
        reject("ETL_INVALID_TEXT", draft);
    }

    @ParameterizedTest
    @ValueSource(strings = {"header", "headers", "auth", "authentication", "authorization", "username", "password",
            "proxy", "proxyUrl", "redirect", "redirects", "followRedirects", "method", "body", "timeoutSeconds",
            "dataSourceId", "schema", "table", "whereCondition", "assetId", "root", "path", "sizeBytes",
            "origin", "policyId", "policyHash"})
    void unrecognizedSourceConfigurationFailsClosedWithoutEchoingValues(String property) {
        ObjectNode draft = graph();
        config(draft).put(property, "synthetic-http-private-configuration");
        EtlGraphContract.ContractException failure = reject("ETL_UNKNOWN_FIELD", draft);
        assertEquals("ETL_UNKNOWN_FIELD", failure.getMessage());
        assertFalse(failure.toString().contains("synthetic-http-private-configuration"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "\"id\"", "[]", "[null]", "[1]", "[[]]"})
    void schemaCannotBeInferredFromMissingScalarEmptyOrNonObjectFields(String value) throws Exception {
        ObjectNode draft = graph();
        config(draft).set("fields", JSON.readTree(value));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(draft));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "type", "nullable"})
    void everyFieldRequiresAnExplicitNameTypeAndBooleanNullability(String property) {
        ObjectNode draft = graph();
        ((ObjectNode) draft.at("/nodes/0/config/fields/0")).remove(property);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(draft));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "0", "\"false\"", "{}", "[]"})
    void nullableCannotBeCoercedToBoolean(String value) throws Exception {
        ObjectNode draft = graph();
        ((ObjectNode) draft.at("/nodes/0/config/fields/0")).set("nullable", JSON.readTree(value));
        reject("ETL_FILE_SCHEMA_INVALID", draft);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTEGER", "INT32", "DOUBLE", "FLOAT64", "VARCHAR", "TIMESTAMP", "JSON", "int64"})
    void fieldTypeNamesAreNotImplicitlyCoerced(String type) {
        ObjectNode draft = graph();
        ((ObjectNode) draft.at("/nodes/0/config/fields/0")).put("type", type);
        reject("ETL_FILE_TYPE_UNAVAILABLE", draft);
    }

    @ParameterizedTest(name = "{0}.{1}={2}")
    @MethodSource("invalidTypedBounds")
    void typedSchemaRequiresStrictBoundedIntegerAttributes(String type, String property, String value) throws Exception {
        ObjectNode draft = graph();
        ObjectNode field = field(type);
        if (value == null) field.remove(property);
        else field.set(property, JSON.readTree(value));
        config(draft).putArray("fields").add(field);
        reject("ETL_INVALID_INTEGER", draft);
    }

    static Stream<Arguments> invalidTypedBounds() {
        return Stream.of(
                Arguments.of("DECIMAL", "precision", null), Arguments.of("DECIMAL", "scale", null),
                Arguments.of("DECIMAL", "precision", "0"), Arguments.of("DECIMAL", "precision", "1001"),
                Arguments.of("DECIMAL", "precision", "18.0"), Arguments.of("DECIMAL", "precision", "\"18\""),
                Arguments.of("DECIMAL", "scale", "-1"), Arguments.of("DECIMAL", "scale", "1001"),
                Arguments.of("DECIMAL", "scale", "0.0"), Arguments.of("DECIMAL", "scale", "null"),
                Arguments.of("STRING", "maxLength", null), Arguments.of("STRING", "maxLength", "0"),
                Arguments.of("STRING", "maxLength", "1048577"), Arguments.of("STRING", "maxLength", "\"1\""),
                Arguments.of("BINARY", "maxLength", null), Arguments.of("BINARY", "maxLength", "-1"),
                Arguments.of("BINARY", "maxLength", "1048577"), Arguments.of("BINARY", "maxLength", "1.0"),
                Arguments.of("TIME", "fractionalSecondPrecision", null), Arguments.of("TIME", "fractionalSecondPrecision", "-1"),
                Arguments.of("TIME", "fractionalSecondPrecision", "10"), Arguments.of("TIME", "fractionalSecondPrecision", "1.0"),
                Arguments.of("LOCAL_DATETIME", "fractionalSecondPrecision", null), Arguments.of("LOCAL_DATETIME", "fractionalSecondPrecision", "10"),
                Arguments.of("INSTANT", "fractionalSecondPrecision", null), Arguments.of("INSTANT", "fractionalSecondPrecision", "\"6\""));
    }

    @ParameterizedTest(name = "{0}.{1}")
    @CsvSource({"INT64,precision", "INT64,scale", "BOOLEAN,maxLength", "DATE,fractionalSecondPrecision",
            "DECIMAL,maxLength", "STRING,scale", "BINARY,precision", "TIME,maxLength",
            "LOCAL_DATETIME,precision", "INSTANT,scale", "INT64,defaultValue", "STRING,encoding"})
    void fieldAttributesFromOtherTypesOrFutureExtensionsAreNotAccepted(String type, String property) {
        ObjectNode draft = graph();
        config(draft).putArray("fields").add(field(type).put(property, 1));
        reject("ETL_UNKNOWN_FIELD", draft);
    }

    @Test
    void fieldNamesAndArrayBoundsRemainStrictForHttpSources() {
        ObjectNode draft = graph();
        ArrayNode fields = config(draft).withArray("fields");
        fields.add(fields.get(0).deepCopy());
        reject("ETL_FILE_DUPLICATE_FIELD", draft);
        fields.removeAll();
        for (int i = 0; i < 256; i++) fields.add(field("INT64").put("name", "field_" + i));
        assertDoesNotThrow(() -> EtlGraphContract.validate(draft));
        fields.add(field("INT64").put("name", "overflow"));
        reject("ETL_INVALID_ARRAY", draft);
        ObjectNode invalidName = graph();
        ((ObjectNode) invalidName.at("/nodes/0/config/fields/0")).put("name", "id\u0000");
        reject("ETL_INVALID_IDENTIFIER", invalidName);
    }

    @Test
    void graphRejectsDuplicateNodesUnknownEndpointsAndDuplicateEdges() {
        ObjectNode duplicate = graph();
        ((ObjectNode) duplicate.at("/nodes/1")).put("id", "source");
        reject("ETL_DUPLICATE_NODE", duplicate);
        for (String endpoint : new String[]{"source", "target"}) {
            ObjectNode unknown = graph();
            ((ObjectNode) unknown.at("/edges/0")).put(endpoint, "missing");
            reject("ETL_UNKNOWN_NODE", unknown);
        }
        ObjectNode duplicateId = graph();
        ((ObjectNode) duplicateId.at("/edges/1")).put("id", "source-map");
        reject("ETL_DUPLICATE_EDGE", duplicateId);
        ObjectNode duplicatePair = graph();
        ((ObjectNode) duplicatePair.at("/edges/1")).put("source", "source").put("target", "map");
        reject("ETL_DUPLICATE_EDGE", duplicatePair);
    }

    @Test
    void httpSourceHasOnlyOutgoingOutPortAndNoFanoutOrDisconnectedMap() {
        for (String port : new String[]{"sourcePort", "targetPort"}) {
            ObjectNode draft = graph();
            ((ObjectNode) draft.at("/edges/0")).put(port, "other");
            reject("ETL_INVALID_PORT", draft);
        }
        ObjectNode incoming = graph();
        ((ObjectNode) incoming.at("/edges/0")).put("source", "map").put("target", "source");
        reject("ETL_INVALID_PORT", incoming);
        ObjectNode sinkOutput = graph();
        ((ObjectNode) sinkOutput.at("/edges/0")).put("source", "sink");
        reject("ETL_INVALID_PORT", sinkOutput);
        ObjectNode disconnected = graph();
        ((ObjectNode) disconnected.at("/edges/0")).put("target", "sink");
        reject("ETL_INVALID_CARDINALITY", disconnected);
        ObjectNode cycle = graph();
        ((ObjectNode) cycle.at("/edges/0")).put("source", "map").put("target", "map");
        reject("ETL_CYCLE", cycle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILE_SOURCE", "JDBC_SOURCE", "HTTP_SOURCE"})
    void aSecondSourceCannotReplaceMapOrJoinTheHttpPipeline(String kind) {
        ObjectNode draft = graph();
        ObjectNode secondSource = (ObjectNode) draft.at("/nodes/1");
        secondSource.put("kind", kind);
        if ("FILE_SOURCE".equals(kind)) {
            ObjectNode config = secondSource.putObject("config").put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV");
            config.putArray("fields").add(field("INT64"));
        } else if ("JDBC_SOURCE".equals(kind)) {
            secondSource.putObject("config").put("dataSourceId", 1L).put("schema", "public").put("table", "orders");
        } else secondSource.set("config", config(graph()).deepCopy());
        reject("ETL_P1_LINEAR_GRAPH_REQUIRED", draft);
    }

    @Test
    void unknownNodesAndExtraGraphNodeEdgeOrMapFieldsFailClosed() {
        ObjectNode unknown = graph();
        ((ObjectNode) unknown.at("/nodes/0")).put("kind", "HTTP_SINK");
        reject("ETL_OPERATOR_UNAVAILABLE", unknown);
        for (String path : new String[]{"", "/nodes/0", "/edges/0", "/nodes/1/config"}) {
            ObjectNode draft = graph();
            ((ObjectNode) draft.at(path)).put("future", "synthetic-http-private-configuration");
            reject("ETL_UNKNOWN_FIELD", draft);
        }
        ObjectNode unsupportedProtocol = graph().put("protocolVersion", 3);
        reject("ETL_PROTOCOL_UNSUPPORTED", unsupportedProtocol);
        ObjectNode tooManyNodes = graph();
        tooManyNodes.withArray("nodes").add(tooManyNodes.at("/nodes/0").deepCopy());
        reject("ETL_INVALID_ARRAY", tooManyNodes);
    }

    @Test
    void duplicateJsonConfigurationKeysAreRejectedInsteadOfUsingTheLastValue() {
        String duplicate = graph().toString().replace("\"maxBytes\":1", "\"maxBytes\":1,\"maxBytes\":67108864");
        assertNotEquals(graph().toString(), duplicate);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.readObject(
                new ByteArrayInputStream(duplicate.getBytes(StandardCharsets.UTF_8))));
    }

    private static ObjectNode graph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode config = nodes.addObject().put("id", "source").put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", URL).put("format", "CSV").put("maxBytes", 1);
        config.putArray("fields").add(field("INT64"));
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2L).put("schema", "public").put("table", "orders_copy");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "source-map").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "map-sink").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return graph;
    }

    private static ObjectNode field(String type) {
        ObjectNode field = JSON.createObjectNode().put("name", "id").put("type", type).put("nullable", false);
        if ("DECIMAL".equals(type)) field.put("precision", 1000).put("scale", 1000);
        else if ("STRING".equals(type) || "BINARY".equals(type)) field.put("maxLength", 1048576);
        else if ("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)) field.put("fractionalSecondPrecision", 9);
        return field;
    }

    private static ObjectNode config(ObjectNode graph) { return (ObjectNode) graph.at("/nodes/0/config"); }

    private static EtlGraphContract.ContractException reject(String code, ObjectNode graph) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(graph));
        assertEquals(code, failure.getCode());
        return failure;
    }
}
