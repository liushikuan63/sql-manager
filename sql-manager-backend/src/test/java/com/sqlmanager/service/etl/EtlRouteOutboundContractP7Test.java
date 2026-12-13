package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtlRouteOutboundContractP7Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void recognizesP7OutboundSinks() {
        assertTrue(EtlRouteOutboundContract.isOutboundSink("ELASTICSEARCH_SINK"));
        assertTrue(EtlRouteOutboundContract.isOutboundSink("REDIS_SINK"));
        assertTrue(EtlRouteOutboundContract.isOutboundSink("OBJECT_STORAGE_SINK"));
    }

    @Test
    void validatesElasticsearchSinkContract() {
        ObjectNode valid = MAPPER.createObjectNode()
                .put("endpointUrl", "https://es.example.com:9200")
                .put("indexName", "orders_v1")
                .put("idField", "order_id")
                .put("timeoutSeconds", 20);
        assertDoesNotThrow(() -> EtlRouteOutboundContract.validateOutboundSinkConfig("ELASTICSEARCH_SINK", valid));

        ObjectNode badScheme = MAPPER.createObjectNode()
                .put("endpointUrl", "file:///etc/passwd")
                .put("indexName", "orders_v1");
        assertThrows(RuntimeException.class,
                () -> EtlRouteOutboundContract.validateOutboundSinkConfig("ELASTICSEARCH_SINK", badScheme));

        ObjectNode badIndex = MAPPER.createObjectNode()
                .put("endpointUrl", "https://es.example.com:9200")
                .put("indexName", "../bad/index");
        assertThrows(RuntimeException.class,
                () -> EtlRouteOutboundContract.validateOutboundSinkConfig("ELASTICSEARCH_SINK", badIndex));
    }

    @Test
    void validatesRedisSinkContract() {
        ObjectNode valid = MAPPER.createObjectNode()
                .put("host", "redis.internal")
                .put("port", 6379)
                .put("keyPrefix", "user:")
                .put("keyField", "id")
                .put("ttlSeconds", 300);
        assertDoesNotThrow(() -> EtlRouteOutboundContract.validateOutboundSinkConfig("REDIS_SINK", valid));

        ObjectNode missingKeyField = MAPPER.createObjectNode()
                .put("host", "redis.internal")
                .put("port", 6379);
        assertThrows(RuntimeException.class,
                () -> EtlRouteOutboundContract.validateOutboundSinkConfig("REDIS_SINK", missingKeyField));
    }

    @Test
    void validatesObjectStorageSinkContract() {
        ObjectNode valid = MAPPER.createObjectNode()
                .put("uri", "https://storage.example.com/exports/part-{batch}.ndjson")
                .put("timeoutSeconds", 45);
        assertDoesNotThrow(() -> EtlRouteOutboundContract.validateOutboundSinkConfig("OBJECT_STORAGE_SINK", valid));

        ObjectNode localPath = MAPPER.createObjectNode()
                .put("uri", "file:///tmp/evil.ndjson");
        assertThrows(RuntimeException.class,
                () -> EtlRouteOutboundContract.validateOutboundSinkConfig("OBJECT_STORAGE_SINK", localPath));
    }
}
