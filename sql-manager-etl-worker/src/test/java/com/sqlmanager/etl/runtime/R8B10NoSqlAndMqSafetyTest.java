package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink;
import com.sqlmanager.etl.connector.nosql.NonRelationalEtlSource;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B10 verification:
 * 1) NoSQL sources (ES/MongoDB/Redis) and MONGODB_SINK round-trip with mock servers.
 * 2) MQ sinks strictly fail bare TCP addresses (ETL_MQ_HTTP_BRIDGE_REQUIRED) and reject negative HTTP bridge ACKs.
 */
public class R8B10NoSqlAndMqSafetyTest {

    @Test
    public void mqSinksRejectBareTcpAndValidateHttpBridgeAck() throws Exception {
        List<OutboundTransport.Message> batch = List.of(new OutboundTransport.Message("k1", "{\"id\":1}"));

        // 1) Bare TCP Kafka/RabbitMQ/RocketMQ MUST fail with ETL_MQ_HTTP_BRIDGE_REQUIRED (no fake TCP success)
        ObjectNode kafkaTcp = WorkerJson.JSON.createObjectNode();
        kafkaTcp.put("bootstrapServers", "127.0.0.1:9092");
        kafkaTcp.put("topic", "orders");
        IOException kEx = assertThrows(IOException.class,
                () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("KAFKA_SINK", kafkaTcp, batch));
        assertTrue(kEx.getMessage().contains("ETL_MQ_HTTP_BRIDGE_REQUIRED"));

        ObjectNode rabbitTcp = WorkerJson.JSON.createObjectNode();
        rabbitTcp.put("host", "127.0.0.1");
        rabbitTcp.put("port", 5672);
        rabbitTcp.put("exchange", "ex");
        rabbitTcp.put("routingKey", "rk");
        IOException rEx = assertThrows(IOException.class,
                () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("RABBITMQ_SINK", rabbitTcp, batch));
        assertTrue(rEx.getMessage().contains("ETL_MQ_HTTP_BRIDGE_REQUIRED"));

        ObjectNode rocketTcp = WorkerJson.JSON.createObjectNode();
        rocketTcp.put("namesrvAddr", "127.0.0.1:9876");
        rocketTcp.put("topic", "events");
        IOException rmEx = assertThrows(IOException.class,
                () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("ROCKETMQ_SINK", rocketTcp, batch));
        assertTrue(rmEx.getMessage().contains("ETL_MQ_HTTP_BRIDGE_REQUIRED"));

        // 2) HTTP bridge with negative body ACK (routed=false / error_code=50002 / success=false) MUST fail!
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/topics/orders", ex -> replyJson(ex, 200, "{\"offsets\":[{\"error_code\":50002}]}"));
        server.createContext("/api/exchanges", ex -> replyJson(ex, 200, "{\"routed\":false}"));
        server.createContext("/topics/events/messages", ex -> replyJson(ex, 200, "{\"success\":false}"));
        server.createContext("/topics/ok-orders", ex -> replyJson(ex, 200, "{\"offsets\":[{\"partition\":0,\"offset\":10}]}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            ObjectNode kBad = WorkerJson.JSON.createObjectNode().put("bootstrapServers", base).put("topic", "orders");
            assertTrue(assertThrows(IOException.class,
                    () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("KAFKA_SINK", kBad, batch))
                    .getMessage().contains("ETL_MQ_ACK_REJECTED"));

            ObjectNode rBad = WorkerJson.JSON.createObjectNode().put("host", base).put("exchange", "ex").put("routingKey", "rk");
            assertTrue(assertThrows(IOException.class,
                    () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("RABBITMQ_SINK", rBad, batch))
                    .getMessage().contains("ETL_MQ_ACK_REJECTED"));

            ObjectNode rmBad = WorkerJson.JSON.createObjectNode().put("namesrvAddr", base).put("topic", "events");
            assertTrue(assertThrows(IOException.class,
                    () -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("ROCKETMQ_SINK", rmBad, batch))
                    .getMessage().contains("ETL_MQ_ACK_REJECTED"));

            // Positive control: Kafka REST Proxy valid ACK succeeds
            ObjectNode kGood = WorkerJson.JSON.createObjectNode().put("bootstrapServers", base).put("topic", "ok-orders");
            assertDoesNotThrow(() -> OutboundSinkExecutor.DEFAULT_TRANSPORT.sendBatch("KAFKA_SINK", kGood, batch));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void mqSinksRequireCompleteHttpBridgeAcknowledgments() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/topics/orders", ex -> replyJson(ex, 200, "{\"offsets\":[{\"partition\":0,\"offset\":10}]}"));
        server.createContext("/api/exchanges", ex -> replyJson(ex, 200, "{}"));
        server.createContext("/topics/events/messages", ex -> replyJson(ex, 200, ""));
        server.createContext("/ok/api/exchanges", ex -> {
            String path = ex.getRequestURI().getRawPath();
            boolean expected = "/ok/api/exchanges/%2Forders%20eu/emails%2Fsent/publish".equals(path)
                    || "/ok/api/exchanges/%2F/amq.default/publish".equals(path);
            replyJson(ex, expected ? 200 : 404, "{\"routed\":true}");
        });
        server.createContext("/ok/topics/events/messages", ex -> replyJson(ex, 200, "{\"success\":true}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            OutboundTransport transport = OutboundSinkExecutor.DEFAULT_TRANSPORT;
            OutboundTransport.Message row = new OutboundTransport.Message("k1", "{\"id\":1}");
            ObjectNode kafka = WorkerJson.JSON.createObjectNode().put("bootstrapServers", base).put("topic", "orders");
            ObjectNode rabbit = WorkerJson.JSON.createObjectNode().put("host", base).put("exchange", "ex");
            ObjectNode rocket = WorkerJson.JSON.createObjectNode().put("namesrvAddr", base).put("topic", "events");
            assertAll(
                () -> assertThrows(IOException.class, () -> transport.sendBatch("KAFKA_SINK", kafka, List.of(row, row))),
                () -> assertThrows(IOException.class, () -> transport.sendBatch("RABBITMQ_SINK", rabbit, List.of(row))),
                () -> assertThrows(IOException.class, () -> transport.sendBatch("ROCKETMQ_SINK", rocket, List.of(row)))
            );
            rabbit.put("host", base + "/ok").put("virtualHost", "/orders eu").put("exchange", "emails/sent");
            transport.sendBatch("RABBITMQ_SINK", rabbit, List.of(row));
            rabbit.put("virtualHost", "/").put("exchange", "").put("routingKey", "queue");
            transport.sendBatch("RABBITMQ_SINK", rabbit, List.of(row));
            transport.sendBatch("ROCKETMQ_SINK", rocket.put("namesrvAddr", base + "/ok"), List.of(row));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void nonRelationalSourcesAndMongoDbSinkWorkEndToEnd() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<Map<String, Object>> mongoStored = new ArrayList<>();
        http.createContext("/orders/_search", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (req.contains("\"from\":0")) {
                replyJson(ex, 200, "{\"hits\":{\"hits\":[{\"_id\":\"1\",\"_source\":{\"sku\":\"A\"}},{\"_id\":\"2\",\"_source\":{\"sku\":\"B\"}}]}}");
            } else {
                replyJson(ex, 200, "{\"hits\":{\"hits\":[{\"_id\":\"3\",\"_source\":{\"sku\":\"C\"}}]}}");
            }
        });
        http.createContext("/mongo/action/insertMany", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var root = WorkerJson.JSON.readTree(req);
            List<String> ids = new ArrayList<>();
            int idx = 1;
            for (var doc : root.path("documents")) {
                mongoStored.add(WorkerJson.JSON.convertValue(doc, Map.class));
                ids.add("m-" + (idx++));
            }
            replyJson(ex, 200, "{\"insertedIds\":" + WorkerJson.JSON.writeValueAsString(ids) + "}");
        });
        http.createContext("/mongo/action/find", ex -> {
            replyJson(ex, 200, "{\"documents\":" + WorkerJson.JSON.writeValueAsString(mongoStored) + "}");
        });
        http.start();

        // Embedded RESP mock server for Redis SCAN + GET
        ExecutorService redisPool = Executors.newSingleThreadExecutor();
        try (ServerSocket redisServer = new ServerSocket(0)) {
            int redisPort = redisServer.getLocalPort();
            redisPool.submit(() -> {
                try (Socket s = redisServer.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = s.getOutputStream()) {
                    // Read SCAN command (7 lines: *6, $4, SCAN, $1, 0, $5, MATCH, $5, user:, $5, COUNT, $2, 10)
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("*")) {
                            int argc = Integer.parseInt(line.substring(1));
                            List<String> args = new ArrayList<>();
                            for (int i = 0; i < argc; i++) {
                                in.readLine(); // $len
                                args.add(in.readLine());
                            }
                            if ("SCAN".equalsIgnoreCase(args.get(0))) {
                                String resp = "*2\r\n$1\r\n0\r\n*1\r\n$6\r\nuser:1\r\n";
                                out.write(resp.getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            } else if ("GET".equalsIgnoreCase(args.get(0))) {
                                String resp = "$5\r\nalice\r\n";
                                out.write(resp.getBytes(StandardCharsets.UTF_8));
                                out.flush();
                                break;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            });

            String base = "http://127.0.0.1:" + http.getAddress().getPort();

            // 1) Elasticsearch paginated source (2 pages -> 3 rows)
            List<Map<String, Object>> esRows = new ArrayList<>();
            long esCount = NonRelationalEtlSource.readElasticsearch(base, "orders", null, 2, 10, "", 5000, esRows::add);
            assertEquals(3L, esCount);
            assertEquals("C", esRows.get(2).get("sku"));

            // 2) MongoDB sink + MongoDB source round-trip
            int inserted = NonRelationalEtlSink.writeMongoDbBatch(base + "/mongo", "analytics", "orders", esRows, "", 5000);
            assertEquals(3, inserted);
            List<Map<String, Object>> mongoRead = new ArrayList<>();
            long mongoCount = NonRelationalEtlSource.readMongoDb(base + "/mongo", "analytics", "orders", Map.of(), 10, 10, "", 5000, mongoRead::add);
            assertEquals(3L, mongoCount);
            assertEquals("A", mongoRead.get(0).get("sku"));

            // 3) Redis SCAN + GET source
            List<Map<String, Object>> redisRows = new ArrayList<>();
            long redisCount = NonRelationalEtlSource.readRedis("127.0.0.1", redisPort, "user:*", 10, 10, 5000, null, redisRows::add);
            assertEquals(1L, redisCount);
            assertEquals("user:1", redisRows.get(0).get("key"));
            assertEquals("alice", redisRows.get(0).get("value"));
        } finally {
            http.stop(0);
            redisPool.shutdownNow();
        }
    }

    private static void replyJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
