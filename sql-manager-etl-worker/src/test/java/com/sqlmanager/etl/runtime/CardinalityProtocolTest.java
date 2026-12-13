package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** EXP-10: `cardinalityVersion` is derived from the admitted snapshot, never caller-asserted. */
@Timeout(20)
class CardinalityProtocolTest {
    @Test void oldCapabilityOmitsTheOptionalFieldAndKeepsTheFourteenFieldFrame() throws Exception {
        ObjectNode frame = AdvancedCapabilityStartTest.frameForQualityContract("JDBC_SOURCE", null);
        assertEquals(0, WorkerStart.parse(WorkerJson.parse(line(frame))).cardinalityVersion);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 3, 3, 32, 5));
        ObjectNode result = frames(output).getFirst();
        assertFalse(result.has("cardinalityVersion"));
        assertEquals(14, result.size());
    }

    @Test void statefulCapabilityDerivesVersionOneFromTheSnapshotItself() throws Exception {
        // The plain capability is parsed end to end here; the -quality-v1 / -retry-v1 suffix
        // composition is covered by the capability table test below.
        ObjectNode frame = statefulFrame("jdbc-chain-v4");
        WorkerStart start = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertNotNull(start.jdbcChainPlan);
        assertNull(start.plan);
        assertEquals(1, start.cardinalityVersion);
    }

    @Test void statefulResultAllowsZeroReadRowsAndOneBatchedRow() throws Exception {
        ObjectNode frame = statefulFrame("jdbc-chain-v4");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        // A global aggregate over zero input: readRows == 0 but batchedRows == 1.
        new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 0, 1, 16, 5));
        ObjectNode result = frames(output).getFirst();
        assertEquals(1, result.get("cardinalityVersion").intValue());
        assertEquals(0, result.get("readRows").longValue());
        assertEquals(1, result.get("batchedRows").longValue());
        assertEquals(15, result.size());
    }

    @Test void statefulResultAllowsWideningWhereBatchedExceedsRead() throws Exception {
        ObjectNode frame = statefulFrame("jdbc-chain-v4");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 2, 5, 80, 7));
        ObjectNode result = frames(output).getFirst();
        assertEquals(1, result.get("cardinalityVersion").intValue());
        assertEquals(2, result.get("readRows").longValue());
        assertEquals(5, result.get("batchedRows").longValue());
    }

    @Test void statefulBudgetFailureResultCarriesTheVersionAndStaysPreCommit() throws Exception {
        ObjectNode frame = statefulFrame("jdbc-chain-v4");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.STATE_LIMIT_EXCEEDED,
                        ExecutionResult.TargetState.NOT_STARTED, 4, 0, 0, 9));
        ObjectNode result = frames(output).getFirst();
        assertEquals(1, result.get("cardinalityVersion").intValue());
        assertEquals("STATE_LIMIT_EXCEEDED", result.get("code").textValue());
        assertEquals("NOT_STARTED", result.get("targetState").textValue());
    }

    @Test void cardinalityIsNeverOneOfTheSevenSummaryFields() throws Exception {
        ObjectNode frame = statefulFrame("jdbc-chain-v4");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 1, 1, 16, 1));
        ObjectNode result = frames(output).getFirst();
        for (String field : List.of("status", "code", "targetState", "readRows", "batchedRows",
                "valueBytes", "elapsedMillis")) {
            assertTrue(result.has(field), field);
        }
        assertEquals(1, result.get("cardinalityVersion").intValue());
    }

    @Test void statefulCapabilityComposesWithTheExistingQualityAndRetrySuffixes() {
        for (String capability : List.of("file-chain-v5", "http-chain-v4", "jdbc-chain-v4")) {
            assertTrue(ChainSnapshotSupport.stateful(capability), capability);
        }
        for (String capability : List.of("file-chain-v5-quality-v1", "http-chain-v4-quality-v1",
                "http-chain-v4-retry-v1", "http-chain-v4-retry-v1-quality-v1")) {
            assertTrue(ChainSnapshotSupport.stateful(capability), capability);
        }
        for (String capability : List.of("file-chain-v4", "http-chain-v3", "jdbc-chain-v3",
                "file-chain-v4-quality-v1", "http-chain-v3-retry-v1-quality-v1", "jdbc-chain-v3-quality-v1",
                "file-output-v5", "jdbc-file-output-v9")) {
            assertFalse(ChainSnapshotSupport.stateful(capability), capability);
        }
        assertTrue(QualityCapability.enabled("file-chain-v5-quality-v1"));
        assertTrue(QualityCapability.enabled("http-chain-v4-retry-v1-quality-v1"));
        assertFalse(QualityCapability.enabled("file-chain-v5"));
    }

    /**
     * A valid jdbc-chain frame whose buffered step is a SORT. SORT preserves the input schema, so
     * the frozen output schema and identity mappings are reused unchanged. The fixture keeps its
     * ASSERT+quality node because the stateful capability composes with `-quality-v1`.
     */
    static ObjectNode statefulFrame(String capability) {
        ObjectNode frame = AdvancedCapabilityStartTest.frameForQualityContract("JDBC_SOURCE", null);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", capability);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ArrayNode steps = (ArrayNode) plan.get("steps");
        // The shared fixture always carries an ASSERT with a quality policy; only a -quality-v1
        // capability may keep it, so drop it for the plain capability.
        if (!capability.endsWith("-quality-v1")) {
            ObjectNode definitionNodes = (ObjectNode) snapshot.get("definition");
            ArrayNode nodes = (ArrayNode) definitionNodes.get("nodes");
            java.util.List<String> assertIds = new ArrayList<>();
            for (int i = steps.size() - 1; i >= 0; i--) {
                JsonNode step = steps.get(i);
                if (!"ASSERT".equals(step.path("kind").asText())) continue;
                assertIds.add(step.path("nodeId").asText());
                steps.remove(i);
            }
            for (int i = nodes.size() - 1; i >= 0; i--) {
                if (assertIds.contains(nodes.get(i).path("id").asText())) nodes.remove(i);
            }
        }
        JsonNode sortInput = steps.get(steps.size() - 1).get("outputFields").deepCopy();
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        config.putArray("keys").addObject().put("field", "row_id").put("direction", "ASC").put("nulls", "LAST");
        ObjectNode sortStep = steps.addObject().put("nodeId", "ordered").put("kind", "SORT");
        sortStep.set("config", config.deepCopy());
        sortStep.set("inputFields", sortInput.deepCopy());
        sortStep.set("outputFields", sortInput.deepCopy());
        plan.set("outputFields", sortInput.deepCopy());
        ArrayNode mappings = (ArrayNode) plan.get("mappings");
        mappings.removeAll();
        mappings.addObject().put("source", "row_id").put("target", "row_id");
        mappings.addObject().put("source", "total").put("target", "total");
        // The definition graph must declare exactly the same operator chain.
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        nodes.addObject().put("id", "ordered").put("kind", "SORT").set("config", config.deepCopy());
        ArrayNode edges = (ArrayNode) definition.get("edges");
        edges.removeAll();
        List<String> ids = new ArrayList<>();
        ids.add(plan.at("/source/nodeId").asText());
        for (JsonNode step : steps) ids.add(step.path("nodeId").asText());
        ids.add(plan.at("/sink/nodeId").asText());
        for (int i = 1; i < ids.size(); i++) {
            edges.addObject().put("id", "e" + i).put("source", ids.get(i - 1)).put("sourcePort", "out")
                    .put("target", ids.get(i)).put("targetPort", "in");
        }
        return rehash(frame);
    }
}
