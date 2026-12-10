package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;

/** Raw UTF-8 accounting for the selected RESULT payloads; normalization cannot erase costs. */
final class ResultFrameBudget {
    static final int PAYLOAD_BYTES = 4096;
    static final int ENVELOPE_BYTES = 1024;

    private ResultFrameBudget() { }

    static void validate(byte[] bytes) throws IOException {
        validate(bytes, 2);
    }

    /**
     * EXP-11D: the paid payload set is {@code diagnostics,rejectArtifact,sinks}. The caller passes
     * the count its own trusted context admits, so a missing or unexpected section is a failure.
     */
    static void validate(byte[] bytes, int expectedPayloads) throws IOException {
        try {
            if (expectedPayloads < 0 || expectedPayloads > 3) throw WorkerJson.invalid();
            if (bytes == null || bytes.length > WorkerJson.FRAME_BYTES) throw WorkerJson.invalid();
            // Keep the existing Unicode, duplicate-key, depth and single-root checks. Jackson's
            // byte parser below is used only for locations, never as a more permissive parser.
            WorkerJson.parse(bytes);
            long payloadBytes = 0;
            int payloads = 0;
            try (JsonParser parser = WorkerJson.JSON.getFactory().createParser(bytes)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) throw WorkerJson.invalid();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.FIELD_NAME) throw WorkerJson.invalid();
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    boolean sinks = "sinks".equals(name);
                    boolean payload = "diagnostics".equals(name) || "rejectArtifact".equals(name) || sinks;
                    if (payload && value != (sinks ? JsonToken.START_ARRAY : JsonToken.START_OBJECT)) throw WorkerJson.invalid();
                    long start = parser.getTokenLocation().getByteOffset();
                    parser.skipChildren();
                    if (payload) {
                        long length = parser.getCurrentLocation().getByteOffset() - start;
                        if (length < 2 || length > PAYLOAD_BYTES) throw WorkerJson.invalid();
                        payloadBytes += length;
                        payloads++;
                    }
                }
                if (parser.nextToken() != null) throw WorkerJson.invalid();
            }
            // Field names, punctuation, value-external whitespace and root-external CR/space
            // belong to the envelope. The transport has already removed only its terminal LF.
            if (payloads != expectedPayloads || bytes.length - payloadBytes > ENVELOPE_BYTES) throw WorkerJson.invalid();
        } catch (IOException | RuntimeException rejected) {
            throw WorkerJson.invalid();
        }
    }
}
