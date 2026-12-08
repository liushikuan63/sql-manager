package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;

/** Raw UTF-8 accounting for the selected two-payload RESULT; normalization cannot erase costs. */
final class ResultFrameBudget {
    static final int PAYLOAD_BYTES = 4096;
    static final int ENVELOPE_BYTES = 1024;

    private ResultFrameBudget() { }

    static void validate(byte[] bytes) throws IOException {
        try {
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
                    boolean payload = "diagnostics".equals(name) || "rejectArtifact".equals(name);
                    if (payload && value != JsonToken.START_OBJECT) throw WorkerJson.invalid();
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
            if (payloads != 2 || bytes.length - payloadBytes > ENVELOPE_BYTES) throw WorkerJson.invalid();
        } catch (IOException | RuntimeException rejected) {
            throw WorkerJson.invalid();
        }
    }
}
