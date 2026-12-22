package com.sqlmanager.service.etl;

import com.sqlmanager.config.RuntimeExecutionGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Persistent schedule scanner. The durable slot unique key is the trigger identity; every fire
 * delegates to the existing EtlRunService admission path. The scanner owns no run state machine.
 */
@Service
public class EtlScheduleService {
    private static final Logger LOG = LoggerFactory.getLogger(EtlScheduleService.class);
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final int MAX_OCCURRENCES_PER_SCAN = 10000;
    private static final int MAX_PENDING_PER_SCAN = 200;
    private static final int MAX_BACKFILL_SLOTS = 500;
    private static final int MAX_REPORTED_SLOTS = 200;
    private static final Duration MAX_BACKFILL_SPAN = Duration.ofDays(366L);
    private static final String PENDING = "PENDING";
    private static final String TRIGGERED = "TRIGGERED";
    private static final String WAITING = "WAITING_DEPENDENCY";
    private static final String BLOCKED = "BLOCKED";
    private static final String UNRESOLVED = EtlScheduleStore.UNRESOLVED;
    private static final ThreadLocal<Admission> ADMISSION = new ThreadLocal<>();
    private static final Set<String> RETRYABLE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "ETL_TARGET_BUSY", "ETL_WORKER_CAPACITY", "ETL_RUNTIME_UNAVAILABLE",
            "ETL_LEGACY_TARGET_UNRESOLVED", "ETL_REJECT_RUNTIME_UNAVAILABLE")));

    private final EtlScheduleStore store;
    private final EtlRunService runs;
    private final RuntimeExecutionGate gate;
    private final Clock clock;

    @Autowired
    public EtlScheduleService(EtlScheduleStore store, EtlRunService runs, RuntimeExecutionGate gate) {
        this(store, runs, gate, Clock.systemUTC());
    }

    /** Test seam: fixed Clock drives all DST and misfire decisions. */
    public EtlScheduleService(EtlScheduleStore store, EtlRunService runs, RuntimeExecutionGate gate, Clock clock) {
        this.store = store;
        this.runs = runs;
        this.gate = gate;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${sql-manager.etl.schedule.scan-interval-ms:5000}",
            initialDelayString = "${sql-manager.etl.schedule.initial-delay-ms:10000}")
    public void scheduledScan() {
        if (gate != null && !gate.isReady()) { return; }
        try {
            scanOnce();
        } catch (RuntimeException failure) {
            // Never log exception messages: they can contain connection details or submitted JSON.
            LOG.warn("ETL schedule scan stopped; durable slots will be retried on the next scan");
        }
    }

    /**
     * One deterministic scan; exposed for focused DST/misfire tests. EXP-12B inserts the dependency
     * step between planning and triggering so a slot released here fires in the same scan.
     */
    public void scanOnce() {
        final Instant now = clock.instant();
        final Set<String> dependent = store.dependentScheduleIds();
        for (EtlScheduleStore.ScheduleRecord schedule : store.enabledSchedules()) {
            planSchedule(schedule, now, dependent.contains(schedule.id));
        }
        evaluateDependencies(now);
        triggerPending(now);
    }

    private void planSchedule(EtlScheduleStore.ScheduleRecord schedule, Instant now, boolean dependent) {
        final ZoneId zone;
        final CronExpression cron;
        try {
            zone = ZoneId.of(schedule.timezone);
            cron = CronExpression.parse(schedule.cronExpr);
        } catch (RuntimeException corrupt) {
            return;
        }
        Instant cursor = schedule.lastPlannedAt;
        if (cursor == null) { cursor = store.latestPlannedAt(schedule.id); }
        if (cursor == null) { cursor = schedule.createTime; }
        if (cursor == null) { return; }

        LocalDateTime probe = cursor.atZone(zone).toLocalDateTime();
        List<Occurrence> due = new ArrayList<>();
        LocalDateTime next = nextLocal(cron, probe);
        int guard = 0;
        while (next != null && guard++ < MAX_OCCURRENCES_PER_SCAN) {
            Occurrence occurrence = resolve(zone, next);
            if (occurrence.plannedAt.isAfter(now)) { break; }
            due.add(occurrence);
            probe = next;
            next = nextLocal(cron, probe);
        }
        if (due.isEmpty()) { return; }

        final Instant latest = due.get(due.size() - 1).plannedAt;
        final boolean misfire = due.get(0).plannedAt.plusSeconds(schedule.misfireGraceSeconds).isBefore(now);
        if (!misfire) {
            for (Occurrence occurrence : due) {
                insert(schedule, occurrence, occurrence.gap ? "SKIPPED_DST_GAP" : PENDING, dependent);
            }
        } else {
            List<Occurrence> regular = new ArrayList<>();
            for (Occurrence occurrence : due) {
                if (occurrence.gap) { insert(schedule, occurrence, "SKIPPED_DST_GAP", dependent); }
                else { regular.add(occurrence); }
            }
            if (!regular.isEmpty()) {
                if ("SKIP".equals(schedule.misfirePolicy)) {
                    insert(schedule, regular.get(regular.size() - 1), "SKIPPED_MISFIRE", dependent);
                } else if ("RUN_ONCE".equals(schedule.misfirePolicy)) {
                    insert(schedule, regular.get(regular.size() - 1), PENDING, dependent);
                } else {
                    int from = Math.max(0, regular.size() - schedule.maxCatchupSlots);
                    for (int index = from; index < regular.size(); index++) {
                        insert(schedule, regular.get(index), PENDING, dependent);
                    }
                }
            }
        }
        store.updateCursor(schedule.id, latest);
    }

    /**
     * The only change to 12A slot identity: a schedule that declares an upstream dependency starts
     * its slot in WAITING_DEPENDENCY, because pendingSlots would otherwise fire it in this scan.
     */
    private EtlScheduleStore.InsertedSlot insert(EtlScheduleStore.ScheduleRecord schedule, Occurrence occurrence,
                                                String status, boolean dependent) {
        final String slotKey = schedule.id + (occurrence.gap ? ":LOCAL:" : ":") + (occurrence.gap
                ? occurrence.local.format(LOCAL) : occurrence.plannedAt.toString());
        final String effective = dependent && PENDING.equals(status) ? WAITING : status;
        return store.insertSlotCounted(schedule.id, slotKey, occurrence.plannedAt,
                occurrence.local.format(LOCAL), effective);
    }

    // ------------------------------------------------------------ dependency evaluation

    /**
     * Re-read both slot and graph under the same per-schedule lock as replacement and disable.
     * A review is not a reservation: the trigger queue must obtain its own fresh verdict below.
     */
    public void evaluateDependencies(Instant now) {
        List<EtlScheduleStore.SlotRecord> page = store.dependencySlots(MAX_PENDING_PER_SCAN);
        if (page.isEmpty()) { return; }
        Instant rank = store.nextReviewRank(now);
        for (EtlScheduleStore.SlotRecord hint : page) {
            store.withCurrentSlot(hint, (schedule, slot) -> review(schedule, slot, now, rank));
        }
    }

    private boolean review(EtlScheduleStore.ScheduleRecord schedule, EtlScheduleStore.SlotRecord slot,
                           Instant now, Instant rank) {
        if (PENDING.equals(slot.status) && slot.nextAttemptAt != null && slot.nextAttemptAt.isAfter(now)) {
            return false;
        }
        List<EtlScheduleStore.DependencyRecord> dependencies = store.upstreamDependencies(slot.scheduleId);
        if (dependencies.isEmpty() && !PENDING.equals(slot.status)) {
            // Old deployments could leave no-edge waiters. Surface them for a decision, never fire.
            store.markStatus(slot.id, slot.status, BLOCKED, EtlScheduleStore.PAUSED);
            return false;
        }
        String blocked = null;
        String waiting = null;
        for (EtlScheduleStore.DependencyRecord dependency : dependencies) {
            Verdict verdict = verdict(dependency, slot.plannedAt);
            if (verdict.passed) { continue; }
            if (verdict.blocked) {
                if (UNRESOLVED.equals(verdict.code) || blocked == null) { blocked = verdict.code; }
            } else if (waiting == null) {
                waiting = verdict.code;
            }
        }
        if (!schedule.enabled && !UNRESOLVED.equals(blocked)) {
            store.markStatus(slot.id, slot.status, "CANCELLED", null);
        } else if (blocked != null || waiting != null) {
            store.holdDependency(slot.id, blocked == null ? WAITING : BLOCKED,
                    blocked == null ? waiting : blocked, now, rank);
        } else {
            if (!PENDING.equals(slot.status)) { store.releaseDependency(slot.id, now); }
            return true;
        }
        return false;
    }

    private Verdict verdict(EtlScheduleStore.DependencyRecord dependency, Instant plannedAt) {
        EtlScheduleStore.SlotRecord upstream = store.upstreamSlot(dependency.upstreamScheduleId,
                plannedAt.plusSeconds(dependency.windowOffsetSeconds));
        if (upstream == null) { return Verdict.waiting("ETL_DEPENDENCY_MISSING"); }
        if (PENDING.equals(upstream.status) || WAITING.equals(upstream.status)
                || (TRIGGERED.equals(upstream.status) && blank(upstream.runId))) {
            return Verdict.waiting("ETL_DEPENDENCY_WAITING");
        }
        if (TRIGGERED.equals(upstream.status)) { return runFamilyVerdict(upstream.runId); }
        // BLOCKED, CANCELLED, FAILED, SKIPPED_* and any unknown persisted state fail closed.
        return Verdict.blocked("ETL_DEPENDENCY_UPSTREAM_BLOCKED");
    }

    /** Unknown takes precedence over success, including a successful sibling rerun. */
    private Verdict runFamilyVerdict(String runId) {
        EtlScheduleStore.RunFamily family = store.runFamily(runId);
        if (family.unresolved()) { return Verdict.blocked(UNRESOLVED); }
        if (!family.settled()) { return Verdict.waiting("ETL_DEPENDENCY_WAITING"); }
        if (family.statuses.contains("SUCCEEDED")) { return Verdict.passed(); }
        return Verdict.blocked("ETL_DEPENDENCY_UPSTREAM_NOT_SUCCEEDED");
    }

    private void triggerPending(Instant now) {
        List<EtlScheduleStore.SlotRecord> page = store.pendingSlots(MAX_PENDING_PER_SCAN);
        if (page.isEmpty()) { return; }
        Instant rank = store.nextReviewRank(now);
        for (EtlScheduleStore.SlotRecord hint : page) {
            store.withCurrentSlot(hint, (schedule, slot) -> {
                if (!PENDING.equals(slot.status) || !review(schedule, slot, now, rank)) { return; }
                admit(schedule, slot, now);
            });
        }
    }

    /** Keep the schedule lock across admission; only the independent INSERT transaction owns the slot CAS. */
    private void admit(EtlScheduleStore.ScheduleRecord schedule, EtlScheduleStore.SlotRecord slot, Instant now) {
        if ("SKIP".equals(schedule.overlapPolicy) && store.hasActiveRun(schedule.id)) {
            store.markStatus(slot.id, PENDING, "SKIPPED_OVERLAP", null);
            return;
        }
        String key = "sched:" + schedule.id + ":" + slot.slotKey;
        if (key.length() > 128) {
            store.markStatus(slot.id, PENDING, "FAILED", "ETL_SCHEDULE_INVALID");
            return;
        }
        if (store.hasAdmissionConflict(schedule, key)) {
            store.markStatus(slot.id, PENDING, BLOCKED, UNRESOLVED);
            LOG.warn("Schedule slot {} has an unbound request; automatic admission frozen", slot.id);
            return;
        }
        if (ADMISSION.get() != null) { throw error("ETL_SCHEDULE_SLOT_EXISTS", 409); }
        Admission admission = new Admission(schedule, slot, key, now);
        ADMISSION.set(admission);
        try {
            Map<String, Object> accepted = runs.createRun(schedule.createBy, schedule.flowId, schedule.versionId,
                    key, stripRetryPolicy(schedule.parameters));
            Object id = accepted == null ? null : accepted.get("id");
            if (admission.runId == null || !admission.runId.equals(id) || !store.isBound(slot, admission.runId)) {
                // A replay without a matching durable claim must never attach a manual or stale run.
                store.markStatus(slot.id, PENDING, BLOCKED, UNRESOLVED);
            }
        } catch (EtlFlowException failure) {
            boolean retryable = RETRYABLE.contains(failure.getCode());
            int attempts = slot.attempts + 1;
            EtlRetryPolicy customPolicy = extractRetryPolicy(schedule.parameters);
            if (customPolicy != null ? customPolicy.shouldRetry(attempts, retryable) : retryable) {
                long delay = customPolicy == null ? backoffSeconds(attempts)
                        : Math.max(1L, customPolicy.computeDelayMs(attempts) / 1000L);
                store.markRetry(slot.id, failure.getCode(), now.plusSeconds(delay));
            } else {
                store.markStatus(slot.id, PENDING, "FAILED", failure.getCode());
            }
        } catch (RuntimeException failure) {
            store.markStatus(slot.id, PENDING, "FAILED", "ETL_SCHEDULE_TRIGGER_FAILED");
        } finally {
            ADMISSION.remove();
        }
    }

    /** Operation identity is derived from the synchronous trusted caller, never a public key prefix. */
    public static String runOperation(String flowId, String versionId, long actorId, String idempotencyKey) {
        Admission scope = ADMISSION.get();
        if (scope == null) { return "CREATE_RUN:" + flowId; }
        if (!scope.matches(flowId, versionId) || scope.schedule.createBy != actorId
                || !scope.key.equals(idempotencyKey)) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        return "SCHEDULE_RUN:" + flowId;
    }

    /** Called by EtlFlowStore.insertRun before listener dispatch and commit. No nested transaction. */
    public static void bindScheduledRun(JdbcTemplate jdbc, String runId, String flowId, String versionId) {
        Admission scope = ADMISSION.get();
        if (scope == null) { return; }
        if (!scope.matches(flowId, versionId) || scope.runId != null || blank(runId)) {
            throw error("ETL_SCHEDULE_SLOT_EXISTS", 409);
        }
        EtlScheduleStore.bindTriggered(jdbc, scope.slot, runId, scope.now);
        scope.runId = runId;
    }

    private static final class Admission {
        final EtlScheduleStore.ScheduleRecord schedule;
        final EtlScheduleStore.SlotRecord slot;
        final String key;
        final Instant now;
        String runId;

        Admission(EtlScheduleStore.ScheduleRecord schedule, EtlScheduleStore.SlotRecord slot, String key, Instant now) {
            this.schedule = schedule;
            this.slot = slot;
            this.key = key;
            this.now = now;
        }

        boolean matches(String flowId, String versionId) {
            return schedule.flowId.equals(flowId) && schedule.versionId.equals(versionId);
        }
    }

    // ---------------------------------------------------------------------- backfill

    /**
     * Re-plans an explicit [from,to) range through the same cron/DST enumeration as planSchedule.
     * The slot unique key is the request identity: repeating or racing the same range creates
     * nothing, and no t_etl_request row is written (it could collide with CREATE_RUN:&lt;flow&gt;).
     */
    public Map<String, Object> backfill(long actorId, String scheduleId, String from, String to) {
        return backfill(actorId, scheduleId, from, to, false);
    }

    /**
     * R8-B13 (REQ-R8-19): Supports dryRun=true preview without inserting any slots into DB.
     */
    public Map<String, Object> backfill(long actorId, String scheduleId, String from, String to, boolean dryRun) {
        if (actorId < 1L) { throw error("ETL_AUTH_REQUIRED", 401); }
        final Instant start = explicitInstant(from);
        final Instant end = explicitInstant(to);
        final EtlScheduleStore.ScheduleRecord schedule = store.schedule(scheduleId);
        if (!start.isBefore(end)) { throw error("ETL_SCHEDULE_BACKFILL_RANGE", 400); }
        final Instant now = clock.instant();
        if (end.isAfter(now) || end.isAfter(start.plus(MAX_BACKFILL_SPAN))) {
            throw error("ETL_SCHEDULE_BACKFILL_RANGE", 400);
        }
        final ZoneId zone;
        final CronExpression cron;
        try {
            zone = ZoneId.of(schedule.timezone);
            cron = CronExpression.parse(schedule.cronExpr);
        } catch (RuntimeException corrupt) {
            throw error("ETL_SCHEDULE_INVALID", 422);
        }
        final List<Occurrence> occurrences = occurrencesBetween(cron, zone, start, end);
        if (occurrences.size() > MAX_BACKFILL_SLOTS) { throw error("ETL_SCHEDULE_SLOT_LIMIT", 422); }
        if (!schedule.enabled) { throw error("ETL_SCHEDULE_DISABLED", 409); }

        final boolean dependent = !store.upstreamDependencies(schedule.id).isEmpty();
        if (dryRun) {
            Set<String> existingKeys = store.existingSlotKeys(schedule.id, start, end);
            int skippedGap = 0;
            int existingCount = 0;
            int wouldCreate = 0;
            List<Map<String, Object>> previewSlots = new ArrayList<>();
            for (Occurrence occurrence : occurrences) {
                String slotKey = schedule.id + (occurrence.gap ? ":LOCAL:" : ":") + (occurrence.gap
                        ? occurrence.local.format(LOCAL) : occurrence.plannedAt.toString());
                boolean alreadyExists = existingKeys != null && existingKeys.contains(slotKey);
                if (occurrence.gap) {
                    skippedGap++;
                } else if (alreadyExists) {
                    existingCount++;
                } else {
                    wouldCreate++;
                }
                if (previewSlots.size() < MAX_REPORTED_SLOTS) {
                    String status = alreadyExists ? "EXISTING"
                            : (occurrence.gap ? "SKIPPED_DST_GAP" : (dependent ? WAITING : PENDING));
                    previewSlots.add(map("slotKey", slotKey,
                            "plannedAt", occurrence.plannedAt.toString(),
                            "localPlannedAt", occurrence.local.format(LOCAL),
                            "status", status));
                }
            }
            return map("scheduleId", schedule.id, "from", start.toString(), "to", end.toString(),
                    "dryRun", true, "considered", occurrences.size(), "created", 0,
                    "wouldCreate", wouldCreate, "existing", existingCount,
                    "skippedGap", skippedGap, "slots", previewSlots);
        }

        int created = 0;
        int existing = 0;
        int skippedGap = 0;
        List<Map<String, Object>> slots = new ArrayList<>();
        for (Occurrence occurrence : occurrences) {
            if (occurrence.gap) { skippedGap++; }
            EtlScheduleStore.InsertedSlot inserted = insert(schedule, occurrence,
                    occurrence.gap ? "SKIPPED_DST_GAP" : PENDING, dependent);
            if (inserted.created) { created++; } else { existing++; }
            if (inserted.slot != null && slots.size() < MAX_REPORTED_SLOTS) {
                slots.add(map("id", inserted.slot.id, "slotKey", inserted.slot.slotKey,
                        "plannedAt", inserted.slot.plannedAt.toString(),
                        "localPlannedAt", inserted.slot.localPlannedAt,
                        "status", inserted.slot.status));
            }
        }
        return map("scheduleId", schedule.id, "from", start.toString(), "to", end.toString(),
                "dryRun", false, "considered", occurrences.size(), "created", created, "existing", existing,
                "skippedGap", skippedGap, "slots", slots);
    }

    /** Explicit offset or Z is part of the request identity; a bare local string is not a range. */
    private static Instant explicitInstant(String value) {
        try {
            return OffsetDateTime.parse(value == null ? "" : value, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant();
        } catch (RuntimeException invalid) {
            throw error("ETL_SCHEDULE_BACKFILL_INVALID", 422);
        }
    }

    /** Bounded [from,to) enumeration; more than the slot budget returns one element over it. */
    private static List<Occurrence> occurrencesBetween(CronExpression cron, ZoneId zone, Instant from, Instant to) {
        List<Occurrence> occurrences = new ArrayList<>();
        LocalDateTime probe = from.atZone(zone).toLocalDateTime().minusSeconds(1L);
        LocalDateTime next = nextLocal(cron, probe);
        int guard = 0;
        while (next != null && guard++ <= MAX_BACKFILL_SLOTS + 1) {
            Occurrence occurrence = resolve(zone, next);
            if (!occurrence.plannedAt.isBefore(from)) {
                if (!occurrence.plannedAt.isBefore(to)) { break; }
                occurrences.add(occurrence);
                if (occurrences.size() > MAX_BACKFILL_SLOTS) { return occurrences; }
            }
            probe = next;
            next = nextLocal(cron, probe);
        }
        return occurrences;
    }

    private static final EtlRetryPolicy DEFAULT_SCHEDULE_RETRY_POLICY = new EtlRetryPolicy(
            EtlRetryPolicy.MAX_ALLOWED_RETRIES,
            EtlRetryPolicy.BackoffMode.EXPONENTIAL,
            5_000L,
            300_000L,
            true
    );

    private static final com.fasterxml.jackson.databind.ObjectMapper RETRY_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static com.fasterxml.jackson.databind.JsonNode stripRetryPolicy(
            com.fasterxml.jackson.databind.JsonNode parameters) {
        if (parameters == null || !parameters.isObject() || !parameters.has("retryPolicy")) {
            return parameters;
        }
        com.fasterxml.jackson.databind.node.ObjectNode copy =
                ((com.fasterxml.jackson.databind.node.ObjectNode) parameters).deepCopy();
        copy.remove("retryPolicy");
        return copy;
    }

    private static EtlRetryPolicy extractRetryPolicy(com.fasterxml.jackson.databind.JsonNode parameters) {
        if (parameters == null || !parameters.isObject()) {
            return null;
        }
        com.fasterxml.jackson.databind.JsonNode node = parameters.get("retryPolicy");
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String rawJson = node.asText("").trim();
            if (rawJson.isEmpty()) {
                return null;
            }
            try {
                node = RETRY_MAPPER.readTree(rawJson);
            } catch (Exception ignored) {
                return null;
            }
        }
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, Object> raw = new java.util.LinkedHashMap<>();
        if (node.has("maxRetries") && node.get("maxRetries").isNumber()) {
            raw.put("maxRetries", node.get("maxRetries").asInt());
        }
        if (node.has("backoffMode") && node.get("backoffMode").isTextual()) {
            raw.put("backoffMode", node.get("backoffMode").asText());
        }
        if (node.has("initialDelayMs") && node.get("initialDelayMs").isNumber()) {
            raw.put("initialDelayMs", node.get("initialDelayMs").asLong());
        }
        if (node.has("maxDelayMs") && node.get("maxDelayMs").isNumber()) {
            raw.put("maxDelayMs", node.get("maxDelayMs").asLong());
        }
        if (node.has("retryableOnly") && node.get("retryableOnly").isBoolean()) {
            raw.put("retryableOnly", node.get("retryableOnly").asBoolean());
        }
        try {
            return EtlRetryPolicy.fromMap(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static long backoffSeconds(int attempts) {
        return Math.max(1L, DEFAULT_SCHEDULE_RETRY_POLICY.computeDelayMs(attempts) / 1000L);
    }

    private static LocalDateTime nextLocal(CronExpression cron, LocalDateTime after) {
        java.time.ZonedDateTime next = cron.next(after.atZone(ZoneOffset.UTC));
        return next == null ? null : next.toLocalDateTime();
    }

    /**
     * Resolve a wall-clock occurrence in the schedule zone. Gap candidates are recorded as skipped;
     * overlap candidates execute only the earlier offset (the larger total-seconds offset).
     */
    private static Occurrence resolve(ZoneId zone, LocalDateTime local) {
        List<ZoneOffset> offsets = zone.getRules().getValidOffsets(local);
        if (offsets.isEmpty()) {
            return new Occurrence(local, local.atZone(zone).toInstant(), true);
        }
        ZoneOffset earlier = Collections.max(offsets, Comparator.comparingInt(ZoneOffset::getTotalSeconds));
        return new Occurrence(local, local.atOffset(earlier).toInstant(), false);
    }

    private static boolean blank(String value) { return value == null || value.isEmpty(); }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) { value.put((String) entries[i], entries[i + 1]); }
        return value;
    }

    private static final class Verdict {
        final boolean passed;
        final boolean blocked;
        final String code;

        private Verdict(boolean passed, boolean blocked, String code) {
            this.passed = passed;
            this.blocked = blocked;
            this.code = code;
        }

        static Verdict passed() { return new Verdict(true, false, null); }

        static Verdict waiting(String code) { return new Verdict(false, false, code); }

        static Verdict blocked(String code) { return new Verdict(false, true, code); }
    }

    private static final class Occurrence {
        final LocalDateTime local;
        final Instant plannedAt;
        final boolean gap;

        Occurrence(LocalDateTime local, Instant plannedAt, boolean gap) {
            this.local = local;
            this.plannedAt = plannedAt;
            this.gap = gap;
        }
    }
}
