package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouteAndOutboundSinkTest {

    private static final ExecutionHooks NOOP_HOOKS = new ExecutionHooks() {
        @Override public void checkMayWrite() { }
        @Override public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
        @Override public void afterCommit() { }
        @Override public void afterRollback() { }
        @Override public void outcomeUnknown() { }
    };

    private static TypedRecord rec(RecordSchema schema, Object... values) {
        return new TypedRecord(schema, List.of(values));
    }

    private static ArrayNode sampleFieldsJson() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "tier").put("type", "STRING").put("nullable", false).put("maxLength", 32);
        fields.addObject().put("name", "amount").put("type", "INT64").put("nullable", false);
        return fields;
    }

    private static ObjectNode routeConfig(String matchMode) {
        ObjectNode cfg = WorkerJson.JSON.createObjectNode();
        cfg.put("matchMode", matchMode);
        cfg.put("defaultPort", "default");
        ArrayNode cases = cfg.putArray("cases");
        ObjectNode c0 = cases.addObject().put("port", "case_0").put("label", "VIP");
        c0.putObject("predicate").put("op", "EQ").put("field", "tier").put("value", "VIP");
        ObjectNode c1 = cases.addObject().put("port", "case_1").put("label", "HIGH");
        c1.putObject("predicate").put("op", "GT").put("field", "amount").put("value", 100);
        return cfg;
    }

    @Test
    void routeOperatorFirstMatchAndAllMatch() throws Exception {
        List<RecordSnapshotSupport.FieldSpec> specs = RecordSnapshotSupport.fields(sampleFieldsJson());
        RecordSchema schema = RecordSnapshotSupport.schema(specs);

        RouteOperator first = RouteOperator.compile(routeConfig("FIRST_MATCH"), specs, 65536);
        RouteOperator all = RouteOperator.compile(routeConfig("ALL_MATCH"), specs, 65536);

        TypedRecord vipHigh = rec(schema, "VIP", 500L);
        TypedRecord normalHigh = rec(schema, "STD", 250L);
        TypedRecord normalLow = rec(schema, "STD", 10L);

        assertEquals(List.of("case_0"), first.evaluate(vipHigh));
        assertEquals(List.of("case_1"), first.evaluate(normalHigh));
        assertEquals(List.of("default"), first.evaluate(normalLow));

        assertEquals(List.of("case_0", "case_1"), all.evaluate(vipHigh));
        assertEquals(List.of("case_1"), all.evaluate(normalHigh));
        assertEquals(List.of("default"), all.evaluate(normalLow));
    }

    @Test
    void httpSinkDeliversBatchesWithHeadersAndRetry() throws Exception {
        List<String> receivedBodies = new ArrayList<>();
        List<String> receivedHeaders = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ingest", exchange -> {
            int attempt = attempts.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedHeaders.add(exchange.getRequestHeaders().getFirst("X-Custom-Token"));
            if (attempt == 1) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            receivedBodies.add(body);
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            List<RecordSnapshotSupport.FieldSpec> specs = RecordSnapshotSupport.fields(sampleFieldsJson());
            RecordSchema schema = RecordSnapshotSupport.schema(specs);

            ObjectNode cfg = WorkerJson.JSON.createObjectNode();
            cfg.put("url", "http://127.0.0.1:" + port + "/ingest");
            cfg.put("method", "POST");
            cfg.put("batchSize", 2);
            cfg.put("timeoutSeconds", 10);
            cfg.put("retryCount", 2);
            cfg.putObject("headers").put("X-Custom-Token", "demo-hdr");

            RecordSource src = new RecordSource() {
                @Override public void read(RowConsumer consumer) throws Exception {
                    consumer.accept(rec(schema, "VIP", 200L));
                    consumer.accept(rec(schema, "STD", 50L));
                }
                @Override public void close() { }
            };

            JdbcBudgets budgets = new JdbcBudgets(2, 1000L, 10, 65536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
            ExecutionResult result = new OutboundSinkExecutor().execute(
                    "sink_http", "HTTP_SINK", cfg, schema, src, budgets, NOOP_HOOKS, System.nanoTime(), null);

            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
            assertEquals(2L, result.readRows());
            assertEquals(2L, result.batchedRows());
            assertEquals(2, attempts.get()); // 1st 500 + 2nd 200
            assertEquals(1, receivedBodies.size());
            assertEquals("demo-hdr", receivedHeaders.get(1));
            JsonNode parsed = WorkerJson.JSON.readTree(receivedBodies.get(0));
            assertTrue(parsed.isArray());
            assertEquals(2, parsed.size());
            assertEquals("VIP", parsed.get(0).get("tier").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpSinkHonorsExplicitWireFormatIndependentOfBatchSize() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> bodies = new ArrayList<>();
        List<String> types = new ArrayList<>();
        server.createContext("/events", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            types.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            ObjectNode cfg = WorkerJson.JSON.createObjectNode()
                    .put("url", "http://127.0.0.1:" + server.getAddress().getPort() + "/events");
            var batch = List.of(new OutboundTransport.Message(null, "{\"id\":1}"),
                    new OutboundTransport.Message(null, "{\"id\":2}"));
            var transport = OutboundSinkExecutor.DEFAULT_TRANSPORT;
            transport.sendBatch("HTTP_SINK", cfg.put("batchMode", "JSON_ARRAY").put("batchSize", 1), batch.subList(0, 1));
            transport.sendBatch("HTTP_SINK", cfg.put("batchMode", "NDJSON").put("batchSize", 50), batch);
            transport.sendBatch("HTTP_SINK", cfg.put("batchMode", "SINGLE_RECORD"), batch);
            assertEquals(List.of("[{\"id\":1}]", "{\"id\":1}\n{\"id\":2}\n", "{\"id\":1}", "{\"id\":2}"), bodies);
            assertTrue(types.get(1).startsWith("application/x-ndjson"));
            cfg.remove("batchMode");
            transport.sendBatch("HTTP_SINK", cfg.put("batchSize", 1), batch.subList(0, 1));
            assertEquals("{\"id\":1}", bodies.get(4));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void clientErrorsAreTerminalWhileTransientErrorsRetryWithinBudget() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/ingest", exchange -> {
            int status = switch (calls.incrementAndGet()) {
                case 1 -> 400;
                case 2, 5 -> 503;
                case 3 -> 429;
                default -> 204;
            };
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        try {
            ObjectNode cfg = WorkerJson.JSON.createObjectNode().put("retryCount", 2)
                    .put("url", "http://127.0.0.1:" + server.getAddress().getPort() + "/ingest");
            var batch = List.of(new OutboundTransport.Message(null, "{}"));
            var transport = OutboundSinkExecutor.DEFAULT_TRANSPORT;
            IOException error = assertThrows(IOException.class, () -> transport.sendBatch("HTTP_SINK", cfg, batch));
            assertEquals("HTTP_SINK_STATUS_400", error.getMessage());
            assertEquals(1, calls.get());
            transport.sendBatch("HTTP_SINK", cfg, batch);
            assertEquals(4, calls.get());
            cfg.put("retryCount", 0);
            IOException exhausted = assertThrows(IOException.class, () -> transport.sendBatch("HTTP_SINK", cfg, batch));
            assertEquals("HTTP_SINK_STATUS_503", exhausted.getMessage());
            assertEquals(5, calls.get());
        } finally {
            server.stop(0);
        }
    }

    private static ObjectNode routeSnapshot() {
        String assetId = "00000000-0000-8000-8000-000000000001";
        String sha = "a".repeat(64);
        String storageId = "b".repeat(64);
        String k1 = "1".repeat(64);
        String k2 = "2".repeat(64);
        String k3 = "3".repeat(64);

        ObjectNode snapshot = WorkerJson.JSON.createObjectNode();
        snapshot.put("protocolVersion", 2);
        snapshot.put("capabilityVersion", FileDagProgram.ROUTE_OUTBOUND_CAPABILITY);

        ObjectNode def = snapshot.putObject("definition");
        def.put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        ObjectNode srcNode = nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE");
        ObjectNode srcCfg = srcNode.putObject("config");
        ArrayNode fields = sampleFieldsJson();
        ((ObjectNode) fields.get(0)).put("maxLength", 1024);
        srcCfg.put("assetId", assetId).put("format", "CSV").set("fields", fields.deepCopy());

        ObjectNode routeNode = nodes.addObject().put("id", "router").put("kind", "ROUTE");
        routeNode.set("config", routeConfig("FIRST_MATCH"));

        ObjectNode kafkaNode = nodes.addObject().put("id", "sink_kafka").put("kind", "KAFKA_SINK");
        kafkaNode.putObject("config").put("bootstrapServers", "127.0.0.1:9092").put("topic", "vip")
                .put("keyField", "tier").put("batchSize", 10).put("timeoutSeconds", 10);

        ObjectNode rabbitNode = nodes.addObject().put("id", "sink_rabbit").put("kind", "RABBITMQ_SINK");
        rabbitNode.putObject("config").put("host", "127.0.0.1").put("port", 5672)
                .put("exchange", "ex").put("routingKey", "high").put("timeoutSeconds", 10);

        ObjectNode rocketNode = nodes.addObject().put("id", "sink_rocket").put("kind", "ROCKETMQ_SINK");
        rocketNode.putObject("config").put("namesrvAddr", "127.0.0.1:9876")
                .put("producerGroup", "pg").put("topic", "default_topic").put("timeoutSeconds", 10);

        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "src").put("sourcePort", "out").put("target", "router").put("targetPort", "in");
        edges.addObject().put("id", "e1").put("source", "router").put("sourcePort", "case_0").put("target", "sink_kafka").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "router").put("sourcePort", "case_1").put("target", "sink_rabbit").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "router").put("sourcePort", "default").put("target", "sink_rocket").put("targetPort", "in");

        ObjectNode plan = snapshot.putObject("plan");
        ArrayNode sources = plan.putArray("sources");
        sources.addObject().put("nodeId", "src").put("assetId", assetId).put("sizeBytes", 128)
                .put("sha256", sha).put("storageIdentity", storageId).put("format", "CSV")
                .set("fields", fields.deepCopy());

        ArrayNode steps = plan.putArray("steps");
        ObjectNode routeStep = steps.addObject().put("nodeId", "router").put("kind", "ROUTE");
        routeStep.set("config", routeConfig("FIRST_MATCH"));
        routeStep.set("inputFields", fields.deepCopy());
        routeStep.set("outputFields", fields.deepCopy());

        ArrayNode mappings = WorkerJson.JSON.createArrayNode();
        mappings.addObject().put("source", "tier").put("target", "tier");
        mappings.addObject().put("source", "amount").put("target", "amount");

        ArrayNode sinks = plan.putArray("sinks");
        ObjectNode s1 = sinks.addObject().put("nodeId", "sink_kafka").put("kind", "KAFKA_SINK").put("targetKey", k1);
        s1.set("config", kafkaNode.get("config").deepCopy());
        s1.set("outputFields", fields.deepCopy());
        s1.set("mappings", mappings.deepCopy());

        ObjectNode s2 = sinks.addObject().put("nodeId", "sink_rabbit").put("kind", "RABBITMQ_SINK").put("targetKey", k2);
        s2.set("config", rabbitNode.get("config").deepCopy());
        s2.set("outputFields", fields.deepCopy());
        s2.set("mappings", mappings.deepCopy());

        ObjectNode s3 = sinks.addObject().put("nodeId", "sink_rocket").put("kind", "ROCKETMQ_SINK").put("targetKey", k3);
        s3.set("config", rocketNode.get("config").deepCopy());
        s3.set("outputFields", fields.deepCopy());
        s3.set("mappings", mappings.deepCopy());

        snapshot.putArray("connections");
        snapshot.putArray("targetKeys").add(k1).add(k2).add(k3);
        return snapshot;
    }

    private static void setBudget(ObjectNode snapshot, int index, String field, int value) {
        ((ObjectNode) snapshot.at("/definition/nodes/" + (2 + index) + "/config")).put(field, value);
        ((ObjectNode) snapshot.at("/plan/sinks/" + index + "/config")).put(field, value);
    }

    @Test
    void outboundBudgetsUsePublicationDefaultsAndRejectContradictorySnapshots() throws Exception {
        ObjectNode snapshot = routeSnapshot();
        ObjectNode http = (ObjectNode) snapshot.at("/definition/nodes/2");
        http.put("kind", "HTTP_SINK").putObject("config").put("url", "https://example.invalid/sink");
        ObjectNode frozen = (ObjectNode) snapshot.at("/plan/sinks/0");
        frozen.put("kind", "HTTP_SINK").set("config", http.get("config").deepCopy());
        ((ObjectNode) snapshot.at("/definition/nodes/4/config")).remove("timeoutSeconds");
        ((ObjectNode) snapshot.at("/plan/sinks/2/config")).remove("timeoutSeconds");
        FileDagSnapshotPlan plan = FileDagSnapshotPlan.parse(snapshot);
        assertEquals(new JdbcBudgets(50, 10_000, 30, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200),
                plan.sink("sink_kafka").budgets());
        var rocket = plan.sink("sink_rocket");
        assertEquals(new JdbcBudgets(100, 10_000, 60, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200), rocket.budgets());
        List<Integer> timeouts = new ArrayList<>();
        var executor = new OutboundSinkExecutor((kind, cfg, batch) -> timeouts.add(cfg.path("timeoutSeconds").asInt()));
        assertEquals(ExecutionResult.Status.SUCCEEDED, deliver(executor, rocket, "STD").status());
        assertEquals(List.of(60), timeouts);
        assertTrue(rocket.outboundConfig.path("timeoutSeconds").isMissingNode());

        ((ObjectNode) frozen.get("config")).put("maxRows", 10_000);
        FileDagSnapshotPlan.parse(snapshot);
        ((ObjectNode) frozen.get("config")).put("maxRows", 10_001);
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
    }

    @Test
    void outboundBudgetBoundsAreCheckedBeforeExecution() throws Exception {
        ObjectNode snapshot = routeSnapshot();
        Map<String, Integer> limits = Map.of("batchSize", 500, "timeoutSeconds", 300,
                "maxRows", 100_000, "maxValueBytes", 1_048_576);
        limits.forEach((field, limit) -> setBudget(snapshot, 0, field, limit));
        assertEquals(new JdbcBudgets(500, 100_000, 300, 1_048_576, JdbcBudgets.DEFAULT_BATCH_BYTES, 200),
                FileDagSnapshotPlan.parse(snapshot).sink("sink_kafka").budgets());
        limits.forEach((field, limit) -> {
            setBudget(snapshot, 0, field, limit + 1);
            assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot), field);
            setBudget(snapshot, 0, field, limit);
        });
    }

    @Test
    void sharedRouteLiteralUsesLargestOutboundBudget() throws Exception {
        ObjectNode snapshot = routeSnapshot();
        for (int i = 0; i < 3; i++) setBudget(snapshot, i, "maxValueBytes", 1024);
        for (String path : List.of("/definition/nodes/1", "/plan/steps/0")) {
            ((ObjectNode) snapshot.at(path + "/config/cases/0/predicate")).put("value", "界".repeat(342));
        }
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
        setBudget(snapshot, 2, "maxValueBytes", 1026);
        assertEquals(1024, FileDagSnapshotPlan.parse(snapshot).sink("sink_kafka").budgets().maxValueBytes());
    }

    @Test
    void outboundRowAndUtf8ValueLimitsApplyBeforeTheFirstDelivery() throws Exception {
        ObjectNode snapshot = routeSnapshot();
        setBudget(snapshot, 2, "batchSize", 1);
        setBudget(snapshot, 2, "maxRows", 1);
        setBudget(snapshot, 2, "maxValueBytes", 1024);
        var sink = FileDagSnapshotPlan.parse(snapshot).sink("sink_rocket");
        AtomicInteger sends = new AtomicInteger();
        var executor = new OutboundSinkExecutor((kind, cfg, batch) -> sends.incrementAndGet());
        String exact = "界".repeat(341) + "x";
        assertEquals(FailureCode.ROW_LIMIT_EXCEEDED, deliver(executor, sink, "STD", "STD").code());
        assertEquals(ExecutionResult.Status.FAILED, deliver(executor, sink, exact + "x").status());
        assertEquals(0, sends.get());
        assertEquals(ExecutionResult.Status.SUCCEEDED, deliver(executor, sink, exact).status());
        assertEquals(1, sends.get());
    }

    private static ExecutionResult deliver(OutboundSinkExecutor executor, FileDagSnapshotPlan.Sink sink, String... tiers) {
        RecordSource source = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                for (String tier : tiers) consumer.accept(rec(sink.outboundSchema, tier, 10L));
            }
            @Override public void close() { }
        };
        long started = System.nanoTime();
        var records = new FileDagRecordSource(sink.program, Map.of("src", source), sink.budgets(), NOOP_HOOKS, started, null);
        return executor.execute(sink.nodeId, sink.kind, sink.outboundConfig, sink.outboundSchema,
                records, sink.budgets(), NOOP_HOOKS, started, null);
    }

    @Test
    void multiSinkRouteOutboundEndToEnd() throws Exception {
        FileDagSnapshotPlan parsed = FileDagSnapshotPlan.parse(routeSnapshot());
        assertTrue(parsed.multiSink());
        assertEquals(3, parsed.sinks.size());

        RecordSchema schema = parsed.sink("sink_kafka").outboundSchema;
        Map<String, List<OutboundTransport.Message>> delivered = new ConcurrentHashMap<>();
        OutboundTransport mockTransport = (sinkKind, cfg, batch) ->
                delivered.computeIfAbsent(sinkKind, k -> new ArrayList<>()).addAll(batch);

        MultiSinkExecutor executor = new MultiSinkExecutor(new OutboundSinkExecutor(mockTransport));
        MultiSinkExecutor.Outcome outcome = executor.execute(
                parsed,
                sink -> new FileDagRecordSource(
                        sink.program,
                        Map.of("src", new RecordSource() {
                            @Override public void read(RowConsumer consumer) throws Exception {
                                consumer.accept(rec(schema, "VIP", 500L));
                                consumer.accept(rec(schema, "STD", 250L));
                                consumer.accept(rec(schema, "STD", 10L));
                            }
                            @Override public void close() { }
                        }),
                        sink.outboundBudgets,
                        NOOP_HOOKS,
                        System.nanoTime(),
                        null),
                cid -> { throw new AssertionError("No JDBC connection expected for pure outbound v7"); },
                NOOP_HOOKS,
                new MultiSinkExecutor.SinkSelection() {
                    @Override public void selectSink(String sinkNodeId) { }
                    @Override public void clearSink() { }
                },
                System.nanoTime(),
                null);

        assertEquals(ExecutionResult.Status.SUCCEEDED, outcome.primary.status());
        assertEquals(3, outcome.sinks.size());
        assertEquals(1, delivered.get("KAFKA_SINK").size());
        assertEquals("VIP", delivered.get("KAFKA_SINK").get(0).key());
        assertEquals(1, delivered.get("RABBITMQ_SINK").size());
        assertTrue(delivered.get("RABBITMQ_SINK").get(0).payload().contains("250"));
        assertEquals(1, delivered.get("ROCKETMQ_SINK").size());
        assertTrue(delivered.get("ROCKETMQ_SINK").get(0).payload().contains("10"));
    }
}
