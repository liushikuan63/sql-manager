package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Publication fixture: EtlDagTransformContractTest.routeAllowsBufferedStagesAndFreezesThemInDependencyOrder. */
class FileDagTopologyTest {
    private static final String VIP_FIRST = "{\"id\":2,\"rank\":1,\"tag\":\"vip\"}";
    private static final String OTHER = "{\"id\":1,\"rank\":2,\"tag\":\"other\"}";
    private static final String VIP_LAST = "{\"id\":3,\"rank\":3,\"tag\":\"vip\"}";

    @ParameterizedTest
    @CsvSource({"z_order,a_unique,false", "a0,z0,true", "m33,m11,false", "m11,m33,true"})
    void bufferedRowsReachBothBranchesInOrder(String sort, String dedup, boolean swap) throws Exception {
        FileDagSnapshotPlan plan = load(sort, dedup, swap);
        Probe probe = new Probe(null);
        List<String> main = new ArrayList<>();
        try (RecordSource source = records(plan.program, plan.sink("sink_a").outboundBudgets, probe)) {
            source.read(row -> main.add(OutboundSinkExecutor.serializeRecord(plan.sink("sink_a").outboundSchema, row)));
        }
        assertEquals(List.of(VIP_FIRST, OTHER, VIP_LAST), main);
        assertEquals(List.of("src", sort, dedup, "route", "sink_a", "sink_b"), List.copyOf(plan.program.nodes.keySet()));
        for (var sink : plan.sinks.values()) {
            assertEquals(List.of("src", sort, dedup, "route", sink.nodeId), List.copyOf(sink.program.nodes.keySet()));
        }
        MultiSinkExecutor.Outcome result = probe.execute(plan);
        assertEquals("SUCCEEDED", result.primary.status().name(), () -> result.sinks.toString());
        assertEquals(3, result.primary.batchedRows());
        assertEquals(2, result.sinks.size());
        List<String> vip = List.of(VIP_FIRST, VIP_LAST);
        List<String> other = List.of(OTHER);
        List<String> a = swap ? other : vip;
        List<String> b = swap ? vip : other;
        assertEquals(List.of(a, b), probe.sent);
        receipt(result.sinks.get(0), "sink_a", "SUCCEEDED", "NONE", "COMMITTED", a, a.size());
        receipt(result.sinks.get(1), "sink_b", "SUCCEEDED", "NONE", "COMMITTED", b, b.size());
        assertEquals(List.of("sink_a", "sink_b"), probe.committed);
    }

    @Test void rejectedCommitDoesNotStartTheNextTarget() throws Exception {
        Probe probe = new Probe("sink_a");
        MultiSinkExecutor.Outcome result = probe.execute(load("z_order", "a_unique", false));
        assertEquals("FAILED", result.primary.status().name());
        assertTrue(probe.sent.isEmpty());
        assertEquals(2, result.sinks.size());
        receipt(result.sinks.get(0), "sink_a", "FAILED", "CANCELLED", "NOT_STARTED", List.of(VIP_FIRST, VIP_LAST), 0);
        receipt(result.sinks.get(1), "sink_b", "NOT_STARTED", "NONE", "NOT_STARTED", List.of(), 0);
        assertEquals(List.of("sink_a"), probe.rolledBack);
        assertEquals(List.of(), probe.committed);
    }

    @Test void secondFailurePreservesTheFirstTargetsReceipt() throws Exception {
        Probe probe = new Probe("sink_b");
        MultiSinkExecutor.Outcome result = probe.execute(load("z_order", "a_unique", false));
        assertEquals("PARTIALLY_COMMITTED", result.primary.targetState().name());
        assertEquals(List.of(List.of(VIP_FIRST, VIP_LAST)), probe.sent);
        receipt(result.sinks.get(0), "sink_a", "SUCCEEDED", "NONE", "COMMITTED", List.of(VIP_FIRST, VIP_LAST), 2);
        receipt(result.sinks.get(1), "sink_b", "FAILED", "CANCELLED", "NOT_STARTED", List.of(OTHER), 0);
        assertEquals(List.of("sink_a"), probe.committed);
        assertEquals(List.of("sink_b"), probe.rolledBack);
    }

    private static FileDagSnapshotPlan load(String sort, String dedup, boolean swap) throws IOException {
        try (var stream = FileDagTopologyTest.class.getResourceAsStream("/dag-sort-route-v7.json")) {
            assertNotNull(stream);
            String json = new String(stream.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("z_order", sort).replace("a_unique", dedup);
            JsonNode snapshot = WorkerJson.JSON.readTree(json);
            // Keep the published identities in targetKeys as an independent oracle. Derive
            // per-sink identities from the HTTP descriptors instead of duplicating them.
            JsonNode sinks = snapshot.at("/plan/sinks");
            assertEquals(2, sinks.size());
            for (int i = 0; i < sinks.size(); i++) {
                ObjectNode sink = (ObjectNode) sinks.get(i);
                String identity = httpTargetIdentity(sink.get("config"));
                assertEquals(snapshot.get("targetKeys").get(i).textValue(), identity);
                sink.put("targetKey", identity);
            }
            if (swap) {
                ((ObjectNode) snapshot.at("/definition/edges/0")).put("target", "sink_b");
                ((ObjectNode) snapshot.at("/definition/edges/1")).put("target", "sink_a");
            }
            return FileDagSnapshotPlan.parse(snapshot);
        }
    }

    private static String httpTargetIdentity(JsonNode config) {
        String descriptor = "HTTP|" + config.get("method").textValue() + "|" + config.get("url").textValue();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(descriptor.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static RecordSource records(FileDagProgram program, JdbcBudgets budgets, Probe probe) {
        var schema = program.nodes.get("src").schema();
        RecordSource input = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                consumer.accept(new TypedRecord(schema, List.of(1L, 5L, "vip")));
                consumer.accept(new TypedRecord(schema, List.of(3L, 3L, "vip")));
                consumer.accept(new TypedRecord(schema, List.of(2L, 1L, "vip")));
                consumer.accept(new TypedRecord(schema, List.of(1L, 2L, "other")));
            }
            @Override public void close() { }
        };
        return new FileDagRecordSource(program, Map.of("src", input), budgets, probe, System.nanoTime());
    }

    private static void receipt(JsonNode result, String id, String status, String code, String target,
                                List<String> rows, int written) {
        assertEquals(id, result.get("nodeId").textValue());
        assertEquals(status, result.get("status").textValue());
        assertEquals(code, result.get("code").textValue());
        assertEquals(target, result.get("targetState").textValue());
        assertEquals(rows.size(), result.get("readRows").longValue());
        assertEquals(written, result.get("batchedRows").longValue());
        assertEquals(rows.stream().mapToLong(s -> s.getBytes(StandardCharsets.UTF_8).length).sum(),
                result.get("valueBytes").longValue());
    }

    private static final class Probe implements ExecutionHooks, MultiSinkExecutor.SinkSelection {
        private final List<List<String>> sent = new ArrayList<>();
        private final List<String> committed = new ArrayList<>();
        private final List<String> rolledBack = new ArrayList<>();
        private final String reject;
        private String current;

        Probe(String reject) { this.reject = reject; }
        MultiSinkExecutor.Outcome execute(FileDagSnapshotPlan plan) {
            OutboundSinkExecutor outbound = new OutboundSinkExecutor((kind, cfg, batch) -> {
                assertEquals("https://example.invalid/" + current, cfg.path("url").asText());
                sent.add(batch.stream().map(OutboundTransport.Message::payload).toList());
            });
            return new MultiSinkExecutor(outbound).execute(plan, sink -> records(sink.program, sink.outboundBudgets, this),
                    id -> fail("unexpected JDBC"), this, this, System.nanoTime(), null);
        }
        @Override public void selectSink(String sinkNodeId) { current = sinkNodeId; }
        @Override public void clearSink() { current = null; }
        @Override public void checkMayWrite() { }
        @Override public CommitDecision beforeCommit() {
            return current.equals(reject) ? CommitDecision.REJECTED : CommitDecision.ACKNOWLEDGED;
        }
        @Override public void afterCommit() { committed.add(current); }
        @Override public void afterRollback() { rolledBack.add(current); }
        @Override public void outcomeUnknown() { fail("unexpected unknown outcome"); }
    }
}
