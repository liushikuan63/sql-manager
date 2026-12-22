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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static com.sqlmanager.etl.runtime.FileDagLookupJoinTestSupport.*;
import static com.sqlmanager.etl.runtime.FileDagTestSupport.object;
import static org.junit.jupiter.api.Assertions.*;

/** Real snapshot parser, MAP, DAG routing and serial commit adapter; only transport and raw IO are in-memory. */
@Timeout(20)
class SharedDagSourcesTest {
    private static final ArrayNode RAW = fields(intField("id", false), stringField("discard", true, 65_536));
    // INT64 (8) + UTF-8 (65,528); the MAP drops the entire string before any sink sees it.
    private static final String WIDE = "界".repeat(21_842) + "xy";

    @Test void frozenFileLargerThanABatchStreamsToBothV6JdbcTargets() throws Exception {
        verifyLargeFrozenInput("file-dag-v6");
    }

    @Test void frozenFileLargerThanABatchStreamsToBothV7JdbcTargets() throws Exception {
        verifyLargeFrozenInput("file-dag-v7");
    }

    private static void verifyLargeFrozenInput(String capability) throws Exception {
        var snapshot = MultiSinkDagTest.snapshot(2).put("capabilityVersion", capability);
        if ("file-dag-v7".equals(capability)) {
            for (var sink : snapshot.at("/plan/sinks")) ((ObjectNode) sink).put("kind", "JDBC_SINK");
        }
        var fields = fields(intField("id", false), stringField("payload", false, 2048));
        object(snapshot, "/definition/nodes/0/config").set("fields", fields);
        object(snapshot, "/plan/sources/0").put("sizeBytes", 8_500_000).set("fields", fields);
        object(snapshot, "/plan/steps/0").set("inputFields", fields);
        var plan = FileDagSnapshotPlan.parse(snapshot);
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields));
        String payload = "x".repeat(2048);
        Run run = new Run();
        int[] reads = {0}, closes = {0};
        try (var sources = plan.new ReplaySources((ds, budgets) -> new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                reads[0]++;
                for (long id = 1; id <= 4097; id++) consumer.accept(new TypedRecord(schema, List.of(id, payload)));
            }
            @Override public void close() { closes[0]++; }
        }, run, run.started, null)) {
            try { sources.prepare(); }
            catch (RecordSource.LimitExceeded failure) { fail(capability + " " + failure.code(), failure); }
            assertEquals(0, sources.cachedRows());
            assertEquals(2, plan.sinks.size());
            for (var sink : plan.sinks.values()) {
                assertEquals(10_000, sink.budgets().maxRows());
                int[] count = {0};
                try (RecordSource input = sources.open(sink)) {
                    input.read(row -> {
                        assertEquals(1, row.size());
                        assertEquals((long) ++count[0], row.get("id"));
                    });
                }
                assertEquals(4097, count[0]);
            }
            assertEquals(2, reads[0]);
            assertEquals(2, closes[0]);
        }
    }

    @Test void crossProjectionRawBytesAreCheckedBeforeMapAndBeforeAnyTargetStarts() throws Exception {
        var plan = graph(4, 2, RAW);
        Rows a = wide(64);
        Rows b = wide(63);
        b.rows.add(row(RAW, 64L, WIDE + "z"));
        Run run = new Run();
        var result = run.execute(plan, Map.of("read_a", a, "read_b", b));
        run.assertRejected(result, FailureCode.BATCH_LIMIT_EXCEEDED);
        assertEquals(1, a.reads);
        assertEquals(1, a.closes);
        assertEquals(1, b.closes);
        assertEquals(64, b.deliveries);
    }

    @Test void exactEightMiBAreReplayedOncePerTargetWithNoDoubleCharging() throws Exception {
        var plan = graph(4, 2, RAW);
        Rows a = wide(64);
        Rows b = wide(64);
        Run run = new Run();
        var result = run.execute(plan, Map.of("read_a", a, "read_b", b));
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.primary.status());
        assertEquals(256, run.sent.size());
        assertEquals("{\"id\":1}", run.sent.getFirst());
        assertEquals(4, run.commits);
        assertEquals(1, a.reads);
        assertEquals(1, b.reads);
        assertEquals(1, a.closes);
        assertEquals(1, b.closes);
        assertEquals(128, run.cached);
    }

    @Test void exclusiveSourcesExceedingReplayBudgetStillStreamAndSingleSinkDoesNotBuffer() throws Exception {
        for (int sinks : List.of(1, 2, 3)) {
            Rows a = wide(129);
            Rows b = wide(1);
            Run run = new Run();
            var result = run.execute(graph(sinks, 1, RAW), Map.of("read_a", a, "read_b", b));
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.primary.status());
            assertEquals(129 + sinks - 1, run.sent.size());
            assertEquals(sinks, run.commits);
            assertEquals(1, a.reads);
            assertEquals(1, a.closes);
            assertEquals(sinks == 1 ? 0 : 1, b.reads);
            assertEquals(sinks == 3 ? 1 : 0, run.cached, "only read_b is shared and only with three targets");
        }
    }

    @Test void lateSharedReadFailureNeverLeavesAnEarlierTargetCommitted() throws Exception {
        var plan = graph(3, 1, RAW);
        Rows a = wide(1);
        Rows b = wide(1);
        b.failure = new IOException("READ_FAILED");
        Run run = new Run();
        run.assertRejected(run.execute(plan, Map.of("read_a", a, "read_b", b)), FailureCode.READ_FAILED);
        assertEquals(0, a.reads, "exclusive first sink must not start");
        assertEquals(1, b.reads);
        assertEquals(1, b.closes);
    }

    @Test void sharedRowsAreBoundedAcrossSourcesAndByEachConsumingTour() throws Exception {
        var plan = graph(4, 2, RAW, 3, 3, 3, 3);
        Rows a = wide(2);
        Rows b = wide(2);
        Run run = new Run();
        run.assertRejected(run.execute(plan, Map.of("read_a", a, "read_b", b)), FailureCode.ROW_LIMIT_EXCEEDED);
        assertEquals(2, b.deliveries);
        assertEquals(1, a.closes);
        assertEquals(1, b.closes);

        Rows shared = wide(5);
        Run smaller = new Run();
        smaller.assertRejected(smaller.execute(graph(2, 2, RAW, 8, 2), Map.of("read_a", shared)),
                FailureCode.ROW_LIMIT_EXCEEDED);
        assertEquals(3, shared.deliveries, "stop at first row refused by the later projection");
        assertEquals(1, shared.closes);
    }

    @Test void exactRowLimitAllowsEveryConsumerAndRunCannotBePreparedTwice() throws Exception {
        var plan = graph(4, 2, RAW, 2, 3, 1, 1);
        var raw = Map.of("read_a", wide(2), "read_b", wide(1));
        Run run = new Run();
        var sources = plan.new ReplaySources((ds, budgets) -> raw.get(ds.nodeId), run, run.started, null);
        try (sources) {
            sources.prepare();
            assertEquals(3, sources.cachedRows());
            assertThrows(IllegalStateException.class, sources::prepare);
            List<Long> ids = new ArrayList<>();
            for (var sink : plan.sinks.values()) {
                try (var input = sources.open(sink)) {
                    input.read(row -> ids.add((Long) row.get("id")));
                }
            }
            assertEquals(6, ids.size());
            assertEquals(1, raw.get("read_a").reads);
            assertEquals(1, raw.get("read_b").reads);
        }
        assertEquals(0, sources.cachedRows());
    }

    @Test void nullableFieldSlotsCannotBypassByteBudget() throws Exception {
        ArrayNode fields = fields(intField("id", false));
        for (int i = 1; i < 256; i++) fields.add(stringField("f" + i, true, 10));
        Object[] values = new Object[256];
        values[0] = 1L;
        Rows input = new Rows();
        input.rows.addAll(Collections.nCopies(4098, row(fields, values)));
        Run run = new Run();
        run.assertRejected(run.execute(graph(2, 2, fields), Map.of("read_a", input)), FailureCode.BATCH_LIMIT_EXCEEDED);
        assertEquals(4097, input.deliveries, "4096 * 256 slots fit despite only 32 KiB of logical values");
        assertEquals(1, input.closes);
    }

    @Test void interruptedPreflightDiscardsAllListsAndPreservesPrimaryFailure() throws Exception {
        Rows a = wide(1);
        Rows b = wide(4);
        b.closeFailure = new IOException("CLOSE_FAILED");
        Run run = new Run();
        run.cancelled = () -> b.deliveries >= 2;
        run.assertRejected(run.execute(graph(4, 2, RAW), Map.of("read_a", a, "read_b", b)), FailureCode.CANCELLED);
        assertEquals(2, b.deliveries);
        assertEquals(1, a.closes);
        assertEquals(1, b.closes);
    }

    @Test void closeFailureOrCancellationAtEofVetoesFirstTarget() throws Exception {
        var plan = graph(2, 2, RAW);
        for (boolean cancelled : List.of(false, true)) {
            Rows input = wide(1);
            Run run = new Run();
            if (cancelled) run.cancelled = () -> input.closes > 0;
            else input.closeFailure = new IOException("CLOSE_FAILED");
            run.assertRejected(run.execute(plan, Map.of("read_a", input)),
                    cancelled ? FailureCode.CANCELLED : FailureCode.READ_FAILED);
            assertEquals(1, input.closes);
        }
    }

    @Test void shortestConsumerDeadlineAppliesBeforeOpeningFirstTargetOnSharedDynamicInput() throws Exception {
        var snapshot = MultiSinkDagTest.snapshot(2).put("capabilityVersion", "file-dag-v7");
        for (var sink : snapshot.at("/plan/sinks")) ((ObjectNode) sink).put("kind", "JDBC_SINK");
        dynamicInput(snapshot, 0, 0);
        object(snapshot, "/definition/nodes/3/config").put("timeoutSeconds", 1);
        object(snapshot, "/plan/sinks/1/budgets").put("timeoutSeconds", 1);
        var plan = FileDagSnapshotPlan.parse(snapshot);
        Rows input = new Rows();
        Run run = new Run();
        run.started -= 2_000_000_000L;
        run.assertRejected(run.execute(plan, Map.of("read_a", input)), FailureCode.TIMEOUT);
        assertEquals(0, input.reads);
        assertEquals(1, input.closes);
    }

    @Test void laterExclusiveInputFailureKeepsAlreadyAcknowledgedTours() throws Exception {
        var plan = graph(3, 2, RAW);
        Rows a = wide(1);
        Rows b = wide(1);
        b.failure = new ExecutionHooks.Halt(FailureCode.CANCELLED);
        Run run = new Run();
        var result = run.execute(plan, Map.of("read_a", a, "read_b", b));
        assertEquals(ExecutionResult.Status.FAILED, result.primary.status());
        assertEquals(FailureCode.CANCELLED, result.primary.code());
        assertEquals(ExecutionResult.TargetState.PARTIALLY_COMMITTED, result.primary.targetState());
        assertEquals(2, run.commits);
        assertEquals(2, run.sent.size());
        assertEquals(1, a.reads);
        assertEquals(1, b.reads);
        assertEquals(1, a.closes);
        assertEquals(1, b.closes);
    }

    private static Rows wide(int count) throws Exception {
        Rows raw = new Rows();
        raw.rows.addAll(Collections.nCopies(count, row(RAW, 1L, WIDE)));
        return raw;
    }

    /** Each group has a different source and MAP. The second may only be needed after earlier tours. */
    private static FileDagSnapshotPlan graph(int targetCount, int firstGroup, ArrayNode raw,
                                             int... jdbcRowLimits) throws IOException {
        ObjectNode snapshot = MultiSinkDagTest.snapshot(targetCount).put("capabilityVersion", "file-dag-v7");
        ObjectNode definition = object(snapshot, "/definition");
        ObjectNode plan = object(snapshot, "/plan");
        ArrayNode nodes = definition.withArray("nodes");
        ArrayNode edges = definition.withArray("edges");
        ArrayNode sinks = plan.withArray("sinks");
        object(nodes, "/0/config").set("fields", raw);
        object(plan, "/sources/0").set("fields", raw);
        object(plan, "/steps/0").set("inputFields", raw);
        if (targetCount > firstGroup) {
            String asset = "12345678-1234-8123-8123-123456789abd";
            ObjectNode src = object(nodes, "/0").deepCopy().put("id", "read_b");
            object(src, "/config").put("assetId", asset);
            nodes.add(src).add(object(nodes, "/1").deepCopy().put("id", "project_b"));
            plan.withArray("sources").add(object(plan, "/sources/0").deepCopy().put("nodeId", "read_b").put("assetId", asset));
            plan.withArray("steps").add(object(plan, "/steps/0").deepCopy().put("nodeId", "project_b"));
            edges.add(object(edges, "/0").deepCopy().put("id", "eb").put("source", "read_b").put("target", "project_b"));
        }
        ArrayNode targets = snapshot.withArray("targetKeys").removeAll();
        for (int i = 0; i < targetCount; i++) {
            targets.add(WorkerJson.hash("target-" + i));
            if (i >= firstGroup) object(edges, "/" + (i + 1)).put("source", "project_b");
            if (jdbcRowLimits.length > 0) {
                object(nodes, "/" + (i + 2) + "/config").put("maxRows", jdbcRowLimits[i]);
                object(sinks, "/" + i).put("kind", "JDBC_SINK").put("tableIdentity", targets.get(i).textValue());
                object(sinks, "/" + i + "/budgets").put("maxRows", jdbcRowLimits[i]);
                continue;
            }
            ObjectNode node = object(nodes, "/" + (i + 2)).put("kind", "HTTP_SINK");
            ObjectNode config = node.putObject("config").put("url", "https://example.invalid/" + i);
            ObjectNode spec = WorkerJson.JSON.createObjectNode().put("kind", "HTTP_SINK")
                    .put("nodeId", node.path("id").textValue()).put("targetKey", snapshot.at("/targetKeys/" + i).textValue());
            spec.set("config", config);
            spec.set("outputFields", sinks.get(i).get("outputFields"));
            spec.set("mappings", sinks.get(i).get("mappings"));
            sinks.set(i, spec);
        }
        dynamicInput(snapshot, 0, 0);
        if (targetCount > firstGroup) dynamicInput(snapshot, targetCount + 2, 1);
        if (jdbcRowLimits.length == 0) snapshot.withArray("connections").removeAll();
        return FileDagSnapshotPlan.parse(snapshot);
    }

    private static void dynamicInput(ObjectNode snapshot, int nodeIndex, int sourceIndex) {
        String origin = "https://api.example.test/";
        ObjectNode node = object(snapshot, "/definition/nodes/" + nodeIndex).put("kind", "HTTP_SOURCE");
        ObjectNode config = object(node, "/config");
        config.remove("assetId");
        config.put("url", origin + "input/" + sourceIndex).put("maxBytes", 64 * 1024 * 1024);
        ObjectNode source = object(snapshot, "/plan/sources/" + sourceIndex);
        source.removeAll();
        source.setAll(config);
        source.put("nodeId", node.path("id").textValue()).put("kind", "HTTP_SOURCE").put("origin", origin)
                .put("policyId", "http-public-v1").put("policyHash", "a".repeat(64));
    }

    private static final class Rows implements RecordSource {
        final List<TypedRecord> rows = new ArrayList<>();
        int reads, deliveries, closes;
        Exception failure, closeFailure;
        @Override public void read(RowConsumer consumer) throws Exception {
            assertEquals(1, ++reads);
            for (TypedRecord row : rows) {
                deliveries++;
                consumer.accept(row);
            }
            if (failure != null) throw failure;
        }
        @Override public void close() throws Exception {
            closes++;
            if (closeFailure != null) throw closeFailure;
        }
    }

    private static final class Run implements ExecutionHooks, MultiSinkExecutor.SinkSelection {
        final List<String> sent = new ArrayList<>();
        int commits, selected, rollbacks;
        BooleanSupplier cancelled = () -> false;
        long cached;
        long started = System.nanoTime();
        MultiSinkExecutor.Outcome execute(FileDagSnapshotPlan plan, Map<String, Rows> raw) {
            var executor = new MultiSinkExecutor(new OutboundSinkExecutor((kind, config, batch) ->
                    batch.forEach(msg -> sent.add(msg.payload()))));
            var sources = plan.new ReplaySources((ds, budgets) -> raw.get(ds.nodeId), this, started, null);
            MultiSinkExecutor.Outcome result;
            try (sources) {
                result = executor.execute(plan, sources, id -> fail("unexpected connection"), this, this, started, null);
                cached = sources.cachedRows();
            }
            assertEquals(0, sources.cachedRows());
            assertThrows(IllegalStateException.class, () -> sources.open(plan.sinks.values().iterator().next()));
            return result;
        }
        void assertRejected(MultiSinkExecutor.Outcome result, FailureCode code) {
            assertEquals(ExecutionResult.Status.FAILED, result.primary.status(), () -> result.sinks.toString());
            assertEquals(code, result.primary.code());
            assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.primary.targetState());
            assertEquals("FAILED", result.sinks.get(0).path("status").textValue());
            assertEquals(code.name(), result.sinks.get(0).path("code").textValue());
            for (int i = 1; i < result.sinks.size(); i++) assertEquals("NOT_STARTED", result.sinks.get(i).path("status").textValue());
            assertEquals(0, result.primary.batchedRows());
            assertEquals(0, cached);
            assertEquals(0, selected);
            assertEquals(0, commits);
            assertEquals(0, rollbacks);
            assertTrue(sent.isEmpty());
        }
        @Override public void selectSink(String id) { selected++; }
        @Override public void clearSink() { }
        @Override public void checkMayWrite() throws Halt {
            if (cancelled.getAsBoolean()) throw new Halt(FailureCode.CANCELLED);
        }
        @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
        @Override public void afterCommit() { commits++; }
        @Override public void afterRollback() { rollbacks++; }
        @Override public void outcomeUnknown() { fail("unexpected unknown outcome"); }
    }
}
