package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only view of an already validated v6/v7 plan. Never grants a commit or releases a lock. */
final class EtlSinkReceipts {
    private static final String[] COUNTERS = {"readRows", "batchedRows", "valueBytes", "elapsedMillis"};
    private static final int MAX_BYTES = 2048;
    final ArrayNode receipts = JsonNodeFactory.instance.arrayNode();
    final boolean complete;

    static boolean supported(JsonNode snapshot) {
        String capability = snapshot.path("capabilityVersion").asText();
        return EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(capability)
                || EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(capability);
    }

    EtlSinkReceipts(Map<String, Object> run, JsonNode snapshot, JsonNode summary, List<Map<String, Object>> rows) {
        Map<Object, Map<String, Object>> byNode = new HashMap<>();
        for (Map<String, Object> row : rows) byNode.put(row.get("nodeId"), row);
        List<String> expected = new ArrayList<>();
        ArrayNode section = JsonNodeFactory.instance.arrayNode();
        boolean hasResult = summary != null && summary.isObject() && agreesWithRun(run, summary);
        boolean committedPrefix = true;
        for (JsonNode sink : snapshot.at("/plan/sinks")) {
            String id = sink.get("nodeId").textValue();
            expected.add(id);
            int order = expected.size();
            ObjectNode receipt = receipts.addObject().put("nodeId", id).put("commitOrder", order);
            unknown(receipt);
            Map<String, Object> row = byNode.get(id);
            if (row != null && owns(run, sink, order, row)) {
                if (row.get("sinkJson") == null) {
                    // AFTER_COMMIT is independently durable, even if RESULT never arrives.
                    if (committedPrefix && commitOnly(run, row)) {
                        receipt.put("status", "COMMITTED").put("targetState", "COMMITTED");
                    }
                } else if (hasResult) {
                    JsonNode observation = read(row, summary);
                    if (observation != null && (committedPrefix || !"COMMITTED".equals(row.get("status")))) {
                        section.add(observation);
                        receipt.put("status", (String) row.get("status")).put("targetState", (String) row.get("targetState"));
                        receipt.put("readRows", observation.get("readRows").longValue());
                        receipt.put("batchedRows", observation.get("batchedRows").longValue());
                    }
                }
            }
            committedPrefix &= "COMMITTED".equals(receipt.get("status").textValue());
        }
        boolean all = hasResult && !expected.isEmpty() && section.size() == expected.size();
        if (all && (rows.size() != expected.size() || !consistent(summary, section, expected))) {
            // A disagreement between complete observations cannot be attributed to a specific sink.
            for (JsonNode receipt : receipts) unknown((ObjectNode) receipt);
            all = false;
        }
        complete = all;
    }

    private static boolean owns(Map<String, Object> run, JsonNode sink, int order, Map<String, Object> row) {
        JsonNode key = sink.has("tableIdentity") ? sink.get("tableIdentity") : sink.get("targetKey");
        return run.get("id").equals(row.get("runId")) && run.get("executionGeneration").equals(row.get("generation"))
                && run.get("snapshotHash").equals(row.get("snapshotHash")) && Long.valueOf(order).equals(row.get("commitOrder"))
                && key.textValue().equals(row.get("targetKey"));
    }

    private static boolean commitOnly(Map<String, Object> run, Map<String, Object> row) {
        for (String field : COUNTERS) if (row.get(field) != null) return false;
        Object status = run.get("status");
        return ("COMMITTING".equals(status) || "SUCCEEDED".equals(status) || "PARTIALLY_COMMITTED".equals(status)
                || "COMMIT_OUTCOME_UNKNOWN".equals(status)) && "COMMITTED".equals(row.get("status"))
                && "COMMITTED".equals(row.get("targetState")) && "NONE".equals(row.get("code"));
    }

    private static boolean agreesWithRun(Map<String, Object> run, JsonNode summary) {
        Object status = run.get("status");
        switch (summary.get("targetState").textValue()) {
            case "COMMITTED": return "SUCCEEDED".equals(status);
            case "PARTIALLY_COMMITTED": return "PARTIALLY_COMMITTED".equals(status);
            case "UNKNOWN": return "COMMIT_OUTCOME_UNKNOWN".equals(status);
            default: return "FAILED".equals(status) || "CANCELLED".equals(status);
        }
    }

    /** Validate an individual observation even if another row is missing or unreadable. */
    private static JsonNode read(Map<String, Object> row, JsonNode summary) {
        String encoded = (String) row.get("sinkJson");
        if (encoded.length() > MAX_BYTES) return null;
        try {
            JsonNode item = EtlGraphContract.readObject(new ByteArrayInputStream(encoded.getBytes(StandardCharsets.UTF_8)), MAX_BYTES);
            String status = item.path("status").asText();
            boolean committed = "SUCCEEDED".equals(status);
            String state = item.path("targetState").asText();
            String overall = summary.get("targetState").textValue();
            if (item.size() != 8 || !row.get("nodeId").equals(item.path("nodeId").textValue())
                    || !(committed ? "COMMITTED" : status).equals(row.get("status"))
                    || !row.get("code").equals(item.path("code").textValue()) || !state.equals(row.get("targetState"))
                    || ("COMMITTED".equals(overall) && !committed)
                    || ("ROLLED_BACK".equals(overall) || "NOT_STARTED".equals(overall)) && committed) return null;
            for (String field : COUNTERS) {
                long value = EtlGraphContract.integer(item, field, 0, Long.MAX_VALUE);
                if (!(row.get(field) instanceof Number) || ((Number) row.get(field)).longValue() != value) return null;
                if (!"elapsedMillis".equals(field) && (value > summary.get(field).longValue()
                        || "NOT_STARTED".equals(status) && value != 0)) return null;
            }
            if ("NOT_STARTED".equals(status)) {
                if (!"NONE".equals(row.get("code")) || !"NOT_STARTED".equals(state)) return null;
            } else {
                if ("ROLLBACK_OUTCOME_UNKNOWN".equals(status)) return null;
                EtlWorkerProtocol.validateResultShape(item);
            }
            return item;
        } catch (EtlGraphContract.ContractException | IOException invalid) { return null; }
    }

    private static boolean consistent(JsonNode summary, ArrayNode section, List<String> expected) {
        try {
            // Prevent wrapping the protocol's long sums, then reuse its status/code/target and total checks.
            for (String field : new String[]{"readRows", "batchedRows", "valueBytes"}) {
                long total = 0;
                for (JsonNode item : section) total = Math.addExact(total, item.get(field).longValue());
            }
            ObjectNode result = summary.deepCopy();
            result.set("sinks", section);
            EtlWorkerProtocol.validateSinkSection(result, expected);
            return true;
        } catch (EtlGraphContract.ContractException | IOException | ArithmeticException invalid) { return false; }
    }

    private static void unknown(ObjectNode receipt) {
        receipt.put("status", "UNKNOWN").put("targetState", "UNKNOWN").putNull("readRows").putNull("batchedRows");
    }
}
