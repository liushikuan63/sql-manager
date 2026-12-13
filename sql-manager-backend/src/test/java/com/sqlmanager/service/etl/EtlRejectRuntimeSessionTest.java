package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NONE;
import static com.sqlmanager.service.etl.EtlRejectArtifactCapacityTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real owning H2, private native artifacts and selected Session; synthetic frames are not a worker IT. */
@Timeout(45)
class EtlRejectRuntimeSessionTest extends EtlResultSummaryFixture {
    private static final String SESSION_NONCE = repeat('b', 64);
    @TempDir Path temporary;

    @BeforeEach void requireNativeStorage() {
        assumeTrue(nativeHost(), "Requires native POSIX/unix identity; a skip is not runtime acceptance");
    }

    @Test void publishedFlushLossKeepsTheCommittedSessionFactAndNeverRepeatsConfirmation() throws Exception {
        Case f = new Case(spy(store));
        ProtocolOutput lost = new ProtocolOutput(f, 3L);
        IOException failure = assertThrows(IOException.class, () -> f.session.exchange(
                input(f.prefix()), lost));
        assertEquals("TEST_ACK_FLUSH_LOST", failure.getMessage());
        assertTrue(lost.sawCommittedConfirmation, "Independent SQL must see confirmation before any publication ACK byte");
        assertEquals(3, lost.flushes);
        Object confirmed = roleRows(f.run);
        byte[] sidecarBefore = Files.readAllBytes(sidecar(f.root, f.candidate));

        ByteArrayOutputStream duplicateAck = new ByteArrayOutputStream();
        assertEquals("ETL_WORKER_PROTOCOL_FAILED", assertThrows(IOException.class,
                () -> f.session.exchange(input(f.roleFrame("REJECT_PUBLISHED", 3L)), duplicateAck)).getMessage());
        assertEquals(0, duplicateAck.size());

        // Accepting CONFIRMED here also proves Session saved the fact before the failed ACK.
        ProtocolOutput completed = new ProtocolOutput(f, -1L);
        f.session.exchange(input(f.frame("AFTER_ROLLBACK", 4L), f.result(5L, "CONFIRMED")), completed);
        assertTrue(completed.sawCommittedResult);
        assertEquals("FAILED", store.getRun(f.run).get("status"));
        assertEquals(confirmed, roleRows(f.run));
        assertArrayEquals(sidecarBefore, Files.readAllBytes(sidecar(f.root, f.candidate)));
        verify(f.owner, times(1)).confirmRejectPublication(any(EtlFlowStore.RejectPermit.class), eq(SESSION_NONCE), eq(2L));
        assertThreeObservations(observer(), f.run);
        assertEquals(1, locks(f.run), "No child exit proof was supplied");
    }

    @Test void resultFlushLossCommitsAllThreeObservationsButCannotMintClosureEvenAfterChildExit() throws Exception {
        Case f = new Case(store);
        try (HeldChild child = new HeldChild()) {
            f.session.bindProcess(child.process);
            ProtocolOutput lost = new ProtocolOutput(f, 5L);
            assertEquals("TEST_ACK_FLUSH_LOST", assertThrows(IOException.class,
                    () -> f.session.exchange(input(f.complete()), lost)).getMessage());
            assertTrue(lost.sawCommittedResult, "The independent observer must see all three rows before RESULT ACK");
            assertThreeObservations(observer(), f.run);
            Object saved = observations(f.run);
            child.exit();
            assertTrue(f.session.executionExited());
            assertNull(f.session.closedExecution(), "A lost RESULT flush must leave Session incomplete despite durable rows and a dead child");
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(f.session.closedExecution()));
            assertEquals(saved, observations(f.run));
            assertEquals(1, locks(f.run));
            assertCode("ETL_TARGET_BUSY", 409, () -> f.createRun("blocked-after-lost-result"));
        }
    }

    @Test void confirmedRejectAndRolledBackPrimaryReleaseOnlyAfterTheActualBoundChildExits() throws Exception {
        Case f = new Case(store);
        try (HeldChild child = new HeldChild()) {
            f.session.bindProcess(child.process);
            ProtocolOutput output = new ProtocolOutput(f, -1L);
            f.session.exchange(input(f.complete()), output);
            assertEquals(5, output.flushes);
            assertTrue(output.sawCommittedConfirmation && output.sawCommittedResult);
            assertEquals("FAILED", store.getRun(f.run).get("status"));
            assertTrue(child.process.isAlive(), "READY child must remain blocked on its own stdin");
            assertFalse(f.session.executionExited());
            assertNull(f.session.closedExecution());
            assertEquals(1, locks(f.run));
            assertCode("ETL_TARGET_BUSY", 409, () -> f.createRun("blocked-while-child-alive"));

            child.exit();
            assertNull(f.session.closedExecution(), "Session must observe exit explicitly");
            assertTrue(f.session.executionExited());
            EtlRunSession.ClosedExecution closed = f.session.closedExecution();
            assertNotNull(closed);
            assertSame(child.process, closed.process());
            assertFalse(closed.neverPermitted());
            Object saved = observations(f.run);
            store.releaseClosedRejectExecution(closed);
            assertEquals(0, locks(f.run));
            assertEquals(saved, observations(f.run));
            assertJson(f.candidate, f.rejected.inspect(f.plan, f.candidate.path("artifactId").asText()));
            String next = (String) f.createRun("same-root-after-exit").get("id");
            assertNotEquals(f.run, next);
            assertEquals("QUEUED", store.getRun(next).get("status"));
            assertEquals(1, locks(next), "The second run really reserves the same published root");
        }
    }

    @Test void permittedSessionRejectsNotPublishedAndCannotInventItsFirstConfirmedResult() throws Exception {
        for (String role : Arrays.asList("NOT_PUBLISHED", "CONFIRMED")) {
            Case f = new Case(store);
            ProtocolOutput output = new ProtocolOutput(f, -1L);
            assertEquals("ETL_WORKER_PROTOCOL_FAILED", assertThrows(IOException.class,
                    () -> f.session.exchange(input(f.frame("MAY_WRITE", 1L),
                            f.roleFrame("REJECT_PUBLISH", 2L), f.result(3L, role)), output)).getMessage());
            assertEquals(2, output.flushes, "Only MAY_WRITE and the real permit may be acknowledged");
            assertTrue(Files.exists(data(f.root, f.candidate)), "The private data was created only after permit ACK flush");
            assertFalse(Files.exists(sidecar(f.root, f.candidate)));
            assertEquals("RUNNING", store.getRun(f.run).get("status"));
            assertEquals(0, count(observer(), "t_etl_run_result", f.run));
            assertEquals(0, count(observer(), "t_etl_run_diagnostics", f.run));
            assertEquals(0, count(observer(), "t_etl_run_reject", f.run));
            assertNull(f.session.closedExecution());
            assertEquals(1, locks(f.run));
        }
    }

    @Test void actualServiceBootstrapFailureReleasesItsRootButAnAttemptedLaunchWithoutProcessRetainsIt() throws Exception {
        for (boolean bootstrapFailure : new boolean[]{true, false}) {
            Published f = new Published(spy(store));
            AtomicInteger bootstraps = new AtomicInteger(), launches = new AtomicInteger();
            EtlFileStore files = mock(EtlFileStore.class);
            when(files.bootstrap(anyString(), anyLong(), anyString(), anyString())).thenAnswer(call -> {
                bootstraps.incrementAndGet();
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run WHERE status='STARTING'", Integer.class));
                if (bootstrapFailure) throw new EtlFlowException("TEST_BOOTSTRAP_FAILED", 503);
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("assetId", f.snapshot.at("/plan/source/assetId").asText());
                source.put("sizeBytes", f.snapshot.at("/plan/source/sizeBytes").longValue());
                source.put("sha256", f.snapshot.at("/plan/source/sha256").asText());
                source.put("storageIdentity", f.snapshot.at("/plan/source/storageIdentity").asText());
                source.put("root", f.root.toString());
                return source;
            });
            RuntimeExecutionGate gate = TestExecutionGate.ready();
            EtlAdmissionGuard admission = new EtlAdmissionGuard(f.owner, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
            Path placeholder = Files.createFile(temporary.resolve("installation-only-" + UUID.randomUUID() + ".jar"));
            EtlRunService service = new EtlRunService(f.owner, files, f.primary, f.rejected,
                    new EtlHttpPolicy(""), admission, mock(DataSourceMapper.class), mock(DataSourcePasswordCipher.class),
                    gate, json, javaExecutable().toString(), placeholder.toAbsolutePath().toString()) {
                @Override Process startWorker(String[] command, boolean reject) throws IOException {
                    assertTrue(reject);
                    launches.incrementAndGet();
                    throw new IOException("TEST_LAUNCH_ATTEMPT_FAILED");
                }
            };
            try {
                service.recoverUnfinishedRuns();
                String first = (String) service.createRun(7L, f.flow, f.version, "service-first").get("id");
                awaitTerminal(first, bootstrapFailure ? 0 : 1);
                assertEquals(2L, ((Number) store.getRun(first).get("executionGeneration")).longValue());
                assertEquals(1, bootstraps.get());
                assertEquals(bootstrapFailure ? 0 : 1, launches.get());
                for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"))
                    assertEquals(0, count(observer(), table, first), "Pre-START failures cannot fabricate observations");
                if (bootstrapFailure) {
                    verify(f.owner, times(1)).releaseUnstartedRejectExecution(any(EtlRunService.UnstartedExecution.class));
                    String second = (String) service.createRun(7L, f.flow, f.version, "service-second").get("id");
                    assertNotEquals(first, second);
                    awaitTerminal(second, 0);
                    assertEquals(2, bootstraps.get());
                    assertEquals(0, launches.get());
                    verify(f.owner, times(2)).releaseUnstartedRejectExecution(any(EtlRunService.UnstartedExecution.class));
                } else {
                    // startWorker threw without returning a Process: launchAttempted still fences release.
                    assertCode("ETL_TARGET_BUSY", 409,
                            () -> service.createRun(7L, f.flow, f.version, "blocked-after-attempt"));
                }
            } finally { service.close(); }
            if (!bootstrapFailure) {
                verify(f.owner, never()).releaseUnstartedRejectExecution(any(EtlRunService.UnstartedExecution.class));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock", Integer.class));
            }
        }
    }

    private class Published {
        final EtlFlowStore owner;
        final Path root;
        final ObjectNode snapshot;
        final EtlArtifactStore primary;
        final EtlRejectArtifactStore rejected;
        final String flow, version;
        Published(EtlFlowStore owner) throws Exception {
            this.owner = owner;
            root = privateRoot(temporary);
            snapshot = frozen(root);
            primary = new EtlArtifactStore(root.toString());
            rejected = new EtlRejectArtifactStore(root.toString());
            flow = (String) owner.create(7L, UUID.randomUUID().toString(), "Selected runtime Session", "", snapshot.get("definition")).get("id");
            version = (String) owner.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy()).get("id");
        }
        Map<String, Object> createRun(String key) { return owner.createRun(7L, flow, version, key, () -> { }); }
    }

    private final class Case extends Published {
        final String run, hash;
        final EtlRejectArtifactContract.Plan plan;
        final ObjectNode candidate;
        final EtlRunSession session;
        Case(EtlFlowStore owner) throws Exception {
            super(owner);
            run = (String) createRun("session-first").get("id");
            owner.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
            hash = hash(run);
            plan = owner.rejectPlan(run, 2L, hash);
            candidate = descriptor(plan, "");
            RuntimeExecutionGate gate = TestExecutionGate.ready();
            EtlAdmissionGuard admission = new EtlAdmissionGuard(owner, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
            session = new EtlRunSession(owner, admission, gate, run, 2L, hash, SESSION_NONCE, snapshot, primary, rejected);
            session.enableDiagnostics(snapshot);
            KeyPairGenerator keys = KeyPairGenerator.getInstance("RSA");
            keys.initialize(2048);
            ObjectNode hello = json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                    .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                    .put("publicKey", Base64.getEncoder().encodeToString(keys.generateKeyPair().getPublic().getEncoded()));
            hello.putArray("diagnosticsVersions").add(1);
            hello.putArray("rejectArtifactVersions").add(1);
            ObjectNode start = frame("START", 0L);
            start.remove("seq");
            start.put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1).set("snapshot", snapshot.deepCopy());
            session.enableRejectArtifact(EtlWorkerProtocol.readHandshake(input(hello), true, true), start);
        }
        ObjectNode frame(String type, long sequence) {
            return json.createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", run)
                    .put("generation", 2L).put("snapshotHash", hash).put("nonce", SESSION_NONCE).put("seq", sequence);
        }
        ObjectNode roleFrame(String type, long sequence) { return frame(type, sequence).set("artifact", candidate.deepCopy()); }
        ObjectNode result(long sequence, String status) {
            ObjectNode result = frame("RESULT", sequence).put("status", "FAILED").put("code", "INVALID_VALUE")
                    .put("targetState", "ROLLED_BACK").put("readRows", 0L).put("batchedRows", 0L)
                    .put("valueBytes", 0L).put("elapsedMillis", 1L);
            result.set("diagnostics", diagnostics(snapshot));
            ObjectNode role = json.createObjectNode().put("schemaVersion", 1).put("status", status);
            if ("CONFIRMED".equals(status)) role.set("artifact", candidate.deepCopy()); else role.putNull("artifact");
            result.set("rejectArtifact", role);
            return result;
        }
        ObjectNode[] prefix() { return new ObjectNode[]{frame("MAY_WRITE", 1L), roleFrame("REJECT_PUBLISH", 2L), roleFrame("REJECT_PUBLISHED", 3L)}; }
        ObjectNode[] complete() { return new ObjectNode[]{frame("MAY_WRITE", 1L), roleFrame("REJECT_PUBLISH", 2L),
                roleFrame("REJECT_PUBLISHED", 3L), frame("AFTER_ROLLBACK", 4L), result(5L, "CONFIRMED")}; }
    }

    /** The data file is deliberately absent until the real permit ACK has flushed. */
    private final class ProtocolOutput extends OutputStream {
        final Case f;
        final long failAt;
        final ByteArrayOutputStream current = new ByteArrayOutputStream();
        int flushes;
        boolean sawCommittedConfirmation, sawCommittedResult;
        ProtocolOutput(Case f, long failAt) { this.f = f; this.failAt = failAt; }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            JsonNode ack = json.readTree(Arrays.copyOfRange(bytes, offset, offset + length));
            assertEquals("ACK", ack.path("type").asText());
            assertEquals("ACKNOWLEDGED", ack.path("decision").asText());
            assertEquals(f.run, ack.path("runId").asText());
            assertEquals(f.hash, ack.path("snapshotHash").asText());
            assertEquals(2L, ack.path("generation").longValue());
            assertEquals(SESSION_NONCE, ack.path("nonce").asText());
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            long sequence = ack.path("seq").longValue();
            if (sequence == 3L) {
                assertEquals(1, count(observer(), "t_etl_run_reject", f.run));
                assertEquals(0, count(observer(), "t_etl_run_result", f.run));
                assertEquals(0, count(observer(), "t_etl_run_diagnostics", f.run));
                assertEquals("CONFIRMED", newStore().getRejectArtifactObservation(f.run, 2L, f.hash).path("status").asText());
                assertTrue(Files.exists(sidecar(f.root, f.candidate)));
                sawCommittedConfirmation = true;
            }
            if (sequence == 5L) {
                assertThreeObservations(observer(), f.run);
                assertEquals("ROLLED_BACK", summary(f.run).path("targetState").asText());
                sawCommittedResult = true;
            }
            current.write(bytes, offset, length);
        }
        @Override public void write(int value) { current.write(value); }
        @Override public void flush() throws IOException {
            JsonNode ack = json.readTree(current.toByteArray());
            long sequence = ack.path("seq").longValue();
            current.reset();
            flushes++;
            if (sequence == 2L) {
                assertFalse(Files.exists(data(f.root, f.candidate)));
                try { EtlRejectArtifactCapacityTest.write(data(f.root, f.candidate), ""); }
                catch (Exception failure) { throw new IOException(failure); }
            }
            if (sequence == failAt) throw new IOException("TEST_ACK_FLUSH_LOST");
        }
    }

    private ObjectNode diagnostics(ObjectNode snapshot) {
        ObjectNode result = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        for (JsonNode node : snapshot.at("/definition/nodes")) result.withArray("nodes").addObject()
                .put("nodeId", node.path("id").asText()).put("kind", node.path("kind").asText())
                .put("input", 0L).put("output", 0L).put("dropped", 0L).put("rejected", 0L).putNull("error");
        result.putArray("events");
        return result;
    }
    private static ByteArrayInputStream input(ObjectNode... frames) {
        StringBuilder text = new StringBuilder();
        for (ObjectNode frame : frames) text.append(frame.toString()).append('\n');
        return new ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8));
    }
    private JdbcTemplate observer() {
        JdbcDataSource independent = new JdbcDataSource();
        independent.setURL(dataSource.getURL()); independent.setUser(dataSource.getUser()); independent.setPassword(dataSource.getPassword());
        return new JdbcTemplate(independent);
    }
    private int locks(String run) { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run); }
    private static int count(JdbcTemplate source, String table, String run) { return source.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id=?", Integer.class, run); }
    private Object roleRows(String run) { return jdbc.queryForList("SELECT * FROM t_etl_run_reject WHERE id=?", run); }
    private Map<String, List<Map<String, Object>>> observations(String run) {
        Map<String, List<Map<String, Object>>> saved = new LinkedHashMap<>();
        for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"))
            saved.put(table, jdbc.queryForList("SELECT * FROM " + table + " WHERE id=?", run));
        return saved;
    }
    private void assertThreeObservations(JdbcTemplate source, String run) {
        for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"))
            assertEquals(1, count(source, table, run));
    }
    private void awaitTerminal(String run, int expectedLocks) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        do {
            if ("FAILED".equals(store.getRun(run).get("status")) && locks(run) == expectedLocks) return;
            Thread.sleep(10L);
        } while (System.nanoTime() < deadline);
        fail("Service did not settle run=" + run + " status=" + store.getRun(run).get("status") + " locks=" + locks(run));
    }
    private static Path javaExecutable() { return Paths.get(System.getProperty("java.home"), "bin", "java").toAbsolutePath().normalize(); }

    private final class HeldChild implements AutoCloseable {
        final Process process;
        HeldChild() throws Exception {
            Path ready = temporary.resolve("child-" + UUID.randomUUID() + ".log");
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            process = new ProcessBuilder(javaExecutable().toString(), "-cp", classpath, WaitingChild.class.getName())
                    .redirectErrorStream(true).redirectOutput(ready.toFile()).start();
            boolean observed = false;
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
                do {
                    if (Files.exists(ready) && new String(Files.readAllBytes(ready), StandardCharsets.UTF_8).contains("READY")) {
                        assertTrue(process.isAlive()); observed = true; return;
                    }
                    if (!process.isAlive()) break;
                    Thread.sleep(10L);
                } while (System.nanoTime() < deadline);
                fail("Owned child did not become READY: " + new String(Files.readAllBytes(ready), StandardCharsets.UTF_8));
            } finally { if (!observed) close(); }
        }
        void exit() throws Exception {
            process.getOutputStream().close();
            assertTrue(process.waitFor(5L, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        }
        @Override public void close() throws Exception {
            process.getOutputStream().close();
            if (process.isAlive() && !process.waitFor(5L, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5L, TimeUnit.SECONDS), "Only this test's owned child may be killed and waited");
            }
        }
    }
    public static final class WaitingChild {
        public static void main(String[] arguments) throws Exception {
            System.out.println("READY");
            System.out.flush();
            while (System.in.read() != -1) { /* Parent owns and eventually closes this stdin. */ }
        }
    }
}
