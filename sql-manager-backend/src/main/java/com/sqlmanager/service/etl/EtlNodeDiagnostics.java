package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Strict, snapshot-bound observations. These counters cannot confirm or unlock target commits. */
final class EtlNodeDiagnostics {
    static final int VERSION = 1;
    static final int MAX_BYTES = 15_360;
    static final int MAX_NODES = 32;
    static final int MAX_EVENTS = 8;
    private static final Set<String> KINDS = set("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE", "FILE_SINK", "JDBC_SINK",
            "MAP", "FILTER", "TYPE_CAST", "NULL_POLICY", "STRING", "NUMBER", "TEXT", "DATE", "ASSERT", "UNION_ALL",
            "LOOKUP", "JOIN", "SORT", "DEDUP", "GROUP_BY",
            "ROUTE", "MASK", "EXPRESSION", "JSON_EXTRACT", "UNNEST",
            "KAFKA_SINK", "RABBITMQ_SINK", "ROCKETMQ_SINK", "HTTP_SINK",
            "ELASTICSEARCH_SINK", "REDIS_SINK", "OBJECT_STORAGE_SINK");
    private static final Set<String> CODES = set("TRANSFORM_VALUE_INVALID", "SOURCE_READ_FAILED", "SINK_WRITE_FAILED", "CANCELLED", "TIMEOUT",
            "STATE_LIMIT_EXCEEDED", "LOOKUP_DUPLICATE_KEY", "LOOKUP_LIMIT_EXCEEDED", "JOIN_LIMIT_EXCEEDED", "JOIN_CARDINALITY_EXCEEDED");
    private EtlNodeDiagnostics() { }

    static ObjectNode normalize(JsonNode diagnostics, JsonNode snapshot) {
        try {
            Map<String, String> expected = identities(snapshot);
            // Each source can reach bounded DAG branches. Include the one row that exposes a row-limit failure.
            long maxRows = resolveMaxRows(snapshot.path("plan"));
            if (maxRows > 100_000) throw invalid();
            return normalizeExpected(diagnostics, expected, maxRows);
        } catch (RuntimeException unsafe) {
            throw invalid(); // Never retain Jackson, identity, configuration or data text in an error.
        }
    }

    private static long resolveMaxRows(JsonNode plan) {
        JsonNode budgets = plan.path("budgets");
        if (budgets.isObject() && budgets.has("maxRows")) {
            return number(budgets, "maxRows", 1);
        }
        JsonNode sinks = plan.path("sinks");
        if (sinks.isArray() && sinks.size() >= 1) {
            long max = 0;
            for (JsonNode sink : sinks) {
                JsonNode sb = sink.path("budgets");
                if (sb.isObject() && sb.has("maxRows")) {
                    max = Math.max(max, number(sb, "maxRows", 1));
                } else {
                    JsonNode sc = sink.path("config");
                    if (sc.isObject() && sc.has("maxRows")) {
                        max = Math.max(max, number(sc, "maxRows", 1));
                    } else {
                        max = Math.max(max, 100_000L);
                    }
                }
            }
            if (max >= 1) return max;
        }
        throw invalid();
    }

    static ObjectNode normalizePreview(JsonNode diagnostics, Map<String, String> expectedPrefixNodes, long maxReadRows) {
        try {
            if (expectedPrefixNodes == null || expectedPrefixNodes.isEmpty() || expectedPrefixNodes.size() > MAX_NODES
                    || maxReadRows < 1 || maxReadRows > 1000) {
                throw invalid();
            }
            return normalizeExpected(diagnostics, expectedPrefixNodes, maxReadRows);
        } catch (RuntimeException unsafe) {
            throw invalid();
        }
    }

    private static ObjectNode normalizeExpected(JsonNode diagnostics, Map<String, String> expected, long maxRows) {
        fields(diagnostics, "version", "nodes", "events", "eventsTruncated");
        if (number(diagnostics, "version", 1) != VERSION) throw invalid();
        long bound = MAX_NODES * (maxRows + 1);
            JsonNode nodes = diagnostics.get("nodes");
            if (!nodes.isArray() || nodes.size() != expected.size()) throw invalid();
            Map<String, ObjectNode> normalizedNodes = new TreeMap<>();
            for (JsonNode node : nodes) {
                fields(node, "nodeId", "kind", "input", "output", "dropped", "rejected", "error");
                String id = text(node, "nodeId", 128), kind = text(node, "kind", 32);
                if (!kind.equals(expected.get(id)) || normalizedNodes.containsKey(id)) throw invalid();
                long input = number(node, "input", 0), output = number(node, "output", 0);
                long dropped = number(node, "dropped", 0), rejected = number(node, "rejected", 0);
                if (input > bound) throw invalid();
                if ("JOIN".equals(kind) || "UNNEST".equals(kind)) {
                    // JOIN and UNNEST may emit multiple rows per input row: output can exceed input.
                    if (output > bound || dropped > input || rejected > input - dropped) throw invalid();
                } else {
                    // Subtraction avoids overflow, and permits unresolved inputs after cancellation/write failure.
                    if (output > input || dropped > input - output || rejected > input - output - dropped) throw invalid();
                }
                ObjectNode normalized = object().put("nodeId", id).put("kind", kind).put("input", input)
                        .put("output", output).put("dropped", dropped).put("rejected", rejected);
                if (node.get("error").isNull()) normalized.putNull("error");
                else normalized.set("error", error(node.get("error")));
                normalizedNodes.put(id, normalized);
            }
            ObjectNode result = object().put("version", VERSION);
            ArrayNode normalizedArray = result.putArray("nodes");
            for (ObjectNode node : normalizedNodes.values()) normalizedArray.add(node);
            JsonNode events = diagnostics.get("events"), truncated = diagnostics.get("eventsTruncated");
            if (!events.isArray() || events.size() > MAX_EVENTS || !truncated.isBoolean()
                    || truncated.booleanValue() && events.size() != MAX_EVENTS) throw invalid();
            ArrayNode normalizedEvents = result.putArray("events");
            long elapsed = 0;
            for (JsonNode event : events) {
                fields(event, "seq", "code", "nodeId", "ruleIndex", "fieldIndex", "elapsedMillis");
                long seq = number(event, "seq", 1), time = number(event, "elapsedMillis", 0);
                if (seq != normalizedEvents.size() + 1L || time < elapsed) throw invalid();
                elapsed = time;
                ObjectNode normalized = object().put("seq", seq).put("code", code(event));
                if (event.get("nodeId").isNull()) {
                    if (!event.get("ruleIndex").isNull() || !event.get("fieldIndex").isNull()) throw invalid();
                    normalized.putNull("nodeId");
                } else {
                    String id = text(event, "nodeId", 128);
                    if (!expected.containsKey(id)) throw invalid();
                    normalized.put("nodeId", id);
                }
                index(normalized, event, "ruleIndex"); index(normalized, event, "fieldIndex");
                normalized.put("elapsedMillis", time); normalizedEvents.add(normalized);
            }
        result.put("eventsTruncated", truncated.booleanValue());
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid();
        return result;
    }

    static ObjectNode read(String encoded, JsonNode snapshot) {
        if (encoded == null || encoded.length() > MAX_BYTES) throw corrupt();
        byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw corrupt();
        try { return normalize(EtlGraphContract.readObject(new ByteArrayInputStream(bytes)), snapshot); }
        catch (RuntimeException unsafe) { throw corrupt(); }
    }

    private static Map<String, String> identities(JsonNode snapshot) {
        // EXP-11C: a v5 run is keyed by the inlined nodes, never by the SUBFLOW node itself.
        JsonNode nodes = EtlDagPlanner.SUBFLOW_CAPABILITY.equals(snapshot.path("capabilityVersion").asText())
                ? snapshot.path("expandedDefinition").path("nodes") : snapshot.path("definition").path("nodes");
        if (!nodes.isArray() || nodes.size() < 1 || nodes.size() > MAX_NODES) throw invalid();
        Map<String, String> identities = new TreeMap<>();
        for (JsonNode node : nodes) {
            String id = text(node, "id", 128), kind = text(node, "kind", 32);
            if (!id.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}") || !KINDS.contains(kind) || identities.put(id, kind) != null) throw invalid();
        }
        return identities;
    }
    private static ObjectNode error(JsonNode error) {
        fields(error, "code", "ruleIndex", "fieldIndex");
        ObjectNode normalized = object().put("code", code(error));
        index(normalized, error, "ruleIndex"); index(normalized, error, "fieldIndex"); return normalized;
    }
    private static String code(JsonNode node) {
        String code = text(node, "code", 32); if (!CODES.contains(code)) throw invalid(); return code;
    }
    private static void index(ObjectNode result, JsonNode input, String key) {
        if (input.get(key).isNull()) result.putNull(key);
        else {
            long value = number(input, key, 0); if (value >= 256) throw invalid(); result.put(key, value);
        }
    }
    private static void fields(JsonNode value, String... names) {
        if (value == null || !value.isObject() || value.size() != names.length) throw invalid();
        for (String name : names) if (!value.has(name)) throw invalid();
    }
    private static String text(JsonNode node, String key, int max) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.textValue().isEmpty() || value.textValue().length() > max) throw invalid();
        return value.textValue();
    }
    private static long number(JsonNode node, String key, long min) {
        JsonNode value = node.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < min) throw invalid();
        return value.longValue();
    }
    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    private static EtlFlowException invalid() { return new EtlFlowException("ETL_INVALID_NODE_DIAGNOSTICS", 422); }
    private static EtlFlowException corrupt() { return new EtlFlowException("ETL_NODE_DIAGNOSTICS_CORRUPT", 503); }
}
