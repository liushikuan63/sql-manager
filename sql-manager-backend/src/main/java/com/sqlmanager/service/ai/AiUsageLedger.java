package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.audit.OperationEventService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** A committed reservation counts even on timeout, crash or an upstream response without usage. */
@Component
final class AiUsageLedger {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final OperationEventService events;
    private final TransactionTemplate transaction;

    AiUsageLedger(JdbcTemplate jdbc, OperationEventService events, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.events = events;
        transaction = new TransactionTemplate(manager);
    }

    ObjectNode usage(long actor) {
        return usage(actor, Instant.now());
    }

    private ObjectNode usage(long actor, Instant now) {
        Instant day = now.truncatedTo(ChronoUnit.DAYS);
        Instant window = now.minusSeconds(60);
        Instant lowerBound = window.isBefore(day) ? window : day;
        return jdbc.query("SELECT r.occurred_at, f.detail_json FROM t_operation_event r LEFT JOIN t_operation_event f"
                        + " ON r.target_id=f.target_id AND r.actor_id=f.actor_id AND f.target_type='AI' AND f.action='AI_RESULT'"
                        + " WHERE r.target_type='AI' AND r.action='AI_REQUEST' AND r.actor_id=? AND r.occurred_at>=? AND r.occurred_at<?",
                rows -> {
                    int requests = 0, unknown = 0, recent = 0;
                    long tokens = 0;
                    while (rows.next()) {
                        Instant request = rows.getTimestamp(1).toInstant();
                        if (request.isAfter(window)) recent++;
                        if (request.isBefore(day)) continue;
                        requests++;
                        String json = rows.getString(2);
                        try {
                            JsonNode usage = json == null ? null : JSON.readTree(json).path("units");
                            if (usage == null || !usage.isIntegralNumber() || usage.longValue() < 0) unknown++;
                            else tokens = Math.addExact(tokens, usage.longValue());
                        } catch (IOException invalid) { throw new IllegalStateException("AI_UNAVAILABLE"); }
                    }
                    return AiCatalog.object().put("requests", requests).put("unknown", unknown).put("tokens", tokens)
                            .put("recent", recent);
                }, actor, Timestamp.from(lowerBound), Timestamp.from(day.plus(1, ChronoUnit.DAYS)));
    }

    // The application execution gate permits one owner. The audit head also serializes reservations
    // in separate transactions. Release it before starting any external call.
    synchronized void reserve(long actor, String id, String provider, String task, int limit) {
        transaction.executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT last_sequence FROM t_operation_event_head WHERE id=1 FOR UPDATE", Long.class);
            ObjectNode count = usage(actor);
            if (count.get("requests").intValue() >= limit) throw new IllegalArgumentException("AI_BUDGET");
            if (count.get("recent").intValue() >= 10) throw new IllegalArgumentException("AI_RATE_LIMIT");
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("provider", provider);
            detail.put("task", task);
            events.append(actor, "AI_REQUEST", "AI", id, detail);
        });
    }

    void finish(long actor, String id, boolean ok, long duration, JsonNode usage) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("ok", ok);
        detail.put("durationMs", duration);
        if (usage != null && usage.path("known").asBoolean(false)) {
            long input = AiCatalog.number(usage, "inputTokens", 0, Integer.MAX_VALUE);
            long output = AiCatalog.number(usage, "outputTokens", 0, Integer.MAX_VALUE);
            detail.put("units", input + output);
        }
        transaction.executeWithoutResult(tx -> events.append(actor, "AI_RESULT", "AI", id, detail));
    }

    void record(long actor, String action, String id) {
        transaction.executeWithoutResult(tx -> events.append(actor, action, "AI", id, Collections.emptyMap()));
    }
}
