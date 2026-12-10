package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.DagOperatorFailure;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.etl.runtime.FileDagLookupJoinTestSupport.*;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class FileDagLookupTest {
    private static final ArrayNode MAIN = fields(intField("id", false), decimalField("amount", false, 30, 8));
    private static final ArrayNode LOOKUP = fields(intField("uid", true), stringField("name", true, 2000), intField("level", true));

    @Test void item1HitProjectsAndRenamesValues() throws Exception {
        ObjectNode frame = fixture("FAIL", null, null);
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> rows = run(frame, List.of(row(MAIN, 1L, new BigDecimal("10.5")), row(MAIN, 2L, new BigDecimal("20"))),
                List.of(row(LOOKUP, 1L, "alice", 10L), row(LOOKUP, 2L, "bob", 20L)), metrics);
        assertEquals(2, rows.size());
        assertEquals(List.of("alice", "bob"), rows.stream().map(r -> r.get("user_name")).toList());
        assertEquals(2, count(metrics, "lk").input());
        assertEquals(2, count(metrics, "lk").output());
        assertEquals(0, count(metrics, "lk").dropped());
        assertEquals(0, count(metrics, "lk").rejected());
        assertEquals(2, count(metrics, "read_b").output());
    }

    @Test void item2MissingWithFailRejectsAndCounts() throws Exception {
        ObjectNode frame = fixture("FAIL", null, null);
        NodeMetrics metrics = new NodeMetrics();
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> run(frame, List.of(row(MAIN, 2L, new BigDecimal("1"))), List.of(row(LOOKUP, 1L, "alice", 10L)), metrics));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
        assertEquals(1, count(metrics, "lk").input());
        assertEquals(0, count(metrics, "lk").output());
        assertEquals(1, count(metrics, "lk").rejected());
    }

    @Test void item3MissingWithNullProducesNullableProjection() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        List<TypedRecord> rows = run(frame, List.of(row(MAIN, 2L, new BigDecimal("1"))), List.of(row(LOOKUP, 1L, "alice", 10L)), null);
        assertEquals(1, rows.size());
        assertNull(rows.getFirst().get("user_name"));
        assertTrue(rows.getFirst().schema().field("user_name").nullable());
        assertEquals(2L, rows.getFirst().get("id"));
    }

    @Test void item4DuplicateLookupKeyFailsBeforeAnySinkRow() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        List<TypedRecord> delivered = new ArrayList<>();
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> runInto(frame, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                        List.of(row(LOOKUP, 1L, "alice", 10L), row(LOOKUP, 1L, "again", 11L)), delivered, null));
        assertEquals(FailureCode.LOOKUP_DUPLICATE_KEY, failure.code());
        assertTrue(delivered.isEmpty(), "phase-1 duplicate must precede any consumer delivery");
    }

    @Test void item5LookupRowBudgetBoundaryAndOverflow() throws Exception {
        ObjectNode exact = fixture("NULL", 2, null);
        assertEquals(1, run(exact, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                List.of(row(LOOKUP, 1L, "a", 1L), row(LOOKUP, 2L, "b", 2L)), null).size());
        ObjectNode over = fixture("NULL", 2, null);
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(over, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                        List.of(row(LOOKUP, 1L, "a", 1L), row(LOOKUP, 2L, "b", 2L), row(LOOKUP, 3L, "c", 3L)), null));
        assertEquals(FailureCode.LOOKUP_LIMIT_EXCEEDED, failure.code());
    }

    @Test void item6LookupByteBudgetBoundaryAndOverflow() throws Exception {
        String exactName = "x".repeat(1016); // INT64 uid 8 + ASCII 1016 + INT64 level 8 = 1032 bytes.
        ObjectNode exact = fixture("NULL", null, 1032);
        assertEquals(1, run(exact, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                List.of(row(LOOKUP, 1L, exactName, 1L)), null).size());
        ObjectNode over = fixture("NULL", null, 1032);
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(over, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                        List.of(row(LOOKUP, 1L, exactName + "x", 1L)), null));
        assertEquals(FailureCode.LOOKUP_LIMIT_EXCEEDED, failure.code());
    }

    @Test void item7NullLookupKeysNeverEnterTheTableOrCollide() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        List<TypedRecord> rows = run(frame, List.of(row(MAIN, 1L, new BigDecimal("1"))),
                List.of(row(LOOKUP, null, "a", 1L), row(LOOKUP, null, "b", 2L)), null);
        assertEquals(1, rows.size());
        assertNull(rows.getFirst().get("user_name"));
    }

    @Test void item8PhaseOneReadsStateSourcesFirstInNodeIdOrder() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        List<String> order = new ArrayList<>();
        List<TypedRecord> delivered = new ArrayList<>();
        WorkerStart start = WorkerStart.parse(rehash(frame));
        Map<String, RecordSource> sources = new LinkedHashMap<>();
        sources.put("read_a", recording("read_a", List.of(row(MAIN, 1L, new BigDecimal("1"))), order));
        sources.put("read_b", recording("read_b", List.of(row(LOOKUP, 1L, "alice", 1L)), order));
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, sources,
                start.fileDagPlan.records.budgets(), hooks(), System.nanoTime())) {
            source.read(delivered::add);
        }
        assertEquals(List.of("read_b", "read_a"), order);
        assertEquals(1, delivered.size());
    }

    @Test void item9LookupPortFromNonFileSourceIsRejectedAtParse() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        // Re-route lookup to a MAP fed by read_b: the lookup side is no longer a FILE_SOURCE.
        ObjectNode definition = object(frame, "/snapshot/definition");
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        ObjectNode map = operator("prep", "MAP", identityMapConfig(LOOKUP));
        nodes.insert(2, map);
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "e1", "read_a", "lk", "main");
        edge(edges, "e2", "read_b", "prep", "in");
        edge(edges, "e3", "prep", "lk", "lookup");
        edge(edges, "e4", "lk", "write", "in");
        ObjectNode plan = object(frame, "/snapshot/plan");
        ArrayNode steps = plan.putArray("steps");
        steps.add(mapStep("prep", LOOKUP, LOOKUP));
        steps.add(step("lk", "LOOKUP", lookupConfig("id", "uid", "name", "user_name", "NULL", null, null),
                MAIN, "lookupFields", LOOKUP, output("NULL")));
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void item10StateSourceWithAnotherOutgoingEdgeIsRejectedAtParse() throws Exception {
        ObjectNode frame = fixture("NULL", null, null);
        ObjectNode definition = object(frame, "/snapshot/definition");
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        ObjectNode union = WorkerJson.JSON.createObjectNode().put("id", "merge").put("kind", "UNION_ALL");
        union.putObject("config");
        nodes.insert(2, union);
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "e1", "read_a", "merge", "in0");
        edge(edges, "e2", "read_b", "merge", "in1");
        edge(edges, "e3", "merge", "lk", "main");
        edge(edges, "e4", "read_b", "lk", "lookup");
        edge(edges, "e5", "lk", "write", "in");
        ObjectNode plan = object(frame, "/snapshot/plan");
        ArrayNode steps = plan.putArray("steps");
        ObjectNode unionStep = steps.addObject().put("nodeId", "merge").put("kind", "UNION_ALL");
        unionStep.putObject("config"); unionStep.set("inputFields", MAIN.deepCopy()); unionStep.set("outputFields", MAIN.deepCopy());
        steps.add(step("lk", "LOOKUP", lookupConfig("id", "uid", "name", "user_name", "NULL", null, null),
                MAIN, "lookupFields", LOOKUP, output("NULL")));
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void item11MainNullKeyIsAlwaysAMiss() throws Exception {
        ArrayNode nullableMain = fields(intField("id", true), decimalField("amount", false, 30, 8));
        ObjectNode nullFrame = fixture("NULL", null, null, nullableMain);
        List<TypedRecord> rows = run(nullFrame, List.of(row(nullableMain, null, new BigDecimal("1"))),
                List.of(row(LOOKUP, 1L, "alice", 1L)), null);
        assertEquals(1, rows.size()); assertNull(rows.getFirst().get("user_name"));
        ObjectNode failFrame = fixture("FAIL", null, null, nullableMain);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> run(failFrame, List.of(row(nullableMain, null, new BigDecimal("1"))),
                        List.of(row(LOOKUP, 1L, "alice", 1L)), null));
        assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage());
    }

    private static ObjectNode fixture(String onMissing, Integer maxRows, Integer maxBufferBytes) {
        return fixture(onMissing, maxRows, maxBufferBytes, MAIN);
    }

    private static ObjectNode fixture(String onMissing, Integer maxRows, Integer maxBufferBytes, ArrayNode mainFields) {
        ObjectNode config = lookupConfig("id", "uid", "name", "user_name", onMissing, maxRows, maxBufferBytes);
        return frame("file-dag-v3",
                List.of(new Source("read_a", "/fixture/main", mainFields), new Source("read_b", "/fixture/state", LOOKUP)),
                List.of(operator("lk", "LOOKUP", config)),
                edges(new String[]{"e1", "read_a", "lk", "main"}, new String[]{"e2", "read_b", "lk", "lookup"},
                        new String[]{"e3", "lk", "write", "in"}),
                List.of(step("lk", "LOOKUP", config, mainFields, "lookupFields", LOOKUP, output(mainFields, onMissing))),
                output(mainFields, onMissing));
    }

    private static ArrayNode output(String onMissing) {
        return output(MAIN, onMissing);
    }

    private static ArrayNode output(ArrayNode mainFields, String onMissing) {
        ArrayNode output = WorkerJson.JSON.createArrayNode();
        for (var field : mainFields) output.add(field.deepCopy());
        output.add(stringField("user_name", true, 2000));
        return output;
    }

    private static ObjectNode identityMapConfig(ArrayNode fields) {
        ObjectNode config = WorkerJson.JSON.createObjectNode();
        ArrayNode mappings = config.putArray("mappings");
        for (var field : fields) mappings.addObject().put("source", field.get("name").asText()).put("target", field.get("name").asText());
        return config;
    }

    private static ObjectNode mapStep(String id, ArrayNode input, ArrayNode output) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", id).put("kind", "MAP");
        step.set("config", identityMapConfig(input));
        step.set("inputFields", input.deepCopy());
        step.set("outputFields", output.deepCopy());
        return step;
    }

    private static List<TypedRecord> run(ObjectNode frame, List<TypedRecord> mainRows, List<TypedRecord> lookupRows,
                                         NodeMetrics metrics) throws Exception {
        List<TypedRecord> delivered = new ArrayList<>();
        runInto(frame, mainRows, lookupRows, delivered, metrics);
        return delivered;
    }

    private static void runInto(ObjectNode frame, List<TypedRecord> mainRows, List<TypedRecord> lookupRows,
                                List<TypedRecord> delivered, NodeMetrics metrics) throws Exception {
        WorkerStart start = WorkerStart.parse(rehash(frame));
        Map<String, RecordSource> sources = new LinkedHashMap<>();
        sources.put("read_a", rows(mainRows));
        sources.put("read_b", rows(lookupRows));
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, sources,
                start.fileDagPlan.records.budgets(), hooks(), System.nanoTime(), metrics)) {
            source.read(delivered::add);
        }
    }

    private static RecordSource rows(List<TypedRecord> rows) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { for (TypedRecord row : rows) consumer.accept(row); }
            public void close() { }
        };
    }

    private static RecordSource recording(String id, List<TypedRecord> rows, List<String> order) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception {
                order.add(id);
                for (TypedRecord row : rows) consumer.accept(row);
            }
            public void close() { }
        };
    }

    private static NodeMetrics.Snapshot count(NodeMetrics metrics, String nodeId) {
        return metrics.snapshots().stream().filter(snapshot -> nodeId.equals(snapshot.nodeId())).findFirst().orElseThrow();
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
