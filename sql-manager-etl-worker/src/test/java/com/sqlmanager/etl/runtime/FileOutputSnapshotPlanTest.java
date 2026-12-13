package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static com.sqlmanager.etl.runtime.FileOutputTestSupport.startFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.rehash;

class FileOutputSnapshotPlanTest {
    @Test void parsesDedicatedCapabilityWithNoJdbcConnections() throws Exception {
        ObjectNode frame = startFrame();
        WorkerStart parsed = WorkerStart.parse(frame);
        assertEquals("file-output-v1", frame.at("/snapshot/capabilityVersion").asText());
        assertNotNull(parsed.fileOutputPlan);
        assertNotNull(parsed.fileRoot);
        assertNotNull(parsed.fileOutputRoot);
        assertTrue(parsed.connections.isEmpty());
        assertEquals("write", parsed.fileOutputPlan.nodeId);
        assertEquals(10_000, parsed.fileOutputPlan.maxRows);
    }

    @Test void parsesJsonArrayOnlyThroughItsDedicatedCapability() throws Exception {
        ObjectNode frame = FileOutputTestSupport.jsonStartFrame();
        WorkerStart parsed = WorkerStart.parse(frame);
        assertEquals("file-output-v2", frame.at("/snapshot/capabilityVersion").asText());
        assertEquals(com.sqlmanager.etl.connector.file.FileOutputFormat.JSON_ARRAY, parsed.fileOutputPlan.outputFormat);
        assertEquals(".json", parsed.fileOutputPlan.outputFormat.extension());
        assertTrue(parsed.connections.isEmpty());
        assertNotEquals(startFrame().at("/output/artifactId"), frame.at("/output/artifactId"));
        assertEquals(startFrame().at("/snapshot/targetKeys"), frame.at("/snapshot/targetKeys"), "Same root must retain the same lock");
    }

    @Test void rejectsCrossCapabilityFormatAndDefinitionPlanBudgetDrift() {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                f -> f.with("snapshot").put("capabilityVersion", "file-output-v1"),
                f -> f.with("snapshot").put("capabilityVersion", "file-output-v3"),
                f -> f.with("snapshot").with("plan").with("sink").put("format", "CSV"),
                f -> f.with("snapshot").with("plan").with("budgets").put("format", "CSV"),
                f -> ((ObjectNode) f.at("/snapshot/definition/nodes/0/config")).put("format", "CSV"),
                f -> f.with("snapshot").with("plan").with("sink").put("format", "NDJSON"),
                f -> f.with("output").put("artifactId", startFrame().at("/output/artifactId").asText()),
                f -> f.with("output").put("filename", "output.json"))) {
            ObjectNode frame = FileOutputTestSupport.jsonStartFrame();
            mutation.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
        ObjectNode csvAsV2 = startFrame();
        csvAsV2.with("snapshot").put("capabilityVersion", "file-output-v2");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(csvAsV2)));
    }

    @Test void acceptsSharedNodeIdGrammarAndBindsArtifactToIt() throws Exception {
        for (String id : List.of("_sink", "_", "a-b_0", "_" + "x".repeat(127))) {
            ObjectNode frame = withSinkId(id);
            WorkerStart parsed = WorkerStart.parse(frame);
            assertEquals(id, parsed.fileOutputPlan.nodeId);
            assertEquals(frame.at("/output/artifactId").asText(), parsed.fileOutputArtifactId);

            frame.with("output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                    + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                    + frame.path("snapshotHash").asText() + "\nwrite"));
            assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        }
    }

    @Test void rejectsInvalidNodeIdsEvenWithConsistentHashesAndEdges() {
        for (String id : List.of("0sink", "-sink", "with space", "path/sink", "_" + "x".repeat(128))) {
            assertThrows(IOException.class, () -> WorkerStart.parse(withSinkId(id)));
        }
    }

    private static ObjectNode withSinkId(String id) {
        ObjectNode frame = startFrame();
        frame.with("snapshot").with("plan").with("sink").put("nodeId", id);
        frame.at("/snapshot/definition/nodes").forEach(node -> {
            if ("FILE_SINK".equals(node.path("kind").asText())) ((ObjectNode) node).put("id", id);
        });
        frame.at("/snapshot/definition/edges").forEach(edge -> {
            if ("write".equals(edge.path("target").asText())) ((ObjectNode) edge).put("target", id);
        });
        rehash(frame);
        frame.with("output").put("artifactId", WorkerJson.hash("file-artifact-v1\n"
                + frame.path("runId").asText() + "\n" + frame.path("generation").asLong() + "\n"
                + frame.path("snapshotHash").asText() + "\n" + id));
        return frame;
    }

    @Test void rejectsConnectionsAndForgedOutputBindings() {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                frame -> frame.withArray("connections").addObject().put("id", 1),
                frame -> frame.with("snapshot").withArray("connections").addObject().put("id", 1),
                frame -> frame.with("output").put("artifactId", "a".repeat(64)),
                frame -> frame.with("output").put("storageIdentity", "b".repeat(64)),
                frame -> frame.with("output").put("root", frame.path("file").path("root").asText()),
                frame -> frame.with("snapshot").withArray("targetKeys").set(0,
                        com.fasterxml.jackson.databind.node.TextNode.valueOf("c".repeat(64))))) {
            ObjectNode bad = startFrame();
            mutation.accept(bad);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(bad)));
        }
    }

    @Test void rejectsUnknownCapabilityFieldsAndBudgetDrift() {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                frame -> frame.put("unexpected", true),
                frame -> frame.with("snapshot").with("plan").with("budgets").put("maxBytes", 8L * 1024 * 1024),
                frame -> ((ObjectNode) frame.with("snapshot").with("definition").withArray("nodes")
                        .get(0).get("config")).put("maxRows", 10001),
                frame -> frame.with("output").put("extra", true))) {
            ObjectNode bad = startFrame();
            mutation.accept(bad);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(bad)));
        }
    }
}
