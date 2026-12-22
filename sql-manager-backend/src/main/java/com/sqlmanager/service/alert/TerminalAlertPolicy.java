package com.sqlmanager.service.alert;

import java.util.Arrays;
import java.util.Map;

/** Supports exactly one strict upper bound, in rows or milliseconds, per metric rule. */
final class TerminalAlertPolicy {
    private TerminalAlertPolicy() { }

    static void validate(String event, Object threshold) {
        String error = thresholdError(event, threshold);
        if (error != null) throw new IllegalArgumentException(error);
    }

    static boolean thresholdValid(String event, Object threshold) {
        return thresholdError(event, threshold) == null;
    }

    private static String thresholdError(String event, Object threshold) {
        if (threshold == null) {
            return "SLA_BREACH".equals(event) ? "SLA_BREACH requires threshold.durationMs (milliseconds)" : null;
        }
        String metric = metric(event);
        if (metric == null || !(threshold instanceof Map) || ((Map<?, ?>) threshold).size() != 1) {
            return "Unsupported threshold for " + event;
        }
        Long limit = count(((Map<?, ?>) threshold).get(metric));
        if (limit == null || limit > 9007199254740991L) {
            return "threshold." + metric + " must be a non-negative safe integer";
        }
        return null;
    }

    static String metric(String event) {
        if ("REJECT_THRESHOLD".equals(event)) return "rejectedRows";
        if ("SLA_BREACH".equals(event)) return "durationMs";
        return null;
    }

    private static Long count(Object value) {
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)) return null;
        long n = ((Number) value).longValue();
        return n < 0 ? null : n;
    }

    static boolean matches(Map<String, Object> rule, Map<String, Object> facts) {
        if (!Boolean.TRUE.equals(rule.get("enabled"))) return false;
        Object scopeId = rule.get("scopeId");
        Object scope = rule.get("scopeType");
        if (!"GLOBAL".equals(scope)) {
            if (!(scopeId instanceof String) || ((String) scopeId).trim().isEmpty()) return false;
            if (!("FLOW".equals(scope) && scopeId.equals(facts.get("flowId")))
                    && !("SCHEDULE".equals(scope) && scopeId.equals(facts.get("scheduleId")))) return false;
        }
        String event = String.valueOf(rule.get("eventType"));
        Object threshold = rule.get("threshold");
        // Legacy rules stay readable, but invalid ones never expand or send queued deliveries.
        if (!thresholdValid(event, threshold)) return false;
        switch (event) {
            case "RUN_FAILED":
                return Arrays.asList("FAILED", "PARTIALLY_COMMITTED", "COMMIT_OUTCOME_UNKNOWN").contains(facts.get("status"));
            case "RUN_TIMEOUT":
                return "TIMEOUT".equalsIgnoreCase(String.valueOf(facts.get("errorCode")));
            case "WORKER_OFFLINE":
                return Arrays.asList("WORKER_EXITED", "LEASE_LOST", "ADMISSION_DENIED", "ETL_WORKER_NOT_CONFIGURED")
                        .contains(String.valueOf(facts.get("errorCode")).toUpperCase(java.util.Locale.ROOT));
            case "REJECT_THRESHOLD":
            case "SLA_BREACH":
                String metric = metric(event);
                Long actual = count(facts.get(metric));
                // Only REJECT_THRESHOLD has a default. An execution timeout is not an SLA.
                Long bound = threshold == null ? Long.valueOf(0L) : count(((Map<?, ?>) threshold).get(metric));
                return actual != null && bound != null && actual > bound;
            default:
                return false;
        }
    }
}
