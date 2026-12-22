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

    @Test void appliesRecognizesTwoJdbcSinksWithoutAnyMergeNode() {
        ObjectNode graph = multiSinkGraph();
        assertTrue(EtlDagContract.applies(graph));
        assertFalse(EtlDagContract.applies(singleSinkGraph()), "one sink is a plain chain");
        assertEquals("file-dag-v6", EtlDagPlanner.capability(graph));
        assertTrue(EtlDagPlanner.supports("file-dag-v6"));
    }

    @Test void twoToFourSinksOnOneDatabaseConstituteTheMinimalV6Graph() {
        ObjectNode graph = multiSinkGraph();
        assertDoesNotThrow(() -> EtlDagContract.validate(graph));
        assertEquals("file-dag-v6", EtlDagPlanner.capability(graph));
        ObjectNode three = multiSinkGraph();
        ArrayNode nodes = (ArrayNode) three.get("nodes");
        ObjectNode third = (ObjectNode) nodes.get(2).deepCopy();
        third.put("id", "write_c");
        ((ObjectNode) third.get("config")).put("table", "out_c");
        nodes.add(third);
        edge((ArrayNode) three.get("edges"), "d", "project", "write_c", "in");
        assertDoesNotThrow(() -> EtlDagContract.validate(three));
    }

    @Test void sinkCountOutsideOneToFourIsAnInvalidGraph() {
        ObjectNode none = noSinkGraph();
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(none)).getCode());
        ObjectNode five = multiSinkGraph();
        ArrayNode nodes = (ArrayNode) five.get("nodes");
        ArrayNode edges = (ArrayNode) five.get("edges");
        for (String suffix : Arrays.asList("c", "d", "e")) {
            ObjectNode extra = (ObjectNode) nodes.get(2).deepCopy();
            extra.put("id", "write_" + suffix);
            ((ObjectNode) extra.get("config")).put("table", "out_" + suffix);
            nodes.add(extra);
            edge(edges, "edge_" + suffix, "project", "write_" + suffix, "in");
        }
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(five)).getCode());
    }

    @Test void everySinkStillTakesExactlyOneInputAndNoOutput() {
        ObjectNode extraInput = multiSinkGraph();
        edge((ArrayNode) extraInput.get("edges"), "d", "read_a", "write_a", "in");
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(extraInput)).getCode());
        ObjectNode extraOutput = multiSinkGraph();
        edge((ArrayNode) extraOutput.get("edges"), "e", "write_a", "write_b", "in");
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(extraOutput)).getCode());
    }

    @Test void v6RequiresOneDatabaseAndDistinctTablesAndForbidsSubflow() {
        ObjectNode cross = multiSinkGraph();
        ((ObjectNode) cross.at("/nodes/3/config")).put("dataSourceId", 3);
        assertEquals("ETL_MULTI_SINK_CROSS_DATABASE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(cross)).getCode());
        ObjectNode duplicate = multiSinkGraph();
        ((ObjectNode) duplicate.at("/nodes/3/config")).put("table", "out_a");
        assertEquals("ETL_MULTI_SINK_DUPLICATE_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(duplicate)).getCode());
        ObjectNode subflow = multiSinkGraph();
        ((ObjectNode) subflow.at("/nodes/1")).put("kind", "SUBFLOW");
        assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(subflow)).getCode());
    }

    @Test void singleSinkLegacyGraphsKeepTheirV1ToV5Behaviour() {
        assertEquals("ETL_INVALID_GRAPH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(plainV1Graph())).getCode());
        assertEquals("file-dag-v3", EtlDagPlanner.capability(lookupGraph()));
        assertEquals("file-dag-v4", EtlDagPlanner.capability(joinGraph()));
        assertEquals("file-dag-v5", EtlDagPlanner.capability(subflowGraph()));
        ObjectNode single = singleSinkGraph();
        assertEquals("file-dag-v1", EtlDagPlanner.capability(single));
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

    @Test void legacyStateStillRequiresAnExclusiveSourceAndDistinctPaths() {
        for (boolean lookup : new boolean[]{false, true}) {
            ObjectNode graph = lookup ? lookupGraph() : joinGraph();
            String code = lookup ? "ETL_LOOKUP_INVALID" : "ETL_JOIN_INVALID";
            String from = lookup ? "lk_src" : "right_src";
            ((ArrayNode) graph.get("nodes")).addObject().put("id", "map").put("kind", "MAP").putObject("config")
                    .putArray("mappings").addObject().put("source", "uid").put("target", "uid");
            edge((ArrayNode) graph.get("edges"), "d", from, "map", "in");
            ((ObjectNode) graph.at("/edges/1")).put("source", "map");
            assertEquals(code, assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlDagContract.validate(graph)).getCode());
            ((ObjectNode) graph.at("/edges/1")).put("source", from);
            ((ObjectNode) graph.at("/edges/0")).put("source", "map");
            ((ObjectNode) graph.at("/edges/3")).put("source", "src");
            assertDoesNotThrow(() -> EtlDagContract.validate(graph));
            ((ObjectNode) graph.at("/edges/0")).put("source", from);
            assertEquals("ETL_DUPLICATE_EDGE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlDagContract.validate(graph)).getCode());
        }
    }

    @Test void v7DoesNotSilentlyIgnoreIncrementalOrNonInsertSettings() {
        ObjectNode graph = multiSinkGraph();
        ObjectNode node = (ObjectNode) graph.at("/nodes/0");
        ObjectNode source = node.put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        source.put("watermarkMode", "").putArray("watermarkColumns");
        assertEquals("file-dag-v7", EtlDagPlanner.capability(EtlGraphContract.validate(graph)));
        source.put("watermarkMode", "APPEND_ONLY");
        assertEquals("ETL_WATERMARK_KEY_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(graph)).getCode());
        source.remove("watermarkMode");
        source.withArray("watermarkColumns").add("id");
        assertEquals("ETL_WATERMARK_KEY_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(graph)).getCode());
        source.remove("watermarkColumns");
        source.put("deleteFlagColumn", "deleted");
        assertEquals("ETL_WRITE_MODE_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlGraphContract.validate(graph)).getCode());
        source.remove("deleteFlagColumn");
        for (String mode : Arrays.asList("DELETE_MARKED", "UPSERT")) {
            ((ObjectNode) graph.at("/nodes/3/config")).put("writeMode", mode);
            assertEquals("ETL_WRITE_MODE_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlGraphContract.validate(graph)).getCode());
        }
    }

    private static ObjectNode noSinkGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        for (String id : Arrays.asList("p1", "p2", "p3")) {
            nodes.addObject().put("id", id).put("kind", "MAP").putObject("config")
                    .putArray("mappings").addObject().put("source", "id").put("target", "id");
        }
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "p1", "in");
        edge(edges, "b", "p1", "p2", "in");
        edge(edges, "c", "p2", "p3", "in");
        return graph;
    }

    /** read_a -> project -> write_a and write_b: four nodes, three edges, no merge node. */
    private static ObjectNode multiSinkGraph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "CSV")
                .set("fields", fields("id", "INT64"));
        nodes.addObject().put("id", "project").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "write_a").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out_a");
        nodes.addObject().put("id", "write_b").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "out_b");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "project", "in");
        edge(edges, "b", "project", "write_a", "in");
        edge(edges, "c", "project", "write_b", "in");
        return graph;
    }

    private static ObjectNode singleSinkGraph() {
        ObjectNode graph = multiSinkGraph();
        ((ArrayNode) graph.get("nodes")).remove(3);
        ((ArrayNode) graph.get("edges")).remove(2);
        return graph;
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
