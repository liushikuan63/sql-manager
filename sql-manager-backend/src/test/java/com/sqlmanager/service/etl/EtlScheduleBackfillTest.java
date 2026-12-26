package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** EXP-12B backfill: explicit ranges, DST, idempotency and the documented validation order. */
class EtlScheduleBackfillTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private MutableClock clock;
    private JdbcTemplate jdbc;
    private EtlScheduleStore store;
    private EtlRunService runs;
    private EtlScheduleService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock("2026-12-10T09:00:00Z");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-schedule-backfill-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), json, clock);
        runs = mock(EtlRunService.class);
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        service = new EtlScheduleService(store, runs, gate, clock);
    }

    @Test
    void t4RepeatedAndConcurrentBackfillIsIdempotentAndWritesNoRequestRow() throws Exception {
        String schedule = schedule("backfill-idempotent", "0 0 2 * * *", "UTC");
        Map<String, Object> first = service.backfill(7L, schedule,
                "2026-11-01T00:00:00Z", "2026-11-05T00:00:00Z");
        assertEquals(4, first.get("considered"));
        assertEquals(4, first.get("created"));
        assertEquals(0, first.get("existing"));
        assertEquals(0, first.get("skippedGap"));
        assertEquals(4, ((List<?>) first.get("slots")).size());
        assertEquals(4L, count("t_etl_schedule_slot"));

        Map<String, Object> second = service.backfill(7L, schedule,
                "2026-11-01T00:00:00Z", "2026-11-05T00:00:00Z");
        assertEquals(4, second.get("considered"));
        assertEquals(0, second.get("created"));
        assertEquals(4, second.get("existing"));
        assertEquals(4L, count("t_etl_schedule_slot"));

        String concurrent = schedule("backfill-concurrent", "0 0 2 * * *", "UTC");
        List<Map<String, Object>> results = concurrently(
                () -> service.backfill(7L, concurrent, "2026-10-01T00:00:00Z", "2026-10-06T00:00:00Z"),
                () -> service.backfill(7L, concurrent, "2026-10-01T00:00:00Z", "2026-10-06T00:00:00Z"));
        int created = 0;
        int existing = 0;
        for (Map<String, Object> result : results) {
            created += (Integer) result.get("created");
            existing += (Integer) result.get("existing");
        }
        assertEquals(5, created, "the five occurrences must be created exactly once in total");
        assertEquals(5, existing);
        assertEquals(5L, count("t_etl_schedule_slot", concurrent));
        assertEquals(0L, count("t_etl_request"));
        verifyNoInteractions(runs);
    }

    @Test
    void t5ValidationOrderIsRangeThenSlotLimitThenDisabled() {
        String schedule = schedule("backfill-validation", "0 0 2 * * *", "UTC");
        assertCode("ETL_SCHEDULE_BACKFILL_RANGE", 400, () -> service.backfill(7L, schedule,
                "2026-11-02T00:00:00Z", "2026-11-01T00:00:00Z"));
        assertCode("ETL_SCHEDULE_BACKFILL_RANGE", 400, () -> service.backfill(7L, schedule,
                "2026-11-01T00:00:00Z", "2026-11-01T00:00:00Z"));
        assertCode("ETL_SCHEDULE_BACKFILL_RANGE", 400, () -> service.backfill(7L, schedule,
                "2026-11-01T00:00:00Z", "2026-12-11T00:00:00Z"));
        assertCode("ETL_SCHEDULE_BACKFILL_RANGE", 400, () -> service.backfill(7L, schedule,
                "2025-01-01T00:00:00Z", "2026-11-01T00:00:00Z"));
        assertCode("ETL_SCHEDULE_BACKFILL_INVALID", 422, () -> service.backfill(7L, schedule,
                "2026-11-01T00:00:00", "2026-11-02T00:00:00Z"));
        assertCode("ETL_SCHEDULE_BACKFILL_INVALID", 422, () -> service.backfill(7L, schedule,
                null, "2026-11-02T00:00:00Z"));

        String minutely = schedule("backfill-limit", "0 * * * * *", "UTC");
        assertCode("ETL_SCHEDULE_SLOT_LIMIT", 422, () -> service.backfill(7L, minutely,
                "2026-11-01T00:00:00Z", "2026-11-03T00:00:00Z"));
        assertEquals(0L, count("t_etl_schedule_slot", minutely));

        store.setEnabled(schedule, false);
        assertCode("ETL_SCHEDULE_DISABLED", 409, () -> service.backfill(7L, schedule,
                "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"));
        assertCode("ETL_SCHEDULE_NOT_FOUND", 404, () -> service.backfill(7L, UUID.randomUUID().toString(),
                "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"));
        assertEquals(0L, count("t_etl_schedule_slot"));
    }

    @Test
    void t6DstGapIsSkippedAndOverlapUsesTheEarlierOffset() {
        String gap = schedule("backfill-gap", "0 30 2 * * *", "America/New_York");
        String from = "2026-03-07T00:00:00Z";
        String to = "2026-03-10T00:00:00Z";
        Map<String, Object> preview = service.backfill(7L, gap, from, to, true);
        assertEquals(3, preview.get("wouldCreate"));
        assertEquals(0, preview.get("existing"));
        assertEquals(1, preview.get("skippedGap"));
        assertEquals(0L, count("t_etl_schedule_slot", gap));

        Map<String, Object> gapResult = service.backfill(7L, gap, from, to);
        assertEquals(3, gapResult.get("considered"));
        assertEquals(3, gapResult.get("created"));
        assertEquals(1, gapResult.get("skippedGap"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot"
                + " WHERE schedule_id=? AND status='SKIPPED_DST_GAP'", Long.class, gap));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot"
                + " WHERE schedule_id=? AND status='PENDING' AND local_planned_at='2026-03-07T02:30:00'",
                Long.class, gap));
        Map<String, Object> repeated = service.backfill(7L, gap, from, to, true);
        assertEquals(0, repeated.get("wouldCreate"));
        assertEquals(3, repeated.get("existing"));
        assertEquals(1, repeated.get("skippedGap"));
        assertEquals(3L, count("t_etl_schedule_slot", gap));
        verifyNoInteractions(runs);

        String overlap = schedule("backfill-overlap", "0 30 1 * * *", "America/New_York");
        Map<String, Object> overlapResult = service.backfill(7L, overlap,
                "2026-11-01T04:00:00Z", "2026-11-01T12:00:00Z");
        assertEquals(1, overlapResult.get("considered"));
        assertEquals(1, overlapResult.get("created"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slots = (List<Map<String, Object>>) overlapResult.get("slots");
        assertEquals("2026-11-01T05:30:00Z", slots.get(0).get("plannedAt"));
        assertEquals(1L, count("t_etl_schedule_slot", overlap));
    }

    @Test
    void dependentBackfillStartsWaitingAndTheScanThenTriggersOnlyTheUpstream() {
        String upstream = schedule("backfill-upstream", "0 0 2 * * *", "UTC");
        String downstream = schedule("backfill-downstream", "0 0 2 * * *", "UTC");
        store.replaceDependencies(7L, downstream, Collections.singletonList(upstream));

        Map<String, Object> result = service.backfill(7L, downstream,
                "2026-11-01T00:00:00Z", "2026-11-03T00:00:00Z");
        assertEquals(2, result.get("created"));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot"
                + " WHERE schedule_id=? AND status='WAITING_DEPENDENCY'", Long.class, downstream));
        verifyNoInteractions(runs);

        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any()))
                .thenReturn(map("id", "upstream-run", "status", "QUEUED"));
        clock.set("2026-11-03T00:00:01Z");
        service.scanOnce();
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot"
                + " WHERE schedule_id=? AND status='WAITING_DEPENDENCY'", Long.class, downstream));
        verifyNoInteractions(runs);
    }

    // ------------------------------------------------------------------------ fixtures

    private String schedule(String name, String cron, String zone) {
        String flow = flow(name);
        String version = version(flow);
        @SuppressWarnings("unchecked")
        Map<String, Object> created = store.create(7L, name, flow, version, cron, zone, null,
                "SKIP", 60L, 10, "ALLOW", true);
        return String.valueOf(created.get("id"));
    }

    private String flow(String name) {
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                        + "create_by,update_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, name, "", 1L, "{\"protocolVersion\":1,\"nodes\":[]}", repeat('a'), 7L, 7L, now, now);
        return id;
    }

    private String version(String flow) {
        String id = UUID.randomUUID().toString();
        String snapshotJson = "{\"protocolVersion\":1,\"definition\":{\"protocolVersion\":1,\"nodes\":[]}}";
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,"
                        + "snapshot_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                id, flow, 1L, 1L, 1, snapshotJson, repeat('b'), 7L, Timestamp.from(clock.instant()));
        return id;
    }

    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private long count(String table, String scheduleId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE schedule_id=?", Long.class, scheduleId);
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) { value.put((String) entries[i], entries[i + 1]); }
        return value;
    }

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }

    @SafeVarargs
    private static List<Map<String, Object>> concurrently(Callable<Map<String, Object>>... actions) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(actions.length);
        try {
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (Callable<Map<String, Object>> action : actions) { futures.add(executor.submit(action)); }
            List<Map<String, Object>> results = new ArrayList<>();
            for (Future<Map<String, Object>> future : futures) { results.add(future.get(30, java.util.concurrent.TimeUnit.SECONDS)); }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(String initial) { this.current = new AtomicReference<>(Instant.parse(initial)); }

        void set(String instant) { current.set(Instant.parse(instant)); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return current.get(); }
    }
}
