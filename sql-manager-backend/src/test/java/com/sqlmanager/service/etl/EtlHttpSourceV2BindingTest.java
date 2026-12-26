package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class EtlHttpSourceV2BindingTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ORIGIN = "https://api.example.test/";

    private static ObjectNode node() {
        ObjectNode node = JSON.createObjectNode().put("id", "read").put("kind", "HTTP_SOURCE");
        ObjectNode config = node.putObject("config").put("url", ORIGIN + "rows")
                .put("format", "JSON_ARRAY").put("maxBytes", 65536).put("maxPages", 4);
        config.putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        return node;
    }

    private static ObjectNode bind(ObjectNode node) {
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(null, null, null, null, new EtlHttpPolicy(ORIGIN));
        return compiler.inspectHttp(node).put("kind", "HTTP_SOURCE");
    }

    @Test void v7FreezesBodylessPostAndExplicitZeroIncludingNestedRecords() {
        ObjectNode source = node();
        ObjectNode config = (ObjectNode) source.get("config");
        config.put("method", "POST");
        EtlHttpSourceContract.validate(source, bind(source), EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
        config.put("requestBody", "{\"active\":true}").put("paginationMode", "OFFSET").put("startPage", 0)
                .put("pageSize", 10).put("recordsPath", "$.result.rows").put("authType", "API_KEY")
                .put("authHeader", "X-Api-Key").put("secretRef", "secret:global:demo");
        ObjectNode frozen = bind(source);
        EtlHttpSourceContract.validate(source, frozen, EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
        assertEquals(config.get("startPage"), frozen.get("startPage"));
        assertThrows(EtlGraphContract.ContractException.class, () ->
                EtlHttpSourceContract.validate(source, frozen, "http-chain-v1"));
        frozen.put("requestBody", "{}");
        assertThrows(EtlGraphContract.ContractException.class, () ->
                EtlHttpSourceContract.validate(source, frozen, EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"$"})
    void onlyCursorPaginationRequiresNestedRecords(String recordsPath) {
        ObjectNode source = node();
        ObjectNode config = (ObjectNode) source.get("config");
        if (recordsPath != null) config.put("recordsPath", recordsPath);
        config.put("paginationMode", "OFFSET");
        EtlHttpSourceContract.validate(source, bind(source), EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);

        config.put("paginationMode", "cursor").put("nextCursorPath", "meta.next");
        assertThrows(EtlGraphContract.ContractException.class, () -> bind(source));
        config.put("recordsPath", "$.data.items");
        ObjectNode frozen = bind(source);
        EtlHttpSourceContract.validate(source, frozen, EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
        assertEquals("$.data.items", frozen.path("recordsPath").asText());
    }

    static ObjectNode cursorSnapshot() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes").add(node());
        ((ObjectNode) nodes.at("/0/config")).put("paginationMode", "CURSOR")
                .put("recordsPath", "rows").put("nextCursorPath", "meta.next");
        nodes.addObject().put("id", "write").put("kind", "HTTP_SINK").putObject("config")
                .put("url", "https://sink.example.test/webhook").put("method", "POST");
        graph.putArray("edges").addObject().put("id", "edge").put("source", "read").put("sourcePort", "out")
                .put("target", "write").put("targetPort", "in");
        ObjectNode definition = EtlDagContract.validate(graph);
        ObjectNode plan = EtlDagPlanner.compile(definition);
        ObjectNode source = bind((ObjectNode) definition.at("/nodes/0"));
        plan.putArray("sources").add(source);
        ObjectNode sink = (ObjectNode) plan.at("/sinks/0");
        ObjectNode config = (ObjectNode) definition.at("/nodes/1/config");
        String target = EtlRouteOutboundContract.targetKey("HTTP_SINK", config);
        sink.put("targetKey", target).set("config", config);
        sink.set("mappings", EtlChainPlanner.identityMappings(sink.get("outputFields")));
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
        snapshot.set("definition", definition);
        snapshot.set("plan", plan);
        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(target);
        return snapshot;
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"$"})
    void legacyRootCursorCanOnlyBeReadWithItsOriginalBinding(String recordsPath) {
        ObjectNode snapshot = cursorSnapshot();
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        ObjectNode source = (ObjectNode) snapshot.at("/plan/sources/0");
        EtlDagPlanner.validateSnapshot(snapshot);

        // A previously published cursor could point to the root. Keep the exact legacy shape.
        ObjectNode original = (ObjectNode) definition.at("/nodes/0/config");
        for (ObjectNode binding : new ObjectNode[]{original, source}) {
            if (recordsPath == null) binding.remove("recordsPath");
            else binding.put("recordsPath", recordsPath);
        }
        EtlDagPlanner.validateSnapshot(snapshot, null, EtlDagContract.Validation.HISTORY_READ);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(definition));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        source.put("recordsPath", "different");
        assertThrows(EtlGraphContract.ContractException.class, () ->
                EtlDagPlanner.validateSnapshot(snapshot, null, EtlDagContract.Validation.HISTORY_READ));
    }

    @ParameterizedTest @ValueSource(ints = {1, 2})
    void linearGraphsRejectV2BeforePublication(int protocol) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", protocol);
        ArrayNode nodes = graph.putArray("nodes").add(node());
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings")
                .addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "items");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read").put("sourcePort", "out")
                .put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out")
                .put("target", "sink").put("targetPort", "in");
        EtlGraphContract.validate(graph);
        ((ObjectNode) nodes.at("/0/config")).put("recordsPath", "data.items");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(graph));
    }

    @ParameterizedTest @ValueSource(strings = {"{\"method\":\"GET\",\"requestBody\":\"{}\"}",
            "{\"method\":\"POST\",\"format\":\"CSV\"}", "{\"recordsPath\":\"$.items[0]\"}",
            "{\"paginationMode\":\"CURSOR\"}", "{\"paginationMode\":\"OFFSET\",\"cursorParam\":\"cursor\"}",
            "{\"pageSize\":10}", "{\"authType\":\"OAUTH2\"}", "{\"authType\":\"API_KEY_QUERY\"}",
            "{\"authType\":\"BEARER\",\"authHeader\":\"X-Custom\"}",
            "{\"authType\":\"API_KEY\",\"authHeader\":\"Host\"}"})
    void rejectsUnsupportedOrIgnoredOptions(String extras) throws Exception {
        ObjectNode source = node();
        ((ObjectNode) source.get("config")).setAll((ObjectNode) JSON.readTree(extras));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileSchema.validateHttpConfig(source.get("config")));
    }

    @ParameterizedTest @ValueSource(strings = {"not json", "{}{}", "{\"a\":1,\"a\":2}",
            "{\"filters\":[{\"access_token\":\"fixture\"}]}", "{\"authorization\":\"fixture\"}"})
    void postBodyIsValidatedWithoutLeakingIt(String body) {
        ObjectNode source = node();
        ((ObjectNode) source.get("config")).put("method", "POST").put("requestBody", body);
        Exception failure = assertThrows(EtlGraphContract.ContractException.class, () -> bind(source));
        assertFalse(failure.getMessage().contains(body));
    }

    @Test void authenticatedExecutionRequiresAReference() {
        ObjectNode source = node();
        ((ObjectNode) source.get("config")).put("authType", "BASIC");
        assertThrows(EtlGraphContract.ContractException.class, () ->
                EtlHttpSourceContract.validate(source, bind(source), EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY));
    }
}
