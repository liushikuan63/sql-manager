package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Durable schedule control plane. A schedule freezes flow version and resolved parameters; a slot
 * row is the single trigger identity. This store never changes t_etl_run state and never opens a
 * worker: EtlScheduleService calls the existing EtlRunService admission path.
 */
@Service
public class EtlScheduleStore {
    private static final Set<String> MISFIRE_POLICIES = new HashSet<>(Arrays.asList("SKIP", "RUN_ONCE", "CATCH_UP"));
    private static final Set<String> OVERLAP_POLICIES = new HashSet<>(Arrays.asList("SKIP", "ALLOW"));
    private static final Set<String> ACTIVE_RUN_STATES = new HashSet<>(Arrays.asList(
            "QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED"));
    /** Expected-state CAS target set: EXP-12B adds the two dependency states to the original five. */
    private static final Set<String> MARKABLE_STATUSES = new HashSet<>(Arrays.asList(
            "SKIPPED_DST_GAP", "SKIPPED_MISFIRE", "SKIPPED_OVERLAP", "CANCELLED", "FAILED",
            "WAITING_DEPENDENCY", "BLOCKED"));
    static final String UNRESOLVED = "ETL_DEPENDENCY_UNRESOLVED";
    static final String PAUSED = "ETL_DEPENDENCY_PAUSED";
    private static final int RELEASE_LIMIT = 20;
    private static final String OPEN = "status IN ('PENDING','WAITING_DEPENDENCY','BLOCKED') AND run_id IS NULL";
    private static final String AUTOMATIC = " AND (last_error IS NULL OR last_error NOT IN ('"
            + UNRESOLVED + "','" + PAUSED + "'))";
    private static final String HAS_SCHEDULE = " AND EXISTS (SELECT 1 FROM t_etl_schedule p WHERE p.id=s.schedule_id)";
    private static final String REVIEWABLE = OPEN + AUTOMATIC + HAS_SCHEDULE
            + " AND (status<>'PENDING' OR ((next_attempt_at IS NULL OR next_attempt_at<=?)"
            + " AND EXISTS (SELECT 1 FROM t_etl_schedule_dependency d WHERE d.downstream_schedule_id=s.schedule_id)))";
    private static final int MAX_UPSTREAM = 32;
    private static final int MAX_RERUN_HOPS = 8;
    // '$' cannot start an EtlParameterContract name. Only schedules with custom admission
    // controls need this envelope. Published snapshots and run parameters stay unwrapped.
    private static final String STORED_RETRY_POLICY = "$retryPolicy";
    private static final String SCHEDULE_COLUMNS = "id,name,flow_id,version_id,version_no,parameters_json,parameters_hash,"
            + "cron_expr,timezone,enabled,misfire_policy,misfire_grace_seconds,max_catchup_slots,overlap_policy,"
            + "last_planned_at_utc,create_by,create_time,update_time";
    private static final String SLOT_COLUMNS = "id,schedule_id,slot_key,planned_at_utc,local_planned_at,status,run_id,"
            + "attempts,next_attempt_at,last_error,create_time,update_time";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;
    private volatile int retryResolutionNanos;

    @Autowired
    public EtlScheduleStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper objectMapper) {
        this(jdbc, transactionManager, objectMapper, Clock.systemUTC());
    }

    /** Test seam: every scheduling instant is read from the injected Clock. */
    public EtlScheduleStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper objectMapper,
                            Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = Objects.requireNonNull(objectMapper, "objectMapper").copy()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ------------------------------------------------------------------ schedule API

    public Map<String, Object> create(long actorId, String name, String flowId, String versionId, String cronExpr,
                                      String timezone, JsonNode overrides, String misfirePolicy,
                                      long misfireGraceSeconds, int maxCatchupSlots, String overlapPolicy,
                                      boolean enabled) {
        return create(actorId, name, flowId, versionId, cronExpr, timezone, overrides, misfirePolicy,
                misfireGraceSeconds, maxCatchupSlots, overlapPolicy, enabled, null);
    }

    public Map<String, Object> create(long actorId, String name, String flowId, String versionId, String cronExpr,
                                      String timezone, JsonNode overrides, String misfirePolicy,
                                      long misfireGraceSeconds, int maxCatchupSlots, String overlapPolicy,
                                      boolean enabled, JsonNode retryPolicy) {
        actor(actorId);
        final String normalizedName = text(name, 120, true);
        final String flow = identifier(flowId);
        final String version = identifier(versionId);
        final String cron = text(cronExpr, 128, true);
        if (!CronExpression.isValidExpression(cron)) { throw error("ETL_SCHEDULE_INVALID", 422); }
        final String zone = zone(timezone);
        final String misfire = oneOf(misfirePolicy, MISFIRE_POLICIES, "SKIP");
        final String overlap = oneOf(overlapPolicy, OVERLAP_POLICIES, "SKIP");
        if (misfireGraceSeconds < 0L || misfireGraceSeconds > 86400L) { throw error("ETL_SCHEDULE_MISFIRE_INVALID", 422); }
        if (maxCatchupSlots < 1 || maxCatchupSlots > 100) { throw error("ETL_SCHEDULE_MISFIRE_INVALID", 422); }

        VersionRow versionRow = versionRow(flow, version);
        // The old form nested an object under parameters. Scalars (including JSON strings)
        // are legitimate flow values and must always be resolved against the published schema.
        if (overrides != null && overrides.path("retryPolicy").isObject()) {
            if (retryPolicy != null) { throw error("ETL_SCHEDULE_INVALID", 422); }
            ObjectNode businessValues = overrides.deepCopy();
            retryPolicy = businessValues.remove("retryPolicy");
            overrides = businessValues;
        }
        ObjectNode resolved;
        try {
            if (retryPolicy != null) { EtlRetryPolicy.fromSchedule(retryPolicy); }
            resolved = EtlParameterContract.resolve(versionRow.definition, overrides);
        } catch (EtlFlowException | EtlGraphContract.ContractException | IllegalArgumentException invalid) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        JsonNode stored = resolved;
        if (retryPolicy != null) {
            ObjectNode envelope = json.createObjectNode();
            envelope.set(STORED_RETRY_POLICY, retryPolicy);
            if (resolved != null) { envelope.set("parameters", resolved); }
            stored = envelope;
        }
        final String parametersJson = stored == null ? null : stored.toString();
        final String parametersHash = resolved == null ? null : EtlParameterContract.hash(resolved);
        final String id = uuid();
        final Timestamp now = now();
        try {
            transaction(() -> jdbc.update("INSERT INTO t_etl_schedule (id,name,flow_id,version_id,version_no,"
                            + "parameters_json,parameters_hash,cron_expr,timezone,enabled,misfire_policy,"
                            + "misfire_grace_seconds,max_catchup_slots,overlap_policy,last_planned_at_utc,"
                            + "create_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    id, normalizedName, flow, version, versionRow.versionNo, parametersJson, parametersHash,
                    cron, zone, enabled ? 1 : 0, misfire, misfireGraceSeconds, maxCatchupSlots, overlap,
                    null, actorId, now, now));
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
        return get(id);
    }

    public Map<String, Object> list(int page, int pageSize, String query) {
        long offset = pageOffset(page, pageSize);
        final String term = text(query, 120, false).toLowerCase(Locale.ROOT);
        final String pattern = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        try {
            Long total = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule s JOIN t_etl_flow f ON f.id=s.flow_id"
                            + " WHERE (?='' OR LOWER(s.name) LIKE ? ESCAPE '!' OR LOWER(f.name) LIKE ? ESCAPE '!')",
                    Long.class, term, pattern, pattern);
            List<Map<String, Object>> records = jdbc.query("SELECT s." + SCHEDULE_COLUMNS.replace(",", ",s.") +
                            ",f.name AS flow_name FROM t_etl_schedule s JOIN t_etl_flow f ON f.id=s.flow_id"
                            + " WHERE (?='' OR LOWER(s.name) LIKE ? ESCAPE '!' OR LOWER(f.name) LIKE ? ESCAPE '!')"
                            + " ORDER BY s.create_time DESC,s.id DESC LIMIT ? OFFSET ?",
                    SCHEDULE_ROW_WITH_FLOW, term, pattern, pattern, pageSize, offset);
            return map("page", page, "pageSize", pageSize, "total", total == null ? 0L : total, "records", records);
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public Map<String, Object> get(String id) {
        return toMap(record(id));
    }

    public Map<String, Object> setEnabled(String id, boolean enabled) {
        final String scheduleId = identifier(id);
        try {
            transaction(() -> {
                List<String> rows = jdbc.query("SELECT id FROM t_etl_schedule WHERE id=? FOR UPDATE",
                        (row, index) -> row.getString(1), scheduleId);
                if (rows.isEmpty()) { throw error("ETL_SCHEDULE_NOT_FOUND", 404); }
                jdbc.update("UPDATE t_etl_schedule SET enabled=?,update_time=? WHERE id=?",
                        enabled ? 1 : 0, now(), scheduleId);
                return null;
            });
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
        return get(scheduleId);
    }

    // ------------------------------------------------------------ dependency topology

    /** Read-only topology view: upstream ids this schedule waits for and downstream ids waiting on it. */
    public Map<String, Object> dependencies(String scheduleId) {
        final String id = identifier(scheduleId);
        try {
            return transaction(() -> dependencyView(snapshot(lockSchedule(id))));
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Legacy clients may change topology, but can never cancel or admit old slots implicitly. */
    public Map<String, Object> replaceDependencies(long actorId, String scheduleId, List<String> upstreamScheduleIds) {
        return replaceDependencies(actorId, scheduleId, upstreamScheduleIds, "PAUSE", null);
    }

    /**
     * Lock the same schedule as the scanner before reading the old graph and the decision scope.
     * Removing ANY edge weakens a gate. Pause the affected occurrences, not future occurrences;
     * later decisions on an unchanged graph apply only to paused (including legacy orphan) slots.
     */
    public Map<String, Object> replaceDependencies(long actorId, String scheduleId, List<String> upstreamScheduleIds,
                                                    String action, String expectedVersion) {
        actor(actorId);
        final String id = identifier(scheduleId);
        final List<String> upstream = upstreamIds(upstreamScheduleIds);
        if (!Arrays.asList("PAUSE", "CANCEL", "RELEASE").contains(action)
                || (!"PAUSE".equals(action) && expectedVersion == null)) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        try {
            return transaction(() -> {
                ScheduleRecord schedule = lockSchedule(id);
                if (!schedule.enabled && "RELEASE".equals(action)) { throw error("ETL_SCHEDULE_DISABLED", 409); }
                for (String upstreamId : upstream) {
                    if (upstreamId.equals(id)) { throw error("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422); }
                    if (!scheduleExists(upstreamId)) { throw error("ETL_SCHEDULE_INVALID", 422); }
                }
                if (cycle(id, upstream)) { throw error("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422); }
                DependencySnapshot before = snapshot(schedule, upstream);
                if (expectedVersion != null && !before.version.equals(expectedVersion)) {
                    throw error("ETL_SCHEDULE_DEPENDENCY_STALE", 409);
                }
                boolean removing = !upstream.containsAll(before.upstream);
                Map<String, Object> decision = decide(before, removing, action);
                Timestamp stamp = now();
                for (String previous : before.upstream) {
                    if (!upstream.contains(previous)) {
                        jdbc.update("DELETE FROM t_etl_schedule_dependency WHERE downstream_schedule_id=?"
                                + " AND upstream_schedule_id=?", id, previous);
                    }
                }
                for (String upstreamId : upstream) {
                    if (before.upstream.contains(upstreamId)) { continue; }
                    jdbc.update("INSERT INTO t_etl_schedule_dependency (id,upstream_schedule_id,"
                                    + "downstream_schedule_id,window_offset_seconds,create_by,create_time,update_time)"
                                    + " VALUES(?,?,?,?,?,?,?)",
                            uuid(), upstreamId, id, 0L, actorId, stamp, stamp);
                }
                jdbc.update("UPDATE t_etl_schedule SET update_time=? WHERE id=?", stamp, id);
                Map<String, Object> result = dependencyView(snapshot(schedule));
                result.put("decision", decision);
                String detail = json.valueToTree(map("previous", before.upstream, "upstream", upstream,
                        "version", before.version, "decision", decision)).toString();
                if (jdbc.update("INSERT INTO t_operation_log(user_id,action,target,detail,create_time) VALUES(?,?,?,?,?)",
                        actorId, "ETL_SCHEDULE_DEPENDENCIES", id, detail, stamp) != 1) {
                    throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
                }
                return result;
            });
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    private ScheduleRecord lockSchedule(String id) {
        ScheduleRecord schedule = findLockedSchedule(id);
        if (schedule == null) { throw error("ETL_SCHEDULE_NOT_FOUND", 404); }
        return schedule;
    }

    private ScheduleRecord findLockedSchedule(String id) {
        List<ScheduleRecord> rows = jdbc.query("SELECT " + SCHEDULE_COLUMNS
                + " FROM t_etl_schedule WHERE id=? FOR UPDATE", SCHEDULE_ROW, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Only the first release batch needs to be materialised, even for very old queues. */
    private static final class DependencySnapshot {
        final ScheduleRecord schedule;
        final List<String> upstream = new ArrayList<>();
        final List<String> oldest = new ArrayList<>();
        final List<String> oldestPaused = new ArrayList<>();
        final List<String> newlyFrozen = new ArrayList<>();
        int ordinary;
        int paused;
        int frozen;
        String version;

        DependencySnapshot(ScheduleRecord schedule) { this.schedule = schedule; }
    }

    private DependencySnapshot snapshot(ScheduleRecord schedule) {
        return snapshot(schedule, null);
    }

    private DependencySnapshot snapshot(ScheduleRecord schedule, List<String> replacement) {
        DependencySnapshot view = new DependencySnapshot(schedule);
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
        digest.update((schedule.id + ":" + schedule.enabled).getBytes(StandardCharsets.UTF_8));
        List<DependencyRecord> edges = jdbc.query("SELECT id,upstream_schedule_id,window_offset_seconds"
                        + " FROM t_etl_schedule_dependency WHERE downstream_schedule_id=? ORDER BY upstream_schedule_id",
                (rs, i) -> {
                    view.upstream.add(rs.getString(2));
                    digest.update(("|edge:" + rs.getString(1) + ":" + rs.getString(2) + ":" + rs.getLong(3))
                            .getBytes(StandardCharsets.UTF_8));
                    return new DependencyRecord(rs.getString(2), rs.getLong(3));
                }, schedule.id);
        Set<String> removed = new LinkedHashSet<>();
        if (replacement != null) {
            removed.addAll(view.upstream);
            removed.removeAll(replacement);
        }
        // Serialize removal with upstream admission before testing whether a run exists. This
        // applies only to the deleted edges; retained edges are checked again on every trigger.
        if (!removed.isEmpty()) {
            jdbc.queryForList("SELECT id FROM t_etl_schedule WHERE id IN (" + placeholders(removed.size())
                    + ") ORDER BY id FOR UPDATE", String.class, removed.toArray());
        }
        // A newly unknown or incomplete family may not have reached the 200-row scanner. Checking
        // only for explicit UNKNOWN rows misses over-depth and broken branches on dependency removal.
        boolean inspect = !edges.isEmpty() && !jdbc.queryForList("SELECT 1 FROM t_etl_schedule_slot"
                + " WHERE status='TRIGGERED' AND schedule_id IN (" + placeholders(view.upstream.size()) + ") LIMIT 1",
                Integer.class, view.upstream.toArray()).isEmpty();
        jdbc.query("SELECT id,status,last_error,planned_at_utc FROM t_etl_schedule_slot WHERE schedule_id=? AND "
                + OPEN + " ORDER BY planned_at_utc,id", rs -> {
            String id = rs.getString(1);
            String state = rs.getString(2);
            String error = rs.getString(3);
            boolean frozen = UNRESOLVED.equals(error);
            Instant planned = rs.getTimestamp(4).toInstant();
            if (!frozen && inspect && unknownUpstream(edges, planned, removed)) {
                frozen = true;
                view.newlyFrozen.add(id);
            }
            boolean paused = PAUSED.equals(error) || (edges.isEmpty() && !"PENDING".equals(state));
            digest.update(("|slot:" + id + ":" + planned + ":" + (frozen ? "frozen" : paused ? "paused" : "open"))
                    .getBytes(StandardCharsets.UTF_8));
            if (frozen) { view.frozen++; return; }
            view.ordinary++;
            if (view.oldest.size() < RELEASE_LIMIT) { view.oldest.add(id); }
            if (paused) {
                view.paused++;
                if (view.oldestPaused.size() < RELEASE_LIMIT) { view.oldestPaused.add(id); }
            }
        }, schedule.id);
        view.version = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        return view;
    }

    private boolean unknownUpstream(List<DependencyRecord> edges, Instant plannedAt, Set<String> removed) {
        boolean pendingRemoval = false;
        for (DependencyRecord edge : edges) {
            SlotRecord slot = upstreamSlot(edge.upstreamScheduleId, plannedAt.plusSeconds(edge.windowOffsetSeconds));
            if (slot == null || !"TRIGGERED".equals(slot.status)) { continue; }
            if (slot.runId == null) { return true; }
            boolean dropping = removed.contains(edge.upstreamScheduleId);
            RunFamily family = runFamily(slot.runId, dropping);
            if (family.unresolved()) { return true; }
            if (dropping && !family.settled()) { pendingRemoval = true; }
        }
        // PAUSE also removes the gate: a later RELEASE could no longer observe an UNKNOWN outcome.
        // Do not persist a permanent freeze for an active run; keep the old graph and retry later.
        if (pendingRemoval) { throw error("ETL_SCHEDULE_DEPENDENCY_STALE", 409); }
        return false;
    }

    static boolean unknownOutcome(String status) {
        return "COMMIT_OUTCOME_UNKNOWN".equals(status) || "PARTIALLY_COMMITTED".equals(status);
    }

    private Map<String, Object> dependencyView(DependencySnapshot snapshot) {
        String id = snapshot.schedule.id;
        return map("scheduleId", id, "upstream", snapshot.upstream,
                "downstream", jdbc.query("SELECT downstream_schedule_id FROM t_etl_schedule_dependency"
                                + " WHERE upstream_schedule_id=? ORDER BY downstream_schedule_id",
                        (row, index) -> row.getString(1), id),
                "enabled", snapshot.schedule.enabled, "dependencyVersion", snapshot.version,
                "impact", map("ordinary", snapshot.ordinary, "paused", snapshot.paused,
                        "frozen", snapshot.frozen, "releaseLimit", RELEASE_LIMIT));
    }

    private Map<String, Object> decide(DependencySnapshot view, boolean removing, String action) {
        String scheduleId = view.schedule.id;
        for (String slotId : view.newlyFrozen) {
            if (jdbc.update("UPDATE t_etl_schedule_slot SET status='BLOCKED',last_error=?,next_attempt_at=NULL,"
                            + "update_time=? WHERE schedule_id=? AND id=? AND " + OPEN,
                    UNRESOLVED, now(), scheduleId, slotId) != 1) {
                throw error("ETL_SCHEDULE_DEPENDENCY_STALE", 409);
            }
        }
        int affected = removing ? view.ordinary : view.paused;
        int cancelled = 0;
        int released = 0;
        if (affected > 0) {
            // Old versions could leave WAITING/BLOCKED orphans without an edge or a pause marker.
            String scope = removing ? "" : (view.upstream.isEmpty()
                    ? " AND (last_error='" + PAUSED + "' OR status<>'PENDING')" : " AND last_error='" + PAUSED + "'");
            boolean cancel = "CANCEL".equals(action);
            jdbc.update("UPDATE t_etl_schedule_slot SET status=?,last_error=?,next_attempt_at=NULL,update_time=?"
                            + " WHERE schedule_id=? AND " + OPEN + " AND (last_error IS NULL OR last_error<>?)" + scope,
                    cancel ? "CANCELLED" : "BLOCKED", cancel ? "ETL_DEPENDENCY_CANCELLED" : PAUSED,
                    now(), scheduleId, UNRESOLVED);
            if (cancel) { cancelled = affected; }
            if ("RELEASE".equals(action)) {
                for (String id : removing ? view.oldest : view.oldestPaused) {
                    // Only return to the ordinary queue. Current dependencies, disable and overlap
                    // policy are checked again under the schedule lock immediately before admission.
                    released += jdbc.update("UPDATE t_etl_schedule_slot SET status='PENDING',last_error=NULL,"
                                    + "next_attempt_at=NULL,update_time=? WHERE id=? AND schedule_id=?"
                                    + " AND status='BLOCKED' AND run_id IS NULL AND last_error=?",
                            now(), id, scheduleId, PAUSED);
                }
                if (released != Math.min(affected, RELEASE_LIMIT)) {
                    throw error("ETL_SCHEDULE_DEPENDENCY_STALE", 409);
                }
            }
        }
        return map("action", action, "affected", affected, "paused", affected - cancelled - released,
                "cancelled", cancelled, "released", released, "frozen", view.frozen);
    }

    /** One query per scan: only these schedules start a slot in WAITING_DEPENDENCY. */
    public Set<String> dependentScheduleIds() {
        try {
            return new HashSet<>(jdbc.query("SELECT DISTINCT downstream_schedule_id FROM t_etl_schedule_dependency",
                    (row, index) -> row.getString(1)));
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Returns existing slot keys for a schedule in [from, to] to support accurate dry-run backfill previews. */
    public Set<String> existingSlotKeys(String scheduleId, Instant from, Instant to) {
        try {
            return new HashSet<>(jdbc.query(
                    "SELECT slot_key FROM t_etl_schedule_slot WHERE schedule_id=? AND planned_at_utc>=? AND planned_at_utc<=?",
                    (row, index) -> row.getString(1), scheduleId, Timestamp.from(from), Timestamp.from(to)));
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public List<DependencyRecord> upstreamDependencies(String scheduleId) {
        try {
            return jdbc.query("SELECT upstream_schedule_id,window_offset_seconds FROM t_etl_schedule_dependency"
                            + " WHERE downstream_schedule_id=? ORDER BY upstream_schedule_id",
                    (row, index) -> new DependencyRecord(row.getString(1), row.getLong(2)), scheduleId);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /**
     * Returns the full schedule dependency DAG topology (nodes, edges, topological order, cycle flag).
     */
    public Map<String, Object> topology() {
        try {
            List<Map<String, Object>> nodes = jdbc.query(
                    "SELECT id, name, flow_id, version_id, cron_expr, enabled FROM t_etl_schedule ORDER BY id",
                    (rs, idx) -> {
                        Map<String, Object> node = new java.util.LinkedHashMap<>();
                        node.put("id", rs.getString("id"));
                        node.put("name", rs.getString("name"));
                        node.put("flowId", rs.getString("flow_id"));
                        node.put("versionId", rs.getString("version_id"));
                        node.put("cronExpr", rs.getString("cron_expr"));
                        node.put("enabled", rs.getInt("enabled") != 0);
                        return node;
                    });
            List<Map<String, Object>> edges = jdbc.query(
                    "SELECT upstream_schedule_id, downstream_schedule_id, window_offset_seconds"
                            + " FROM t_etl_schedule_dependency ORDER BY upstream_schedule_id, downstream_schedule_id",
                    (rs, idx) -> {
                        Map<String, Object> edge = new java.util.LinkedHashMap<>();
                        edge.put("source", rs.getString("upstream_schedule_id"));
                        edge.put("target", rs.getString("downstream_schedule_id"));
                        edge.put("windowOffsetSeconds", rs.getLong("window_offset_seconds"));
                        return edge;
                    });

            Map<String, Integer> inDegree = new java.util.LinkedHashMap<>();
            Map<String, List<String>> adj = new java.util.LinkedHashMap<>();
            for (Map<String, Object> n : nodes) {
                String id = String.valueOf(n.get("id"));
                inDegree.put(id, 0);
                adj.put(id, new ArrayList<>());
            }
            for (Map<String, Object> e : edges) {
                String src = String.valueOf(e.get("source"));
                String dst = String.valueOf(e.get("target"));
                if (adj.containsKey(src) && inDegree.containsKey(dst)) {
                    adj.get(src).add(dst);
                    inDegree.put(dst, inDegree.get(dst) + 1);
                }
            }
            Deque<String> queue = new ArrayDeque<>();
            for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
                if (entry.getValue() == 0) {
                    queue.add(entry.getKey());
                }
            }
            List<String> topoOrder = new ArrayList<>();
            while (!queue.isEmpty()) {
                String curr = queue.poll();
                topoOrder.add(curr);
                for (String next : adj.getOrDefault(curr, Collections.emptyList())) {
                    int deg = inDegree.get(next) - 1;
                    inDegree.put(next, deg);
                    if (deg == 0) {
                        queue.add(next);
                    }
                }
            }
            boolean hasCycle = topoOrder.size() < nodes.size();
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("nodes", nodes);
            result.put("edges", edges);
            result.put("topoOrder", topoOrder);
            result.put("hasCycle", hasCycle);
            return result;
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    // --------------------------------------------------------------- internal read model

    public List<ScheduleRecord> enabledSchedules() {
        try {
            return jdbc.query("SELECT " + SCHEDULE_COLUMNS + " FROM t_etl_schedule WHERE enabled=1 ORDER BY id",
                    SCHEDULE_ROW);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public ScheduleRecord schedule(String id) {
        return record(identifier(id));
    }

    public List<SlotRecord> pendingSlots(int limit) {
        if (limit < 1 || limit > 500) { throw error("ETL_INVALID_ARGUMENT", 400); }
        try {
            return jdbc.query("SELECT " + SLOT_COLUMNS + " FROM t_etl_schedule_slot s WHERE status='PENDING'"
                            + " AND run_id IS NULL" + AUTOMATIC + HAS_SCHEDULE
                            + " AND (next_attempt_at IS NULL OR next_attempt_at<=?) ORDER BY planned_at_utc,id LIMIT ?",
                    SLOT_ROW, now(), limit);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public Instant latestPlannedAt(String scheduleId) {
        try {
            Timestamp latest = jdbc.queryForObject("SELECT MAX(planned_at_utc) FROM t_etl_schedule_slot WHERE schedule_id=?",
                    Timestamp.class, scheduleId);
            return latest == null ? null : latest.toInstant();
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /**
     * WAITING/BLOCKED slots use next_attempt_at as a review order (never as a trigger deadline).
     * A due PENDING slot may have gained an edge after planning, so also recheck at admission.
     */
    public List<SlotRecord> dependencySlots(int limit) {
        if (limit < 1 || limit > 500) { throw error("ETL_INVALID_ARGUMENT", 400); }
        try {
            return jdbc.query("SELECT " + SLOT_COLUMNS + " FROM t_etl_schedule_slot s WHERE " + REVIEWABLE
                            + " ORDER BY COALESCE(next_attempt_at,create_time),planned_at_utc,id LIMIT ?",
                    SLOT_ROW, now(), limit);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** A logical tick works for a frozen clock and MySQL DATETIME's one-second precision. */
    Instant nextReviewRank(Instant at) {
        try {
            // Planning can outlive the scan's clock sample. The tail must include newly inserted
            // rows with no next_attempt_at and use exactly the page's ordering and eligibility.
            Timestamp last = jdbc.queryForObject("SELECT MAX(COALESCE(next_attempt_at,create_time))"
                    + " FROM t_etl_schedule_slot s WHERE " + REVIEWABLE, Timestamp.class, now());
            return Instant.ofEpochSecond(Math.max(at.getEpochSecond(),
                    last == null ? at.getEpochSecond() : last.toInstant().getEpochSecond()) + 1L);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /**
     * All admission, review, disable and topology changes take the parent lock first. Read the slot
     * again AFTER acquiring it; page results are hints only. Do not lock the slot here: insertRun
     * claims that row inside its independent transaction, before making the run visible to workers.
     */
    void withCurrentSlot(SlotRecord hint, BiConsumer<ScheduleRecord, SlotRecord> work) {
        try {
            transaction(() -> {
                ScheduleRecord schedule = findLockedSchedule(hint.scheduleId);
                if (schedule == null) { return null; } // Parent vanished after paging; do not hide work errors.
                List<SlotRecord> current = jdbc.query("SELECT " + SLOT_COLUMNS
                                + " FROM t_etl_schedule_slot WHERE id=? AND schedule_id=? AND " + OPEN + AUTOMATIC,
                        SLOT_ROW, hint.id, schedule.id);
                if (!current.isEmpty()) { work.accept(schedule, current.get(0)); }
                return null;
            });
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** An older CREATE_RUN replay has no trustworthy schedule binding, even if its key looks right. */
    boolean hasAdmissionConflict(ScheduleRecord schedule, String key) {
        return !jdbc.queryForList("SELECT 1 FROM t_etl_request WHERE actor_id=? AND operation IN (?,?)"
                        + " AND idempotency_key_hash=? LIMIT 1", Integer.class, schedule.createBy,
                "CREATE_RUN:" + schedule.flowId, "SCHEDULE_RUN:" + schedule.flowId, EtlJdbcCompiler.hash(key)).isEmpty();
    }

    /** The upstream occurrence for one window; the slot unique key keeps it to at most one row. */
    public SlotRecord upstreamSlot(String scheduleId, Instant plannedAt) {
        try {
            List<SlotRecord> rows = jdbc.query("SELECT " + SLOT_COLUMNS + " FROM t_etl_schedule_slot"
                            + " WHERE schedule_id=? AND planned_at_utc=? ORDER BY id LIMIT 1",
                    SLOT_ROW, scheduleId, Timestamp.from(plannedAt));
            return rows.isEmpty() ? null : rows.get(0);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /**
     * EXP-12B: an upstream run family is every run whose root is the same root, so the whole rerun
     * subtree is walked, not just the direct children. A second-generation rerun is still the same
     * family and its success must release the downstream slot. The root is resolved by climbing
     * t_etl_run_rerun.rerun_of_run_id. An incomplete family freezes this slot, not the whole scan.
     */
    public RunFamily runFamily(String runId) {
        return runFamily(runId, true);
    }

    private RunFamily runFamily(String runId, boolean lock) {
        final String id = identifier(runId);
        String root = id;
        int hops = 0;
        for (;;) {
            List<String> parents;
            try {
                parents = jdbc.query("SELECT rerun_of_run_id FROM t_etl_run_rerun WHERE run_id=?",
                        (row, index) -> row.getString(1), root);
            } catch (DataAccessException unavailable) {
                throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
            }
            if (parents.isEmpty()) { break; }
            if (++hops > MAX_RERUN_HOPS) { return RunFamily.incomplete(); }
            root = parents.get(0);
        }
        List<String> statuses = new ArrayList<>();
        List<String> frontier = Collections.singletonList(root);
        try {
            for (int depth = 0; !frontier.isEmpty(); depth++) {
                // createRerun locks its direct parent before inserting the link. In a decision or
                // admission transaction, lock each generation *before* looking up its children.
                // READ_COMMITTED then sees any rerun committed while we were waiting for the lock.
                List<String> level = jdbc.query("SELECT status FROM t_etl_run WHERE id IN ("
                                + placeholders(frontier.size()) + ") ORDER BY id" + (lock ? " FOR UPDATE" : ""),
                        (row, index) -> row.getString(1), frontier.toArray());
                if (level.size() != frontier.size()) { return RunFamily.incomplete(); }
                statuses.addAll(level);
                if (depth == MAX_RERUN_HOPS) {
                    if (!jdbc.queryForList("SELECT 1 FROM t_etl_run_rerun WHERE rerun_of_run_id IN ("
                            + placeholders(frontier.size()) + ") LIMIT 1", Integer.class, frontier.toArray()).isEmpty()) {
                        return RunFamily.incomplete();
                    }
                    break;
                }
                frontier = jdbc.query("SELECT run_id FROM t_etl_run_rerun WHERE rerun_of_run_id IN ("
                                + placeholders(frontier.size()) + ") ORDER BY run_id",
                        (row, index) -> row.getString(1), frontier.toArray());
            }
            return new RunFamily(root, statuses);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Positional placeholder list for a bounded IN clause; every value still travels as a bind. */
    private static String placeholders(int count) {
        StringBuilder in = new StringBuilder();
        for (int index = 0; index < count; index++) {
            if (index > 0) { in.append(','); }
            in.append('?');
        }
        return in.toString();
    }

    /** Insert is the slot identity CAS. A duplicate means another scanner owns that occurrence. */
    public SlotRecord insertSlotIfAbsent(String scheduleId, String slotKey, Instant plannedAt, String localPlannedAt,
                                         String status) {
        return insertSlot(scheduleId, slotKey, plannedAt, localPlannedAt, status, false).slot;
    }

    /** Same CAS, additionally reporting whether this call created the row (backfill counts). */
    public InsertedSlot insertSlotCounted(String scheduleId, String slotKey, Instant plannedAt, String localPlannedAt,
                                          String status) {
        return insertSlot(scheduleId, slotKey, plannedAt, localPlannedAt, status, true);
    }

    private InsertedSlot insertSlot(String scheduleId, String slotKey, Instant plannedAt, String localPlannedAt,
                                    String status, boolean plannedByScanner) {
        final String id = uuid();
        final Timestamp planned = Timestamp.from(plannedAt);
        final Timestamp now = now();
        try {
            transaction(() -> {
                ScheduleRecord locked = lockSchedule(scheduleId);
                String effective = status;
                // Planner/backfill may have read the topology before a concurrent edit. Decide the
                // initial state under the same lock used to snapshot affected historical slots.
                if ("PENDING".equals(status) || "WAITING_DEPENDENCY".equals(status)) {
                    if (!locked.enabled) { effective = "CANCELLED"; }
                    else if (plannedByScanner) {
                        effective = upstreamDependencies(scheduleId).isEmpty() ? "PENDING" : "WAITING_DEPENDENCY";
                    }
                }
                jdbc.update("INSERT INTO t_etl_schedule_slot (id,schedule_id,slot_key,planned_at_utc,local_planned_at,"
                                + "status,run_id,attempts,next_attempt_at,last_error,create_time,update_time)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        id, scheduleId, slotKey, planned, localPlannedAt, effective, null, 0, null, null, now, now);
                return null;
            });
            return new InsertedSlot(slotById(id), true);
        } catch (DuplicateKeyException duplicate) {
            return new InsertedSlot(slotByKey(scheduleId, slotKey), false);
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException | TransactionException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public void updateCursor(String scheduleId, Instant lastPlannedAt) {
        try {
            jdbc.update("UPDATE t_etl_schedule SET last_planned_at_utc=?,update_time=? WHERE id=?"
                            + " AND (last_planned_at_utc IS NULL OR last_planned_at_utc<?)",
                    Timestamp.from(lastPlannedAt), now(), scheduleId, Timestamp.from(lastPlannedAt));
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    public boolean hasActiveRun(String scheduleId) {
        try {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot s JOIN t_etl_run r ON r.id=s.run_id"
                            + " WHERE s.schedule_id=? AND r.status IN ('QUEUED','STARTING','RUNNING','COMMITTING','CANCEL_REQUESTED')",
                    Long.class, scheduleId);
            return count != null && count > 0L;
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Called only inside the run insertion transaction. A lost claim must roll the run back. */
    static void bindTriggered(JdbcTemplate jdbc, SlotRecord slot, String runId, Instant at) {
        int updated = jdbc.update("UPDATE t_etl_schedule_slot SET status='TRIGGERED',run_id=?,attempts=attempts+1,"
                        + "next_attempt_at=NULL,last_error=NULL,update_time=? WHERE id=? AND schedule_id=? AND slot_key=?"
                        + " AND status='PENDING' AND run_id IS NULL AND attempts=?" + AUTOMATIC,
                runId, Timestamp.from(at), slot.id, slot.scheduleId, slot.slotKey, slot.attempts);
        if (updated != 1) { throw error("ETL_SCHEDULE_SLOT_EXISTS", 409); }
    }

    boolean isBound(SlotRecord slot, String runId) {
        SlotRecord actual = slotById(slot.id);
        return "TRIGGERED".equals(actual.status) && runId.equals(actual.runId);
    }

    public void markRetry(String slotId, String errorCode, Instant nextAttemptAt) {
        try {
            jdbc.update("UPDATE t_etl_schedule_slot SET attempts=attempts+1,next_attempt_at=?,last_error=?,update_time=?"
                            + " WHERE id=? AND status='PENDING' AND run_id IS NULL" + AUTOMATIC,
                    retryDeadline(nextAttemptAt), errorCode, now(), slotId);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Round up to the column precision so even a whole-second DATETIME never shortens a backoff. */
    private Timestamp retryDeadline(Instant requested) {
        if (retryResolutionNanos == 0) {
            retryResolutionNanos = jdbc.query("SELECT next_attempt_at FROM t_etl_schedule_slot WHERE 1=0", rows -> {
                int scale = Math.max(0, rows.getMetaData().getScale(1));
                int nanos = 1;
                for (int digit = scale; digit < 9; digit++) { nanos *= 10; }
                return nanos;
            });
        }
        int remainder = requested.getNano() % retryResolutionNanos;
        return Timestamp.from(remainder == 0 ? requested : requested.plusNanos(retryResolutionNanos - remainder));
    }

    /** Count a real admission only. A failed preflight never reaches createRun or consumes a try. */
    void markAdmissionFailure(SlotRecord slot, String status, String errorCode) {
        if (!"FAILED".equals(status) && !"BLOCKED".equals(status)) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        try {
            jdbc.update("UPDATE t_etl_schedule_slot SET status=?,attempts=attempts+1,last_error=?,"
                            + "next_attempt_at=NULL,update_time=? WHERE id=? AND schedule_id=? AND slot_key=?"
                            + " AND status='PENDING' AND run_id IS NULL AND attempts=?" + AUTOMATIC,
                    status, errorCode, now(), slot.id, slot.scheduleId, slot.slotKey, slot.attempts);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Expected-state CAS: the caller names the state it believes the slot is in; 0 rows means lost. */
    public void markStatus(String slotId, String expectedStatus, String status, String errorCode) {
        if (!MARKABLE_STATUSES.contains(status)) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        try {
            jdbc.update("UPDATE t_etl_schedule_slot SET status=?,last_error=?,next_attempt_at=NULL,update_time=?"
                            + " WHERE id=? AND status=? AND run_id IS NULL" + AUTOMATIC,
                    status, errorCode, now(), slotId, expectedStatus);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** A review moves the slot behind the current page; never overwrite a pause or frozen outcome. */
    void holdDependency(String slotId, String status, String errorCode, Instant at, Instant rank) {
        if (!"WAITING_DEPENDENCY".equals(status) && !"BLOCKED".equals(status)) {
            throw error("ETL_INVALID_ARGUMENT", 400);
        }
        try {
            jdbc.update("UPDATE t_etl_schedule_slot SET status=?,last_error=?,next_attempt_at=?,update_time=?"
                            + " WHERE id=? AND " + OPEN + AUTOMATIC,
                    status, errorCode, UNRESOLVED.equals(errorCode) ? null : Timestamp.from(rank),
                    Timestamp.from(at), slotId);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    /** Release CAS for a satisfied dependency set; 0 rows means another scanner already moved it. */
    public void releaseDependency(String slotId, Instant at) {
        try {
            jdbc.update("UPDATE t_etl_schedule_slot SET status='PENDING',last_error=NULL,next_attempt_at=NULL,update_time=?"
                            + " WHERE id=? AND status IN('WAITING_DEPENDENCY','BLOCKED') AND run_id IS NULL" + AUTOMATIC,
                    Timestamp.from(at), slotId);
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    // --------------------------------------------------------------------- row mapping

    private ScheduleRecord record(String id) {
        try {
            List<ScheduleRecord> rows = jdbc.query("SELECT " + SCHEDULE_COLUMNS + " FROM t_etl_schedule WHERE id=?",
                    SCHEDULE_ROW, id);
            if (rows.isEmpty()) { throw error("ETL_SCHEDULE_NOT_FOUND", 404); }
            return rows.get(0);
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    private SlotRecord slotById(String id) {
        List<SlotRecord> rows = jdbc.query("SELECT " + SLOT_COLUMNS + " FROM t_etl_schedule_slot WHERE id=?",
                SLOT_ROW, id);
        if (rows.isEmpty()) { throw error("ETL_SCHEDULE_SLOT_EXISTS", 409); }
        return rows.get(0);
    }

    private SlotRecord slotByKey(String scheduleId, String slotKey) {
        List<SlotRecord> rows = jdbc.query("SELECT " + SLOT_COLUMNS
                + " FROM t_etl_schedule_slot WHERE schedule_id=? AND slot_key=?", SLOT_ROW, scheduleId, slotKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private VersionRow versionRow(String flow, String versionId) {
        try {
            List<VersionRow> rows = jdbc.query("SELECT v.version_no,v.snapshot_json,f.name FROM t_etl_flow_version v"
                            + " JOIN t_etl_flow f ON f.id=v.flow_id WHERE v.flow_id=? AND v.id=?",
                    (row, index) -> new VersionRow(row.getLong(1), parseDefinition(row.getString(2))), flow, versionId);
            if (rows.isEmpty()) { throw error("ETL_SCHEDULE_INVALID", 422); }
            return rows.get(0);
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException unavailable) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    private JsonNode parseDefinition(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.getBytes(StandardCharsets.UTF_8).length > 2097152) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        try {
            JsonNode snapshot = json.readTree(snapshotJson);
            JsonNode definition = snapshot == null ? null : snapshot.get("definition");
            if (definition == null || !definition.isObject()) { throw error("ETL_SCHEDULE_INVALID", 422); }
            return definition;
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (Exception invalid) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
    }

    private Map<String, Object> toMap(ScheduleRecord record) {
        Map<String, Object> result = map("id", record.id, "name", record.name, "flowId", record.flowId,
                "versionId", record.versionId, "versionNo", record.versionNo, "parametersHash", record.parametersHash,
                "cronExpr", record.cronExpr, "timezone", record.timezone, "enabled", record.enabled,
                "misfirePolicy", record.misfirePolicy, "misfireGraceSeconds", record.misfireGraceSeconds,
                "maxCatchupSlots", record.maxCatchupSlots, "overlapPolicy", record.overlapPolicy,
                "lastPlannedAt", record.lastPlannedAt == null ? null : record.lastPlannedAt.toString(),
                "createBy", record.createBy,
                "createTime", record.createTime == null ? null : record.createTime.toString(),
                "updateTime", record.updateTime == null ? null : record.updateTime.toString());
        if (record.parameters != null) { result.put("parameters", record.parameters); }
        if (record.retryPolicy != null) { result.put("retryPolicy", record.retryPolicy); }
        return result;
    }

    private final RowMapper<ScheduleRecord> SCHEDULE_ROW = (row, index) -> scheduleRecord(row, null);
    private final RowMapper<Map<String, Object>> SCHEDULE_ROW_WITH_FLOW = (row, index) -> {
        ScheduleRecord record = scheduleRecord(row, row.getString("flow_name"));
        Map<String, Object> result = new java.util.LinkedHashMap<>(toMap(record));
        result.put("flowName", record.flowName);
        return result;
    };
    private final RowMapper<SlotRecord> SLOT_ROW = (row, index) -> new SlotRecord(
            row.getString("id"), row.getString("schedule_id"), row.getString("slot_key"),
            timestamp(row, "planned_at_utc"), row.getString("local_planned_at"), row.getString("status"),
            row.getString("run_id"), row.getInt("attempts"), timestamp(row, "next_attempt_at"),
            row.getString("last_error"));

    private ScheduleRecord scheduleRecord(ResultSet row, String flowName) throws SQLException {
        String encoded = row.getString("parameters_json");
        JsonNode parameters = encoded == null ? null : parse(encoded);
        EtlRetryPolicy retryPolicy = null;
        if (parameters != null && parameters.has(STORED_RETRY_POLICY)) {
            try {
                retryPolicy = EtlRetryPolicy.fromSchedule(parameters.get(STORED_RETRY_POLICY));
            } catch (EtlGraphContract.ContractException | IllegalArgumentException invalid) {
                throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
            }
            parameters = parameters.get("parameters");
        }
        return new ScheduleRecord(row.getString("id"), row.getString("name"), row.getString("flow_id"),
                row.getString("version_id"), row.getLong("version_no"), parameters, retryPolicy,
                row.getString("parameters_hash"), row.getString("cron_expr"), row.getString("timezone"),
                row.getInt("enabled") == 1, row.getString("misfire_policy"), row.getLong("misfire_grace_seconds"),
                row.getInt("max_catchup_slots"), row.getString("overlap_policy"),
                timestamp(row, "last_planned_at_utc"), row.getLong("create_by"),
                timestamp(row, "create_time"), timestamp(row, "update_time"), flowName);
    }

    private JsonNode parse(String encoded) {
        try {
            return json.readTree(encoded);
        } catch (Exception invalid) {
            throw error("ETL_SCHEDULE_STORE_UNAVAILABLE", 503);
        }
    }

    private static Instant timestamp(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    // ------------------------------------------------------------------------ helpers

    private Timestamp now() { return Timestamp.from(clock.instant()); }

    private <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    private static void actor(long id) {
        if (id < 1L) { throw error("ETL_SCHEDULE_INVALID", 422); }
    }

    // ------------------------------------------------------------- dependency helpers

    /** Request identity only: at most 32 distinct schedule ids, duplicates collapse to one edge. */
    private static List<String> upstreamIds(List<String> requested) {
        if (requested == null) { return Collections.emptyList(); }
        if (requested.size() > MAX_UPSTREAM) { throw error("ETL_SCHEDULE_INVALID", 422); }
        Set<String> unique = new LinkedHashSet<>();
        for (String value : requested) { unique.add(identifier(value)); }
        return new ArrayList<>(unique);
    }

    private boolean scheduleExists(String scheduleId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule WHERE id=?", Long.class, scheduleId) == 1L;
    }

    /**
     * Bounded reverse BFS over the prospective upstream closure. Expansion stops after 32 visited
     * nodes; reaching the downstream schedule again is the only cycle that a replacement can add.
     */
    private boolean cycle(String downstream, List<String> newUpstream) {
        Deque<String> pending = new ArrayDeque<>(newUpstream);
        Set<String> visited = new HashSet<>();
        while (!pending.isEmpty() && visited.size() < MAX_UPSTREAM) {
            String node = pending.removeFirst();
            if (node.equals(downstream)) { return true; }
            if (!visited.add(node)) { continue; }
            pending.addAll(jdbc.query("SELECT upstream_schedule_id FROM t_etl_schedule_dependency"
                    + " WHERE downstream_schedule_id=?", (row, index) -> row.getString(1), node));
        }
        return false;
    }

    private static String identifier(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private static String zone(String value) {
        String text = text(value, 64, true);
        try {
            ZoneId.of(text);
            return text;
        } catch (RuntimeException invalid) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
    }

    private static String oneOf(String value, Set<String> allowed, String defaultPolicy) {
        String normalized = value == null || value.trim().isEmpty() ? defaultPolicy : value.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) { throw error("ETL_SCHEDULE_INVALID", 422); }
        return normalized;
    }

    private static String text(String value, int limit, boolean required) {
        String normalized = value == null ? "" : value.trim();
        if ((required && normalized.isEmpty()) || normalized.length() > limit || normalized.indexOf('\u0000') >= 0) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        return normalized;
    }

    private static long pageOffset(int page, int size) {
        if (page < 1 || page > 1000000 || size < 1 || size > 100) { throw error("ETL_INVALID_PAGINATION", 400); }
        return (long) (page - 1) * size;
    }

    private static String uuid() { return UUID.randomUUID().toString(); }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) { value.put((String) entries[i], entries[i + 1]); }
        return value;
    }

    static final class VersionRow {
        final long versionNo;
        final JsonNode definition;
        VersionRow(long versionNo, JsonNode definition) { this.versionNo = versionNo; this.definition = definition; }
    }

    public static final class ScheduleRecord {
        public final String id;
        public final String name;
        public final String flowId;
        public final String versionId;
        public final long versionNo;
        public final JsonNode parameters;
        public final EtlRetryPolicy retryPolicy;
        public final String parametersHash;
        public final String cronExpr;
        public final String timezone;
        public final boolean enabled;
        public final String misfirePolicy;
        public final long misfireGraceSeconds;
        public final int maxCatchupSlots;
        public final String overlapPolicy;
        public final Instant lastPlannedAt;
        public final long createBy;
        public final Instant createTime;
        public final Instant updateTime;
        public final String flowName;

        ScheduleRecord(String id, String name, String flowId, String versionId, long versionNo, JsonNode parameters,
                       EtlRetryPolicy retryPolicy, String parametersHash, String cronExpr, String timezone, boolean enabled, String misfirePolicy,
                       long misfireGraceSeconds, int maxCatchupSlots, String overlapPolicy, Instant lastPlannedAt,
                       long createBy, Instant createTime, Instant updateTime, String flowName) {
            this.id = id;
            this.name = name;
            this.flowId = flowId;
            this.versionId = versionId;
            this.versionNo = versionNo;
            this.parameters = parameters;
            this.retryPolicy = retryPolicy;
            this.parametersHash = parametersHash;
            this.cronExpr = cronExpr;
            this.timezone = timezone;
            this.enabled = enabled;
            this.misfirePolicy = misfirePolicy;
            this.misfireGraceSeconds = misfireGraceSeconds;
            this.maxCatchupSlots = maxCatchupSlots;
            this.overlapPolicy = overlapPolicy;
            this.lastPlannedAt = lastPlannedAt;
            this.createBy = createBy;
            this.createTime = createTime;
            this.updateTime = updateTime;
            this.flowName = flowName;
        }
    }

    /** One dependency edge: the upstream schedule plus the window offset applied to a downstream slot. */
    public static final class DependencyRecord {
        public final String upstreamScheduleId;
        public final long windowOffsetSeconds;

        DependencyRecord(String upstreamScheduleId, long windowOffsetSeconds) {
            this.upstreamScheduleId = upstreamScheduleId;
            this.windowOffsetSeconds = windowOffsetSeconds;
        }
    }

    /** Root run of a rerun chain plus the statuses of every run whose root is that same root. */
    public static final class RunFamily {
        public final String rootRunId;
        public final List<String> statuses;

        RunFamily(String rootRunId, List<String> statuses) {
            this.rootRunId = rootRunId;
            this.statuses = statuses;
        }

        private static RunFamily incomplete() {
            return new RunFamily(null, Collections.emptyList());
        }

        boolean unresolved() {
            return rootRunId == null || statuses.stream().anyMatch(EtlScheduleStore::unknownOutcome);
        }

        boolean settled() {
            return !statuses.isEmpty() && statuses.stream().allMatch(status -> "SUCCEEDED".equals(status)
                    || "FAILED".equals(status) || "CANCELLED".equals(status));
        }
    }

    /** Insert outcome for callers that must distinguish a fresh slot from a duplicate occurrence. */
    public static final class InsertedSlot {
        public final SlotRecord slot;
        public final boolean created;

        InsertedSlot(SlotRecord slot, boolean created) {
            this.slot = slot;
            this.created = created;
        }
    }

    public static final class SlotRecord {
        public final String id;
        public final String scheduleId;
        public final String slotKey;
        public final Instant plannedAt;
        public final String localPlannedAt;
        public final String status;
        public final String runId;
        public final int attempts;
        public final Instant nextAttemptAt;
        public final String lastError;

        SlotRecord(String id, String scheduleId, String slotKey, Instant plannedAt, String localPlannedAt,
                   String status, String runId, int attempts, Instant nextAttemptAt, String lastError) {
            this.id = id;
            this.scheduleId = scheduleId;
            this.slotKey = slotKey;
            this.plannedAt = plannedAt;
            this.localPlannedAt = localPlannedAt;
            this.status = status;
            this.runId = runId;
            this.attempts = attempts;
            this.nextAttemptAt = nextAttemptAt;
            this.lastError = lastError;
        }
    }
}
