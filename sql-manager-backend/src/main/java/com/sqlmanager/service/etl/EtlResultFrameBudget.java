package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.JsonFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Raw UTF-8 counterpart of the worker budget; only the transport's terminal LF is excluded. */
final class EtlResultFrameBudget {
    static final int PAYLOAD_BYTES = 4096;
    static final int ENVELOPE_BYTES = 1024;
    private static final JsonFactory LOCATIONS = new JsonFactory();

    private EtlResultFrameBudget() { }

    static void validate(byte[] bytes) throws IOException {
        try {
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
                    boolean payload = "diagnostics".equals(name) || "rejectArtifact".equals(name);
                    if (payload && value != JsonToken.START_OBJECT) throw invalid();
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
            if (payloads != 2 || bytes.length - payloadBytes > ENVELOPE_BYTES) throw invalid();
        } catch (IOException | RuntimeException rejected) {
            throw invalid();
        }
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
