package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class NodeMetricsTest {
    @Test void pendingSinkInputsAreConfirmedOnceWithoutDoublingOrInventingRejections() {
        NodeMetrics metrics = new NodeMetrics(); metrics.register("write", "JDBC_SINK");
        metrics.input("write", 3);
        metrics.complete("write", NodeMetrics.Outcome.OUTPUT, 2, null);
        var before = metrics.snapshots();
        assertEquals(3, before.getFirst().input()); assertEquals(2, before.getFirst().output());
        assertEquals(0, before.getFirst().rejected());
        safe(() -> metrics.complete("write", NodeMetrics.Outcome.OUTPUT, 2, null));
        assertEquals(before, metrics.snapshots());
        metrics.complete("write", NodeMetrics.Outcome.OUTPUT, 1, null);
        assertEquals(3, metrics.snapshots().getFirst().input());
        assertEquals(3, metrics.snapshots().getFirst().output());
    }

    @Test void jdbcAdapterUsesRealSourceMapAndSinkIdentitiesWithSafeFailureAttribution() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.register("read", "JDBC_SOURCE"); metrics.register("project", "MAP"); metrics.register("write", "JDBC_SINK");
        var observer = metrics.jdbc("read", "project", "write");
        observer.sourceOutput(); observer.mappingInput(); observer.mappingOutput(); observer.sinkInput();
        observer.failed(com.sqlmanager.etl.connector.jdbc.JdbcObservations.Stage.SINK,
                com.sqlmanager.etl.connector.jdbc.FailureCode.WRITE_FAILED);
        assertEquals(1, metrics.snapshots().get(0).output());
        assertEquals(1, metrics.snapshots().get(1).output());
        assertEquals(1, metrics.snapshots().get(2).input());
        assertEquals(0, metrics.snapshots().get(2).output()); assertEquals(0, metrics.snapshots().get(2).rejected());
        assertEquals("write", metrics.events().getFirst().nodeId());
        assertEquals(NodeMetrics.ErrorCode.SINK_WRITE_FAILED, metrics.events().getFirst().code());
    }

    @Test void emptyAndZeroAreValidAndSnapshotsAreDetached() {
        NodeMetrics metrics = new NodeMetrics();
        assertTrue(metrics.snapshots().isEmpty());
        metrics.register("map_1", "MAP");
        metrics.register("map_1", "MAP");
        List<NodeMetrics.Snapshot> before = metrics.snapshots();
        assertEquals(new NodeMetrics.Snapshot("map_1", "MAP", 0, 0, 0, 0, null), before.getFirst());
        metrics.record("map_1", NodeMetrics.Outcome.OUTPUT, 0, null);
        metrics.record("map_1", NodeMetrics.Outcome.OUTPUT, 2, null);
        assertEquals(0, before.getFirst().input());
        assertThrows(UnsupportedOperationException.class, before::clear);
        assertEquals(2, metrics.snapshots().getFirst().output());
    }

    @Test void outcomesConserveInputsAndRetainOnlyFirstSafeError() {
        NodeMetrics metrics = new NodeMetrics(); metrics.register("f", "FILTER");
        var first = new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 0, 0);
        var later = new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 255, null);
        metrics.record("f", NodeMetrics.Outcome.OUTPUT, 3, null);
        metrics.record("f", NodeMetrics.Outcome.DROPPED, 2, null);
        metrics.record("f", NodeMetrics.Outcome.REJECTED, 1, first);
        metrics.record("f", NodeMetrics.Outcome.REJECTED, 1, later);
        assertEquals(new NodeMetrics.Snapshot("f", "FILTER", 7, 3, 2, 2, first), metrics.snapshots().getFirst());
    }

    @Test void rejectsUnregisteredConflictingOrUnboundedIdentitiesWithoutLeakingThem() {
        NodeMetrics metrics = new NodeMetrics();
        for (String id : new String[]{null, "", "private/name", "a".repeat(129), "中文"})
            safe(() -> metrics.register(id, "MAP"));
        for (String kind : new String[]{null, "UNKNOWN", "https://secret"}) safe(() -> metrics.register("n", kind));
        safe(() -> metrics.record("absent", NodeMetrics.Outcome.OUTPUT, 1, null));
        metrics.register("n", "MAP"); safe(() -> metrics.register("n", "FILTER"));
        for (int i = 1; i < NodeMetrics.MAX_NODES; i++) metrics.register("n" + i, "MAP");
        safe(() -> metrics.register("overflow", "MAP"));
        assertEquals(NodeMetrics.MAX_NODES, metrics.snapshots().size());
        metrics.register("n", "MAP");
    }

    @Test void overflowRejectsAtomicallyAndNeverWrapsOrSaturates() {
        NodeMetrics metrics = new NodeMetrics(); metrics.register("n", "MAP");
        metrics.record("n", NodeMetrics.Outcome.OUTPUT, Long.MAX_VALUE - 1, null);
        metrics.record("n", NodeMetrics.Outcome.DROPPED, 1, null);
        var before = metrics.snapshots();
        for (NodeMetrics.Outcome outcome : NodeMetrics.Outcome.values()) safe(() -> metrics.record("n", outcome, 1, null));
        assertEquals(before, metrics.snapshots());
        metrics.record("n", NodeMetrics.Outcome.REJECTED, 0, null);
        assertEquals(before, metrics.snapshots());
    }

    @Test void invalidCountsErrorsAndIndexesLeaveStateUntouched() {
        NodeMetrics metrics = new NodeMetrics(); metrics.register("n", "MAP");
        var error = new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, null, null);
        safe(() -> metrics.record("n", NodeMetrics.Outcome.OUTPUT, -1, null));
        safe(() -> metrics.record("n", null, 1, null));
        safe(() -> metrics.record("n", NodeMetrics.Outcome.OUTPUT, 1, error));
        safe(() -> metrics.record("n", NodeMetrics.Outcome.REJECTED, 0, error));
        for (Integer index : List.of(-1, 256, Integer.MAX_VALUE)) {
            safe(() -> new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, index, null));
            safe(() -> new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, null, index));
        }
        safe(() -> new NodeMetrics.ErrorDetail(null, 0, 0));
        assertEquals(0, metrics.snapshots().getFirst().input());
    }

    @Test void concurrentObservationsDoNotLoseUpdatesAndCollectorsRemainIsolated() throws Exception {
        NodeMetrics metrics = new NodeMetrics(); metrics.register("n", "MAP");
        NodeMetrics otherRun = new NodeMetrics(); otherRun.register("n", "MAP");
        try (var threads = Executors.newFixedThreadPool(4)) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) futures.add(threads.submit(() -> {
                for (int j = 0; j < 500; j++) metrics.record("n", NodeMetrics.Outcome.OUTPUT, 1, null);
            }));
            for (var future : futures) future.get();
        }
        assertEquals(2000, metrics.snapshots().getFirst().input());
        assertEquals(2000, metrics.snapshots().getFirst().output());
        assertEquals(0, otherRun.snapshots().getFirst().input());
    }

    private static void safe(org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(IllegalArgumentException.class, action);
        assertEquals("NODE_METRICS_INVALID", error.getMessage());
        assertNull(error.getCause()); assertEquals(0, error.getSuppressed().length);
    }
}
