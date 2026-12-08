package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Independent role-frame budget, measured before descriptor normalization; terminal LF is excluded. */
final class EtlRejectRoleFrameBudget {
    static final int ARTIFACT_BYTES = 4096;
    static final int ENVELOPE_BYTES = 1024;
    private static final JsonFactory LOCATIONS = new JsonFactory();

    private EtlRejectRoleFrameBudget() { }

    static void validate(byte[] bytes) throws IOException {
        try {
            if (bytes == null || bytes.length > EtlWorkerProtocol.FRAME_BYTES) throw invalid();
            // Retain strict UTF-8, duplicate/escaped key, depth and single-root validation.
            EtlGraphContract.readObject(new ByteArrayInputStream(bytes));
            long artifactBytes = 0;
            int artifacts = 0;
            try (JsonParser parser = LOCATIONS.createParser(bytes)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) throw invalid();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.FIELD_NAME) throw invalid();
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    boolean artifact = "artifact".equals(name);
                    if (artifact && value != JsonToken.START_OBJECT) throw invalid();
                    long start = parser.getTokenLocation().getByteOffset();
                    parser.skipChildren();
                    if (artifact) {
                        long length = parser.getCurrentLocation().getByteOffset() - start;
                        if (length < 2 || length > ARTIFACT_BYTES) throw invalid();
                        artifactBytes = length;
                        artifacts++;
                    }
                }
                if (parser.nextToken() != null) throw invalid();
            }
            if (artifacts != 1 || bytes.length - artifactBytes > ENVELOPE_BYTES) throw invalid();
        } catch (IOException | RuntimeException rejected) {
            throw invalid();
        }
    }

    private static IOException invalid() { return new IOException("ETL_WORKER_PROTOCOL_FAILED"); }
}
