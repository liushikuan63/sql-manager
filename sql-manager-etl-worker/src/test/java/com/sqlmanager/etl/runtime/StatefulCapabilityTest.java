package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The stateful capability and the graph must agree exactly: stateful capability <=> at least one
 * SORT/DEDUP/GROUP_BY node. Old capabilities reject those nodes; FILE_SINK never admits them.
 */
@Timeout(20)
class StatefulCapabilityTest {
    private static final String[] KINDS = {"SORT", "DEDUP", "GROUP_BY"};

    @Test void statefulCapabilitiesAreExactlyTheThreeNewVersions() {
        for (String capability : List.of("file-chain-v5", "http-chain-v4", "jdbc-chain-v4")) {
            assertTrue(ChainSnapshotSupport.stateful(capability), capability);
        }
        for (String capability : List.of("file-chain-v1", "file-chain-v2", "file-chain-v3", "file-chain-v4",
                "http-chain-v1", "http-chain-v2", "http-chain-v3",
                "jdbc-chain-v1", "jdbc-chain-v2", "jdbc-chain-v3",
                "file-output-v5", "file-output-v9", "jdbc-file-output-v9", "jdbc-batch-v1", "file-dag-v2")) {
            assertFalse(ChainSnapshotSupport.stateful(capability), capability);
        }
    }

    @Test void suffixCompositionFollowsTheExistingTablesExactly() {
        assertTrue(ChainSnapshotSupport.stateful("file-chain-v5-quality-v1"));
        assertTrue(ChainSnapshotSupport.stateful("http-chain-v4-quality-v1"));
        assertTrue(ChainSnapshotSupport.stateful("http-chain-v4-retry-v1"));
        assertTrue(ChainSnapshotSupport.stateful("http-chain-v4-retry-v1-quality-v1"));
        assertTrue(ChainSnapshotSupport.stateful("jdbc-chain-v4-quality-v1"));
        // The unknown order or a future suffix must stay unknown rather than silently match.
        assertFalse(ChainSnapshotSupport.stateful("http-chain-v4-quality-v1-retry-v1"));
        assertFalse(ChainSnapshotSupport.stateful("file-chain-v5-quality-v2"));
        assertFalse(ChainSnapshotSupport.stateful("jdbc-chain-v5"));
    }

    @Test void everyStatefulKindIsAcceptedUnderTheStatefulCapability() throws Exception {
        for (String kind : KINDS) {
            for (String capability : List.of("file-chain-v5", "http-chain-v4", "jdbc-chain-v4")) {
                ObjectNode frame = frame(capability, kind);
                ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(frame.get("snapshot"),
                        "JDBC_SOURCE", capability, "JDBC_SINK");
                assertTrue(graph.statefulEnabled(), capability + " " + kind);
                assertDoesNotThrow(() -> ChainSnapshotSupport.transform(graph, frame.at("/snapshot/plan"),
                        (ArrayNode) frame.at("/snapshot/plan/steps/0/inputFields")));
            }
        }
    }

    @Test void aStatefulCapabilityWithoutABufferedNodeIsRejected() throws Exception {
        for (String capability : List.of("file-chain-v5", "http-chain-v4", "jdbc-chain-v4")) {
            ObjectNode frame = frame(capability, null);
            assertRejected(frame, capability, "JDBC_SINK");
        }
    }

    @Test void everyOlderCapabilityRejectsEveryBufferedKind() throws Exception {
        for (String kind : KINDS) {
            for (String capability : List.of("file-chain-v4", "http-chain-v3", "jdbc-chain-v3")) {
                ObjectNode frame = frame(capability, kind);
                assertRejected(frame, capability, "JDBC_SINK");
            }
        }
    }

    @Test void fileSinkGraphsRejectEveryBufferedKindEvenUnderAStatefulCapability() throws Exception {
        for (String kind : KINDS) {
            ObjectNode frame = frame("file-chain-v5", kind);
            assertRejected(frame, "file-chain-v5", "FILE_SINK");
        }
    }

    @Test void theStatefulGraphRecordCarriesTheQualityFlagIndependently() throws Exception {
        // An ASSERT carrying an explicit quality policy is what makes -quality-v1 mandatory.
        ObjectNode frame = withQualityPolicy(frame("jdbc-chain-v4-quality-v1", "SORT"));
        ChainSnapshotSupport.Graph graph = ChainSnapshotSupport.graph(frame.get("snapshot"),
                "JDBC_SOURCE", "jdbc-chain-v4-quality-v1", "JDBC_SINK");
        assertTrue(graph.statefulEnabled());
        assertTrue(graph.qualityEnabled());
        ObjectNode plain = frame("jdbc-chain-v4", "SORT");
        ChainSnapshotSupport.Graph plainGraph = ChainSnapshotSupport.graph(plain.get("snapshot"),
                "JDBC_SOURCE", "jdbc-chain-v4", "JDBC_SINK");
        assertTrue(plainGraph.statefulEnabled());
        assertFalse(plainGraph.qualityEnabled());
    }

    private static ObjectNode withQualityPolicy(ObjectNode frame) {
        for (JsonNode node : frame.at("/snapshot/definition/nodes")) {
            if ("ASSERT".equals(node.path("kind").asText())) quality((ObjectNode) node.get("config"));
        }
        for (JsonNode step : frame.at("/snapshot/plan/steps")) {
            if ("ASSERT".equals(step.path("kind").asText())) quality((ObjectNode) step.get("config"));
        }
        return RuntimeTestSupport.rehash(frame);
    }

    private static void quality(ObjectNode config) {
        config.putObject("quality").put("action", "WARN").put("maxFailures", 0).put("maxFailureRatioBps", 0);
    }

    private static void assertRejected(ObjectNode frame, String capability, String sinkKind) {
        IOException failure = assertThrows(IOException.class, () -> ChainSnapshotSupport.graph(
                frame.get("snapshot"), "JDBC_SOURCE", capability, sinkKind));
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage(), capability);
    }

    /**
     * A jdbc-chain frame with a single step. A {@code null} kind means MAP, which is valid for
     * every capability; otherwise the single step is the requested buffered operator, with the
     * frozen output schema and identity mappings adjusted to match.
     */
    static ObjectNode frame(String capability, String kind) {
        ObjectNode frame = AdvancedCapabilityStartTest.frameForQualityContract("JDBC_SOURCE", null);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", capability);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ArrayNode steps = (ArrayNode) plan.get("steps");
        // Strip the fixture's ASSERT node: only a -quality-v1 capability may carry a quality policy.
        if (!capability.endsWith("-quality-v1")) {
            ArrayNode nodes = (ArrayNode) snapshot.at("/definition/nodes");
            List<String> assertIds = new ArrayList<>();
            for (int i = steps.size() - 1; i >= 0; i--) {
                if ("ASSERT".equals(steps.get(i).path("kind").asText())) {
                    assertIds.add(steps.get(i).path("nodeId").asText());
                    steps.remove(i);
                }
            }
            for (int i = nodes.size() - 1; i >= 0; i--) {
                if (assertIds.contains(nodes.get(i).path("id").asText())) nodes.remove(i);
            }
        }
        JsonNode inputFields = steps.get(0).get("inputFields").deepCopy();
        JsonNode previousOutput = steps.get(steps.size() - 1).get("outputFields").deepCopy();
        if (kind != null) {
            ArrayNode outputFields = (ArrayNode) previousOutput.deepCopy();
            ObjectNode config = config(kind, outputFields);
            if ("GROUP_BY".equals(kind)) outputFields = groupByOutput(outputFields);
            ObjectNode step = steps.addObject().put("nodeId", "buffered").put("kind", kind);
            step.set("config", config.deepCopy());
            step.set("inputFields", previousOutput.deepCopy());
            step.set("outputFields", outputFields.deepCopy());
            plan.set("outputFields", outputFields.deepCopy());
            ((ArrayNode) snapshot.at("/definition/nodes")).addObject()
                    .put("id", "buffered").put("kind", kind).set("config", config.deepCopy());
            ArrayNode mappings = (ArrayNode) plan.get("mappings");
            mappings.removeAll();
            for (JsonNode field : outputFields) {
                String name = field.path("name").asText();
                mappings.addObject().put("source", name).put("target", name);
            }
        }
        rebuildEdges(snapshot);
        return RuntimeTestSupport.rehash(frame);
    }

    private static ObjectNode config(String kind, ArrayNode fields) {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        String first = fields.get(0).path("name").asText();
        switch (kind) {
            case "SORT" -> config.putArray("keys").addObject()
                    .put("field", first).put("direction", "ASC").put("nulls", "FIRST");
            case "DEDUP" -> {
                config.putArray("keys").add(first);
                config.put("keep", "FIRST");
            }
            default -> {
                config.putArray("groupBy").add(first);
                config.putArray("aggregates").addObject().put("name", "cnt").put("function", "COUNT");
            }
        }
        return config;
    }

    /** GROUP BY replaces its input schema with groupBy fields plus the declared aggregates. */
    private static ArrayNode groupByOutput(ArrayNode input) {
        ArrayNode output = WorkerJson.JSON.createArrayNode();
        output.add(input.get(0).deepCopy());
        output.addObject().put("name", "cnt").put("type", "INT64").put("nullable", false);
        return output;
    }

    private static void rebuildEdges(ObjectNode snapshot) {
        ArrayNode plan = (ArrayNode) snapshot.at("/plan/steps");
        List<String> ids = new ArrayList<>();
        ids.add(snapshot.at("/plan/source/nodeId").asText());
        for (JsonNode step : plan) ids.add(step.path("nodeId").asText());
        ids.add(snapshot.at("/plan/sink/nodeId").asText());
        ArrayNode edges = (ArrayNode) snapshot.at("/definition/edges");
        edges.removeAll();
        for (int i = 1; i < ids.size(); i++) {
            edges.addObject().put("id", "e" + i).put("source", ids.get(i - 1)).put("sourcePort", "out")
                    .put("target", ids.get(i)).put("targetPort", "in");
        }
    }
}
