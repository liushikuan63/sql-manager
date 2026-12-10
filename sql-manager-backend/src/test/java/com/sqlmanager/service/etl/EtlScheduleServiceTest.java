package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtlScheduleServiceTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private MutableClock clock;
    private JdbcTemplate jdbc;
    private EtlScheduleStore store;
    private EtlRunService runs;
    private RuntimeExecutionGate gate;
    private EtlScheduleService service;
    private final AtomicInteger runSequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        clock = new MutableClock("2026-12-10T09:00:00Z");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-schedule-service-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), json, clock);
        runs = mock(EtlRunService.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Map<String, Object> accepted = new LinkedHashMap<>();
            accepted.put("id", "run-" + runSequence.incrementAndGet());
            accepted.put("status", "QUEUED");
            return accepted;
        });
        service = new EtlScheduleService(store, runs, gate, clock);
    }

    @Test
    void normalCronCreatesOneSlotAndOneRun() {
        ScheduleFixture fixture = schedule("normal", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();

        assertEquals(1, count("t_etl_schedule_slot"));
        Map<String, Object> slot = jdbc.queryForMap("SELECT * FROM t_etl_schedule_slot");
        assertEquals("TRIGGERED", slot.get("STATUS"));
        assertEquals("run-1", slot.get("RUN_ID"));
        verify(runs, times(1)).createRun(eq(7L), eq(fixture.flowId), eq(fixture.versionId),
                eq("sched:" + fixture.scheduleId + ":" + fixture.scheduleId + ":2026-12-10T10:00:00Z"), isNull());
    }

    @Test
    void restartUsesDurableCursorAndNeverDuplicates() {
        ScheduleFixture fixture = schedule("restart", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        new EtlScheduleService(store, runs, gate, clock).scanOnce();
        new EtlScheduleService(store, runs, gate, clock).scanOnce();

        assertEquals(1, count("t_etl_schedule_slot"));
        verify(runs, times(1)).createRun(eq(7L), eq(fixture.flowId), eq(fixture.versionId), anyString(), isNull());
    }

    @Test
    void dstGapIsSkippedAndTheNextRealDayRuns() {
        clock.set("2026-03-08T00:00:00Z");
        ScheduleFixture fixture = schedule("gap", "0 30 2 * * *", "America/New_York", "SKIP", 10, null);
        clock.set("2026-03-08T12:00:00Z");
        service.scanOnce();

        assertEquals(1, count("t_etl_schedule_slot"));
        Map<String, Object> gap = jdbc.queryForMap("SELECT * FROM t_etl_schedule_slot");
        assertEquals("SKIPPED_DST_GAP", gap.get("STATUS"));
        assertEquals("2026-03-08T02:30:00", gap.get("LOCAL_PLANNED_AT"));
        assertEquals(0, runSequence.get());

        clock.set("2026-03-09T06:30:30Z");
        service.scanOnce();
        assertEquals(1, countWhereStatus("TRIGGERED"));
        verify(runs, times(1)).createRun(eq(7L), eq(fixture.flowId), eq(fixture.versionId), anyString(), isNull());
    }

    @Test
    void dstOverlapRunsOnlyTheEarlierOffsetOnce() {
        clock.set("2026-11-01T00:00:00Z");
        ScheduleFixture fixture = schedule("overlap", "0 30 1 * * *", "America/New_York", "SKIP", 10, null);
        clock.set("2026-11-01T05:30:30Z");
        service.scanOnce();

        assertEquals(1, count("t_etl_schedule_slot"));
        Map<String, Object> slot = jdbc.queryForMap("SELECT * FROM t_etl_schedule_slot");
        assertEquals("TRIGGERED", slot.get("STATUS"));
        assertEquals(Timestamp.from(Instant.parse("2026-11-01T05:30:00Z")), slot.get("PLANNED_AT_UTC"));

        clock.set("2026-11-01T06:30:30Z");
        service.scanOnce();
        assertEquals(1, count("t_etl_schedule_slot"));
        verify(runs, times(1)).createRun(eq(7L), eq(fixture.flowId), eq(fixture.versionId), anyString(), isNull());
    }

    @Test
    void misfireSkipRunOnceAndCatchUpUsePersistedLimits() {
        clock.set("2026-12-01T00:00:00Z");
        ScheduleFixture skip = schedule("skip", "0 0 0 * * *", "UTC", "SKIP", 10, null);
        ScheduleFixture once = schedule("once", "0 0 0 * * *", "UTC", "RUN_ONCE", 10, null);
        ScheduleFixture catchUp = schedule("catch", "0 0 0 * * *", "UTC", "CATCH_UP", 10, null);
        clock.set("2026-12-31T00:00:00Z");
        service.scanOnce();

        assertEquals(1, countWhere("schedule_id", skip.scheduleId, "SKIPPED_MISFIRE"));
        assertEquals(1, countWhere("schedule_id", once.scheduleId, "TRIGGERED"));
        assertEquals(10, countWhere("schedule_id", catchUp.scheduleId, "TRIGGERED"));
        verify(runs, times(11)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void disableBeforeTriggerCancelsPendingSlotWithoutCreatingRun() {
        ScheduleFixture fixture = schedule("disabled", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        store.insertSlotIfAbsent(fixture.scheduleId, fixture.scheduleId + ":2026-12-10T10:00:00Z",
                Instant.parse("2026-12-10T10:00:00Z"), "2026-12-10T10:00:00", "PENDING");
        store.setEnabled(fixture.scheduleId, false);
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();

        assertEquals(1, countWhere("schedule_id", fixture.scheduleId, "CANCELLED"));
        verifyNoInteractions(runs);
    }

    @Test
    void capacityAndRuntimeUnavailableAlsoStayPendingWithAttempts() {
        for (String code : new String[]{"ETL_WORKER_CAPACITY", "ETL_RUNTIME_UNAVAILABLE"}) {
            clock.set("2026-12-10T09:00:00Z");
            ScheduleFixture fixture = schedule("unavailable-" + code, "0 0 10 * * *", "UTC", "SKIP", 10, null);
            doThrow(new EtlFlowException(code, 503)).when(runs)
                    .createRun(anyLong(), anyString(), anyString(), anyString(), any());
            clock.set("2026-12-10T10:00:01Z");
            service.scanOnce();
            Map<String, Object> slot = jdbc.queryForMap(
                    "SELECT status,attempts,next_attempt_at,last_error FROM t_etl_schedule_slot WHERE schedule_id=?",
                    fixture.scheduleId);
            assertEquals("PENDING", slot.get("STATUS"));
            assertEquals(1, ((Number) slot.get("ATTEMPTS")).intValue());
            assertEquals(code, slot.get("LAST_ERROR"));
            assertNotNull(slot.get("NEXT_ATTEMPT_AT"));
        }
    }

    @Test
    void targetBusyKeepsPendingWithBackoffAndReusesTheSameKey() {
        ScheduleFixture fixture = schedule("busy", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new EtlFlowException("ETL_TARGET_BUSY", 409));
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();

        Map<String, Object> pending = jdbc.queryForMap("SELECT * FROM t_etl_schedule_slot");
        assertEquals("PENDING", pending.get("STATUS"));
        assertEquals(1, ((Number) pending.get("ATTEMPTS")).intValue());
        assertNotNull(pending.get("NEXT_ATTEMPT_AT"));
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());

        service.scanOnce();
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());

        doReturn(map("id", "run-busy", "status", "QUEUED"))
                .when(runs).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:06Z");
        service.scanOnce();
        assertEquals(1, countWhere("schedule_id", fixture.scheduleId, "TRIGGERED"));
        verify(runs, times(2)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void fixedVersionAndParametersArePassedAfterANewVersionIsPublished() {
        clock.set("2026-12-10T09:00:00Z");
        ScheduleFixture fixture = schedule("fixed", "0 0 10 * * *", "UTC", "SKIP", 10,
                json.createObjectNode().put("window", "2026-12-01"));
        version(fixture.flowId, 2, 2, "{\"protocolVersion\":1,\"nodes\":[]}");
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();

        ArgumentCaptor<JsonNode> parameters = ArgumentCaptor.forClass(JsonNode.class);
        verify(runs).createRun(eq(7L), eq(fixture.flowId), eq(fixture.versionId), anyString(), parameters.capture());
        assertEquals("2026-12-01", parameters.getValue().path("window").asText());
    }

    private ScheduleFixture schedule(String name, String cron, String zone, String policy, int maxCatchUp,
                                     JsonNode overrides) {
        String flow = flow(name);
        String definition = overrides == null
                ? "{\"protocolVersion\":1,\"nodes\":[]}"
                : "{\"protocolVersion\":1,\"nodes\":[],\"parameters\":[{\"name\":\"window\",\"type\":\"STRING\",\"required\":true}]}";
        String version = version(flow, 1, 1, definition);
        @SuppressWarnings("unchecked")
        Map<String, Object> created = store.create(7L, name, flow, version, cron, zone, overrides, policy, 60,
                maxCatchUp, "ALLOW", true);
        return new ScheduleFixture(String.valueOf(created.get("id")), flow, version);
    }

    private String flow(String name) {
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                        + "create_by,update_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, name, "", 1L, "{\"protocolVersion\":1,\"nodes\":[]}", repeat('a'), 7L, 7L, now, now);
        return id;
    }

    private String version(String flow, long versionNo, long draftRevision, String definitionJson) {
        String id = UUID.randomUUID().toString();
        String snapshotJson = "{\"protocolVersion\":1,\"definition\":" + definitionJson + "}";
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,"
                        + "snapshot_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                id, flow, versionNo, draftRevision, 1, snapshotJson, repeat('b'), 7L, Timestamp.from(clock.instant()));
        return id;
    }

    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private long countWhereStatus(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot WHERE status=?", Long.class, status);
    }

    private long countWhere(String column, String value, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot WHERE " + column + "=? AND status=?",
                Long.class, value, status);
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        java.util.Arrays.fill(text, value);
        return new String(text);
    }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) { result.put((String) entries[index], entries[index + 1]); }
        return result;
    }

    private static final class ScheduleFixture {
        final String scheduleId;
        final String flowId;
        final String versionId;

        ScheduleFixture(String scheduleId, String flowId, String versionId) {
            this.scheduleId = scheduleId;
            this.flowId = flowId;
            this.versionId = versionId;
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
