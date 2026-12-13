package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** EXP-09 plan derivation: stateful output schemas and cross-field type validation. */
class EtlStatefulPlannerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";

    @Test
    void sortAndDedupKeepTheInputSchemaByteForByte() {
        for (String kind : Arrays.asList("SORT", "DEDUP")) {
            ObjectNode graph = graph(kind, config(kind));
            ArrayNode input = (ArrayNode) graph.at("/nodes/0/config/fields");
            ObjectNode plan = EtlChainPlanner.compile(graph);
            assertEquals(input, plan.get("steps").get(0).get("inputFields"));
            assertEquals(input, plan.get("steps").get(0).get("outputFields"));
            assertEquals(input, plan.get("outputFields"));
        }
    }

    @Test
    void groupByOutputOrderIsGroupFieldsThenAggregatesInDeclaredOrder() {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("groupBy").add("name");
        ArrayNode aggregates = config.putArray("aggregates");
        aggregates.addObject().put("name", "cnt").put("function", "COUNT");
        aggregates.addObject().put("name", "cnt_name").put("function", "COUNT").put("field", "name");
        aggregates.addObject().put("name", "sum_amount").put("function", "SUM").put("field", "amount");
        aggregates.addObject().put("name", "min_id").put("function", "MIN").put("field", "id");
        aggregates.addObject().put("name", "max_name").put("function", "MAX").put("field", "name");
        ObjectNode plan = EtlChainPlanner.compile(graph("GROUP_BY", config));
        ArrayNode output = (ArrayNode) plan.get("outputFields");
        assertEquals(6, output.size());

        // The group field reuses the exact input declaration.
        assertEquals(inputFields().get(2), output.get(0));

        assertField(output.get(1), "cnt", "INT64", false);
        assertField(output.get(2), "cnt_name", "INT64", false);
        // SUM keeps the source type and widens only nullability; DECIMAL widens to precision 38.
        assertField(output.get(3), "sum_amount", "DECIMAL", true);
        assertEquals(38, output.get(3).get("precision").intValue());
        assertEquals(4, output.get(3).get("scale").intValue());
        // MIN/MAX keep type and constraints, renamed and nullable.
        assertField(output.get(4), "min_id", "INT64", true);
        assertEquals("STRING", output.get(5).get("type").textValue());
        assertEquals("max_name", output.get(5).get("name").textValue());
        assertEquals(64, output.get(5).get("maxLength").intValue());
        assertTrue(output.get(5).get("nullable").booleanValue());
    }

    @Test
    void decimalSumWidensPrecisionToThirtyEightAndKeepsTheSourceScale() {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("groupBy");
        config.putArray("aggregates").addObject().put("name", "total").put("function", "SUM").put("field", "amount");
        ObjectNode field = (ObjectNode) EtlChainPlanner.compile(graph("GROUP_BY", config))
                .get("outputFields").get(0);
        assertField(field, "total", "DECIMAL", true);
        assertEquals(38, field.get("precision").intValue());
        assertEquals(4, field.get("scale").intValue());
    }

    @Test
    void globalAggregationProducesExactlyTheAggregateSchema() {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("groupBy");
        config.putArray("aggregates").addObject().put("name", "cnt").put("function", "COUNT");
        ArrayNode output = (ArrayNode) EtlChainPlanner.compile(graph("GROUP_BY", config)).get("outputFields");
        assertEquals(1, output.size());
        assertField(output.get(0), "cnt", "INT64", false);
    }

    @Test
    void keysAndAggregateFieldsMustExistAndRejectBinary() {
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("SORT", sortKeys("missing")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("DEDUP", dedupKeys("missing")));
        // BINARY keys have no stable ordering and no equality semantics here.
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("SORT", sortKeys("payload")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("DEDUP", dedupKeys("payload")));

        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("SUM", "missing")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("MIN", "missing")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("MAX", "missing")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("COUNT", "missing")));
        // SUM is numeric only; MIN/MAX reject the opaque BINARY column.
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("SUM", "name")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("SUM", "payload")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("MIN", "payload")));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregate("MAX", "payload")));
        // COUNT(field) accepts any type, including BINARY.
        assertDoesNotThrow(() -> EtlChainPlanner.compile(graph("GROUP_BY", aggregateConfig("COUNT", "payload"))));
    }

    @Test
    void aggregateNamesMustNotCollideWithGroupFieldsOrEachOther() {
        ObjectNode groupCollision = JSON.createObjectNode();
        groupCollision.putArray("groupBy").add("name");
        groupCollision.putArray("aggregates").addObject().put("name", "name").put("function", "COUNT");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", groupCollision));

        ObjectNode aggregateCollision = JSON.createObjectNode();
        aggregateCollision.putArray("groupBy");
        ArrayNode collisions = aggregateCollision.putArray("aggregates");
        collisions.addObject().put("name", "cnt").put("function", "COUNT");
        collisions.addObject().put("name", "cnt").put("function", "COUNT");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", graph("GROUP_BY", aggregateCollision));
    }

    @Test
    void statefulStepsCarryTheirOwnConfigAndPrecedingInputSchema() {
        ObjectNode graph = graph("SORT", sortKeys("id"));
        append(graph, "GROUP_BY", aggregateConfig("SUM", "amount"));
        ObjectNode plan = EtlChainPlanner.compile(graph);
        assertEquals(2, plan.get("steps").size());
        assertEquals("SORT", plan.at("/steps/0/kind").asText());
        assertEquals("GROUP_BY", plan.at("/steps/1/kind").asText());
        // GROUP_BY sees the SORT output, which is the untouched input schema.
        assertEquals(inputFields(), plan.at("/steps/1/inputFields"));
        assertEquals(1, plan.get("outputFields").size());
        assertEquals("total", plan.at("/outputFields/0/name").asText());
    }

    @Test
    void statefulNodesAfterAProjectionUseTheProjectedSchema() {
        ObjectNode graph = graph("MAP", map("name", "label"));
        append(graph, "SORT", sortKeys("label"));
        assertEquals("label", EtlChainPlanner.compile(graph).at("/outputFields/0/name").asText());
        // The pre-projection name no longer exists.
        ObjectNode stale = graph("MAP", map("name", "label"));
        append(stale, "SORT", sortKeys("name"));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", stale);
    }

    @Test
    void statefulCapabilityIsSelectedOnlyWhenAStatefulNodeExists() {
        assertEquals("file-chain-v5", EtlChainPlanner.capability(EtlChainContract.validate(graph("SORT", sortKeys("id")))));
        assertEquals("file-chain-v5", EtlChainPlanner.capability(EtlChainContract.validate(graph("DEDUP", dedupKeys("id")))));
        assertEquals("file-chain-v5", EtlChainPlanner.capability(EtlChainContract.validate(
                graph("GROUP_BY", aggregateConfig("COUNT", null)))));
        // Without a stateful node the historical base is retained.
        assertEquals("file-chain-v4", EtlChainPlanner.capability(EtlChainContract.validate(graph("ASSERT", assertConfig()))));
        assertEquals("file-chain-v1", EtlChainPlanner.capability(EtlChainContract.validate(graph("MAP", map("id", "id")))));
        assertFalse(EtlJdbcCompiler.statefulChainCapability("file-chain-v4"));
        assertTrue(EtlJdbcCompiler.statefulChainCapability("file-chain-v5-quality-v1"));
    }

    @Test
    void statefulCapabilityComposesWithQualityAndRetry() {
        ObjectNode quality = graph("ASSERT", assertConfig());
        ((ObjectNode) quality.at("/nodes/1/config")).putObject("quality").put("action", "WARN");
        append(quality, "SORT", sortKeys("id"));
        assertEquals("file-chain-v5-quality-v1", EtlChainPlanner.capability(EtlChainContract.validate(quality)));

        ObjectNode http = httpGraph();
        append(http, "GROUP_BY", aggregateConfig("COUNT", null));
        String httpCapability = EtlChainPlanner.capability(EtlChainContract.validate(http));
        assertEquals("http-chain-v4-retry-v1", httpCapability);
        assertEquals("http-chain-v4", EtlHttpRetryContract.baseCapability(httpCapability));

        ObjectNode httpQuality = http.deepCopy();
        append(httpQuality, "ASSERT", qualityAssertConfig());
        assertEquals("http-chain-v4-retry-v1-quality-v1",
                EtlChainPlanner.capability(EtlChainContract.validate(httpQuality)));

        ObjectNode jdbc = graph("SORT", sortKeys("id"));
        ((ObjectNode) jdbc.at("/nodes/0")).put("kind", "JDBC_SOURCE")
                .putObject("config").put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        ObjectNode frozen = JSON.createObjectNode().put("dialect", "POSTGRESQL16");
        frozen.putArray("columns").addObject().put("name", "id").put("type", "INT64")
                .put("nullable", true).put("unsigned", false);
        ObjectNode plan = EtlChainPlanner.compile(jdbc, frozen);
        assertEquals(1, plan.get("outputFields").size());
        assertEquals("jdbc-chain-v4", EtlChainPlanner.capability(EtlChainContract.validate(jdbc)));
    }

    private static void assertField(JsonNode field, String name, String type, boolean nullable) {
        assertEquals(name, field.get("name").textValue());
        assertEquals(type, field.get("type").textValue());
        assertEquals(nullable, field.get("nullable").booleanValue());
    }

    private static ObjectNode aggregate(String function, String field) {
        return aggregateConfig(function, field);
    }

    private static ObjectNode aggregateConfig(String function, String field) {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("groupBy");
        ArrayNode aggregates = config.putArray("aggregates");
        ObjectNode aggregate = aggregates.addObject().put("name", "total").put("function", function);
        if (field != null) aggregate.put("field", field);
        return config;
    }

    private static ObjectNode sortKeys(String name) {
        ObjectNode config = JSON.createObjectNode();
        ArrayNode keys = config.putArray("keys");
        keys.addObject().put("field", name).put("direction", "DESC").put("nulls", "FIRST");
        return config;
    }

    private static ObjectNode dedupKeys(String name) {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("keys").add(name);
        config.put("keep", "FIRST");
        return config;
    }

    private static ObjectNode map(String source, String target) {
        ObjectNode config = JSON.createObjectNode();
        config.putArray("mappings").addObject().put("source", source).put("target", target);
        return config;
    }

    private static ObjectNode assertConfig() {
        ObjectNode config = JSON.createObjectNode();
        config.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id");
        return config;
    }

    private static ObjectNode qualityAssertConfig() {
        ObjectNode config = assertConfig();
        config.putObject("quality").put("action", "DROP");
        return config;
    }

    private static ObjectNode config(String kind) {
        switch (kind) {
            case "SORT": return sortKeys("id");
            case "DEDUP": return dedupKeys("id");
            case "GROUP_BY": return aggregateConfig("COUNT", null);
            case "MAP": return map("id", "id");
            case "ASSERT": return assertConfig();
            default: throw new AssertionError("Unsupported test transform");
        }
    }

    private static ObjectNode graph(String kind, ObjectNode config) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "file").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "CSV");
        ((ObjectNode) nodes.get(0).get("config")).set("fields", inputFields().deepCopy());
        nodes.addObject().put("id", "step0").put("kind", kind).set("config", config);
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "result");
        graph.putArray("edges").add(edge("e0", "file", "step0")).add(edge("e1", "step0", "sink"));
        return graph;
    }

    private static ObjectNode httpGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "http").put("kind", "HTTP_SOURCE").putObject("config")
                .put("url", "https://export.example/rows").put("format", "CSV").put("maxBytes", 8192)
                .putObject("retry").put("policyId", "http-status-retry-v1").put("maxRetries", 1);
        ((ObjectNode) nodes.get(0).get("config")).set("fields", inputFields().deepCopy());
        nodes.addObject().put("id", "step0").put("kind", "MAP").set("config", map("id", "id"));
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "result");
        graph.putArray("edges").add(edge("e0", "http", "step0")).add(edge("e1", "step0", "sink"));
        return graph;
    }

    private static void append(ObjectNode graph, String kind, ObjectNode config) {
        ArrayNode edges = (ArrayNode) graph.get("edges");
        String id = "step" + (graph.get("nodes").size() - 2);
        ((ObjectNode) edges.get(edges.size() - 1)).put("target", id);
        edges.add(edge("e" + edges.size(), id, "sink"));
        ((ArrayNode) graph.get("nodes")).addObject().put("id", id).put("kind", kind).set("config", config);
    }

    private static ObjectNode edge(String id, String source, String target) {
        return JSON.createObjectNode().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static ArrayNode inputFields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true)
                .put("precision", 20).put("scale", 4);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", true).put("maxLength", 64);
        fields.addObject().put("name", "payload").put("type", "BINARY").put("nullable", true).put("maxLength", 8);
        return fields;
    }

    private static void assertCode(String code, ObjectNode graph) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(graph));
        assertEquals(code, failure.getCode());
        assertNull(failure.getCause());
    }
}
