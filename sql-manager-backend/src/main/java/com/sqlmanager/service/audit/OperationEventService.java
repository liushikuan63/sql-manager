package com.sqlmanager.service.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Append-only operation audit chain (EXP-15B v8).
 *
 * <p>Every business mutation must append its audit event in the same management transaction as the
 * business rows, and the event table is protected by a hash chain whose head is a single CAS row.
 * This service owns the only write path:
 *
 * <ul>
 *   <li>{@link #append} participates in the caller's transaction and never commits on its own.</li>
 *   <li>{@link #appendDenied} is a standalone transaction used by authorization code before it
 *       returns a 403: the contract requires a durable DENIED event first, and a 503 if the audit
 *       store is unavailable, so an unrecorded denial can never leak through.</li>
 *   <li>{@link #verify} re-reads the whole chain and fails on any gap, broken link, forged hash or
 *       head disagreement. Startup readiness uses it; it never repairs or rewrites history.</li>
 * </ul>
 *
 * <p>The canonical hash input is versioned and deterministic:
 * {@code v1 \n sequence \n actor \n action \n targetType \n targetId \n occurredAtMicros \n detailJson \n prevHash}.
 * Detail JSON is written with sorted keys and compact separators so the same logical event always
 * hashes identically independent of map iteration order.
 */
@Service
public class OperationEventService {

    /** Maximum wait for the single audit head, matching the contract's 5 second bound. */
    static final int HEAD_LOCK_TIMEOUT_SECONDS = 5;
    /** One initial attempt plus at most two retries. */
    static final int MAX_ATTEMPTS = 3;
    static final int ALGORITHM_VERSION = 1;
    public static final String ZERO_HASH = "0000000000000000000000000000000000000000000000000000000000000000";

    private static final DateTimeFormatter MICROS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    /** Detail fields that would carry credential material are never accepted in the audit chain. */
    private static final Pattern FORBIDDEN_DETAIL_KEY = Pattern.compile(
            "(?i).*(secret|password|passwd|cipher|credential|token|private.?key).*");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public OperationEventService(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Result of one append, useful for tests and callers that need the exact sequence. */
    public static final class Appended {
        public final String eventId;
        public final long sequence;
        public final String eventHash;

        Appended(String eventId, long sequence, String eventHash) {
            this.eventId = eventId;
            this.sequence = sequence;
            this.eventHash = eventHash;
        }
    }

    /**
     * Appends one event inside the caller's current transaction. The caller must already hold all
     * business locks; the audit head is the last lock in the contract's global order.
     */
    public Appended append(Long actorId, String action, String targetType, String targetId,
                           Map<String, Object> detail) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("audit append requires an active business transaction");
        }
        return appendInternal(actorId, action, targetType, targetId, detail);
    }

    /**
     * Records a DENIED event in its own transaction. Returns normally after the event is durable;
     * a failure is reported as {@link AuditUnavailableException} so the caller returns 503 instead
     * of an unrecorded 403.
     */
    public Appended appendDenied(Long actorId, String action, String targetType, String targetId,
                                 Map<String, Object> detail) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return transaction.execute(status ->
                        appendInternal(actorId, action, targetType, targetId, detail));
            } catch (RuntimeException failure) {
                last = failure;
                sleepBackoff(attempt);
            }
        }
        throw new AuditUnavailableException("audit store unavailable; denial not recorded", last);
    }

    private Appended appendInternal(Long actorId, String action, String targetType, String targetId,
                                    Map<String, Object> detail) {
        requireText(action, "action");
        requireText(targetType, "targetType");
        requireText(targetId, "targetId");
        String detailJson = canonicalJson(detail == null ? Collections.emptyMap() : detail);
        long sequence;
        String prevHash;
        long revision;
        try {
            long[] head = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<long[]>) connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT last_sequence,last_hash,revision FROM t_operation_event_head WHERE id=1 FOR UPDATE")) {
                    statement.setQueryTimeout(HEAD_LOCK_TIMEOUT_SECONDS);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            throw new AuditUnavailableException("audit head is missing; migration incomplete");
                        }
                        return new long[]{rows.getLong(1), rows.getLong(3)};
                    }
                }
            });
            // Re-read the hash as text through the same transactional connection.
            String hash = jdbc.queryForObject(
                    "SELECT last_hash FROM t_operation_event_head WHERE id=1", String.class);
            if (head == null || hash == null) {
                throw new AuditUnavailableException("audit head is missing; migration incomplete");
            }
            sequence = head[0] + 1L;
            revision = head[1];
            prevHash = hash;
        } catch (AuditUnavailableException auditFailure) {
            throw auditFailure;
        } catch (org.springframework.dao.DataAccessException failure) {
            throw new AuditUnavailableException("audit head lock failed", failure);
        }
        Timestamp occurredAt = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS));
        String occurredText = MICROS.format(occurredAt.toInstant());
        String eventHash = hash(sequence, actorId, action, targetType, targetId, occurredText,
                detailJson, prevHash);
        String eventId = UUID.randomUUID().toString();
        try {
            jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                            + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    eventId, sequence, actorId, action, targetType, targetId, detailJson, occurredAt,
                    prevHash, eventHash, ALGORITHM_VERSION);
            int updated = jdbc.update("UPDATE t_operation_event_head SET last_sequence=?,last_hash=?,"
                            + "revision=?,updated_at=? WHERE id=1 AND revision=?",
                    sequence, eventHash, revision + 1L, occurredAt, revision);
            if (updated != 1) {
                throw new AuditUnavailableException("audit head CAS lost");
            }
        } catch (org.springframework.dao.DataAccessException failure) {
            throw new AuditUnavailableException("audit append failed", failure);
        }
        return new Appended(eventId, sequence, eventHash);
    }

    private void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("audit " + name + " is required");
        }
    }

    private static void sleepBackoff(int attempt) {
        long millis = attempt == 0 ? 25L : 50L;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Verifies the stored chain from genesis to head. Returns the number of verified events.
     * Any inconsistency throws {@link AuditIntegrityException}; it never truncates or rewrites.
     */
    public int verify() {
        List<EventRow> events = new ArrayList<>();
        try {
            jdbc.query("SELECT event_id,sequence_no,actor_id,action,target_type,target_id,detail_json,"
                            + "occurred_at,prev_hash,event_hash,algorithm_version FROM t_operation_event"
                            + " ORDER BY sequence_no",
                    rows -> {
                        EventRow row = new EventRow();
                        row.eventId = rows.getString(1);
                        row.sequence = rows.getLong(2);
                        long actor = rows.getLong(3);
                        row.actorId = rows.wasNull() ? null : actor;
                        row.action = rows.getString(4);
                        row.targetType = rows.getString(5);
                        row.targetId = rows.getString(6);
                        row.detailJson = rows.getString(7);
                        row.occurredAt = rows.getTimestamp(8);
                        row.prevHash = rows.getString(9);
                        row.eventHash = rows.getString(10);
                        row.algorithmVersion = rows.getInt(11);
                        events.add(row);
                    });
            long headSequence;
            String headHash;
            Map<String, Object> head = jdbc.queryForMap(
                    "SELECT last_sequence,last_hash FROM t_operation_event_head WHERE id=1");
            if (head.isEmpty()) throw new AuditIntegrityException("audit head missing");
            Object rawSequence = head.containsKey("last_sequence") ? head.get("last_sequence")
                    : head.get("LAST_SEQUENCE");
            Object rawHash = head.containsKey("last_hash") ? head.get("last_hash") : head.get("LAST_HASH");
            headSequence = ((Number) rawSequence).longValue();
            headHash = (String) rawHash;
            String prev = ZERO_HASH;
            long expected = 1L;
            for (EventRow event : events) {
                if (event.sequence != expected) {
                    throw new AuditIntegrityException("audit sequence gap at " + event.sequence);
                }
                if (!prev.equals(event.prevHash)) {
                    throw new AuditIntegrityException("audit prev-hash mismatch at " + event.sequence);
                }
                String calculated = hash(event.sequence, event.actorId, event.action, event.targetType,
                        event.targetId, MICROS.format(event.occurredAt.toInstant()), event.detailJson,
                        event.prevHash);
                if (!calculated.equals(event.eventHash)) {
                    throw new AuditIntegrityException("audit event hash mismatch at " + event.sequence);
                }
                prev = event.eventHash;
                expected++;
            }
            if (headSequence != expected - 1 || !headHash.equals(prev)) {
                throw new AuditIntegrityException("audit head disagrees with chain");
            }
            return events.size();
        } catch (AuditIntegrityException integrity) {
            throw integrity;
        } catch (org.springframework.dao.DataAccessException failure) {
            throw new AuditUnavailableException("audit verification could not read the chain", failure);
        }
    }

    // ------------------------------------------------------------------ canonical encoding

    /** Deterministic canonical JSON used as hash material. Package-visible for golden tests. */
    static String canonicalJson(Map<String, Object> value) {
        StringBuilder out = new StringBuilder();
        writeValue(out, value);
        return out.toString();
    }

    private static void writeValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Map) {
            Map<String, Object> map = sorted((Map<?, ?>) value);
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                if (FORBIDDEN_DETAIL_KEY.matcher(entry.getKey()).matches()) {
                    throw new IllegalArgumentException("audit detail must not contain credential fields: "
                            + entry.getKey());
                }
                if (!first) out.append(',');
                first = false;
                writeString(out, entry.getKey());
                out.append(':');
                writeValue(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(',');
                first = false;
                writeValue(out, item);
            }
            out.append(']');
        } else if (value instanceof Boolean) {
            out.append(value.toString());
        } else if (value instanceof Number) {
            out.append(canonicalNumber((Number) value));
        } else {
            writeString(out, value.toString());
        }
    }

    private static Map<String, Object> sorted(Map<?, ?> source) {
        Map<String, Object> ordered = new LinkedHashMap<>();
        source.keySet().stream().map(String::valueOf).sorted()
                .forEach(key -> {
                    Object found = null;
                    for (Map.Entry<?, ?> entry : source.entrySet()) {
                        if (String.valueOf(entry.getKey()).equals(key)) {
                            found = entry.getValue();
                            break;
                        }
                    }
                    ordered.put(key, found);
                });
        return ordered;
    }

    private static String canonicalNumber(Number value) {
        if (value instanceof Double || value instanceof Float) {
            double d = value.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("audit detail numbers must be finite");
            }
            return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        if (value instanceof java.math.BigDecimal) {
            return ((java.math.BigDecimal) value).stripTrailingZeros().toPlainString();
        }
        return value.toString();
    }

    private static void writeString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
    }

    /** Version-one chain hash. Package-visible so golden vectors can be asserted. */
    static String hash(long sequence, Long actorId, String action, String targetType, String targetId,
                       String occurredAtMicros, String detailJson, String prevHash) {
        String canonical = "v1\n" + sequence + "\n"
                + (actorId == null ? "" : actorId.toString()) + "\n"
                + action + "\n" + targetType + "\n" + targetId + "\n"
                + occurredAtMicros + "\n" + detailJson + "\n" + prevHash;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(String.format("%02x", b & 255));
            return hex.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static final class EventRow {
        String eventId;
        long sequence;
        Long actorId;
        String action;
        String targetType;
        String targetId;
        String detailJson;
        Timestamp occurredAt;
        String prevHash;
        String eventHash;
        int algorithmVersion;
    }
}
