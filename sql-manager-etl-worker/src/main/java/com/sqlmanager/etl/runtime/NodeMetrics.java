package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.JdbcObservations;
import com.sqlmanager.etl.connector.jdbc.FailureCode;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Run-owned observations, never evidence of a target commit. No row or exception text is retained. */
final class NodeMetrics {
    static final int VERSION = 1;
    static final int MAX_NODES = 32;
    static final int MAX_EVENTS = 8;
    private static final Set<String> KINDS = Set.of("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE",
            "FILE_SINK", "JDBC_SINK", "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING",
            "NUMBER", "TEXT", "DATE", "ASSERT", "UNION_ALL", "SORT", "DEDUP", "GROUP_BY", "LOOKUP", "JOIN",
            "ROUTE", "MASK", "EXPRESSION", "JSON_EXTRACT", "UNNEST",
            "KAFKA_SINK", "RABBITMQ_SINK", "ROCKETMQ_SINK", "HTTP_SINK",
            "ELASTICSEARCH_SINK", "REDIS_SINK", "OBJECT_STORAGE_SINK");

    enum Outcome { OUTPUT, DROPPED, REJECTED }
    enum ErrorCode { TRANSFORM_VALUE_INVALID, SOURCE_READ_FAILED, SINK_WRITE_FAILED, CANCELLED, TIMEOUT,
        STATE_LIMIT_EXCEEDED, LOOKUP_DUPLICATE_KEY, LOOKUP_LIMIT_EXCEEDED, JOIN_LIMIT_EXCEEDED,
        JOIN_CARDINALITY_EXCEEDED }

    record ErrorDetail(ErrorCode code, Integer ruleIndex, Integer fieldIndex) {
        ErrorDetail {
            if (code == null || !index(ruleIndex) || !index(fieldIndex)) throw invalid();
        }
        private static boolean index(Integer value) { return value == null || value >= 0 && value < 256; }
    }

    record Snapshot(String nodeId, String kind, long input, long output, long dropped, long rejected,
                    ErrorDetail firstError) { }
    record Event(long seq, ErrorCode code, String nodeId, Integer ruleIndex, Integer fieldIndex, long elapsedMillis) { }

    private static final class Counter {
        final String nodeId;
        final String kind;
        long input, output, dropped, rejected;
        ErrorDetail firstError;
        Counter(String nodeId, String kind) { this.nodeId = nodeId; this.kind = kind; }
        Snapshot snapshot() { return new Snapshot(nodeId, kind, input, output, dropped, rejected, firstError); }
    }

    private final Map<String, Counter> nodes = new LinkedHashMap<>();
    private final long started = System.nanoTime();
    private final List<Event> events = new ArrayList<>();
    private boolean eventsTruncated;

    static NodeMetrics fromSnapshot(com.fasterxml.jackson.databind.JsonNode snapshot) throws java.io.IOException {
        NodeMetrics metrics = new NodeMetrics();
        // EXP-11C: a file-dag-v5 snapshot keeps the user graph (with SUBFLOW nodes) in `definition`
        // and the executed, subflow-free graph in `expandedDefinition`. Diagnostics describe the
        // executed nodes only, exactly like every other capability.
        com.fasterxml.jackson.databind.JsonNode graph = WorkerJson.object(snapshot, "definition");
        if (FileDagProgram.SUBFLOW_CAPABILITY.equals(snapshot.path("capabilityVersion").asText())
                && snapshot.path("expandedDefinition").isObject()) {
            graph = snapshot.get("expandedDefinition");
        }
        for (var node : WorkerJson.array(graph, "nodes", 1, MAX_NODES)) {
            metrics.register(SnapshotPlan.nodeId(node, "id"), WorkerJson.text(node, "kind", 32, false));
        }
        return metrics;
    }

    synchronized void register(String nodeId, String kind) {
        if (nodeId == null || !nodeId.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}") || kind == null || !KINDS.contains(kind)) throw invalid();
        Counter existing = nodes.get(nodeId);
        if (existing != null) {
            if (!existing.kind.equals(kind)) throw invalid();
            return;
        }
        if (nodes.size() == MAX_NODES) throw invalid();
        nodes.put(nodeId, new Counter(nodeId, kind));
    }

    synchronized void record(String nodeId, Outcome outcome, long count, ErrorDetail error) {
        Counter node = nodes.get(nodeId);
        if (node == null || outcome == null || count < 0
                || error != null && (outcome != Outcome.REJECTED || count == 0)) throw invalid();
        // Compute both before assigning either: overflow cannot leave a half-updated observation.
        long input = add(node.input, count);
        long selected = add(switch (outcome) {
            case OUTPUT -> node.output;
            case DROPPED -> node.dropped;
            case REJECTED -> node.rejected;
        }, count);
        node.input = input;
        switch (outcome) {
            case OUTPUT -> node.output = selected;
            case DROPPED -> node.dropped = selected;
            case REJECTED -> node.rejected = selected;
        }
        if (node.firstError == null && error != null) node.firstError = error;
        if (error != null) log(error.code(), nodeId, error.ruleIndex(), error.fieldIndex());
    }

    synchronized List<Snapshot> snapshots() { return nodes.values().stream().map(Counter::snapshot).toList(); }

    /** A sink can have unresolved inputs. Never manufacture per-row rejections for a failed batch. */
    synchronized void input(String nodeId, long count) {
        Counter node = nodes.get(nodeId);
        if (node == null || count < 0) throw invalid();
        node.input = add(node.input, count);
    }

    synchronized void complete(String nodeId, Outcome outcome, long count, ErrorDetail error) {
        Counter node = nodes.get(nodeId);
        if (node == null || outcome == null || count < 0
                || error != null && (outcome != Outcome.REJECTED || count == 0)
                || count > node.input - node.output - node.dropped - node.rejected) throw invalid();
        switch (outcome) {
            case OUTPUT -> node.output += count;
            case DROPPED -> node.dropped += count;
            case REJECTED -> node.rejected += count;
        }
        if (node.firstError == null && error != null) node.firstError = error;
        if (error != null) log(error.code(), nodeId, error.ruleIndex(), error.fieldIndex());
    }

    /** JOIN and UNNEST may emit more output rows than input rows. */
    synchronized void recordJoin(String nodeId, long input, long output, long dropped) {
        Counter node = nodes.get(nodeId);
        if (node == null || (!"JOIN".equals(node.kind) && !"UNNEST".equals(node.kind)) || input < 0 || output < 0 || dropped < 0) throw invalid();
        node.input = add(node.input, input);
        node.output = add(node.output, output);
        node.dropped = add(node.dropped, dropped);
    }

    JdbcObservations jdbc(String source, String map, String sink) {
        return new JdbcObservations() {
            public void sourceOutput() { record(source, Outcome.OUTPUT, 1, null); }
            public void mappingInput() { input(map, 1); }
            public void mappingOutput() { complete(map, Outcome.OUTPUT, 1, null); }
            public void sinkInput() { input(sink, 1); }
            public void sinkOutput(long count) { complete(sink, Outcome.OUTPUT, count, null); }
            public void failed(Stage stage, FailureCode code) {
                if (stage == Stage.MAP && (code == FailureCode.INVALID_VALUE || code == FailureCode.SCHEMA_DRIFT)) {
                    complete(map, Outcome.REJECTED, 1, new ErrorDetail(ErrorCode.TRANSFORM_VALUE_INVALID, null, null));
                } else if (stage == Stage.SOURCE) failure(source, false, code);
                else if (stage == Stage.SINK) failure(sink, true, code);
            }
        };
    }

    JdbcObservations jdbcSink(String sink) {
        return new JdbcObservations() {
            public void sinkInput() { input(sink, 1); }
            public void sinkOutput(long count) { complete(sink, Outcome.OUTPUT, count, null); }
            public void failed(Stage stage, FailureCode code) { if (stage == Stage.SINK) failure(sink, true, code); }
        };
    }

    void failure(String nodeId, boolean sink, FailureCode code) {
        NodeMetrics.ErrorCode mapped = switch (code) {
            case CANCELLED -> ErrorCode.CANCELLED;
            case TIMEOUT -> ErrorCode.TIMEOUT;
            case LOOKUP_DUPLICATE_KEY -> ErrorCode.LOOKUP_DUPLICATE_KEY;
            case LOOKUP_LIMIT_EXCEEDED -> ErrorCode.LOOKUP_LIMIT_EXCEEDED;
            case JOIN_LIMIT_EXCEEDED -> ErrorCode.JOIN_LIMIT_EXCEEDED;
            case JOIN_CARDINALITY_EXCEEDED -> ErrorCode.JOIN_CARDINALITY_EXCEEDED;
            default -> sink ? ErrorCode.SINK_WRITE_FAILED : ErrorCode.SOURCE_READ_FAILED;
        };
        log(mapped, nodeId, null, null);
    }
    synchronized List<Event> events() { return List.copyOf(events); }
    synchronized boolean eventsTruncated() { return eventsTruncated; }

    synchronized void log(ErrorCode code, String nodeId, Integer ruleIndex, Integer fieldIndex) {
        // Reuse the same index validation for logs; a global event cannot claim an unnamed field.
        new ErrorDetail(code, ruleIndex, fieldIndex);
        if (nodeId != null && !nodes.containsKey(nodeId) || nodeId == null && (ruleIndex != null || fieldIndex != null)) throw invalid();
        if (events.size() == MAX_EVENTS) { eventsTruncated = true; return; }
        events.add(new Event(events.size() + 1L, code, nodeId, ruleIndex, fieldIndex,
                Math.max(0, (System.nanoTime() - started) / 1_000_000)));
    }

    private static long add(long value, long count) {
        if (count > Long.MAX_VALUE - value) throw invalid();
        return value + count;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("NODE_METRICS_INVALID"); }
}
