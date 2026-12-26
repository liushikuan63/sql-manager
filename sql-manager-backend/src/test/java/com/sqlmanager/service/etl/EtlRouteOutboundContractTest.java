package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class EtlRouteOutboundContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void validatesRouteWithAllFourOutboundSinks() throws Exception {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode graph = EtlDagContract.validate(def);
        assertEquals(EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY, EtlDagPlanner.capability(graph));

        ObjectNode compiled = EtlDagPlanner.compile(def);
        assertEquals(1, compiled.path("steps").size());
        assertEquals("ROUTE", compiled.path("steps").get(0).path("kind").asText());
        assertEquals(4, compiled.path("sinks").size());
        assertEquals("HTTP_SINK", compiled.path("sinks").get(0).path("kind").asText());
        assertEquals("KAFKA_SINK", compiled.path("sinks").get(1).path("kind").asText());
        assertEquals("RABBITMQ_SINK", compiled.path("sinks").get(2).path("kind").asText());
        assertEquals("ROCKETMQ_SINK", compiled.path("sinks").get(3).path("kind").asText());
    }

    @Test
    public void legacyBrokerAddressesRemainReadableButNeedABridgeForPublication() {
        String[] fields = {"bootstrapServers", "host", "namesrvAddr"};
        String[] addresses = {"kafka:9092", "rabbit", "rocket:9876"};
        for (int i = 0; i < fields.length; i++) {
            ObjectNode def = baseRouteFlow("FIRST_MATCH");
            ObjectNode config = (ObjectNode) def.path("nodes").get(2 + i).path("config");
            config.put(fields[i], addresses[i]);
            ObjectNode historical = EtlDagContract.validate(def, EtlDagContract.Validation.HISTORY_READ);
            assertEquals(addresses[i], historical.path("nodes").get(2 + i).path("config").path(fields[i]).asText());
            expectInvalid(def, "ETL_MQ_HTTP_BRIDGE_REQUIRED");
        }
    }

    @Test
    public void rejectsAmbiguousMqBaseUrlsAndDeduplicatesEquivalentDestinations() {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode config = (ObjectNode) def.path("nodes").get(2).path("config");
        for (String url : new String[]{"ftp://bridge", "https://user@bridge", "http://bridge:65536",
                "https://bridge?param=value", "http://bridge/path#suffix", "http:///path"}) {
            config.put("bootstrapServers", url);
            expectInvalid(def, "ETL_MQ_HTTP_BRIDGE_REQUIRED");
        }
        config.put("bootstrapServers", "https://Bridge:443/prefix/");
        String key = EtlRouteOutboundContract.targetKey("KAFKA_SINK", config);
        config.put("bootstrapServers", "https://bridge/prefix");
        assertEquals(key, EtlRouteOutboundContract.targetKey("KAFKA_SINK", config));
        ObjectNode rabbit = (ObjectNode) def.path("nodes").get(3).path("config");
        String rabbitKey = EtlRouteOutboundContract.targetKey("RABBITMQ_SINK", rabbit);
        rabbit.put("port", 7777);
        assertEquals(rabbitKey, EtlRouteOutboundContract.targetKey("RABBITMQ_SINK", rabbit));
    }

    @Test
    public void outboundBudgetsAreExecutableAndHistoricalLimitsStayReadable() {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode config = (ObjectNode) def.at("/nodes/5/config");
        config.put("batchSize", 500).put("timeoutSeconds", 300).put("maxRows", 1).put("maxValueBytes", 1024);
        ObjectNode validated = EtlDagContract.validate(def);
        assertEquals(500, validated.at("/nodes/5/config/batchSize").asInt());
        assertEquals(300, validated.at("/nodes/5/config/timeoutSeconds").asInt());
        assertEquals(1, validated.at("/nodes/5/config/maxRows").asInt());
        assertEquals(1024, validated.at("/nodes/5/config/maxValueBytes").asInt());

        config.put("batchSize", 501);
        expectInvalid(def, "ETL_INVALID_INTEGER");
        config.put("batchSize", 500).put("timeoutSeconds", 301);
        expectInvalid(def, "ETL_INVALID_INTEGER");

        config.put("batchSize", 1000).put("timeoutSeconds", 600);
        ObjectNode history = EtlDagContract.validate(def, EtlDagContract.Validation.HISTORY_READ);
        assertEquals(1000, history.at("/nodes/5/config/batchSize").asInt());
        assertEquals(600, history.at("/nodes/5/config/timeoutSeconds").asInt());
        expectInvalid(def, "ETL_INVALID_INTEGER");
        assertEquals("ETL_INVALID_INTEGER", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagContract.validate(def, EtlDagContract.Validation.REPLAY)).getCode());
    }

    @Test
    public void outboundRouteLiteralRespectsLargestValueBudgetAndRetainsHistoricalRead() {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ((ObjectNode) def.at("/nodes/0/config/fields/0")).put("maxLength", 1024);
        String literal = String.join("", java.util.Collections.nCopies(342, "界"));
        ((ObjectNode) def.at("/nodes/1/config/cases/0/predicate")).put("value", literal);
        for (int i = 2; i <= 5; i++) ((ObjectNode) def.at("/nodes/" + i + "/config")).put("maxValueBytes", 1024);
        assertEquals("ETL_CHAIN_LITERAL_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagPlanner.compile(def)).getCode());

        ObjectNode http = (ObjectNode) def.at("/nodes/5/config");
        http.put("maxValueBytes", 1026);
        ObjectNode plan = EtlDagPlanner.compile(def);
        http.put("maxValueBytes", 1024);
        ObjectNode graph = EtlDagContract.validate(def, EtlDagContract.Validation.HISTORY_READ);
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", "file-dag-v7");
        snapshot.set("definition", def);
        snapshot.set("plan", plan);
        snapshot.putArray("connections");
        ArrayNode targets = snapshot.putArray("targetKeys");
        ObjectNode source = (ObjectNode) graph.at("/nodes/0/config").deepCopy();
        String hash = String.join("", java.util.Collections.nCopies(64, "a"));
        plan.putArray("sources").add(source.put("nodeId", "src").put("sizeBytes", 128)
                .put("sha256", hash).put("storageIdentity", hash));
        for (int i = 0; i < plan.get("sinks").size(); i++) {
            ObjectNode sink = (ObjectNode) plan.get("sinks").get(i);
            ObjectNode config = (ObjectNode) graph.at("/nodes/" + (i == 0 ? 5 : i + 1) + "/config");
            String key = EtlRouteOutboundContract.targetKey(sink.get("kind").asText(), config);
            sink.put("targetKey", key).set("config", config);
            sink.set("mappings", EtlChainPlanner.identityMappings(sink.get("outputFields")));
            targets.add(key);
        }
        EtlDagPlanner.validateSnapshot(snapshot, null, EtlDagContract.Validation.HISTORY_READ);
        assertEquals("ETL_CHAIN_LITERAL_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    public void outboundBudgetDefaultsDifferForHttpAndMq() {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        for (int index : new int[]{2, 5}) {
            ObjectNode config = (ObjectNode) def.at("/nodes/" + index + "/config");
            config.remove("batchSize");
            config.remove("timeoutSeconds");
        }
        ObjectNode validated = EtlDagContract.validate(def);
        assertEquals(50, validated.at("/nodes/5/config/batchSize").asInt());
        assertEquals(30, validated.at("/nodes/5/config/timeoutSeconds").asInt());
        assertEquals(100, validated.at("/nodes/2/config/batchSize").asInt());
        assertEquals(60, validated.at("/nodes/2/config/timeoutSeconds").asInt());
        assertEquals(10000, validated.at("/nodes/2/config/maxRows").asInt());
        assertEquals(65536, validated.at("/nodes/2/config/maxValueBytes").asInt());
    }

    @Test
    public void httpSinkPreservesSingleRowLegacyModeAndExplicitArrayOverride() {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode config = (ObjectNode) def.path("nodes").get(5).path("config");
        config.put("batchSize", 1).put("retryCount", 0);
        ObjectNode validated = EtlDagContract.validate(def);
        assertEquals("SINGLE_RECORD", validated.at("/nodes/5/config/batchMode").asText());
        assertEquals(0, validated.at("/nodes/5/config/retryCount").asInt(-1));
        config.put("batchMode", "JSON_ARRAY");
        assertEquals("JSON_ARRAY", EtlDagContract.validate(def).at("/nodes/5/config/batchMode").asText());
    }

    @Test
    public void validatesAllMatchRouteMode() throws Exception {
        ObjectNode def = baseRouteFlow("ALL_MATCH");
        ObjectNode graph = EtlDagContract.validate(def);
        assertEquals("ALL_MATCH", graph.path("nodes").get(1).path("config").path("matchMode").asText());
        ObjectNode compiled = EtlDagPlanner.compile(def);
        assertEquals(4, compiled.path("sinks").size());
    }

    @Test
    public void validatesSingleOutboundSinkWithoutRoute() throws Exception {
        ObjectNode def = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        nodes.add(fileSourceNode("src"));
        nodes.add(kafkaSinkNode("out_kafka"));
        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "src").put("sourcePort", "out").put("target", "out_kafka").put("targetPort", "in");

        ObjectNode graph = EtlDagContract.validate(def);
        assertEquals(EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY, EtlDagPlanner.capability(graph));
        ObjectNode compiled = EtlDagPlanner.compile(def);
        assertEquals(0, compiled.path("steps").size());
        assertEquals(1, compiled.path("sinks").size());
        assertEquals("KAFKA_SINK", compiled.path("sinks").get(0).path("kind").asText());
    }

    @Test
    public void rejectsUnknownRouteSourcePort() throws Exception {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ((ObjectNode) def.path("edges").get(1)).put("sourcePort", "case_9");
        expectInvalid(def, "ETL_INVALID_PORT");
    }

    @Test
    public void rejectsRoutePredicateReferencingUnknownField() throws Exception {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode routeCfg = (ObjectNode) def.path("nodes").get(1).path("config");
        ((ObjectNode) routeCfg.path("cases").get(0).path("predicate")).put("field", "missing_col");
        try {
            EtlDagPlanner.compile(def);
            fail("expected schema rejection");
        } catch (EtlGraphContract.ContractException ex) {
            assertTrue(ex.getCode() != null && !ex.getCode().isEmpty());
        }
    }

    @Test
    public void rejectsInvalidHttpSinkUrlScheme() throws Exception {
        ObjectNode def = baseRouteFlow("FIRST_MATCH");
        ObjectNode httpCfg = (ObjectNode) def.path("nodes").get(5).path("config");
        httpCfg.put("url", "file:///etc/passwd");
        expectInvalid(def, "ETL_OUTBOUND_SINK_INVALID");
    }

    @Test
    public void rejectsInvalidRouteMatchMode() throws Exception {
        ObjectNode def = baseRouteFlow("RANDOM_MATCH");
        expectInvalid(def, "ETL_ROUTE_INVALID");
    }

    @Test
    public void targetKeyIsDeterministicSha256() {
        ObjectNode cfg = (ObjectNode) kafkaSinkNode("k1").path("config");
        String key1 = EtlRouteOutboundContract.targetKey("KAFKA_SINK", cfg);
        String key2 = EtlRouteOutboundContract.targetKey("KAFKA_SINK", cfg);
        assertEquals(key1, key2);
        assertTrue(key1.matches("[0-9a-f]{64}"));
    }

    private static void expectInvalid(ObjectNode def, String expectedCode) {
        try {
            EtlDagContract.validate(def);
            fail("expected ContractException " + expectedCode);
        } catch (EtlGraphContract.ContractException ex) {
            assertEquals(expectedCode, ex.getCode());
        }
    }

    private static ObjectNode baseRouteFlow(String matchMode) {
        ObjectNode def = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        nodes.add(fileSourceNode("src"));
        ObjectNode route = nodes.addObject().put("id", "router").put("kind", "ROUTE");
        ObjectNode rCfg = route.putObject("config");
        rCfg.put("matchMode", matchMode);
        rCfg.put("defaultPort", "default");
        ArrayNode cases = rCfg.putArray("cases");
        ObjectNode c0 = cases.addObject().put("port", "case_0").put("label", "VIP");
        c0.putObject("predicate").put("op", "EQ").put("field", "tier").put("value", "VIP");
        ObjectNode c1 = cases.addObject().put("port", "case_1").put("label", "HIGH");
        c1.putObject("predicate").put("op", "GT").put("field", "amount").put("value", 100);
        ObjectNode c2 = cases.addObject().put("port", "case_2").put("label", "ALERT");
        c2.putObject("predicate").put("op", "EQ").put("field", "tier").put("value", "ALERT");

        nodes.add(kafkaSinkNode("sink_kafka"));
        nodes.add(rabbitSinkNode("sink_rabbit"));
        nodes.add(rocketSinkNode("sink_rocket"));
        nodes.add(httpSinkNode("sink_http"));

        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "src").put("sourcePort", "out").put("target", "router").put("targetPort", "in");
        edges.addObject().put("id", "e1").put("source", "router").put("sourcePort", "case_0").put("target", "sink_kafka").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "router").put("sourcePort", "case_1").put("target", "sink_rabbit").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "router").put("sourcePort", "case_2").put("target", "sink_rocket").put("targetPort", "in");
        edges.addObject().put("id", "e4").put("source", "router").put("sourcePort", "default").put("target", "sink_http").put("targetPort", "in");
        return def;
    }

    private static ObjectNode fileSourceNode(String id) {
        ObjectNode node = JSON.createObjectNode().put("id", id).put("kind", "FILE_SOURCE");
        ObjectNode cfg = node.putObject("config");
        cfg.put("assetId", "00000000-0000-8000-8000-000000000001");
        cfg.put("format", "CSV");
        ArrayNode fields = cfg.putArray("fields");
        fields.addObject().put("name", "tier").put("type", "STRING").put("nullable", false).put("maxLength", 64);
        fields.addObject().put("name", "amount").put("type", "INT64").put("nullable", false);
        return node;
    }

    private static ObjectNode kafkaSinkNode(String id) {
        ObjectNode node = JSON.createObjectNode().put("id", id).put("kind", "KAFKA_SINK");
        ObjectNode cfg = node.putObject("config");
        cfg.put("bootstrapServers", "http://localhost:8082/kafka");
        cfg.put("topic", "orders.vip");
        cfg.put("keyField", "tier");
        cfg.put("acks", "all");
        cfg.put("batchSize", 50);
        cfg.put("timeoutSeconds", 15);
        cfg.put("format", "JSON");
        return node;
    }

    private static ObjectNode rabbitSinkNode(String id) {
        ObjectNode node = JSON.createObjectNode().put("id", id).put("kind", "RABBITMQ_SINK");
        ObjectNode cfg = node.putObject("config");
        cfg.put("host", "https://rabbit.example.com:15671");
        cfg.put("port", 5672);
        cfg.put("virtualHost", "/");
        cfg.put("exchange", "orders.ex");
        cfg.put("routingKey", "orders.high");
        cfg.put("timeoutSeconds", 15);
        return node;
    }

    private static ObjectNode rocketSinkNode(String id) {
        ObjectNode node = JSON.createObjectNode().put("id", id).put("kind", "ROCKETMQ_SINK");
        ObjectNode cfg = node.putObject("config");
        cfg.put("namesrvAddr", "https://rocket.example.com/");
        cfg.put("producerGroup", "etl-prod");
        cfg.put("topic", "orders.alert");
        cfg.put("tag", "v1");
        cfg.put("timeoutSeconds", 15);
        return node;
    }

    private static ObjectNode httpSinkNode(String id) {
        ObjectNode node = JSON.createObjectNode().put("id", id).put("kind", "HTTP_SINK");
        ObjectNode cfg = node.putObject("config");
        cfg.put("url", "http://127.0.0.1:18080/webhook");
        cfg.put("method", "POST");
        cfg.put("batchSize", 20);
        cfg.put("timeoutSeconds", 15);
        cfg.put("retryCount", 2);
        return node;
    }
}
