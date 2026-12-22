package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NONE;
import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED;
import static com.sqlmanager.service.etl.EtlRunSession.SupervisorStop.TIMEOUT;
import static com.sqlmanager.service.etl.EtlRunSession.SupervisorStop.WORKER_EXITED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real run admission, supervisor, child process, protocol and H2 transactions. No external DB. */
@Timeout(25)
class EtlSupervisorStopFactsTest extends EtlResultSummaryFixture {
    @TempDir Path directory;

    @Test
    void hardDeadlineKillsBlockedChildAndPersistsOnlyTimeout() throws Exception {
        String run = supervise('T');
        assertEquals("TIMEOUT", newStore().getRunFacts(run).get("errorCode"));
        assertEquals("TIMEOUT", terminal(run).path("supervisorStopCode").asText());
    }

    @Test
    void unexpectedEofAfterRealHelloAndStartPersistsOnlyWorkerExit() throws Exception {
        String run = supervise('E');
        assertEquals("WORKER_EXITED", newStore().getRunFacts(run).get("errorCode"));
        assertEquals("WORKER_EXITED", terminal(run).path("supervisorStopCode").asText());
    }

    @Test
    void malformedHelloIsNotEvidenceOfDeadlineOrExit() throws Exception {
        String run = supervise('M');
        assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
        assertFalse(terminal(run).has("supervisorStopCode"));
    }

    @Test
    void liveChildClosingStdoutIsNotProofOfWorkerExit() throws Exception {
        String run = supervise('L');
        assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
        assertFalse(terminal(run).has("supervisorStopCode"));
    }

    @Test
    void cancellationWinsEvenIfItRacesTheSupervisorsTerminalCas() throws Exception {
        String run = runIn("STARTING");
        EtlFlowStore racing = spy(store);
        doAnswer(call -> {
            store.transitionRun(run, 2L, "STARTING", "CANCEL_REQUESTED", NONE);
            return call.callRealMethod();
        }).when(racing).transitionRun(run, 2L, "STARTING", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED, hash(run), TIMEOUT);
        new EtlRunSession(racing, mock(EtlAdmissionGuard.class), TestExecutionGate.ready(), run, 2L, hash(run), NONCE)
                .interrupted(TIMEOUT);
        assertEquals("CANCELLED", store.getRun(run).get("status"));
        assertFalse(terminal(run).has("supervisorStopCode"));
        assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
    }

    @Test
    void stoppingCannotRewriteAnAlreadyCommittedOrHistoricalTerminalRun() throws Exception {
        for (String status : new String[]{"SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN"}) {
            String run = runIn(status);
            session(run, 2L, hash(run)).interrupted(WORKER_EXITED);
            assertEquals(status, newStore().getRunFacts(run).get("status"));
            assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
            assertFalse(terminal(run).has("supervisorStopCode"));
        }
        assertEquals(0, summaryCount());
    }

    @Test
    void interruptedCommitIsStillUnknownAndKeepsReservation() throws Exception {
        String run = runIn("COMMITTING");
        session(run, 2L, hash(run)).interrupted(WORKER_EXITED);
        Map<String, Object> facts = newStore().getRunFacts(run);
        assertEquals("COMMIT_OUTCOME_UNKNOWN", facts.get("status"));
        assertEquals("WORKER_EXITED", facts.get("errorCode"));
        assertFalse(facts.containsKey("writtenRows"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run));
        assertEquals(0, summaryCount());
    }

    @Test
    void oldClaimantAndWrongHashCannotRecordOrProjectAStop() throws Exception {
        String run = runIn("STARTING");
        String hash = hash(run);
        String other = EtlJdbcCompiler.hash("different snapshot");
        assertCode("ETL_EXECUTION_LEASE_LOST", 409, () -> session(run, 3L, hash).interrupted(TIMEOUT));
        assertCode("ETL_EXECUTION_LEASE_LOST", 409, () -> session(run, 2L, other).interrupted(TIMEOUT));
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.transitionRun(run, 2L, "STARTING", "FAILED",
                NO_WRITE_ATTEMPT_CONFIRMED, other, TIMEOUT));
        assertEquals("STARTING", store.getRun(run).get("status"));
        session(run, 2L, hash).interrupted(TIMEOUT);
        assertEquals("TIMEOUT", newStore().getRunFacts(run).get("errorCode"));
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET snapshot_hash=? WHERE run_id=? AND snapshot_hash=?", other, run, hash));
        assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET snapshot_hash=?,execution_generation=1 WHERE run_id=? AND snapshot_hash=?", hash, run, other));
        assertFalse(newStore().getRunFacts(run).containsKey("errorCode"));
    }

    @Test
    void aRealSameGenerationResultAlwaysTakesPrecedence() throws Exception {
        String run = runIn("STARTING");
        session(run, 2L, hash(run)).interrupted(WORKER_EXITED);
        assertEquals("WORKER_EXITED", newStore().getRunFacts(run).get("errorCode"));
        record(run, observation("FAILED", "READ_FAILED", "ROLLED_BACK"));
        Map<String, Object> facts = newStore().getRunFacts(run);
        assertEquals("READ_FAILED", facts.get("errorCode"));
        assertEquals(7L, facts.get("readRows"));
        assertFalse(facts.containsKey("writtenRows"));
        assertEquals(1, summaryCount());
    }

    @Test
    void stopCodeAllowsOnlyBoundedReasonsOnFailedOrUnknownTerminalIntents() throws Exception {
        String run = runIn("STARTING");
        String hash = hash(run);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run);
        payload.put("status", "FAILED");
        payload.put("supervisorStopCode", "arbitrary text");
        Timestamp now = new Timestamp(System.currentTimeMillis());
        assertCode("ETL_NOTIFY_PAYLOAD_INVALID", 422, () -> EtlNotifyOutbox.enqueue(jdbc, json, run, 2L, hash,
                EtlNotifyOutbox.RUN_TERMINAL, payload, now));
        payload.put("supervisorStopCode", "TIMEOUT");
        assertCode("ETL_NOTIFY_PAYLOAD_INVALID", 422, () -> EtlNotifyOutbox.enqueue(jdbc, json, run, 2L, hash,
                EtlNotifyOutbox.RUN_RESULT_RECORDED, payload, now));
        payload.put("status", "CANCELLED");
        assertCode("ETL_NOTIFY_PAYLOAD_INVALID", 422, () -> EtlNotifyOutbox.enqueue(jdbc, json, run, 2L, hash,
                EtlNotifyOutbox.RUN_TERMINAL, payload, now));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE run_id=?", Integer.class, run));
    }

    private EtlRunSession session(String run, long generation, String hash) {
        return new EtlRunSession(store, mock(EtlAdmissionGuard.class), TestExecutionGate.ready(), run, generation, hash, NONCE);
    }

    private JsonNode terminal(String run) throws Exception {
        return json.readTree(jdbc.queryForObject("SELECT payload_json FROM t_etl_notify_outbox"
                + " WHERE run_id=? AND execution_generation=2 AND snapshot_hash=? AND event_type='RUN_TERMINAL'",
                String.class, run, hash(run)));
    }

    private String supervise(char mode) throws Exception {
        DataSource connection = new DataSource();
        connection.setId(1L);
        connection.setDbType("MYSQL");
        connection.setHost("localhost");
        connection.setPort(3306);
        connection.setDbName("unused");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(1L)).thenReturn(connection);
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        when(admission.admitRun(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
        ObjectNode graph = (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"in\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                + "{\"id\":\"out\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Supervisor test", "", graph).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", definition -> {
            ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
            snapshot.set("definition", definition.deepCopy());
            snapshot.putArray("targetKeys").add(TARGET);
            snapshot.putArray("connections").addObject().put("id", 1L).put("credentialRef", "datasource:1")
                    .put("configurationHash", EtlJdbcCompiler.configurationHash(connection));
            snapshot.putObject("plan").putObject("budgets").put("timeoutSeconds", 1);
            return snapshot;
        }).get("id");
        Path java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        EtlRunService service = new EtlRunService(store, mock(EtlFileStore.class), new EtlHttpPolicy(""),
                admission, sources, mock(DataSourcePasswordCipher.class), TestExecutionGate.ready(), json,
                java.toString(), workerJar(mode).toString());
        // Only advance the scheduler clock. The production callback must kill the real blocked child.
        DeadlineClock clock = new DeadlineClock();
        if (mode == 'T') ReflectionTestUtils.setField(service, "deadlines", clock);
        try {
            service.configureWorkerRuntime(1, 4, "16m", "64m");
            service.recoverUnfinishedRuns();
            String run = (String) service.createRun(7L, flow, version, "run").get("id");
            ThreadPoolExecutor pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(service, "workers");
            pool.submit(() -> { }).get(15, TimeUnit.SECONDS); // barrier behind execute on the sole supervisor thread
            if (mode == 'T') assertEquals(31L, clock.requestedSeconds);
            Map<String, Object> facts = newStore().getRunFacts(run);
            assertEquals("FAILED", facts.get("status"));
            assertEquals(2L, facts.get("executionGeneration"));
            assertEquals(0, summaryCount());
            assertFalse(facts.containsKey("readRows"));
            assertFalse(facts.containsKey("writtenRows"));
            assertFalse(facts.containsKey("durationMs"));
            assertEquals("FAILED", terminal(run).path("status").asText());
            if (mode == 'E') assertTrue(Files.isRegularFile(directory.resolve("received-start")), "child did not receive START");
            return run;
        } finally {
            service.close();
            clock.shutdownNow();
        }
    }

    private static final class DeadlineClock extends ScheduledThreadPoolExecutor {
        volatile long requestedSeconds;
        DeadlineClock() { super(1); }
        @Override public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            requestedSeconds = unit.toSeconds(delay);
            return super.schedule(task, 0L, unit);
        }
        @Override public <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit) {
            requestedSeconds = unit.toSeconds(delay);
            return super.schedule(task, 0L, unit);
        }
    }

    private Path workerJar(char mode) throws Exception {
        Path jar = directory.resolve("worker.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, Child.class.getName());
        String entry = Child.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             InputStream contents = Child.class.getResourceAsStream("/" + entry)) {
            out.putNextEntry(new JarEntry(entry));
            byte[] buffer = new byte[4096];
            int read;
            while ((read = contents.read(buffer)) != -1) out.write(buffer, 0, read);
            out.putNextEntry(new JarEntry("mode"));
            out.write(mode);
        }
        return jar;
    }

    /** JDK-only child: deliberately never sends a RESULT. */
    public static class Child {
        public static void main(String[] args) throws Exception {
            int mode = Child.class.getResourceAsStream("/mode").read();
            if (mode == 'T') { System.in.read(); return; }
            if (mode == 'M') { System.out.println("{}"); return; }
            if (mode == 'L') { System.out.close(); System.in.read(); return; }
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            String publicKey = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
            System.out.println("{\"protocolVersion\":1,\"type\":\"HELLO\",\"keyAlgorithm\":\"RSA-OAEP-SHA256-MGF1-SHA256\","
                    + "\"keyBits\":2048,\"publicKey\":\"" + publicKey + "\"}");
            String start = new BufferedReader(new InputStreamReader(System.in, "UTF-8")).readLine();
            if (start != null && start.contains("\"type\":\"START\"")) {
                Path jar = Paths.get(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                Files.createFile(jar.resolveSibling("received-start"));
            }
            System.exit(37);
        }
    }
}
