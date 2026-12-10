package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** A bounded worker observation, never commit evidence or a copy of the protocol envelope. */
final class EtlResultSummary {
    private static final int MAX_BYTES = 2048;
    private static final String[] FIELDS = {
            "status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"
    };

    private EtlResultSummary() { }

    /**
     * The caller must first validate the entire frame and its fenced session identity.
     * Cardinality is deliberately not re-checked here: the frame was already validated against the
     * owning run's expectation, and a stateful run may legitimately emit more rows than it read.
     */
    static ObjectNode fromFrame(ObjectNode frame) {
        ObjectNode projection = JsonNodeFactory.instance.objectNode();
        for (String field : FIELDS) { projection.set(field, frame.get(field)); }
        return normalize(projection);
    }

    static ObjectNode normalize(JsonNode summary) {
        if (summary == null || !summary.isObject() || summary.size() != FIELDS.length) { throw invalid(); }
        for (String field : FIELDS) { if (!summary.hasNonNull(field)) { throw invalid(); } }
        try { EtlWorkerProtocol.validateResultSummary(summary); }
        catch (IOException unsafe) { throw invalid(); }
        // Fixed field order and long-valued counters make idempotency independent of JSON node types/order.
        ObjectNode normalized = JsonNodeFactory.instance.objectNode();
        normalized.put("status", summary.get("status").textValue());
        normalized.put("code", summary.get("code").textValue());
        normalized.put("targetState", summary.get("targetState").textValue());
        normalized.put("readRows", summary.get("readRows").longValue());
        normalized.put("batchedRows", summary.get("batchedRows").longValue());
        normalized.put("valueBytes", summary.get("valueBytes").longValue());
        normalized.put("elapsedMillis", summary.get("elapsedMillis").longValue());
        return normalized;
    }

    static ObjectNode read(String encoded) {
        if (encoded == null || encoded.length() > MAX_BYTES) { throw corrupt(); }
        byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) { throw corrupt(); }
        try {
            // Reuse strict duplicate/root/depth checks, with the much smaller summary bound above.
            return normalize(EtlGraphContract.readObject(new ByteArrayInputStream(bytes)));
        } catch (EtlGraphContract.ContractException | EtlFlowException unsafe) { throw corrupt(); }
    }

    private static EtlFlowException invalid() { return new EtlFlowException("ETL_INVALID_RESULT_SUMMARY", 422); }
    private static EtlFlowException corrupt() { return new EtlFlowException("ETL_RESULT_SUMMARY_CORRUPT", 503); }
}
