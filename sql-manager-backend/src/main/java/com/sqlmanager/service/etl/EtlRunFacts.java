package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Internal, read-only terminal projection. Never use observations to authorize a commit or unlock. */
final class EtlRunFacts {
    private EtlRunFacts() { }

    static Map<String, Object> project(Map<String, Object> header, JsonNode summary, Long rejected, boolean verifiedCounters) {
        Map<String, Object> facts = new LinkedHashMap<>(header);
        if (summary != null) {
            facts.put("errorCode", summary.get("code").textValue());
            if (verifiedCounters) facts.put("readRows", summary.get("readRows").longValue());
            facts.put("durationMs", summary.get("elapsedMillis").longValue());
            // ExecutionResult.committedRows is defined only for successful commits. The supervisor
            // independently confirms the target (including the file row count) before accepting RESULT.
            if (verifiedCounters && "SUCCEEDED".equals(header.get("status")) && "SUCCEEDED".equals(summary.path("status").asText())
                    && "COMMITTED".equals(summary.path("targetState").asText())) {
                facts.put("writtenRows", summary.get("batchedRows").longValue());
            }
        }
        if (rejected != null) facts.put("rejectedRows", rejected);
        // Execution budgets are not SLA policies. Rule-specific duration thresholds stay in the rule.
        return Collections.unmodifiableMap(facts);
    }

    /** Only valid frozen DAGs can represent multiple independent inputs or outputs. */
    static boolean multiEndpoint(JsonNode snapshot) {
        if (snapshot == null) return false;
        JsonNode sources = snapshot.at("/plan/sources"), sinks = snapshot.at("/plan/sinks");
        if (!(sources.isArray() && sources.size() > 1 || sinks.isArray() && sinks.size() > 1)) return false;
        if (!EtlDagPlanner.supports(snapshot.path("capabilityVersion").asText())
                || snapshot.path("protocolVersion").asInt() != EtlChainContract.PROTOCOL_VERSION) {
            throw new IllegalStateException("ETL_SNAPSHOT_CORRUPT");
        }
        return true;
    }

    static boolean linearPlan(JsonNode snapshot) {
        JsonNode plan = snapshot.path("plan");
        return plan.path("source").isObject() && plan.path("sink").isObject()
                && !plan.has("sources") && !plan.has("sinks");
    }

    static boolean querySource(JsonNode snapshot) {
        JsonNode source = snapshot.at("/plan/source");
        return "QUERY".equals(source.path("sourceMode").asText()) || source.has("querySql")
                || EtlJdbcCompiler.queryChainCapability(snapshot.path("capabilityVersion").asText());
    }

    /** A scoped source can conserve its own counters, not the full backing tables. */
    static boolean completeTableInput(JsonNode snapshot) {
        JsonNode source = snapshot.at("/plan/source");
        return !querySource(snapshot) && source.path("whereCondition").asText("").trim().isEmpty()
                && !source.has("watermarkMode") && !source.has("watermarkColumns");
    }

    /** Only one input and one output with known row-preserving operators are eligible. */
    static boolean countersApplicable(JsonNode snapshot) {
        if (snapshot == null || !linearPlan(snapshot)) return false;
        if (!"INSERT".equals(snapshot.at("/plan/budgets/writeMode").asText("INSERT"))
                || !"INSERT".equals(snapshot.at("/plan/sink/writeMode").asText("INSERT"))
                || snapshot.at("/plan/source").has("deleteFlagColumn")) return false;
        JsonNode steps = snapshot.at("/plan/steps");
        if (!steps.isMissingNode() && !steps.isArray()) return false;
        for (JsonNode step : steps) if (!preservesRows(step)) return false;
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            String kind = node.path("kind").asText();
            if ("JDBC_SINK".equals(kind) && !"INSERT".equals(node.at("/config/writeMode").asText("INSERT"))) return false;
            if (!Arrays.asList("JDBC_SOURCE", "FILE_SOURCE", "HTTP_SOURCE", "JDBC_SINK", "FILE_SINK").contains(kind)
                    && !preservesRows(node)) return false;
        }
        return true;
    }

    private static boolean preservesRows(JsonNode step) {
        String kind = step.path("kind").asText();
        if ("DROP".equals(step.at("/config/quality/action").asText())) return false;
        return Arrays.asList("MAP", "TYPE_CAST", "STRING", "NUMBER", "TEXT", "DATE", "SORT", "ASSERT", "NULL_POLICY",
                "MASK", "EXPRESSION", "JSON_EXTRACT").contains(kind);
    }

    /** Complete validated linear diagnostics only: a rejected input cannot proceed to a later node. */
    static Long diagnosticRejects(JsonNode diagnostics) {
        JsonNode nodes = diagnostics.get("nodes");
        if (nodes.isEmpty()) return null;
        long total = 0;
        for (JsonNode node : nodes) total = Math.addExact(total, node.get("rejected").longValue());
        return total;
    }
}
