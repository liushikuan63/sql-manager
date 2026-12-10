package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.etl.runtime.FileDagLookupJoinTestSupport.*;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.edge;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.node;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.object;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * EXP-11C: {@code file-dag-v5} snapshots carry the user graph (with SUBFLOW nodes) in
 * {@code definition} and the compiled, subflow-free graph in {@code expandedDefinition}. The worker
 * only ever executes the expanded graph; it has no SUBFLOW execution semantics of its own.
 */
@Timeout(20)
class FileDagSubflowTest {
    private static final ArrayNode SOURCE_FIELDS = fields(intField("id", false), decimalField("amount", false, 30, 8));
    private static final ArrayNode OUTPUT_FIELDS = fields(intField("row_id", false), decimalField("total", false, 30, 8));
    private static final String FLOW_ID = "0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11";

    @Test void acceptsV5SnapshotWithExpandedDefinitionAndSubflowRefs() throws Exception {
        ObjectNode frame = fixture();
        assertEquals(8, object(frame, "/snapshot").size());
        WorkerStart start = WorkerStart.parse(rehash(frame));
        assertNotNull(start.fileDagPlan);
        assertNull(start.filePlan);
        assertNull(start.plan);
        // The executed program is the expanded graph: no SUBFLOW node survives into execution.
        assertEquals(List.of("project", "read_a", "shift", "write"),
                start.fileDagPlan.program.nodes.keySet().stream().sorted().toList());
        assertTrue(start.fileDagPlan.program.nodes.values().stream().noneMatch(item -> "SUBFLOW".equals(item.kind())));
        assertEquals(List.of("read_a"), List.copyOf(start.fileDagPlan.program.sources.keySet()));
        assertEquals(List.of("row_id", "total"), start.fileDagPlan.records.sourceSchema().fields().stream()
                .map(field -> field.name()).toList());
        assertEquals(Map.of("read_a", "/fixture/main"), start.fileDagPlan.roots(frame.get("files")));
    }

    @Test void expandedDefinitionContainingSubflowIsInvalid() throws Exception {
        ObjectNode frame = fixture();
        ObjectNode expanded = object(frame, "/snapshot/expandedDefinition");
        node(expanded, "shift").put("kind", "SUBFLOW");
        node(expanded, "shift").putObject("config").put("flowId", FLOW_ID).put("versionNo", 3);
        IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
    }

    @Test void v5SnapshotMissingExpandedDefinitionIsInvalid() throws Exception {
        ObjectNode frame = fixture();
        object(frame, "/snapshot").remove("expandedDefinition");
        assertEquals(7, object(frame, "/snapshot").size());
        IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
    }

    @Test void v5SnapshotWithNonArraySubflowRefsIsInvalid() throws Exception {
        for (var invalid : List.of(WorkerJson.JSON.createObjectNode().put("flowId", FLOW_ID),
                WorkerJson.JSON.getNodeFactory().textNode(FLOW_ID),
                WorkerJson.JSON.getNodeFactory().nullNode())) {
            ObjectNode frame = fixture();
            object(frame, "/snapshot").set("subflowRefs", invalid.deepCopy());
            IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage(), invalid.toString());
        }
    }

    @Test void legacyCapabilitiesStillRejectTheEightKeyShape() throws Exception {
        for (String capability : List.of("file-dag-v1", "file-dag-v2", "file-dag-v3", "file-dag-v4")) {
            ObjectNode frame = fixture();
            object(frame, "/snapshot").put("capabilityVersion", capability);
            IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), capability);
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage(), capability);
        }
    }

    @Test void plainSubflowKindIsNotAnAcceptedNodeKind() throws Exception {
        // The same ordinary graph with one node turned into a plain SUBFLOW must stay invalid once
        // the subflow snapshot shape is gone: the worker has no SUBFLOW operator.
        ObjectNode frame = fixture();
        ObjectNode snapshot = object(frame, "/snapshot");
        snapshot.set("definition", object(snapshot, "/expandedDefinition").deepCopy());
        node(object(snapshot, "/definition"), "shift").put("kind", "SUBFLOW");
        node(object(snapshot, "/definition"), "shift").putObject("config").put("flowId", FLOW_ID).put("versionNo", 3);
        snapshot.remove("expandedDefinition");
        snapshot.remove("subflowRefs");
        snapshot.put("capabilityVersion", "file-dag-v1");
        IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
    }

    @Test void v5DiagnosticsRegisterTheExpandedNodesOnly() throws Exception {
        ObjectNode frame = fixture();
        frame.put("diagnosticsVersion", NodeMetrics.VERSION);
        WorkerStart start = WorkerStart.parse(frame, true);
        assertEquals(NodeMetrics.VERSION, start.diagnosticsVersion);
        assertNotNull(start.metrics);
        // The audit definition still declares a SUBFLOW node; diagnostics describe what executes.
        assertEquals(List.of("project", "read_a", "shift", "write"), start.metrics.snapshots().stream()
                .map(snapshot -> snapshot.nodeId()).sorted().toList());
    }

    @Test void v5LinearInlineGraphParsesAndExecutesThroughTheExistingFileDagFixture() throws Exception {
        ObjectNode frame = fixture();
        WorkerStart start = WorkerStart.parse(rehash(frame));
        List<TypedRecord> delivered = new ArrayList<>();
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program,
                Map.of("read_a", rows(row(SOURCE_FIELDS, 7L, new BigDecimal("1.2500")),
                        row(SOURCE_FIELDS, 9L, new BigDecimal("-2.5000")))),
                start.fileDagPlan.records.budgets(), hooks(), System.nanoTime())) {
            source.read(delivered::add);
        }
        assertEquals(2, delivered.size());
        assertEquals(List.of(7L, 9L), delivered.stream().map(item -> item.get("row_id")).toList());
        assertEquals(new BigDecimal("1.2500"), delivered.get(0).get("total"));
        assertEquals(new BigDecimal("-2.5000"), delivered.get(1).get("total"));
    }

    @Test void v5CardinalityVersionIsTwoOnTheResultFrame() throws Exception {
        ObjectNode frame = rehash(fixture());
        WorkerStart start = WorkerStart.parse(frame);
        assertEquals(2, start.cardinalityVersion);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new PipeExecutionHooks(start, lines(ack(frame, 1, "ACKNOWLEDGED")), output)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 2, 2, 64, 5));
        ObjectNode result = frames(output).getFirst();
        assertEquals(2, result.get("cardinalityVersion").intValue());
        assertEquals(2, result.get("readRows").longValue());
    }

    /**
     * A v5 snapshot: the ordinary expanded graph is a plain linear chain (read -> project -> shift ->
     * write) with no UNION_ALL, LOOKUP or JOIN, and the audit definition keeps the SUBFLOW node the
     * capability function was derived from.
     */
    private static ObjectNode fixture() {
        ObjectNode frame = frame("file-dag-v5",
                List.of(new Source("read_a", "/fixture/main", SOURCE_FIELDS)),
                List.of(operator("project", "MAP", projectConfig()), operator("shift", "MAP", shiftConfig())),
                edges(new String[]{"e1", "read_a", "project", "in"},
                        new String[]{"e2", "project", "shift", "in"},
                        new String[]{"e3", "shift", "write", "in"}),
                List.of(mapStep("project", projectConfig(), SOURCE_FIELDS, OUTPUT_FIELDS),
                        mapStep("shift", shiftConfig(), OUTPUT_FIELDS, OUTPUT_FIELDS)),
                OUTPUT_FIELDS);
        ObjectNode snapshot = object(frame, "/snapshot");
        ObjectNode expanded = object(snapshot, "/definition").deepCopy();
        snapshot.set("expandedDefinition", expanded);
        ObjectNode definition = WorkerJson.JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.add(node(expanded, "read_a").deepCopy());
        nodes.add(operator("sub", "SUBFLOW", subflowConfig()));
        nodes.add(node(expanded, "write").deepCopy());
        ArrayNode definitionEdges = definition.putArray("edges");
        edge(definitionEdges, "u1", "read_a", "sub", "in");
        edge(definitionEdges, "u2", "sub", "write", "in");
        snapshot.set("definition", definition);
        snapshot.putArray("subflowRefs").addObject().put("flowId", FLOW_ID).put("versionNo", 3)
                .put("snapshotHash", "a1".repeat(32));
        return rehash(frame);
    }

    private static ObjectNode projectConfig() {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        ArrayNode mappings = config.putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "row_id");
        mappings.addObject().put("source", "amount").put("target", "total");
        return config;
    }

    private static ObjectNode shiftConfig() {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        ArrayNode mappings = config.putArray("mappings");
        mappings.addObject().put("source", "row_id").put("target", "row_id");
        mappings.addObject().put("source", "total").put("target", "total");
        return config;
    }

    private static ObjectNode subflowConfig() {
        ObjectNode config = WorkerJson.JSON.createObjectNode().put("flowId", FLOW_ID).put("versionNo", 3);
        config.putArray("inputMap").addObject().put("outer", "id").put("inner", "uid");
        config.putArray("outputMap").addObject().put("inner", "uid").put("outer", "id");
        return config;
    }

    private static ObjectNode mapStep(String id, ObjectNode config, ArrayNode input, ArrayNode output) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", id).put("kind", "MAP");
        step.set("config", config.deepCopy());
        step.set("inputFields", input.deepCopy());
        step.set("outputFields", output.deepCopy());
        return step;
    }

    private static RecordSource rows(TypedRecord... rows) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { for (TypedRecord row : rows) consumer.accept(row); }
            public void close() { }
        };
    }

    private static ExecutionHooks hooks() {
        return new ExecutionHooks() {
            public void checkMayWrite() { }
            public CommitDecision beforeCommit() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
            public void afterCommit() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
            public void afterRollback() { }
            public void outcomeUnknown() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
        };
    }
}
