package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static com.sqlmanager.service.etl.EtlRejectArtifactCapacityTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Actual private files plus owning H2 transactions. No selected role-frame/runtime activation. */
class EtlRejectConfirmationTest extends EtlResultSummaryFixture {
    private static final String SESSION_NONCE = repeat('a',64);
    @TempDir Path temporary;

    @Override EtlFlowStore newStore() {
        return new EtlFlowStore(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),json);
    }
    String confirmationJdbcUrl() { return dataSource.getURL(); }
    String confirmationJdbcUser() { return dataSource.getUser(); }
    String confirmationJdbcPassword() { return dataSource.getPassword(); }

    @BeforeEach void requireNativeFiles() {
        assumeTrue(nativeHost(), "Confirmation requires actual POSIX files; skipped is not a passed confirmation");
    }

    @Test void malformedTypedContentAndFalseRowCountFailBeforeSidecarSqlAckOrControlChanges() throws Exception {
        for (String damage : Arrays.asList("missing-envelope", "wrong-type", "row-count")) {
            Case value = fixture(store);
            String body = "missing-envelope".equals(damage) ? "{}\n" : envelope(value.plan, 0);
            if ("wrong-type".equals(damage)) body = body.replace("\"id\":0", "\"id\":\"private-row\"");
            ObjectNode candidate = descriptor(value.plan, body);
            if ("row-count".equals(damage)) candidate.put("rowCount", 2);
            Object before = controls();
            value.session.permit(candidate, 1L);
            write(data(value.root, candidate), body);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> value.session.confirmAndAcknowledge(2L, output));
            assertEquals(0, output.size());
            assertFalse(Files.exists(sidecar(value.root, candidate)));
            assertTrue(Files.exists(data(value.root, candidate)));
            assertEquals(0, rejectCount(observer(), value.run));
            assertNoPrimaryObservations(observer(), value.run);
            assertEquals(before, controls());
            assertEquals("RUNNING", store.getRun(value.run).get("status"));
            assertThrows(IOException.class, () -> value.session.confirmAndAcknowledge(2L, output));
            assertEquals(0, output.size());
        }
    }

    @Test void independentConnectionSeesOnlyConfirmedFactBeforeFirstAckByte() throws Exception {
        Case value = fixture(store);
        Object before = controls();
        ByteArrayOutputStream permission = new ByteArrayOutputStream();
        value.session.permitAndAcknowledge(value.candidate, 7L, permission);
        assertTrue(value.session.permissionMayHaveReachedWorker());
        assertEquals(0, rejectCount(jdbc, value.run));
        write(data(value.root,value.candidate), "");
        BeforeAckOutput output = new BeforeAckOutput(value);

        ObjectNode observation = value.session.confirmAndAcknowledge(8L, output);

        assertTrue(output.observed);
        assertEquals(before, controls());
        assertEquals("CONFIRMED", observation.path("status").asText());
        assertJson(value.candidate, observation.get("artifact"));
        ObjectNode ack = (ObjectNode)json.readTree(output.toByteArray());
        assertEquals(8, ack.size());
        assertEquals("ACK",ack.path("type").asText());
        assertEquals("ACKNOWLEDGED",ack.path("decision").asText());
        assertEquals(value.run,ack.path("runId").asText());
        assertEquals(value.hash,ack.path("snapshotHash").asText());
        assertEquals(SESSION_NONCE,ack.path("nonce").asText());
        assertEquals(8L,ack.path("seq").longValue());
        assertEquals(2L,ack.path("generation").longValue());
    }

    @Test void exceptionAfterActualRejectInsertRollsBackSqlAndEmitsNoAckButKeepsDurableSidecar() throws Exception {
        AtomicBoolean inserted = new AtomicBoolean();
        JdbcTemplate faulty = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql,Object... args) {
                int count=super.update(sql,args);
                if(sql.startsWith("INSERT INTO t_etl_run_reject")) {
                    assertEquals(1,count); inserted.set(true);
                    assertEquals(1,queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?",Integer.class,args[0]));
                    throw new DataAccessResourceFailureException("after actual first role fact INSERT");
                }
                return count;
            }
        };
        Case value=fixture(new EtlFlowStore(faulty,new DataSourceTransactionManager(jdbc.getDataSource()),json));
        value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),"");
        ByteArrayOutputStream output=new ByteArrayOutputStream(); Object before=controls();
        assertCode("ETL_STORE_UNAVAILABLE",503,()->value.session.confirmAndAcknowledge(2L,output));
        assertTrue(inserted.get()); assertEquals(0,output.size()); assertEquals(0,rejectCount(observer(),value.run));
        assertEquals(before,controls()); assertTrue(Files.exists(sidecar(value.root,value.candidate)));
        assertJson(value.candidate,value.artifacts.inspect(value.plan,value.candidate.path("artifactId").asText()));
        assertThrows(IOException.class,()->value.session.confirmAndAcknowledge(2L,output));
    }

    @Test void transactionCommitFailureAfterInsertCannotEmitAckOrDeletePublishedFiles() throws Exception {
        AtomicBoolean armed=new AtomicBoolean(); AtomicBoolean reached=new AtomicBoolean();
        DataSourceTransactionManager manager=new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                if(armed.compareAndSet(true,false)) {
                    reached.set(true);
                    assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject",Integer.class));
                    throw new TransactionSystemException("injected before JDBC commit");
                }
                super.doCommit(status);
            }
        };
        manager.setRollbackOnCommitFailure(true);
        Case value=fixture(new EtlFlowStore(jdbc,manager,json));
        value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),""); armed.set(true);
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        assertCode("ETL_STORE_UNAVAILABLE",503,()->value.session.confirmAndAcknowledge(2L,output));
        assertTrue(reached.get()); assertEquals(0,output.size()); assertEquals(0,rejectCount(observer(),value.run));
        assertTrue(Files.exists(data(value.root,value.candidate))); assertTrue(Files.exists(sidecar(value.root,value.candidate)));
    }

    @Test void ackWriteAndFlushLossKeepCommittedFactAndOneShotState() throws Exception {
        for(boolean failFlush:new boolean[]{false,true}) {
            Case value=fixture(store); value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),"");
            AtomicBoolean attempted=new AtomicBoolean();
            OutputStream output=new OutputStream() {
                @Override public void write(int b) throws IOException { attempted.set(true); if(!failFlush) throw new IOException("ACK write lost"); }
                @Override public void flush() throws IOException { if(failFlush) throw new IOException("ACK flush lost"); }
            };
            assertThrows(IOException.class,()->value.session.confirmAndAcknowledge(2L,output));
            assertTrue(attempted.get()); assertEquals(1,rejectCount(observer(),value.run));
            assertTrue(Files.exists(sidecar(value.root,value.candidate)));
            assertThrows(IOException.class,()->value.session.confirmAndAcknowledge(2L,new ByteArrayOutputStream()));
        }
    }

    @Test void permissionAckLossIsStickyAndStillAllowsTheSamePublishedFact() throws Exception {
        for(boolean failFlush:new boolean[]{false,true}) {
            Case value=fixture(store);
            AtomicBoolean firstByte=new AtomicBoolean(),flushed=new AtomicBoolean();
            OutputStream lost=new OutputStream() {
                @Override public void write(int b) throws IOException {
                    assertTrue(value.session.permissionMayHaveReachedWorker(),"Sticky before the first ACK byte");
                    firstByte.set(true);
                    if(!failFlush) throw new IOException("permission write may have reached worker");
                }
                @Override public void flush() throws IOException {
                    assertTrue(value.session.permissionMayHaveReachedWorker());
                    flushed.set(true);
                    if(failFlush) throw new IOException("permission flush may have reached worker");
                }
            };
            assertThrows(IOException.class,()->value.session.permitAndAcknowledge(value.candidate,1L,lost));
            assertTrue(firstByte.get()); assertEquals(failFlush,flushed.get());
            assertTrue(value.session.permissionMayHaveReachedWorker());
            assertThrows(IOException.class,()->value.session.permit(value.candidate,1L));
            write(data(value.root,value.candidate),"");
            assertEquals("CONFIRMED",value.session.confirmAndAcknowledge(2L,new ByteArrayOutputStream()).path("status").asText());
        }
    }

    @Test void cancellationBeforePermitDeniesItButAfterPermitPreservesFactAndReservation() throws Exception {
        Case denied=fixture(store); store.transitionRun(denied.run,2L,"RUNNING","CANCEL_REQUESTED",NONE);
        assertCode("ETL_STATE_CONFLICT",409,()->denied.session.permit(denied.candidate,1L));
        assertFalse(denied.session.permissionMayHaveReachedWorker()); assertEquals(0,rejectCount(jdbc,denied.run));
        Case permitted=fixture(store); permitted.session.permit(permitted.candidate,1L);
        store.transitionRun(permitted.run,2L,"RUNNING","CANCEL_REQUESTED",NONE);
        Object locks=jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?",permitted.run);
        write(data(permitted.root,permitted.candidate),"");
        permitted.session.confirmAndAcknowledge(2L,new ByteArrayOutputStream());
        assertEquals("CANCEL_REQUESTED",store.getRun(permitted.run).get("status"));
        assertEquals(locks,jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?",permitted.run));
        assertNoPrimaryObservations(jdbc,permitted.run);
    }

    @Test void terminalGenerationHashStepAndRootLockChangesDenyFactBeforeSidecarOrAck() throws Exception {
        for(String damage:Arrays.asList("terminal","generation","hash","step","lock")) {
            Case value=fixture(store); value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),"");
            if("terminal".equals(damage)) store.transitionRun(value.run,2L,"RUNNING","FAILED",PRE_COMMIT_ROLLBACK_CONFIRMED);
            else if("generation".equals(damage)) jdbc.update("UPDATE t_etl_run SET execution_generation=3 WHERE id=?",value.run);
            else if("hash".equals(damage)) jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?",repeat('f',64),value.run);
            else if("step".equals(damage)) jdbc.update("UPDATE t_etl_step_run SET execution_generation=3 WHERE run_id=?",value.run);
            else jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?",value.run);
            ByteArrayOutputStream output=new ByteArrayOutputStream();
            assertCode("ETL_STATE_CONFLICT",409,()->value.session.confirmAndAcknowledge(2L,output));
            assertEquals(0,output.size()); assertEquals(0,rejectCount(jdbc,value.run));
            assertFalse(Files.exists(sidecar(value.root,value.candidate)));
        }
    }

    @Test void admissionGateDescriptorAndSequenceDenialsStayOneShotWithoutSideEffects() throws Exception {
        Case value=fixture(store);
        ObjectNode wrong=value.candidate.deepCopy().put("role","PRIMARY");
        assertCode("ETL_INVALID_REJECT_ARTIFACT",422,()->value.session.permit(wrong,1L));
        assertThrows(IOException.class,()->value.session.permit(value.candidate,1L));
        EtlAdmissionGuard denied=mock(EtlAdmissionGuard.class);
        doThrow(new EtlFlowException("ETL_ADMISSION_DENIED",503)).when(denied).checkWorkerMayWrite();
        EtlRejectConfirmation guarded=value.session(store,denied,TestExecutionGate.ready());
        assertThrows(EtlFlowException.class,()->guarded.permit(value.candidate,1L));
        EtlRejectConfirmation unready=value.session(store,mock(EtlAdmissionGuard.class),new RuntimeExecutionGate(60000,()->0L));
        assertThrows(RuntimeException.class,()->unready.permit(value.candidate,1L));
        EtlRejectConfirmation valid=value.session(store,mock(EtlAdmissionGuard.class),TestExecutionGate.ready());
        valid.permit(value.candidate,7L);
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        assertThrows(IOException.class,()->valid.confirmAndAcknowledge(7L,output));
        assertThrows(IOException.class,()->valid.confirmAndAcknowledge(-1L,output));
        assertEquals(0,output.size()); assertEquals(0,rejectCount(jdbc,value.run));
        assertFalse(Files.exists(sidecar(value.root,value.candidate)));
    }

    @Test void typedPermitCannotBeReboundToAnotherIssuerNonceOrRequestSequence() throws Exception {
        Case value=fixture(store);
        EtlFlowStore.RejectPermit permit=store.permitRejectPublication(value.run,2L,value.hash,SESSION_NONCE,7L,
                value.candidate,value.artifacts,mock(EtlAdmissionGuard.class),TestExecutionGate.ready());
        write(data(value.root,value.candidate),"");
        assertCode("ETL_STATE_CONFLICT",409,()->newStore().confirmRejectPublication(permit,SESSION_NONCE,7L));
        assertCode("ETL_STATE_CONFLICT",409,()->store.confirmRejectPublication(permit,repeat('b',64),7L));
        assertCode("ETL_STATE_CONFLICT",409,()->store.confirmRejectPublication(permit,SESSION_NONCE,8L));
        assertFalse(Files.exists(sidecar(value.root,value.candidate))); assertEquals(0,rejectCount(jdbc,value.run));
        ObjectNode frozenCandidate=value.candidate.deepCopy();
        value.candidate.put("sha256",repeat('f',64));
        assertJson(frozenCandidate,store.confirmRejectPublication(permit,SESSION_NONCE,7L).get("artifact"));
        Object before=jdbc.queryForList("SELECT * FROM t_etl_run_reject WHERE id=?",value.run);
        store.confirmRejectPublication(permit,SESSION_NONCE,7L);
        assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_reject WHERE id=?",value.run));
    }

    @Test void runLockBlocksTerminalBeforeFileIoAndAfterDurableSidecarUntilConfirmationCommit() throws Exception {
        CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1),terminalAttempted=new CountDownLatch(1);
        CountDownLatch inserted=new CountDownLatch(1),commitRelease=new CountDownLatch(1);
        AtomicBoolean armed=new AtomicBoolean();
        JdbcTemplate blocked=new JdbcTemplate(jdbc.getDataSource()) {
            @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args) {
                List<T> result=super.query(sql,mapper,args);
                if(sql.contains(" FROM t_etl_flow_version WHERE")&&armed.compareAndSet(true,false)) {
                    locked.countDown();
                    try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
                    catch(InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
                }
                return result;
            }
            @Override public int update(String sql,Object... args) {
                int count=super.update(sql,args);
                if(sql.startsWith("INSERT INTO t_etl_run_reject")) {
                    assertEquals(1,count); inserted.countDown();
                    try { assertTrue(commitRelease.await(10,TimeUnit.SECONDS)); }
                    catch(InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
                }
                return count;
            }
        };
        EtlFlowStore owner=new EtlFlowStore(blocked,new DataSourceTransactionManager(jdbc.getDataSource()),json);
        Case value=fixture(owner); value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),""); armed.set(true);
        JdbcTemplate terminalJdbc=new JdbcTemplate(jdbc.getDataSource()) {
            @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args) {
                if(sql.contains(" FROM t_etl_run WHERE")&&sql.endsWith(" FOR UPDATE")) terminalAttempted.countDown();
                return super.query(sql,mapper,args);
            }
        };
        EtlFlowStore terminalStore=new EtlFlowStore(terminalJdbc,new DataSourceTransactionManager(jdbc.getDataSource()),json);
        ExecutorService threads=Executors.newFixedThreadPool(2);
        try {
            Future<?> confirm=threads.submit(()->{ try {value.session.confirmAndAcknowledge(2L,new ByteArrayOutputStream());}
                catch(IOException error) {throw new RuntimeException(error);} });
            assertTrue(locked.await(5,TimeUnit.SECONDS));
            Future<?> terminal=threads.submit(()->terminalStore.transitionRun(value.run,2L,"RUNNING","FAILED",PRE_COMMIT_ROLLBACK_CONFIRMED));
            assertTrue(terminalAttempted.await(5,TimeUnit.SECONDS));
            assertThrows(TimeoutException.class,()->terminal.get(200,TimeUnit.MILLISECONDS));
            assertFalse(Files.exists(sidecar(value.root,value.candidate))); assertEquals(0,rejectCount(observer(),value.run));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?",Integer.class,value.run));
            release.countDown(); assertTrue(inserted.await(5,TimeUnit.SECONDS));
            assertTrue(Files.exists(sidecar(value.root,value.candidate)));
            assertEquals(0,rejectCount(observer(),value.run));
            assertThrows(TimeoutException.class,()->terminal.get(200,TimeUnit.MILLISECONDS));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?",Integer.class,value.run));
            commitRelease.countDown(); confirm.get(5,TimeUnit.SECONDS); terminal.get(5,TimeUnit.SECONDS);
            assertEquals("FAILED",store.getRun(value.run).get("status")); assertEquals(1,rejectCount(observer(),value.run));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?",Integer.class,value.run));
            assertTrue(Files.exists(sidecar(value.root,value.candidate)));
        } finally { release.countDown(); commitRelease.countDown(); threads.shutdownNow(); assertTrue(threads.awaitTermination(5,TimeUnit.SECONDS)); }
    }

    @Test void laterUnknownResultPreservesIndependentConfirmedFactAfterMainRollback() throws Exception {
        Case value=fixture(store); value.session.permit(value.candidate,1L); write(data(value.root,value.candidate),"");
        ObjectNode confirmed=value.session.confirmAndAcknowledge(2L,new ByteArrayOutputStream());
        store.transitionRun(value.run,2L,"RUNNING","FAILED",PRE_COMMIT_ROLLBACK_CONFIRMED);
        Object before=jdbc.queryForList("SELECT * FROM t_etl_run_reject WHERE id=?",value.run);
        ObjectNode diagnostics=json.createObjectNode().put("version",1).put("eventsTruncated",false);
        for(JsonNode node:value.snapshot.at("/definition/nodes")) diagnostics.withArray("nodes").addObject()
                .put("nodeId",node.path("id").asText()).put("kind",node.path("kind").asText())
                .put("input",0).put("output",0).put("dropped",0).put("rejected",0).putNull("error");
        diagnostics.putArray("events");
        ObjectNode unknown=json.createObjectNode().put("schemaVersion",1).put("status","UNKNOWN"); unknown.putNull("artifact");
        store.recordResultObservation(value.run,2L,value.hash,observation("FAILED","INVALID_VALUE","ROLLED_BACK"),diagnostics,unknown);
        assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_reject WHERE id=?",value.run));
        assertJson(confirmed,store.getRejectArtifactObservation(value.run,2L,value.hash));
        assertEquals("FAILED",store.getRun(value.run).get("status")); assertEquals("ROLLED_BACK",summary(value.run).path("targetState").asText());
        assertTrue(store.hasTargetLocks(), "A durable role fact alone does not prove that the child has exited");
    }

    @Test void actualOwnershipDataSourceDeniesLostLeaseBeforeIoAfterSidecarAndBeforeCommit() throws Exception {
        for(String phase:Arrays.asList("before-connection","before-insert","before-commit")) {
            RuntimeExecutionGate gate=TestExecutionGate.ready();
            HikariDataSource pool=new HikariDataSource();
            pool.setJdbcUrl(confirmationJdbcUrl()); pool.setUsername(confirmationJdbcUser()); pool.setPassword(confirmationJdbcPassword());
            Class<?> type=Class.forName("com.sqlmanager.config.RuntimeManagementConfiguration$OwnershipDataSource");
            java.lang.reflect.Constructor<?> constructor=type.getDeclaredConstructor(HikariDataSource.class,RuntimeExecutionGate.class);
            constructor.setAccessible(true);
            javax.sql.DataSource owned=(javax.sql.DataSource)constructor.newInstance(pool,gate);
            AtomicBoolean reached=new AtomicBoolean();
            try {
                JdbcTemplate wrapped=new JdbcTemplate(owned) {
                    @Override public int update(String sql,Object... args) {
                        if(sql.startsWith("INSERT INTO t_etl_run_reject")&&"before-insert".equals(phase)) {
                            reached.set(true); gate.failClosed("TEST_OWNERSHIP_LOST");
                        }
                        int count=super.update(sql,args);
                        if(sql.startsWith("INSERT INTO t_etl_run_reject")&&"before-commit".equals(phase)) {
                            assertEquals(1,count); reached.set(true); gate.failClosed("TEST_OWNERSHIP_LOST");
                        }
                        return count;
                    }
                };
                EtlFlowStore owner=new EtlFlowStore(wrapped,new DataSourceTransactionManager(owned),json);
                Case value=fixture(owner);
                EtlRejectConfirmation session=value.session(owner,mock(EtlAdmissionGuard.class),gate);
                session.permit(value.candidate,1L); write(data(value.root,value.candidate),"");
                if("before-connection".equals(phase)) gate.failClosed("TEST_OWNERSHIP_LOST");
                ByteArrayOutputStream output=new ByteArrayOutputStream();
                assertThrows(RuntimeException.class,()->session.confirmAndAcknowledge(2L,output));
                assertEquals(0,output.size());
                assertEquals(!"before-connection".equals(phase),reached.get());
                assertEquals(!"before-connection".equals(phase),Files.exists(sidecar(value.root,value.candidate)));
            } finally { ((AutoCloseable)owned).close(); }
            // The actual pool has returned/closed its connection before this independent read.
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject",Integer.class));
        }
    }

    private Case fixture(EtlFlowStore owner) throws Exception {
        Path root=privateRoot(temporary); ObjectNode snapshot=frozen(root);
        String flow=(String)store.create(7L,UUID.randomUUID().toString(),"Reject confirmation","",snapshot.get("definition")).get("id");
        Map<String,Object> version=store.publish(7L,flow,1L,"publish",graph->snapshot.deepCopy());
        String run=(String)store.createRun(7L,flow,(String)version.get("id"),"run",()->{}).get("id");
        store.transitionRun(run,1L,"QUEUED","STARTING",NONE); store.transitionRun(run,2L,"STARTING","RUNNING",NONE);
        return new Case(root,snapshot,run,owner);
    }
    private final class Case {
        final Path root; final ObjectNode snapshot,candidate; final String run,hash;
        final EtlRejectArtifactContract.Plan plan; final EtlRejectArtifactStore artifacts; final EtlRejectConfirmation session;
        Case(Path root,ObjectNode snapshot,String run,EtlFlowStore owner) {
            this.root=root; this.snapshot=snapshot; this.run=run; this.hash=hash(run);
            this.plan=EtlRejectSnapshotContract.derive(snapshot,run,2L,hash); this.candidate=descriptor(plan,"");
            this.artifacts=new EtlRejectArtifactStore(root.toString());
            this.session=session(owner,mock(EtlAdmissionGuard.class),TestExecutionGate.ready());
        }
        EtlRejectConfirmation session(EtlFlowStore owner,EtlAdmissionGuard admission,RuntimeExecutionGate gate) {
            return new EtlRejectConfirmation(owner,artifacts,admission,gate,run,2L,hash,SESSION_NONCE);
        }
    }
    private JdbcTemplate observer() {
        return new JdbcTemplate(new DriverManagerDataSource(confirmationJdbcUrl(),confirmationJdbcUser(),confirmationJdbcPassword()));
    }
    private static int rejectCount(JdbcTemplate jdbc,String run) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?",Integer.class,run);
    }
    private static void assertNoPrimaryObservations(JdbcTemplate jdbc,String run) {
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?",Integer.class,run));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics WHERE id=?",Integer.class,run));
    }
    private final class BeforeAckOutput extends ByteArrayOutputStream {
        private final Case value; boolean observed;
        BeforeAckOutput(Case value) { this.value=value; }
        @Override public synchronized void write(byte[] bytes,int offset,int length) {
            if(!observed) {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                JdbcTemplate independent=observer(); assertEquals(1,rejectCount(independent,value.run));
                assertNoPrimaryObservations(independent,value.run);
                assertEquals("RUNNING",independent.queryForObject("SELECT status FROM t_etl_run WHERE id=?",String.class,value.run));
                observed=true;
            }
            super.write(bytes,offset,length);
        }
    }
}
