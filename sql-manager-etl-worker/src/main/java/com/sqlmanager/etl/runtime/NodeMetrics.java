package com.sqlmanager.etl.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Run-owned observations, never evidence of a target commit. No row or exception text is retained. */
final class NodeMetrics {
    static final int VERSION = 1;
    static final int MAX_NODES = 32;
    private static final Set<String> KINDS = Set.of("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE",
            "FILE_SINK", "JDBC_SINK", "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING",
            "NUMBER", "TEXT", "DATE", "ASSERT", "UNION_ALL");

    enum Outcome { OUTPUT, DROPPED, REJECTED }
    enum ErrorCode { TRANSFORM_VALUE_INVALID }

    record ErrorDetail(ErrorCode code, Integer ruleIndex, Integer fieldIndex) {
        ErrorDetail {
            if (code == null || !index(ruleIndex) || !index(fieldIndex)) throw invalid();
        }
        private static boolean index(Integer value) { return value == null || value >= 0 && value < 256; }
    }

    record Snapshot(String nodeId, String kind, long input, long output, long dropped, long rejected,
                    ErrorDetail firstError) { }

    private static final class Counter {
        final String nodeId;
        final String kind;
        long input, output, dropped, rejected;
        ErrorDetail firstError;
        Counter(String nodeId, String kind) { this.nodeId = nodeId; this.kind = kind; }
        Snapshot snapshot() { return new Snapshot(nodeId, kind, input, output, dropped, rejected, firstError); }
    }

    private final Map<String, Counter> nodes = new LinkedHashMap<>();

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
    }

    synchronized List<Snapshot> snapshots() { return nodes.values().stream().map(Counter::snapshot).toList(); }

    private static long add(long value, long count) {
        if (count > Long.MAX_VALUE - value) throw invalid();
        return value + count;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("NODE_METRICS_INVALID"); }
}
