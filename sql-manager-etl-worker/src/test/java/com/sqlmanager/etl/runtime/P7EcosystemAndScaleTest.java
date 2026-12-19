package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.file.ExcelXlsxCodec;
import com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P7EcosystemAndScaleTest {

    @TempDir
    Path tempDir;

    @Test
    void excelXlsxRoundTripsRowsCleanly() throws Exception {
        Path xlsx = tempDir.resolve("orders.xlsx");
        List<String> headers = List.of("id", "customer", "amount");
        List<List<Object>> rows = List.of(
                List.of(1, "Alice & Co", 120.5),
                List.of(2, "Bob <VIP>", 999)
        );
        ExcelXlsxCodec.writeRows(xlsx, headers, rows);
        assertTrue(Files.size(xlsx) > 100);

        List<Map<String, String>> readBack = ExcelXlsxCodec.readRowsAsMaps(xlsx);
        assertEquals(2, readBack.size());
        assertEquals("Alice & Co", readBack.get(0).get("customer"));
        assertEquals("120.5", readBack.get(0).get("amount"));
        assertEquals("Bob <VIP>", readBack.get(1).get("customer"));
    }

    @Test
    void externalSpillEngineSortsAndDedupsAcrossSpilledChunksAndCleansUp() throws Exception {
        Path spillDir = tempDir.resolve("spill");
        List<Map<String, Object>> sorted = new ArrayList<>();
        int spillCount;
        try (ExternalSpillEngine engine = new ExternalSpillEngine(
                spillDir,
                1024L, // tiny threshold to force multiple spills
                ExternalSpillEngine.fieldComparator("score", true))) {
            for (int i = 60; i >= 1; i--) {
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", "row-" + i);
                rec.put("score", i % 20); // intentional duplicates
                rec.put("payload", "padding-data-to-trigger-external-disk-spill-chunk-" + i);
                engine.add(rec);
            }
            spillCount = engine.getSpillCount();
            assertTrue(spillCount >= 2, "Expected >= 2 disk spills, got " + spillCount);
            assertTrue(engine.getTotalSpilledBytes() > 0);
            engine.drainDedup(sorted::add);
        }

        // Deduplicated scores 0..19 -> 20 records in ascending order
        assertEquals(20, sorted.size());
        assertEquals(0, ((Number) sorted.get(0).get("score")).intValue());
        assertEquals(19, ((Number) sorted.get(19).get("score")).intValue());

        // Verify all temporary spill files were cleaned up on close()
        try (var stream = Files.list(spillDir)) {
            assertEquals(0L, stream.count());
        }
    }

    @Test
    void rejectReplayExecutorPatchesAndReplaysNdjson() throws Exception {
        Path rejectFile = tempDir.resolve("rejects.ndjson");
        Files.writeString(rejectFile,
                "{\"reason\":\"null_status\",\"record\":{\"id\":1,\"status\":null}}\n"
                        + "{\"reason\":\"bad_amount\",\"record\":{\"id\":2,\"status\":\"PENDING\"}}\n",
                StandardCharsets.UTF_8);

        List<Map<String, Object>> accepted = new ArrayList<>();
        RejectReplayExecutor.ReplayResult res = RejectReplayExecutor.replayNdjson(
                rejectFile,
                Map.of("status", "FIXED"),
                rec -> {
                    if (Integer.valueOf(2).equals(rec.get("id"))) {
                        return false;
                    }
                    accepted.add(rec);
                    return true;
                });
        assertEquals(2, res.totalRead());
        assertEquals(1, res.replayedSucceeded());
        assertEquals(1, res.stillRejected());
        assertEquals("FIXED", accepted.get(0).get("status"));
    }

    @Test
    void nonRelationalSinksWriteElasticsearchBulkAndRedisResp() throws Exception {
        // 1. Mock Elasticsearch _bulk server
        AtomicReference<String> receivedBody = new AtomicReference<>("");
        HttpServer esServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        esServer.createContext("/_bulk", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"errors\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        esServer.start();
        try {
            int count = NonRelationalEtlSink.writeElasticsearchBulk(
                    "http://127.0.0.1:" + esServer.getAddress().getPort(),
                    "orders-idx",
                    "id",
                    List.of(Map.of("id", "o-1", "total", 50)),
                    "es-token");
            assertEquals(1, count);
            assertTrue(receivedBody.get().contains("\"_index\":\"orders-idx\""));
            assertTrue(receivedBody.get().contains("\"_id\":\"o-1\""));
        } finally {
            esServer.stop(0);
        }

        // 2. Mock Redis RESP TCP server
        AtomicInteger redisSetCalls = new AtomicInteger(0);
        try (ServerSocket ss = new ServerSocket(0)) {
            int port = ss.getLocalPort();
            Thread serverThread = new Thread(() -> {
                try (Socket client = ss.accept();
                     BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream os = client.getOutputStream()) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith("*")) {
                            int args = Integer.parseInt(line.substring(1));
                            for (int i = 0; i < args * 2; i++) {
                                br.readLine();
                            }
                            redisSetCalls.incrementAndGet();
                            os.write("+OK\r\n".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        }
                    }
                } catch (Exception ignored) {
                    // closed
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            int written = NonRelationalEtlSink.writeRedisBatch(
                    "127.0.0.1",
                    port,
                    "user:",
                    "id",
                    60,
                    Arrays.asList(Map.of("id", "u1", "name", "Alice"), Map.of("id", "u2", "name", "Bob")));
            assertEquals(2, written);
            assertEquals(2, redisSetCalls.get());
        }

        // 3. SSRF metadata / IPv6 ULA / CGNAT / Redis TCP metadata endpoints must be rejected
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () ->
                com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.getObject("http://169.254.169.254/latest/meta-data/", null));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () ->
                com.sqlmanager.etl.connector.file.RemoteObjectStorageClient.getObject("http://[fd00:ec2::254]/latest/meta-data/", null));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () ->
                NonRelationalEtlSink.writeElasticsearchBulk(
                        "http://169.254.169.254", "idx", "id", List.of(Map.of("id", "1")), null));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () ->
                NonRelationalEtlSink.writeElasticsearchBulk(
                        "http://100.64.0.1", "idx", "id", List.of(Map.of("id", "1")), null));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () ->
                NonRelationalEtlSink.writeRedisBatch(
                        "169.254.169.254", 6379, "k:", "id", 60, List.of(Map.of("id", "1"))));
    }
}
