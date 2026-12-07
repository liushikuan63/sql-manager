package com.sqlmanager.etl.runtime;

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
            "NUMBER", "TEXT", "DATE", "ASSERT", "UNION_ALL");

    enum Outcome { OUTPUT, DROPPED, REJECTED }
    enum ErrorCode { TRANSFORM_VALUE_INVALID, SOURCE_READ_FAILED, SINK_WRITE_FAILED, CANCELLED, TIMEOUT }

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
