package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    @Test void lookupAndJoinStepsCarryBothSideFieldsAndDerivedOutputSchemas() {
        ObjectNode lookupGraph = lookupGraph();
        ObjectNode lookup = EtlDagPlanner.compile(lookupGraph);
        assertEquals(1, lookup.get("steps").size());
        ObjectNode lookupStep = (ObjectNode) lookup.get("steps").get(0);
        assertEquals(new java.util.HashSet<>(Arrays.asList("nodeId", "kind", "config", "inputFields", "lookupFields", "outputFields")),
                new java.util.HashSet<>(fieldNames(lookupStep)));
        assertEquals("lk", lookupStep.get("nodeId").textValue());
        assertEquals("LOOKUP", lookupStep.get("kind").textValue());
        assertEquals(mainFields(), lookupStep.get("inputFields"));
        assertEquals(lookupFields(), lookupStep.get("lookupFields"));
        assertEquals(Arrays.asList("id", "name", "user_name", "user_level"), names(lookupStep.get("outputFields")));
        assertTrue(lookupStep.at("/outputFields/2/nullable").booleanValue());
        assertTrue(lookupStep.at("/outputFields/3/nullable").booleanValue());
        assertEquals("file-dag-v3", EtlDagPlanner.capability(lookupGraph));

        ObjectNode joinGraph = joinGraph();
        ObjectNode join = EtlDagPlanner.compile(joinGraph);
        ObjectNode joinStep = (ObjectNode) join.get("steps").get(0);
        assertEquals(new java.util.HashSet<>(Arrays.asList("nodeId", "kind", "config", "inputFields", "rightFields", "outputFields")),
                new java.util.HashSet<>(fieldNames(joinStep)));
        assertEquals("jn", joinStep.get("nodeId").textValue());
        assertEquals("JOIN", joinStep.get("kind").textValue());
        assertEquals(leftFields(), joinStep.get("inputFields"));
        assertEquals(rightFields(), joinStep.get("rightFields"));
        assertEquals(Arrays.asList("id", "dept", "user_name"), names(joinStep.get("outputFields")));
        assertTrue(joinStep.at("/outputFields/2/nullable").booleanValue());
        assertEquals("file-dag-v4", EtlDagPlanner.capability(joinGraph));
    }

    @Test void capabilityDerivationUsesTheStrongestNewKind() {
        ObjectNode base = graph();
        assertEquals("file-dag-v1", EtlDagPlanner.capability(base));
        ObjectNode stringGraph = base.deepCopy();
        ((ArrayNode) stringGraph.get("nodes")).addObject().put("id", "trim").put("kind", "STRING")
                .putObject("config").putArray("fields").addObject().put("name", "id").put("action", "TRIM");
        assertEquals("file-dag-v2", EtlDagPlanner.capability(stringGraph));
        ObjectNode lookup = lookupGraph();
        assertEquals("file-dag-v3", EtlDagPlanner.capability(lookup));
        ObjectNode lookupWithString = lookup.deepCopy();
        ((ArrayNode) lookupWithString.get("nodes")).addObject().put("id", "trim").put("kind", "STRING")
                .putObject("config").putArray("fields").addObject().put("name", "name").put("action", "TRIM");
        assertEquals("file-dag-v3", EtlDagPlanner.capability(lookupWithString));
        ObjectNode join = joinGraph();
        assertEquals("file-dag-v4", EtlDagPlanner.capability(join));
        ObjectNode joinWithLookup = join.deepCopy();
        ((ArrayNode) joinWithLookup.get("nodes")).addObject().put("id", "extra").put("kind", "LOOKUP")
                .set("config", lookupConfig());
        assertEquals("file-dag-v4", EtlDagPlanner.capability(joinWithLookup));
    }

    @Test void lookupAndJoinSnapshotsRoundTripAndRejectTamperedSteps() throws Exception {
        for (ObjectNode graph : Arrays.asList(lookupGraph(), joinGraph())) {
            ObjectNode snapshot = dagSnapshot(graph);
            assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot));
            JsonNode persisted = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                    .readTree(snapshot.toString());
            assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(persisted));

            List<ObjectNode> tampered = new ArrayList<>();
            tampered.add(snapshot.deepCopy());
            object(tampered.get(0), "/plan/steps/0/outputFields/0").put("nullable", true);
            tampered.add(snapshot.deepCopy());
            if ("LOOKUP".equals(snapshot.at("/plan/steps/0/kind").textValue())) {
                object(tampered.get(1), "/plan/steps/0/config").put("maxRows", 5);
            } else {
                object(tampered.get(1), "/plan/steps/0/config").put("maxFanoutPerKey", 5);
            }
            tampered.add(snapshot.deepCopy());
            object(tampered.get(2), "/plan/steps/0").put("kind", "MAP");
            if ("LOOKUP".equals(snapshot.at("/plan/steps/0/kind").textValue())) {
                tampered.add(snapshot.deepCopy());
                object(tampered.get(3), "/plan/steps/0/lookupFields/0").put("name", "changed");
            } else {
                tampered.add(snapshot.deepCopy());
                object(tampered.get(3), "/plan/steps/0/rightFields/0").put("name", "changed");
            }
            tampered.add(snapshot.deepCopy().put("capabilityVersion",
                    "LOOKUP".equals(snapshot.at("/plan/steps/0/kind").asText()) ? "file-dag-v4" : "file-dag-v3"));
            for (ObjectNode changed : tampered) {
                assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(changed));
            }
        }
    }

    @Test void subflowSnapshotCarriesInlineGraphAndFrozenRefs() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(EtlSubflowContractTest.innerFlowId(), EtlSubflowContractTest.innerChain());
        EtlSubflowContract.Resolver resolver = (flowId, versionNo) -> flows.containsKey(flowId) && versionNo == 3L
                ? new EtlSubflowContract.Resolved(flows.get(flowId).deepCopy(), EtlSubflowContractTest.hash('a')) : null;
        ObjectNode graph = EtlSubflowContractTest.outerGraph();
        ObjectNode compiled = EtlDagPlanner.compile(graph, resolver);
        assertNotNull(compiled.get("expandedDefinition"));
        assertNotNull(compiled.get("subflowRefs"));
        // The legacy six-key plan shape is unchanged; the inline keys sit beside steps/outputFields.
        assertEquals(new java.util.HashSet<>(Arrays.asList("steps", "outputFields", "expandedDefinition", "subflowRefs")),
                new java.util.HashSet<>(fieldNames(compiled)));
        // plan.steps is the expanded topology and never contains the SUBFLOW node itself.
        for (JsonNode step : compiled.get("steps")) {
            assertNotEquals("sub", step.get("nodeId").asText());
            assertNotEquals("SUBFLOW", step.get("kind").asText());
        }
    }

    @Test void subflowSnapshotRoundTripsAndRejectsTamperedInlineGraph() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(EtlSubflowContractTest.innerFlowId(), EtlSubflowContractTest.innerChain());
        EtlSubflowContract.Resolver resolver = (flowId, versionNo) -> flows.containsKey(flowId) && versionNo == 3L
                ? new EtlSubflowContract.Resolved(flows.get(flowId).deepCopy(), EtlSubflowContractTest.hash('a')) : null;
        ObjectNode snapshot = EtlSubflowContractTest.snapshot(EtlSubflowContractTest.outerGraph(), resolver);
        assertEquals(8, snapshot.size());
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot, resolver));

        ObjectNode tampered = snapshot.deepCopy();
        ((ArrayNode) tampered.at("/expandedDefinition/nodes")).remove(0);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(tampered, resolver));
    }

    @Test void multiSinkCompilesOneSharedStepListAndOneEntryPerSinkInNodeIdOrder() {
        ObjectNode graph = multiSinkGraph();
        ObjectNode compiled = EtlDagPlanner.compile(graph);
        assertEquals(new java.util.HashSet<>(Arrays.asList("steps", "sinks")), new java.util.HashSet<>(fieldNames(compiled)));
        assertEquals(1, compiled.get("steps").size());
        assertEquals("project", compiled.at("/steps/0/nodeId").asText());
        assertEquals(Arrays.asList("write_a", "write_b"), Arrays.asList(
                compiled.at("/sinks/0/nodeId").asText(), compiled.at("/sinks/1/nodeId").asText()));
        assertEquals(names(compiled.at("/sinks/0/outputFields")), names(compiled.at("/sinks/1/outputFields")));
        assertEquals("file-dag-v6", EtlDagPlanner.capability(graph));
    }

    @Test void multiSinkSnapshotBindsThreePlanKeysSeventeenSinkKeysAndAlignedTargets() throws Exception {
        ObjectNode snapshot = multiSinkSnapshot();
        assertEquals(3, snapshot.get("plan").size());
        assertEquals(new java.util.HashSet<>(Arrays.asList("sources", "steps", "sinks")),
                new java.util.HashSet<>(fieldNames((ObjectNode) snapshot.get("plan"))));
        for (JsonNode sink : snapshot.at("/plan/sinks")) assertEquals(17, sink.size());
        assertEquals(2, snapshot.at("/plan/sinks").size());
        assertEquals(1, snapshot.at("/connections").size());
        assertEquals(2, snapshot.at("/targetKeys").size());
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot));
        JsonNode persisted = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readTree(snapshot.toString());
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(persisted));
    }

    @TestFactory Stream<DynamicTest> multiSinkSnapshotsRejectTargetKeyPlanAndConnectionTampering() {
        List<Consumer<ObjectNode>> changes = Arrays.asList(
                s -> ((ArrayNode) s.get("targetKeys")).remove(1),
                s -> { ArrayNode keys = (ArrayNode) s.get("targetKeys");
                       keys.removeAll(); keys.add(repeat('f')).add(repeat('d')); },
                s -> ((ArrayNode) s.get("targetKeys")).set(1, s.get("targetKeys").get(1).asText().replace('f', 'e')),
                s -> object(s, "/plan").putObject("sink"),
                s -> object(s, "/plan").putArray("outputFields"),
                s -> object(s, "/plan").putObject("budgets"),
                s -> ((ArrayNode) s.get("connections")).addObject().put("id", 9).put("configurationHash", repeat('c'))
                        .put("credentialRef", "datasource:9"),
                s -> ((ArrayNode) s.at("/plan/sinks")).remove(1),
                s -> ((ArrayNode) s.at("/plan/sinks")).remove(0),
                s -> object(s, "/plan/sinks/0").put("tableIdentity", repeat('f')),
                s -> object(s, "/plan/sinks/0/budgets").put("maxRows", 7),
                s -> object(s, "/plan/sinks/0").put("extra", true),
                s -> object(s, "/plan/sinks/0/outputFields/0").put("name", "changed"),
                s -> object(s, "/plan/sinks/1/mappings/0").put("source", "id"),
                s -> object(s, "/definition/nodes/3/config").put("table", "out_a"));
        return IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("multi_snapshot_" + i, () -> {
            ObjectNode snapshot = multiSinkSnapshot(); changes.get(i).accept(snapshot);
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        }));
    }

    private static ObjectNode multiSinkGraph() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY")
                .set("fields", mainFields());
        ObjectNode project = nodes.addObject().put("id", "project").put("kind", "MAP").putObject("config");
        ArrayNode mappings = project.putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "row_id");
        mappings.addObject().put("source", "name").put("target", "user_name");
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

    private static ObjectNode multiSinkSnapshot() {
        ObjectNode definition = EtlDagContract.validate(multiSinkGraph());
        ObjectNode compiled = EtlDagPlanner.compile(definition);
        ObjectNode snapshot = JSON.objectNode().put("protocolVersion", 2).put("capabilityVersion", "file-dag-v6");
        snapshot.set("definition", definition);
        ObjectNode plan = snapshot.putObject("plan");
        JsonNode sourceConfig = object(definition, "/nodes/0/config");
        plan.putArray("sources").addObject().put("nodeId", "read_a")
                .put("assetId", sourceConfig.get("assetId").textValue()).put("sizeBytes", 100)
                .put("sha256", repeat('a')).put("storageIdentity", repeat('b'))
                .put("format", sourceConfig.get("format").textValue()).set("fields", sourceConfig.get("fields").deepCopy());
        plan.set("steps", compiled.get("steps"));
        ArrayNode sinks = plan.putArray("sinks");
        char[] identities = {'d', 'f'};
        for (int index = 0; index < 2; index++) {
            String nodeId = "write_" + (char) ('a' + index);
            JsonNode frozen = compiled.get("sinks").get(index).get("outputFields");
            ObjectNode sink = sinks.addObject().put("nodeId", nodeId).put("connectionId", 2)
                    .put("configurationHash", repeat('c')).put("dialect", "POSTGRESQL").put("catalog", "warehouse")
                    .put("schema", "public").put("table", "out_" + (char) ('a' + index))
                    .put("tableIdentity", repeat(identities[index])).put("serverIdentity", repeat('e'))
                    .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1")
                    .put("serverMajorVersion", 16);
            sink.putArray("columns"); sink.putArray("primaryKeys");
            sink.set("outputFields", frozen.deepCopy());
            sink.set("mappings", EtlChainPlanner.identityMappings(frozen));
            sink.set("budgets", object(definition, "/nodes/" + (2 + index) + "/config").deepCopy());
        }
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", repeat('c'))
                .put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(repeat('d')).add(repeat('f'));
        return snapshot;
    }

    private static ObjectNode lookupGraph() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "main_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY")
                .set("fields", mainFields());
        nodes.addObject().put("id", "lk_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "CSV")
                .set("fields", lookupFields());
        nodes.addObject().put("id", "lk").put("kind", "LOOKUP").set("config", lookupConfig());
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "main_src", "lk", "main"); edge(edges, "b", "lk_src", "lk", "lookup");
        edge(edges, "c", "lk", "write", "in");
        return graph;
    }

    private static ObjectNode joinGraph() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "left_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000003").put("format", "JSON_ARRAY")
                .set("fields", leftFields());
        nodes.addObject().put("id", "right_src").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000004").put("format", "CSV")
                .set("fields", rightFields());
        nodes.addObject().put("id", "jn").put("kind", "JOIN").set("config", joinConfig());
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "left_src", "jn", "left"); edge(edges, "b", "right_src", "jn", "right");
        edge(edges, "c", "jn", "write", "in");
        return graph;
    }

    private static ObjectNode lookupConfig() {
        ObjectNode config = JSON.objectNode();
        config.putArray("match").addObject().put("main", "id").put("lookup", "uid");
        ArrayNode project = config.putArray("project");
        project.addObject().put("lookup", "name").put("as", "user_name");
        project.addObject().put("lookup", "level").put("as", "user_level");
        config.put("onMissing", "NULL");
        return config;
    }

    private static ObjectNode joinConfig() {
        ObjectNode config = JSON.objectNode().put("type", "LEFT");
        config.putArray("keys").addObject().put("left", "id").put("right", "uid");
        config.putArray("project").addObject().put("right", "name").put("as", "user_name");
        return config;
    }

    private static ArrayNode mainFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", false).put("maxLength", 50);
        return fields;
    }

    private static ArrayNode lookupFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "uid").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", true).put("maxLength", 100);
        fields.addObject().put("name", "level").put("type", "INT64").put("nullable", false);
        return fields;
    }

    private static ArrayNode leftFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "dept").put("type", "STRING").put("nullable", true).put("maxLength", 20);
        return fields;
    }

    private static ArrayNode rightFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "uid").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", false).put("maxLength", 100);
        return fields;
    }

    private static List<String> names(JsonNode fields) {
        List<String> names = new ArrayList<>();
        for (JsonNode field : fields) names.add(field.get("name").textValue());
        return names;
    }

    private static List<String> fieldNames(ObjectNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static ObjectNode dagSnapshot(ObjectNode graph) {
        ObjectNode validated = EtlDagContract.validate(graph);
        ObjectNode compiled = EtlDagPlanner.compile(validated);
        ObjectNode snapshot = JSON.objectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlDagPlanner.capability(validated));
        snapshot.set("definition", validated);
        ObjectNode plan = snapshot.putObject("plan");
        ArrayNode sources = plan.putArray("sources");
        java.util.TreeMap<String, JsonNode> files = new java.util.TreeMap<>();
        JsonNode sinkNode = null;
        for (JsonNode node : validated.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").textValue())) files.put(node.get("id").textValue(), node);
            if ("JDBC_SINK".equals(node.get("kind").textValue())) sinkNode = node;
        }
        for (Map.Entry<String, JsonNode> file : files.entrySet()) {
            JsonNode config = file.getValue().get("config");
            sources.addObject().put("nodeId", file.getKey()).put("assetId", config.get("assetId").textValue())
                    .put("sizeBytes", 100).put("sha256", repeat('a')).put("storageIdentity", repeat('b'))
                    .put("format", config.get("format").textValue()).set("fields", config.get("fields").deepCopy());
        }
        ObjectNode sink = plan.putObject("sink").put("nodeId", "write").put("connectionId", 2).put("configurationHash", repeat('c'))
                .put("dialect", "POSTGRESQL").put("catalog", "warehouse").put("schema", "public").put("table", "output_rows")
                .put("tableIdentity", repeat('d')).put("serverIdentity", repeat('e')).put("driverName", "PostgreSQL JDBC Driver")
                .put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        sink.putArray("columns"); sink.putArray("primaryKeys");
        plan.set("steps", compiled.get("steps")); plan.set("outputFields", compiled.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(compiled.get("outputFields")));
        plan.set("budgets", sinkNode.get("config").deepCopy());
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", repeat('c'))
                .put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(repeat('d'));
        return snapshot;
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
