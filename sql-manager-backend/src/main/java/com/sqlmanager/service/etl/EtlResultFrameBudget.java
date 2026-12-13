package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.JsonFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/**
 * Raw UTF-8 counterpart of the worker budget; only the transport's terminal LF is excluded.
 * EXP-11D: the paid payload set is {@code diagnostics,rejectArtifact,sinks}; the caller passes the
 * count its own trusted context admits, so a missing or unexpected section cannot be hidden.
 */
final class EtlResultFrameBudget {
    static final int PAYLOAD_BYTES = 4096;
    static final int ENVELOPE_BYTES = 1024;
    private static final JsonFactory LOCATIONS = new JsonFactory();

    private EtlResultFrameBudget() { }

    static void validate(byte[] bytes) throws IOException {
        validate(bytes, 2);
    }

    static void validate(byte[] bytes, int expectedPayloads) throws IOException {
        try {
            if (expectedPayloads < 0 || expectedPayloads > 3) throw invalid();
            if (bytes == null || bytes.length > EtlWorkerProtocol.FRAME_BYTES) throw invalid();
            EtlGraphContract.readObject(new ByteArrayInputStream(bytes));
            long payloadBytes = 0;
            int payloads = 0;
            try (JsonParser parser = LOCATIONS.createParser(bytes)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) throw invalid();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.FIELD_NAME) throw invalid();
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    boolean sinks = "sinks".equals(name);
                    boolean payload = "diagnostics".equals(name) || "rejectArtifact".equals(name) || sinks;
                    if (payload && value != (sinks ? JsonToken.START_ARRAY : JsonToken.START_OBJECT)) throw invalid();
                    long start = parser.getTokenLocation().getByteOffset();
                    parser.skipChildren();
                    if (payload) {
                        long length = parser.getCurrentLocation().getByteOffset() - start;
                        if (length < 2 || length > PAYLOAD_BYTES) throw invalid();
                        payloadBytes += length;
                        payloads++;
                    }
                }
                if (parser.nextToken() != null) throw invalid();
            }
            if (payloads != expectedPayloads || bytes.length - payloadBytes > ENVELOPE_BYTES) throw invalid();
        } catch (IOException | RuntimeException rejected) {
            throw invalid();
        }
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
