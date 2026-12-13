package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class EtlResultSummaryStoreTest extends EtlResultSummaryFixture {
    @Test
    void detailsExposeExplicitNullWhenNoWorkerResultAndInternalReadStaysUnchanged() throws Exception {
        String run = runIn("SUCCEEDED");
        Map<String, Object> internal = store.getRun(run);
        Map<String, Object> details = store.getRunDetails(run);
        assertFalse(internal.containsKey("resultSummary"));
        assertTrue(details.containsKey("resultSummary"));
        assertTrue(details.get("resultSummary") instanceof NullNode);
        assertTrue(((JsonNode) details.get("resultSummary")).isNull());
        assertEquals(internal.get("status"), details.get("status"));
        assertEquals(0, summaryCount());
    }

    @Test
    void recordsCanonicalObservationReopensThroughNewStoreAndPreservesAllControlRows() throws Exception {
        String run = runIn("SUCCEEDED");
        ObjectNode observation = observation("SUCCEEDED", "NONE", "COMMITTED");
        Map<String, List<Map<String, Object>>> before = controls();
        record(run, observation);
        Map<String, List<Map<String, Object>>> after = controls();
        assertEquals(before, after);
        assertEquals(observation, summary(run));
        assertEquals(observation, (JsonNode) store.getRunDetails(run).get("resultSummary"));
        assertEquals(observation, (JsonNode) newStore().getRunDetails(run).get("resultSummary"));
        assertEquals(1, summaryCount());
        assertFalse(store.getRun(run).containsKey("resultSummary"));
    }

    @Test
    void sameObservationIsIdempotentWithoutRefreshingFirstTimestampAndDifferentObservationConflicts() throws Exception {
        String run = runIn("FAILED");
        ObjectNode first = observation("FAILED", "READ_FAILED", "ROLLED_BACK");
        record(run, first);
        Timestamp firstTime = jdbc.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, run);
        record(run, first.deepCopy());
        Timestamp replayTime = jdbc.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, run);
        assertEquals(firstTime, replayTime);
        assertCode("ETL_RESULT_SUMMARY_CONFLICT", 409,
                () -> record(run, observation("FAILED", "WRITE_FAILED", "ROLLED_BACK")));
        assertEquals(1, summaryCount());
        assertEquals(first, summary(run));
    }

    @Test
    void fencingAndLifecycleChecksRejectWithoutWritingOrUnlocking() throws Exception {
        String run = runIn("COMMIT_OUTCOME_UNKNOWN");
        ObjectNode unknown = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        String hash = hash(run);
        Map<String, List<Map<String, Object>>> before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultSummary(run, 3L, hash, unknown));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultSummary(run, 2L, repeat('b', 64), unknown));
        assertEquals(before, controls());
        assertTrue(store.hasTargetLocks(), "UNKNOWN must retain its target reservation");

        String running = runIn("RUNNING");
        assertCode("ETL_STATE_CONFLICT", 409, () -> record(running, observation("SUCCEEDED", "NONE", "COMMITTED")));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, running));
    }

    @Test
    void malformedPersistedObservationFailsClosedForDetailsButNotInternalCoordination() throws Exception {
        String run = runIn("SUCCEEDED");
        String hash = hash(run);
        jdbc.update("INSERT INTO t_etl_run_result (id,execution_generation,snapshot_hash,summary_json,create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)",
                run, 2L, hash, "{\"status\":\"SUCCEEDED\",\"code\":\"NONE\"}");
        assertCode("ETL_RESULT_SUMMARY_CORRUPT", 503, () -> store.getRunDetails(run));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
        assertFalse(store.getRun(run).containsKey("resultSummary"));
    }

    @Test
    void workerObservationMayDifferFromTerminalRunWithoutChangingStatusOrReservation() throws Exception {
        String succeeded = runIn("SUCCEEDED");
        record(succeeded, observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN"));
        assertEquals("SUCCEEDED", store.getRun(succeeded).get("status"));

        String cancelled = runIn("CANCELLED");
        record(cancelled, observation("FAILED", "READ_FAILED", "ROLLED_BACK"));
        assertEquals("CANCELLED", store.getRun(cancelled).get("status"));

        String unknown = runIn("COMMIT_OUTCOME_UNKNOWN");
        record(unknown, observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(unknown).get("status"));
        assertTrue(store.hasTargetLocks(), "unknown outcome must retain its reservation");
        assertEquals(3, summaryCount());
    }

    @Test
    void resultIdentityAndPublishedSnapshotCorruptionFailClosed() throws Exception {
        String run = runIn("SUCCEEDED");
        jdbc.update("INSERT INTO t_etl_run_result (id,execution_generation,snapshot_hash,summary_json,create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)",
                run, 3L, hash(run), observation("SUCCEEDED", "NONE", "COMMITTED").toString());
        assertCode("ETL_RESULT_SUMMARY_CORRUPT", 503, () -> store.getRunDetails(run));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));

        String damaged = runIn("SUCCEEDED");
        String version = (String) store.getRun(damaged).get("versionId");
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=? WHERE id=?", "{}", version);
        assertCode("ETL_SNAPSHOT_CORRUPT", 503,
                () -> record(damaged, observation("SUCCEEDED", "NONE", "COMMITTED")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, damaged));
    }

    @Test
    void missingResultTableFailsClosedForDetailsButNotInternalCoordination() throws Exception {
        String run = runIn("SUCCEEDED");
        jdbc.execute("DROP TABLE t_etl_run_result");
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> store.getRunDetails(run));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
    }

    @Test
    void concurrentSameObservationHasOneRowAndConcurrentDifferentObservationHasOneConflict() throws Exception {
        String run = runIn("FAILED");
        ObjectNode first = observation("FAILED", "READ_FAILED", "ROLLED_BACK");
        List<Object> same = concurrent(() -> { record(run, first.deepCopy()); return "stored"; },
                () -> { record(run, first.deepCopy()); return "stored"; });
        assertEquals(Arrays.asList("stored", "stored"), same);
        assertEquals(1, summaryCount());

        String secondRun = runIn("FAILED");
        ObjectNode other = observation("FAILED", "WRITE_FAILED", "ROLLED_BACK");
        List<Object> different = concurrent(() -> resultOf(() -> { record(secondRun, first.deepCopy()); return null; }),
                () -> resultOf(() -> { record(secondRun, other); return null; }));
        assertEquals(1, different.stream().filter("stored"::equals).count());
        assertEquals(1, different.stream().filter("ETL_RESULT_SUMMARY_CONFLICT"::equals).count());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, secondRun));
    }

    private static String resultOf(Callable<Void> action) {
        try { action.call(); return "stored"; }
        catch (EtlFlowException failure) { return failure.getCode(); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }

    @SafeVarargs
    private final List<Object> concurrent(Callable<Object>... actions) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(actions.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> action : actions) {
                futures.add(executor.submit(() -> { assertTrue(start.await(5, TimeUnit.SECONDS)); return action.call(); }));
            }
            start.countDown();
            List<Object> values = new ArrayList<>();
            for (Future<Object> future : futures) { values.add(future.get(15, TimeUnit.SECONDS)); }
            return values;
        } finally { executor.shutdownNow(); }
    }
}
