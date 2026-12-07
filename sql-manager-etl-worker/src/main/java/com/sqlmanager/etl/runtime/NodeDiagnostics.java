package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Separate versioned observation payload; the legacy seven-field result summary is unchanged. */
final class NodeDiagnostics {
    static final int MAX_BYTES = 15_360;
    private NodeDiagnostics() { }

    static ObjectNode encode(NodeMetrics metrics) throws IOException {
        ObjectNode result = WorkerJson.JSON.createObjectNode().put("version", NodeMetrics.VERSION);
        ArrayNode nodes = result.putArray("nodes");
        for (NodeMetrics.Snapshot snapshot : metrics.snapshots()) {
            ObjectNode node = nodes.addObject().put("nodeId", snapshot.nodeId()).put("kind", snapshot.kind())
                    .put("input", snapshot.input()).put("output", snapshot.output())
                    .put("dropped", snapshot.dropped()).put("rejected", snapshot.rejected());
            if (snapshot.firstError() == null) node.putNull("error");
            else {
                var error = snapshot.firstError();
                ObjectNode encoded = node.putObject("error").put("code", error.code().name());
                index(encoded, "ruleIndex", error.ruleIndex()); index(encoded, "fieldIndex", error.fieldIndex());
            }
        }
        ArrayNode events = result.putArray("events");
        for (NodeMetrics.Event event : metrics.events()) {
            ObjectNode encoded = events.addObject().put("seq", event.seq()).put("code", event.code().name())
                    .put("nodeId", event.nodeId()).put("elapsedMillis", event.elapsedMillis());
            index(encoded, "ruleIndex", event.ruleIndex()); index(encoded, "fieldIndex", event.fieldIndex());
        }
        result.put("eventsTruncated", metrics.eventsTruncated());
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw WorkerJson.invalid();
        return result;
    }

    private static void index(ObjectNode node, String key, Integer value) {
        if (value == null) node.putNull(key); else node.put(key, value);
    }
}
