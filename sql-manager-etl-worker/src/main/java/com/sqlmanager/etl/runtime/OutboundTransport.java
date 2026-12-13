package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;

/**
 * P3: Pluggable transport SPI for outbound sinks (HTTP_SINK, KAFKA_SINK, RABBITMQ_SINK, ROCKETMQ_SINK).
 */
interface OutboundTransport {
    record Message(String key, String payload) { }

    /** Sends one batch of serialized messages to the configured outbound sink. */
    void sendBatch(String sinkKind, JsonNode config, List<Message> batch) throws IOException;
}
