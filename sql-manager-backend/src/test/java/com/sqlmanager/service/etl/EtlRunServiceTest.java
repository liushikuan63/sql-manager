package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(20)
class EtlRunServiceTest {
    private static final String RUN = "947d581f-fce2-4471-b267-df4cfc759725";
    private static final String FLOW = "06f2a25c-5b6e-4f4f-98b0-c8f218da9915";
    private static final String VERSION = "cf42c976-85c5-4a4f-bb4f-3272da173a59";
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    void cancellationCannotRaceStartupRecovery(String initial) throws Exception {
        Fixture fixture = new Fixture();
        fixture.state.set(run(initial, "hash"));
        CountDownLatch captured = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        when(fixture.store.listUnfinishedRuns(100)).thenAnswer(invocation -> {
            if (!first.getAndSet(false)) return Collections.emptyList();
            Map<String, Object> snapshot = new HashMap<>(fixture.state.get());
            captured.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return Collections.singletonList(snapshot);
        });
        ExecutorService thread = Executors.newSingleThreadExecutor();
        Future<?> recovery = thread.submit(fixture.service::recoverUnfinishedRuns);
        try {
            assertTrue(captured.await(3, TimeUnit.SECONDS));
            EtlFlowException denied = assertThrows(EtlFlowException.class, () -> fixture.service.cancel(RUN));
            assertEquals(503, denied.getStatus());
            assertEquals("ETL_RUNTIME_UNAVAILABLE", denied.getCode());
            assertEquals(initial, fixture.state.get().get("status"));
            release.countDown();
            recovery.get(3, TimeUnit.SECONDS);
            assertTrue(fixture.gate.isReady());
            assertEquals("QUEUED".equals(initial) ? "FAILED" : "COMMIT_OUTCOME_UNKNOWN",
                    fixture.state.get().get("status"));
        } finally {
            release.countDown();
            try { recovery.get(3, TimeUnit.SECONDS); } catch (Exception ignored) { }
            thread.shutdownNow();
            fixture.service.close();
        }
    }

    @Test
    void supersedeReplayReportsRecoveredFailedRunWithoutRescheduling() throws Exception {
        Fixture fixture = new Fixture();
        try {
            fixture.service.recoverUnfinishedRuns();
            Map<String, Object> original = run("FAILED", "hash");
            original.put("versionId", VERSION);
            ObjectNode inherited = fixture.json.createObjectNode().put("window", "2026-12-01");
            original.put("parameters", inherited);
            when(fixture.store.getRun("original")).thenReturn(original);
            Map<String, Object> materialized = new HashMap<>();
            materialized.put("id", "link-id");
            materialized.put("runId", "original");
            materialized.put("newRunId", RUN);
            materialized.put("status", "MATERIALIZED");
            when(fixture.store.supersede(eq(7L), eq("original"), eq(VERSION), any(), eq("RECOVERY_RERUN"), eq("key"), any(Runnable.class)))
                    .thenReturn(materialized);
            fixture.state.set(run("FAILED", "hash"));
            Map<String, Object> materializedRun = new HashMap<>(fixture.state.get());
            when(fixture.store.getRun(RUN)).thenReturn(materializedRun);
            Map<String, Object> result = fixture.service.supersede(7L, "original", VERSION, null, "RECOVERY_RERUN", "key");
            assertEquals("MATERIALIZED", result.get("status"));
            assertEquals(RUN, result.get("newRunId"));
            assertEquals("FAILED", result.get("newRunStatus"));
            verify(fixture.store).supersede(eq(7L), eq("original"), eq(VERSION),
                    argThat(values -> values != null && "2026-12-01".equals(values.path("window").asText())),
                    eq("RECOVERY_RERUN"), eq("key"), any(Runnable.class));
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(), eq("STARTING"), any());
        } finally {
            fixture.service.close();
        }
    }

    @Test
    void recoveredRuntimeCanStillCancelAQueuedRunWithoutAWrite() throws Exception {
        Fixture fixture = new Fixture();
        try {
            fixture.service.recoverUnfinishedRuns();
            fixture.state.set(run("QUEUED", "hash"));
            assertEquals("CANCELLED", fixture.service.cancel(RUN).get("status"));
            verify(fixture.store).transitionRun(RUN, 1L, "QUEUED", "CANCELLED",
                    EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        } finally {
            fixture.service.close();
        }
    }

    @Test
    void shutdownWaitsForProcessPublicationAndDestroysTheChild() throws Exception {
        Fixture fixture = new Fixture();
        StubProcess child = new StubProcess();
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch publish = new CountDownLatch(1);
        EtlRunService service = new EtlRunService(fixture.store, fixture.fileStore, new EtlHttpPolicy(""), fixture.admission, fixture.sources,
                fixture.cipher, fixture.gate, fixture.json, fixture.java.toString(), fixture.jar.toString()) {
            @Override Process startWorker(String[] command) {
                created.countDown();
                boolean released = false;
                while (!released) {
                    try { released = publish.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { }
                }
                return child;
            }
        };
        ExecutorService closer = Executors.newSingleThreadExecutor();
        Future<?> closing = null;
        try {
            service.recoverUnfinishedRuns();
            fixture.prepareRun();
            service.createRun(7L, FLOW, VERSION, "launch-boundary");
            assertTrue(created.await(3, TimeUnit.SECONDS));
            closing = closer.submit(service::close);
            Future<?> shutdown = closing;
            assertThrows(TimeoutException.class, () -> shutdown.get(6, TimeUnit.SECONDS));
            publish.countDown();
            closing.get(3, TimeUnit.SECONDS);
            assertFalse(child.isAlive(), "shutdown must reclaim a child created before publication");
        } finally {
            publish.countDown();
            if (closing != null) closing.get(4, TimeUnit.SECONDS);
            else service.close();
            child.destroyForcibly();
            closer.shutdownNow();
            fixture.service.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fatalBootstrapErrorFinalizesNoWriteStateAndEscapes(boolean sessionCreated) throws Exception {
        Fixture fixture = new Fixture();
        AssertionError fatal = new AssertionError("synthetic fatal bootstrap failure");
        try {
            fixture.service.recoverUnfinishedRuns();
            fixture.prepareRun();
            if (sessionCreated) when(fixture.cipher.decrypt("synthetic-reference")).thenThrow(fatal);
            else when(fixture.store.getVersion(FLOW, VERSION)).thenThrow(fatal);

            assertSame(fatal, executeFailure(fixture.service));
            assertEquals("FAILED", fixture.state.get().get("status"));
            verify(fixture.store).transitionRun(RUN, 2L, "STARTING", "FAILED",
                    EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
            verify(fixture.store, never()).checkExecutionLease(anyString(), anyLong(), anyString());
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(),
                    eq("COMMIT_OUTCOME_UNKNOWN"), any());
        } finally {
            fixture.service.close();
        }
    }

    @Test
    void fatalErrorAfterWritePermissionRetainsUnknownOutcomeAndEscapes() throws Exception {
        Fixture fixture = new Fixture();
        AssertionError fatal = new AssertionError("synthetic fatal stream failure");
        Process child = mock(Process.class);
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        when(child.getOutputStream()).thenReturn(commands);
        when(child.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        AtomicBoolean childAlive = new AtomicBoolean(true);
        when(child.isAlive()).thenAnswer(invocation -> childAlive.get());
        when(child.waitFor(anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> !childAlive.get());
        when(child.destroyForcibly()).thenAnswer(invocation -> {
            childAlive.set(false);
            return child;
        });
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        java.security.KeyPair workerKey = generator.generateKeyPair();
        ObjectNode hello = fixture.json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", java.util.Base64.getEncoder().encodeToString(workerKey.getPublic().getEncoded()));
        byte[] helloBytes = (hello.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(child.getInputStream()).thenReturn(new InputStream() {
            private int stage;
            private ByteArrayInputStream current = new ByteArrayInputStream(helloBytes);
            private boolean prepare() {
                if (current.available() > 0) return true;
                if (stage++ == 0) {
                    try {
                        ObjectNode protectedStart = (ObjectNode) fixture.json.readTree(commands.toByteArray());
                        assertFalse(protectedStart.has("connections"));
                        assertTrue(protectedStart.has("sealedConnections"));
                        assertFalse(new String(commands.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).contains("synthetic-password"));
                        ObjectNode permit = fixture.json.createObjectNode().put("protocolVersion", 1).put("type", "MAY_WRITE")
                                .put("runId", RUN).put("generation", 2L).put("seq", 1L)
                                .put("snapshotHash", protectedStart.path("snapshotHash").asText())
                                .put("nonce", protectedStart.path("nonce").asText());
                        current = new ByteArrayInputStream((permit.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return true;
                    } catch (IOException failure) { throw new AssertionError(failure); }
                }
                throw fatal;
            }
            @Override public int read() { return prepare() ? current.read() : -1; }
            @Override public int read(byte[] bytes, int offset, int length) {
                return prepare() ? current.read(bytes, offset, length) : -1;
            }
        });
        EtlRunService service = new EtlRunService(fixture.store, fixture.fileStore, new EtlHttpPolicy(""),
                fixture.admission, fixture.sources, fixture.cipher, fixture.gate, fixture.json,
                fixture.java.toString(), fixture.jar.toString()) {
            @Override Process startWorker(String[] command) { return child; }
        };
        try {
            service.recoverUnfinishedRuns();
            fixture.prepareRun();

            assertSame(fatal, executeFailure(service));
            assertEquals("COMMIT_OUTCOME_UNKNOWN", fixture.state.get().get("status"));
            verify(fixture.store).transitionRun(RUN, 2L, "RUNNING", "COMMIT_OUTCOME_UNKNOWN",
                    EtlFlowStore.OutcomeEvidence.NONE);
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED));
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED));
            verify(child).destroyForcibly();
            assertFalse(child.isAlive(), "Fatal cleanup must stop the child before execution returns");
            verify(child, atLeastOnce()).waitFor(10L, TimeUnit.SECONDS);
        } finally {
            service.close();
            fixture.service.close();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void productionHandshakeSelectsDiagnosticsOnlyWhenOfferedAndPersistsTheSelectedResult(boolean offered) throws Exception {
        Fixture fixture = new Fixture();
        Process child = mock(Process.class);
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        when(child.getOutputStream()).thenReturn(commands);
        when(child.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(child.waitFor(anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true);
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA"); generator.initialize(2048);
        java.security.KeyPair keys = generator.generateKeyPair();
        ObjectNode hello = fixture.json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", java.util.Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        if (offered) hello.putArray("diagnosticsVersions").add(1);
        java.nio.charset.Charset utf8 = java.nio.charset.StandardCharsets.UTF_8;
        when(child.getInputStream()).thenReturn(new InputStream() {
            private ByteArrayInputStream current = new ByteArrayInputStream((hello.toString() + "\n").getBytes(utf8));
            private boolean sent;
            private boolean prepare() throws IOException {
                if (current.available() > 0) return true;
                if (sent) return false;
                sent = true;
                ObjectNode start = (ObjectNode) fixture.json.readTree(commands.toByteArray());
                assertNotNull(start, "service rejected a supported diagnostic offer");
                assertEquals(offered, start.has("diagnosticsVersion"));
                if (offered) assertEquals(1, start.path("diagnosticsVersion").intValue());
                ObjectNode result = start.deepCopy();
                result.remove(java.util.Arrays.asList("snapshot", "sealedConnections", "diagnosticsVersion"));
                result.put("type", "RESULT").put("seq", 1).put("status", "FAILED").put("code", "INVALID_CONNECTION")
                        .put("targetState", "NOT_STARTED").put("readRows", 0).put("batchedRows", 0).put("valueBytes", 0).put("elapsedMillis", 1);
                if (offered) {
                    ObjectNode data = result.putObject("diagnostics").put("version", 1).put("eventsTruncated", false);
                    data.putArray("nodes").addObject().put("nodeId", "real_map").put("kind", "MAP").put("input", 0).put("output", 0)
                            .put("dropped", 0).put("rejected", 0).putNull("error"); data.putArray("events");
                }
                current = new ByteArrayInputStream((result.toString() + "\n").getBytes(utf8)); return true;
            }
            @Override public int read() throws IOException { return prepare() ? current.read() : -1; }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException { return prepare() ? current.read(bytes, offset, length) : -1; }
        });
        EtlRunService service = new EtlRunService(fixture.store, fixture.fileStore, new EtlHttpPolicy(""), fixture.admission,
                fixture.sources, fixture.cipher, fixture.gate, fixture.json, fixture.java.toString(), fixture.jar.toString()) {
            @Override Process startWorker(String[] command) { return child; }
        };
        try {
            service.recoverUnfinishedRuns(); fixture.prepareRun();
            Map<String, Object> version = fixture.store.getVersion(FLOW, VERSION);
            ObjectNode snapshot = (ObjectNode) version.get("snapshot");
            snapshot.putObject("definition").putArray("nodes").addObject().put("id", "real_map").put("kind", "MAP");
            ((ObjectNode) snapshot.path("plan").path("budgets")).put("maxRows", 10);
            String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
            version.put("snapshotHash", hash); fixture.state.get().put("snapshotHash", hash);
            invokeExecution(service);
            assertEquals("FAILED", fixture.state.get().get("status"));
            if (offered) {
                verify(fixture.store).recordResultObservation(eq(RUN), eq(2L), eq(hash), any(), any());
                verify(fixture.store, never()).recordResultSummary(anyString(), anyLong(), anyString(), any());
            } else {
                verify(fixture.store).recordResultSummary(eq(RUN), eq(2L), eq(hash), any());
                verify(fixture.store, never()).recordResultObservation(anyString(), anyLong(), anyString(), any(), any());
            }
            assertEquals(2, new String(commands.toByteArray(), utf8).trim().split("\n").length);
        } finally { service.close(); fixture.service.close(); }
    }

    private static Throwable executeFailure(EtlRunService service) throws Exception {
        return assertThrows(java.lang.reflect.InvocationTargetException.class, () -> invokeExecution(service)).getCause();
    }

    private static void invokeExecution(EtlRunService service) throws Exception {
        Class<?> executionType = Class.forName(EtlRunService.class.getName() + "$Execution");
        java.lang.reflect.Constructor<?> constructor = executionType.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object execution = constructor.newInstance(RUN);
        java.lang.reflect.Method execute = EtlRunService.class.getDeclaredMethod("execute", executionType);
        execute.setAccessible(true);
        execute.invoke(service, execution);
    }

    private static Map<String, Object> run(String status, String hash) {
        Map<String, Object> run = new HashMap<>();
        run.put("id", RUN);
        run.put("flowId", FLOW);
        run.put("versionId", VERSION);
        run.put("snapshotHash", hash);
        run.put("status", status);
        run.put("executionGeneration", 1L);
        return run;
    }

    private final class Fixture {
        final EtlFlowStore store = mock(EtlFlowStore.class);
        final EtlFileStore fileStore = mock(EtlFileStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = TestExecutionGate.ready();
        final ObjectMapper json = new ObjectMapper();
        final AtomicReference<Map<String, Object>> state = new AtomicReference<>();
        final Path java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        final Path jar = Files.createTempFile(directory, "worker-", ".jar");
        final EtlRunService service;

        Fixture() throws Exception {
            assertTrue(Files.isExecutable(java));
            service = new EtlRunService(store, fileStore, new EtlHttpPolicy(""), admission, sources, cipher, gate, json,
                    java.toString(), jar.toString());
            when(admission.admitRun(any())).thenAnswer(invocation ->
                    ((Supplier<?>) invocation.getArgument(0)).get());
            when(store.listUnfinishedRuns(100)).thenReturn(Collections.emptyList());
            when(store.getRun(RUN)).thenAnswer(invocation -> new HashMap<>(state.get()));
            when(store.transitionRun(eq(RUN), anyLong(), anyString(), anyString(), any())).thenAnswer(invocation -> {
                synchronized (state) {
                    Map<String, Object> current = state.get();
                    if (!current.get("status").equals(invocation.getArgument(2))
                            || ((Number) current.get("executionGeneration")).longValue() != (Long) invocation.getArgument(1)) {
                        throw new EtlFlowException("ETL_STATE_CONFLICT", 409);
                    }
                    Map<String, Object> next = new HashMap<>(current);
                    next.put("status", invocation.getArgument(3));
                    if ("STARTING".equals(invocation.getArgument(3))) next.put("executionGeneration", 2L);
                    state.set(next);
                    return new HashMap<>(next);
                }
            });
        }

        void prepareRun() {
            DataSource connection = new DataSource();
            connection.setId(1L);
            connection.setDbType("MYSQL");
            connection.setHost("127.0.0.1");
            connection.setPort(3306);
            connection.setDbName("synthetic");
            connection.setPassword("synthetic-reference");
            ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
            snapshot.putObject("plan").putObject("budgets").put("timeoutSeconds", 30);
            snapshot.putArray("connections").addObject().put("id", 1L)
                    .put("configurationHash", EtlJdbcCompiler.configurationHash(connection))
                    .put("credentialRef", "datasource:1");
            String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
            state.set(run("QUEUED", hash));
            Map<String, Object> version = new HashMap<>();
            version.put("snapshot", snapshot);
            version.put("snapshotHash", hash);
            when(store.getVersion(FLOW, VERSION)).thenReturn(version);
            when(sources.selectById(1L)).thenReturn(connection);
            when(cipher.decrypt("synthetic-reference")).thenReturn("synthetic-password");
            when(store.createRun(eq(7L), eq(FLOW), eq(VERSION), anyString(), nullable(EtlFlowStore.ResolvedParameters.class), any(Runnable.class)))
                    .thenAnswer(invocation -> {
                        ((Runnable) invocation.getArgument(5)).run();
                        return new HashMap<>(state.get());
                    });
        }
    }

    private static final class StubProcess extends Process {
        private final ByteArrayOutputStream input = new ByteArrayOutputStream();
        private final PipedOutputStream writer = new PipedOutputStream();
        private final PipedInputStream output = new PipedInputStream(writer);
        private final CountDownLatch dead = new CountDownLatch(1);
        StubProcess() throws IOException { }
        @Override public OutputStream getOutputStream() { return input; }
        @Override public InputStream getInputStream() { return output; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() throws InterruptedException { dead.await(); return 143; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return dead.await(timeout, unit); }
        @Override public int exitValue() { if (isAlive()) throw new IllegalThreadStateException(); return 143; }
        @Override public boolean isAlive() { return dead.getCount() != 0; }
        @Override public void destroy() { destroyForcibly(); }
        @Override public Process destroyForcibly() {
            dead.countDown();
            try { writer.close(); } catch (IOException ignored) { }
            return this;
        }
    }
}
