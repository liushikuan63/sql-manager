package com.sqlmanager.etl.connector.http;

import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.core.RecordSchema;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only bridge to the package-private transport seam; no sockets or DNS queries. */
public final class HttpRecordSourceTestSupport {
    private HttpRecordSourceTestSupport() { }

    public static Exchange inMemoryJsonSource(String url, RecordSchema schema, RecordFileLimits limits,
                                              long maxBytes, int maxPages, ExecutionHooks hooks,
                                              long deadlineNanos, byte[] bytes) throws IOException {
        return inMemoryJsonSequence(url, schema, limits, maxBytes, maxPages, 0, hooks, deadlineNanos,
                new Reply(200, Map.of("content-length", List.of(Integer.toString(bytes.length))), bytes));
    }

    public static Exchange inMemoryJsonSequence(String url, RecordSchema schema, RecordFileLimits limits,
                                                long maxBytes, int maxPages, int maxRetries, ExecutionHooks hooks,
                                                long deadlineNanos, Reply... replies) throws IOException {
        Exchange exchange = new Exchange();
        List<Reply> sequence = List.of(replies);
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(HttpEndpointPolicy.canonicalOrigin(url)),
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})});
        exchange.source = new HttpRecordSource(url, schema, limits, FileRecordSource.Format.JSON_ARRAY,
                maxBytes, maxPages, maxRetries, policy, hooks, deadlineNanos, (target, timeoutMillis) -> {
                    int index = exchange.opens.getAndIncrement();
                    if (timeoutMillis < 1 || index >= sequence.size()
                            || exchange.responseCloses.get() != index || exchange.transportCloses.get() != index) {
                        throw new IOException("UNEXPECTED_OFFLINE_HTTP_OPEN");
                    }
                    Reply reply = sequence.get(index);
                    ByteArrayInputStream body = new ByteArrayInputStream(reply.body().clone());
                    PinnedHttpTransport.Response response = new PinnedHttpTransport.Response() {
                        public int statusCode() { return reply.status(); }
                        public List<String> headerValues(String name) {
                            return reply.headers().getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
                        }
                        public InputStream body() { exchange.bodyRequests.incrementAndGet(); return body; }
                        public void close() throws IOException { body.close(); exchange.responseCloses.incrementAndGet(); }
                    };
                    return new HttpRecordSource.Transport() {
                        private final AtomicBoolean cancelled = new AtomicBoolean();
                        public PinnedHttpTransport.Response execute() throws IOException {
                            if (cancelled.get()) throw new IOException("OFFLINE_HTTP_CANCELLED");
                            exchange.executions.incrementAndGet();
                            return response;
                        }
                        public void cancel() { cancelled.set(true); }
                        public void close() { exchange.transportCloses.incrementAndGet(); }
                    };
                });
        return exchange;
    }

    /** Header keys are lowercase, matching the transport's case-insensitive lookup. */
    public record Reply(int status, Map<String, List<String>> headers, byte[] body) { }

    public static final class Exchange {
        private HttpRecordSource source;
        private final AtomicInteger opens = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger responseCloses = new AtomicInteger();
        private final AtomicInteger transportCloses = new AtomicInteger();
        private final AtomicInteger bodyRequests = new AtomicInteger();
        private Exchange() { }
        public HttpRecordSource source() { return source; }
        public int opens() { return opens.get(); }
        public int executions() { return executions.get(); }
        public int responseCloses() { return responseCloses.get(); }
        public int transportCloses() { return transportCloses.get(); }
        public int bodyRequests() { return bodyRequests.get(); }
    }
}
