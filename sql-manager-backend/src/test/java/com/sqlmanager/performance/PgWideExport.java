package com.sqlmanager.performance;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.workbench.SqlWorkbenchService;

import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.fasterxml.jackson.core.JsonToken.*;
import static com.sqlmanager.performance.PgPerformanceIT.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Timed boundary: service export invocation through complete in-memory response. No HTTP
 * first-byte claim. Lookup and connection acquisition are stubbed; SQL, guard, serialization,
 * timeout, statement and physical connection closure are real. Verification is outside timing.
 */
final class PgWideExport {
    enum Case { WIDE, UNDER, EXACT, OTHER_SCHEMA, CANCEL }
    private static final int LIMIT = 4096;
    private static final int WIDTH = 2048;
    private static final String PAYLOAD;
    static {
        char[] chars = new char[WIDTH];
        Arrays.fill(chars, 'x');
        PAYLOAD = new String(chars);
    }

    static void createData(Statement s, String schema) throws Exception {
        s.execute("CREATE SCHEMA " + schema + "_other");
        for (String current : Arrays.asList(schema, schema + "_other")) {
            String marker = schema.equals(current) ? "ALPHA" : "OMEGA";
            s.execute("CREATE TABLE " + current + ".wide (id integer PRIMARY KEY, marker text, payload text)");
            assertEquals(LIMIT + 1, s.executeUpdate("INSERT INTO " + current + ".wide SELECT i, '" + marker
                    + "', repeat('x'," + WIDTH + ") FROM generate_series(1," + (LIMIT + 1) + ") AS g(i)"));
        }
    }

    static void measure(Connection owner, Connection db, String schema, String format, Case mode,
                        boolean baseline, Map<String, Object> row) throws Exception {
        int pid;
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery("SELECT pg_backend_pid()")) {
            assertTrue(rs.next());
            pid = rs.getInt(1);
        }
        DataSource datasource = new DataSource();
        datasource.setId(1L);
        datasource.setDbType("POSTGRESQL");
        datasource.setDbName("df28_it");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(1L)).thenReturn(datasource);
        JdbcConnectionFactory factory = mock(JdbcConnectionFactory.class);
        PgStatementProbe probe = new PgStatementProbe(0);
        when(factory.getConnection(datasource)).thenReturn(probe.wrap(db));
        SqlWorkbenchService service = new SqlWorkbenchService(sources, factory, null, null);
        SqlWorkbenchService.ExportRequest req = new SqlWorkbenchService.ExportRequest();
        req.setDatasourceId(1L);
        req.setSchemaName(schema);
        req.setMaxRows(LIMIT);
        req.setFormat(format);
        int sourceRows = mode == Case.UNDER ? LIMIT - 1 : mode == Case.EXACT ? LIMIT : LIMIT + 1;
        int expectedRows = Math.min(LIMIT, sourceRows);
        req.setSql("SELECT id, marker, payload FROM wide WHERE id <= " + sourceRows + " ORDER BY id");
        req.setTimeoutSeconds(mode == Case.CANCEL ? 1 : 15);
        row.put("payloadBytesPerRow", WIDTH);
        row.put("sourceRows", sourceRows);
        row.put("requestedLimit", LIMIT);
        row.put("timeoutSeconds", req.getTimeoutSeconds());
        if (mode == Case.CANCEL) {
            // Only lock our own new fixture. No asynchronous race with Statement.cancel().
            owner.setAutoCommit(false);
            try (Statement lock = owner.createStatement()) {
                lock.setQueryTimeout(5);
                lock.execute("LOCK TABLE " + schema + ".wide IN ACCESS EXCLUSIVE MODE");
            }
        }
        Map<String, Object> result = null;
        Exception failure = null;
        try (Usage usage = new Usage(row)) {
            long start = System.nanoTime();
            try {
                result = service.export(1L, null, req);
            } catch (Exception ex) {
                failure = ex;
            } finally {
                row.put("elapsedNs", System.nanoTime() - start);
                row.put("returnedContent", result != null);
            }
        } finally {
            if (mode == Case.CANCEL) {
                owner.rollback();
                owner.setAutoCommit(true);
            }
            row.put("sqlState", probe.sqlState);
            row.put("executed", probe.queries);
            row.put("closedStatements", probe.closedStatements);
            row.put("connectionClosed", db.isClosed());
        }
        assertTrue(db.isClosed(), "export must release the physical connection before returning");
        assertEquals(1, probe.queries);
        assertEquals(1, probe.closedStatements);
        if (mode == Case.CANCEL) {
            assertNotNull(failure, "timeout must fail rather than return a file");
            assertNull(result);
            assertEquals("57014", probe.sqlState, "PG query_canceled expected on original JDBC exception");
            int sessions = remainingSessions(owner, pid);
            row.put("remainingSessions", sessions);
            assertEquals(0, sessions, "cancelled PG session still exists");
            return;
        }
        if (failure != null) throw failure;
        assertNotNull(result);
        assertEquals(format, result.get("format"));
        row.put("truncated", result.get("truncated"));
        row.put("rowCount", result.get("rowCount"));
        row.put("effectiveLimit", result.get("maxRows"));
        assertEquals(expectedRows, ((Number) result.get("rowCount")).intValue());
        String content = (String) result.get("content");
        byte[] encoded = content.getBytes(UTF_8);
        row.put("fileBytes", encoded.length);
        row.put("fileSha256", PgPerformanceIT.hex(MessageDigest.getInstance("SHA-256").digest(encoded)));
        assertTrue(encoded.length > WIDTH * expectedRows);
        String expectedMarker = baseline && mode == Case.OTHER_SCHEMA ? "OMEGA" : "ALPHA";
        int rows = verifyFile(format, content, expectedMarker);
        row.put("verifiedMarker", expectedMarker);
        row.put("verifiedRows", rows);
        assertEquals(expectedRows, rows);
        if (baseline) {
            assertFalse(result.containsKey("truncated"), "baseline must reproduce missing truncation signal");
        } else {
            assertEquals(sourceRows > LIMIT, result.get("truncated"));
            assertEquals(LIMIT, ((Number) result.get("maxRows")).intValue());
        }
    }

    private static int remainingSessions(Connection owner, int pid) throws Exception {
        // Closing a socket is synchronous locally, but PG may still be processing the FIN.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        try (PreparedStatement stmt = owner.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE pid=?")) {
            stmt.setInt(1, pid);
            int sessions;
            do {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    sessions = rs.getInt(1);
                }
                if (sessions == 0) return 0;
                TimeUnit.MILLISECONDS.sleep(20);
            } while (System.nanoTime() < deadline);
            return sessions;
        }
    }

    static int verifyFile(String format, String content, String marker) throws Exception {
        int count = 0;
        if ("CSV".equals(format)) {
            // This fixture deliberately uses simple ASCII fields, without CSV metacharacters.
            try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
                assertEquals("id,marker,payload", reader.readLine());
                String line;
                while ((line = reader.readLine()) != null) {
                    assertEquals(++count + "," + marker + "," + PAYLOAD, line);
                }
            }
        } else {
            try (JsonParser parser = JSON.getFactory().createParser(content)) {
                assertEquals(START_ARRAY, parser.nextToken());
                while (parser.nextToken() != END_ARRAY) {
                    assertEquals(START_OBJECT, parser.currentToken());
                    JsonNode node = JSON.readTree(parser);
                    assertEquals(3, node.size());
                    assertEquals(String.valueOf(++count), node.path("id").textValue());
                    assertEquals(marker, node.path("marker").textValue());
                    assertEquals(PAYLOAD, node.path("payload").textValue());
                }
                assertNull(parser.nextToken());
            }
        }
        return count;
    }

    /** Poll aggregate heap, never sum independent memory pool peaks. A sampled lower bound. */
    private static final class Usage implements AutoCloseable {
        private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
        private final MemoryMXBean heap = ManagementFactory.getMemoryMXBean();
        private final AtomicLong peak = new AtomicLong();
        private final AtomicInteger samples = new AtomicInteger();
        private final Map<String, Object> row;
        private final long count = gc(false);
        private final long duration = gc(true);

        Usage(Map<String, Object> row) {
            this.row = row;
            sample();
            row.put("heapBeforeBytes", peak.get());
            sampler.scheduleWithFixedDelay(this::sample, 2, 2, TimeUnit.MILLISECONDS);
        }

        private void sample() {
            peak.accumulateAndGet(heap.getHeapMemoryUsage().getUsed(), Math::max);
            samples.incrementAndGet();
        }

        private long gc(boolean time) {
            long sum = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long value = time ? gc.getCollectionTime() : gc.getCollectionCount();
                assertTrue(value >= 0, "JVM does not expose GC counters");
                sum += value;
            }
            return sum;
        }

        @Override public void close() throws Exception {
            sampler.shutdownNow();
            assertTrue(sampler.awaitTermination(2, TimeUnit.SECONDS));
            sample();
            row.put("heapSamples", samples.get());
            row.put("heapPeakSampledBytes", peak.get());
            row.put("heapAfterBytes", heap.getHeapMemoryUsage().getUsed());
            row.put("gcCount", gc(false) - count);
            row.put("gcMs", gc(true) - duration);
            assertTrue(samples.get() > 2 && peak.get() > 0, "missing in-flight heap sample");
        }
    }
}
