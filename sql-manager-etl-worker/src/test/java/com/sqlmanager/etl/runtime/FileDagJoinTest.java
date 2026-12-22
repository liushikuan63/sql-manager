package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.DagOperatorFailure;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.etl.runtime.FileDagLookupJoinTestSupport.*;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class FileDagJoinTest {
    private static final ArrayNode LEFT = fields(intField("id", false), decimalField("amount", false, 30, 8));
    private static final ArrayNode RIGHT = fields(intField("uid", false), stringField("name", true, 2000));

    @Test void item12InnerOneByOne() throws Exception {
        List<TypedRecord> rows = run(fixture("INNER", null, null, null),
                List.of(row(LEFT, 1L, new BigDecimal("1"))), List.of(row(RIGHT, 1L, "alice")), null);
        assertEquals(1, rows.size());
        assertEquals("alice", rows.getFirst().get("user_name"));
    }

    @Test void item13InnerOneByThreeExpandsInInsertionOrder() throws Exception {
        List<TypedRecord> rows = run(fixture("INNER", null, null, null),
                List.of(row(LEFT, 1L, new BigDecimal("1"))),
                List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b"), row(RIGHT, 1L, "c")), null);
        assertEquals(List.of("a", "b", "c"), rows.stream().map(r -> r.get("user_name")).toList());
    }

    @Test void item14InnerThreeByThree() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> rows = run(fixture("INNER", null, null, null),
                List.of(row(LEFT, 1L, new BigDecimal("1")), row(LEFT, 1L, new BigDecimal("2")), row(LEFT, 1L, new BigDecimal("3"))),
                List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b"), row(RIGHT, 1L, "c")), metrics);
        assertEquals(9, rows.size());
        assertEquals(3, count(metrics, "jn").input());
        assertEquals(9, count(metrics, "jn").output());
        assertEquals(0, count(metrics, "jn").dropped());
    }

    @Test void item15InnerZeroByNDropsEveryLeftRow() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> rows = run(fixture("INNER", null, null, null),
                List.of(row(LEFT, 9L, new BigDecimal("1")), row(LEFT, 8L, new BigDecimal("2"))),
                List.of(row(RIGHT, 1L, "a")), metrics);
        assertTrue(rows.isEmpty());
        assertEquals(2, count(metrics, "jn").input());
        assertEquals(0, count(metrics, "jn").output());
        assertEquals(2, count(metrics, "jn").dropped());
    }

    @Test void item16LeftNByZeroEmitsNullRightProjection() throws Exception {
        List<TypedRecord> rows = run(fixture("LEFT", null, null, null),
                List.of(row(LEFT, 9L, new BigDecimal("1")), row(LEFT, 8L, new BigDecimal("2"))),
                List.of(row(RIGHT, 1L, "a")), null);
        assertEquals(2, rows.size());
        assertNull(rows.get(0).get("user_name"));
        assertNull(rows.get(1).get("user_name"));
    }

    @Test void item17NullKeysNeverMatch() throws Exception {
        ArrayNode nullableLeft = fields(intField("id", true), decimalField("amount", false, 30, 8));
        NodeMetrics innerMetrics = new NodeMetrics();
        List<TypedRecord> inner = run(fixture("INNER", null, null, null, nullableLeft),
                List.of(row(nullableLeft, null, new BigDecimal("1"))), List.of(row(RIGHT, 1L, "a")), innerMetrics);
        assertTrue(inner.isEmpty());
        assertEquals(1, count(innerMetrics, "jn").dropped());
        List<TypedRecord> left = run(fixture("LEFT", null, null, null, nullableLeft),
                List.of(row(nullableLeft, null, new BigDecimal("1"))), List.of(row(RIGHT, 1L, "a")), null);
        assertEquals(1, left.size());
        assertNull(left.getFirst().get("user_name"));
    }

    @Test void item18FanoutBoundaryPassesAndOneMoreFails() throws Exception {
        ObjectNode exact = fixture("INNER", null, null, 3);
        assertEquals(3, run(exact, List.of(row(LEFT, 1L, new BigDecimal("1"))),
                List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b"), row(RIGHT, 1L, "c")), null).size());
        ObjectNode over = fixture("INNER", null, null, 3);
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(over, List.of(row(LEFT, 1L, new BigDecimal("1"))),
                        List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b"), row(RIGHT, 1L, "c"), row(RIGHT, 1L, "d")), null));
        assertEquals(FailureCode.JOIN_CARDINALITY_EXCEEDED, failure.code());
    }

    @Test void item19OutputRowBoundaryPassesAndOneMoreFails() throws Exception {
        ObjectNode exact = fixture("INNER", 4, null, null);
        assertEquals(4, run(exact, List.of(row(LEFT, 1L, new BigDecimal("1")), row(LEFT, 1L, new BigDecimal("2"))),
                List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b")), null).size());
        ObjectNode over = fixture("INNER", 3, null, null);
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(over, List.of(row(LEFT, 1L, new BigDecimal("1")), row(LEFT, 1L, new BigDecimal("2"))),
                        List.of(row(RIGHT, 1L, "a"), row(RIGHT, 1L, "b")), null));
        assertEquals(FailureCode.JOIN_CARDINALITY_EXCEEDED, failure.code());
    }

    @Test void leftCountsAllOutputsIncludingMissesAndNullKeysBeforeSecondDelivery() throws Exception {
        ArrayNode nullableLeft = fields(intField("id", true), decimalField("amount", false, 30, 8));
        TypedRecord hit = row(nullableLeft, 1L, BigDecimal.ONE);
        TypedRecord miss = row(nullableLeft, 2L, BigDecimal.ONE);
        TypedRecord noKey = row(nullableLeft, null, BigDecimal.ONE);
        List<TypedRecord> right = List.of(row(RIGHT, 1L, "match"));
        for (List<TypedRecord> pair : List.of(List.of(miss, miss), List.of(hit, miss), List.of(miss, hit),
                List.of(noKey, noKey), List.of(hit, noKey), List.of(noKey, hit))) {
            NodeMetrics metrics = new NodeMetrics();
            DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                    () -> run(fixture("LEFT", 1, null, null, nullableLeft), pair, right, metrics));
            assertEquals(FailureCode.JOIN_CARDINALITY_EXCEEDED, failure.code());
            assertEquals(2, count(metrics, "jn").input());
            assertEquals(1, count(metrics, "jn").output());
        }
        List<TypedRecord> inner = run(fixture("INNER", 1, null, null, nullableLeft),
                List.of(noKey, miss, hit, miss), right, null);
        assertEquals(1, inner.size());
        assertEquals("match", inner.getFirst().get("user_name"));
    }

    @Test void leftReservesWholeFanoutAfterOnePaddedRow() throws Exception {
        List<TypedRecord> left = List.of(row(LEFT, 9L, BigDecimal.ONE), row(LEFT, 1L, BigDecimal.ONE));
        List<TypedRecord> right = List.of(row(RIGHT, 1L, "first"), row(RIGHT, 1L, "second"));
        NodeMetrics metrics = new NodeMetrics();
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(fixture("LEFT", 2, null, null), left, right, metrics));
        assertEquals(FailureCode.JOIN_CARDINALITY_EXCEEDED, failure.code());
        assertEquals(1, count(metrics, "jn").output());
        List<TypedRecord> exact = run(fixture("LEFT", 3, null, null), left, right, null);
        assertEquals(3, exact.size());
        assertNull(exact.getFirst().get("user_name"));
        assertEquals("first", exact.get(1).get("user_name"));
        assertEquals("second", exact.get(2).get("user_name"));
    }

    @Test void item20RightByteBudgetOverflowFails() throws Exception {
        ObjectNode frame = fixture("INNER", null, 1024, null);
        DagOperatorFailure failure = assertThrows(DagOperatorFailure.class,
                () -> run(frame, List.of(row(LEFT, 1L, new BigDecimal("1"))),
                        List.of(row(RIGHT, 1L, "x".repeat(1100))), null));
        assertEquals(FailureCode.JOIN_LIMIT_EXCEEDED, failure.code());
    }

    @Test void item21DuplicateOutputNameWithoutAsIsRejectedAtParse() throws Exception {
        ArrayNode right = fields(intField("id", false), stringField("name", true, 50));
        ObjectNode config = WorkerJson.JSON.createObjectNode().put("type", "INNER");
        config.putArray("keys").addObject().put("left", "id").put("right", "id");
        ObjectNode frame = frame("file-dag-v4",
                List.of(new Source("read_a", "/fixture/main", LEFT), new Source("read_b", "/fixture/state", right)),
                List.of(operator("jn", "JOIN", config)),
                edges(new String[]{"e1", "read_a", "jn", "left"}, new String[]{"e2", "read_b", "jn", "right"},
                        new String[]{"e3", "jn", "write", "in"}),
                List.of(step("jn", "JOIN", config, LEFT, "rightFields", right, LEFT)),
                LEFT);
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void item22CapabilityIsRecomputedFromKinds() throws Exception {
        assertNotNull(WorkerStart.parse(rehash(fixture("INNER", null, null, null))).fileDagPlan);
        assertNotNull(WorkerStart.parse(rehash(lookupFrame())).fileDagPlan);
        assertNotNull(WorkerStart.parse(rehash(stringFrame())).fileDagPlan);
        ObjectNode wrong = fixture("INNER", null, null, null);
        object(wrong, "/snapshot").put("capabilityVersion", "file-dag-v3");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(wrong)));
    }

    @Test void item23V4ResultCarriesCardinalityVersionTwoAndV3DoesNot() throws Exception {
        ObjectNode join = fixture("INNER", null, null, null);
        WorkerStart joinStart = WorkerStart.parse(rehash(join));
        assertEquals(2, joinStart.cardinalityVersion);
        ByteArrayOutputStream joinOutput = new ByteArrayOutputStream();
        new PipeExecutionHooks(joinStart, lines(ack(join, 1, "ACKNOWLEDGED")), joinOutput)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 1, 3, 32, 5));
        ObjectNode joinResult = frames(joinOutput).getFirst();
        assertEquals(2, joinResult.get("cardinalityVersion").intValue());
        assertEquals(1, joinResult.get("readRows").longValue());
        assertEquals(3, joinResult.get("batchedRows").longValue());

        ObjectNode lookup = lookupFrame();
        WorkerStart lookupStart = WorkerStart.parse(rehash(lookup));
        assertEquals(0, lookupStart.cardinalityVersion);
        ByteArrayOutputStream lookupOutput = new ByteArrayOutputStream();
        new PipeExecutionHooks(lookupStart, lines(ack(lookup, 1, "ACKNOWLEDGED")), lookupOutput)
                .result(new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE,
                        ExecutionResult.TargetState.COMMITTED, 1, 1, 16, 5));
        assertFalse(frames(lookupOutput).getFirst().has("cardinalityVersion"));
    }

    @Test void item24LookupAndJoinInOneV4GraphRuns() throws Exception {
        ArrayNode main = fields(intField("id", false));
        ArrayNode lookupFields = fields(intField("uid", false), stringField("name", true, 20));
        ArrayNode rightFields = fields(intField("uid", false), stringField("label", true, 20));
        ObjectNode lookupConfig = lookupConfig("id", "uid", "name", "user_name", "FAIL", null, null);
        ObjectNode joinConfig = joinConfig("INNER", "id", "uid", "label", "user_label", null, null, null);
        ArrayNode lookupOutput = fields(intField("id", false), stringField("user_name", true, 20));
        ArrayNode output = fields(intField("id", false), stringField("user_name", true, 20), stringField("user_label", true, 20));
        ObjectNode frame = frame("file-dag-v4",
                List.of(new Source("read_a", "/fixture/main", main), new Source("read_b", "/fixture/lookup", lookupFields),
                        new Source("read_c", "/fixture/right", rightFields)),
                List.of(operator("lk", "LOOKUP", lookupConfig), operator("jn", "JOIN", joinConfig)),
                edges(new String[]{"e1", "read_a", "lk", "main"}, new String[]{"e2", "read_b", "lk", "lookup"},
                        new String[]{"e3", "lk", "jn", "left"}, new String[]{"e4", "read_c", "jn", "right"},
                        new String[]{"e5", "jn", "write", "in"}),
                List.of(step("lk", "LOOKUP", lookupConfig, main, "lookupFields", lookupFields, lookupOutput),
                        step("jn", "JOIN", joinConfig, lookupOutput, "rightFields", rightFields, output)),
                output);
        List<TypedRecord> rows = runThree(frame, List.of(row(main, 1L)), List.of(row(lookupFields, 1L, "alice")),
                List.of(row(rightFields, 1L, "VIP")), null);
        assertEquals(1, rows.size());
        assertEquals("alice", rows.getFirst().get("user_name"));
        assertEquals("VIP", rows.getFirst().get("user_label"));
    }

    private static ObjectNode fixture(String type, Integer maxOutputRows, Integer maxBufferBytes, Integer maxFanout) {
        return fixture(type, maxOutputRows, maxBufferBytes, maxFanout, LEFT);
    }

    private static ObjectNode fixture(String type, Integer maxOutputRows, Integer maxBufferBytes, Integer maxFanout,
                                      ArrayNode leftFields) {
        ObjectNode config = joinConfig(type, "id", "uid", "name", "user_name", maxOutputRows, maxBufferBytes, maxFanout);
        return frame("file-dag-v4",
                List.of(new Source("read_a", "/fixture/main", leftFields), new Source("read_b", "/fixture/state", RIGHT)),
                List.of(operator("jn", "JOIN", config)),
                edges(new String[]{"e1", "read_a", "jn", "left"}, new String[]{"e2", "read_b", "jn", "right"},
                        new String[]{"e3", "jn", "write", "in"}),
                List.of(step("jn", "JOIN", config, leftFields, "rightFields", RIGHT, output(leftFields, type))),
                output(leftFields, type));
    }

    private static ArrayNode output(ArrayNode leftFields, String type) {
        ArrayNode output = WorkerJson.JSON.createArrayNode();
        for (var field : leftFields) output.add(field.deepCopy());
        output.add(stringField("user_name", true, 2000));
        return output;
    }

    private static ObjectNode lookupFrame() {
        ArrayNode main = fields(intField("id", false));
        ArrayNode lookupFields = fields(intField("uid", false), stringField("name", true, 20));
        ObjectNode config = lookupConfig("id", "uid", "name", "user_name", "NULL", null, null);
        ArrayNode output = fields(intField("id", false), stringField("user_name", true, 20));
        return frame("file-dag-v3",
                List.of(new Source("read_a", "/fixture/main", main), new Source("read_b", "/fixture/lookup", lookupFields)),
                List.of(operator("lk", "LOOKUP", config)),
                edges(new String[]{"e1", "read_a", "lk", "main"}, new String[]{"e2", "read_b", "lk", "lookup"},
                        new String[]{"e3", "lk", "write", "in"}),
                List.of(step("lk", "LOOKUP", config, main, "lookupFields", lookupFields, output)), output);
    }

    private static ObjectNode stringFrame() {
        ArrayNode fields = fields(intField("id", false), stringField("name", true, 20));
        ObjectNode union = WorkerJson.JSON.createObjectNode().put("id", "merge").put("kind", "UNION_ALL");
        union.putObject("config");
        ObjectNode stringConfig = WorkerJson.JSON.createObjectNode();
        stringConfig.putArray("fields").addObject().put("name", "name").put("action", "UPPER");
        ObjectNode string = operator("upper", "STRING", stringConfig);
        ObjectNode unionStep = WorkerJson.JSON.createObjectNode().put("nodeId", "merge").put("kind", "UNION_ALL");
        unionStep.putObject("config");
        unionStep.set("inputFields", fields.deepCopy());
        unionStep.set("outputFields", fields.deepCopy());
        ObjectNode stringStep = WorkerJson.JSON.createObjectNode().put("nodeId", "upper").put("kind", "STRING");
        stringStep.set("config", stringConfig.deepCopy());
        stringStep.set("inputFields", fields.deepCopy());
        stringStep.set("outputFields", fields.deepCopy());
        return frame("file-dag-v2",
                List.of(new Source("read_a", "/fixture/a", fields), new Source("read_b", "/fixture/b", fields)),
                List.of(union, string),
                edges(new String[]{"e1", "read_a", "merge", "in0"}, new String[]{"e2", "read_b", "merge", "in1"},
                        new String[]{"e3", "merge", "upper", "in"}, new String[]{"e4", "upper", "write", "in"}),
                List.of(unionStep, stringStep), fields);
    }

    private static List<TypedRecord> run(ObjectNode frame, List<TypedRecord> left, List<TypedRecord> right,
                                         NodeMetrics metrics) throws Exception {
        return runSources(frame, Map.of("read_a", left, "read_b", right), metrics);
    }

    private static List<TypedRecord> runThree(ObjectNode frame, List<TypedRecord> first, List<TypedRecord> second,
                                              List<TypedRecord> third, NodeMetrics metrics) throws Exception {
        return runSources(frame, Map.of("read_a", first, "read_b", second, "read_c", third), metrics);
    }

    private static List<TypedRecord> runSources(ObjectNode frame, Map<String, List<TypedRecord>> input, NodeMetrics metrics)
            throws Exception {
        WorkerStart start = WorkerStart.parse(rehash(frame));
        Map<String, RecordSource> sources = new LinkedHashMap<>();
        for (Map.Entry<String, List<TypedRecord>> entry : input.entrySet()) sources.put(entry.getKey(), rows(entry.getValue()));
        List<TypedRecord> delivered = new ArrayList<>();
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, sources,
                start.fileDagPlan.records.budgets(), hooks(), System.nanoTime(), metrics)) {
            source.read(delivered::add);
        }
        return delivered;
    }

    private static RecordSource rows(List<TypedRecord> rows) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { for (TypedRecord row : rows) consumer.accept(row); }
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
