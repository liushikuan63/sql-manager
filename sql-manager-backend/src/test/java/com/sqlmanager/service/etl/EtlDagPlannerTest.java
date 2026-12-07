package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EtlDagPlannerTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @Test void multipleSourcesCompileThroughExplicitUnionWithStableTopologyAndOrderedTypedFields() {
        ObjectNode graph = graph();
        ObjectNode before = graph.deepCopy();
        ObjectNode compiled = EtlDagPlanner.compile(graph);
        assertEquals(before, graph);
        assertEquals(Arrays.asList("merge", "project"), Arrays.asList(
                compiled.at("/steps/0/nodeId").asText(), compiled.at("/steps/1/nodeId").asText()));
        assertEquals("row_id", compiled.at("/outputFields/0/name").asText());
        assertEquals("DECIMAL", compiled.at("/outputFields/1/type").asText());
        assertEquals(18, compiled.at("/outputFields/1/precision").asInt());
        assertEquals(4, compiled.at("/outputFields/1/scale").asInt());
        assertEquals(EtlDagContract.validate(graph), EtlGraphContract.validate(graph));
    }

    @Test void fanoutIsAllowedOnlyWithExplicitRecombinationAndExactSchemas() {
        ObjectNode graph = graph();
        ArrayNode nodes = (ArrayNode) graph.get("nodes");
        nodes.remove(2);
        ObjectNode project = ((ObjectNode) nodes.remove(1));
        nodes.add(project.deepCopy().put("id", "left"));
        nodes.add(project.deepCopy().put("id", "right"));
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "left", "in"); edge(edges, "b", "read_a", "right", "in");
        edge(edges, "c", "left", "merge", "in0"); edge(edges, "d", "right", "merge", "in1"); edge(edges, "e", "merge", "write", "in");
        ObjectNode compiled = EtlDagPlanner.compile(graph);
        assertEquals(3, compiled.get("steps").size());
        assertEquals("row_id", compiled.at("/outputFields/0/name").asText());
    }

    @TestFactory Stream<DynamicTest> rejectsCyclesDanglingNodesImplicitMergesAndUnsupportedShapes() {
        List<Consumer<ObjectNode>> changes = Arrays.asList(
                g -> g.put("protocolVersion", 1),
                g -> object(g, "/edges/0").put("targetPort", "in2"),
                g -> object(g, "/edges/1").put("targetPort", "in0"),
                g -> object(g, "/edges/0").put("sourcePort", "out1"),
                g -> object(g, "/edges/1").put("source", "read_a"),
                g -> object(g, "/edges/1").put("id", "a"),
                g -> object(g, "/edges/2").put("target", "merge"),
                g -> object(g, "/edges/3").put("target", "read_a"),
                g -> object(g, "/nodes/3/config").put("distinct", true),
                g -> object(g, "/nodes/2").put("kind", "HTTP_SOURCE"),
                g -> object(g, "/nodes/2").put("kind", "JDBC_SOURCE"),
                g -> object(g, "/nodes/2").put("id", "read_a"),
                g -> ((ArrayNode) g.get("edges")).remove(1),
                g -> ((ArrayNode) g.get("nodes")).add(object(g, "/nodes/0").deepCopy().put("id", "other_sink")),
                g -> ((ArrayNode) g.get("nodes")).add(object(g, "/nodes/1").deepCopy().put("id", "dangling")));
        return IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("topology_" + i, () -> {
            ObjectNode graph = graph(); changes.get(i).accept(graph);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(graph));
        }));
    }

    @TestFactory Stream<DynamicTest> unionRequiresExactFieldOrderTypeNullabilityPrecisionAndScale() {
        List<Consumer<ObjectNode>> changes = Arrays.asList(
                f -> f.put("name", "different"), f -> f.put("type", "STRING").put("maxLength", 20),
                f -> f.put("nullable", false), f -> f.put("precision", 19), f -> f.put("scale", 3));
        return IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("schema_" + i, () -> {
            ObjectNode graph = graph(); changes.get(i).accept(object(graph, "/nodes/2/config/fields/1"));
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(graph));
        }));
    }

    @Test void snapshotSurvivesPersistedIntegerWidthsAndRejectsUnboundedPayloads() throws Exception {
        ObjectNode snapshot = snapshot();
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot));
        JsonNode persisted = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readTree(snapshot.toString());
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(persisted));
        object(snapshot, "/definition/nodes/1/config").put("padding", String.join("", java.util.Collections.nCopies(1048577, "x")));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
    }

    @TestFactory Stream<DynamicTest> snapshotsIndependentlyBindInputsTopologySchemasBudgetsAndReservations() {
        List<Consumer<ObjectNode>> changes = Arrays.asList(
                s -> s.put("capabilityVersion", "file-chain-v1"), s -> s.put("extra", true),
                s -> object(s, "/plan/steps/0/outputFields/0").put("nullable", true),
                s -> object(s, "/plan/steps/1/config/mappings/0").put("source", "amount"),
                s -> object(s, "/plan/outputFields/0").put("name", "changed"),
                s -> object(s, "/plan/mappings/0").put("source", "id"),
                s -> object(s, "/plan/sources/0").put("nodeId", "read_b"),
                s -> object(s, "/plan/sources/1").put("sizeBytes", 0),
                s -> object(s, "/plan/sources/1").put("sha256", "F"),
                s -> object(s, "/plan/sources/1").put("storageIdentity", "F"),
                s -> object(s, "/plan/sources/1").put("format", "JSONL"),
                s -> object(s, "/plan/sources/1").put("root", "/private"),
                s -> object(s, "/plan/sink").put("connectionId", 99),
                s -> object(s, "/plan/budgets").put("maxRows", 1),
                s -> object(s, "/connections/0").put("credentialRef", "datasource:1"),
                s -> object(s, "/connections/0").put("configurationHash", repeat('e')),
                s -> ((ArrayNode) s.get("targetKeys")).removeAll());
        return IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("snapshot_" + i, () -> {
            ObjectNode snapshot = snapshot(); changes.get(i).accept(snapshot);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        }));
    }

    @Test void stringStagesPreserveFrozenSchemaAndRequireTheNewCapability() {
        ObjectNode graph = graph();
        for (JsonNode node : graph.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").asText())) {
                ((ArrayNode) node.at("/config/fields")).addObject().put("name", "名称").put("type", "STRING")
                        .put("nullable", true).put("maxLength", 50);
            }
        }
        ObjectNode normalize = ((ArrayNode) graph.get("nodes")).addObject().put("id", "normalize").put("kind", "STRING");
        normalize.putObject("config").putArray("fields").addObject().put("name", "名称").put("action", "TRIM");
        object(graph, "/edges/2").put("target", "normalize");
        edge((ArrayNode) graph.get("edges"), "normalized", "normalize", "project", "in");
        ObjectNode compiled = EtlDagPlanner.compile(graph);
        assertEquals("STRING", compiled.at("/steps/1/kind").asText());
        assertEquals(compiled.at("/steps/1/inputFields"), compiled.at("/steps/1/outputFields"));
        assertEquals("file-dag-v2", EtlDagPlanner.capability(graph));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.validate(graph));
        object(normalize, "/config/fields/0").put("name", "id");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(graph));
        object(normalize, "/config/fields/0").put("name", "名稱");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.compile(graph));
        ObjectNode snapshot = snapshot();
        snapshot.put("capabilityVersion", "file-dag-v2");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
    }

    @Test void stringConfigRejectsUnknownActionsPropertiesDuplicatesAndEmptyFields() {
        for (String action : Arrays.asList("SCRIPT", "trim", "")) {
            ObjectNode config = JSON.objectNode();
            config.putArray("fields").addObject().put("name", "value").put("action", action);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.config("STRING", config));
        }
        ObjectNode config = JSON.objectNode();
        ArrayNode fields = config.putArray("fields");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.config("STRING", config));
        fields.addObject().put("name", "value").put("action", "UPPER");
        assertDoesNotThrow(() -> EtlChainContract.config("STRING", config));
        fields.addObject().put("name", "value").put("action", "LOWER");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.config("STRING", config));
        fields.remove(1);
        object(config, "/fields/0").put("expression", "not-supported");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainContract.config("STRING", config));
    }

    private static ObjectNode snapshot() {
        ObjectNode graph = EtlDagContract.validate(graph());
        ObjectNode compiled = EtlDagPlanner.compile(graph);
        ObjectNode snapshot = JSON.objectNode().put("protocolVersion", 2).put("capabilityVersion", "file-dag-v1");
        snapshot.set("definition", graph);
        ObjectNode plan = snapshot.putObject("plan");
        ArrayNode sources = plan.putArray("sources");
        for (String id : Arrays.asList("read_a", "read_b")) {
            ObjectNode frozen = sources.addObject().put("nodeId", id).put("assetId", "00000000-0000-8000-8000-000000000001")
                    .put("sizeBytes", 100).put("sha256", repeat('a')).put("storageIdentity", repeat('b')).put("format", "JSON_ARRAY");
            frozen.set("fields", object(graph, "/nodes/2/config").get("fields").deepCopy());
        }
        ObjectNode sink = plan.putObject("sink").put("nodeId", "write").put("connectionId", 2).put("configurationHash", repeat('c'))
                .put("dialect", "POSTGRESQL").put("catalog", "warehouse").put("schema", "public").put("table", "output_rows")
                .put("tableIdentity", repeat('d')).put("serverIdentity", repeat('e')).put("driverName", "PostgreSQL JDBC Driver")
                .put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        sink.putArray("columns"); sink.putArray("primaryKeys");
        plan.set("steps", compiled.get("steps")); plan.set("outputFields", compiled.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(compiled.get("outputFields")));
        plan.set("budgets", object(graph, "/nodes/0/config").deepCopy());
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", repeat('c')).put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(repeat('d'));
        return snapshot;
    }

    private static ObjectNode graph() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode mappings = nodes.addObject().put("id", "project").put("kind", "MAP").putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "row_id"); mappings.addObject().put("source", "amount").put("target", "total");
        ObjectNode source = nodes.addObject().put("id", "read_b").put("kind", "FILE_SOURCE");
        ArrayNode fields = source.putObject("config").put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY").putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 18).put("scale", 4);
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        nodes.add(source.deepCopy().put("id", "read_a"));
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "merge", "in0"); edge(edges, "b", "read_b", "merge", "in1");
        edge(edges, "c", "merge", "project", "in"); edge(edges, "d", "project", "write", "in");
        return graph;
    }

    private static String repeat(char value) { char[] chars = new char[64]; Arrays.fill(chars, value); return new String(chars); }
    private static ObjectNode object(JsonNode root, String pointer) { return (ObjectNode) root.at(pointer); }
    private static void edge(ArrayNode edges, String id, String from, String to, String port) {
        edges.addObject().put("id", id).put("source", from).put("sourcePort", "out").put("target", to).put("targetPort", port);
    }
}
