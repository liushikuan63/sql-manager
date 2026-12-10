package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * EXP-12C: at-least-once delivery of terminal-notification outbox rows. Every state change is a CAS,
 * so a second instance can only skip a row, never double-claim it. Delivery never blocks a run: the
 * outbox row was already committed with the terminal fact.
 */
@Component
public class EtlNotifyDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(EtlNotifyDispatcher.class);
    private static final int SCAN_LIMIT = 200;
    private static final int MAX_ATTEMPTS = 5;
    private static final long LEASE_SECONDS = 600L;
    private static final String CHANNEL_UNAVAILABLE = "ETL_NOTIFY_CHANNEL_UNAVAILABLE";
    private static final String OUTBOX_CORRUPT = "ETL_NOTIFY_OUTBOX_CORRUPT";
    private static final DateTimeFormatter FILE_DAY = DateTimeFormatter.ofPattern("yyyyMMdd")
            .withZone(ZoneOffset.UTC);

    /** Test seam: the production channels are LOG and FILE; tests use an in-memory sink. */
    public interface Sink {
        void deliver(Delivery delivery) throws Exception;
    }

    public static final class Delivery {
        public final String id;
        public final String runId;
        public final String eventType;
        public final String payloadJson;
        public final int attempts;

        Delivery(String id, String runId, String eventType, String payloadJson, int attempts) {
            this.id = id;
            this.runId = runId;
            this.eventType = eventType;
            this.payloadJson = payloadJson;
            this.attempts = attempts;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Sink sink;

    @Autowired
    public EtlNotifyDispatcher(JdbcTemplate jdbc, Environment environment, ObjectMapper json) {
        this(jdbc, json, configured(environment, json));
    }

    EtlNotifyDispatcher(JdbcTemplate jdbc, ObjectMapper json, Sink sink) {
        this.jdbc = jdbc;
        this.json = json;
        this.sink = sink;
    }

    @Scheduled(fixedDelayString = "${sql-manager.etl.notify.scan-interval-ms:5000}",
            initialDelayString = "${sql-manager.etl.notify.initial-delay-ms:10000}")
    public void scheduledScan() {
        try {
            scanOnce();
        } catch (RuntimeException failure) {
            // Never log the exception message: it may carry a path or a connection detail.
            LOG.warn("ETL notify scan stopped; READY rows stay READY and are retried next scan");
        }
    }

    /** One deterministic pass; exposed for focused tests. Returns the number of SENT rows. */
    public int scanOnce() {
        final Instant now = Instant.now();
        reclaimExpiredLeases(now);
        List<Delivery> ready = jdbc.query("SELECT id,run_id,event_type,payload_json,attempts"
                        + " FROM t_etl_notify_outbox WHERE status='READY'"
                        + " AND (next_attempt_at IS NULL OR next_attempt_at<=?)"
                        + " ORDER BY create_time,id LIMIT ?",
                (row, index) -> new Delivery(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getInt(5)),
                Timestamp.from(now), SCAN_LIMIT);
        int sent = 0;
        for (Delivery delivery : ready) {
            if (!claim(delivery.id, now)) { continue; }
            int attempts = delivery.attempts + 1;
            if (!runIsDeliverable(delivery.runId)) {
                jdbc.update("UPDATE t_etl_notify_outbox SET status='SKIPPED_REVOKED',last_error=?,update_time=?"
                        + " WHERE id=? AND status='SENDING'", "ETL_NOTIFY_REVOKED", Timestamp.from(now), delivery.id);
                continue;
            }
            try {
                sink.deliver(delivery);
                jdbc.update("UPDATE t_etl_notify_outbox SET status='SENT',last_error=NULL,update_time=?"
                        + " WHERE id=? AND status='SENDING'", Timestamp.from(now), delivery.id);
                sent++;
            } catch (Exception failure) {
                if (attempts >= MAX_ATTEMPTS) {
                    jdbc.update("UPDATE t_etl_notify_outbox SET status='DEAD',last_error=?,update_time=?"
                            + " WHERE id=? AND status='SENDING'", CHANNEL_UNAVAILABLE, Timestamp.from(now), delivery.id);
                } else {
                    jdbc.update("UPDATE t_etl_notify_outbox SET status='READY',last_error=?,next_attempt_at=?,"
                                    + "update_time=? WHERE id=? AND status='SENDING'",
                            CHANNEL_UNAVAILABLE, Timestamp.from(now.plusSeconds(backoff(attempts))),
                            Timestamp.from(now), delivery.id);
                }
            }
        }
        return sent;
    }

    private void reclaimExpiredLeases(Instant now) {
        jdbc.update("UPDATE t_etl_notify_outbox SET status='READY',update_time=?"
                        + " WHERE status='SENDING' AND update_time<?",
                Timestamp.from(now), Timestamp.from(now.minusSeconds(LEASE_SECONDS)));
    }

    private boolean claim(String id, Instant now) {
        return jdbc.update("UPDATE t_etl_notify_outbox SET status='SENDING',attempts=attempts+1,update_time=?"
                + " WHERE id=? AND status='READY'", Timestamp.from(now), id) == 1;
    }

    /** Pre-delivery recheck: a deleted run or an invalid owner revokes the intent without retrying. */
    private boolean runIsDeliverable(String runId) {
        List<Long> owners = jdbc.query("SELECT create_by FROM t_etl_run WHERE id=?",
                (row, index) -> row.getLong(1), runId);
        return !owners.isEmpty() && owners.get(0) > 0L;
    }

    static long backoff(int attempts) {
        return Math.min(300L, 5L << Math.min(Math.max(attempts - 1, 0), 6));
    }

    // ------------------------------------------------------------------ channels

    private static Sink configured(Environment environment, ObjectMapper json) {
        String channel = environment.getProperty("sql-manager.etl.notify.channel", "LOG")
                .trim().toUpperCase(Locale.ROOT);
        if ("FILE".equals(channel)) {
            String directory = environment.getProperty("sql-manager.etl.notify.file-directory", "").trim();
            if (directory.isEmpty()) {
                throw new IllegalStateException("sql-manager.etl.notify.file-directory is required for the FILE channel");
            }
            return fileSink(Paths.get(directory));
        }
        if (!"LOG".equals(channel)) {
            throw new IllegalStateException("Unsupported sql-manager.etl.notify.channel: " + channel);
        }
        return logSink(json);
    }

    private static Sink logSink(ObjectMapper json) {
        return delivery -> LOG.info("ETL notify event={} run={} status={}",
                delivery.eventType, delivery.runId, statusOf(json, delivery.payloadJson));
    }

    private static Sink fileSink(Path directory) {
        return delivery -> {
            Files.createDirectories(directory);
            Path file = directory.resolve("notify-" + FILE_DAY.format(Instant.now()) + ".log");
            Files.write(file, (delivery.payloadJson + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        };
    }

    private static String statusOf(ObjectMapper json, String payloadJson) {
        try {
            JsonNode payload = json.readTree(payloadJson);
            JsonNode status = payload == null ? null : payload.get("status");
            return status == null || status.isNull() ? "UNKNOWN" : status.asText("UNKNOWN");
        } catch (IOException | RuntimeException corrupt) {
            return OUTBOX_CORRUPT;
        }
    }
}
