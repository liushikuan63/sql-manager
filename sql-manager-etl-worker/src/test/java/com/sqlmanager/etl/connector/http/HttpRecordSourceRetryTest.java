package com.sqlmanager.etl.connector.http;

import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Actual HttpRecordSource state transitions with injected offline DNS and transport. */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class HttpRecordSourceRetryTest {
    private static final String ORIGIN = "https://api.example.test";
    private static final String URL = ORIGIN + "/orders?page=1";
    private static final RecordSchema IDS = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));

    @ParameterizedTest @EnumSource(FileRecordSource.Format.class)
    void retriesOnlyUnreadStatusResponsesAndReauthorizesEachAttempt(FileRecordSource.Format format) throws Exception {
        Script script = new Script(status(429), status(503), page(format, 1, ""));
        AtomicInteger resolutions = new AtomicInteger();
        List<TypedRecord> rows = new ArrayList<>();
        try (HttpRecordSource source = source(script, format, 1, 2, 4096, RecordFileLimits.defaults(),
                new Hooks(), policy(resolutions), afterMillis(8000))) {
            source.read(rows::add);
        }
        assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), rows);
        assertEquals(List.of(URL, URL, URL), script.urls);
        assertEquals(List.of(1, 2, 3), script.pins);
        assertEquals(3, resolutions.get());
        assertEquals(0, script.responses.get(0).bodyRequests.get());
        assertEquals(0, script.responses.get(1).bodyRequests.get());
        assertEquals(3, script.closes.get());
        assertTrue(script.timeouts.get(2) < script.timeouts.getFirst(), "The original deadline must lose elapsed retry time");
        assertGap(script, 1, 250);
        assertGap(script, 2, 500);
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 3})
    void retryLimitBoundsExactRequestsAndExponentialBackoff(int retries) throws Exception {
        Script script = new Script(status(503), status(503), status(503), status(503));
        try (HttpRecordSource source = source(script, 1, retries, new Hooks(), afterMillis(8000))) {
            assertEquals("HTTP_STATUS", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        }
        assertEquals(retries + 1, script.opens.get());
        assertEquals(retries + 1, script.closes.get());
        for (int index = 0; index <= retries; index++) {
            assertEquals(0, script.responses.get(index).bodyRequests.get());
            if (index > 0) assertGap(script, index, 250L << (index - 1));
        }
    }

    @ParameterizedTest @ValueSource(ints = {201, 204, 301, 400, 401, 403, 404, 408, 500, 502, 504})
    void otherStatusesNeverRetryOrReadTheirBodies(int status) throws Exception {
        Script script = new Script(new Response(status, Map.of("retry-after", List.of("invalid")), "private"));
        try (HttpRecordSource source = source(script, 1, 3, new Hooks(), afterMillis(3000))) {
            assertEquals("HTTP_STATUS", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        }
        assertEquals(1, script.opens.get());
        assertEquals(0, script.responses.getFirst().bodyRequests.get());
    }

    @ParameterizedTest @ValueSource(strings = {"1, 1", "", "+1", "Sun, 06 Nov 1994 08:49:37 GMT, 0"})
    void invalidRetryAfterStopsBeforeOpeningAnotherTransport(String header) throws Exception {
        Script script = new Script(new Response(429, Map.of("retry-after", List.of(header)), "private"));
        try (HttpRecordSource source = source(script, 1, 1, new Hooks(), afterMillis(3000))) {
            assertEquals("HTTP_RETRY_AFTER", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        }
        assertEquals(1, script.opens.get());
        assertEquals(1, script.closes.get());
        assertEquals(0, script.responses.getFirst().bodyRequests.get());
    }

    @Test void duplicateRetryAfterFieldsFailClosed() throws Exception {
        Script script = new Script(new Response(503, Map.of("retry-after", List.of("0", "0")), "private"));
        try (HttpRecordSource source = source(script, 1, 1, new Hooks(), afterMillis(3000))) {
            assertEquals("HTTP_RETRY_AFTER", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        }
        assertEquals(1, script.opens.get());
    }

    @ParameterizedTest @ValueSource(strings = {"response", "transport"})
    void failedCloseIsStickyAndBlocksReauthorizationAndCommit(String owner) throws Exception {
        Response first = status(429);
        Script script = new Script(first);
        if (owner.equals("response")) first.closeFailure = true;
        else script.closeFailure = true;
        AtomicInteger resolutions = new AtomicInteger();
        HttpRecordSource source = source(script, FileRecordSource.Format.JSON_ARRAY, 1, 3, 4096,
                RecordFileLimits.defaults(), new Hooks(), policy(resolutions), afterMillis(3000));
        assertEquals("HTTP_CLOSE_FAILED", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        assertEquals("HTTP_CLOSE_FAILED", assertThrows(IOException.class, source::close).getMessage());
        assertEquals("HTTP_CLOSE_FAILED", assertThrows(IOException.class, source::close).getMessage());
        assertEquals(1, resolutions.get());
        assertEquals(1, script.opens.get());
        assertEquals(1, script.closes.get());
    }

    @ParameterizedTest @EnumSource(FileRecordSource.Format.class)
    void retriesArePerPageAndErrorBodiesConsumeNeitherPageNorByteNorRowBudgets(FileRecordSource.Format format)
            throws Exception {
        Response first = page(format, 1, "</page/2>; rel=next");
        Response second = page(format, 2, "");
        long exactBytes = first.bytes.length + second.bytes.length;
        Script script = new Script(status(429), first, status(503), second);
        List<TypedRecord> rows = new ArrayList<>();
        RecordFileLimits limits = new RecordFileLimits(4096, 2, 1024, 4096);
        try (HttpRecordSource source = source(script, format, 2, 1, exactBytes, limits, new Hooks(),
                policy(new AtomicInteger()), afterMillis(8000))) {
            source.read(rows::add);
        }
        assertEquals(List.of(new TypedRecord(IDS, List.of(1L)), new TypedRecord(IDS, List.of(2L))), rows);
        assertEquals(List.of(URL, URL, ORIGIN + "/page/2", ORIGIN + "/page/2"), script.urls);
        assertEquals(4, script.opens.get());
        assertEquals(4, script.closes.get());
    }

    @ParameterizedTest @ValueSource(strings = {"2", "99999999999999999999999999999999999999999"})
    void serverWaitSharesOriginalDeadlineAndLargeNumbersNeverOverflowIntoImmediateRetry(String delay) throws Exception {
        Script script = new Script(new Response(429, Map.of("retry-after", List.of(delay)), "private"));
        HttpRecordSource source = source(script, 1, 3, new Hooks(), afterMillis(450));
        long start = System.nanoTime();
        assertEquals("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, () -> source.read(row -> fail())).getMessage());
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(300));
        assertEquals("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close).getMessage());
        assertEquals(1, script.opens.get());
        assertEquals(1, script.closes.get());
    }

    @Test void responseCloseTimeConsumesTheOriginalDeadline() throws Exception {
        Response first = status(503);
        first.onClose = () -> Thread.sleep(450);
        Script script = new Script(first);
        HttpRecordSource source = source(script, 1, 3, new Hooks(), afterMillis(300));
        assertEquals("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, () -> source.read(row -> fail())).getMessage());
        assertEquals("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close).getMessage());
        assertEquals(1, script.opens.get());
    }

    @ParameterizedTest @EnumSource(value = FailureCode.class, names = {"CANCELLED", "LEASE_LOST", "ADMISSION_DENIED"})
    void admissionRevocationDuringWaitStopsWithItsExactCode(FailureCode code) throws Exception {
        Script script = new Script(new Response(503, Map.of("retry-after", List.of("10")), "private"));
        Hooks hooks = new Hooks();
        HttpRecordSource source = source(script, 1, 3, hooks, afterMillis(8000));
        Read read = new Read(source);
        try {
            assertTrue(script.responses.getFirst().closed.await(3, TimeUnit.SECONDS));
            hooks.rejection.set(code);
            ExecutionHooks.Halt halt = assertInstanceOf(ExecutionHooks.Halt.class, read.failure());
            assertEquals(code, halt.code());
            assertEquals(code, assertThrows(ExecutionHooks.Halt.class, source::close).code());
            assertEquals(1, script.opens.get());
        } finally { read.cleanup(source); }
    }

    @Test void interruptedWaitCancelsWithoutAnotherRequest() throws Exception {
        Script script = new Script(new Response(429, Map.of("retry-after", List.of("10")), "private"));
        HttpRecordSource source = source(script, 1, 3, new Hooks(), afterMillis(8000));
        Read read = new Read(source);
        try {
            assertTrue(script.responses.getFirst().closed.await(3, TimeUnit.SECONDS));
            read.thread.interrupt();
            assertEquals(FailureCode.CANCELLED, assertInstanceOf(ExecutionHooks.Halt.class, read.failure()).code());
            assertEquals(FailureCode.CANCELLED, assertThrows(ExecutionHooks.Halt.class, source::close).code());
            assertEquals(1, script.opens.get());
        } finally { read.cleanup(source); }
    }

    @Test void blockedPeriodicAdmissionCannotDisableTheIndependentDeadlineDuringWait() throws Exception {
        Script script = new Script(new Response(429, Map.of("retry-after", List.of("10")), "private"));
        Hooks hooks = new Hooks();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hooks.periodic = () -> { entered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)); };
        HttpRecordSource source = source(script, 1, 3, hooks, afterMillis(700));
        Read read = new Read(source);
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals("HTTP_DEADLINE", assertInstanceOf(SQLTimeoutException.class, read.failure()).getMessage());
            assertEquals(1L, release.getCount());
            assertEquals(1, script.opens.get());
            release.countDown();
            assertEquals("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close).getMessage());
        } finally { release.countDown(); read.cleanup(source); }
    }

    @Test void nextAttemptAdmissionDenialPreventsDnsAndTransportCreation() throws Exception {
        Hooks hooks = new Hooks();
        Response first = status(503);
        first.onClose = () -> hooks.rejection.set(FailureCode.ADMISSION_DENIED);
        Script script = new Script(first);
        AtomicInteger resolutions = new AtomicInteger();
        HttpRecordSource source = source(script, FileRecordSource.Format.JSON_ARRAY, 1, 3, 4096,
                RecordFileLimits.defaults(), hooks, policy(resolutions), afterMillis(3000));
        assertEquals(FailureCode.ADMISSION_DENIED,
                assertThrows(ExecutionHooks.Halt.class, () -> source.read(row -> fail())).code());
        assertThrows(ExecutionHooks.Halt.class, source::close);
        assertEquals(1, resolutions.get());
        assertEquals(1, script.opens.get());
    }

    @Test void dnsRebindingOnRetryIsRejectedBeforeOpeningAnotherTransport() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{
                InetAddress.getByAddress(resolutions.incrementAndGet() == 1
                        ? new byte[]{8, 8, 8, 8} : new byte[]{127, 0, 0, 1})});
        Script script = new Script(status(429));
        try (HttpRecordSource source = source(script, FileRecordSource.Format.JSON_ARRAY, 1, 3, 4096,
                RecordFileLimits.defaults(), new Hooks(), policy, afterMillis(3000))) {
            assertEquals("HTTP_ENDPOINT_REJECTED", assertThrows(IOException.class, () -> source.read(row -> fail())).getMessage());
        }
        assertEquals(2, resolutions.get());
        assertEquals(1, script.opens.get());
    }

    @ParameterizedTest @ValueSource(strings = {"malformed", "length", "stream", "checked-consumer", "runtime-consumer"})
    void a200FailureAfterDeliveringARecordNeverReplaysThePage(String failure) throws Exception {
        Response response = new Response(200, Map.of(), "{\"id\":1}\n" + (failure.equals("malformed") ? "{bad}\n" : ""));
        if (failure.equals("length")) response.headers = Map.of("content-length", List.of("500"));
        if (failure.equals("stream")) response.failAfterBytes = true;
        Script script = new Script(response);
        AtomicInteger delivered = new AtomicInteger();
        Exception consumerFailure = failure.equals("runtime-consumer") ? new IllegalStateException("private") : new IOException("private");
        try (HttpRecordSource source = source(script, FileRecordSource.Format.NDJSON, 1, 3, 4096,
                RecordFileLimits.defaults(), new Hooks(), policy(new AtomicInteger()), afterMillis(3000))) {
            Exception caught = assertThrows(Exception.class, () -> source.read(row -> {
                delivered.incrementAndGet();
                if (failure.endsWith("consumer")) throw consumerFailure;
            }));
            if (failure.endsWith("consumer")) assertSame(consumerFailure, caught);
            assertEquals(1, delivered.get());
        }
        assertEquals(1, script.opens.get());
        assertEquals(1, response.bodyRequests.get());
    }

    private static HttpRecordSource source(Script script, int pages, int retries, Hooks hooks, long deadline) throws IOException {
        return source(script, FileRecordSource.Format.JSON_ARRAY, pages, retries, 4096,
                RecordFileLimits.defaults(), hooks, policy(new AtomicInteger()), deadline);
    }

    private static HttpRecordSource source(Script script, FileRecordSource.Format format, int pages, int retries,
                                           long bytes, RecordFileLimits limits, Hooks hooks,
                                           HttpEndpointPolicy policy, long deadline) {
        return new HttpRecordSource(URL, IDS, limits, format, bytes, pages, retries, policy, hooks, deadline, script);
    }

    private static HttpEndpointPolicy policy(AtomicInteger resolutions) throws IOException {
        return new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{
                InetAddress.getByAddress(new byte[]{8, 8, 8, (byte) resolutions.incrementAndGet()})});
    }

    private static Response page(FileRecordSource.Format format, int id, String link) {
        Map<String, List<String>> hdrs = link.isEmpty() ? Map.of() : Map.of("link", List.of(link));
        if (format == FileRecordSource.Format.XLSX) {
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                com.sqlmanager.etl.connector.file.ExcelXlsxCodec.writeRows(out, List.of("id"), List.of(List.of(id)));
                return new Response(200, hdrs, out.toByteArray());
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        }
        String data = switch (format) {
            case CSV -> "id\n" + id + "\n";
            case JSON_ARRAY -> "[{\"id\":" + id + "}]";
            case NDJSON -> "{\"id\":" + id + "}\n";
            case XLSX -> throw new AssertionError();
        };
        return new Response(200, hdrs, data);
    }

    private static Response status(int status) { return new Response(status, Map.of(), "PRIVATE".repeat(1000)); }
    private static long afterMillis(long millis) { return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis); }

    private static void assertGap(Script script, int index, long minimumMillis) {
        assertTrue(script.openedAt.get(index) - script.openedAt.get(index - 1) >= TimeUnit.MILLISECONDS.toNanos(minimumMillis - 5),
                "Attempt " + index + " must wait at least " + minimumMillis + " ms");
    }

    private static final class Script implements HttpRecordSource.TransportFactory {
        final List<Response> responses;
        final AtomicInteger opens = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final List<String> urls = new ArrayList<>();
        final List<Integer> pins = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        final List<Long> openedAt = new ArrayList<>();
        boolean closeFailure;
        Script(Response... responses) { this.responses = List.of(responses); }
        public HttpRecordSource.Transport open(HttpEndpointPolicy.ValidatedTarget target, int timeout) {
            int index = opens.getAndIncrement();
            assertTrue(index < responses.size(), "Unexpected HTTP replay");
            assertEquals(index, closes.get(), "Previous transport must close before the next open");
            for (int previous = 0; previous < index; previous++) assertEquals(1, responses.get(previous).closes.get());
            urls.add(target.uri().toString());
            pins.add(target.pinnedAddresses().getFirst().getAddress()[3] & 255);
            timeouts.add(timeout);
            openedAt.add(System.nanoTime());
            return new HttpRecordSource.Transport() {
                public PinnedHttpTransport.Response execute() { return responses.get(index); }
                public void cancel() { }
                public void close() throws IOException {
                    closes.incrementAndGet();
                    if (closeFailure) throw new IOException("private");
                }
            };
        }
    }

    private static final class Response implements PinnedHttpTransport.Response {
        final int status;
        Map<String, List<String>> headers;
        final byte[] bytes;
        final AtomicInteger bodyRequests = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final CountDownLatch closed = new CountDownLatch(1);
        boolean closeFailure;
        boolean failAfterBytes;
        CheckedAction onClose = () -> { };
        Response(int status, Map<String, List<String>> headers, String data) {
            this(status, headers, data.getBytes(StandardCharsets.UTF_8));
        }
        Response(int status, Map<String, List<String>> headers, byte[] data) {
            this.status = status;
            this.headers = headers;
            this.bytes = data;
        }
        public int statusCode() { return status; }
        public List<String> headerValues(String name) {
            assertEquals(0, closes.get(), "Headers must be read before response close");
            return headers.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
        }
        public InputStream body() {
            bodyRequests.incrementAndGet();
            return new InputStream() {
                private final ByteArrayInputStream data = new ByteArrayInputStream(bytes);
                public int read() throws IOException {
                    int next = data.read();
                    if (next < 0 && failAfterBytes) throw new IOException("private");
                    return next;
                }
            };
        }
        public void close() throws IOException {
            closes.incrementAndGet();
            closed.countDown();
            try { onClose.run(); } catch (Exception failure) { throw new IOException("private"); }
            if (closeFailure) throw new IOException("private");
        }
    }

    private static final class Hooks implements ExecutionHooks {
        final AtomicReference<FailureCode> rejection = new AtomicReference<>();
        CheckedAction periodic = () -> { };
        public void checkMayWrite() throws Exception {
            if (Thread.currentThread().getName().equals("etl-http-admission")) periodic.run();
            FailureCode code = rejection.get();
            if (code != null) throw new Halt(code);
        }
        public CommitDecision beforeCommit() { throw new AssertionError("Source cannot commit"); }
        public void afterCommit() { throw new AssertionError("Source cannot commit"); }
        public void afterRollback() { throw new AssertionError("Source cannot roll back"); }
        public void outcomeUnknown() { throw new AssertionError("Source cannot classify a transaction"); }
    }

    private static final class Read {
        final AtomicReference<Throwable> result = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        final Thread thread;
        Read(RecordSource source) {
            thread = Thread.ofVirtual().name("retry-test-read").start(() -> {
                try { source.read(row -> fail("Waiting source cannot deliver a row")); }
                catch (Throwable failure) { result.set(failure); }
                finally { done.countDown(); }
            });
        }
        Throwable failure() throws InterruptedException {
            assertTrue(done.await(3, TimeUnit.SECONDS), "Read did not stop within the bounded wait");
            assertNotNull(result.get());
            return result.get();
        }
        void cleanup(HttpRecordSource source) throws Exception {
            thread.interrupt();
            thread.join(3000);
            assertFalse(thread.isAlive());
            try { source.close(); } catch (Exception expectedStop) { }
        }
    }

    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
