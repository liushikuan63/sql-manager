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
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Map<String, Object> accepted = new LinkedHashMap<>();
            // A subsequent dependency scan (also on disable) reads the bound UUID and its run family.
            ScheduleFixture fixture = new ScheduleFixture(null, invocation.getArgument(1), invocation.getArgument(2));
            accepted.put("id", run(fixture, "QUEUED"));
            accepted.put("status", "QUEUED");
            EtlScheduleService.bindScheduledRun(jdbc, (String) accepted.get("id"),
                    invocation.getArgument(1), invocation.getArgument(2));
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
        jdbc.update("UPDATE t_etl_schedule_slot SET status='PENDING',last_error=NULL,next_attempt_at=NULL WHERE schedule_id=?",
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

    @Test
    void ninthUnknownCannotBeDetachedByReleaseBeforeAnyScan() {
        ScheduleFixture upstream = schedule("detach-deep");
        ScheduleFixture target = schedule("detach-target");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String root = run(upstream, "FAILED");
        String eighth = rerunChain(upstream, root, 8, "FAILED");
        rerunRun(upstream, eighth, "COMMIT_OUTCOME_UNKNOWN");
        slot(upstream, WINDOW, "TRIGGERED", root);
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        slot(target, WINDOW.minusSeconds(1), "WAITING_DEPENDENCY", null);

        Map<String, Object> preview = store.dependencies(target.scheduleId);
        Map<String, Object> updated = store.replaceDependencies(7L, target.scheduleId, Collections.emptyList(),
                "RELEASE", (String) preview.get("dependencyVersion"));
        service.scanOnce();
        service.scanOnce();
        assertFrozen(target, WINDOW);
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(1)).status);
        assertEquals(1, ((Map<?, ?>) preview.get("impact")).get("frozen"));
        assertEquals(1, ((Map<?, ?>) updated.get("decision")).get("released"));
        assertEquals(1, ((Map<?, ?>) updated.get("decision")).get("frozen"));
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void deepBranchOverridesEarlierSuccessAndDoesNotStarveAnExactlyEightHopFamily() {
        ScheduleFixture upstream = schedule("branch-up");
        ScheduleFixture target = schedule("branch-target");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String root = run(upstream, "SUCCEEDED");
        rerunChain(upstream, root, 9, "COMMIT_OUTCOME_UNKNOWN");
        slot(upstream, WINDOW.minusSeconds(2), "TRIGGERED", root);
        slot(target, WINDOW.minusSeconds(2), "PENDING", null);

        String branchRoot = run(upstream, "FAILED");
        String fork = rerunRun(upstream, branchRoot, "FAILED");
        String shallow = rerunRun(upstream, fork, "SUCCEEDED");
        rerunChain(upstream, fork, 8, "PARTIALLY_COMMITTED");
        slot(upstream, WINDOW.minusSeconds(1), "TRIGGERED", shallow);
        slot(target, WINDOW.minusSeconds(1), "WAITING_DEPENDENCY", null);

        String ok = run(upstream, "FAILED");
        String eighth = rerunChain(upstream, ok, 8, "SUCCEEDED");
        rerunChain(upstream, ok, 6, "FAILED");
        slot(upstream, WINDOW, "TRIGGERED", eighth);
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        service.scanOnce();
        service.scanOnce();
        assertFrozen(target, WINDOW.minusSeconds(2));
        assertFrozen(target, WINDOW.minusSeconds(1));
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(eq(7L), eq(target.flowId), eq(target.versionId),
                eq("sched:" + target.scheduleId + ":" + target.scheduleId + ":" + WINDOW), isNull());
    }

    @Test
    void tooDeepAncestorAndMissingFamilyMemberOnlyFreezeTheirOwnSlotsEvenWithoutUnknownRows() {
        ScheduleFixture upstream = schedule("broken-up");
        ScheduleFixture target = schedule("broken-target");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String root = run(upstream, "SUCCEEDED");
        String ninth = rerunChain(upstream, root, 9, "FAILED");
        String orphan = rerunRun(upstream, UUID.randomUUID().toString(), "SUCCEEDED");
        slot(upstream, WINDOW.minusSeconds(2), "TRIGGERED", ninth);
        slot(upstream, WINDOW.minusSeconds(1), "TRIGGERED", orphan);
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));
        for (int i = 0; i < 3; i++) slot(target, WINDOW.minusSeconds(i), "WAITING_DEPENDENCY", null);
        Map<String, Object> preview = store.dependencies(target.scheduleId);
        service.scanOnce();
        assertEquals(2, ((Map<?, ?>) preview.get("impact")).get("frozen"));
        assertFrozen(target, WINDOW.minusSeconds(2));
        assertFrozen(target, WINDOW.minusSeconds(1));
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    private void assertFrozen(ScheduleFixture target, Instant at) {
        EtlScheduleStore.SlotRecord actual = store.upstreamSlot(target.scheduleId, at);
        assertEquals("BLOCKED", actual.status);
        assertEquals("ETL_DEPENDENCY_UNRESOLVED", actual.lastError);
        assertNull(actual.runId);
    }

    private String rerunChain(ScheduleFixture fixture, String parent, int length, String lastStatus) {
        for (int depth = 1; depth <= length; depth++) {
            parent = rerunRun(fixture, parent, depth == length ? lastStatus : "FAILED");
        }
        return parent;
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

    @Test
    void waiting201IsReviewedWithinTwoScansEvenAcrossRestartAndSameTimestamp() {
        ScheduleFixture upstream = schedule("waiting-201-up");
        ScheduleFixture downstream = schedule("waiting-201-down");
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));
        waitingPrefix(downstream);
        slot(downstream, WINDOW, "WAITING_DEPENDENCY", null);
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));

        service.scanOnce();
        EtlScheduleStore reopened = new EtlScheduleStore(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), json, clock);
        new EtlScheduleService(reopened, runs, null, clock).scanOnce();
        assertEquals("TRIGGERED", store.upstreamSlot(downstream.scheduleId, WINDOW).status);
        service.scanOnce();
        verify(runs, times(1)).createRun(eq(7L), eq(downstream.flowId), eq(downstream.versionId),
                eq("sched:" + downstream.scheduleId + ":" + downstream.scheduleId + ":" + WINDOW), isNull());
        assertEquals(200, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot WHERE schedule_id=?"
                + " AND status='WAITING_DEPENDENCY'", Integer.class, downstream.scheduleId));
    }

    @Test
    void planningAcrossASecondBoundaryStillReviewsTheReady201stSlotInTwoScans() {
        ScheduleFixture upstream = schedule("later-up");
        ScheduleFixture target = schedule("later-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        waitingPrefix(target);
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));
        EtlScheduleStore slowPlanner = spy(store);
        doAnswer(call -> {
            // scanOnce already sampled WINDOW, but planning and all inserts run two seconds later.
            clock.set(WINDOW.plusSeconds(2).toString());
            return call.callRealMethod();
        }).when(slowPlanner).enabledSchedules();
        new EtlScheduleService(slowPlanner, runs, null, clock).scanOnce();
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        assertEquals(Timestamp.from(WINDOW.plusSeconds(2)), jdbc.queryForObject("SELECT create_time FROM"
                + " t_etl_schedule_slot WHERE schedule_id=? AND planned_at_utc=?", Timestamp.class,
                target.scheduleId, Timestamp.from(WINDOW)));
        service.scanOnce();
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(anyLong(), eq(target.flowId), anyString(), anyString(), any());
    }

    @Test
    void anOrphanDoesNotAbortTheScanOrOccupyAWholePageAndOtherErrorsStillPropagate() {
        ScheduleFixture removed = schedule("orphan-removed");
        ScheduleFixture upstream = schedule("orphan-up");
        ScheduleFixture target = schedule("orphan-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        waitingPrefix(removed);
        EtlScheduleStore.SlotRecord stale = store.dependencySlots(1).get(0);
        assertEquals(removed.scheduleId, stale.scheduleId);
        String missing = UUID.randomUUID().toString();
        assertEquals(200, jdbc.update("UPDATE t_etl_schedule_slot SET schedule_id=? WHERE schedule_id=?",
                missing, removed.scheduleId));
        jdbc.update("UPDATE t_etl_schedule SET enabled=0 WHERE id=?", removed.scheduleId);
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        service.scanOnce();
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(anyLong(), eq(target.flowId), anyString(), anyString(), any());
        EtlScheduleStore.SlotRecord orphan = store.upstreamSlot(missing, WINDOW.minusSeconds(1));
        store.withCurrentSlot(orphan, (parent, slot) -> fail("an orphan cannot be admitted"));
        slot(target, WINDOW.minusSeconds(1), "WAITING_DEPENDENCY", null);
        EtlScheduleStore.SlotRecord present = store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(1));
        for (String code : Arrays.asList("ETL_SCHEDULE_NOT_FOUND", "ETL_SCHEDULE_STORE_UNAVAILABLE")) {
            int status = code.endsWith("NOT_FOUND") ? 404 : 503;
            assertCode(code, status, () -> store.withCurrentSlot(present, (parent, slot) -> {
                throw new EtlFlowException(code, status);
            }));
        }
    }

    @Test
    void pending201CannotBypassANewUpstreamOutsideTheReviewPage() {
        ScheduleFixture upstream = schedule("pending-201-up");
        ScheduleFixture downstream = schedule("pending-201-down");
        ScheduleFixture waiting = schedule("pending-201-prefix");
        store.replaceDependencies(7L, waiting.scheduleId, Collections.singletonList(upstream.scheduleId));
        waitingPrefix(waiting);
        slot(waiting, WINDOW, "SKIPPED_MISFIRE", null);
        slot(downstream, WINDOW, "PENDING", null);
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));
        String runId = run(upstream, "RUNNING");
        slot(upstream, WINDOW, "TRIGGERED", runId);
        assertEquals("PENDING", store.upstreamSlot(downstream.scheduleId, WINDOW).status);
        List<EtlScheduleStore.SlotRecord> page = store.dependencySlots(200);
        assertEquals(200, page.size());
        assertTrue(page.stream().allMatch(s -> waiting.scheduleId.equals(s.scheduleId)));
        assertEquals(downstream.scheduleId, store.pendingSlots(200).get(0).scheduleId);

        service.scanOnce();
        service.scanOnce();
        verifyNoInteractions(runs);
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(downstream.scheduleId, WINDOW).status);
        succeeded(runId);
        service.scanOnce();
        service.scanOnce();
        service.scanOnce();
        assertEquals("TRIGGERED", store.upstreamSlot(downstream.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(eq(7L), eq(downstream.flowId), eq(downstream.versionId), anyString(), isNull());
    }

    private void waitingPrefix(ScheduleFixture downstream) {
        clock.set(WINDOW.toString());
        for (int n = 200; n > 0; n--) {
            slot(downstream, WINDOW.minusSeconds(n), "WAITING_DEPENDENCY", null);
        }
    }

    @Test
    void removingTheLastDependencyPausesLegacySlotsAndAuditsTheDecision() {
        ScheduleFixture upstream = schedule("pause-up");
        ScheduleFixture downstream = schedule("pause-down");
        store.replaceDependencies(7L, downstream.scheduleId, Collections.singletonList(upstream.scheduleId));
        slot(downstream, WINDOW, "WAITING_DEPENDENCY", null);
        slot(downstream, WINDOW.minusSeconds(1), "PENDING", null);
        Map<String, Object> result = store.replaceDependencies(11L, downstream.scheduleId, Collections.emptyList());
        service.scanOnce();
        verifyNoInteractions(runs);
        assertEquals("ETL_DEPENDENCY_PAUSED", store.upstreamSlot(downstream.scheduleId, WINDOW).lastError);
        assertEquals("ETL_DEPENDENCY_PAUSED", store.upstreamSlot(downstream.scheduleId, WINDOW.minusSeconds(1)).lastError);
        assertEquals(2, ((Map<?, ?>) result.get("decision")).get("paused"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log WHERE target=?"
                + " AND action='ETL_SCHEDULE_DEPENDENCIES' AND user_id=11", Integer.class, downstream.scheduleId));
    }

    @Test
    void removalCannotPauseAwayAnInFlightCommitThenReleaseAfterItBecomesUnknown() {
        ScheduleFixture upstream = schedule("commit-up");
        ScheduleFixture target = schedule("commit-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String commit = run(upstream, "COMMITTING");
        slot(upstream, WINDOW, "TRIGGERED", commit);
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        String initial = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        EtlFlowException rejected = null;
        try {
            store.replaceDependencies(7L, target.scheduleId, Collections.emptyList(), "PAUSE", initial);
        } catch (EtlFlowException conflict) {
            rejected = conflict;
        }
        Map<String, Object> afterPause = store.dependencies(target.scheduleId);
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET status='COMMIT_OUTCOME_UNKNOWN' WHERE id=?", commit));
        Map<String, Object> refreshed = store.dependencies(target.scheduleId);
        Map<String, Object> release = store.replaceDependencies(7L, target.scheduleId, Collections.emptyList(),
                "RELEASE", (String) refreshed.get("dependencyVersion"));
        service.scanOnce();
        assertFrozen(target, WINDOW);
        verifyNoInteractions(runs);
        assertNotNull(rejected);
        assertEquals(409, rejected.getStatus());
        assertEquals("ETL_SCHEDULE_DEPENDENCY_STALE", rejected.getCode());
        assertEquals(initial, afterPause.get("dependencyVersion"));
        assertEquals(Collections.singletonList(upstream.scheduleId), afterPause.get("upstream"));
        assertEquals(1, ((Map<?, ?>) refreshed.get("impact")).get("frozen"));
        assertEquals(0, ((Map<?, ?>) release.get("decision")).get("released"));
        assertEquals(2L, count("t_operation_log"));
    }

    @Test
    void releaseRechecksTheRemovedEdgeAtWriteTimeAndOnlyForMatchingHistoricalWindows() {
        ScheduleFixture upstream = schedule("release-up");
        ScheduleFixture kept = schedule("release-kept");
        ScheduleFixture target = schedule("release-down");
        store.replaceDependencies(7L, target.scheduleId, Arrays.asList(upstream.scheduleId, kept.scheduleId));
        String root = run(upstream, "SUCCEEDED");
        slot(upstream, WINDOW, "TRIGGERED", root);
        slot(upstream, WINDOW.minusSeconds(1), "TRIGGERED", run(upstream, "COMMITTING"));
        slot(kept, WINDOW, "TRIGGERED", run(kept, "RUNNING"));
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        String preview = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        String rerun = rerunRun(upstream, root, "COMMITTING");
        List<String> keep = Collections.singletonList(kept.scheduleId);
        assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409, () -> store.replaceDependencies(7L,
                target.scheduleId, keep, "RELEASE", preview));
        assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409, () -> store.replaceDependencies(7L,
                target.scheduleId, keep));
        assertEquals(2, store.upstreamDependencies(target.scheduleId).size());
        assertEquals(1L, count("t_operation_log"));
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", rerun));
        Map<String, Object> result = store.replaceDependencies(7L, target.scheduleId, keep, "RELEASE",
                (String) store.dependencies(target.scheduleId).get("dependencyVersion"));
        assertEquals(1, ((Map<?, ?>) result.get("decision")).get("released"));
        service.scanOnce();
        verifyNoInteractions(runs);
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        succeeded(store.upstreamSlot(kept.scheduleId, WINDOW).runId);
        service.scanOnce();
        verify(runs, times(1)).createRun(anyLong(), eq(target.flowId), anyString(), anyString(), any());
    }

    @Test
    void removalSeesAConcurrentGrandchildLinkedUnderItsDirectParentLock() throws Exception {
        ScheduleFixture upstream = schedule("parent-lock-up");
        ScheduleFixture target = schedule("parent-lock-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String root = run(upstream, "SUCCEEDED");
        String parent = rerunRun(upstream, root, "FAILED");
        slot(upstream, WINDOW, "TRIGGERED", root);
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        String preview = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        CountDownLatch parentRead = new CountDownLatch(1);
        JdbcTemplate tracked = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                if (sql.startsWith("SELECT status FROM t_etl_run ") && Arrays.asList(args).contains(parent)) {
                    parentRead.countDown();
                }
                return super.query(sql, mapper, args);
            }
        };
        DataSourceTransactionManager manager = new DataSourceTransactionManager(jdbc.getDataSource());
        EtlScheduleStore editor = new EtlScheduleStore(tracked, manager, json, clock);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            // Follow createRerun's transaction contract: lock the direct parent and publish both
            // the child and its link in one commit, after the editor has reached that parent.
            Future<?> decision = new TransactionTemplate(manager).execute(tx -> {
                assertEquals(parent, jdbc.queryForObject("SELECT id FROM t_etl_run WHERE id=? FOR UPDATE",
                        String.class, parent));
                rerunRun(upstream, parent, "QUEUED");
                Future<?> pending = worker.submit(() -> assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409,
                        () -> editor.replaceDependencies(7L, target.scheduleId, Collections.emptyList(), "RELEASE", preview)));
                try {
                    assertTrue(parentRead.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return pending;
            });
            decision.get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
        assertEquals(1, store.upstreamDependencies(target.scheduleId).size());
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        assertEquals(1L, count("t_operation_log"));
        service.scanOnce();
        verifyNoInteractions(runs);
    }

    @Test
    void aSuccessfulRootWaitsForEveryRerunBeforeTriggeringAndAnUnknownStaysFrozen() {
        ScheduleFixture upstream = schedule("active-up");
        ScheduleFixture target = schedule("active-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        String root = run(upstream, "SUCCEEDED");
        String active = rerunRun(upstream, root, "QUEUED");
        String unknown = run(upstream, "SUCCEEDED");
        String committing = rerunRun(upstream, unknown, "COMMITTING");
        slot(upstream, WINDOW, "TRIGGERED", root);
        slot(upstream, WINDOW.minusSeconds(1), "TRIGGERED", unknown);
        slot(target, WINDOW, "PENDING", null);
        slot(target, WINDOW.minusSeconds(1), "WAITING_DEPENDENCY", null);
        for (String state : Arrays.asList("QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED")) {
            jdbc.update("UPDATE t_etl_run SET status=? WHERE id=?", state, active);
            service.scanOnce();
            verifyNoInteractions(runs);
            assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
            assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(1)).status);
        }
        jdbc.update("UPDATE t_etl_run SET status='CANCELLED' WHERE id=?", active);
        jdbc.update("UPDATE t_etl_run SET status='COMMIT_OUTCOME_UNKNOWN' WHERE id=?", committing);
        service.scanOnce();
        service.scanOnce();
        assertFrozen(target, WINDOW.minusSeconds(1));
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verify(runs, times(1)).createRun(anyLong(), eq(target.flowId), anyString(), anyString(), any());
    }

    @Test
    void releasingOnlyOneBatchIsVersionedAndNeverThawsAnUnknownEvenBeforeReview() throws Exception {
        ScheduleFixture upstream = schedule("bounded-up");
        ScheduleFixture target = schedule("bounded-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        for (int index = 0; index < 24; index++) {
            slot(target, WINDOW.minusSeconds(index), "WAITING_DEPENDENCY", null);
        }
        String root = run(upstream, "PARTIALLY_COMMITTED");
        rerunRun(upstream, root, "SUCCEEDED");
        slot(upstream, WINDOW.minusSeconds(23), "TRIGGERED", root);
        slot(upstream, WINDOW.minusSeconds(22), "TRIGGERED", run(upstream, "COMMIT_OUTCOME_UNKNOWN"));
        Map<String, Object> preview = store.dependencies(target.scheduleId);
        Map<?, ?> impact = (Map<?, ?>) preview.get("impact");
        assertEquals(22, impact.get("ordinary"));
        assertEquals(2, impact.get("frozen"));
        assertEquals(20, impact.get("releaseLimit"));
        String version = (String) preview.get("dependencyVersion");
        assertCode("ETL_SCHEDULE_INVALID", 422, () -> store.replaceDependencies(11L, target.scheduleId,
                Collections.emptyList(), "RELEASE", null));
        Map<String, Object> result = store.replaceDependencies(11L, target.scheduleId, Collections.emptyList(),
                "RELEASE", version);
        Map<?, ?> decision = (Map<?, ?>) result.get("decision");
        assertEquals(20, decision.get("released"));
        assertEquals(2, decision.get("paused"));
        assertEquals(2, decision.get("frozen"));
        assertEquals("ETL_DEPENDENCY_PAUSED", store.upstreamSlot(target.scheduleId, WINDOW).lastError);
        assertEquals("PENDING", store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(21)).status);
        assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409, () -> store.replaceDependencies(11L, target.scheduleId,
                Collections.emptyList(), "RELEASE", version));
        Map<String, Object> cancel = store.replaceDependencies(12L, target.scheduleId, Collections.emptyList(),
                "CANCEL", (String) result.get("dependencyVersion"));
        assertEquals(2, ((Map<?, ?>) cancel.get("decision")).get("cancelled"));
        assertEquals("CANCELLED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        JsonNode audit = json.readTree(jdbc.queryForObject("SELECT detail FROM t_operation_log WHERE user_id=11"
                + " AND action='ETL_SCHEDULE_DEPENDENCIES' AND target=?", String.class, target.scheduleId));
        assertEquals("RELEASE", audit.path("decision").path("action").asText());
        assertEquals(20, audit.path("decision").path("released").asInt());
        assertEquals(upstream.scheduleId, audit.path("previous").get(0).asText());
        assertEquals(0, audit.path("upstream").size());
        assertEquals(3L, count("t_operation_log"));
        service.scanOnce();
        service.scanOnce();
        verify(runs, times(20)).createRun(eq(7L), eq(target.flowId), eq(target.versionId), anyString(), isNull());
        for (int i : new int[]{22, 23}) {
            EtlScheduleStore.SlotRecord slot = store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(i));
            assertEquals("BLOCKED", slot.status);
            assertEquals("ETL_DEPENDENCY_UNRESOLVED", slot.lastError);
            assertNull(slot.runId);
        }
    }

    @Test
    void sameGraphAndNewSlotsInvalidateAnOldDecisionAndPartialReplacementStillChecksRemainingEdges() {
        ScheduleFixture first = schedule("partial-first");
        ScheduleFixture second = schedule("partial-second");
        ScheduleFixture target = schedule("partial-down");
        store.replaceDependencies(7L, target.scheduleId, Arrays.asList(first.scheduleId, second.scheduleId));
        String emptyPreview = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        List<String> keep = Collections.singletonList(second.scheduleId);
        assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409, () -> store.replaceDependencies(7L,
                target.scheduleId, keep, "CANCEL", emptyPreview));
        assertEquals(2, store.upstreamDependencies(target.scheduleId).size());
        Map<String, Object> paused = store.replaceDependencies(7L, target.scheduleId, keep);
        service.scanOnce();
        verifyNoInteractions(runs);
        assertEquals(1, ((Map<?, ?>) paused.get("impact")).get("paused"));
        store.setEnabled(target.scheduleId, false);
        assertCode("ETL_SCHEDULE_DISABLED", 409, () -> store.replaceDependencies(7L,
                target.scheduleId, keep, "RELEASE", (String) paused.get("dependencyVersion")));
        service.scanOnce();
        assertEquals("ETL_DEPENDENCY_PAUSED", store.upstreamSlot(target.scheduleId, WINDOW).lastError);
        store.setEnabled(target.scheduleId, true);
        store.replaceDependencies(7L, target.scheduleId, keep, "RELEASE",
                (String) store.dependencies(target.scheduleId).get("dependencyVersion"));
        service.scanOnce();
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        verifyNoInteractions(runs);
        slot(second, WINDOW, "TRIGGERED", run(second, "SUCCEEDED"));
        service.scanOnce();
        service.scanOnce();
        verify(runs, times(1)).createRun(eq(7L), eq(target.flowId), eq(target.versionId), anyString(), isNull());
    }

    @Test
    void alreadyReviewedPageCannotBypassRemovalAndLegacyOrphansNeedExplicitAuthorization() {
        ScheduleFixture upstream = schedule("hint-up");
        ScheduleFixture target = schedule("hint-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        service.evaluateDependencies(clock.instant());
        EtlScheduleStore.SlotRecord hint = store.pendingSlots(1).get(0);
        store.replaceDependencies(7L, target.scheduleId, Collections.emptyList());
        store.withCurrentSlot(hint, (schedule, slot) -> fail("stale page admitted a paused slot"));
        slot(target, WINDOW.minusSeconds(10), "BLOCKED", null);
        service.scanOnce();
        assertEquals(2, ((Map<?, ?>) store.dependencies(target.scheduleId).get("impact")).get("paused"));
        assertEquals("ETL_DEPENDENCY_PAUSED", store.upstreamSlot(target.scheduleId, WINDOW.minusSeconds(10)).lastError);
        verifyNoInteractions(runs);
    }

    @Test
    void concurrentScansOnlyAdmitOnceAndAnEditWithAnEarlierPreviewCannotReleaseOrCancel() throws Exception {
        ScheduleFixture upstream = schedule("race-up");
        ScheduleFixture target = schedule("race-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        slot(upstream, WINDOW, "TRIGGERED", run(upstream, "SUCCEEDED"));
        slot(target, WINDOW, "PENDING", null);
        String preview = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        CountDownLatch entering = new CountDownLatch(1);
        CountDownLatch allowInsert = new CountDownLatch(1);
        CountDownLatch competing = new CountDownLatch(2);
        doAnswer(call -> {
            entering.countDown();
            assertTrue(allowInsert.await(10, TimeUnit.SECONDS));
            String runId = run(target, "QUEUED");
            EtlScheduleService.bindScheduledRun(jdbc, runId, target.flowId, target.versionId);
            return Collections.singletonMap("id", runId);
        }).when(runs).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        ExecutorService workers = Executors.newFixedThreadPool(3);
        try {
            Future<?> first = workers.submit(service::scanOnce);
            assertTrue(entering.await(10, TimeUnit.SECONDS));
            Future<?> second = workers.submit(() -> { competing.countDown(); service.scanOnce(); });
            Future<?> replacement = workers.submit(() -> {
                competing.countDown();
                assertCode("ETL_SCHEDULE_DEPENDENCY_STALE", 409, () -> store.replaceDependencies(7L,
                        target.scheduleId, Collections.emptyList(), "CANCEL", preview));
            });
            assertTrue(competing.await(10, TimeUnit.SECONDS));
            allowInsert.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
            replacement.get(15, TimeUnit.SECONDS);
        } finally {
            allowInsert.countDown();
            workers.shutdownNow();
        }
        assertEquals("TRIGGERED", store.upstreamSlot(target.scheduleId, WINDOW).status);
        assertEquals(1, store.upstreamDependencies(target.scheduleId).size());
        verify(runs, times(1)).createRun(eq(7L), eq(target.flowId), eq(target.versionId), anyString(), isNull());
    }

    @Test
    void auditFailureRollsBackBothNewGraphAndSlotDecision() {
        ScheduleFixture upstream = schedule("audit-up");
        ScheduleFixture target = schedule("audit-down");
        store.replaceDependencies(7L, target.scheduleId, Collections.singletonList(upstream.scheduleId));
        slot(target, WINDOW, "WAITING_DEPENDENCY", null);
        String version = (String) store.dependencies(target.scheduleId).get("dependencyVersion");
        jdbc.execute("ALTER TABLE t_operation_log ADD CONSTRAINT reject_actor CHECK(user_id<>11)");
        assertCode("ETL_SCHEDULE_STORE_UNAVAILABLE", 503, () -> store.replaceDependencies(11L,
                target.scheduleId, Collections.emptyList(), "CANCEL", version));
        assertEquals("WAITING_DEPENDENCY", store.upstreamSlot(target.scheduleId, WINDOW).status);
        assertEquals(version, store.dependencies(target.scheduleId).get("dependencyVersion"));
        assertEquals(1L, count("t_operation_log"));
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
