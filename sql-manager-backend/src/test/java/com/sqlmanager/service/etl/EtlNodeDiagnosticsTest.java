package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class EtlNodeDiagnosticsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void zeroMissingErrorAndPendingInputsRemainDistinctAndOrderIsCanonical() throws Exception {
        ObjectNode snapshot = snapshot(); ObjectNode data = valid();
        ObjectNode second = node("a", "FILTER").put("input", 3).put("output", 1).put("dropped", 1);
        ((ArrayNode) data.get("nodes")).add(second);
        ((ArrayNode) snapshot.at("/definition/nodes")).addObject().put("id", "a").put("kind", "FILTER");
        ObjectNode normalized = EtlNodeDiagnostics.normalize(data, snapshot);
        assertEquals("a", normalized.at("/nodes/0/nodeId").textValue());
        assertEquals(3, normalized.at("/nodes/0/input").longValue());
        assertEquals(0, normalized.at("/nodes/1/input").longValue());
        assertTrue(normalized.at("/nodes/1/error").isNull());
        assertEquals(normalized, EtlNodeDiagnostics.read(data.toString(), snapshot));
        data.removeAll(); assertEquals(2, normalized.get("nodes").size());
    }

    @Test void rejectsWrongSnapshotIdentityMissingExtraAndDuplicateNodes() {
        for (String kind : Arrays.asList("FILTER", "UNKNOWN", "https://secret")) {
            ObjectNode data = valid(); ((ObjectNode) data.at("/nodes/0")).put("kind", kind); invalid(data);
        }
        ObjectNode wrong = valid(); ((ObjectNode) wrong.at("/nodes/0")).put("nodeId", "other"); invalid(wrong);
        ObjectNode absent = valid(); ((ArrayNode) absent.get("nodes")).removeAll(); invalid(absent);
        ObjectNode extra = valid(); ((ArrayNode) extra.get("nodes")).add(node("extra", "MAP")); invalid(extra);
        ObjectNode snapshot = snapshot(); ((ArrayNode) snapshot.at("/definition/nodes")).addObject().put("id", "other").put("kind", "MAP");
        ObjectNode duplicate = valid(); ((ArrayNode) duplicate.get("nodes")).add(node("node", "MAP"));
        assertThrows(EtlFlowException.class, () -> EtlNodeDiagnostics.normalize(duplicate, snapshot));
    }

    @ParameterizedTest @ValueSource(strings = {"input", "output", "dropped", "rejected"})
    void rejectsCounterCoercionNegativeOverflowAndBudgetExcess(String field) {
        for (JsonNode value : Arrays.asList(json.getNodeFactory().textNode("0"), json.getNodeFactory().booleanNode(false),
                json.getNodeFactory().numberNode(0.0), json.getNodeFactory().numberNode(-1),
                json.getNodeFactory().numberNode(new BigInteger("9223372036854775808")),
                json.getNodeFactory().nullNode(), json.getNodeFactory().numberNode(353))) {
            ObjectNode data = valid(); ((ObjectNode) data.at("/nodes/0")).set(field, value); invalid(data);
        }
        ObjectNode missing = valid(); ((ObjectNode) missing.at("/nodes/0")).remove(field); invalid(missing);
    }

    @Test void outcomeSumCannotExceedInputOrOverflowAndConservativeDagBoundIsInclusive() {
        ObjectNode data = valid(); ((ObjectNode) data.at("/nodes/0")).put("input", 1).put("output", 1).put("dropped", 1); invalid(data);
        data = valid(); ((ObjectNode) data.at("/nodes/0")).put("input", Long.MAX_VALUE).put("output", Long.MAX_VALUE)
                .put("dropped", Long.MAX_VALUE).put("rejected", Long.MAX_VALUE); invalid(data);
        ObjectNode boundary = valid(); ((ObjectNode) boundary.at("/nodes/0")).put("input", 352).put("output", 352);
        assertEquals(352, EtlNodeDiagnostics.normalize(boundary, snapshot()).at("/nodes/0/output").longValue());
    }

    @Test void safeErrorsPreserveZeroAndNullableIndexesButRejectTextAndUnknownKeys() {
        ObjectNode data = withError();
        assertEquals(0, EtlNodeDiagnostics.normalize(data, snapshot()).at("/nodes/0/error/ruleIndex").longValue());
        assertTrue(EtlNodeDiagnostics.normalize(data, snapshot()).at("/nodes/0/error/fieldIndex").isNull());
        for (String key : Arrays.asList("message", "cause", "fieldName", "url", "sql", "value")) {
            ObjectNode changed = withError(); ((ObjectNode) changed.at("/nodes/0/error")).put(key, "private-text"); invalid(changed);
        }
        for (String key : Arrays.asList("ruleIndex", "fieldIndex")) {
            for (int value : new int[]{-1, 256, Integer.MAX_VALUE}) {
                ObjectNode changed = withError(); ((ObjectNode) changed.at("/nodes/0/error")).put(key, value); invalid(changed);
            }
            ObjectNode changed = withError(); ((ObjectNode) changed.at("/nodes/0/error")).put(key, "0"); invalid(changed);
            changed = withError(); ((ObjectNode) changed.at("/nodes/0/error")).remove(key); invalid(changed);
        }
        ObjectNode badCode = withError(); ((ObjectNode) badCode.at("/nodes/0/error")).put("code", "private-exception"); invalid(badCode);
    }

    @Test void eventsRequireContiguousSequenceMonotonicTimeKnownNodeAndExplicitTruncation() {
        ObjectNode data = valid(); ArrayNode events = (ArrayNode) data.get("events");
        events.add(event(1, 4)); events.add(event(2, 4));
        assertEquals(2, EtlNodeDiagnostics.normalize(data, snapshot()).get("events").size());
        for (String key : Arrays.asList("seq", "elapsedMillis")) {
            ObjectNode changed = data.deepCopy(); ((ObjectNode) changed.at("/events/1")).put(key, 3); invalid(changed);
        }
        ObjectNode wrongNode = data.deepCopy(); ((ObjectNode) wrongNode.at("/events/0")).put("nodeId", "unknown"); invalid(wrongNode);
        ObjectNode global = data.deepCopy(); ((ObjectNode) global.at("/events/0")).putNull("nodeId");
        assertTrue(EtlNodeDiagnostics.normalize(global, snapshot()).at("/events/0/nodeId").isNull());
        ((ObjectNode) global.at("/events/0")).put("fieldIndex", 0); invalid(global);
        ObjectNode truncated = data.deepCopy().put("eventsTruncated", true); invalid(truncated);
        events.removeAll(); for (int i = 1; i <= 8; i++) events.add(event(i, 0));
        data.put("eventsTruncated", true); assertTrue(EtlNodeDiagnostics.normalize(data, snapshot()).get("eventsTruncated").booleanValue());
        events.add(event(9, 0)); invalid(data);
    }

    @Test void rootNodeEventAndVersionShapesAreStrictAndRawDuplicatesAreCorrupt() {
        for (String key : Arrays.asList("version", "nodes", "events", "eventsTruncated")) {
            ObjectNode data = valid(); data.remove(key); invalid(data);
        }
        for (String location : Arrays.asList("", "/nodes/0")) {
            ObjectNode data = valid(); ((ObjectNode) data.at(location)).put("unexpected", "private-text"); invalid(data);
        }
        ObjectNode data = valid(); ((ArrayNode) data.get("events")).add(event(1, 0).put("message", "private-text")); invalid(data);
        invalid(valid().put("version", 2)); invalid(valid().put("version", "1"));
        corrupt(valid().toString().replace("\"version\":1", "\"version\":1,\"version\":1"));
        corrupt(valid().toString() + "{}"); corrupt("{\"private\":"); corrupt(repeat(' ', EtlNodeDiagnostics.MAX_BYTES + 1));
    }

    @Test void fullLongestIdentityPayloadRemainsWithinOriginalFrameBudget() {
        ObjectNode snapshot = snapshot(), data = valid();
        ArrayNode identities = (ArrayNode) snapshot.at("/definition/nodes"), nodes = (ArrayNode) data.get("nodes");
        identities.removeAll(); nodes.removeAll();
        for (int i = 0; i < 32; i++) {
            String id = "n" + repeat('x', 124) + String.format("%03d", i);
            identities.addObject().put("id", id).put("kind", "NULL_POLICY");
            ObjectNode n = node(id, "NULL_POLICY").put("input", 352).put("output", 100).put("dropped", 100).put("rejected", 152);
            n.set("error", error().put("ruleIndex", 255).put("fieldIndex", 255)); nodes.add(n);
            if (i < 8) ((ArrayNode) data.get("events")).add(event(i + 1, Long.MAX_VALUE).put("nodeId", id)
                    .put("ruleIndex", 255).put("fieldIndex", 255));
        }
        data.put("eventsTruncated", true);
        ObjectNode normalized = EtlNodeDiagnostics.normalize(data, snapshot);
        assertTrue(normalized.toString().getBytes(StandardCharsets.UTF_8).length + 1024 <= EtlWorkerProtocol.FRAME_BYTES);
        assertEquals(normalized, EtlNodeDiagnostics.read(normalized.toString(), snapshot));
    }

    @Test void lookupAndJoinKindsAcceptTheirRuntimeCodesAndJoinExpansion() {
        ObjectNode snapshot = json.createObjectNode();
        ArrayNode identities = snapshot.putObject("definition").putArray("nodes");
        identities.addObject().put("id", "main").put("kind", "FILE_SOURCE");
        identities.addObject().put("id", "lk_src").put("kind", "FILE_SOURCE");
        identities.addObject().put("id", "lk").put("kind", "LOOKUP");
        identities.addObject().put("id", "jn").put("kind", "JOIN");
        identities.addObject().put("id", "sink").put("kind", "JDBC_SINK");
        snapshot.putObject("plan").putObject("budgets").put("maxRows", 10);

        ObjectNode data = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        ArrayNode nodes = data.putArray("nodes");
        nodes.add(node("main", "FILE_SOURCE").put("input", 1).put("output", 1));
        nodes.add(node("lk_src", "FILE_SOURCE").put("input", 1).put("output", 1));
        nodes.add(node("lk", "LOOKUP").put("input", 1).put("output", 1));
        nodes.add(node("jn", "JOIN").put("input", 1).put("output", 3));
        nodes.add(node("sink", "JDBC_SINK").put("input", 3).put("output", 0));
        ArrayNode events = data.putArray("events");
        events.add(event(1, 0).put("code", "LOOKUP_DUPLICATE_KEY").put("nodeId", "lk"));
        events.add(event(2, 0).put("code", "JOIN_CARDINALITY_EXCEEDED").put("nodeId", "jn"));
        ObjectNode normalized = EtlNodeDiagnostics.normalize(data, snapshot);
        assertEquals(3, normalized.at("/nodes/0/output").longValue());

        for (String code : Arrays.asList("LOOKUP_DUPLICATE_KEY", "LOOKUP_LIMIT_EXCEEDED", "JOIN_LIMIT_EXCEEDED", "JOIN_CARDINALITY_EXCEEDED")) {
            ObjectNode candidate = data.deepCopy();
            ((ObjectNode) candidate.at("/nodes/3")).putObject("error").put("code", code).putNull("ruleIndex").putNull("fieldIndex");
            assertEquals(code, EtlNodeDiagnostics.normalize(candidate, snapshot).at("/nodes/0/error/code").textValue());
        }
        ObjectNode unknown = data.deepCopy();
        ((ObjectNode) unknown.at("/nodes/3")).putObject("error").put("code", "LOOKUP_UNKNOWN").putNull("ruleIndex").putNull("fieldIndex");
        assertThrows(EtlFlowException.class, () -> EtlNodeDiagnostics.normalize(unknown, snapshot));
    }

    private void invalid(JsonNode data) {
        EtlFlowException error = assertThrows(EtlFlowException.class, () -> EtlNodeDiagnostics.normalize(data, snapshot()));
        assertEquals("ETL_INVALID_NODE_DIAGNOSTICS", error.getMessage()); assertNull(error.getCause());
    }
    private void corrupt(String data) {
        EtlFlowException error = assertThrows(EtlFlowException.class, () -> EtlNodeDiagnostics.read(data, snapshot()));
        assertEquals("ETL_NODE_DIAGNOSTICS_CORRUPT", error.getMessage()); assertNull(error.getCause());
    }
    private ObjectNode snapshot() {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.putObject("definition").putArray("nodes").addObject().put("id", "node").put("kind", "MAP");
        snapshot.putObject("plan").putObject("budgets").put("maxRows", 10); return snapshot;
    }
    private ObjectNode valid() {
        ObjectNode root = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        root.putArray("nodes").add(node("node", "MAP")); root.putArray("events"); return root;
    }
    private ObjectNode withError() {
        ObjectNode data = valid(); ((ObjectNode) data.at("/nodes/0")).put("input", 1).put("rejected", 1).set("error", error()); return data;
    }
    private ObjectNode error() {
        return json.createObjectNode().put("code", "TRANSFORM_VALUE_INVALID").put("ruleIndex", 0).putNull("fieldIndex");
    }
    private ObjectNode event(long seq, long elapsed) {
        return json.createObjectNode().put("seq", seq).put("code", "TIMEOUT").put("nodeId", "node")
                .putNull("ruleIndex").putNull("fieldIndex").put("elapsedMillis", elapsed);
    }
    private ObjectNode node(String id, String kind) {
        return json.createObjectNode().put("nodeId", id).put("kind", kind).put("input", 0).put("output", 0)
                .put("dropped", 0).put("rejected", 0).putNull("error");
    }
    private static String repeat(char value, int count) {
        char[] result = new char[count]; Arrays.fill(result, value); return new String(result);
    }
}
