package com.sqlmanager.etl.connector.http;

import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.JsonRecordCodec;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.PreviewLimitReached;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

public final class HttpRecordSource implements RecordSource {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private final String url;
    private final RecordSchema schema;
    private final RecordFileLimits limits;
    private final FileRecordSource.Format format;
    private final long maxBytes;
    private final int maxPages;
    private final int maxRetries;
    private final HttpEndpointPolicy policy;
    private final ExecutionHooks hooks;
    private final long deadlineNanos;
    private final TransportFactory factory;
    private final int previewMaxPages;
    private final BooleanSupplier sampleFull;
    private final Object lifecycle = new Object();
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private final AtomicBoolean guardsStopped = new AtomicBoolean();
    private volatile Transport transport;
    private volatile PinnedHttpTransport.Response response;
    private volatile FutureTask<HttpEndpointPolicy.ValidatedTarget> dns;
    private volatile Thread deadlineGuard;
    private volatile Thread admissionGuard;
    private boolean attempted;
    private boolean readFinished;
    private boolean closed;
    private String closeFailure;
    // These counters belong to the single read attempt, not to an individual response.
    private long bytesRead;
    private long rowsRead;

    public HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                            long maxBytes, HttpEndpointPolicy policy, ExecutionHooks hooks, long deadlineNanos) {
        this(url, schema, limits, format, maxBytes, 1, policy, hooks, deadlineNanos);
    }

    public HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                            long maxBytes, int maxPages, HttpEndpointPolicy policy, ExecutionHooks hooks, long deadlineNanos) {
        this(url, schema, limits, format, maxBytes, maxPages, 0, policy, hooks, deadlineNanos);
    }

    public HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                            long maxBytes, int maxPages, int maxRetries, HttpEndpointPolicy policy,
                            ExecutionHooks hooks, long deadlineNanos) {
        this(url, schema, limits, format, maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos, java.util.Map.of());
    }

    public HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                            long maxBytes, int maxPages, int maxRetries, HttpEndpointPolicy policy,
                            ExecutionHooks hooks, long deadlineNanos, java.util.Map<String, String> extraHeaders) {
        this(url, schema, limits, format, maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos,
                (target, timeout) -> {
                    PinnedHttpTransport delegate = new PinnedHttpTransport(target, timeout, extraHeaders);
                    return new Transport() {
                        @Override public PinnedHttpTransport.Response execute() throws IOException { return delegate.execute(); }
                        @Override public void cancel() { delegate.cancel(); }
                        @Override public void close() throws IOException { delegate.close(); }
                    };
                }, 0, () -> false);
    }

    public HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                            long maxBytes, int maxPages, int maxRetries, HttpEndpointPolicy policy,
                            ExecutionHooks hooks, long deadlineNanos, int previewMaxPages, BooleanSupplier sampleFull) {
        this(url, schema, limits, format, maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos, (target, timeout) -> {
            PinnedHttpTransport delegate = new PinnedHttpTransport(target, timeout);
            return new Transport() {
                @Override public PinnedHttpTransport.Response execute() throws IOException { return delegate.execute(); }
                @Override public void cancel() { delegate.cancel(); }
                @Override public void close() throws IOException { delegate.close(); }
            };
        }, previewMaxPages, sampleFull);
    }

    HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                     long maxBytes, HttpEndpointPolicy policy, ExecutionHooks hooks, long deadlineNanos,
                     TransportFactory factory) {
        this(url, schema, limits, format, maxBytes, 1, policy, hooks, deadlineNanos, factory);
    }

    HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                     long maxBytes, int maxPages, HttpEndpointPolicy policy, ExecutionHooks hooks, long deadlineNanos,
                     TransportFactory factory) {
        this(url, schema, limits, format, maxBytes, maxPages, 0, policy, hooks, deadlineNanos, factory);
    }

    HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                     long maxBytes, int maxPages, int maxRetries, HttpEndpointPolicy policy, ExecutionHooks hooks,
                     long deadlineNanos, TransportFactory factory) {
        this(url, schema, limits, format, maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos, factory, 0, () -> false);
    }

    HttpRecordSource(String url, RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format,
                     long maxBytes, int maxPages, int maxRetries, HttpEndpointPolicy policy, ExecutionHooks hooks,
                     long deadlineNanos, TransportFactory factory, int previewMaxPages, BooleanSupplier sampleFull) {
        if (url == null || url.isEmpty() || schema == null || limits == null || format == null
                || maxBytes < 1 || maxBytes > RecordFileLimits.MAX_BYTES || maxBytes > limits.maxBytes()
                || maxPages < 1 || maxPages > 100
                || maxRetries < 0 || maxRetries > 3
                || previewMaxPages < 0 || previewMaxPages > 5
                || policy == null || hooks == null || factory == null || sampleFull == null) {
            throw new IllegalArgumentException("HTTP_ARGUMENT");
        }
        this.url = url;
        this.schema = schema;
        this.limits = limits;
        this.format = format;
        this.maxBytes = maxBytes;
        this.maxPages = maxPages;
        this.maxRetries = maxRetries;
        this.policy = policy;
        this.hooks = hooks;
        this.deadlineNanos = deadlineNanos;
        this.factory = factory;
        this.previewMaxPages = previewMaxPages;
        this.sampleFull = sampleFull;
    }

    @Override public void read(RowConsumer consumer) throws Exception {
        Objects.requireNonNull(consumer, "HTTP_ARGUMENT");
        synchronized (lifecycle) {
            if (closed || attempted) throw io("HTTP_SOURCE_STATE");
            attempted = true;
            deadlineGuard = Thread.ofVirtual().name("etl-http-deadline").start(this::watchDeadline);
        }
        try {
            checkActive();
            checkAdmission();
            synchronized (lifecycle) {
                if (closed) throw io("HTTP_SOURCE_STATE");
                admissionGuard = Thread.ofVirtual().name("etl-http-admission").start(this::watchAdmission);
            }
            Set<String> visited = new HashSet<>();
            Set<String> bodyHashes = new HashSet<>();
            String current = HttpEndpointPolicy.canonicalUrl(url);
            String origin = HttpEndpointPolicy.canonicalOrigin(current);
            for (int page = 1; ; page++) {
                checkActive();
                if (page > 1) checkAdmission();
                if (!visited.add(current)) throw io("HTTP_PAGE_CYCLE");
                String next = readPage(current, origin, consumer, bodyHashes);
                if (next == null) break;
                if (visited.contains(next)) throw io("HTTP_PAGE_CYCLE");
                if (sampleFull.getAsBoolean()) {
                    closePage();
                    throw new PreviewLimitReached(PreviewLimitReached.Reason.SAMPLE_ROW_LIMIT);
                }
                if (previewMaxPages > 0 && page >= previewMaxPages) {
                    closePage();
                    throw new PreviewLimitReached(PreviewLimitReached.Reason.HTTP_PAGE_LIMIT);
                }
                if (page >= maxPages) throw io("HTTP_PAGE_LIMIT");
                closePage(); // A failed close must prevent another request and prevent commit.
                checkActive();
                current = next;
            }
            checkActive();
        } catch (Exception failure) {
            checkActive();
            throw failure;
        } finally {
            synchronized (lifecycle) { readFinished = true; }
        }
    }

    private String readPage(String requestUrl, String origin, RowConsumer consumer, Set<String> bodyHashes) throws Exception {
        long remainingBytes = maxBytes - bytesRead;
        if (remainingBytes <= 0) throw io("HTTP_BODY_LIMIT");
        PinnedHttpTransport.Response received = openPage(requestUrl);
        List<String> encoding = received.headerValues("Content-Encoding");
        if (!encoding.isEmpty() && (encoding.size() != 1 || !"identity".equalsIgnoreCase(encoding.get(0).trim()))) {
            throw io("HTTP_CONTENT_ENCODING");
        }
        long expected = contentLength(received.headerValues("Content-Length"), remainingBytes);
        List<String> transfer = received.headerValues("Transfer-Encoding");
        if (!transfer.isEmpty() && (expected >= 0 || transfer.size() != 1
                || !"chunked".equalsIgnoreCase(transfer.get(0).trim()))) throw io("HTTP_TRANSFER_ENCODING");
        InputStream body = received.body();
        if (body == null) throw io("HTTP_BODY_MISSING");
        CountedInput counted = new CountedInput(body, remainingBytes);
        BufferedInputStream input = new BufferedInputStream(counted, 8192);
        long rowsBefore = rowsRead;
        RowConsumer checkedConsumer = row -> {
            checkActive();
            if (rowsRead >= limits.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
            rowsRead++;
            consumer.accept(row);
            checkActive();
        };
        try {
            switch (format) {
                case CSV -> new CsvRecordCodec().read(input, schema, limits, checkedConsumer::accept);
                case JSON_ARRAY -> new JsonRecordCodec().read(input, schema, limits, JsonRecordCodec.InputFormat.ARRAY, checkedConsumer::accept);
                case NDJSON -> new JsonRecordCodec().read(input, schema, limits, JsonRecordCodec.InputFormat.NDJSON, checkedConsumer::accept);
                case XLSX -> FileRecordSource.readXlsx(input, schema, limits, checkedConsumer::accept);
            }
        } catch (IOException failure) {
            if (counted.overLimit) throw io("HTTP_BODY_LIMIT");
            throw failure;
        }
        checkActive();
        if (input.read() != -1 || !counted.eof || expected >= 0 && counted.count != expected) {
            throw io("HTTP_BODY_LENGTH");
        }
        checkActive();
        bytesRead += counted.count;
        String bodyHash = counted.sha256();
        if (rowsRead > rowsBefore && !bodyHashes.add(bodyHash)) throw io("HTTP_PAGE_DUPLICATE_BODY");
        // A missing maxPages field is the legacy single-request contract: do not
        // turn an otherwise valid one-page response's Link header into a failure.
        return maxPages == 1 ? null : HttpPageLinks.next(received.headerValues("Link"), requestUrl, origin);
    }

    private PinnedHttpTransport.Response openPage(String requestUrl) throws Exception {
        for (int retries = 0; ; retries++) {
            if (retries > 0) checkAdmission();
            PinnedHttpTransport.Response received = openAttempt(requestUrl);
            long receivedNanos = System.nanoTime();
            Instant receivedAt = Instant.now();
            int status = received.statusCode();
            if (status == 200) return received;
            if ((status != 429 && status != 503) || retries >= maxRetries) throw io("HTTP_STATUS");
            long delay;
            try { delay = HttpRetryAfter.delayNanos(received.headerValues("Retry-After"), receivedAt); }
            catch (IOException invalidHeader) { closePage(); throw invalidHeader; }
            // Header access must finish before close invalidates this response. A failed
            // close is sticky and cannot be followed by another request or a commit.
            closePage();
            long backoff = TimeUnit.MILLISECONDS.toNanos(250L << retries);
            awaitRetry(receivedNanos, Math.max(backoff, delay));
        }
    }

    private void awaitRetry(long receivedNanos, long delayNanos) throws Exception {
        for (;;) {
            checkActive();
            long now = System.nanoTime();
            long remaining = delayNanos - (now - receivedNanos);
            if (remaining <= 0) return;
            LockSupport.parkNanos(Math.min(POLL_NANOS, Math.min(remaining, deadlineNanos - now)));
        }
    }

    private PinnedHttpTransport.Response openAttempt(String requestUrl) throws Exception {
        HttpEndpointPolicy.ValidatedTarget target = authorize(requestUrl);
        checkActive();
        Transport opened = factory.open(target, remainingMillis());
        synchronized (lifecycle) {
            if (!closed) transport = opened;
        }
        if (transport != opened) {
            opened.cancel();
            opened.close();
            throw io("HTTP_SOURCE_STATE");
        }
        checkActive();
        PinnedHttpTransport.Response received;
        try { received = opened.execute(); }
        catch (IOException ignored) { checkActive(); throw io("HTTP_TRANSPORT_IO"); }
        synchronized (lifecycle) {
            if (!closed) response = received;
        }
        if (response != received) {
            received.close();
            throw io("HTTP_SOURCE_STATE");
        }
        checkActive();
        return received;
    }

    private void closePage() throws IOException {
        Transport closingTransport;
        PinnedHttpTransport.Response closingResponse;
        synchronized (lifecycle) {
            closingTransport = transport;
            closingResponse = response;
            transport = null;
            response = null;
        }
        IOException failure = null;
        if (closingResponse != null) {
            try { closingResponse.close(); } catch (IOException ignored) { failure = io("HTTP_CLOSE_FAILED"); }
        }
        if (closingTransport != null) {
            try { closingTransport.close(); } catch (IOException ignored) { failure = io("HTTP_CLOSE_FAILED"); }
        }
        if (failure != null) {
            closeFailure = "HTTP_CLOSE_FAILED";
            throw failure;
        }
    }

    @Override public synchronized void close() throws Exception {
        synchronized (lifecycle) {
            if (closed) {
                if (closeFailure != null) throw io(closeFailure);
                checkStopped();
                return;
            }
            closed = true;
            if (attempted && !readFinished) stop.compareAndSet(null, new Stop(null, false, "HTTP_SOURCE_INCOMPLETE"));
        }
        guardsStopped.set(true);
        if (deadlineGuard != null) LockSupport.unpark(deadlineGuard);
        if (admissionGuard != null) LockSupport.unpark(admissionGuard);
        FutureTask<?> resolution = dns;
        if (resolution != null && !resolution.isDone()) resolution.cancel(true);
        Transport connection = transport;
        if (connection != null) connection.cancel();
        if (response != null) try { response.close(); } catch (IOException ignored) { closeFailure = "HTTP_CLOSE_FAILED"; }
        if (connection != null) try { connection.close(); } catch (IOException ignored) { closeFailure = "HTTP_CLOSE_FAILED"; }
        long joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        joinGuard(deadlineGuard, joinDeadline);
        joinGuard(admissionGuard, joinDeadline);
        if (closeFailure != null) throw io(closeFailure);
        if (attempted && System.nanoTime() - deadlineNanos >= 0) {
            stop.compareAndSet(null, new Stop(null, true, "HTTP_DEADLINE"));
        }
        checkStopped();
    }

    private void joinGuard(Thread guard, long joinDeadline) {
        if (guard == null) return;
        boolean interrupted = false;
        while (guard.isAlive()) {
            long remaining = joinDeadline - System.nanoTime();
            if (remaining <= 0) { closeFailure = "HTTP_GUARD_ACTIVE"; break; }
            try { guard.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))); }
            catch (InterruptedException ignored) { interrupted = true; closeFailure = "HTTP_CLOSE_INTERRUPTED"; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private HttpEndpointPolicy.ValidatedTarget authorize(String requestUrl) throws Exception {
        checkActive();
        FutureTask<HttpEndpointPolicy.ValidatedTarget> resolution = new FutureTask<>(() -> policy.authorize(requestUrl));
        synchronized (lifecycle) {
            if (closed) throw io("HTTP_SOURCE_STATE");
            dns = resolution;
            Thread.ofVirtual().name("etl-http-dns").start(resolution);
        }
        for (;;) {
            checkActive();
            try {
                HttpEndpointPolicy.ValidatedTarget target = resolution.get(50, TimeUnit.MILLISECONDS);
                checkActive();
                return target;
            } catch (TimeoutException ignored) {
                checkActive();
            } catch (ExecutionException ignored) {
                checkActive();
                throw io("HTTP_ENDPOINT_REJECTED");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                abort(new Stop(FailureCode.CANCELLED, false, "HTTP_INTERRUPTED"));
                checkStopped();
            } catch (java.util.concurrent.CancellationException ignored) {
                checkActive();
                throw io("HTTP_DNS_CANCELLED");
            }
        }
    }

    private void watchDeadline() {
        while (!guardsStopped.get() && stop.get() == null) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) { abort(new Stop(null, true, "HTTP_DEADLINE")); return; }
            LockSupport.parkNanos(Math.min(remaining, POLL_NANOS));
        }
    }

    private void watchAdmission() {
        while (!guardsStopped.get() && stop.get() == null) {
            LockSupport.parkNanos(POLL_NANOS);
            if (guardsStopped.get() || stop.get() != null) return;
            try { checkAdmission(); }
            catch (Exception failure) {
                Stop rejected = failure instanceof ExecutionHooks.Halt halt
                        ? new Stop(halt.code(), false, "HTTP_HALTED")
                        : new Stop(null, false, "HTTP_ADMISSION_IO");
                abort(rejected);
                return;
            }
        }
    }

    private void checkAdmission() throws Exception {
        try { hooks.checkMayWrite(); }
        catch (ExecutionHooks.Halt halt) { throw halt; }
        catch (Exception ignored) { throw io("HTTP_ADMISSION_IO"); }
        checkActive();
    }

    private void abort(Stop reason) {
        stop.compareAndSet(null, reason);
        FutureTask<?> resolution = dns;
        if (resolution != null) resolution.cancel(true);
        Transport connection = transport;
        if (connection != null) connection.cancel();
    }

    private void checkActive() throws Exception {
        if (Thread.currentThread().isInterrupted()) abort(new Stop(FailureCode.CANCELLED, false, "HTTP_INTERRUPTED"));
        if (System.nanoTime() - deadlineNanos >= 0) abort(new Stop(null, true, "HTTP_DEADLINE"));
        checkStopped();
    }

    private void checkStopped() throws Exception {
        Stop failure = stop.get();
        if (failure != null) {
            if (failure.halt != null) throw new ExecutionHooks.Halt(failure.halt);
            if (failure.timeout) throw new SQLTimeoutException(failure.code);
            throw io(failure.code);
        }
    }

    private int remainingMillis() throws Exception {
        checkActive();
        return (int) Math.max(1, Math.min(10_000, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())));
    }

    private long contentLength(List<String> values, long remainingBytes) throws IOException {
        if (values.isEmpty()) return -1;
        if (values.size() != 1) throw io("HTTP_CONTENT_LENGTH");
        String value = values.get(0).trim();
        if (!value.matches("[0-9]{1,19}")) throw io("HTTP_CONTENT_LENGTH");
        long length;
        try { length = Long.parseLong(value); } catch (NumberFormatException ignored) { throw io("HTTP_CONTENT_LENGTH"); }
        if (length > remainingBytes) throw io("HTTP_BODY_LIMIT");
        return length;
    }

    private final class CountedInput extends InputStream {
        private final InputStream input;
        private final long byteLimit;
        private final MessageDigest digest;
        private long count;
        private boolean eof;
        private boolean overLimit;
        private CountedInput(InputStream input, long byteLimit) {
            this.input = input;
            this.byteLimit = byteLimit;
            try { this.digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("HTTP_DIGEST_UNAVAILABLE"); }
        }
        private String sha256() { return HexFormat.of().formatHex(digest.digest()); }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int length = read(one, 0, 1);
            return length < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            if (stop.get() != null) throw io("HTTP_STOPPED");
            int actual;
            try { actual = input.read(bytes, offset, (int) Math.min(length, byteLimit - count + 1)); }
            catch (IOException ignored) { throw io("HTTP_BODY_IO"); }
            if (actual < 0) { eof = true; return -1; }
            if (actual == 0) throw io("HTTP_BODY_IO");
            count += actual;
            if (count > byteLimit) {
                overLimit = true;
                throw io("HTTP_BODY_LIMIT");
            }
            digest.update(bytes, offset, actual);
            return actual;
        }
    }

    private static IOException io(String code) { return new IOException(code); }
    private record Stop(FailureCode halt, boolean timeout, String code) { }
    @FunctionalInterface interface TransportFactory {
        Transport open(HttpEndpointPolicy.ValidatedTarget target, int timeoutMillis) throws IOException;
    }
    interface Transport extends AutoCloseable {
        PinnedHttpTransport.Response execute() throws IOException;
        void cancel();
        @Override void close() throws IOException;
    }
}
