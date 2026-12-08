package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

/** Storage-only trusted-plan seam. Test snapshots do not activate production REJECT capabilities. */
class EtlRejectArtifactStoreTest extends EtlResultSummaryFixture {
    @Override EtlFlowStore newStore() { return new EtlFlowStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), json); }
    @Test void threeObservationsReopenWithExactZeroAndLeaveControlFactsUntouched() throws Exception {
        String run = diagnosticRun("SUCCEEDED"); EtlRejectArtifactContract.Plan plan = plan(run);
        assertNull(read(run, plan)); assertFalse(store.getRunDetails(run).containsKey("rejectArtifact"));
        Object before = controls(); ObjectNode reject = value("UNKNOWN", empty(plan)); observe(run, plan, reject);
        assertEquals(before, controls()); assertEquals(7, summary(run).size());
        assertJsonValue(reject, newStore().getRejectArtifactObservation(run, 2L, hash(run), plan));
        assertEquals(0, read(run, plan).at("/artifact/rowCount").longValue());
        assertEquals(1, count()); assertEquals(1, summaryCount()); assertEquals(1, diagnosticsCount());
        assertEquals(plan.storageBindingHash(), jdbc.queryForObject("SELECT plan_hash FROM t_etl_run_reject WHERE id=?", String.class, run));
    }

    @Test void independentUnknownAndNotPublishedDoNotPromotePrimaryOutcomeOrReleaseLocks() throws Exception {
        for (String status : Arrays.asList("UNKNOWN", "NOT_PUBLISHED")) {
            String run = diagnosticRun("COMMIT_OUTCOME_UNKNOWN"); Object before = controls();
            EtlRejectArtifactContract.Plan plan = plan(run); ObjectNode reject = value(status, null);
            observe(run, plan, reject); assertEquals(reject, read(run, plan));
            assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
            assertTrue(store.hasTargetLocks()); assertEquals(before, controls());
        }
    }

    @Test void firstConfirmedIsRejectedAndRollsBackBothOtherObservations() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run); Object before = controls();
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> observe(run, plan, value("CONFIRMED", empty(plan))));
        assertEquals(0, count()); assertEquals(0, summaryCount()); assertEquals(0, diagnosticsCount());
        assertEquals(before, controls());
    }

    @Test void thirdInsertFailureRollsBackNewSummaryAndDiagnosticsInTheSameTransaction() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run); Object before = controls();
        // A real database constraint failure occurs after both earlier INSERTs, not during input validation.
        jdbc.execute("ALTER TABLE t_etl_run_reject ADD CONSTRAINT reject_write_denied CHECK(execution_generation<0)");
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> observe(run, plan, value("UNKNOWN", null)));
        assertEquals(0, count()); assertEquals(0, summaryCount()); assertEquals(0, diagnosticsCount());
        assertEquals(before, controls());
    }

    @Test void exceptionAfterRealThirdInsertRollsBackAllThreeNewRows() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run); Object before = controls();
        AtomicBoolean inserted = new AtomicBoolean();
        JdbcTemplate failing = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... arguments) {
                int count = super.update(sql, arguments);
                if (sql.startsWith("INSERT INTO t_etl_run_reject")) {
                    assertEquals(1, count);
                    assertEquals(1, queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Integer.class, run));
                    inserted.set(true);
                    throw new org.springframework.dao.DataAccessResourceFailureException("after real third insert");
                }
                return count;
            }
        };
        EtlFlowStore fault = new EtlFlowStore(failing, new DataSourceTransactionManager(jdbc.getDataSource()), json);
        assertCode("ETL_STORE_UNAVAILABLE", 503, () -> fault.recordResultObservation(run,2L,hash(run),result(run),diagnostics(),plan,value("UNKNOWN",null)));
        assertTrue(inserted.get(), "Fault must occur after the actual third SQL INSERT");
        assertEquals(0, count()); assertEquals(0, summaryCount()); assertEquals(0, diagnosticsCount());
        assertEquals(before, controls());
    }

    @Test void identicalReplayKeepsEveryTimestampAndChangedCandidateCannotReplaceFacts() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
        ObjectNode reject = value("UNKNOWN", empty(plan)); observe(run, plan, reject);
        Object before = observations(); observe(run, plan, reject.deepCopy()); assertEquals(before, observations());
        ObjectNode changed = value("UNKNOWN", descriptor(plan));
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> observe(run, plan, changed));
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> observe(run, plan, value("NOT_PUBLISHED", null)));
        assertEquals(before, observations());
    }

    @Test void integerNodeTypesAndFieldOrderReplayIdenticallyButFractionsRemainInvalid() throws Exception {
        for (long generation : new long[]{2L, (long) Integer.MAX_VALUE + 3L}) {
            String run = diagnosticRun("FAILED"); jdbc.update("UPDATE t_etl_run SET execution_generation=? WHERE id=?", generation, run);
            EtlRejectArtifactContract.Plan plan = EtlRejectArtifactContract.plan(run,generation,hash(run),repeat('b',64),repeat('c',64),
                    "guard",0,0,EtlRejectArtifactContractTest.fields(),EtlRejectArtifactContractTest.budget());
            ObjectNode candidate = value("UNKNOWN",descriptor(plan));
            store.recordResultObservation(run,generation,hash(run),result(run),diagnostics(),plan,candidate);
            Object before = observations();
            for (int type=0;type<3;type++) {
                ObjectNode replay = integerRepresentation(candidate,type);
                assertDoesNotThrow(() -> store.recordResultObservation(run,generation,hash(run),result(run),diagnostics(),plan,replay));
                assertJsonValue(candidate,newStore().getRejectArtifactObservation(run,generation,hash(run),plan));
                assertEquals(before,observations());
            }
            // The only producer of this test confirmation is SQL fixture setup, never the store seam.
            ObjectNode confirmed = value("CONFIRMED",descriptor(plan));
            jdbc.update("UPDATE t_etl_run_reject SET observation_json=? WHERE id=?",confirmed.toString(),run);
            Object confirmedBefore = observations();
            for (int type=0;type<3;type++) {
                ObjectNode replay = integerRepresentation(candidate,type);
                assertDoesNotThrow(() -> store.recordResultObservation(run,generation,hash(run),result(run),diagnostics(),plan,replay));
                assertEquals(confirmedBefore,observations());
            }
            ObjectNode fractional = candidate.deepCopy(); ((ObjectNode) fractional.get("artifact")).put("rowCount",1.0);
            assertCode("ETL_INVALID_REJECT_ARTIFACT",422,() -> store.recordResultObservation(run,generation,hash(run),result(run),diagnostics(),plan,fractional));
            assertEquals(confirmedBefore,observations());
        }
    }

    @Test void nullableObservationsCannotBeReboundToDifferentBudgetNodeSchemaOrPrimary() throws Exception {
        for (String status : Arrays.asList("UNKNOWN", "NOT_PUBLISHED")) {
            String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
            observe(run, plan, value(status, null)); Object before = observations();
            List<EtlRejectArtifactContract.Plan> others = new ArrayList<>();
            others.add(plan(run, "guard", repeat('b',64), EtlRejectArtifactContractTest.fields(), EtlRejectArtifactContractTest.budget().put("maxEnvelopeBytes",4096)));
            others.add(plan(run, "other", repeat('b',64), EtlRejectArtifactContractTest.fields(), EtlRejectArtifactContractTest.budget()));
            com.fasterxml.jackson.databind.node.ArrayNode fields = EtlRejectArtifactContractTest.fields();
            ((ObjectNode) fields.get(0)).put("nullable", false);
            others.add(plan(run, "guard", repeat('b',64), fields, EtlRejectArtifactContractTest.budget()));
            others.add(plan(run, "guard", repeat('d',64), EtlRejectArtifactContractTest.fields(), EtlRejectArtifactContractTest.budget()));
            for (EtlRejectArtifactContract.Plan other : others) {
                assertCode("ETL_REJECT_ARTIFACT_CONFLICT",409,() -> read(run,other));
                assertCode("ETL_REJECT_ARTIFACT_CONFLICT",409,() -> observe(run,other,value(status,null)));
            }
            assertEquals(before, observations());
        }
    }

    @Test void previousServerConfirmationSurvivesUnknownReplayWithoutChangingAnyRow() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
        // Fixture represents an already durable server fact; no current production API can create it.
        ObjectNode confirmed = value("CONFIRMED", empty(plan)); seed(run, plan, confirmed); Object before = observations();
        observe(run,plan,value("UNKNOWN",null)); observe(run,plan,value("UNKNOWN",empty(plan)));
        observe(run,plan,confirmed); assertJsonValue(confirmed,read(run,plan));
        Object afterFirst = observations();
        assertEquals(((List<?>) before).get(2), ((List<?>) afterFirst).get(2));
        Timestamp first = jdbc.queryForObject("SELECT create_time FROM t_etl_run_reject WHERE id=?",Timestamp.class,run);
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT",409,() -> observe(run,plan,value("UNKNOWN",descriptor(plan))));
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT",409,() -> observe(run,plan,value("NOT_PUBLISHED",null)));
        assertEquals(afterFirst,observations()); assertEquals(first,jdbc.queryForObject("SELECT create_time FROM t_etl_run_reject WHERE id=?",Timestamp.class,run));
    }

    @Test void legacySummaryAndFiveArgumentReplaysPreserveRejectEvenWhenItsJsonIsDamaged() throws Exception {
        String run = diagnosticRun("SUCCEEDED"); EtlRejectArtifactContract.Plan plan = plan(run);
        observe(run,plan,value("NOT_PUBLISHED",null)); Object before = jdbc.queryForList("SELECT * FROM t_etl_run_reject");
        record(run,result(run)); store.recordResultObservation(run,2L,hash(run),result(run),diagnostics());
        assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_reject"));
        jdbc.update("UPDATE t_etl_run_reject SET observation_json='{}' WHERE id=?",run);
        Object damaged = jdbc.queryForList("SELECT * FROM t_etl_run_reject");
        record(run,result(run)); store.recordResultObservation(run,2L,hash(run),result(run),diagnostics());
        assertEquals(damaged,jdbc.queryForList("SELECT * FROM t_etl_run_reject"));
        assertEquals("SUCCEEDED",store.getRun(run).get("status")); assertEquals(result(run),summary(run));
        assertCode("ETL_REJECT_ARTIFACT_CORRUPT",503,() -> read(run,plan));
    }

    @Test void generationHashLifecycleAndPlanFenceRejectWithoutAnyObservationOrControlMutation() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run); Object before = controls();
        assertCode("ETL_STATE_CONFLICT",409,() -> store.recordResultObservation(run,3L,hash(run),result(run),diagnostics(),plan,value("UNKNOWN",null)));
        assertCode("ETL_STATE_CONFLICT",409,() -> store.recordResultObservation(run,2L,repeat('d',64),result(run),diagnostics(),plan,value("UNKNOWN",null)));
        EtlRejectArtifactContract.Plan stale = EtlRejectArtifactContract.plan(run,1L,hash(run),repeat('b',64),repeat('c',64),"guard",0,0,EtlRejectArtifactContractTest.fields(),EtlRejectArtifactContractTest.budget());
        assertCode("ETL_STATE_CONFLICT",409,() -> observe(run,stale,value("UNKNOWN",null)));
        assertCode("ETL_STATE_CONFLICT",409,() -> store.getRejectArtifactObservation(run,3L,hash(run),plan));
        assertEquals(before,controls()); assertEquals(0,count()); assertEquals(0,summaryCount()); assertEquals(0,diagnosticsCount());
        String running = diagnosticRun("RUNNING");
        assertCode("ETL_STATE_CONFLICT",409,() -> observe(running,plan(running),value("UNKNOWN",null)));
    }

    @Test void malformedObservationOrDiagnosticsNeverLeavesPartialNewRows() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
        for (JsonNode reject : Arrays.asList(json.nullNode(), value("UNKNOWN",null).put("extra",true),value("CONFIRMED",null))) {
            assertCode("ETL_INVALID_REJECT_ARTIFACT",422,() -> observe(run,plan,reject));
        }
        assertCode("ETL_INVALID_REJECT_ARTIFACT",422,() -> store.recordResultObservation(run,2L,hash(run),result(run),diagnostics(),null,value("UNKNOWN",null)));
        assertCode("ETL_INVALID_REJECT_ARTIFACT",422,() -> store.recordResultObservation(run,2L,hash(run),result(run),diagnostics(),plan,null));
        assertCode("ETL_INVALID_NODE_DIAGNOSTICS",422,() -> store.recordResultObservation(run,2L,hash(run),result(run),json.nullNode(),plan,value("UNKNOWN",null)));
        assertEquals(0,count()); assertEquals(0,summaryCount()); assertEquals(0,diagnosticsCount());
    }

    @Test void corruptRejectHistoryIsIsolatedFromDetailsCoordinationAndLegacyObservations() throws Exception {
        for (String damage : Arrays.asList("execution_generation=3", "snapshot_hash='bad'", "plan_hash='bad'",
                "observation_json='{}'", "observation_json='{\"schemaVersion\":1,\"schemaVersion\":1,\"status\":\"UNKNOWN\",\"artifact\":null}'")) {
            String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
            observe(run,plan,value("UNKNOWN",null)); jdbc.update("UPDATE t_etl_run_reject SET " + damage + " WHERE id=?",run);
            assertCode("ETL_REJECT_ARTIFACT_CORRUPT",503,() -> read(run,plan));
            assertEquals("FAILED",store.getRun(run).get("status")); assertEquals(result(run),summary(run));
            assertEquals(diagnostics(),store.getRunDetails(run).get("nodeDiagnostics"));
        }
    }

    @Test void summaryOrDiagnosticsConflictsCannotInsertOrChangeReject() throws Exception {
        String run = diagnosticRun("SUCCEEDED"); EtlRejectArtifactContract.Plan plan = plan(run);
        record(run,observation("FAILED","INVALID_VALUE","NOT_STARTED"));
        assertCode("ETL_RESULT_SUMMARY_CONFLICT",409,() -> observe(run,plan,value("UNKNOWN",null)));
        assertEquals(0,count()); assertEquals(0,diagnosticsCount());
        String second = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan other = plan(second);
        store.recordResultObservation(second,2L,hash(second),result(second),diagnostics());
        ObjectNode changed = diagnostics(); ((ObjectNode) changed.at("/nodes/0")).put("input",1L);
        assertCode("ETL_NODE_DIAGNOSTICS_CONFLICT",409,() -> store.recordResultObservation(second,2L,hash(second),result(second),changed,other,value("UNKNOWN",null)));
        assertEquals(0,count());
    }

    @Test void concurrentDifferentFirstRejectsHaveOneWinnerAndNoMixedTriple() throws Exception {
        String run = diagnosticRun("FAILED"); EtlRejectArtifactContract.Plan plan = plan(run);
        ExecutorService pool = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (String status : Arrays.asList("UNKNOWN","NOT_PUBLISHED")) futures.add(pool.submit(() -> {
                assertTrue(start.await(5,TimeUnit.SECONDS));
                try { observe(run,plan,value(status,null)); return "stored"; }
                catch (EtlFlowException failure) { return failure.getCode(); }
            }));
            start.countDown(); List<String> results = new ArrayList<>();
            for (Future<String> future : futures) results.add(future.get(20,TimeUnit.SECONDS));
            assertEquals(1,results.stream().filter("stored"::equals).count());
            assertEquals(1,results.stream().filter("ETL_REJECT_ARTIFACT_CONFLICT"::equals).count());
            assertEquals(1,count()); assertEquals(1,summaryCount()); assertEquals(1,diagnosticsCount());
        } finally { pool.shutdownNow(); }
    }

    private ObjectNode read(String run, EtlRejectArtifactContract.Plan plan) { return newStore().getRejectArtifactObservation(run,2L,hash(run),plan); }
    private static void assertJsonValue(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(),EtlGraphContract.canonical(actual).toString());
    }
    private ObjectNode integerRepresentation(ObjectNode input,int type) {
        ObjectNode result = json.createObjectNode(); List<String> fields = new ArrayList<>(); input.fieldNames().forEachRemaining(fields::add);
        Collections.reverse(fields);
        for (String key : fields) {
            JsonNode value = input.get(key);
            if (value.isObject()) result.set(key,integerRepresentation((ObjectNode) value,type));
            else if (value.isIntegralNumber()) {
                long number = value.longValue();
                if (type==2) result.put(key,BigInteger.valueOf(number));
                else if (type==1 || number>Integer.MAX_VALUE) result.put(key,number);
                else result.put(key,(int)number);
            } else result.set(key,value.deepCopy());
        }
        return result;
    }
    private int count() { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject",Integer.class); }
    private int diagnosticsCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics",Integer.class); }
    private Object observations() { return Arrays.asList(jdbc.queryForList("SELECT * FROM t_etl_run_result ORDER BY id"),
            jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics ORDER BY id"),jdbc.queryForList("SELECT * FROM t_etl_run_reject ORDER BY id")); }
    private void seed(String run, EtlRejectArtifactContract.Plan plan, JsonNode value) {
        jdbc.update("INSERT INTO t_etl_run_reject VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)",run,2L,hash(run),plan.storageBindingHash(),value.toString());
    }
    private void observe(String run, EtlRejectArtifactContract.Plan plan, JsonNode value) {
        store.recordResultObservation(run,2L,hash(run),result(run),diagnostics(),plan,value);
    }
    private ObjectNode result(String run) {
        String state = (String) store.getRun(run).get("status");
        if ("COMMIT_OUTCOME_UNKNOWN".equals(state)) return observation(state,"COMMIT_FAILED","UNKNOWN");
        return observation("SUCCEEDED".equals(state)?"SUCCEEDED":"FAILED","SUCCEEDED".equals(state)?"NONE":"INVALID_VALUE",
                "SUCCEEDED".equals(state)?"COMMITTED":"NOT_STARTED");
    }
    private EtlRejectArtifactContract.Plan plan(String run) {
        return plan(run,"guard",repeat('b',64),EtlRejectArtifactContractTest.fields(),EtlRejectArtifactContractTest.budget());
    }
    private EtlRejectArtifactContract.Plan plan(String run,String node,String primary,com.fasterxml.jackson.databind.node.ArrayNode fields,ObjectNode budget) {
        return EtlRejectArtifactContract.plan(run,2L,hash(run),primary,repeat('c',64),node,0,0,fields,budget);
    }
    private ObjectNode value(String status,ObjectNode artifact) { return EtlRejectArtifactContractTest.value(status,artifact); }
    private ObjectNode empty(EtlRejectArtifactContract.Plan plan) { return plan.identity().put("rowCount",0).put("sizeBytes",0).put("sha256",EtlJdbcCompiler.hash("")); }
    private ObjectNode descriptor(EtlRejectArtifactContract.Plan plan) { return plan.identity().put("rowCount",1).put("sizeBytes",10).put("sha256",repeat('e',64)); }
    private ObjectNode diagnostics() {
        ObjectNode data = json.createObjectNode().put("version",1).put("eventsTruncated",false);
        com.fasterxml.jackson.databind.node.ArrayNode nodes = data.putArray("nodes");
        for (String id : new String[]{"sink","source"}) nodes.addObject().put("nodeId",id).put("kind","sink".equals(id)?"JDBC_SINK":"JDBC_SOURCE")
                .put("input",0L).put("output",0L).put("dropped",0L).put("rejected",0L).putNull("error");
        data.putArray("events"); return data;
    }
    private String diagnosticRun(String phase) throws Exception {
        ObjectNode definition = (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(7L,UUID.randomUUID().toString(),"Reject storage seam","",definition).get("id");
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
                store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE); store.transitionRun(run,2L,"COMMITTING",phase,COMMIT_CONFIRMED);
            } else if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) store.transitionRun(run,2L,"RUNNING",phase,NONE);
            else assertEquals("RUNNING",phase);
        }
        return run;
    }
}
