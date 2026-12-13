package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * EXP-12B dependency judgement over a real H2 schedule store and a fixed Clock. Runs are inserted as
 * durable facts because the judgement reads only t_etl_run.status and the rerun chain; the run state
 * machine itself is exercised by EtlFlowStoreTest.
 */
class EtlScheduleDependencyTest {
    private static final Instant WINDOW = Instant.parse("2026-12-10T10:00:00Z");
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
        ds.setURL("jdbc:h2:mem:etl-schedule-dependency-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), json, clock);
        runs = mock(EtlRunService.class);
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        AtomicInteger sequence = new AtomicInteger();
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Map<String, Object> accepted = new LinkedHashMap<>();
            accepted.put("id", "triggered-" + sequence.incrementAndGet());
            accepted.put("status", "QUEUED");
            return accepted;
        });
        service = new EtlScheduleService(store, runs, gate, clock);
    }

    @Test
    void t1CycleRejectionLeavesThePersistedTopologyUntouched() {
        ScheduleFixture a = schedule("cycle-a");
        ScheduleFixture b = schedule("cycle-b");
        ScheduleFixture c = schedule("cycle-c");
        store.replaceDependencies(7L, b.scheduleId, Collections.singletonList(a.scheduleId));
        store.replaceDependencies(7L, c.scheduleId, Collections.singletonList(b.scheduleId));
        assertEquals(2L, count("t_etl_schedule_dependency"));

        assertCode("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422,
                () -> store.replaceDependencies(7L, a.scheduleId, Collections.singletonList(b.scheduleId)));
        assertCode("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422,
                () -> store.replaceDependencies(7L, a.scheduleId, Collections.singletonList(a.scheduleId)));
        assertCode("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422,
                () -> store.replaceDependencies(7L, a.scheduleId, Collections.singletonList(c.scheduleId)));

        assertEquals(2L, count("t_etl_schedule_dependency"));
        assertEquals(Collections.emptyList(), store.dependencies(a.scheduleId).get("upstream"));
        assertEquals(Collections.singletonList(b.scheduleId), store.dependencies(a.scheduleId).get("downstream"));
        assertEquals(Collections.singletonList(a.scheduleId), store.dependencies(b.scheduleId).get("upstream"));
    }

    @Test
    void t1DependencySetsStayBoundedUniqueAndAddressable() {
        ScheduleFixture target = schedule("bounds");
        List<String> tooMany = new java.util.ArrayList<>();
        for (int index = 0; index < 33; index++) { tooMany.add(UUID.randomUUID().toString()); }
        assertCode("ETL_SCHEDULE_INVALID", 422, () -> store.replaceDependencies(7L, target.scheduleId, tooMany));
        assertCode("ETL_SCHEDULE_INVALID", 422,
                () -> store.replaceDependencies(7L, target.scheduleId, Collections.singletonList("not-a-uuid")));
        assertCode("ETL_SCHEDULE_INVALID", 422, () -> store.replaceDependencies(7L, target.scheduleId,
                Collections.singletonList(UUID.randomUUID().toString())));
        assertCode("ETL_SCHEDULE_NOT_FOUND", 404, () -> store.dependencies(UUID.randomUUID().toString()));
        assertEquals(0L, count("t_etl_schedule_dependency"));

        ScheduleFixture first = schedule("bounds-a");
        ScheduleFixture second = schedule("bounds-b");
        Map<String, Object> replaced = store.replaceDependencies(7L, target.scheduleId,
                Arrays.asList(first.scheduleId, second.scheduleId, first.scheduleId));
        @SuppressWarnings("unchecked")
        List<String> upstream = (List<String>) replaced.get("upstream");
        assertEquals(new java.util.HashSet<>(Arrays.asList(first.scheduleId, second.scheduleId)),
                new java.util.HashSet<>(upstream));
        assertEquals(2L, count("t_etl_schedule_dependency"));
    }

    @Test
    void t2UnresolvedUpstreamCommitBlocksForeverAndNeverTriggers() {
        ScheduleFixture upstream = schedule("unknown-upstream");
        ScheduleFixture downstream = schedule("unknown-downstream");
        String run = run(upstream, "COMMIT_OUTCOME_UNKNOWN");
        slot(upstream, WINDOW, "TRIGGERED", run);
        slot(downstream, WINDOW, "PENDING", null);
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));

        clock.set("2026-12-10T10:00:01Z");
        for (int round = 0; round < 10; round++) {
            service.scanOnce();
            Map<String, Object> held = slotRow(downstream.scheduleId);
            assertEquals("BLOCKED", held.get("STATUS"));
            assertEquals("ETL_DEPENDENCY_UNRESOLVED", held.get("LAST_ERROR"));
        }
        assertEquals(1L, count("t_etl_schedule_slot", downstream.scheduleId));
        verifyNoInteractions(runs);
    }

    @Test
    void t3OutOfOrderUpstreamCompletionTriggersDownstreamExactlyOnce() {
        outOfOrderCompletion(true);
    }

    @Test
    void t3ReverseUpstreamCompletionOrderAlsoTriggersExactlyOnce() {
        outOfOrderCompletion(false);
    }

    private void outOfOrderCompletion(boolean aFirst) {
        ScheduleFixture upstreamA = schedule("order-a-" + aFirst);
        ScheduleFixture upstreamB = schedule("order-b-" + aFirst);
        ScheduleFixture downstream = schedule("order-c-" + aFirst);
        String runA = run(upstreamA, "RUNNING");
        String runB = run(upstreamB, "RUNNING");
        slot(upstreamA, WINDOW, "TRIGGERED", runA);
        slot(upstreamB, WINDOW, "TRIGGERED", runB);
        slot(downstream, WINDOW, "PENDING", null);
        store.replaceDependencies(7L, downstream.scheduleId,
                Arrays.asList(upstreamA.scheduleId, upstreamB.scheduleId));

        clock.set("2026-12-10T10:00:01Z");
        service.evaluateDependencies(clock.instant());
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("ETL_DEPENDENCY_WAITING", slotRow(downstream.scheduleId).get("LAST_ERROR"));

        succeeded(aFirst ? runA : runB);
        service.evaluateDependencies(clock.instant());
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"),
                "one finished upstream must not release a two-upstream slot");
        succeeded(aFirst ? runB : runA);
        service.evaluateDependencies(clock.instant());
        Map<String, Object> released = slotRow(downstream.scheduleId);
        assertEquals("PENDING", released.get("STATUS"));
        assertNull(released.get("LAST_ERROR"));
        verify(runs, never()).createRun(anyLong(), anyString(), anyString(), anyString(), any());

        service.scanOnce();
        assertEquals("TRIGGERED", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals(1L, count("t_etl_schedule_slot", downstream.scheduleId));
        verify(runs, times(1)).createRun(eq(7L), eq(downstream.flowId), eq(downstream.versionId),
                eq("sched:" + downstream.scheduleId + ":" + downstream.scheduleId + ":2026-12-10T10:00:00Z"), isNull());
    }

    @Test
    void t9ManualRunWithoutSlotBindingNeverReleasesTheDownstream() {
        ScheduleFixture upstream = schedule("manual-upstream");
        ScheduleFixture downstream = schedule("manual-downstream");
        run(upstream, "SUCCEEDED");
        slot(downstream, WINDOW, "PENDING", null);
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));

        clock.set("2026-12-10T10:00:01Z");
        service.evaluateDependencies(clock.instant());
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("ETL_DEPENDENCY_MISSING", slotRow(downstream.scheduleId).get("LAST_ERROR"));
        service.scanOnce();
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals(1L, count("t_etl_schedule_slot", downstream.scheduleId));
        verify(runs, never()).createRun(anyLong(), eq(downstream.flowId), anyString(), anyString(), any());
    }

    private void succeeded(String runId) {
        jdbc.update("UPDATE t_etl_run SET status='SUCCEEDED' WHERE id=?", runId);
    }

    @Test
    void upstreamSlotAndRunStatesMapToTheDocumentedVerdicts() {
        ScheduleFixture upstream = schedule("verdict-upstream");
        ScheduleFixture downstream = schedule("verdict-downstream");
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));
        clock.set("2026-12-10T10:00:01Z");

        // No upstream slot row at the required instant.
        slot(downstream, WINDOW, "PENDING", null);
        service.evaluateDependencies(clock.instant());
        assertEquals("ETL_DEPENDENCY_MISSING", slotRow(downstream.scheduleId).get("LAST_ERROR"));

        // A planned-but-not-yet-started upstream slot keeps waiting.
        jdbc.update("UPDATE t_etl_schedule_slot SET status='PENDING',last_error=NULL WHERE schedule_id=?",
                downstream.scheduleId);
        slot(upstream, WINDOW, "PENDING", null);
        service.evaluateDependencies(clock.instant());
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("ETL_DEPENDENCY_WAITING", slotRow(downstream.scheduleId).get("LAST_ERROR"));

        // A failed upstream run is a re-evaluable block, not a wait.
        jdbc.update("UPDATE t_etl_schedule_slot SET status='TRIGGERED',run_id=? WHERE schedule_id=?",
                run(upstream, "FAILED"), upstream.scheduleId);
        service.evaluateDependencies(clock.instant());
        assertEquals("BLOCKED", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("ETL_DEPENDENCY_UPSTREAM_NOT_SUCCEEDED", slotRow(downstream.scheduleId).get("LAST_ERROR"));

        // A skipped upstream slot is a blocked upstream, and is still re-evaluated next scan.
        jdbc.update("UPDATE t_etl_schedule_slot SET status='SKIPPED_DST_GAP',run_id=NULL WHERE schedule_id=?",
                upstream.scheduleId);
        service.evaluateDependencies(clock.instant());
        assertEquals("BLOCKED", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("ETL_DEPENDENCY_UPSTREAM_BLOCKED", slotRow(downstream.scheduleId).get("LAST_ERROR"));

        // A rerun of the same root rescues the block without a rerun rebinding the slot.
        upstreamRerunSucceeded(upstream, downstream);
    }

    private void upstreamRerunSucceeded(ScheduleFixture upstream, ScheduleFixture downstream) {
        String root = run(upstream, "FAILED");
        String rerun = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                        + "parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                rerun, upstream.flowId, upstream.versionId, 1L, 1, repeat('c'), null, null, "SUCCEEDED", 1L, 7L, now, now);
        jdbc.update("INSERT INTO t_etl_run_rerun (run_id,rerun_of_run_id,original_version_id,original_snapshot_hash,"
                        + "original_parameters_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?)",
                rerun, root, upstream.versionId, repeat('c'), null, 7L, now);
        jdbc.update("UPDATE t_etl_schedule_slot SET status='TRIGGERED',run_id=? WHERE schedule_id=?",
                root, upstream.scheduleId);

        service.evaluateDependencies(clock.instant());
        Map<String, Object> released = slotRow(downstream.scheduleId);
        assertEquals("PENDING", released.get("STATUS"), "a successful rerun of the root must rescue the block");
        assertNull(released.get("LAST_ERROR"));
    }

    @Test
    void aSecondGenerationRerunBelongsToTheSameFamilyAndRescuesTheBlock() {
        ScheduleFixture upstream = schedule("deep-rerun-upstream");
        ScheduleFixture downstream = schedule("deep-rerun-downstream");
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));
        clock.set("2026-12-10T10:00:01Z");

        String root = run(upstream, "FAILED");
        String first = rerunRun(upstream, root, "FAILED");
        String second = rerunRun(upstream, first, "SUCCEEDED");
        slot(upstream, WINDOW, "TRIGGERED", second);
        slot(downstream, WINDOW, "WAITING_DEPENDENCY", null);

        service.evaluateDependencies(clock.instant());

        Map<String, Object> released = slotRow(downstream.scheduleId);
        assertEquals("PENDING", released.get("STATUS"),
                "a rerun of a rerun is still the same run family and must release the downstream");
        assertNull(released.get("LAST_ERROR"));
        verify(runs, never()).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    private String rerunRun(ScheduleFixture fixture, String originalRunId, String status) {
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                        + "parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, fixture.flowId, fixture.versionId, 1L, 1, repeat('c'), null, null, status, 1L, 7L, now, now);
        jdbc.update("INSERT INTO t_etl_run_rerun (run_id,rerun_of_run_id,original_version_id,original_snapshot_hash,"
                        + "original_parameters_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?)",
                id, originalRunId, fixture.versionId, repeat('c'), null, 7L, now);
        return id;
    }

    @Test
    void dependencySlotStartsWaitingAndTheDisablePathCancelsIt() {
        ScheduleFixture upstream = schedule("initial-upstream");
        ScheduleFixture downstream = schedule("initial-downstream");
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));

        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals("WAITING_DEPENDENCY", slotRow(downstream.scheduleId).get("STATUS"));
        assertEquals("TRIGGERED", slotRow(upstream.scheduleId).get("STATUS"));
        verify(runs, times(1)).createRun(eq(7L), eq(upstream.flowId), eq(upstream.versionId), anyString(), isNull());

        store.setEnabled(downstream.scheduleId, false);
        clock.set("2026-12-10T10:00:06Z");
        service.evaluateDependencies(clock.instant());
        assertEquals("CANCELLED", slotRow(downstream.scheduleId).get("STATUS"));
    }

    // ------------------------------------------------------------------------ fixtures

    private ScheduleFixture schedule(String name) {
        String flow = flow(name);
        String definition = "{\"protocolVersion\":1,\"nodes\":[]}";
        String version = version(flow, definition);
        @SuppressWarnings("unchecked")
        Map<String, Object> created = store.create(7L, name, flow, version, "0 0 10 * * *", "UTC", null,
                "SKIP", 60L, 10, "ALLOW", true);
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

    private String version(String flow, String definitionJson) {
        String id = UUID.randomUUID().toString();
        String snapshotJson = "{\"protocolVersion\":1,\"definition\":" + definitionJson + "}";
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,"
                        + "snapshot_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                id, flow, 1L, 1L, 1, snapshotJson, repeat('b'), 7L, Timestamp.from(clock.instant()));
        return id;
    }

    private String run(ScheduleFixture fixture, String status) {
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                        + "parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, fixture.flowId, fixture.versionId, 1L, 1, repeat('c'), null, null, status, 1L, 7L, now, now);
        return id;
    }

    private void slot(ScheduleFixture fixture, Instant plannedAt, String status, String runId) {
        EtlScheduleStore.SlotRecord record = store.insertSlotIfAbsent(fixture.scheduleId,
                fixture.scheduleId + ":" + plannedAt, plannedAt,
                plannedAt.atZone(ZoneOffset.UTC).toLocalDateTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                status);
        if (runId != null) {
            jdbc.update("UPDATE t_etl_schedule_slot SET run_id=? WHERE id=?", runId, record.id);
        }
    }

    private Map<String, Object> slotRow(String scheduleId) {
        return jdbc.queryForMap("SELECT * FROM t_etl_schedule_slot WHERE schedule_id=?", scheduleId);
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

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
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
