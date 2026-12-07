package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actual independent H2 transactions, including second-write failure and concurrent first inserts. */
class EtlNodeDiagnosticsStoreTest extends EtlResultSummaryFixture {
    @Test void historicalAbsenceIsNullAndZeroObservationsSurviveStoreReopenWithSevenFieldSummary() throws Exception {
        String run = diagnosticRun("SUCCEEDED");
        assertTrue(((JsonNode) store.getRunDetails(run).get("nodeDiagnostics")).isNull());
        assertFalse(store.getRun(run).containsKey("nodeDiagnostics"));
        Object before = controls(); ObjectNode diagnostics = diagnostics();
        observe(run, diagnostics);
        assertEquals(before, controls());
        JsonNode actual = (JsonNode) newStore().getRunDetails(run).get("nodeDiagnostics");
        assertEquals(diagnostics, actual); assertEquals(0, actual.at("/nodes/0/input").longValue());
        assertEquals(7, summary(run).size()); assertEquals(1, count());
        assertEquals(7, json.readTree(jdbc.queryForObject("SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, run)).size());
    }

    @Test void identicalReplayKeepsBothFirstTimestampsAndChangedObservationConflicts() throws Exception {
        String run = diagnosticRun("FAILED"); ObjectNode diagnostics = diagnostics(); observe(run, diagnostics);
        Timestamp first = jdbc.queryForObject("SELECT create_time FROM t_etl_run_diagnostics WHERE id=?", Timestamp.class, run);
        Timestamp firstSummary = jdbc.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, run);
        observe(run, diagnostics.deepCopy());
        assertEquals(first, jdbc.queryForObject("SELECT create_time FROM t_etl_run_diagnostics WHERE id=?", Timestamp.class, run));
        assertEquals(firstSummary, jdbc.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, run));
        ObjectNode changed = diagnostics.deepCopy(); ((ObjectNode) changed.at("/nodes/0")).put("input", 1L);
        assertCode("ETL_NODE_DIAGNOSTICS_CONFLICT", 409, () -> observe(run, changed));
        assertEquals(1, count()); assertEquals(diagnostics, newStore().getRunDetails(run).get("nodeDiagnostics"));
    }

    @Test void summaryConflictDoesNotCreateDiagnosticsAndDiagnosticsInsertFailureRollsBackNewSummary() throws Exception {
        String old = diagnosticRun("SUCCEEDED"); record(old, observation("FAILED", "INVALID_VALUE", "NOT_STARTED"));
        assertCode("ETL_RESULT_SUMMARY_CONFLICT", 409, () -> observe(old, diagnostics()));
        assertEquals(0, count());
        String run = diagnosticRun("SUCCEEDED"); Object before = controls();
        jdbc.execute("ALTER TABLE t_etl_run_diagnostics ADD CONSTRAINT diagnostics_write_denied CHECK(execution_generation<0)");
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> observe(run, diagnostics()));
        assertEquals(before, controls()); assertEquals(0, count());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        assertEquals(1, summaryCount());
    }

    @Test void generationHashLifecycleAndFrozenNodeFencingNeverMutateControlFacts() throws Exception {
        String run = diagnosticRun("COMMIT_OUTCOME_UNKNOWN"); Object before = controls();
        ObjectNode summary = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultObservation(run,3L,hash(run),summary,diagnostics()));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultObservation(run,2L,repeat('b',64),summary,diagnostics()));
        ObjectNode wrong = diagnostics(); ((ObjectNode) wrong.at("/nodes/0")).put("nodeId", "other");
        assertCode("ETL_INVALID_NODE_DIAGNOSTICS", 422, () -> store.recordResultObservation(run,2L,hash(run),summary,wrong));
        assertEquals(before, controls()); assertTrue(store.hasTargetLocks()); assertEquals(0, summaryCount());
        String running = diagnosticRun("RUNNING");
        assertCode("ETL_STATE_CONFLICT", 409, () -> observe(running,diagnostics()));
    }

    @Test void unknownFieldsNullAndNumericOverflowRejectWithoutPartialObservations() throws Exception {
        String run = diagnosticRun("FAILED");
        List<JsonNode> invalid = new ArrayList<>(); invalid.add(json.nullNode());
        invalid.add(diagnostics().put("privateMessage", "synthetic-secret"));
        ObjectNode overflow = diagnostics(); ((ObjectNode) overflow.at("/nodes/0")).put("input", Long.MAX_VALUE); invalid.add(overflow);
        ObjectNode fractional = diagnostics(); ((ObjectNode) fractional.at("/nodes/0")).put("input", 0.0); invalid.add(fractional);
        for (JsonNode data : invalid) assertCode("ETL_INVALID_NODE_DIAGNOSTICS",422,() -> observe(run,data));
        assertEquals(0, summaryCount()); assertEquals(0,count());
    }

    @Test void damagedHistoryFailsDetailsClosedWhileInternalCoordinationRemainsReadable() throws Exception {
        for (String damage : new String[]{"UPDATE t_etl_run_diagnostics SET execution_generation=3 WHERE id=?",
                "UPDATE t_etl_run_diagnostics SET diagnostics_json='{\"version\":1,\"privateMessage\":\"synthetic-secret\"}' WHERE id=?",
                "UPDATE t_etl_run_diagnostics SET diagnostics_json='{\"version\":1,\"version\":1}' WHERE id=?",
                "UPDATE t_etl_flow_version SET snapshot_json='{}' WHERE id=(SELECT version_id FROM t_etl_run WHERE id=?)"}) {
            String run = diagnosticRun("SUCCEEDED"); observe(run,diagnostics()); jdbc.update(damage,run);
            assertCode("ETL_NODE_DIAGNOSTICS_CORRUPT",503,() -> store.getRunDetails(run));
            assertEquals("SUCCEEDED",store.getRun(run).get("status"));
        }
    }

    @Test void existingSummaryCanGainDiagnosticsWithoutChangingItAndLegacyReplayPreservesDiagnostics() throws Exception {
        String run = diagnosticRun("SUCCEEDED"); record(run,observation("SUCCEEDED","NONE","COMMITTED"));
        Object before = jdbc.queryForList("SELECT * FROM t_etl_run_result WHERE id=?",run);
        observe(run,diagnostics()); record(run,observation("SUCCEEDED","NONE","COMMITTED"));
        assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_result WHERE id=?",run));
        assertEquals(diagnostics(),newStore().getRunDetails(run).get("nodeDiagnostics"));
    }

    @Test void concurrentDifferentFirstObservationsProduceOneWinnerAndOneConflict() throws Exception {
        String run = diagnosticRun("FAILED"); ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1); List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i=0;i<2;i++) {
                ObjectNode data = diagnostics(); ((ObjectNode) data.at("/nodes/0")).put("input", (long)i);
                futures.add(pool.submit(() -> { assertTrue(start.await(5,TimeUnit.SECONDS));
                    try { observe(run,data); return "stored"; } catch (EtlFlowException failure) { return failure.getCode(); } }));
            }
            start.countDown(); List<String> results = new ArrayList<>();
            for (Future<String> future : futures) results.add(future.get(15,TimeUnit.SECONDS));
            assertEquals(1,results.stream().filter("stored"::equals).count());
            assertEquals(1,results.stream().filter("ETL_NODE_DIAGNOSTICS_CONFLICT"::equals).count());
            assertEquals(1,count()); assertEquals(1,summaryCount());
        } finally { pool.shutdownNow(); }
    }

    private int count() { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics",Integer.class); }
    private void observe(String run, JsonNode diagnostics) {
        String state = (String) store.getRun(run).get("status");
        store.recordResultObservation(run,2L,hash(run),observation("SUCCEEDED".equals(state)?"SUCCEEDED":"FAILED",
                "SUCCEEDED".equals(state)?"NONE":"INVALID_VALUE", "SUCCEEDED".equals(state)?"COMMITTED":"NOT_STARTED"),diagnostics);
    }
    private ObjectNode diagnostics() {
        ObjectNode data = json.createObjectNode().put("version",1).put("eventsTruncated",false);
        com.fasterxml.jackson.databind.node.ArrayNode nodes = data.putArray("nodes");
        for (String id : new String[]{"sink","source"}) nodes.addObject().put("nodeId",id).put("kind","sink".equals(id)?"JDBC_SINK":"JDBC_SOURCE")
                .put("input",0L).put("output",0L).put("dropped",0L).put("rejected",0L).putNull("error");
        data.putArray("events"); return data;
    }
    private String diagnosticRun(String phase) throws Exception {
        ObjectNode definition = (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(7L,UUID.randomUUID().toString(),"Node diagnostics","",definition).get("id");
        String version = (String) store.publish(7L,flow,1L,"publish",graph -> {
            ObjectNode snapshot = json.createObjectNode().put("protocolVersion",1); snapshot.set("definition",graph.deepCopy());
            snapshot.putArray("connections"); snapshot.putArray("targetKeys").add(repeat('a',32)+flow.replace("-",""));
            snapshot.putObject("plan").putObject("budgets").put("maxRows",10); return snapshot;
        }).get("id");
        String run = (String) store.createRun(7L,flow,version,"run",() -> {}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE);
        if ("FAILED".equals(phase)) store.transitionRun(run,2L,"STARTING",phase,NO_WRITE_ATTEMPT_CONFIRMED);
        else {
            store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
            if ("SUCCEEDED".equals(phase)) {
                store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE);
                store.transitionRun(run,2L,"COMMITTING",phase,COMMIT_CONFIRMED);
            } else if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) store.transitionRun(run,2L,"RUNNING",phase,NONE);
            else assertEquals("RUNNING",phase);
        }
        return run;
    }
}
