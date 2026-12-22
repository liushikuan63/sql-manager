package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.service.ecosystem.EcosystemService;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static com.sqlmanager.service.etl.EtlRejectArtifactCapacityTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit Linux IT: -Dtest=RejectPagePerformanceIT -Ddf28.variant=baseline (or candidate).
 * Run this same file on both revisions in isolated, equally sized JVMs, alternating A/B order.
 * One caller; real H2 ownership, confirmation, private files, service and Jackson response body.
 * Cold = a fresh store/index, not an OS cache flush. First byte = first Jackson sink write, not HTTP.
 * JFR file reads (logical bytes, not disk traffic) run separately so recording does not skew timings.
 */
class RejectPagePerformanceIT extends EtlResultSummaryFixture {
    private static final int ROWS = 10000, LIMIT = 200, ROUNDS = 3, HOT = 5;
    private static final int[] CURSORS = {200, 2000, 9800, 9999};
    private static final String VARIANT = System.getProperty("df28.variant", "");
    private static final boolean CANDIDATE = "candidate".equals(VARIANT);
    @TempDir Path temporary;
    private Path root, file, metadata;
    private String run, id;
    private EtlRejectArtifactContract.Plan plan;
    private Method nextPage;

    // No implicit fallback to the old API if the candidate was not actually integrated.
    private void checkVariant() throws Exception {
        assertTrue(CANDIDATE || "baseline".equals(VARIANT), "Set -Ddf28.variant=baseline or candidate");
        try {
            nextPage = EcosystemService.class.getMethod("listRejects", String.class, int.class,
                    int.class, String.class, long.class, String.class);
            assertTrue(CANDIDATE, "Baseline must not expose the new cursor overload");
        } catch (NoSuchMethodException missing) {
            assertFalse(CANDIDATE, "Missing candidate listRejects cursor overload");
        }
    }

    /** Portable meter check, NOT a substitute for the native durable-store test. */
    @Test void calibrate() throws Exception {
        checkVariant();
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        run = EtlFileOutputTestSupport.RUN;
        plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, EtlFileOutputTestSupport.hash(snapshot));
        String body = rows(0, ROWS);
        ObjectNode d = descriptor(plan, body).put("rowCount", ROWS);
        file = Files.write(temporary.resolve(run + ".ndjson"), body.getBytes(StandardCharsets.UTF_8));
        metadata = Files.write(temporary.resolve("not-the-data"), new byte[]{1, 2, 3});
        long[] bytes = measureReads(() -> {
            try (FileChannel channel = FileChannel.open(file)) {
                EtlRejectContentVerifier.verify(channel, plan, d);
            }
            Files.readAllBytes(metadata);
        });
        assertEquals(Files.size(file), bytes[0]);
        assertEquals(3, bytes[1]);
        try (FileChannel channel = FileChannel.open(file)) {
            assertCode("ETL_REJECT_CONTENT_INVALID", 409, () -> EtlRejectContentVerifier.verify(channel,
                    plan, d.deepCopy().put("sha256", repeat('0', 64))));
        }
        // Exercise the real local first screen even on a host with no POSIX artifact store.
        EcosystemService local = new EcosystemService(temporary.toString());
        try (Connection extra = dataSource.getConnection()) {
            assertEquals(2, sessions(), "Session meter must detect an additional open connection");
        }
        cancelSink(local);
        assertNoConnection();
        Body output = new Body();
        long started = System.nanoTime();
        json.writeValue(output, request(local, 0));
        assertTrue(output.first >= started && output.first <= System.nanoTime() && output.size() > 0);
        JsonNode response = json.readTree(output.toByteArray());
        assertEquals("LOCAL_FILE", response.path("source").asText());
        assertRows(response, 0);
        System.out.printf("F23_CALIBRATE variant=%s verifiedBytes=%d unrelatedBytes=%d returned=%d inputSha256=%s "
                        + "cancelledJsonSink=true sessionMeter=2-to-1%n",
                VARIANT, bytes[0], bytes[1], response.get("totalReturned").asInt(), d.get("sha256").asText());
    }

    @Test void confirmedArtifact() throws Exception {
        checkVariant();
        assertTrue(nativeHost() && Files.isDirectory(Paths.get("/proc/self/fd")),
                "Native Linux POSIX/unix and /proc/self/fd required; a skipped run is not a measurement");
        publish();
        System.out.printf("F23_INPUT variant=%s java=%s os=%s arch=%s cpus=%d heapMax=%d rows=%d limit=%d "
                        + "dataBytes=%d sidecarBytes=%d inputSha256=%s rounds=%d hotPerRound=%d concurrency=1%n",
                VARIANT, System.getProperty("java.runtime.version"), System.getProperty("os.name"),
                System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(),
                ROWS, LIMIT, Files.size(file), Files.size(metadata), EtlJdbcCompiler.hash(rows(0, ROWS)), ROUNDS, HOT);
        try (FileChannel ignored = FileChannel.open(file)) { assertTrue(handles() > 0, "Broken FD meter"); }
        released();
        EcosystemService warmup = reader();
        for (int i = 0; i < 3; i++) checkResponse(json.valueToTree(request(warmup, 0)), 0);
        for (int round = 1; round <= ROUNDS; round++) {
            EcosystemService service = reader();
            for (int pass = 0; pass <= HOT; pass++) time(service, round, pass, 0);
            if (CANDIDATE) {
                for (int i = 0; i < CURSORS.length; i++) time(service, round, HOT + 1 + i, CURSORS[i]);
            }
        }
        EcosystemService measured = reader();
        io(measured, 0, true);
        io(measured, 0, false);
        if (CANDIDATE) {
            for (int after : CURSORS) io(measured, after, false);
        } else {
            assertEquals(2000, measured.listRejects(run, ROWS, 7L, "DBA").get("totalReturned"));
            System.out.println("F23_BASELINE cursor=unsupported maxReturned=2000");
        }
        failures(measured);
        System.out.printf("F23_DONE variant=%s firstPageSamples=%d cursorSamples=%d failures=0%n",
                VARIANT, ROUNDS * (HOT + 1), CANDIDATE ? ROUNDS * CURSORS.length : 0);
    }

    private void publish() throws Exception {
        root = privateRoot(temporary).toRealPath();
        ObjectNode snapshot = frozen(root);
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Page IT", "", snapshot.get("definition")).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy()).get("id");
        run = (String) store.createRun(7L, flow, version, "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        String hash = hash(run);
        plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash);
        String body = rows(0, ROWS);
        ObjectNode d = descriptor(plan, body).put("rowCount", ROWS);
        id = d.path("artifactId").asText();
        file = data(root, d);
        metadata = sidecar(root, d);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlAdmissionGuard guard = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlFlowStore.RejectPermit permit = store.permitRejectPublication(run, 2L, hash, repeat('a', 64), 1L,
                d, new EtlRejectArtifactStore(root.toString()), guard, gate);
        write(file, body);
        ObjectNode confirmed = store.confirmRejectPublication(permit, repeat('a', 64), 1L);
        assertEquals("CONFIRMED", confirmed.path("status").asText());
        assertJson(d, confirmed.get("artifact"));
        assertTrue(Files.size(metadata) > 0);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
    }

    private String rows(int after, int count) {
        StringBuilder body = new StringBuilder();
        for (int n = after + 1; n <= Math.min(ROWS, after + count); n++) body.append(envelope(plan, n));
        return body.toString();
    }

    private EcosystemService reader() {
        EcosystemService service = new EcosystemService(temporary.toString());
        service.setEtlFlowStore(store);
        service.setRejectArtifactAccessService(new EtlRejectArtifactAccessService(store,
                new EtlRejectArtifactStore(root.toString())));
        return service;
    }

    private Object request(EcosystemService service, int after) throws Exception {
        if (after == 0) return service.listRejects(run, LIMIT, 7L, "DBA");
        try { return nextPage.invoke(service, run, LIMIT, after, id, 7L, "DBA"); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception) throw (Exception) failure.getCause();
            throw failure;
        }
    }

    private void assertRows(JsonNode result, int after) throws Exception {
        assertEquals(run, result.path("runId").asText());
        int count = Math.min(ROWS - after, LIMIT);
        assertEquals(count, result.path("totalReturned").asInt());
        assertEquals(count, result.path("records").size());
        for (int i = 0; i < count; i++) {
            int n = after + i + 1;
            JsonNode row = result.get("records").get(i);
            assertEquals(n, row.path("lineNumber").asInt());
            assertEquals("VALIDATION_ERROR", row.path("reason").asText());
            assertEquals(json.readTree(envelope(plan, n)), row.get("payload"));
        }
    }

    private void checkResponse(JsonNode result, int after) throws Exception {
        assertEquals("DURABLE_ARTIFACT_STORE", result.path("source").asText());
        assertRows(result, after);
        if (CANDIDATE) {
            int last = Math.min(ROWS, after + LIMIT);
            assertEquals(id, result.get("artifactId").asText());
            assertEquals(ROWS, result.get("total").asInt());
            assertEquals(last, result.get("nextAfterLine").asInt());
            assertEquals(last < ROWS, result.get("hasMore").booleanValue());
        } else assertFalse(result.has("nextAfterLine"));
        released();
    }

    private void time(EcosystemService service, int round, int pass, int after) throws Exception {
        Body body = new Body();
        long start, end, before, peak, afterHeap, collections, gcMillis;
        try (HeapSampler sampler = new HeapSampler()) {
            collections = gc(false);
            gcMillis = gc(true);
            before = sampler.used();
            start = System.nanoTime();
            json.writeValue(body, request(service, after));
            end = System.nanoTime();
            afterHeap = sampler.used();
            peak = Math.max(sampler.peak, Math.max(before, afterHeap));
            collections = gc(false) - collections;
            gcMillis = gc(true) - gcMillis;
        }
        assertTrue(body.first >= start && body.first <= end && body.size() > 0);
        JsonNode result = json.readTree(body.toByteArray());
        checkResponse(result, after);
        System.out.printf("F23_TIME variant=%s round=%d pass=%d index=%s after=%d returned=%d firstJsonNs=%d "
                        + "elapsedNs=%d responseBytes=%d heapBefore=%d sampledPeakBytes=%d heapAfter=%d gcCount=%d "
                        + "gcMs=%d recordsSha256=%s%n", VARIANT, round, pass, pass == 0 ? "cold" : "hot", after,
                result.get("totalReturned").asInt(), body.first - start, end - start, body.size(), before, peak,
                afterHeap, collections, gcMillis, EtlJdbcCompiler.hash(result.get("records").toString()));
    }

    private void io(EcosystemService service, int after, boolean cold) throws Exception {
        Body body = new Body();
        long[] actual = measureReads(() -> json.writeValue(body, request(service, after)));
        checkResponse(json.readTree(body.toByteArray()), after);
        long page = rows(after, LIMIT).getBytes(StandardCharsets.UTF_8).length;
        System.out.printf("F23_IO variant=%s index=%s after=%d dataReadBytes=%d sidecarReadBytes=%d pageBytes=%d "
                        + "responseBytes=%d%n", VARIANT, cold ? "cold" : "hot", after, actual[0], actual[1], page, body.size());
        // Expected counts independently derived from fixture sizes; observed bytes come only from JFR.
        long size = Files.size(file);
        assertEquals(CANDIDATE ? page + (cold ? size : 0) : 3L * size, actual[0]);
        assertEquals(Files.size(metadata), actual[1]);
    }

    // Reflect only the optional JFR API so normal test compilation still works on Java 8 without JFR.
    // The explicit performance test fails if the recorder or file-read events are unavailable.
    private long[] measureReads(Action action) throws Exception {
        Path dump = temporary.resolve(UUID.randomUUID() + ".jfr");
        Class<?> recording = Class.forName("jdk.jfr.Recording");
        try (AutoCloseable rec = (AutoCloseable) recording.getConstructor().newInstance()) {
            Object event = recording.getMethod("enable", String.class).invoke(rec, "jdk.FileRead");
            Class<?> settings = Class.forName("jdk.jfr.EventSettings");
            settings.getMethod("withoutThreshold").invoke(event);
            settings.getMethod("withoutStackTrace").invoke(event);
            recording.getMethod("start").invoke(rec);
            action.run();
            recording.getMethod("stop").invoke(rec);
            recording.getMethod("dump", Path.class).invoke(rec, dump);
        }
        Class<?> recordingFile = Class.forName("jdk.jfr.consumer.RecordingFile");
        Method eventType = Class.forName("jdk.jfr.consumer.RecordedEvent").getMethod("getEventType");
        Method name = Class.forName("jdk.jfr.EventType").getMethod("getName");
        Class<?> object = Class.forName("jdk.jfr.consumer.RecordedObject");
        Method path = object.getMethod("getString", String.class), number = object.getMethod("getLong", String.class);
        long[] bytes = new long[2];
        for (Object event : (Iterable<?>) recordingFile.getMethod("readAllEvents", Path.class).invoke(null, dump)) {
            if (!"jdk.FileRead".equals(name.invoke(eventType.invoke(event)))) continue;
            String source = (String) path.invoke(event, "path");
            if (file.toString().equals(source)) bytes[0] += (Long) number.invoke(event, "bytesRead");
            if (metadata.toString().equals(source)) bytes[1] += (Long) number.invoke(event, "bytesRead");
        }
        return bytes;
    }

    // The service returns a materialized page. Abort consumption at the first JSON write, not a socket.
    private void cancelSink(EcosystemService service) {
        OutputStream cancelled = new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("cancelled sink"); }
        };
        IOException stopped = assertThrows(IOException.class, () -> json.writeValue(cancelled, request(service, 0)));
        assertEquals("cancelled sink", stopped.getMessage());
    }

    private void failures(EcosystemService service) throws Exception {
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> service.listRejects(run, LIMIT, 99L, "DBA"));
        released();
        cancelSink(service);
        released();
        checkResponse(json.valueToTree(request(service, 0)), 0);
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.WRITE)) {
            assertEquals(1, out.write(ByteBuffer.wrap(new byte[]{'!'})));
        }
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> request(service, 0));
        released();
        System.out.printf("F23_NEGATIVE variant=%s acl=403 cancelledJsonSink=true reread=true corrupt=409 "
                + "artifactFds=0 boundConnection=false%n", VARIANT);
    }

    private int handles() throws IOException {
        int count = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc/self/fd"))) {
            for (Path fd : entries) {
                try { if (Files.readSymbolicLink(fd).startsWith(root)) count++; }
                catch (NoSuchFileException closedConcurrently) { /* unrelated transient JVM descriptor */ }
            }
        }
        return count;
    }

    private void released() throws IOException {
        assertEquals(0, handles(), "Leaked handle under the private artifact root");
        assertNoConnection();
    }

    private void assertNoConnection() {
        assertFalse(TransactionSynchronizationManager.hasResource(dataSource));
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(1, sessions(), "Only the H2 observer connection should remain");
    }

    private int sessions() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS", Integer.class);
    }

    private static long gc(boolean time) {
        long total = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long value = time ? bean.getCollectionTime() : bean.getCollectionCount();
            assertTrue(value >= 0, "GC telemetry unavailable");
            total += value;
        }
        return total;
    }

    private interface Action { void run() throws Exception; }

    private static final class Body extends ByteArrayOutputStream {
        long first;
        @Override public void write(int b) {
            if (count == 0) first = System.nanoTime();
            super.write(b);
        }
        @Override public void write(byte[] b, int off, int length) {
            if (count == 0 && length > 0) first = System.nanoTime();
            super.write(b, off, length);
        }
    }

    /** JVM-wide used heap sampled every ~1 ms plus request endpoints; not allocated bytes or an exact maximum. */
    private static final class HeapSampler implements AutoCloseable {
        final MemoryMXBean heap = ManagementFactory.getMemoryMXBean();
        volatile long peak;
        final Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                peak = Math.max(peak, used());
                LockSupport.parkNanos(1000000L);
            }
        }, "reject-page-heap");
        HeapSampler() { thread.setDaemon(true); thread.start(); }
        long used() { return heap.getHeapMemoryUsage().getUsed(); }
        @Override public void close() throws InterruptedException {
            thread.interrupt();
            thread.join(5000L);
            assertFalse(thread.isAlive(), "Leaked sampler");
        }
    }
}
