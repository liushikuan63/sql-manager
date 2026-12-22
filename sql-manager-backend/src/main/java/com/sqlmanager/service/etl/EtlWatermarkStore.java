package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * EXP-13A: the append-only watermark ledger. A row exists only after a committed run; every write is
 * a CAS on the previous cursor hash and generation, so a late or duplicated commit can never move a
 * cursor backwards or overwrite a newer one.
 */
@Service
public class EtlWatermarkStore {
    static final int STATE_VERSION = 1;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public EtlWatermarkStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper objectMapper) {
        this(jdbc, transactionManager, objectMapper, Clock.systemUTC());
    }

    public EtlWatermarkStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                             ObjectMapper objectMapper, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = Objects.requireNonNull(objectMapper).copy()
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
        this.clock = Objects.requireNonNull(clock);
    }

    /** Null means "no watermark yet": the next run must read from the beginning. */
    public Map<String, Object> load(String flowId, String versionId, String sourceNodeId) {
        try {
            List<Map<String, Object>> rows = jdbc.query(
                    "SELECT cursor_json,cursor_hash,committed_generation,committed_run_id,committed_at,state_version"
                            + " FROM t_etl_watermark WHERE id=?",
                    (row, index) -> map("cursor", parse(row.getString(1)), "cursorJson", row.getString(1),
                            "cursorHash", row.getString(2), "committedGeneration", row.getLong(3),
                            "committedRunId", row.getString(4), "committedAt", row.getTimestamp(5).toInstant().toString(),
                            "stateVersion", row.getInt(6)), identity(flowId, versionId, sourceNodeId));
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.get(0);
            if (!Integer.valueOf(STATE_VERSION).equals(row.get("stateVersion"))
                    || !hash((String) row.get("cursorJson")).equals(row.get("cursorHash"))) {
                throw error("ETL_WATERMARK_STALE", 503);
            }
            return row;
        } catch (DataAccessException unavailable) {
            throw error("ETL_WATERMARK_STALE", 503);
        }
    }

    /**
     * Advance after a committed run. Returns the persisted row, or the existing row for an exact
     * replay of the same run. A non-increasing tuple is rejected, never silently ignored.
     */
    public Map<String, Object> advance(String flowId, String versionId, String sourceNodeId,
                                       String expectedHash, long expectedGeneration, String runId, long runGeneration,
                                       List<String> columns, List<String> typeTags, List<Object> values) {
        return persist(flowId, versionId, sourceNodeId, expectedHash, expectedGeneration, runId, runGeneration,
                columns, typeTags, values, null);
    }

    /** Obtain proof outside the ledger transaction. Its old and new cursor bytes are checked again under lock. */
    Map<String, Object> advanceText(String flowId, String versionId, String sourceNodeId,
                                    String expectedHash, long expectedGeneration, String runId, long runGeneration,
                                    List<String> columns, List<String> typeTags, List<Object> values,
                                    EtlJdbcCompiler compiler, JsonNode source) {
        String next = cursor(columns, typeTags, values);
        Map<String, Object> prior = load(flowId, versionId, sourceNodeId);
        if (prior == null || !Objects.equals(expectedHash, prior.get("cursorHash"))
                || !typeTags.contains("STRING") || !sourceNodeId.equals(source.path("nodeId").textValue())) {
            throw error("ETL_WATERMARK_CONFLICT", 409);
        }
        if (!compiler.increasingCursor(source, forWorker((JsonNode) prior.get("cursor")), parse(next))) {
            throw error("ETL_WATERMARK_STALE", 409);
        }
        return persist(flowId, versionId, sourceNodeId, expectedHash, expectedGeneration, runId, runGeneration,
                columns, typeTags, values, next);
    }

    private Map<String, Object> persist(String flowId, String versionId, String sourceNodeId,
                                        String expectedHash, long expectedGeneration, String runId, long runGeneration,
                                        List<String> columns, List<String> typeTags, List<Object> values, String sourceCheckedCursor) {
        if (runGeneration < 1L || runId == null || runId.isEmpty()
                || columns == null || typeTags == null || values == null
                || columns.isEmpty() || columns.size() != typeTags.size() || columns.size() != values.size()) {
            throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422);
        }
        final String id = identity(flowId, versionId, sourceNodeId);
        final String cursorJson = cursor(columns, typeTags, values);
        final String newHash = hash(cursorJson);
        return safely(() -> transactions.execute(status -> {
            List<Map<String, Object>> rows = jdbc.query(
                    "SELECT cursor_hash,committed_generation,committed_run_id,cursor_json,committed_at"
                            + " FROM t_etl_watermark WHERE id=? FOR UPDATE",
                    (row, index) -> map("cursorHash", row.getString(1), "committedGeneration", row.getLong(2),
                            "committedRunId", row.getString(3), "cursorJson", row.getString(4),
                            "committedAt", row.getTimestamp(5).toInstant().toString()), id);
            Timestamp now = Timestamp.from(clock.instant());
            if (rows.isEmpty()) {
                if (expectedGeneration != 0L) throw error("ETL_WATERMARK_CONFLICT", 409);
                jdbc.update("INSERT INTO t_etl_watermark (id,flow_id,version_id,source_node_id,state_version,"
                                + "cursor_json,cursor_hash,committed_generation,committed_run_id,committed_at,"
                                + "create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        id, flowId, versionId, sourceNodeId, STATE_VERSION, cursorJson, newHash,
                        runGeneration, runId, now, now, now);
                return row(id);
            }
            Map<String, Object> existing = rows.get(0);
            String oldHash = (String) existing.get("cursorHash");
            long oldGeneration = ((Number) existing.get("committedGeneration")).longValue();
            if (!oldHash.equals(expectedHash) || oldGeneration != expectedGeneration
                    || !oldHash.equals(hash((String) existing.get("cursorJson")))) {
                throw error("ETL_WATERMARK_CONFLICT", 409);
            }
            if (newHash.equals(oldHash) && runId.equals(existing.get("committedRunId"))) {
                return row(id);
            }
            if (sourceCheckedCursor != null ? !sourceCheckedCursor.equals(cursorJson)
                    : compare(values, parseValues((String) existing.get("cursorJson")), typeTags) <= 0) {
                throw error("ETL_WATERMARK_STALE", 409);
            }
            int changed = jdbc.update("UPDATE t_etl_watermark SET cursor_json=?,cursor_hash=?,"
                            + "committed_generation=?,committed_run_id=?,committed_at=?,update_time=?"
                            + " WHERE id=? AND cursor_hash=? AND committed_generation=?",
                    cursorJson, newHash, runGeneration, runId, now, now, id, oldHash, oldGeneration);
            if (changed != 1) { throw error("ETL_WATERMARK_CONFLICT", 409); }
            return row(id);
        }));
    }

    public static String identity(String flowId, String versionId, String sourceNodeId) {
        if (flowId == null || versionId == null || sourceNodeId == null
                || flowId.isEmpty() || versionId.isEmpty() || sourceNodeId.isEmpty()) {
            throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422);
        }
        return hash("watermark\u0000" + flowId + "\u0000" + versionId + "\u0000" + sourceNodeId);
    }

    static String cursor(List<String> columns, List<String> typeTags, List<Object> values) {
        Map<String, Object> cursor = new LinkedHashMap<>();
        cursor.put("cols", new ArrayList<>(columns));
        cursor.put("typeTags", new ArrayList<>(typeTags));
        cursor.put("values", new ArrayList<>(values));
        try {
            return new ObjectMapper().writeValueAsString(cursor);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422);
        }
    }

    static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) { hex.append(String.format(Locale.ROOT, "%02x", value)); }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Lexicographic tuple comparison over the declared type tags. */
    static int compare(List<Object> left, List<Object> right, List<String> tags) {
        if (left.size() != right.size() || left.size() != tags.size()) {
            throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422);
        }
        for (int index = 0; index < left.size(); index++) {
            int result = compareOne(left.get(index), right.get(index), tags.get(index));
            if (result != 0) { return result; }
        }
        return 0;
    }

    private static int compareOne(Object left, Object right, String tag) {
        if (left == null || right == null) { throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422); }
        if ("INT64".equals(tag) || "DECIMAL".equals(tag)) {
            return new BigDecimal(left.toString()).compareTo(new BigDecimal(right.toString()));
        }
        // ISO instants with and without a fractional part and base64 strings do not sort
        // like their underlying database values. Compare the decoded values, not the wire text.
        try {
            if ("INSTANT".equals(tag)) return Instant.parse(left.toString()).compareTo(Instant.parse(right.toString()));
            if ("BINARY".equals(tag)) {
                byte[] a = binary(left), b = binary(right);
                for (int i = 0; i < Math.min(a.length, b.length); i++) {
                    int cmp = Integer.compare(a[i] & 0xff, b[i] & 0xff);
                    if (cmp != 0) return cmp;
                }
                return Integer.compare(a.length, b.length);
            }
        } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
            throw error("ETL_WATERMARK_KEY_UNSUPPORTED", 422);
        }
        return left.toString().compareTo(right.toString());
    }

    private static byte[] binary(Object value) {
        return value instanceof byte[] ? (byte[]) value : java.util.Base64.getDecoder().decode(value.toString());
    }

    private Map<String, Object> row(String id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT id,flow_id,version_id,source_node_id,state_version,cursor_json,cursor_hash,"
                        + "committed_generation,committed_run_id,committed_at FROM t_etl_watermark WHERE id=?",
                (result, index) -> map("cursor", parse(result.getString(6)), "cursorJson", result.getString(6),
                        "cursorHash", result.getString(7), "committedGeneration", result.getLong(8),
                        "committedRunId", result.getString(9), "committedAt", result.getTimestamp(10).toInstant().toString(),
                        "stateVersion", result.getInt(5)), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Older supervisors persisted JSON booleans as text. Never rewrite the bytes that back the CAS. */
    static JsonNode forWorker(JsonNode persisted) {
        JsonNode copy = persisted.deepCopy();
        if (copy.path("values").isArray()) {
            ArrayNode values = (ArrayNode) copy.get("values");
            for (int i = 0; i < values.size(); i++) {
                if (!"BOOLEAN".equals(copy.path("typeTags").path(i).textValue())) continue;
                String text = values.get(i).textValue();
                if ("true".equals(text) || "false".equals(text)) values.set(i, Boolean.valueOf(text));
            }
        }
        return copy;
    }

    private List<Object> parseValues(String cursorJson) {
        List<Object> values = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode node : parse(cursorJson).get("values")) {
            values.add(node.isNumber() ? node.decimalValue() : node.asText());
        }
        return values;
    }

    private com.fasterxml.jackson.databind.JsonNode parse(String cursorJson) {
        try {
            return json.readTree(cursorJson);
        } catch (Exception corrupt) {
            throw error("ETL_WATERMARK_STALE", 503);
        }
    }

    private static <T> T safely(java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException | org.springframework.transaction.TransactionException unavailable) {
            throw error("ETL_WATERMARK_CONFLICT", 503);
        }
    }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) { value.put((String) entries[index], entries[index + 1]); }
        return value;
    }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
}
