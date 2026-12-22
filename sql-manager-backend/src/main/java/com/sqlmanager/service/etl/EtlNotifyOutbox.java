package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * EXP-12C: terminal-notification outbox. The row is written inside the caller's transaction, so the
 * terminal fact and the delivery intent commit or roll back together.
 *
 * <p>Dedupe is decided by a read before the insert. Catching a unique-key violation instead would
 * abort the whole PostgreSQL transaction, and the H2 test suite would not notice the difference.</p>
 */
final class EtlNotifyOutbox {
    static final String RUN_TERMINAL = "RUN_TERMINAL";
    static final String RUN_RESULT_RECORDED = "RUN_RESULT_RECORDED";
    static final String ALERT_TERMINAL = "ALERT_TERMINAL";
    static final String ALERT_RESULT = "ALERT_RESULT";
    static final String ALERT_DELIVERY = "ALERT_DELIVERY";
    static final int DEDUPE_MAX = 160;
    private static final Set<String> EVENT_TYPES = new HashSet<>(
            Arrays.asList(RUN_TERMINAL, RUN_RESULT_RECORDED));
    private static final Set<String> PAYLOAD_KEYS = new HashSet<>(
            Arrays.asList("runId", "status", "endTime", "eventType", "supervisorStopCode"));

    private EtlNotifyOutbox() { }

    /** Package-private on purpose: the redaction test drives the whitelist through this seam. */
    static void enqueue(JdbcTemplate jdbc, ObjectMapper json, String runId, long generation,
                        String snapshotHash, String eventType, Map<String, Object> payload, Timestamp now) {
        enqueue(jdbc, json, runId, generation, snapshotHash, eventType, payload, now, false);
    }

    // Keep the legacy sink and Alert Center in different state namespaces. The caller holds the
    // run lock; an insertion failure rolls back both intents AND the corresponding run/result fact.
    static void enqueue(JdbcTemplate jdbc, ObjectMapper json, String runId, long generation,
                        String snapshotHash, String eventType, Map<String, Object> payload, Timestamp now,
                        boolean alertsEnabled) {
        validate(eventType, payload);
        insert(jdbc, runId, generation, snapshotHash, eventType, dedupeKey(runId, eventType, generation, snapshotHash),
                encode(json, payload), "READY", now);
        if (alertsEnabled) {
            String alertType = RUN_TERMINAL.equals(eventType) ? ALERT_TERMINAL : ALERT_RESULT;
            insert(jdbc, runId, generation, snapshotHash, alertType, dedupeKey(runId, alertType, generation, snapshotHash),
                    encode(json, payload), "A_READY", now);
        }
    }

    static void enqueueDelivery(JdbcTemplate jdbc, ObjectMapper json, String runId, long generation,
                                String snapshotHash, String eventType, String ruleId, String channelId, Timestamp now) {
        // The result and the terminal fact can arrive in either order. Neither the observation type
        // nor mutable rule/channel configuration is part of the delivery identity.
        Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("eventType", eventType);
        target.put("ruleId", ruleId);
        target.put("channelId", channelId);
        String key = deliveryKey(runId, generation, eventType, ruleId, channelId);
        insert(jdbc, runId, generation, snapshotHash, ALERT_DELIVERY, key, encode(json, target), "A_READY", now);
    }

    static String deliveryKey(String runId, long generation, String eventType, String ruleId, String channelId) {
        String identity = runId + "\0" + generation + "\0" + eventType + "\0" + ruleId + "\0" + channelId;
        return "ALERT:" + UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void insert(JdbcTemplate jdbc, String runId, long generation, String snapshotHash,
                               String eventType, String dedupe, String payload, String state, Timestamp now) {
        Long existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_notify_outbox WHERE dedupe_key=?", Long.class, dedupe);
        if (existing != null && existing > 0L) { return; }
        jdbc.update("INSERT INTO t_etl_notify_outbox (id,run_id,execution_generation,snapshot_hash,"
                        + "event_type,dedupe_key,payload_json,status,attempts,next_attempt_at,last_error,"
                        + "create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(), runId, generation, snapshotHash, eventType, dedupe,
                payload, state, 0, null, null, now, now);
    }

    static String dedupeKey(String runId, String eventType, long generation, String snapshotHash) {
        String key = runId + ":" + eventType + ":" + generation + ":" + snapshotHash;
        if (key.length() > DEDUPE_MAX) { throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422); }
        return key;
    }

    static boolean validSupervisorStop(Object status, Object code) {
        return ("FAILED".equals(status) || "COMMIT_OUTCOME_UNKNOWN".equals(status))
                && ("TIMEOUT".equals(code) || "WORKER_EXITED".equals(code));
    }

    private static void validate(String eventType, Map<String, Object> payload) {
        if (!EVENT_TYPES.contains(eventType) || payload == null) {
            throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422);
        }
        for (String key : payload.keySet()) {
            if (!PAYLOAD_KEYS.contains(key)) { throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422); }
        }
        Object runId = payload.get("runId");
        Object status = payload.get("status");
        if (payload.containsKey("supervisorStopCode") && (!RUN_TERMINAL.equals(eventType)
                || !validSupervisorStop(status, payload.get("supervisorStopCode")))) {
            throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422);
        }
        if (!(runId instanceof String) || ((String) runId).isEmpty()
                || !(status instanceof String) || ((String) status).isEmpty()) {
            throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422);
        }
    }

    private static String encode(ObjectMapper json, Map<String, Object> payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new EtlFlowException("ETL_NOTIFY_PAYLOAD_INVALID", 422);
        }
    }
}
