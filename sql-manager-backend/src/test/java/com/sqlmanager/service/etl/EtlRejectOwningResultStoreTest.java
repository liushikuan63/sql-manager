package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

/** Owning snapshot, real SQL and real transactions; no worker or file confirmation. */
class EtlRejectOwningResultStoreTest extends EtlResultSummaryFixture {
    @Override EtlFlowStore newStore() {
        return new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json);
    }

    @Test void frozenZeroBudgetAndExactZeroReopenWithoutChangingControlFactsOrTimestamps() {
        ObjectNode snapshot = frozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
        EtlRejectArtifactContract.Plan plan = expected(snapshot, run, 2L, hash);
        Object before = controls(); assertNull(store.getRejectArtifactObservation(run, 2L, hash));
        ObjectNode reject = value("UNKNOWN", empty(plan)); observe(store, run, hash.toUpperCase(Locale.ROOT), reject);
        assertEquals(before, controls()); assertEquals(7, summary(run).size());
        assertJson(reject, newStore().getRejectArtifactObservation(run, 2L, hash));
        assertEquals(plan.storageBindingHash(), jdbc.queryForObject("SELECT plan_hash FROM t_etl_run_reject WHERE id=?", String.class, run));
        assertEquals(0, store.getRejectArtifactObservation(run, 2L, hash).at("/artifact/rowCount").longValue());
        Object saved = observations(); observe(store, run, hash, reject.deepCopy()); assertEquals(saved, observations());
        assertEquals(1, summaryCount()); assertEquals(1, count("t_etl_run_diagnostics")); assertEquals(1, count("t_etl_run_reject"));
        assertFalse(store.getRunDetails(run).containsKey("rejectArtifact"));
    }

    @Test void nullableObservationsBindTheOriginalFourBudgetsInsteadOfPublicationDefaults() {
        for (String status : Arrays.asList("UNKNOWN", "NOT_PUBLISHED")) {
            ObjectNode snapshot = isolatedFrozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
            ObjectNode reject = value(status, null); observe(store, run, hash, reject);
            assertEquals(expected(snapshot, run, 2L, hash).storageBindingHash(),
                    jdbc.queryForObject("SELECT plan_hash FROM t_etl_run_reject WHERE id=?", String.class, run));
            assertJson(reject, newStore().getRejectArtifactObservation(run, 2L, hash));
        }
    }

    @Test void selfConsistentCallerDescriptorsCannotReplaceOwningNodeSchemaStorageBudgetOrMainIdentity() {
        ObjectNode snapshot = frozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
        EtlRejectArtifactContract.Plan owning = expected(snapshot, run, 2L, hash);
        ArrayNode fields = ((ArrayNode) snapshot.at("/plan/source/fields")).deepCopy();
        ObjectNode budget = ((ObjectNode) snapshot.at("/plan/reject/budget")).deepCopy();
        ArrayNode alteredFields = fields.deepCopy(); ((ObjectNode) alteredFields.get(0)).put("nullable", true);
        String main = owning.identity().get("mainArtifactId").textValue(); String storage = repeat('d', 64);
        List<EtlRejectArtifactContract.Plan> forged = Arrays.asList(
                EtlRejectArtifactContract.plan(run, 2L, hash, main, storage, "other", 0, 0, fields, budget),
                EtlRejectArtifactContract.plan(run, 2L, hash, main, storage, "map", 0, 0, alteredFields, budget),
                EtlRejectArtifactContract.plan(run, 2L, hash, main, repeat('e', 64), "map", 0, 0, fields, budget),
                EtlRejectArtifactContract.plan(run, 2L, hash, main, storage, "map", 0, 0, fields, budget.deepCopy().put("maxRows", 1)),
                EtlRejectArtifactContract.plan(run, 2L, hash, repeat('f', 64), storage, "map", 0, 0, fields, budget),
                EtlRejectArtifactContract.plan(run, 2L, hash, main, storage, "map", 0, null, fields, budget));
        Object before = controls(); Object rows = observations();
        for (EtlRejectArtifactContract.Plan caller : forged) {
            ObjectNode candidate = value("UNKNOWN", empty(caller));
            assertDoesNotThrow(() -> EtlRejectArtifactContract.normalize(candidate, caller));
            assertCode("ETL_INVALID_REJECT_ARTIFACT", 422, () -> observe(store, run, hash, candidate));
            assertEquals(rows, observations()); assertEquals(before, controls());
        }
        ObjectNode overBudget = empty(owning).put("rowCount", 1).put("sizeBytes", 10).put("sha256", repeat('e', 64));
        assertCode("ETL_INVALID_REJECT_ARTIFACT", 422, () -> observe(store, run, hash, value("UNKNOWN", overBudget)));
        assertEquals(rows, observations());
    }

    @Test void writerAndGetterEachUseOneWritableTransactionWithOneOwningReadAfterTheRunLock() {
        String run = run(frozen(), "FAILED"); String hash = hash(run);
        List<String> sqlOrder = new ArrayList<>(); List<TransactionDefinition> definitions = new ArrayList<>();
        JdbcTemplate traced = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... arguments) {
                if (sql.contains(" FROM t_etl_run WHERE")) sqlOrder.add(sql.endsWith(" FOR UPDATE") ? "RUN_LOCK" : "UNLOCKED_RUN");
                if (sql.contains(" FROM t_etl_flow_version WHERE")) sqlOrder.add("OWNING_VERSION");
                return super.query(sql, mapper, arguments);
            }
            @Override public int update(String sql, Object... arguments) {
                if (sql.startsWith("INSERT INTO t_etl_run_")) sqlOrder.add(sql.split(" ")[2]);
                return super.update(sql, arguments);
            }
        };
        DataSourceTransactionManager manager = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
                definitions.add(definition); super.doBegin(transaction, definition);
            }
        };
        EtlFlowStore observed = new EtlFlowStore(traced, manager, json);
        observe(observed, run, hash, value("UNKNOWN", null));
        assertOneTransaction(definitions);
        assertEquals(Arrays.asList("RUN_LOCK", "OWNING_VERSION", "t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"), sqlOrder);
        definitions.clear(); sqlOrder.clear(); Object rows = observations(); Object control = controls();
        assertJson(value("UNKNOWN", null), observed.getRejectArtifactObservation(run, 2L, hash));
        assertOneTransaction(definitions); assertEquals(Arrays.asList("RUN_LOCK", "OWNING_VERSION"), sqlOrder);
        assertEquals(rows, observations()); assertEquals(control, controls());
    }

    @Test void originalByteCorruptionAndOwningVersionFencesFailBeforeAnyObservation() {
        String run = run(frozen(), "FAILED"); String hash = hash(run);
        for (String damage : Arrays.asList("version_no=2", "protocol_version=1")) {
            jdbc.update("UPDATE t_etl_run SET " + damage + " WHERE id=?", run);
            Object before = controls();
            assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> observe(store, run, hash, value("UNKNOWN", null)));
            assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.getRejectArtifactObservation(run, 2L, hash));
            assertEquals(before, controls()); assertEmptyObservations();
            jdbc.update("UPDATE t_etl_run SET version_no=1,protocol_version=2 WHERE id=?", run);
        }
        String version = (String) store.getRun(run).get("versionId");
        String original = jdbc.queryForObject("SELECT snapshot_json FROM t_etl_flow_version WHERE id=?", String.class, version);
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=?", original + " ", version);
        Object before = controls();
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> observe(store, run, hash, value("UNKNOWN", null)));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> store.getRejectArtifactObservation(run, 2L, hash));
        assertEquals(before, controls()); assertEmptyObservations();
    }

    @Test void anotherFlowsVersionWithTheSameHashIsNeverAnOwningSource() {
        String run = run(frozen(), "FAILED"); String hash = hash(run);
        Map<String, Object> other = publish(frozen());
        jdbc.update("UPDATE t_etl_run SET version_id=? WHERE id=?", other.get("id"), run);
        Object before = controls();
        assertCode("ETL_NOT_FOUND", 404, () -> observe(store, run, hash, value("UNKNOWN", null)));
        assertCode("ETL_NOT_FOUND", 404, () -> store.getRejectArtifactObservation(run, 2L, hash));
        assertEquals(before, controls()); assertEmptyObservations();
    }

    @Test void generationHashAndNonterminalFencesDoNotCreateObservations() {
        String run = run(frozen(), "FAILED"); String hash = hash(run); Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultObservation(run, 3L, hash, result(), diagnostics(), value("UNKNOWN", null)));
        assertCode("ETL_STATE_CONFLICT", 409, () -> observe(store, run, repeat('e', 64), value("UNKNOWN", null)));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.getRejectArtifactObservation(run, 1L, hash));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.getRejectArtifactObservation(run, 2L, repeat('e', 64)));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.getRejectArtifactObservation(run, 2L, "bad"));
        assertEquals(before, controls()); assertEmptyObservations();
        String running = run(isolatedFrozen(), "RUNNING"); String runningHash = hash(running); before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> observe(store, running, runningHash, value("UNKNOWN", null)));
        assertNull(store.getRejectArtifactObservation(running, 2L, runningHash));
        assertEquals(before, controls()); assertEmptyObservations();
    }

    @Test void mandatoryDiagnosticsAndRejectNeverSilentlyFallBackToLegacyOptionalBehavior() {
        String run = run(frozen(), "FAILED"); String hash = hash(run); Object before = controls();
        for (JsonNode missing : new JsonNode[]{null, json.nullNode()}) {
            assertCode("ETL_INVALID_NODE_DIAGNOSTICS", 422, () -> store.recordResultObservation(run, 2L, hash, result(), missing, value("UNKNOWN", null)));
            assertCode("ETL_INVALID_REJECT_ARTIFACT", 422, () -> store.recordResultObservation(run, 2L, hash, result(), diagnostics(), missing));
        }
        assertEquals(before, controls()); assertEmptyObservations();
    }

    @Test void exceptionAfterActualThirdInsertRollsBackAllThreeRowsAndControlFacts() {
        String run = run(frozen(), "FAILED"); String hash = hash(run); Object before = controls(); Object rows = observations();
        AtomicBoolean inserted = new AtomicBoolean();
        JdbcTemplate failing = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... arguments) {
                int count = super.update(sql, arguments);
                if (sql.startsWith("INSERT INTO t_etl_run_reject")) {
                    assertEquals(1, count);
                    for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"))
                        assertEquals(1, queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id=?", Integer.class, run));
                    inserted.set(true);
                    throw new org.springframework.dao.DataAccessResourceFailureException("after actual owning third insert");
                }
                return count;
            }
        };
        EtlFlowStore fault = new EtlFlowStore(failing, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> observe(fault, run, hash, value("UNKNOWN", null)));
        assertTrue(inserted.get()); assertEquals(rows, observations()); assertEquals(before, controls());
    }

    @Test void firstConfirmedStillCannotBeInventedByTheCallerFreeResult() {
        ObjectNode snapshot = frozen(); String run = run(snapshot, "FAILED"); String hash = hash(run); Object before = controls();
        ObjectNode reject = value("CONFIRMED", empty(expected(snapshot, run, 2L, hash)));
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> observe(store, run, hash, reject));
        assertEmptyObservations(); assertEquals(before, controls());
    }

    @Test void corruptOrWrongBoundExistingRejectRollsBackBothNewEarlierRows() {
        for (String damage : Arrays.asList("plan_hash='" + repeat('f', 64) + "'", "observation_json='{}'")) {
            ObjectNode snapshot = isolatedFrozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
            seed(run, 2L, hash, expected(snapshot, run, 2L, hash), value("UNKNOWN", null));
            jdbc.update("UPDATE t_etl_run_reject SET " + damage + " WHERE id=?", run);
            Object rows = observations(); Object control = controls();
            String code = damage.startsWith("plan_hash") ? "ETL_REJECT_ARTIFACT_CONFLICT" : "ETL_REJECT_ARTIFACT_CORRUPT";
            int status = damage.startsWith("plan_hash") ? 409 : 503;
            assertCode(code, status, () -> observe(store, run, hash, value("UNKNOWN", null)));
            assertCode(code, status, () -> store.getRejectArtifactObservation(run, 2L, hash));
            assertEquals(rows, observations()); assertEquals(control, controls()); assertEquals(0, summaryCount());
        }
    }

    @Test void priorServerConfirmationIsPreservedAndLegacyEntrypointsDoNotReadOrRepairReject() {
        ObjectNode snapshot = frozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
        EtlRejectArtifactContract.Plan plan = expected(snapshot, run, 2L, hash);
        ObjectNode confirmed = value("CONFIRMED", empty(plan)); seed(run, 2L, hash, plan, confirmed);
        Object prior = jdbc.queryForList("SELECT * FROM t_etl_run_reject");
        observe(store, run, hash, value("UNKNOWN", null)); observe(store, run, hash, value("UNKNOWN", empty(plan)));
        assertEquals(prior, jdbc.queryForList("SELECT * FROM t_etl_run_reject"));
        assertJson(confirmed, store.getRejectArtifactObservation(run, 2L, hash));
        Object rows = observations();
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> observe(store, run, hash, value("NOT_PUBLISHED", null)));
        assertEquals(rows, observations());
        jdbc.update("UPDATE t_etl_run_reject SET observation_json='{}' WHERE id=?", run);
        Object damaged = jdbc.queryForList("SELECT * FROM t_etl_run_reject");
        store.recordResultSummary(run, 2L, hash, result());
        store.recordResultObservation(run, 2L, hash, result(), null);
        store.recordResultObservation(run, 2L, hash, result(), diagnostics());
        assertEquals(damaged, jdbc.queryForList("SELECT * FROM t_etl_run_reject"));
        assertEquals("FAILED", store.getRunDetails(run).get("status"));
        assertCode("ETL_REJECT_ARTIFACT_CORRUPT", 503, () -> store.getRejectArtifactObservation(run, 2L, hash));
    }

    @Test void exactLargeGenerationAndIntegerNodeReplayKeepTheSameDurableFacts() {
        ObjectNode snapshot = frozen(); String run = run(snapshot, "FAILED"); String hash = hash(run);
        long generation = 9007199254740993L;
        jdbc.update("UPDATE t_etl_run SET execution_generation=? WHERE id=?", generation, run);
        ObjectNode reject = value("UNKNOWN", empty(expected(snapshot, run, generation, hash)));
        store.recordResultObservation(run, generation, hash, result(), diagnostics(), reject);
        Object rows = observations(); ObjectNode replay = reject.deepCopy();
        ((ObjectNode) replay.get("artifact")).put("generation", BigInteger.valueOf(generation)).put("rowCount", BigInteger.ZERO);
        store.recordResultObservation(run, generation, hash, result(), diagnostics(), replay);
        assertEquals(rows, observations()); assertJson(reject, newStore().getRejectArtifactObservation(run, generation, hash));
    }

    @Test void concurrentCallerFreeResultsHaveOneWinnerWithoutMixingThreeObservations() throws Exception {
        String run = run(frozen(), "FAILED"); String hash = hash(run); Object control = controls();
        ExecutorService pool = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> pending = new ArrayList<>();
        try {
            for (String status : Arrays.asList("UNKNOWN", "NOT_PUBLISHED")) pending.add(pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                try { observe(newStore(), run, hash, value(status, null)); return status; }
                catch (EtlFlowException conflict) { return conflict.getCode(); }
            }));
            start.countDown(); List<String> results = new ArrayList<>();
            for (Future<String> future : pending) results.add(future.get(20, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("ETL_REJECT_ARTIFACT_CONFLICT"::equals).count());
            String winner = results.stream().filter(v -> !v.startsWith("ETL_")).findFirst().get();
            assertJson(value(winner, null), newStore().getRejectArtifactObservation(run, 2L, hash));
            assertEquals(1, summaryCount()); assertEquals(1, count("t_etl_run_diagnostics")); assertEquals(1, count("t_etl_run_reject"));
            assertJson(result(), summary(run)); assertJson(diagnostics(), (JsonNode) store.getRunDetails(run).get("nodeDiagnostics"));
            assertEquals(control, controls());
        } finally { pool.shutdownNow(); }
    }

    @Test void independentUnknownCannotPromoteThePrimaryOutcomeOrReleaseItsLocks() {
        String run = run(frozen(), "COMMIT_OUTCOME_UNKNOWN"); String hash = hash(run); Object before = controls();
        ObjectNode summary = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        store.recordResultObservation(run, 2L, hash, summary, diagnostics(), value("NOT_PUBLISHED", null));
        assertEquals(before, controls()); assertTrue(store.hasTargetLocks());
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertJson(summary, summary(run)); assertJson(value("NOT_PUBLISHED", null), store.getRejectArtifactObservation(run, 2L, hash));
    }

    private static void assertOneTransaction(List<TransactionDefinition> definitions) {
        assertEquals(1, definitions.size()); TransactionDefinition definition = definitions.get(0);
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, definition.getPropagationBehavior());
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, definition.getIsolationLevel()); assertFalse(definition.isReadOnly());
    }
    private ObjectNode frozen() {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        EtlRejectSnapshotContractTest.node(snapshot, "/plan/reject/budget").put("maxRows", 0).put("maxBytes", 65536)
                .put("maxFieldBytes", 512).put("maxEnvelopeBytes", 4096);
        return snapshot;
    }
    private ObjectNode isolatedFrozen() {
        ObjectNode snapshot = frozen();
        // Independent runs keep their selected reservations after terminal state. Isolate
        // their target identities while preserving the exact nondefault budget under test.
        ObjectNode isolated = EtlRejectSnapshotContract.compile((ObjectNode) snapshot.get("definition"),
                (ObjectNode) snapshot.at("/plan/source"), EtlJdbcCompiler.hash(UUID.randomUUID().toString()));
        ((ObjectNode) isolated.at("/plan/reject")).set("budget", snapshot.at("/plan/reject/budget").deepCopy());
        return isolated;
    }

    private Map<String, Object> publish(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Owning result", "", snapshot.get("definition")).get("id");
        return store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy());
    }
    private String run(ObjectNode snapshot, String phase) {
        Map<String, Object> version = publish(snapshot);
        String run = (String) store.createRun(7L, (String) version.get("flowId"), (String) version.get("id"), "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        if ("FAILED".equals(phase)) store.transitionRun(run, 2L, "STARTING", phase, NO_WRITE_ATTEMPT_CONFIRMED);
        else {
            store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
            if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) store.transitionRun(run, 2L, "RUNNING", phase, NONE);
            else assertEquals("RUNNING", phase);
        }
        return run;
    }
    private EtlRejectArtifactContract.Plan expected(ObjectNode snapshot, String run, long generation, String hash) {
        return EtlRejectSnapshotContract.derive(snapshot, run, generation, hash);
    }
    private void observe(EtlFlowStore destination, String run, String hash, JsonNode reject) {
        destination.recordResultObservation(run, 2L, hash, result(), diagnostics(), reject);
    }
    private ObjectNode result() { return observation("FAILED", "INVALID_VALUE", "NOT_STARTED"); }
    private ObjectNode diagnostics() {
        ObjectNode diagnostics = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        ArrayNode nodes = diagnostics.putArray("nodes");
        for (JsonNode node : EtlRejectSnapshotContractTest.definition().get("nodes"))
            nodes.addObject().put("nodeId", node.get("id").textValue()).put("kind", node.get("kind").textValue())
                    .put("input", 0L).put("output", 0L).put("dropped", 0L).put("rejected", 0L).putNull("error");
        diagnostics.putArray("events"); return EtlNodeDiagnostics.normalize(diagnostics, frozen());
    }
    private ObjectNode empty(EtlRejectArtifactContract.Plan plan) {
        return plan.identity().put("rowCount", 0).put("sizeBytes", 0).put("sha256", EtlJdbcCompiler.hash(""));
    }
    private ObjectNode value(String status, ObjectNode descriptor) { return EtlRejectArtifactContractTest.value(status, descriptor); }
    private void seed(String run, long generation, String hash, EtlRejectArtifactContract.Plan plan, JsonNode reject) {
        // SQL fixture only. There is deliberately no production first-CONFIRMED writer.
        jdbc.update("INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)",
                run, generation, hash, plan.storageBindingHash(), reject.toString());
    }
    private Object observations() {
        return Arrays.asList(jdbc.queryForList("SELECT * FROM t_etl_run_result ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics ORDER BY id"), jdbc.queryForList("SELECT * FROM t_etl_run_reject ORDER BY id"));
    }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
    private void assertEmptyObservations() {
        assertEquals(0, summaryCount()); assertEquals(0, count("t_etl_run_diagnostics")); assertEquals(0, count("t_etl_run_reject"));
    }
    private static void assertJson(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(), EtlGraphContract.canonical(actual).toString());
    }
}
