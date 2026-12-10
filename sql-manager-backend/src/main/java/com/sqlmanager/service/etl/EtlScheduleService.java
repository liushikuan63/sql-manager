package com.sqlmanager.service.etl;

import com.sqlmanager.config.RuntimeExecutionGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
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

    /** One deterministic scan; exposed for focused DST/misfire tests. */
    public void scanOnce() {
        final Instant now = clock.instant();
        for (EtlScheduleStore.ScheduleRecord schedule : store.enabledSchedules()) {
            planSchedule(schedule, now);
        }
        triggerPending(now);
    }

    private void planSchedule(EtlScheduleStore.ScheduleRecord schedule, Instant now) {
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
            for (Occurrence occurrence : due) { insert(schedule, occurrence, occurrence.gap ? "SKIPPED_DST_GAP" : "PENDING"); }
        } else {
            List<Occurrence> regular = new ArrayList<>();
            for (Occurrence occurrence : due) {
                if (occurrence.gap) { insert(schedule, occurrence, "SKIPPED_DST_GAP"); }
                else { regular.add(occurrence); }
            }
            if (!regular.isEmpty()) {
                if ("SKIP".equals(schedule.misfirePolicy)) {
                    insert(schedule, regular.get(regular.size() - 1), "SKIPPED_MISFIRE");
                } else if ("RUN_ONCE".equals(schedule.misfirePolicy)) {
                    insert(schedule, regular.get(regular.size() - 1), "PENDING");
                } else {
                    int from = Math.max(0, regular.size() - schedule.maxCatchupSlots);
                    for (int index = from; index < regular.size(); index++) {
                        insert(schedule, regular.get(index), "PENDING");
                    }
                }
            }
        }
        store.updateCursor(schedule.id, latest);
    }

    private void insert(EtlScheduleStore.ScheduleRecord schedule, Occurrence occurrence, String status) {
        String slotKey = schedule.id + (occurrence.gap ? ":LOCAL:" : ":") + (occurrence.gap
                ? occurrence.local.format(LOCAL) : occurrence.plannedAt.toString());
        store.insertSlotIfAbsent(schedule.id, slotKey, occurrence.plannedAt,
                occurrence.local.format(LOCAL), status);
    }

    private void triggerPending(Instant now) {
        for (EtlScheduleStore.SlotRecord slot : store.pendingSlots(MAX_PENDING_PER_SCAN)) {
            final EtlScheduleStore.ScheduleRecord schedule;
            try {
                schedule = store.schedule(slot.scheduleId);
            } catch (EtlFlowException missing) {
                store.markStatus(slot.id, "FAILED", "ETL_SCHEDULE_NOT_FOUND");
                continue;
            }
            if (!schedule.enabled) {
                store.markStatus(slot.id, "CANCELLED", null);
                continue;
            }
            if ("SKIP".equals(schedule.overlapPolicy) && store.hasActiveRun(schedule.id)) {
                store.markStatus(slot.id, "SKIPPED_OVERLAP", null);
                continue;
            }
            String idempotencyKey = "sched:" + schedule.id + ":" + slot.slotKey;
            if (idempotencyKey.length() > 128) {
                store.markStatus(slot.id, "FAILED", "ETL_SCHEDULE_INVALID");
                continue;
            }
            try {
                Map<String, Object> accepted = runs.createRun(schedule.createBy, schedule.flowId, schedule.versionId,
                        idempotencyKey, schedule.parameters);
                Object runId = accepted == null ? null : accepted.get("id");
                if (!(runId instanceof String) || ((String) runId).isEmpty()) {
                    throw new EtlFlowException("ETL_SCHEDULE_TRIGGER_FAILED", 503);
                }
                store.markTriggered(slot.id, (String) runId);
            } catch (EtlFlowException failure) {
                if (RETRYABLE.contains(failure.getCode())) {
                    int attempts = slot.attempts + 1;
                    store.markRetry(slot.id, failure.getCode(), now.plusSeconds(backoffSeconds(attempts)));
                } else {
                    store.markStatus(slot.id, "FAILED", failure.getCode());
                }
            } catch (RuntimeException failure) {
                store.markStatus(slot.id, "FAILED", "ETL_SCHEDULE_TRIGGER_FAILED");
            }
        }
    }

    private static long backoffSeconds(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 6);
        return Math.min(300L, 5L << exponent);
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
