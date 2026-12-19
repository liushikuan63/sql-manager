package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.service.etl.EtlFlowException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Durable idempotency and outcome-unknown fence for patched reject replay. */
@Service
public class EtlReplayReceiptStore {
    private static final String TABLE = "t_etl_replay_receipt";
    private static final String OPERATION_PREFIX = "REJECT_REPLAY:";
    private static final Set<String> VALID_STATES = new HashSet<>(Arrays.asList("SUCCEEDED", "PATCHED_ONLY", "FAILED_KNOWN", "UNKNOWN", "APPLYING"));
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public EtlReplayReceiptStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = mapper.copy();
    }

    public Claim claim(long actorId, String parentRunId, String key, String requestHash, String ownerToken) {
        if (actorId < 1 || !safeToken(parentRunId) || !safeToken(key) || !hash(requestHash)
                || ownerToken == null || ownerToken.trim().isEmpty()) throw error("ETL_INVALID_ARGUMENT", 400);
        Identity id = identity(actorId, parentRunId, key);
        try {
            return transaction(() -> {
                lockParentRun(parentRunId);
                Stored found = stored(id.id, true);
                if (found != null) return duplicate(found, requestHash);
                Stored completed = successfulRequest(actorId, parentRunId, requestHash);
                if (completed != null) return duplicate(completed, requestHash);
                java.util.List<String> unresolved = jdbc.query("SELECT state FROM " + TABLE
                        + " WHERE parent_run_id=? AND state NOT IN ('SUCCEEDED','PATCHED_ONLY','FAILED_KNOWN')",
                        (row, index) -> row.getString(1), parentRunId);
                for (String state : unresolved) {
                    if (!"APPLYING".equals(state)) throw error("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
                }
                if (!unresolved.isEmpty()) throw error("ETL_REPLAY_IN_PROGRESS", 409);
                String replayId = "replay-" + UUID.randomUUID();
                Map<String, Object> envelope = envelope("APPLYING", replayId, ownerToken, null);
                jdbc.update("INSERT INTO " + TABLE + " (id,parent_run_id,actor_id,idempotency_key_hash,request_hash,replay_id,state,response_json,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        id.id, parentRunId, actorId, id.keyHash, requestHash, replayId, "APPLYING", encode(envelope), Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));
                return new Claim(true, "APPLYING", replayId, envelope);
            });
        } catch (DuplicateKeyException race) {
            return transaction(() -> {
                Stored winner = stored(id.id, false);
                if (winner == null) throw error("ETL_STORE_UNAVAILABLE", 503);
                return duplicate(winner, requestHash);
            });
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    public Claim finish(long actorId, String parentRunId, String key, String requestHash,
                        String ownerToken, String state, Map<String, Object> receipt) {
        if (!new java.util.HashSet<>(java.util.Arrays.asList("SUCCEEDED", "PATCHED_ONLY", "FAILED_KNOWN", "UNKNOWN")).contains(state)) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        if (!hash(requestHash) || ownerToken == null || ownerToken.trim().isEmpty()) throw error("ETL_INVALID_ARGUMENT", 400);
        Identity id = identity(actorId, parentRunId, key);
        try {
            return transaction(() -> {
                Stored current = stored(id.id, true);
                if (current == null || !requestHash.equals(current.requestHash)) throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
                Map<String, Object> previous = decode(current.responseJson);
                String oldState = String.valueOf(previous.get("state"));
                String replayId = String.valueOf(previous.get("replayId"));

                if ("SUCCEEDED".equals(oldState) || "PATCHED_ONLY".equals(oldState) || "FAILED_KNOWN".equals(oldState)) {
                    return new Claim(false, oldState, replayId, toResponse(previous, true));
                }
                if ("UNKNOWN".equals(oldState)) return new Claim(false, "UNKNOWN", replayId, toResponse(previous, true));
                if (!"APPLYING".equals(oldState) || !ownerToken.equals(previous.get("ownerToken"))) throw error("ETL_STATE_CONFLICT", 409);
                Map<String, Object> next = envelope(state, replayId, ownerToken, receipt);
                if (jdbc.update("UPDATE " + TABLE + " SET state=?,response_json=?,updated_at=? WHERE id=? AND request_hash=?",
                        state, encode(next), Timestamp.from(Instant.now()), id.id, requestHash) != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
                return new Claim(false, state, replayId, toResponse(next, false));
            });
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    public java.util.List<Map<String, Object>> listReceipts(String parentRunId) {
        if (!safeToken(parentRunId)) throw error("ETL_INVALID_ARGUMENT", 400);
        try {
            return jdbc.query("SELECT id,parent_run_id,actor_id,replay_id,state,response_json,created_at,updated_at FROM " + TABLE
                            + " WHERE parent_run_id=? ORDER BY created_at DESC",
                    (row, index) -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", row.getString(1));
                        item.put("parentRunId", row.getString(2));
                        item.put("actorId", row.getLong(3));
                        item.put("replayId", row.getString(4));
                        item.put("state", row.getString(5));
                        Timestamp created = row.getTimestamp(7);
                        Timestamp updated = row.getTimestamp(8);
                        item.put("createdAt", created == null ? null : created.toInstant().toString());
                        item.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                        try {
                            Map<String, Object> envelope = decode(row.getString(6));
                            if (envelope.get("manualResolution") instanceof Map) {
                                item.put("manualResolution", envelope.get("manualResolution"));
                            }
                        } catch (RuntimeException ignored) {
                            item.put("corruptedEnvelope", true);
                        }
                        return item;
                    }, parentRunId);
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    public Map<String, Object> resolveReceipt(String parentRunId, String replayId, String targetState,
                                              String reason, long resolverActorId) {
        if (!safeToken(parentRunId) || !safeToken(replayId) || resolverActorId < 1L) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        if (!"FAILED_KNOWN".equals(targetState) && !"SUCCEEDED".equals(targetState)) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty() || trimmedReason.length() > 500) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        try {
            return transaction(() -> {
                lockParentRun(parentRunId);
                java.util.List<Stored> rows = jdbc.query(
                        "SELECT id,request_hash,response_json,state,replay_id FROM " + TABLE
                                + " WHERE parent_run_id=? AND replay_id=? FOR UPDATE",
                        EtlReplayReceiptStore::mapStored, parentRunId, replayId);
                if (rows.isEmpty()) throw error("ETL_REPLAY_RECEIPT_NOT_FOUND", 404);
                Stored current = rows.get(0);
                if (!"UNKNOWN".equals(current.state)) {
                    throw error("ETL_STATE_CONFLICT", 409);
                }
                Map<String, Object> envelope;
                try {
                    envelope = decode(current.responseJson);
                } catch (RuntimeException corrupted) {
                    envelope = new LinkedHashMap<>();
                }
                Instant now = Instant.now();
                Map<String, Object> resolution = new LinkedHashMap<>();
                resolution.put("previousState", current.state);
                resolution.put("targetState", targetState);
                resolution.put("reason", trimmedReason);
                resolution.put("resolvedBy", resolverActorId);
                resolution.put("resolvedAt", now.toString());
                envelope.put("state", targetState);
                envelope.put("replayId", current.replayId);
                envelope.put("manualResolution", resolution);
                Object existingReceipt = envelope.get("receipt");
                Map<String, Object> receiptPayload = existingReceipt instanceof Map
                        ? new LinkedHashMap<>((Map<String, Object>) existingReceipt)
                        : new LinkedHashMap<>();
                receiptPayload.put("parentRunId", parentRunId);
                receiptPayload.put("replayReceiptId", current.replayId);
                receiptPayload.put("replayRunId", current.replayId);
                receiptPayload.put("status", targetState);
                receiptPayload.put("manualResolution", resolution);
                envelope.put("receipt", receiptPayload);
                int updated = jdbc.update("UPDATE " + TABLE + " SET state=?,response_json=?,updated_at=? WHERE id=?",
                        targetState, encode(envelope), Timestamp.from(now), current.id);
                if (updated != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", current.id);
                out.put("parentRunId", parentRunId);
                out.put("replayId", current.replayId);
                out.put("previousState", current.state);
                out.put("state", targetState);
                out.put("manualResolution", resolution);
                return out;
            });
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    private Claim duplicate(Stored found, String requestHash) {
        if (!requestHash.equals(found.requestHash)) throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
        Map<String, Object> data = decode(found.responseJson);
        Object rawState = data.get("state");
        Object rawReplayId = data.get("replayId");
        String state = rawState instanceof String ? (String) rawState : "";
        String replayId = rawReplayId instanceof String ? (String) rawReplayId : "";
        if (!VALID_STATES.contains(state) || !state.equals(found.state)
                || replayId.trim().isEmpty() || !replayId.equals(found.replayId)) {
            data.put("state", "UNKNOWN");
            data.put("replayId", found.replayId);
            state = "UNKNOWN";
            replayId = found.replayId;
            int changed = jdbc.update("UPDATE " + TABLE + " SET state=?,response_json=?,updated_at=? WHERE id=? AND request_hash=? AND state=?",
                    state, encode(data), Timestamp.from(Instant.now()), found.id, requestHash, found.state);
            if (changed != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
        }
        return new Claim(false, state, replayId, toResponse(data, true));
    }

    private Map<String, Object> toResponse(Map<String, Object> envelope, boolean replay) {
        Object saved = envelope.get("receipt");
        Map<String, Object> response = saved instanceof Map ? new LinkedHashMap<>((Map<String, Object>) saved) : new LinkedHashMap<>();
        String replayId = String.valueOf(envelope.get("replayId"));
        response.put("status", String.valueOf(envelope.get("state")));
        response.put("replayRunId", replayId);
        response.putIfAbsent("replayReceiptId", replayId);
        if (envelope.get("manualResolution") instanceof Map) {
            response.put("manualResolution", envelope.get("manualResolution"));
        }
        response.put("idempotentReplay", replay);
        return response;
    }

    private Stored stored(String id, boolean lock) {
        return jdbc.query("SELECT id,request_hash,response_json,state,replay_id FROM " + TABLE + " WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                EtlReplayReceiptStore::mapStored, id).stream().findFirst().orElse(null);
    }

    private Stored successfulRequest(long actorId, String parentRunId, String requestHash) {
        return jdbc.query("SELECT id,request_hash,response_json,state,replay_id FROM " + TABLE
                        + " WHERE actor_id=? AND parent_run_id=? AND request_hash=? AND state IN ('SUCCEEDED','PATCHED_ONLY')"
                        + " ORDER BY created_at DESC LIMIT 1",
                EtlReplayReceiptStore::mapStored, actorId, parentRunId, requestHash).stream().findFirst().orElse(null);
    }

    private static Stored mapStored(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Stored(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5));
    }

    private void lockParentRun(String parentRunId) {
        try {
            java.util.List<String> rows = jdbc.query("SELECT id FROM t_etl_run WHERE id=? FOR UPDATE",
                    (row, index) -> row.getString(1), parentRunId);
            if (rows.size() != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
        } catch (EtlFlowException unavailable) {
            throw unavailable;
        } catch (RuntimeException unavailable) {
            throw error("ETL_STORE_UNAVAILABLE", 503);
        }
    }

    private Identity identity(long actorId, String parent, String key) {
        if (!safeToken(parent) || !safeToken(key)) throw error("ETL_INVALID_ARGUMENT", 400);
        String operation = OPERATION_PREFIX + parent;
        String keyHash = sha256(key);
        return new Identity(sha256(actorId + "\n" + operation + "\n" + keyHash), operation, keyHash);
    }

    private static Map<String, Object> envelope(String state, String replayId, String owner, Map<String, Object> receipt) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("state", state); value.put("replayId", replayId); value.put("ownerToken", owner);
        value.put("receipt", receipt == null ? null : new LinkedHashMap<>(receipt));
        return value;
    }

    private String encode(Map<String, Object> value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException invalid) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    private Map<String, Object> decode(String value) {
        try {
            JsonNode tree = json.readTree(value);
            if (tree == null || !tree.isObject()) throw error("ETL_STORE_UNAVAILABLE", 503);
            return json.convertValue(tree, Map.class);
        } catch (JsonProcessingException invalid) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    private static boolean safeToken(String value) { return value != null && value.matches("[A-Za-z0-9._-]{1,128}"); }
    private static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
    private <T> T transaction(Supplier<T> work) { return transactions.execute(status -> work.get()); }
    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }

    private static final class Identity { final String id, operation, keyHash; Identity(String id, String operation, String keyHash) { this.id=id; this.operation=operation; this.keyHash=keyHash; } }
    private static final class Stored { final String id, requestHash, responseJson, state, replayId; Stored(String id, String requestHash, String responseJson, String state, String replayId) { this.id=id; this.requestHash=requestHash; this.responseJson=responseJson; this.state=state; this.replayId=replayId; } }
    public static final class Claim {
        private final boolean newlyClaimed;
        private final String state, replayId;
        private final Map<String, Object> receipt;
        Claim(boolean claimed, String state, String replayId, Map<String, Object> receipt) {
            this.newlyClaimed = claimed;
            this.state = state;
            this.replayId = replayId;
            this.receipt = receipt == null ? new LinkedHashMap<>() : new LinkedHashMap<>(receipt);
        }
        public boolean newlyClaimed() { return newlyClaimed; }
        public String state() { return state; }
        public String replayId() { return replayId; }
        public Map<String, Object> receipt() { return new LinkedHashMap<>(receipt); }
    }
}
