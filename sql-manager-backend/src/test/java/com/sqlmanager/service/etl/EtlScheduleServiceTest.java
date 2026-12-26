package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.controller.EtlScheduleController;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
            EtlScheduleService.bindScheduledRun(jdbc, (String) accepted.get("id"),
                    invocation.getArgument(1), invocation.getArgument(2));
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

        doAnswer(invocation -> {
            EtlScheduleService.bindScheduledRun(jdbc, "run-busy", fixture.flowId, fixture.versionId);
            return map("id", "run-busy", "status", "QUEUED");
        }).when(runs).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:06Z");
        service.scanOnce();
        assertEquals(1, countWhere("schedule_id", fixture.scheduleId, "TRIGGERED"));
        verify(runs, times(2)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void retryDelayStartsWhenAdmissionFailsEvenIfTheScanTookLongerThanTheBackoff() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[]}");
        body.putObject("retryPolicy").put("maxRetries", 1).put("initialDelayMs", 1500);
        postSchedule(body, 201);
        doAnswer(invocation -> {
            clock.set("2026-12-10T10:00:13.125Z");
            throw new EtlFlowException("ETL_WORKER_CAPACITY", 503);
        }).doThrow(new EtlFlowException("ETL_WORKER_CAPACITY", 503)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), anyString(), any());

        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals(Instant.parse("2026-12-10T10:00:14.625Z"), jdbc.queryForObject(
                "SELECT next_attempt_at FROM t_etl_schedule_slot", Timestamp.class).toInstant());
        clock.set("2026-12-10T10:00:14.624Z");
        service.scanOnce();
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:14.625Z");
        service.scanOnce();
        verify(runs, times(2)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        assertEquals(1, countWhereStatus("FAILED"));
    }

    @Test
    void legacyFormPolicyWorksWithoutAnyFlowParametersAndStopsAfterOneRetry() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[]}");
        body.putObject("parameters").putObject("retryPolicy").put("maxRetries", 1)
                .put("backoffMode", "FIXED").put("initialDelayMs", 1500).put("maxDelayMs", 3000);
        JsonNode created = postSchedule(body, 201);
        assertFalse(created.has("parameters"));
        assertTrue(created.path("parametersHash").isNull() || !created.has("parametersHash"));
        assertEquals(1, created.path("retryPolicy").path("maxRetries").asInt());
        doThrow(new EtlFlowException("ETL_TARGET_BUSY", 409)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals(1, countWhereStatus("PENDING"));
        EtlScheduleStore reopened = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json, clock);
        EtlScheduleService restarted = new EtlScheduleService(reopened, runs, gate, clock);
        clock.set("2026-12-10T10:00:02.499Z");
        restarted.scanOnce();
        assertEquals(1, countWhereStatus("PENDING"));
        clock.set("2026-12-10T10:00:02.500Z");
        restarted.scanOnce();
        assertEquals(1, countWhereStatus("FAILED"));
        assertEquals(2, jdbc.queryForObject("SELECT attempts FROM t_etl_schedule_slot WHERE next_attempt_at IS NULL"
                + " AND last_error='ETL_TARGET_BUSY'", Integer.class));
        clock.set("2026-12-10T10:00:05Z");
        restarted.scanOnce();
        verify(runs, times(2)).createRun(eq(7L), anyString(), anyString(), anyString(), isNull());
    }

    @Test
    void topLevelPolicyCoexistsWithSameNamedFlowParameterAndFreezesOnlyBusinessValues() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[],\"parameters\":["
                + "{\"name\":\"retryPolicy\",\"type\":\"STRING\",\"required\":true}]}");
        ObjectNode values = body.putObject("parameters").put("retryPolicy", "{\"maxRetries\":0}");
        body.putObject("retryPolicy").put("maxRetries", 3).put("backoffMode", "LINEAR")
                .put("initialDelayMs", 2000).put("maxDelayMs", 6000);
        JsonNode created = postSchedule(body, 201);
        assertEquals(values, created.path("parameters"));
        assertEquals(EtlParameterContract.hash(values), created.path("parametersHash").asText());
        assertEquals("LINEAR", created.path("retryPolicy").path("backoffMode").asText());
        doThrow(new EtlFlowException("ETL_WORKER_CAPACITY", 503)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), anyString(), any());
        for (String time : new String[]{"01", "03", "07", "13"}) {
            clock.set("2026-12-10T10:00:" + time + "Z");
            service.scanOnce();
        }
        assertEquals(1, countWhereStatus("FAILED"));
        verify(runs, times(4)).createRun(eq(7L), anyString(), anyString(), anyString(), eq(values));
    }

    @Test
    void legacyScalarNamedRetryPolicyIsBusinessDataEvenWhenItContainsJson() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[],\"parameters\":["
                + "{\"name\":\"retryPolicy\",\"type\":\"STRING\",\"required\":true}]}");
        ObjectNode values = body.putObject("parameters").put("retryPolicy", "{\"maxRetries\":0}");
        assertFalse(postSchedule(body, 201).has("retryPolicy"));
        doThrow(new EtlFlowException("ETL_TARGET_BUSY", 409)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals(1, countWhereStatus("PENDING"));
        verify(runs).createRun(eq(7L), anyString(), anyString(), anyString(), eq(values));
    }

    @Test
    void explicitZeroAndPermanentAdmissionErrorsNeverRetry() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[]}");
        body.putObject("retryPolicy").put("maxRetries", 0);
        String zero = postSchedule(body, 201).path("id").asText();
        body.put("name", "permanent");
        body.putObject("retryPolicy").put("maxRetries", 2);
        String permanent = postSchedule(body, 201).path("id").asText();
        doThrow(new EtlFlowException("ETL_TARGET_BUSY", 409)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), startsWith("sched:" + zero + ":"), isNull());
        doThrow(new EtlFlowException("ETL_PARAMETER_UNKNOWN", 422)).when(runs)
                .createRun(anyLong(), anyString(), anyString(), startsWith("sched:" + permanent + ":"), isNull());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals(2, countWhereStatus("FAILED"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot"
                + " WHERE attempts=1 AND next_attempt_at IS NULL", Integer.class));
        verify(runs, times(2)).createRun(anyLong(), anyString(), anyString(), anyString(), isNull());
    }

    @Test
    void unexpectedAdmissionFailureConsumesOneAttemptAndCannotRetry() {
        schedule("unexpected", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        doThrow(new IllegalStateException()).when(runs)
                .createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        service.scanOnce();
        verify(runs, times(1)).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM t_etl_schedule_slot WHERE status='FAILED'"
                + " AND next_attempt_at IS NULL AND last_error='ETL_SCHEDULE_TRIGGER_FAILED'", Integer.class));
    }

    @Test
    void invalidPoliciesAndUnknownBusinessParametersCannotBypassValidation() throws Exception {
        ObjectNode body = scheduleRequest("{\"protocolVersion\":1,\"nodes\":[]}");
        for (String invalid : new String[]{"null", "{}", "{\"maxRetries\":11}", "{\"maxRetries\":1.5}",
                "{\"maxRetries\":2,\"backoffMode\":\"random\"}", "{\"maxRetries\":2,\"typo\":true}",
                "{\"maxRetries\":2,\"initialDelayMs\":3000,\"maxDelayMs\":1000}"}) {
            body.set("retryPolicy", json.readTree(invalid));
            postSchedule(body, 422);
        }
        body.putObject("retryPolicy").put("maxRetries", 1);
        body.putObject("parameters").putObject("retryPolicy").put("maxRetries", 2);
        postSchedule(body, 422);
        body.putObject("parameters").put("unknown", true);
        postSchedule(body, 422);
        assertEquals(0, count("t_etl_schedule"));
    }

    private ObjectNode scheduleRequest(String definition) {
        String flow = flow("retry");
        return json.createObjectNode().put("name", "retry").put("flowId", flow)
                .put("versionId", version(flow, 1, 1, definition)).put("cronExpr", "0 0 10 * * *").put("timezone", "UTC");
    }

    private JsonNode postSchedule(ObjectNode body, int expectedStatus) throws Exception {
        MockMvc http = MockMvcBuilders.standaloneSetup(new EtlScheduleController(store, service, gate)).build();
        byte[] response = http.perform(post("/etl/schedules").requestAttr("role", "DBA").requestAttr("userId", 7L)
                        .contentType("application/json").content(body.toString()))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsByteArray();
        return json.readTree(response).path("data");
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

    @Test
    void slotBindingIsVisibleBeforeDispatchAndRollsBackWithAFailedAdmission() {
        ScheduleFixture fixture = schedule("atomic", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        String key = "sched:" + fixture.scheduleId + ":" + fixture.scheduleId + ":2026-12-10T10:00:00Z";
        assertEquals("CREATE_RUN:" + fixture.flowId,
                EtlScheduleService.runOperation(fixture.flowId, fixture.versionId, 7L, key));
        TransactionTemplate independent = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> independent.execute(tx -> {
            assertEquals("SCHEDULE_RUN:" + fixture.flowId, EtlScheduleService.runOperation(fixture.flowId,
                    fixture.versionId, 7L, invocation.getArgument(3)));
            assertThrows(EtlFlowException.class, () -> EtlScheduleService.runOperation(fixture.flowId,
                    fixture.versionId, 8L, key));
            String runId = UUID.randomUUID().toString();
            String status = attempts.incrementAndGet() == 1 ? "QUEUED" : "FAILED";
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update("INSERT INTO t_etl_run(id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                    + "status,execution_generation,create_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    runId, fixture.flowId, fixture.versionId, 1L, 1, repeat('c'), status, 1L, 7L, now, now);
            EtlScheduleService.bindScheduledRun(jdbc, runId, fixture.flowId, fixture.versionId);
            assertEquals(fixture.scheduleId, jdbc.queryForObject("SELECT schedule_id FROM t_etl_schedule_slot"
                    + " WHERE run_id=? AND status='TRIGGERED'", String.class, runId));
            assertThrows(EtlFlowException.class, () -> EtlScheduleService.bindScheduledRun(jdbc,
                    runId, fixture.flowId, fixture.versionId));
            if (attempts.get() == 1) { throw new EtlFlowException("ETL_WORKER_CAPACITY", 503); }
            return map("id", runId, "status", status);
        })).when(runs).createRun(anyLong(), anyString(), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        assertEquals(0L, count("t_etl_run"));
        assertEquals(1L, countWhereStatus("PENDING"));
        assertNull(jdbc.queryForObject("SELECT run_id FROM t_etl_schedule_slot", String.class));
        assertEquals("CREATE_RUN:" + fixture.flowId,
                EtlScheduleService.runOperation(fixture.flowId, fixture.versionId, 7L, key));
        clock.set("2026-12-10T10:00:11Z");
        service.scanOnce();
        service.scanOnce();
        assertEquals(2, attempts.get());
        assertEquals(1L, countWhereStatus("TRIGGERED"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run r JOIN t_etl_schedule_slot s"
                + " ON s.run_id=r.id WHERE r.status='FAILED' AND s.schedule_id=? AND s.attempts=2",
                Integer.class, fixture.scheduleId));
        assertEquals("CREATE_RUN:" + fixture.flowId,
                EtlScheduleService.runOperation(fixture.flowId, fixture.versionId, 7L, key));
    }

    @Test
    void anUnboundReplayOrLegacyKeyConflictNeverAttachesAManualRun() {
        ScheduleFixture legacy = schedule("legacy", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        ScheduleFixture replay = schedule("replay", "0 0 10 * * *", "UTC", "SKIP", 10, null);
        String key = "sched:" + legacy.scheduleId + ":" + legacy.scheduleId + ":2026-12-10T10:00:00Z";
        jdbc.update("INSERT INTO t_etl_request(id,actor_id,operation,idempotency_key_hash,request_hash,"
                + "response_json,create_time) VALUES(?,?,?,?,?,?,?)", UUID.randomUUID().toString(), 7L,
                "CREATE_RUN:" + legacy.flowId, EtlJdbcCompiler.hash(key), repeat('a'), "{}", Timestamp.from(clock.instant()));
        doReturn(map("id", "manual", "status", "QUEUED")).when(runs)
                .createRun(anyLong(), eq(replay.flowId), anyString(), anyString(), any());
        clock.set("2026-12-10T10:00:01Z");
        service.scanOnce();
        service.scanOnce();
        verify(runs, never()).createRun(anyLong(), eq(legacy.flowId), anyString(), anyString(), any());
        verify(runs, times(1)).createRun(anyLong(), eq(replay.flowId), anyString(), anyString(), any());
        assertEquals(0, jdbc.queryForObject("SELECT attempts FROM t_etl_schedule_slot WHERE schedule_id=?",
                Integer.class, legacy.scheduleId));
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM t_etl_schedule_slot WHERE schedule_id=?",
                Integer.class, replay.scheduleId));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot WHERE status='BLOCKED'"
                + " AND run_id IS NULL AND last_error='ETL_DEPENDENCY_UNRESOLVED'", Integer.class));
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
