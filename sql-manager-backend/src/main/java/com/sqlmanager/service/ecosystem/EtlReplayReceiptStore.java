package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.etl.EtlFlowException;
import java.util.Collections;
import java.util.List;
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
    private final ObjectReader listReader;
    private static final int MAX_REPLAY_ROWS = 100_000;

    public EtlReplayReceiptStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = mapper.copy();
        this.listReader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public Claim claim(long actorId, String parentRunId, String key, String requestHash, String ownerToken) {
        return claim(actorId, parentRunId, key, requestHash, ownerToken, null, Collections.emptyList());
    }

    Claim claim(long actorId, String parentRunId, String key, String requestHash, String ownerToken,
                String artifactId, List<Integer> selectedLines) {
        return claim(actorId, parentRunId, key, requestHash, ownerToken, artifactId, selectedLines, null, null);
    }

    Claim claimTarget(long actorId, String parentRunId, String key, String requestHash, String ownerToken,
                      String artifactId, List<Integer> selectedLines, String target, EtlAdmissionGuard admission) {
        if (!hash(target) || admission == null) throw error("ETL_RUN_ADMISSION_FAILED", 503);
        try {
            // The guard covers the management commit, never the external JDBC write. A legacy
            // writer can enter only after this transaction becomes visible to hasTargetLocks().
            return admission.admitRun(() -> claim(actorId, parentRunId, key, requestHash, ownerToken,
                    artifactId, selectedLines, target, admission));
        } catch (IllegalStateException closed) { throw error("ETL_RUN_ADMISSION_FAILED", 503); }
    }

    private Claim claim(long actorId, String parentRunId, String key, String requestHash, String ownerToken,
                        String artifactId, List<Integer> selectedLines, String target, EtlAdmissionGuard admission) {
        if (actorId < 1 || !safeToken(parentRunId) || !safeToken(key) || !hash(requestHash)
                || ownerToken == null || ownerToken.trim().isEmpty()) throw error("ETL_INVALID_ARGUMENT", 400);
        Identity id = identity(actorId, parentRunId, key);
        try {
            return transaction(() -> {
                lockParentRun(parentRunId);
                // A writer holds the receipt lock across the external transaction. An APPLYING
                // observation is sufficient to reject retries without waiting for that lock.
                Stored found = stored(id.id, false);
                if (found != null) return duplicate(found, requestHash);
                Stored completed = successfulRequest(actorId, parentRunId, requestHash);
                if (completed != null) return duplicate(completed, requestHash);
                java.util.List<String> unresolved = jdbc.query("SELECT state FROM " + TABLE
                        + " WHERE parent_run_id=? AND state NOT IN ('SUCCEEDED','PATCHED_ONLY','FAILED_KNOWN')",
                        (row, index) -> row.getString(1), parentRunId);
                for (String state : unresolved) {
                    if ("UNKNOWN".equals(state)) throw EtlFlowException.replayBlockedByAnotherClaim(true);
                    if (!"APPLYING".equals(state)) throw error("ETL_REPLAY_OUTCOME_UNKNOWN", 503);
                }
                if (!unresolved.isEmpty()) throw EtlFlowException.replayBlockedByAnotherClaim(false);
                if (artifactId != null) {
                    // Physical lines, not patch values or keys, are the once-only unit. The parent
                    // lock serializes this check with other claimants and manual reconciliation.
                    Set<Integer> lines = new HashSet<>(selectedLines);
                    jdbc.query("SELECT response_json FROM " + TABLE + " WHERE parent_run_id=? AND state='SUCCEEDED'",
                            (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                                Map<String, Object> prior = decode(row.getString(1));
                                JsonNode priorLines = json.valueToTree(prior.get("selectedLines"));
                                if (!artifactId.equals(prior.get("artifactId")) || !priorLines.isArray() || priorLines.size() == 0) {
                                    throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
                                }
                                // Jackson may decode JSON integers as Integer, Long or BigInteger.
                                for (JsonNode line : priorLines) {
                                    if (!line.isIntegralNumber() || !line.canConvertToInt() || line.intValue() < 1
                                            || lines.contains(line.intValue())) throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
                                }
                            }, parentRunId);
                }
                String replayId = "replay-" + UUID.randomUUID();
                if (target != null) {
                    try { admission.checkNewRun(); }
                    catch (EtlFlowException denied) {
                        if ("ETL_LEGACY_TARGET_UNRESOLVED".equals(denied.getCode())) {
                            throw EtlFlowException.replayBlockedByReservation(true);
                        }
                        throw denied;
                    }
                    try { reserve(target, replayId); }
                    catch (DuplicateKeyException busy) { throw EtlFlowException.replayBlockedByReservation(false); }
                }
                Map<String, Object> envelope = envelope("APPLYING", replayId, ownerToken, null);
                if (artifactId != null) {
                    envelope.put("artifactId", artifactId);
                    envelope.put("selectedLines", selectedLines);
                }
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
        return finish(actorId, parentRunId, key, requestHash, ownerToken, state, receipt, null);
    }

    Claim finish(long actorId, String parentRunId, String key, String requestHash, String ownerToken,
                 String state, Map<String, Object> receipt, String target) {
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
                if (!current.state.equals(oldState) || !current.replayId.equals(replayId)) throw error("ETL_STATE_CONFLICT", 409);

                if ("SUCCEEDED".equals(oldState) || "PATCHED_ONLY".equals(oldState) || "FAILED_KNOWN".equals(oldState)) {
                    return new Claim(false, oldState, replayId, toResponse(previous, true));
                }
                if ("UNKNOWN".equals(oldState)) return new Claim(false, "UNKNOWN", replayId, toResponse(previous, true));
                if (!"APPLYING".equals(oldState) || !ownerToken.equals(previous.get("ownerToken"))) throw error("ETL_STATE_CONFLICT", 409);
                Map<String, Object> next = envelope(state, replayId, null, receipt);
                copyEvidence(previous, next);
                if (jdbc.update("UPDATE " + TABLE + " SET state=?,response_json=?,updated_at=? WHERE id=? AND request_hash=? AND state='APPLYING'",
                        state, encode(next), Timestamp.from(Instant.now()), id.id, requestHash) != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
                if (target != null && !"UNKNOWN".equals(state)) release(target, current.replayId);
                return new Claim(false, state, replayId, toResponse(next, false));
            });
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    public java.util.List<Map<String, Object>> listReceipts(String parentRunId) {
        if (!safeToken(parentRunId)) throw error("ETL_INVALID_ARGUMENT", 400);
        try {
            return jdbc.query("SELECT id,parent_run_id,actor_id,replay_id,state,response_json,created_at,updated_at,idempotency_key_hash FROM " + TABLE
                            + " WHERE parent_run_id=? ORDER BY created_at DESC",
                    (row, index) -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", row.getString(1));
                        item.put("parentRunId", row.getString(2));
                        item.put("actorId", row.getLong(3));
                        item.put("idempotencyKeyHash", row.getString(9));
                        item.put("replayId", row.getString(4));
                        item.put("state", row.getString(5));
                        Timestamp created = row.getTimestamp(7);
                        Timestamp updated = row.getTimestamp(8);
                        item.put("createdAt", created == null ? null : created.toInstant().toString());
                        item.put("updatedAt", updated == null ? null : updated.toInstant().toString());
                        try {
                            projectSummary(listReader.readTree(row.getString(6)), item);
                        } catch (java.io.IOException | RuntimeException ignored) {
                            item.put("corruptedEnvelope", true);
                        }
                        return item;
                    }, parentRunId);
        } catch (EtlFlowException safe) { throw safe; }
        catch (RuntimeException unavailable) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }

    // The stored POST result can contain patched rows, paths and other private data on
    // older installations. Project only known scalar evidence; never return the receipt.
    private static void projectSummary(JsonNode envelope, Map<String, Object> item) {
        String state = (String) item.get("state");
        String id = (String) item.get("replayId");
        if (envelope == null || !envelope.isObject() || !state.equals(envelope.path("state").textValue())
                || !id.equals(envelope.path("replayId").textValue()) || envelope.has("corruptedEnvelope")
                || envelope.path("receipt").has("corruptedEnvelope")) {
            item.put("corruptedEnvelope", true);
            return;
        }
        if (envelope.has("artifactId")) {
            String artifact = envelope.path("artifactId").textValue();
            if (!safeToken(artifact)) { item.put("corruptedEnvelope", true); return; }
            item.put("artifactId", artifact);
        }
        JsonNode lines = envelope.path("selectedLines");
        if (!lines.isMissingNode()) {
            if (!lines.isArray() || lines.size() == 0 || lines.size() > 200) {
                item.put("corruptedEnvelope", true); return;
            }
            Set<Integer> selected = new java.util.LinkedHashSet<>();
            for (JsonNode line : lines) {
                Integer number = count(line);
                if (number == null || number == 0 || !selected.add(number)) {
                    item.put("corruptedEnvelope", true); return;
                }
            }
            item.put("selectedLines", new java.util.ArrayList<>(selected));
        }
        projectAudit(envelope, item, "interruption", "previousState", "reason", "recoveredAt", "corruptedEnvelope");
        projectAudit(envelope, item, "manualResolution", "previousState", "targetState", "reason", "resolvedBy", "resolvedAt");
        projectCounts(envelope, item, state, id, lines);
    }

    private static void projectCounts(JsonNode envelope, Map<String, Object> item, String state, String id, JsonNode lines) {
        JsonNode result = envelope.path("receipt");
        // A manual resolution changes status, not the evidence of the original write.
        if (!("SUCCEEDED".equals(state) || "FAILED_KNOWN".equals(state) || "PATCHED_ONLY".equals(state))
                || !result.isObject() || envelope.has("manualResolution") || envelope.has("interruption")
                || result.has("manualResolution") || result.has("interruption") || envelope.hasNonNull("ownerToken")) return;
        if ((result.has("status") && !state.equals(result.path("status").textValue()))
                || (result.has("parentRunId") && !item.get("parentRunId").equals(result.path("parentRunId").textValue()))
                || (result.has("replayReceiptId") && !id.equals(result.path("replayReceiptId").textValue()))
                || (result.has("replayRunId") && !id.equals(result.path("replayRunId").textValue()))
                || (result.has("selectedLines") && !lines.equals(result.path("selectedLines")))
                || (result.has("artifactId") && !envelope.path("artifactId").equals(result.path("artifactId")))) return;
        JsonNode actor = result.path("actorId");
        if (!actor.isMissingNode() && !(actor.isIntegralNumber() && actor.canConvertToLong()
                && item.get("actorId").equals(actor.longValue()))) return;
        Integer replayed = count(result.path("replayed"));
        if (result.has("replayed") && (replayed == null || lines.isArray() && replayed != lines.size())) return;
        Integer expected = lines.isArray() ? Integer.valueOf(lines.size()) : replayed;
        Integer written = count(result.path("writtenToTarget"));
        Integer failed = count(result.path("failed"));
        // Missing or invalid counters are absent, not zero. A successful replay is atomic.
        boolean success = "SUCCEEDED".equals(state);
        if (written != null && (success ? expected == null || written.equals(expected) : written == 0)) {
            item.put("writtenToTarget", written);
        }
        if (failed != null && (expected == null || failed <= expected) && (!success || failed == 0)) {
            item.put("failed", failed);
        }
    }

    private static Integer count(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0
                && value.intValue() <= MAX_REPLAY_ROWS ? value.intValue() : null;
    }

    private static void projectAudit(JsonNode envelope, Map<String, Object> item, String key, String... fields) {
        JsonNode source = envelope.path(key);
        if (!source.isObject()) return;
        Map<String, Object> audit = new LinkedHashMap<>();
        for (String field : fields) {
            JsonNode value = source.path(field);
            if ("resolvedBy".equals(field)) {
                if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0) audit.put(field, value.longValue());
            } else if ("corruptedEnvelope".equals(field)) {
                if (value.isBoolean()) audit.put(field, value.booleanValue());
            } else if (value.isTextual() && value.textValue().length() <= 500) audit.put(field, value.textValue());
        }
        item.put(key, audit);
    }

    public Map<String, Object> resolveReceipt(String parentRunId, String replayId, String targetState,
                                              String reason, long resolverActorId) {
        return resolveReceipt(parentRunId, replayId, targetState, reason, resolverActorId, null);
    }

    Map<String, Object> resolveReceipt(String parentRunId, String replayId, String targetState,
                                       String reason, long resolverActorId, String target) {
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
                                + " WHERE parent_run_id=? AND replay_id=?",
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
                int updated = jdbc.update("UPDATE " + TABLE + " SET state=?,response_json=?,updated_at=? WHERE id=? AND state='UNKNOWN'",
                        targetState, encode(envelope), Timestamp.from(now), current.id);
                if (updated != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
                if (target != null) release(target, current.replayId);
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
            if ("APPLYING".equals(found.state)) throw error("ETL_REPLAY_IN_PROGRESS", 409);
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
        response.remove("patchedArtifactPath");
        response.remove("samplePatched");
        copyEvidence(envelope, response);
        response.put("status", String.valueOf(envelope.get("state")));
        response.put("replayRunId", replayId);
        response.putIfAbsent("replayReceiptId", replayId);
        if (envelope.get("manualResolution") instanceof Map) {
            response.put("manualResolution", envelope.get("manualResolution"));
        }
        response.put("idempotentReplay", replay);
        return response;
    }

    private static void copyEvidence(Map<String, Object> from, Map<String, Object> to) {
        for (String key : Arrays.asList("artifactId", "selectedLines", "interruption")) {
            if (from.containsKey(key)) to.put(key, from.get(key));
        }
    }

    // Hold a management row lock across the external write, not across finish (REQUIRES_NEW).
    // No timestamp/lease expiry can displace a live writer. Recovery takes the same lock.
    <T> T withWriter(long actorId, String parent, String key, String requestHash, String token, Supplier<T> write) {
        return withWriter(actorId, parent, key, requestHash, token, null, write);
    }

    <T> T withWriter(long actorId, String parent, String key, String requestHash, String token,
                     String target, Supplier<T> write) {
        return transaction(() -> {
            Stored row = stored(identity(actorId, parent, key).id, true);
            if (row == null || !"APPLYING".equals(row.state) || !requestHash.equals(row.requestHash)) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            Map<String, Object> claim = decode(row.responseJson);
            if (!token.equals(claim.get("ownerToken")) || !row.replayId.equals(claim.get("replayId"))
                    || !row.state.equals(claim.get("state"))) throw error("ETL_STATE_CONFLICT", 409);
            if (target != null && !owns(target, row.replayId)) throw error("ETL_STATE_CONFLICT", 409);
            return write.get();
        });
    }

    // Worker run ids are UUIDs. This disjoint 36-character namespace is derived from the
    // durable replay id, never the parent run id that worker recovery may release or advance.
    private static String lockOwner(String replayId) {
        if (replayId == null || !replayId.matches("replay-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        return "rpl-" + replayId.substring(7).replace("-", "");
    }

    private void reserve(String target, String replayId) {
        if (!hash(target) || jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time)"
                + " VALUES(?,?,?,1,?)", target, target, lockOwner(replayId), Timestamp.from(Instant.now())) != 1) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
    }

    private boolean owns(String target, String replayId) {
        return !jdbc.queryForList("SELECT run_id FROM t_etl_target_lock WHERE id=? AND target_key=? AND run_id=?"
                + " AND execution_generation=1 FOR UPDATE", String.class, target, target, lockOwner(replayId)).isEmpty();
    }

    private void release(String target, String replayId) {
        if (jdbc.update("DELETE FROM t_etl_target_lock WHERE id=? AND target_key=? AND run_id=? AND execution_generation=1",
                target, target, lockOwner(replayId)) != 1) throw error("ETL_STATE_CONFLICT", 409);
    }

    void recoverInterrupted(RuntimeExecutionGate gate, java.util.function.Function<String, String> jdbcTarget) {
        assertStartupOwner(gate);
        Integer version = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class);
        if (version == null) throw error("ETL_STORE_UNAVAILABLE", 503);
        if (version < 13) return;
        jdbc.query("SELECT id,parent_run_id FROM " + TABLE + " WHERE state IN ('APPLYING','UNKNOWN')",
                (row, index) -> new String[]{row.getString(1), row.getString(2)}).forEach(candidate -> {
            String target = jdbcTarget.apply(candidate[1]);
            if (target == null) return; // Historical file output receipts are read-only.
            transaction(() -> {
                Stored previous = stored(candidate[0], true);
                if (previous == null || !("APPLYING".equals(previous.state) || "UNKNOWN".equals(previous.state))) return null;
                assertStartupOwner(gate);
                // Older receipts predate target reservations. Rebuild from the frozen snapshot,
                // never steal a worker or another replay's reservation, even during startup.
                if (!owns(target, previous.replayId)) {
                    try { reserve(target, previous.replayId); }
                    catch (DuplicateKeyException busy) { throw error("ETL_TARGET_BUSY", 409); }
                }
                assertStartupOwner(gate);
                if ("UNKNOWN".equals(previous.state)) return null;
                Map<String, Object> next = envelope("UNKNOWN", previous.replayId, null, null);
                Map<String, Object> audit = new LinkedHashMap<>();
                try { copyEvidence(decode(previous.responseJson), next); }
                catch (EtlFlowException corrupt) { audit.put("corruptedEnvelope", true); }
                Instant now = Instant.now();
                audit.put("previousState", "APPLYING");
                audit.put("reason", "EXCLUSIVE_STARTUP_RECOVERY");
                audit.put("recoveredAt", now.toString());
                next.put("interruption", audit);
                assertStartupOwner(gate);
                if (jdbc.update("UPDATE " + TABLE + " SET state='UNKNOWN',response_json=?,updated_at=?"
                                + " WHERE id=? AND state='APPLYING' AND replay_id=? AND request_hash=?",
                        encode(next), Timestamp.from(now), previous.id, previous.replayId, previous.requestHash) != 1) {
                    throw error("ETL_STATE_CONFLICT", 409);
                }
                assertStartupOwner(gate);
                return null;
            });
        });
    }

    private static void assertStartupOwner(RuntimeExecutionGate gate) {
        gate.assertOwnershipHeld();
        if (gate.isReady()) throw error("ETL_STATE_CONFLICT", 409);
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
