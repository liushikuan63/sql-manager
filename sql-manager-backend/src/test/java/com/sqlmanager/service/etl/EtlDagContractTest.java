package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class EtlDagContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void appliesRecognizesUnionLookupJoinAndSubflow() {
        assertTrue(EtlDagContract.applies(definition("UNION_ALL")));
        assertTrue(EtlDagContract.applies(definition("LOOKUP")));
        assertTrue(EtlDagContract.applies(definition("JOIN")));
        assertTrue(EtlDagContract.applies(definition("SUBFLOW")));
        assertFalse(EtlDagContract.applies(definition("MAP")));
        assertFalse(EtlDagContract.applies(null));
    }

    @Test void subflowGraphWithoutUnionAllPassesAndRoutesToTheSubflowValidator() {
        ObjectNode graph = subflowGraph();
        assertDoesNotThrow(() -> EtlDagContract.validate(graph));
        assertEquals("file-dag-v5", EtlDagPlanner.capability(graph));
        assertEquals(EtlDagContract.validate(graph.deepCopy()), EtlGraphContract.validate(graph.deepCopy()));
    }

    @Test void subflowConfigIsRejectedByTheLinearChainContract() {
        ObjectNode graph = subflowGraph();
        assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainContract.validate(graph)).getCode());
    }

    @Test void subflowConfigUsesItsOwnContractCodeAndNotAChainCode() {
        ObjectNode graph = subflowGraph();
        ((ObjectNode) graph.at("/nodes/2/config")).put("extra", true);
        assertEquals("ETL_SUBFLOW_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(graph)).getCode());
    }

    @Test void lookupGraphWithoutUnionAllPassesAndPlainV1GraphStillRequiresIt() {
        ObjectNode lookup = lookupGraph();
        assertDoesNotThrow(() -> EtlDagContract.validate(lookup));
        assertEquals("file-dag-v3", EtlDagPlanner.capability(lookup));

        ObjectNode plain = plainV1Graph();
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(plain)).getCode());
    }

    @Test void joinGraphWithoutUnionAllPasses() {
        ObjectNode join = joinGraph();
        assertDoesNotThrow(() -> EtlDagContract.validate(join));
        assertEquals("file-dag-v4", EtlDagPlanner.capability(join));
    }

    @Test void graphValidationRoutesNewKindsToTheDagContract() {
        ObjectNode lookup = lookupGraph();
        assertEquals(EtlDagContract.validate(lookup.deepCopy()), EtlGraphContract.validate(lookup.deepCopy()));
        ObjectNode join = joinGraph();
        assertEquals(EtlDagContract.validate(join.deepCopy()), EtlGraphContract.validate(join.deepCopy()));
    }

    @Test void linearChainValidationStillRejectsLookupAndJoin() {
        for (String kind : Arrays.asList("LOOKUP", "JOIN")) {
            ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
            ArrayNode nodes = graph.putArray("nodes");
            nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE").putObject("config")
                    .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                    .set("fields", fields("id", "INT64"));
            nodes.addObject().put("id", "node").put("kind", kind).putObject("config");
            nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                    .put("dataSourceId", 2).put("schema", "public").put("table", "out");
            ArrayNode edges = graph.putArray("edges");
            edge(edges, "a", "src", "node", "in");
            edge(edges, "b", "node", "sink", "in");
            assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlChainContract.validate(graph)).getCode());
        }
    }

    /** FILE_SOURCE -> MAP -> SUBFLOW -> JDBC_SINK, the smallest legal v5 outer graph. */
    private static ObjectNode subflowGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        ArrayNode mappings = nodes.addObject().put("id", "project").put("kind", "MAP")
                .putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "id");
        ObjectNode config = nodes.addObject().put("id", "sub").put("kind", "SUBFLOW").putObject("config")
                .put("flowId", "0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11").put("versionNo", 3);
        config.putArray("inputMap").addObject().put("outer", "id").put("inner", "uid");
        config.putArray("outputMap").addObject().put("inner", "uid").put("outer", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "src", "project", "in");
        edge(edges, "b", "project", "sub", "in");
        edge(edges, "c", "sub", "sink", "in");
        return graph;
    }

    private static ObjectNode definition(String kind) {
        ObjectNode definition = JSON.createObjectNode();
        definition.putArray("nodes").addObject().put("id", "n").put("kind", kind).putObject("config");
        return definition;
    }

    private static ObjectNode lookupGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        nodes.addObject().put("id", "lk_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "CSV")
                .set("fields", fields("uid", "INT64"));
        ObjectNode lookup = nodes.addObject().put("id", "lk").put("kind", "LOOKUP");
        ObjectNode config = lookup.putObject("config");
        config.putArray("match").addObject().put("main", "id").put("lookup", "uid");
        config.putArray("project").addObject().put("lookup", "uid").put("as", "user_id");
        config.put("onMissing", "NULL");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "src", "lk", "main");
        edge(edges, "b", "lk_src", "lk", "lookup");
        edge(edges, "c", "lk", "sink", "in");
        return graph;
    }

    private static ObjectNode joinGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        nodes.addObject().put("id", "right_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000003").put("format", "CSV")
                .set("fields", fields("uid", "INT64"));
        ObjectNode join = nodes.addObject().put("id", "jn").put("kind", "JOIN");
        ObjectNode config = join.putObject("config").put("type", "INNER");
        config.putArray("keys").addObject().put("left", "id").put("right", "uid");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "src", "jn", "left");
        edge(edges, "b", "right_src", "jn", "right");
        edge(edges, "c", "jn", "sink", "in");
        return graph;
    }

    /** Four nodes and three edges, but no UNION_ALL/LOOKUP/JOIN, so the legacy v1 rule still applies. */
    private static ObjectNode plainV1Graph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        nodes.addObject().put("id", "map2").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "src", "map2", "in");
        edge(edges, "b", "map2", "map", "in");
        edge(edges, "c", "map", "sink", "in");
        return graph;
    }

    private static ArrayNode fields(String name, String type) {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", name).put("type", type).put("nullable", false);
        return fields;
    }

    private static void edge(ArrayNode edges, String id, String source, String target, String port) {
        edges.addObject().put("id", id).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", port);
    }
}
