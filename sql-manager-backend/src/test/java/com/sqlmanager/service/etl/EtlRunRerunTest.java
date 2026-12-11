package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EXP-12B rerun identity over a real H2 control plane: a new run, the original frozen version,
 * snapshot and parameters, and a link row that the dependency judgement can climb.
 */
class EtlRunRerunTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcTemplate jdbc;
    private EtlFlowStore store;
    private EtlRunService service;
    private int targets;

    @BeforeEach
    void setUp(@TempDir Path directory) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-run-rerun-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
        Path java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Path jar = Files.createTempFile(directory, "worker-", ".jar");
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        when(admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        service = new EtlRunService(store, mock(EtlFileStore.class), new EtlHttpPolicy(""), admission,
                mock(DataSourceMapper.class), mock(DataSourcePasswordCipher.class), gate, json,
                java.toString(), jar.toString());
        service.recoverUnfinishedRuns();
    }

    @Test
    void t7RerunCreatesANewRunWithTheOriginalFrozenIdentityAndOneLinkRow() {
        String originalRun = originalRun("SUCCEEDED");
        Map<String, Object> original = store.getRun(originalRun);

        Map<String, Object> rerun = service.rerun(7L, originalRun, "rerun-1");
        String newRunId = (String) rerun.get("id");

        assertNotEquals(originalRun, newRunId);
        assertEquals(originalRun, rerun.get("rerunOfRunId"));
        assertEquals(original.get("versionId"), rerun.get("versionId"));
        assertEquals(original.get("versionNo"), rerun.get("versionNo"));
        assertEquals(original.get("snapshotHash"), rerun.get("snapshotHash"));
        assertEquals(original.get("parametersHash"), rerun.get("parametersHash"));
        assertEquals(1L, number(rerun, "executionGeneration"));
        assertEquals(original.get("parameters").toString(), rerun.get("parameters").toString());

        assertEquals(1L, count("t_etl_run_rerun"));
        Map<String, Object> link = jdbc.queryForMap("SELECT * FROM t_etl_run_rerun");
        assertEquals(newRunId, link.get("RUN_ID"));
        assertEquals(originalRun, link.get("RERUN_OF_RUN_ID"));
        assertEquals(original.get("versionId"), link.get("ORIGINAL_VERSION_ID"));
        assertEquals(original.get("snapshotHash"), link.get("ORIGINAL_SNAPSHOT_HASH"));
        assertEquals(original.get("parametersHash"), link.get("ORIGINAL_PARAMETERS_HASH"));

        assertEquals(originalRun, store.getRun(newRunId).get("rerunOfRunId"));
        assertFalse(store.getRun(originalRun).containsKey("rerunOfRunId"));

        // The same Idempotency-Key replays the same run and never adds a second link.
        Map<String, Object> replay = service.rerun(7L, originalRun, "rerun-1");
        assertEquals(newRunId, replay.get("id"));
        assertEquals(originalRun, replay.get("rerunOfRunId"));
        assertEquals(1L, count("t_etl_run_rerun"));
    }

    @Test
    void t8UnresolvedOriginalOutcomeIsRejectedWithoutWritingAnything() {
        for (String status : Arrays.asList("COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED")) {
            String originalRun = originalRun(status);
            long runs = count("t_etl_run");
            long links = count("t_etl_run_rerun");
            assertCode("ETL_RUN_OUTCOME_UNRESOLVED", 409,
                    () -> service.rerun(7L, originalRun, "rerun-unresolved-" + status));
            assertEquals(runs, count("t_etl_run"));
            assertEquals(links, count("t_etl_run_rerun"));
        }
    }

    @Test
    void inFlightAndUnboundOriginalsAreRealConflicts() {
        for (String status : Arrays.asList("QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED")) {
            String originalRun = originalRun(status);
            assertCode("ETL_RUN_RERUN_CONFLICT", 409, () -> service.rerun(7L, originalRun, "rerun-active-" + status));
        }
        assertEquals(0L, count("t_etl_run_rerun"));

        String drifted = originalRun("SUCCEEDED");
        jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", repeat('d'), drifted);
        assertCode("ETL_RUN_RERUN_CONFLICT", 409, () -> service.rerun(7L, drifted, "rerun-drift"));

        String unbound = originalRun("SUCCEEDED");
        jdbc.update("UPDATE t_etl_run SET version_id=? WHERE id=?", UUID.randomUUID().toString(), unbound);
        assertCode("ETL_RUN_RERUN_CONFLICT", 409, () -> service.rerun(7L, unbound, "rerun-unbound"));

        assertCode("ETL_NOT_FOUND", 404, () -> service.rerun(7L, UUID.randomUUID().toString(), "rerun-missing"));
        assertEquals(0L, count("t_etl_run_rerun"));
    }

    @Test
    void failedAndCancelledOriginalsAreRerunnableButTheOutcomeStaysTheOriginalOne() {
        String failed = originalRun("FAILED");
        String cancelled = originalRun("CANCELLED");
        Map<String, Object> fromFailed = service.rerun(7L, failed, "rerun-failed");
        Map<String, Object> fromCancelled = service.rerun(7L, cancelled, "rerun-cancelled");

        assertNotEquals(failed, fromFailed.get("id"));
        assertNotEquals(cancelled, fromCancelled.get("id"));
        assertEquals(failed, fromFailed.get("rerunOfRunId"));
        assertEquals(cancelled, fromCancelled.get("rerunOfRunId"));
        assertEquals(2L, count("t_etl_run_rerun"));
    }

    @Test
    void supersedePersistsPendingThenMaterializesExactlyOnceAfterReconcile() {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        ObjectNode values = json.createObjectNode().put("window", "2026-12-01");
        AtomicInteger materializeAdmissionChecks = new AtomicInteger();
        Map<String, Object> pending = store.supersede(7L, original,
                (String) store.getRun(original).get("versionId"), values, "RECOVERY_RERUN", "supersede-first",
                materializeAdmissionChecks::incrementAndGet);
        assertEquals("PENDING", pending.get("status"));
        assertEquals(1L, count("t_etl_run"));
        assertEquals(1L, count("t_etl_run_link"));
        assertEquals(1L, count("t_etl_target_lock"));
        assertEquals(0, materializeAdmissionChecks.get());

        jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", original);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=1", original);
        AtomicInteger callbacksAfterPending = new AtomicInteger();
        Map<String, Object> materialized = store.supersede(7L, original,
                (String) store.getRun(original).get("versionId"), values, "RECOVERY_RERUN", "supersede-first",
                callbacksAfterPending::incrementAndGet);
        assertEquals(1, callbacksAfterPending.get());
        assertEquals("MATERIALIZED", materialized.get("status"));
        String newRun = (String) materialized.get("newRunId");
        assertNotNull(newRun);
        assertEquals("QUEUED", store.getRun(newRun).get("status"));
        assertEquals("FAILED", store.getRun(original).get("status"));
        assertEquals(2L, count("t_etl_run"));
        assertEquals(1L, count("t_etl_run_link"));

        AtomicInteger callbackOnMaterializedReplay = new AtomicInteger();
        Map<String, Object> replay = store.supersede(7L, original,
                (String) store.getRun(original).get("versionId"), values, "RECOVERY_RERUN", "supersede-first",
                callbackOnMaterializedReplay::incrementAndGet);
        assertEquals(0, callbackOnMaterializedReplay.get());
        assertEquals("MATERIALIZED", replay.get("status"));
        assertEquals(newRun, replay.get("newRunId"));
        assertEquals(2L, count("t_etl_run"));

        // Simulate startup recovery after DB materialization but before any worker was launched.
        store.transitionRun(newRun, 1L, "QUEUED", "FAILED", EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        AtomicInteger callbackOnRecoveredReplay = new AtomicInteger();
        Map<String, Object> recoveredReplay = store.supersede(7L, original,
                (String) store.getRun(original).get("versionId"), values, "RECOVERY_RERUN", "supersede-first",
                callbackOnRecoveredReplay::incrementAndGet);
        assertEquals(0, callbackOnRecoveredReplay.get());
        assertEquals("MATERIALIZED", recoveredReplay.get("status"));
        assertEquals(newRun, recoveredReplay.get("newRunId"));
        assertEquals("FAILED", store.getRun(newRun).get("status"));
        assertEquals(2L, count("t_etl_run"));
    }

    @Test
    void supersedeRejectsDifferentBodyAndDifferentIdempotencyKeyAfterPending() {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        String version = (String) store.getRun(original).get("versionId");
        ObjectNode parameters = json.createObjectNode().put("window", "2026-12-01");
        AtomicInteger admissionChecks = new AtomicInteger();
        Map<String, Object> pending = store.supersede(7L, original, version, parameters, "RECOVERY_RERUN", "supersede-first",
                admissionChecks::incrementAndGet);
        assertEquals("PENDING", pending.get("status"));
        assertEquals(0, admissionChecks.get());
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.supersede(7L, original, version,
                json.createObjectNode().put("window", "2026-12-02"), "RECOVERY_RERUN", "supersede-first",
                admissionChecks::incrementAndGet));
        assertEquals(0, admissionChecks.get());
        AtomicInteger sameRequestReplayChecks = new AtomicInteger();
        Map<String, Object> pendingReplay = store.supersede(7L, original, version, parameters, "RECOVERY_RERUN", "supersede-first",
                sameRequestReplayChecks::incrementAndGet);
        assertEquals("PENDING", pendingReplay.get("status"));
        assertEquals(0, sameRequestReplayChecks.get());
        assertCode("ETL_RUN_LINK_CONFLICT", 409, () -> store.supersede(7L, original, version,
                parameters, "RECOVERY_RERUN", "supersede-second"));
        assertEquals(1L, count("t_etl_run"));
        assertEquals(1L, count("t_etl_run_link"));
    }

    @Test
    void failedMaterializationRollsBackRunAndLinkRemainsPending() {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        String version = (String) store.getRun(original).get("versionId");
        ObjectNode parameters = json.createObjectNode().put("window", "2026-12-01");
        store.supersede(7L, original, version, parameters, "RECOVERY_RERUN", "supersede-first", () -> { });
        jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", original);
        String target = jdbc.queryForObject("SELECT target_key FROM t_etl_target_lock WHERE run_id=?", String.class, original);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=1", original);
        String blocker = UUID.randomUUID().toString();
        String blockerLock = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)",
                blockerLock, target, blocker, 1L);

        assertCode("ETL_TARGET_BUSY", 409, () -> store.supersede(7L, original, version,
                parameters, "RECOVERY_RERUN", "supersede-first"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run WHERE id=?", Long.class, original));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id<>?", Long.class, original));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Long.class, blocker));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM t_etl_run_link", String.class));
        assertNull(jdbc.queryForObject("SELECT new_run_id FROM t_etl_run_link", String.class));
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?", blocker);
        Map<String, Object> retry = store.supersede(7L, original, version, parameters, "RECOVERY_RERUN", "supersede-first");
        assertEquals("MATERIALIZED", retry.get("status"));
        assertEquals(2L, count("t_etl_run"));
    }

    @Test
    void createRunAndSupersedeCompeteForLastQueueSlotWithoutOrphanMaterialization() throws Exception {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        String originalVersion = (String) store.getRun(original).get("versionId");
        ObjectNode parameters = json.createObjectNode().put("window", "2026-12-01");
        long runsBefore = count("t_etl_run");
        store.supersede(7L, original, originalVersion, parameters, "RECOVERY_RERUN", "supersede-capacity");
        jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", original);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=1", original);

        String flow = (String) store.create(7L, "capacity-flow-" + UUID.randomUUID(), "Capacity flow", "", graph()).get("id");
        String version = (String) store.publish(7L, flow, 1L, "capacity-publish-" + UUID.randomUUID(),
                definition -> snapshot(definition, String.format(java.util.Locale.ROOT, "%064d", ++targets))).get("id");

        EtlAdmissionGuard realAdmission = new EtlAdmissionGuard(store, jdbc, TestExecutionGate.ready(),
                mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "admission", realAdmission);
        java.util.concurrent.ThreadPoolExecutor workers = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(service, "workers");
        CountDownLatch workersStarted = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        Runnable blocker = () -> {
            workersStarted.countDown();
            try { releaseWorkers.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        };
        workers.execute(blocker);
        workers.execute(blocker);
        assertTrue(workersStarted.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < 15; i++) workers.execute(() -> { });
        assertEquals(1, workers.getQueue().remainingCapacity());

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<String> create = callers.submit(() -> runCapacityCompetitor(start,
                    () -> service.createRun(7L, flow, version, "capacity-create", parameters)));
            Future<String> supersede = callers.submit(() -> runCapacityCompetitor(start,
                    () -> service.supersede(7L, original, originalVersion, parameters, "RECOVERY_RERUN", "supersede-capacity")));
            start.countDown();
            String createResult = create.get(10, TimeUnit.SECONDS);
            String supersedeResult = supersede.get(10, TimeUnit.SECONDS);
            assertTrue(("ACCEPTED".equals(createResult) && "ETL_WORKER_CAPACITY".equals(supersedeResult))
                    || ("ETL_WORKER_CAPACITY".equals(createResult) && "ACCEPTED".equals(supersedeResult)));
            assertEquals(runsBefore + ("ACCEPTED".equals(createResult) ? 1L : 0L)
                    + ("ACCEPTED".equals(supersedeResult) ? 1L : 0L), count("t_etl_run"));
            String linkStatus = jdbc.queryForObject("SELECT status FROM t_etl_run_link", String.class);
            if ("ETL_WORKER_CAPACITY".equals(supersedeResult)) {
                assertEquals("PENDING", linkStatus);
                assertNull(jdbc.queryForObject("SELECT new_run_id FROM t_etl_run_link", String.class));
            } else {
                assertEquals("MATERIALIZED", linkStatus);
                assertNotNull(jdbc.queryForObject("SELECT new_run_id FROM t_etl_run_link", String.class));
                assertEquals(1L, count("t_etl_run_link"));
            }
        } finally {
            callers.shutdownNow();
            releaseWorkers.countDown();
            workers.getQueue().clear();
        }
    }

    private String runCapacityCompetitor(CountDownLatch start, Supplier<Map<String, Object>> operation) throws Exception {
        start.await();
        try { operation.get(); return "ACCEPTED"; }
        catch (EtlFlowException failure) { return failure.getCode(); }
    }

    @Test
    void concurrentDifferentKeysProduceOnePendingLinkAndOneConflict() throws Exception {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        String version = (String) store.getRun(original).get("versionId");
        ObjectNode parameters = json.createObjectNode().put("window", "2026-12-01");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> supersedeOutcome(start, original, version, parameters, "supersede-a"));
            Future<String> second = pool.submit(() -> supersedeOutcome(start, original, version, parameters, "supersede-b"));
            start.countDown();
            String a = first.get(10, TimeUnit.SECONDS);
            String b = second.get(10, TimeUnit.SECONDS);
            assertTrue(("PENDING".equals(a) && "ETL_RUN_LINK_CONFLICT".equals(b))
                    || ("ETL_RUN_LINK_CONFLICT".equals(a) && "PENDING".equals(b)));
            assertEquals(1L, count("t_etl_run_link"));
            assertEquals(1L, count("t_etl_run"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void omittedParametersInheritOriginalFrozenValues() {
        String original = originalRun("COMMIT_OUTCOME_UNKNOWN");
        Map<String, Object> oldRun = store.getRun(original);
        JsonNode oldParameters = (JsonNode) oldRun.get("parameters");
        String version = (String) oldRun.get("versionId");
        whenAdmission();
        Map<String, Object> first = service.supersede(7L, original, version, null, "RECOVERY_RERUN", "supersede-inherit");
        assertEquals("PENDING", first.get("status"));
        jdbc.update("UPDATE t_etl_run SET status='FAILED' WHERE id=?", original);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=1", original);
        Map<String, Object> materialized = service.supersede(7L, original, version, null,
                "RECOVERY_RERUN", "supersede-inherit");
        assertEquals("MATERIALIZED", materialized.get("status"));
        assertEquals(oldParameters.toString(), store.getRun((String) materialized.get("newRunId")).get("parameters").toString());
    }

    private void whenAdmission() {
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        when(admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "admission", admission);
    }

    private String supersedeOutcome(CountDownLatch start, String original, String version,
                                    ObjectNode parameters, String key) throws Exception {
        start.await();
        try {
            return (String) store.supersede(7L, original, version, parameters, "RECOVERY_RERUN", key).get("status");
        } catch (EtlFlowException expected) {
            return expected.getCode();
        }
    }

    // ------------------------------------------------------------------------ fixtures

    private String originalRun(String status) {
        final String target = String.format(java.util.Locale.ROOT, "%064d", ++targets);
        final String runFlow = (String) store.create(7L, "flow-" + UUID.randomUUID(), "Rerun flow", "", graph())
                .get("id");
        final String runVersion = (String) store.publish(7L, runFlow, 1L, "publish-" + UUID.randomUUID(),
                definition -> snapshot(definition, target)).get("id");
        JsonNode snapshot = (JsonNode) store.getVersion(runFlow, runVersion).get("snapshot");
        ObjectNode values = EtlParameterContract.resolve(snapshot.get("definition"),
                json.createObjectNode().put("window", "2026-12-01"));
        String run = (String) store.createRun(7L, runFlow, runVersion, "original-" + UUID.randomUUID(),
                new EtlFlowStore.ResolvedParameters(values, EtlParameterContract.hash(values)), () -> {}).get("id");
        jdbc.update("UPDATE t_etl_run SET status=? WHERE id=?", status, run);
        // A settled run has released its target reservations; the fabricated terminal state must too,
        // otherwise the rerun's own admission would see a lock held by a finished run.
        if (!"COMMIT_OUTCOME_UNKNOWN".equals(status)) {
            jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?", run);
        }
        return run;
    }

    private ObjectNode graph() {
        try {
            return (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":["
                    + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                    + "{\"id\":\"map\",\"kind\":\"MAP\",\"config\":{}},"
                    + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[],"
                    + "\"parameters\":[{\"name\":\"window\",\"type\":\"STRING\",\"required\":true}]}");
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private ObjectNode snapshot(JsonNode definition, String target) {
        ObjectNode node = json.createObjectNode().put("protocolVersion", 1);
        node.set("definition", definition.deepCopy());
        node.putArray("connections");
        node.withArray("targetKeys").add(target);
        return node;
    }

    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private static long number(Map<String, Object> value, String key) {
        return ((Number) value.get(key)).longValue();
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
}
