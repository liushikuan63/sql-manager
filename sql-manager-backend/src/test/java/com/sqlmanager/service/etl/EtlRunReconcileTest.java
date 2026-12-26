package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class EtlRunReconcileTest {
    private static final String TARGET = repeat('a', 64);
    private static final ObjectMapper JSON = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcTemplate jdbc;
    private EtlFlowStore store;

    @BeforeEach void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-reconcile-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), JSON);
    }

    @Test void b1_noWriteDecisionFailsAndExplicitlyReleasesLocks() throws Exception {
        String run = unknownRun();
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 2);
        for (String phase : new String[]{"BASELINE", "RECHECK"}) {
            String digest = repeat('a', 64);
            String encoded = observation(2, digest, Instant.parse(runUpdate(run)).plusSeconds(1));
            jdbc.update("UPDATE t_etl_run_evidence SET observation_json=?,observation_hash=? WHERE run_id=? AND phase=?",
                    encoded, EtlWatermarkStore.hash(encoded), run, phase);
        }
        Map<String,Object> result = store.reconcileRun(7L, run, 2L, e.recheckId, "TARGET_NO_WRITE_CONFIRMED", "b1-key");
        assertEquals("FAILED", result.get("toStatus"));
        assertEquals(1, count("t_etl_run_reconcile"));
        assertEquals(0, count("t_etl_target_lock"));
        assertEquals(3, countSteps(run, "FAILED"));
    }

    @Test void b2_unrelatedInsertAfterPermitDoesNotProveOurCommit() throws Exception {
        String run = committingRun();
        store.recordWritePermit(run, 2L);
        store.transitionRun(run, 2L, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 3);
        assertCode("ETL_EVIDENCE_INSUFFICIENT", 409, () ->
                store.reconcileRun(7L, run, 2L, e.recheckId, "TARGET_COMMIT_CONFIRMED", "b2-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(3, countSteps(run, "COMMIT_OUTCOME_UNKNOWN"));
        assertEquals(0, count("t_etl_run_reconcile"));
        assertEquals(1, count("t_etl_target_lock"));
    }

    @Test void expiredEvidenceCanBeRefreshedButOnlyTheNewestObservationCanSettle() throws Exception {
        String run = unknownRun();
        String hash = (String) store.getRun(run).get("snapshotHash");
        Evidence original = evidence(run, 2, Instant.now().minusSeconds(901), 2, 2);
        assertCode("ETL_EVIDENCE_STALE", 409, () -> store.reconcileRun(7L, run, 2L,
                original.recheckId, "TARGET_NO_WRITE_CONFIRMED", "expired"));
        EtlRunEvidenceStore evidenceStore = new EtlRunEvidenceStore(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), JSON);
        Instant sampled = Instant.parse(runUpdate(run)).plusSeconds(1);
        Map<String, Object> first = evidenceStore.observe(7L, "refresh-a", run, 2L, hash, TARGET,
                "RECHECK", "COUNT_PK_DIGEST", "OBSERVED", observation(2, TARGET, sampled));
        Map<String, Object> second = evidenceStore.observe(7L, "refresh-b", run, 2L, hash, TARGET,
                "RECHECK", "COUNT_PK_DIGEST", "OBSERVED", observation(2, TARGET, sampled.plusSeconds(1)));
        assertNotEquals(first.get("id"), second.get("id"));
        assertEquals("RECHECK", second.get("phase"));
        assertEquals(4, count("t_etl_run_evidence"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_evidence WHERE id=? AND phase='RECHECK'",
                Integer.class, original.recheckId));
        assertEquals(first, evidenceStore.observe(7L, "refresh-a", run, 2L, hash, TARGET,
                "RECHECK", "COUNT_PK_DIGEST", "OBSERVED", observation(5, TARGET, sampled.plusSeconds(2))));
        assertCode("ETL_EVIDENCE_STALE", 409, () -> store.reconcileRun(7L, run, 2L,
                (String) first.get("id"), "TARGET_NO_WRITE_CONFIRMED", "superseded"));
        assertEquals(1, count("t_etl_target_lock"));
        Map<String, Object> settlement = store.reconcileRun(7L, run, 2L, (String) second.get("id"),
                "TARGET_NO_WRITE_CONFIRMED", "fresh");
        assertEquals("FAILED", settlement.get("toStatus"));
        assertEquals(second.get("id"), jdbc.queryForObject("SELECT evidence_id FROM t_etl_run_reconcile", String.class));
        assertEquals(0, count("t_etl_target_lock"));
    }

    @Test void concurrentRefreshReplaysTheSameKeyWithoutDuplicatingTheObservation() throws Exception {
        String run = unknownRun();
        String hash = (String) store.getRun(run).get("snapshotHash");
        evidence(run, 2, Instant.now().minusSeconds(901), 2, 2);
        EtlRunEvidenceStore observations = new EtlRunEvidenceStore(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), JSON);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Map<String, Object>> refresh = () -> {
                start.await();
                return observations.observe(7L, "same-refresh", run, 2L, hash, TARGET, "RECHECK",
                        "COUNT_PK_DIGEST", "OBSERVED", observation(2, TARGET, Instant.now()));
            };
            Future<Map<String, Object>> first = pool.submit(refresh);
            Future<Map<String, Object>> second = pool.submit(refresh);
            start.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(3, count("t_etl_run_evidence"));
            assertEquals(1, count("t_etl_target_lock"));
        } finally {
            pool.shutdownNow();
        }
    }
    @Test void b2c_commitWithEqualCountIsInsufficient() throws Exception {
        String run=committingRun(); store.recordWritePermit(run,2L);
        store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        Evidence e=evidence(run,2,Instant.parse(runUpdate(run)).plusSeconds(1),2,2);
        assertCode("ETL_EVIDENCE_INSUFFICIENT",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_COMMIT_CONFIRMED","b2c-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(1,count("t_etl_target_lock"));
        assertEquals(0,count("t_etl_run_reconcile"));
    }

    @Test void b3_equalCountOrDigestMismatchFailsWithoutMutation() throws Exception {
        String run = unknownRun();
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 2);
        jdbc.update("UPDATE t_etl_run_evidence SET observation_json=?,observation_hash=? WHERE run_id=? AND phase='RECHECK'",
                observation(2, repeat('b',64), Instant.parse(runUpdate(run)).plusSeconds(1)),
                EtlWatermarkStore.hash(observation(2, repeat('b',64), Instant.parse(runUpdate(run)).plusSeconds(1))), run);
        assertCode("ETL_EVIDENCE_INSUFFICIENT",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b3-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(1,count("t_etl_target_lock"));
        assertEquals(0,count("t_etl_run_reconcile"));
    }

    @Test void b3_observationHashMismatchIsRejectedWithoutMutation() throws Exception {
        String run = unknownRun();
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 3);
        String tampered = observation(3, repeat('b', 64), Instant.parse(runUpdate(run)).plusSeconds(1));
        jdbc.update("UPDATE t_etl_run_evidence SET observation_json=? WHERE run_id=? AND phase='RECHECK'", tampered, run);
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.reconcileRun(7L, run, 2L, e.recheckId, "TARGET_COMMIT_CONFIRMED", "b3-hash-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals(0, count("t_etl_run_reconcile"));
    }

    @Test void b4_staleRecheckOverFifteenMinutesIsRejectedWithoutMutation() throws Exception {
        String run=unknownRun();
        Instant old=Instant.now().minusSeconds(901);
        Evidence e=evidence(run,2,old,2,3);
        assertCode("ETL_EVIDENCE_STALE",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_COMMIT_CONFIRMED","b4-old-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(1,count("t_etl_target_lock"));
    }

    @Test void b4_futureRecheckBeyondAllowedClockSkewIsRejected() throws Exception {
        String run=unknownRun();
        Evidence e=evidence(run,2,Instant.now().plusSeconds(10),2,3);
        assertCode("ETL_EVIDENCE_STALE",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_COMMIT_CONFIRMED","b4-future-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(1,count("t_etl_target_lock"));
    }

    @Test void b4_staleRecheckBeforeUnknownIsRejectedWithoutMutation() throws Exception {
        String run=unknownRun();
        Evidence e=evidence(run,2,Instant.parse(runUpdate(run)).minusSeconds(1),2,3);
        assertCode("ETL_EVIDENCE_STALE",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_COMMIT_CONFIRMED","b4-before-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(1,count("t_etl_target_lock"));
    }

    @Test void b5_multiSinkTargetSetFailsClosed() throws Exception {
        ObjectNode frozen=multiSinkSnapshot(); String flow=UUID.randomUUID().toString();
        String flowId=(String)store.create(7L,"create-b5-"+flow,"multi sink","",frozen.get("definition")).get("id");
        String version=(String)store.publish(7L,flowId,1L,"publish-b5-"+flow,definition->frozen.deepCopy()).get("id");
        String run=(String)store.createRun(7L,flowId,version,"run-b5-"+flow,()->{}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE);store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
        store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE);store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        String hash=(String)store.getRun(run).get("snapshotHash");
        Instant sampled=Instant.parse(runUpdate(run)).plusSeconds(1);
        String base=observation(1,repeat('a',64),sampled), check=observation(2,repeat('a',64),sampled);
        String baseId=EtlWatermarkStore.hash("evidence\\u0000"+run+"\\u0000"+2L+"\\u0000BASELINE");
        String checkId=EtlWatermarkStore.hash("evidence\\u0000"+run+"\\u0000"+2L+"\\u0000RECHECK");
        String target=frozen.path("targetKeys").get(0).asText();
        for(String[] row:new String[][]{{baseId,"BASELINE",base},{checkId,"RECHECK",check}})
            jdbc.update("INSERT INTO t_etl_run_evidence (id,run_id,execution_generation,snapshot_hash,target_key,phase,adapter,verdict_class,observation_json,observation_hash,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    row[0],run,2L,hash,target,row[1],"COUNT_PK_DIGEST","OBSERVED",row[2],EtlWatermarkStore.hash(row[2]),Timestamp.from(Instant.now()));
        assertCode("ETL_EVIDENCE_INSUFFICIENT",409,()->store.reconcileRun(7L,run,2L,checkId,"TARGET_COMMIT_CONFIRMED","b5-multisink"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(2,count("t_etl_target_lock"));
    }






    @Test void b6_concurrentDecisionsHaveExactlyOneWinner() throws Exception {
        String run = unknownRun();
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 2);
        CountDownLatch start=new CountDownLatch(1); ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<String> a=pool.submit(()->decisionAfter(start,run,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b6a"));
            Future<String> b=pool.submit(()->decisionAfter(start,run,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b6b"));
            start.countDown(); String x=a.get(10,TimeUnit.SECONDS), y=b.get(10,TimeUnit.SECONDS);
            assertEquals(1, java.util.Arrays.asList(x,y).stream().filter("OK"::equals).count());
            assertEquals(1,count("t_etl_run_reconcile"));
        } finally { pool.shutdownNow(); }
    }


    @Test void b7_generationDriftAndB8_nonUnknownAreConflicts() throws Exception {
        String run = unknownRun();
        assertCode("ETL_RECONCILE_CONFLICT", 409, () -> store.reconcileRun(7L, run, 1L, "evidence", "TARGET_NO_WRITE_CONFIRMED", "b7-key"));
        store.transitionRun(run, 2L, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", COMMIT_CONFIRMED);
        assertCode("ETL_RECONCILE_CONFLICT", 409, () -> store.reconcileRun(7L, run, 2L, "evidence", "TARGET_COMMIT_CONFIRMED", "b8-key"));
    }

    @Test void b9_rejectResidueBlocksNoWriteAndRetainsLock() throws Exception {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        String flow = UUID.randomUUID().toString();
        String flowId = (String) store.create(7L,"create-b9-"+flow,"reject flow","",snapshot.get("definition")).get("id");
        String version = (String) store.publish(7L,flowId,1L,"publish-b9-"+flow,definition->snapshot.deepCopy()).get("id");
        String run = (String) store.createRun(7L,flowId,version,"run-b9-"+flow,()->{}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE);
        store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
        store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE);
        store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        String hash = (String) store.getRun(run).get("snapshotHash");
        Evidence e = evidence(run,2,Instant.parse(runUpdate(run)).plusSeconds(1),2,2);
        String evidenceTarget = snapshot.path("targetKeys").get(0).asText();
        jdbc.update("UPDATE t_etl_run_evidence SET target_key=? WHERE run_id=?", evidenceTarget, run);
        for (String phase : new String[]{"BASELINE","RECHECK"}) {
            String encoded=observation(2,repeat('a',64),Instant.parse(runUpdate(run)).plusSeconds(1));
            jdbc.update("UPDATE t_etl_run_evidence SET observation_json=?,observation_hash=? WHERE run_id=? AND phase=?",
                    encoded,EtlWatermarkStore.hash(encoded),run,phase);
        }
        EtlRejectArtifactContract.Plan rejectPlan = EtlRejectSnapshotContract.derive(snapshot,run,2L,hash);
        ObjectNode confirmed=EtlRejectArtifactContractTest.value("CONFIRMED",EtlRejectArtifactContractTest.descriptor(rejectPlan));
        jdbc.update("INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES(?,?,?,?,?,?)",
                run,2L,hash,rejectPlan.storageBindingHash(),confirmed.toString(),Timestamp.from(Instant.now()));
        assertCode("ETL_STATE_CONFLICT",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b9-key"));
        assertEquals(1,count("t_etl_target_lock"));
    }

    @Test void b9_confirmedRejectCannotProvePrimaryCommit() throws Exception {
        ObjectNode snapshot=EtlRejectSnapshotContractTest.snapshot();
        String flow=UUID.randomUUID().toString();
        String flowId=(String)store.create(7L,"create-b9-commit-"+flow,"reject commit","",snapshot.get("definition")).get("id");
        String version=(String)store.publish(7L,flowId,1L,"publish-b9-commit-"+flow,definition->snapshot.deepCopy()).get("id");
        String run=(String)store.createRun(7L,flowId,version,"run-b9-commit-"+flow,()->{}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE); store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
        store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE); store.recordWritePermit(run,2L);
        store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        String hash=(String)store.getRun(run).get("snapshotHash");
        Evidence e=evidence(run,2,Instant.parse(runUpdate(run)).plusSeconds(1),1,2);
        String target=snapshot.path("targetKeys").get(0).asText();
        jdbc.update("UPDATE t_etl_run_evidence SET target_key=? WHERE run_id=?",target,run);
        EtlRejectArtifactContract.Plan plan=EtlRejectSnapshotContract.derive(snapshot,run,2L,hash);
        ObjectNode confirmed=EtlRejectArtifactContractTest.value("CONFIRMED",EtlRejectArtifactContractTest.descriptor(plan));
        jdbc.update("INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES(?,?,?,?,?,?)",
                run,2L,hash,plan.storageBindingHash(),confirmed.toString(),Timestamp.from(Instant.now()));
        assertCode("ETL_EVIDENCE_INSUFFICIENT", 409, () ->
                store.reconcileRun(7L, run, 2L, e.recheckId, "TARGET_COMMIT_CONFIRMED", "b9-commit-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(1, count("t_etl_target_lock"));
        assertEquals(0, count("t_etl_run_reconcile"));
    }


    @Test void b10_databaseFailureRollsBackRunAndLockChanges() throws Exception {
        String run=committingRun(); store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        Evidence e=evidence(run,2,Instant.parse(runUpdate(run)).plusSeconds(1),2,2);
        for (String phase : new String[]{"BASELINE", "RECHECK"}) {
            String encoded = observation(2,repeat('a',64),Instant.parse(runUpdate(run)).plusSeconds(1));
            jdbc.update("UPDATE t_etl_run_evidence SET observation_json=?,observation_hash=? WHERE run_id=? AND phase=?",
                    encoded,EtlWatermarkStore.hash(encoded),run,phase);
        }
        jdbc.execute("DROP TABLE t_etl_run_reconcile");
        assertCode("ETL_STORE_UNAVAILABLE",503,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b10-key"));
        assertEquals("COMMIT_OUTCOME_UNKNOWN",store.getRun(run).get("status"));
        assertEquals(3,countSteps(run,"COMMIT_OUTCOME_UNKNOWN"));
        assertEquals(1,count("t_etl_target_lock"));
    }


    @Test void b11_idempotentReplayReturnsSameIdAndChangedBodyConflicts() throws Exception {
        String run = unknownRun();
        Evidence e = evidence(run, 2, Instant.parse(runUpdate(run)).plusSeconds(1), 2, 2);
        Map<String,Object> first=store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b11-same-key");
        Map<String,Object> replay=store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_NO_WRITE_CONFIRMED","b11-same-key");
        assertEquals(first.get("id"),replay.get("id"));
        assertTrue(String.valueOf(first.get("id")).length()>0);
        assertCode("ETL_IDEMPOTENCY_CONFLICT",409,()->store.reconcileRun(7L,run,2L,e.recheckId,"TARGET_COMMIT_CONFIRMED","b11-same-key"));
        assertEquals(1,count("t_etl_run_reconcile"));
    }

    private static ObjectNode multiSinkSnapshot() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion",2);
        com.fasterxml.jackson.databind.node.ArrayNode nodes=graph.putArray("nodes");
        com.fasterxml.jackson.databind.node.ArrayNode fields=JSON.createArrayNode();
        fields.addObject().put("name","id").put("type","INT64").put("nullable",false);
        nodes.addObject().put("id","read_a").put("kind","FILE_SOURCE").putObject("config")
                .put("assetId","00000000-0000-8000-8000-000000000001").put("format","CSV").set("fields",fields.deepCopy());
        nodes.addObject().put("id","project").put("kind","MAP").putObject("config").putArray("mappings")
                .addObject().put("source","id").put("target","id");
        nodes.addObject().put("id","write_a").put("kind","JDBC_SINK").putObject("config").put("dataSourceId",2).put("schema","public").put("table","out_a");
        nodes.addObject().put("id","write_b").put("kind","JDBC_SINK").putObject("config").put("dataSourceId",2).put("schema","public").put("table","out_b");
        com.fasterxml.jackson.databind.node.ArrayNode edges=graph.putArray("edges");
        edges.addObject().put("id","a").put("source","read_a").put("target","project").put("sourcePort","out").put("targetPort","in");
        edges.addObject().put("id","b").put("source","project").put("target","write_a").put("sourcePort","out").put("targetPort","in");
        edges.addObject().put("id","c").put("source","project").put("target","write_b").put("sourcePort","out").put("targetPort","in");
        ObjectNode definition=EtlDagContract.validate(graph), compiled=EtlDagPlanner.compile(definition);
        ObjectNode snapshot=JSON.createObjectNode().put("protocolVersion",2).put("capabilityVersion",EtlDagPlanner.MULTI_SINK_CAPABILITY);
        snapshot.set("definition",definition);
        ObjectNode plan=snapshot.putObject("plan");
        JsonNode sourceConfig=definition.at("/nodes/0/config");
        plan.putArray("sources").addObject().put("nodeId","read_a").put("assetId",sourceConfig.path("assetId").asText())
                .put("sizeBytes",100).put("sha256",repeat('a',64)).put("storageIdentity",repeat('b',64))
                .put("format",sourceConfig.path("format").asText()).set("fields",sourceConfig.path("fields").deepCopy());
        plan.set("steps",compiled.get("steps"));
        com.fasterxml.jackson.databind.node.ArrayNode sinks=plan.putArray("sinks");
        for(int i=0;i<2;i++){
            String node="write_"+(char)('a'+i); JsonNode output=compiled.at("/sinks/"+i+"/outputFields");
            ObjectNode sink=sinks.addObject().put("nodeId",node).put("connectionId",2).put("configurationHash",repeat('c',64))
                    .put("dialect","POSTGRESQL").put("catalog","warehouse").put("schema","public")
                    .put("table","out_"+(char)('a'+i)).put("tableIdentity",repeat(i==0?'d':'f',64))
                    .put("serverIdentity",repeat('e',64)).put("driverName","PostgreSQL JDBC Driver")
                    .put("driverVersion","42.7.1").put("serverMajorVersion",16);
            sink.putArray("columns"); sink.putArray("primaryKeys"); sink.set("outputFields",output.deepCopy());
            sink.set("mappings",EtlChainPlanner.identityMappings(output));
            sink.set("budgets",definition.at("/nodes/"+(2+i)+"/config").deepCopy());
        }
        snapshot.putArray("connections").addObject().put("id",2).put("configurationHash",repeat('c',64)).put("credentialRef","datasource:2");
        snapshot.putArray("targetKeys").add(repeat('d',64)).add(repeat('f',64));
        return snapshot;
    }
    private String decisionAfter(CountDownLatch start,String run,String evidenceId,String decision,String key) throws Exception {
        start.await(); try { store.reconcileRun(7L,run,2L,evidenceId,decision,key); return "OK"; }
        catch(EtlFlowException failure) { return failure.getCode(); }
    }
    private String unknownRun() throws Exception {
        String run=committingRun();
        store.transitionRun(run,2L,"COMMITTING","COMMIT_OUTCOME_UNKNOWN",NONE);
        return run;
    }

    private String committingRun() throws Exception {
        String flow = UUID.randomUUID().toString();
        String flowId = (String) store.create(7L, "create-"+flow, "reconcile", "", graph()).get("id");
        String version = (String) store.publish(7L, flowId, 1L, "publish-"+flow, definition -> snapshot(graph())).get("id");
        String run = (String) store.createRun(7L, flowId, version, "run-"+flow, () -> {}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE);
        store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
        store.transitionRun(run,2L,"RUNNING","COMMITTING",NONE);
        return run;
    }

    private Evidence evidence(String run,long generation,Instant sampled,long baselineCount,long recheckCount) {
        String hash = (String) store.getRun(run).get("snapshotHash");
        String baseId = EtlWatermarkStore.hash("evidence\u0000"+run+"\u0000"+generation+"\u0000BASELINE");
        String checkId = EtlWatermarkStore.hash("evidence\u0000"+run+"\u0000"+generation+"\u0000RECHECK");
        String base = observation(baselineCount,repeat('a',64),sampled);
        String check = observation(recheckCount,repeat('a',64),sampled);
        jdbc.update("INSERT INTO t_etl_run_evidence (id,run_id,execution_generation,snapshot_hash,target_key,phase,adapter,verdict_class,observation_json,observation_hash,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                baseId,run,generation,hash,TARGET,"BASELINE","COUNT_PK_DIGEST","OBSERVED",base,EtlWatermarkStore.hash(base),Timestamp.from(Instant.now()));
        jdbc.update("INSERT INTO t_etl_run_evidence (id,run_id,execution_generation,snapshot_hash,target_key,phase,adapter,verdict_class,observation_json,observation_hash,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                checkId,run,generation,hash,TARGET,"RECHECK","COUNT_PK_DIGEST","OBSERVED",check,EtlWatermarkStore.hash(check),Timestamp.from(Instant.now()));
        return new Evidence(checkId);
    }
    private static String observation(long count,String digest,Instant sampled) {
        return "{\"count\":"+count+",\"pkDigest\":\""+digest+"\",\"sampledAt\":\""+sampled+"\"}";
    }
    private String runUpdate(String run) { return (String)store.getRun(run).get("updateTime"); }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class); }
    private int countSteps(String run,String status) { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status=?",Integer.class,run,status); }
    private static void assertCode(String code,int status,org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure=assertThrows(EtlFlowException.class,action); assertEquals(code,failure.getCode()); assertEquals(status,failure.getStatus());
    }
    private static final class Evidence { final String recheckId; Evidence(String id){recheckId=id;} }
    private static ObjectNode graph() {
        try { return (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"map\",\"kind\":\"MAP\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}"); }
        catch(Exception failure){throw new AssertionError(failure);}
    }
    private static ObjectNode snapshot(ObjectNode definition) {
        ObjectNode snapshot=JSON.createObjectNode().put("protocolVersion",1); snapshot.set("definition",definition.deepCopy());
        snapshot.putArray("connections"); snapshot.putArray("targetKeys").add(TARGET); return snapshot;
    }
    private static String repeat(char c,int n){StringBuilder b=new StringBuilder(n);for(int i=0;i<n;i++)b.append(c);return b.toString();}
}
