package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class NodeDiagnosticsTest {
    @Test void emitsExplicitZerosNullableIndexesAndDetachedSafeEvents() throws Exception {
        var metrics = new NodeMetrics(); metrics.register("node", "MAP");
        var before = NodeDiagnostics.encode(metrics);
        assertEquals(0, before.at("/nodes/0/input").longValue());
        assertTrue(before.at("/nodes/0/error").isNull());
        assertFalse(before.get("eventsTruncated").booleanValue());
        metrics.record("node", NodeMetrics.Outcome.REJECTED, 1,
                new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 0, null));
        var after = NodeDiagnostics.encode(metrics);
        assertEquals(1, after.at("/nodes/0/input").longValue());
        assertEquals(1, after.at("/nodes/0/rejected").longValue());
        assertEquals(0, after.at("/nodes/0/error/ruleIndex").intValue());
        assertTrue(after.at("/nodes/0/error/fieldIndex").isNull());
        assertEquals("TRANSFORM_VALUE_INVALID", after.at("/events/0/code").textValue());
        assertEquals("node", after.at("/events/0/nodeId").textValue());
        assertTrue(after.at("/events/0/elapsedMillis").longValue() >= 0);
        assertTrue(before.get("events").isEmpty());
        after.removeAll(); assertEquals(1, NodeDiagnostics.encode(metrics).get("events").size());
    }

    @Test void capsLogsExplicitlyAndNeverDiscardsFirstEventsOrNodeErrors() throws Exception {
        var metrics = new NodeMetrics(); metrics.register("node", "ASSERT");
        var error = new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 0, 0);
        for (int i = 0; i < 20; i++) metrics.record("node", NodeMetrics.Outcome.REJECTED, 1, error);
        assertEquals(NodeMetrics.MAX_EVENTS, metrics.events().size());
        assertTrue(metrics.eventsTruncated());
        assertThrows(UnsupportedOperationException.class, () -> metrics.events().clear());
        var encoded = NodeDiagnostics.encode(metrics);
        assertEquals(20, encoded.at("/nodes/0/rejected").longValue());
        assertEquals(0, encoded.at("/nodes/0/error/ruleIndex").intValue());
        long priorTime = 0;
        for (int i = 0; i < NodeMetrics.MAX_EVENTS; i++) {
            var event = encoded.get("events").get(i);
            assertEquals(i + 1, event.get("seq").longValue());
            assertTrue(event.get("elapsedMillis").longValue() >= priorTime);
            priorTime = event.get("elapsedMillis").longValue();
        }
    }

    @Test void exactEventCapacityIsNotTruncationAndGlobalEventsCannotInventFields() throws Exception {
        var metrics = new NodeMetrics();
        for (int i = 0; i < NodeMetrics.MAX_EVENTS; i++) metrics.log(NodeMetrics.ErrorCode.CANCELLED, null, null, null);
        assertFalse(metrics.eventsTruncated());
        assertTrue(NodeDiagnostics.encode(metrics).at("/events/0/nodeId").isNull());
        assertThrows(IllegalArgumentException.class, () -> metrics.log(NodeMetrics.ErrorCode.TIMEOUT, null, 0, null));
        assertThrows(IllegalArgumentException.class, () -> metrics.log(NodeMetrics.ErrorCode.TIMEOUT, "unknown", null, null));
        assertFalse(metrics.eventsTruncated(), "Rejected log input cannot change the truncation flag");
        metrics.log(NodeMetrics.ErrorCode.TIMEOUT, null, null, null); assertTrue(metrics.eventsTruncated());
    }

    @Test void worstBoundedKernelPayloadStillLeavesRoomForTheFencedResultEnvelope() throws Exception {
        var metrics = new NodeMetrics();
        long third = Long.MAX_VALUE / 3;
        for (int i = 0; i < NodeMetrics.MAX_NODES; i++) {
            String id = "n" + "x".repeat(124) + String.format("%03d", i);
            metrics.register(id, "NULL_POLICY");
            metrics.record(id, NodeMetrics.Outcome.OUTPUT, third, null);
            metrics.record(id, NodeMetrics.Outcome.DROPPED, third, null);
            metrics.record(id, NodeMetrics.Outcome.REJECTED, third,
                    new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, 255, 255));
        }
        var payload = NodeDiagnostics.encode(metrics);
        assertEquals(32, payload.get("nodes").size());
        assertEquals(8, payload.get("events").size());
        assertTrue(payload.get("eventsTruncated").booleanValue());
        int bytes = payload.toString().getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= NodeDiagnostics.MAX_BYTES, "Actual diagnostic size: " + bytes);
        assertTrue(bytes + 1024 <= WorkerJson.FRAME_BYTES);
    }
}
