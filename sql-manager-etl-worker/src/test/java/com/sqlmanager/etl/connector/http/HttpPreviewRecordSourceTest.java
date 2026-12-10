package com.sqlmanager.etl.connector.http;

import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.PreviewLimitReached;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HttpPreviewRecordSourceTest {
    private static final String ORIGIN = "https://api.example.test";
    private static final RecordSchema IDS = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));

    @Test
    void stopsAtPreviewPageCapOrSampleFullBeforeDispatchingNextHttpPage() throws Exception {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN),
                host -> new InetAddress[]{InetAddress.getByName("93.184.216.34")});
        RecordFileLimits limits = new RecordFileLimits(1024 * 1024, 1000, 16384, 1024 * 1024);
        ExecutionHooks hooks = new ExecutionHooks() {
            @Override public void checkMayWrite() { }
            @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
            @Override public void afterCommit() { }
            @Override public void afterRollback() { }
            @Override public void outcomeUnknown() { }
        };

        AtomicInteger calls1 = new AtomicInteger();
        HttpRecordSource pageCapped = new HttpRecordSource(ORIGIN + "/items", IDS, limits,
                FileRecordSource.Format.JSON_ARRAY, 1024 * 1024, 5, 0, policy, hooks,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                (target, timeout) -> new HttpRecordSource.Transport() {
                    @Override public PinnedHttpTransport.Response execute() {
                        int n = calls1.incrementAndGet();
                        byte[] body = ("[" + "{\"id\":" + n + "}]").getBytes(StandardCharsets.UTF_8);
                        return new PinnedHttpTransport.Response() {
                            @Override public int statusCode() { return 200; }
                            @Override public List<String> headerValues(String name) {
                                if ("Content-Length".equalsIgnoreCase(name)) return List.of(String.valueOf(body.length));
                                if ("Link".equalsIgnoreCase(name)) return List.of("<" + ORIGIN + "/items?page=" + (n + 1) + ">; rel=\"next\"");
                                return List.of();
                            }
                            @Override public InputStream body() { return new ByteArrayInputStream(body); }
                            @Override public void close() { }
                        };
                    }
                    @Override public void cancel() { }
                    @Override public void close() { }
                }, 2, () -> false);

        List<Long> seen = new ArrayList<>();
        PreviewLimitReached pageStopped = assertThrows(PreviewLimitReached.class,
                () -> pageCapped.read(row -> seen.add((Long) row.get(0))));
        pageCapped.close();
        assertEquals(PreviewLimitReached.Reason.HTTP_PAGE_LIMIT, pageStopped.reason());
        assertEquals(2, calls1.get());
        assertEquals(List.of(1L, 2L), seen);

        AtomicInteger calls2 = new AtomicInteger();
        AtomicBoolean full = new AtomicBoolean(false);
        HttpRecordSource sampleCapped = new HttpRecordSource(ORIGIN + "/items", IDS, limits,
                FileRecordSource.Format.JSON_ARRAY, 1024 * 1024, 5, 0, policy, hooks,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                (target, timeout) -> new HttpRecordSource.Transport() {
                    @Override public PinnedHttpTransport.Response execute() {
                        int n = calls2.incrementAndGet();
                        byte[] body = ("[" + "{\"id\":" + n + "}]").getBytes(StandardCharsets.UTF_8);
                        return new PinnedHttpTransport.Response() {
                            @Override public int statusCode() { return 200; }
                            @Override public List<String> headerValues(String name) {
                                if ("Content-Length".equalsIgnoreCase(name)) return List.of(String.valueOf(body.length));
                                if ("Link".equalsIgnoreCase(name)) return List.of("<" + ORIGIN + "/items?page=" + (n + 1) + ">; rel=\"next\"");
                                return List.of();
                            }
                            @Override public InputStream body() { return new ByteArrayInputStream(body); }
                            @Override public void close() { }
                        };
                    }
                    @Override public void cancel() { }
                    @Override public void close() { }
                }, 5, full::get);

        List<Long> seen2 = new ArrayList<>();
        PreviewLimitReached sampleStopped = assertThrows(PreviewLimitReached.class,
                () -> sampleCapped.read(row -> { seen2.add((Long) row.get(0)); full.set(true); }));
        sampleCapped.close();
        assertEquals(PreviewLimitReached.Reason.SAMPLE_ROW_LIMIT, sampleStopped.reason());
        assertEquals(1, calls2.get(), "Sample full after page 1 must stop before page 2 request");
        assertEquals(List.of(1L), seen2);
    }
}
