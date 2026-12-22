package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercises the publication compiler, with only the input asset metadata supplied locally. */
class EtlDagTransformContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";

    @Test
    void routeAllowsBufferedStagesAndFreezesThemInDependencyOrder() {
        ObjectNode graph = graph();
        ArrayNode nodes = graph.withArray("nodes");
        node(nodes, "a_unique", "DEDUP").put("keep", "FIRST").putArray("keys").add("id");
        node(nodes, "z_order", "SORT").putArray("keys").addObject()
                .put("field", "rank").put("direction", "ASC").put("nulls", "LAST");
        edge(graph, "src", "out", "z_order");
        edge(graph, "z_order", "out", "a_unique");
        edge(graph, "a_unique", "out", "route");

        ObjectNode snapshot = compiler().compile(graph);
        assertEquals("file-dag-v7", snapshot.path("capabilityVersion").asText());
        assertEquals("z_order", snapshot.at("/plan/steps/0/nodeId").asText());
        assertEquals("a_unique", snapshot.at("/plan/steps/1/nodeId").asText());
        assertEquals("route", snapshot.at("/plan/steps/2/nodeId").asText());
        assertEquals(2, snapshot.at("/plan/sinks").size());
        EtlDagPlanner.validateSnapshot(snapshot);

        ((ObjectNode) snapshot.at("/plan/steps/1")).put("nodeId", "z_order");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
    }

    @Test
    void wildcardCannotPublishIntoAnExplicitScalarOrAnExistingNumericColumn() {
        EtlJdbcCompiler compiler = compiler();
        for (String path : new String[]{"items[*].id", "$[ * ][0]", "$.items[*]"}) {
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> compiler.compile(extract(path, "selected", "BOOLEAN")), path);
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> compiler.compile(extract(path, "rank", "STRING")), path);
        }
    }

    @Test
    void invalidProjectionSuffixesFailBeforePublicationEvenWhenTheArrayWouldBeEmpty() {
        EtlJdbcCompiler compiler = compiler();
        for (String path : new String[]{"items[*].", "items[*]..id", "items[*]id", "items[*][bad]",
                "items[*].v[-1]", "items[*].v[2147483648]", "items[*].*"}) {
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> compiler.compile(extract(path, "selected", "STRING")), path);
        }
    }

    @Test
    void wildcardDefaultsToStringAndIndexedScalarSnapshotsStillValidate() {
        EtlJdbcCompiler compiler = compiler();
        for (ObjectNode graph : new ObjectNode[]{extract("items[*].id", "selected", null),
                extract("$.items[*].nested[ * ][0].name", "selected", "STRING"),
                extract("items[0].id", "selected", "INT64")}) {
            JsonNode rule = graph.at("/nodes/4/config/extractions/0");
            ObjectNode snapshot = compiler.compile(graph);
            assertEquals(rule.path("type").asText("STRING"), snapshot.at("/plan/steps/0/outputFields/3/type").asText());
            EtlDagPlanner.validateSnapshot(snapshot);
        }
    }

    @Test
    void laterRuleCanReadAnEarlierProjectionButCannotReferenceAFutureColumn() {
        ObjectNode graph = extract("items[*].id", "ids", null);
        ((ArrayNode) graph.at("/nodes/0/config/fields")).addObject()
                .put("name", "doc").put("type", "STRING").put("nullable", false).put("maxLength", 1024);
        ObjectNode config = (ObjectNode) graph.at("/nodes/4/config");
        config.put("sourceField", "doc");
        ArrayNode rules = config.withArray("extractions");
        rules.addObject().put("sourceField", "ids").put("path", "$[0]")
                .put("targetField", "first").put("type", "INT64");
        EtlJdbcCompiler compiler = compiler();
        ObjectNode snapshot = compiler.compile(graph);
        EtlDagPlanner.validateSnapshot(snapshot);
        JsonNode step = snapshot.at("/plan/steps/0");
        assertEquals("ids", step.at("/outputFields/4/name").asText());
        assertEquals("STRING", step.at("/outputFields/4/type").asText());
        assertEquals("first", step.at("/outputFields/5/name").asText());
        assertEquals("INT64", step.at("/outputFields/5/type").asText());
        assertEquals("ids", step.at("/config/extractions/1/sourceField").asText());
        rules.add(rules.remove(0));
        assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(graph));
    }

    private static ObjectNode extract(String path, String target, String type) {
        ObjectNode graph = graph();
        ObjectNode rule = node(graph.withArray("nodes"), "pick", "JSON_EXTRACT").put("sourceField", "tag")
                .putArray("extractions").addObject().put("path", path).put("targetField", target);
        if (type != null) rule.put("type", type);
        edge(graph, "src", "out", "pick");
        edge(graph, "pick", "out", "route");
        return graph;
    }

    private static ObjectNode graph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ArrayNode fields = node(nodes, "src", "FILE_SOURCE").put("assetId", ASSET).put("format", "CSV").putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "rank").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "tag").put("type", "STRING").put("nullable", false).put("maxLength", 128);
        node(nodes, "route", "ROUTE").put("matchMode", "FIRST_MATCH").put("defaultPort", "default")
                .putArray("cases").addObject().put("port", "case_0").put("label", "VIP")
                .putObject("predicate").put("op", "EQ").put("field", "tag").put("value", "vip");
        node(nodes, "sink_b", "HTTP_SINK").put("url", "https://example.invalid/sink_b");
        node(nodes, "sink_a", "HTTP_SINK").put("url", "https://example.invalid/sink_a");
        edge(graph, "route", "case_0", "sink_a");
        edge(graph, "route", "default", "sink_b");
        return graph;
    }

    private static ObjectNode node(ArrayNode nodes, String id, String kind) {
        return nodes.addObject().put("id", id).put("kind", kind).putObject("config");
    }

    private static void edge(ObjectNode graph, String from, String port, String to) {
        ArrayNode edges = graph.withArray("edges");
        edges.addObject().put("id", "e" + edges.size()).put("source", from).put("sourcePort", port)
                .put("target", to).put("targetPort", "in");
    }

    private static EtlJdbcCompiler compiler() {
        EtlFileStore files = mock(EtlFileStore.class);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("assetId", ASSET);
        metadata.put("sizeBytes", 80L);
        metadata.put("sha256", EtlJdbcCompiler.hash("input"));
        metadata.put("storageIdentity", EtlJdbcCompiler.hash("store"));
        when(files.inspect(ASSET)).thenReturn(metadata);
        return new EtlJdbcCompiler(null, null, TestExecutionGate.ready(), files, new EtlHttpPolicy(""));
    }
}
