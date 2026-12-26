package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Append-only target evidence with durable request-key idempotency. */
@Service
public class EtlRunEvidenceStore {
    static final int MAX_OBSERVATION_BYTES = 8192;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public EtlRunEvidenceStore(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager transactionManager,
                              ObjectMapper objectMapper) {
        this(jdbc, transactionManager, objectMapper, Clock.systemUTC());
    }

    public EtlRunEvidenceStore(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager transactionManager,
                               ObjectMapper objectMapper, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = Objects.requireNonNull(objectMapper);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Persist a run-bound observation. Same idempotency key + request hash replays the stored row. */
    public Map<String, Object> observe(long actorId, String idempotencyKey, String runId, long generation,
                                       String snapshotHash, String targetKey, String phase, String adapter,
                                       String verdict, String observationJson) {
        if (actorId < 0L || actorId == 0L && !"BASELINE".equals(phase)) throw error("ETL_AUTH_REQUIRED", 401);
        final String run = text(runId, 36);
        final String snapshot = hash(snapshotHash);
        final String target = hash(targetKey);
        final String stage = phase(phase);
        final String selectedAdapter = adapter(adapter);
        final String selectedVerdict = verdict(verdict);
        if (generation < 1L || observationJson == null
                || observationJson.getBytes(StandardCharsets.UTF_8).length > MAX_OBSERVATION_BYTES
                || observationJson.contains("jdbc:") || observationJson.contains("password")) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        final String observationHash = EtlWatermarkStore.hash(observationJson);
        String baselineKey = actorId == 0L ? null : idempotencyKey;
        if (actorId != 0L && (baselineKey == null || !baselineKey.matches("[A-Za-z0-9_.:-]{1,128}")))
            throw error("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        return safely(() -> transactions.execute(status -> {
            if (actorId == 0L) return baselineRecord(run, generation, snapshot, target, stage,
                    selectedAdapter, selectedVerdict, observationJson, observationHash);
            ObjectNodeRequest request = new ObjectNodeRequest(actorId, baselineKey, run, generation, snapshot, target, stage);
            // Serialize append, request replay and reconciliation on the same run. Sampling itself
            // happens outside this transaction so a slow target cannot hold the management lock.
            if ("RECHECK".equals(stage)) {
                List<String> states = jdbc.queryForList("SELECT status FROM t_etl_run WHERE id=?"
                                + " AND execution_generation=? AND snapshot_hash=? FOR UPDATE",
                        String.class, run, generation, snapshot);
                if (states.size() != 1 || !canRecheck(states.get(0))) throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
            }
            Map<String, Object> replay = requestReplay(request);
            if (replay != null) return replay;
            String slot = "RECHECK".equals(stage) ? nextRecheck(run, generation, observationJson) : stage;
            Map<String, Object> persisted = record(run, generation, snapshot, target, slot, selectedAdapter,
                    selectedVerdict, observationJson, observationHash);
            String requestId = requestId(actorId, idempotencyKey);
            String response;
            try {
                response = json.writeValueAsString(persisted);
            } catch (com.fasterxml.jackson.core.JsonProcessingException serializationFailure) {
                throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
            }
            jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time)"
                            + " VALUES(?,?,?,?,?,?,?)", requestId, actorId, "EVIDENCE:" + run,
                    EtlWatermarkStore.hash(idempotencyKey), request.hash,
                    response, Timestamp.from(clock.instant()));
            return persisted;
        }));
    }

    public List<Map<String, Object>> list(String runId) {
        final String run = text(runId, 36);
        return safely(() -> jdbc.query("SELECT id,phase,adapter,verdict_class,observation_json,observation_hash,create_time,target_key "
                        + "FROM t_etl_run_evidence WHERE run_id=? ORDER BY execution_generation,phase",
                (row, index) -> view(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), row.getString(6), row.getTimestamp(7), row.getString(8)), run));
    }

    // Replay before contacting the target. The in-transaction check in observe also handles races.
    Optional<Map<String, Object>> replayRecheck(long actorId, String key, String run, long generation,
                                                String snapshot, String target) {
        if (actorId <= 0L) throw error("ETL_AUTH_REQUIRED", 401);
        ObjectNodeRequest request = new ObjectNodeRequest(actorId, key, run, generation, snapshot, target, "RECHECK");
        return Optional.ofNullable(safely(() -> requestReplay(request)));
    }

    static boolean canRecheck(Object status) {
        return "COMMIT_OUTCOME_UNKNOWN".equals(status) || "SUCCEEDED".equals(status)
                || "FAILED".equals(status) || "CANCELLED".equals(status);
    }

    public static boolean isRecheck(String phase) {
        return "RECHECK".equals(phase) || phase != null && phase.matches("RECHECK:[0-9]{8}");
    }

    // The existing unique key is (run, generation, phase). Keep the legacy first observation,
    // then append sortable revisions within VARCHAR(16). The wire phase always stays RECHECK.
    private String nextRecheck(String run, long generation, String observation) {
        String latest = jdbc.query("SELECT phase,observation_json FROM t_etl_run_evidence"
                        + " WHERE run_id=? AND execution_generation=? AND phase<>'BASELINE' ORDER BY phase DESC LIMIT 1",
                row -> {
                    if (!row.next()) return null;
                    // A slow request can finish after a newer sample. Never let it displace that sample.
                    Instant previous = sampledAt(row.getString(2));
                    if (previous != null && !previous.isAfter(clock.instant().plusSeconds(5))) {
                        Instant incoming = sampledAt(observation);
                        if (incoming == null || incoming.isBefore(previous)) throw error("ETL_EVIDENCE_STALE", 409);
                    }
                    return row.getString(1);
                }, run, generation);
        if (latest == null) return "RECHECK";
        if (!isRecheck(latest) || "RECHECK:99999999".equals(latest)) throw error("ETL_EVIDENCE_INVALID", 422);
        int revision = "RECHECK".equals(latest) ? 0 : Integer.parseInt(latest.substring(8));
        return String.format(Locale.ROOT, "RECHECK:%08d", revision + 1);
    }

    private Instant sampledAt(String observation) {
        try {
            return Instant.parse(parse(observation).path("sampledAt").asText());
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private Map<String, Object> baselineRecord(String run, long generation, String snapshot, String target,
                                               String phase, String adapter, String verdict,
                                               String observation, String observationHash) {
        return safely(() -> transactions.execute(status -> record(run, generation, snapshot, target, phase,
                adapter, verdict, observation, observationHash)));
    }

    private Map<String, Object> record(String run, long generation, String snapshot, String target, String phase,
                                       String adapter, String verdict, String observation, String observationHash) {
        Map<String, Object> existing = existing(run, generation, phase);
        if (existing != null) {
            if (!observationHash.equals(existing.get("observationHash"))) throw error("ETL_EVIDENCE_CONFLICT", 409);
            return existing;
        }
        try {
            jdbc.update("INSERT INTO t_etl_run_evidence (id,run_id,execution_generation,snapshot_hash,target_key,"
                            + "phase,adapter,verdict_class,observation_json,observation_hash,create_time)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    EtlWatermarkStore.hash("evidence\u0000" + run + "\u0000" + generation + "\u0000" + phase),
                    run, generation, snapshot, target, phase, adapter, verdict, observation, observationHash,
                    Timestamp.from(clock.instant()));
        } catch (DataIntegrityViolationException race) {
            Map<String, Object> winner = existing(run, generation, phase);
            if (winner == null || !observationHash.equals(winner.get("observationHash"))) {
                throw error("ETL_EVIDENCE_CONFLICT", 409);
            }
            return winner;
        }
        return existing(run, generation, phase);
    }

    private Map<String, Object> existing(String runId, long generation, String phase) {
        List<Map<String, Object>> rows = jdbc.query("SELECT id,phase,adapter,verdict_class,observation_json,"
                        + "observation_hash,create_time,target_key FROM t_etl_run_evidence"
                        + " WHERE run_id=? AND execution_generation=? AND phase=?",
                (row, index) -> {
                    return view(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5),
                            row.getString(6), row.getTimestamp(7), row.getString(8));
                }, runId, generation, phase);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> requestReplay(ObjectNodeRequest request) {
        String id = requestId(request.actorId, request.key);
        List<Map<String, Object>> rows = jdbc.query("SELECT request_hash,response_json FROM t_etl_request WHERE id=?",
                (row, index) -> {
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("hash", row.getString(1));
                    value.put("response", row.getString(2));
                    return value;
                }, id);
        if (rows.isEmpty()) return null;
        if (!request.hash.equals(rows.get(0).get("hash"))) throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
        try {
            JsonNode result = json.readTree((String) rows.get(0).get("response"));
            if (!result.isObject()) throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
            Map<String, Object> replay = new LinkedHashMap<>();
            replay.put("phase", result.path("phase").asText());
            replay.put("id", result.path("id").asText());
            replay.put("adapter", result.path("adapter").asText());
            replay.put("verdictClass", result.path("verdictClass").asText());
            replay.put("observation", result.get("observation"));
            replay.put("observationHash", result.path("observationHash").asText());
            replay.put("createTime", result.path("createTime").asText());
            replay.put("targetKey", result.path("targetKey").asText());
            return replay;
        } catch (EtlFlowException failure) {
            throw failure;
        } catch (Exception corrupt) {
            throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
        }
    }

    private Map<String, Object> view(String id, String phase, String adapter, String verdict, String observationJson,
                                     String observationHash, Timestamp createTime, String targetKey) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("phase", isRecheck(phase) ? "RECHECK" : phase);
        row.put("adapter", adapter);
        row.put("verdictClass", verdict);
        row.put("observation", parse(observationJson));
        row.put("observationHash", observationHash);
        row.put("createTime", createTime.toInstant().toString());
        row.put("targetKey", targetKey);
        return row;
    }

    private JsonNode parse(String text) {
        try { return json.readTree(text); }
        catch (Exception corrupt) { throw error("ETL_EVIDENCE_UNAVAILABLE", 503); }
    }

    private static String key(ObjectNodeRequest request) {
        return request.key;
    }

    private static String requestId(long actorId, String key) {
        if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) throw error("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        return EtlWatermarkStore.hash("evidence-request\u0000" + actorId + "\u0000" + key);
    }

    private static String text(String value, int max) {
        if (value == null || value.isEmpty() || value.length() > max) throw error("ETL_EVIDENCE_INVALID", 422);
        return value;
    }

    private static String hash(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw error("ETL_EVIDENCE_INVALID", 422);
        return value;
    }

    private static String phase(String value) {
        if (!"BASELINE".equals(value) && !"RECHECK".equals(value)) throw error("ETL_EVIDENCE_INVALID", 422);
        return value;
    }

    private static String adapter(String value) {
        if (!"COUNT_PK_DIGEST".equals(value)) throw error("ETL_EVIDENCE_INVALID", 422);
        return value;
    }

    private static String verdict(String value) {
        if (!"OBSERVED".equals(value) && !"INSUFFICIENT".equals(value) && !"UNAVAILABLE".equals(value)) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        return value;
    }

    private static <T> T safely(java.util.function.Supplier<T> work) {
        try { return work.get(); }
        catch (EtlFlowException safeFailure) { throw safeFailure; }
        catch (DataAccessException | org.springframework.transaction.TransactionException unavailable) {
            throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
        }
    }

    private static final class ObjectNodeRequest {
        final long actorId;
        final String key;
        final String hash;
        ObjectNodeRequest(long actorId, String key, String run, long generation, String snapshot,
                          String target, String phase) {
            this.actorId = actorId;
            this.key = key;
            if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) throw error("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
            this.hash = EtlWatermarkStore.hash(actorId + "\u0000" + run + "\u0000" + generation + "\u0000"
                    + snapshot + "\u0000" + target + "\u0000" + phase);
        }
    }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
}
