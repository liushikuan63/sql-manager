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
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only bridge to the package-private transport seam; no sockets or DNS queries. */
public final class HttpRecordSourceTestSupport {
    private HttpRecordSourceTestSupport() { }

    public static Exchange inMemoryJsonSource(String url, RecordSchema schema, RecordFileLimits limits,
                                              long maxBytes, int maxPages, ExecutionHooks hooks,
                                              long deadlineNanos, byte[] bytes) throws IOException {
        Exchange exchange = new Exchange();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(HttpEndpointPolicy.canonicalOrigin(url)),
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})});
        ByteArrayInputStream body = new ByteArrayInputStream(bytes.clone());
        PinnedHttpTransport.Response response = new PinnedHttpTransport.Response() {
            public int statusCode() { return 200; }
            public List<String> headerValues(String name) {
                if ("content-type".equalsIgnoreCase(name)) return List.of("application/json; charset=utf-8");
                if ("content-length".equalsIgnoreCase(name)) return List.of(Integer.toString(bytes.length));
                return List.of();
            }
            public InputStream body() { return body; }
            public void close() throws IOException { body.close(); exchange.responseCloses.incrementAndGet(); }
        };
        exchange.source = new HttpRecordSource(url, schema, limits, FileRecordSource.Format.JSON_ARRAY,
                maxBytes, maxPages, policy, hooks, deadlineNanos, (target, timeoutMillis) -> {
                    if (timeoutMillis < 1 || exchange.opens.incrementAndGet() != 1) {
                        throw new IOException("UNEXPECTED_OFFLINE_HTTP_OPEN");
                    }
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

    public static final class Exchange {
        private HttpRecordSource source;
        private final AtomicInteger opens = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger responseCloses = new AtomicInteger();
        private final AtomicInteger transportCloses = new AtomicInteger();
        private Exchange() { }
        public HttpRecordSource source() { return source; }
        public int opens() { return opens.get(); }
        public int executions() { return executions.get(); }
        public int responseCloses() { return responseCloses.get(); }
        public int transportCloses() { return transportCloses.get(); }
    }
}
