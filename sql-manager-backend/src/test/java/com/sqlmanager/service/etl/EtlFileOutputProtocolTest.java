package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class EtlFileOutputProtocolTest {
    private static final ObjectNode SNAPSHOT = EtlFileOutputTestSupport.snapshot();
    private static final String RUN = EtlFileOutputTestSupport.RUN;
    private static final String HASH = EtlFileOutputTestSupport.hash(SNAPSHOT);
    private static final String NONCE = EtlFileOutputTestSupport.NONCE;

    @Test
    void fileOutputAcceptsBoundDescriptorOnlyOnAfterCommit() throws Exception {
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, true);
        ObjectNode frame = frame(1L, "AFTER_COMMIT");
        frame.set("artifact", EtlFileOutputTestSupport.descriptor(SNAPSHOT));

        ObjectNode accepted = protocol.read(input(frame));

        assertEquals("AFTER_COMMIT", accepted.path("type").asText());
        assertEquals(EtlFileOutputTestSupport.descriptor(SNAPSHOT).path("artifactId").asText(),
                accepted.path("artifact").path("artifactId").asText());
    }

    @Test
    void fileOutputRequiresDescriptorAndRejectsItOnEveryOtherEvent() {
        ObjectNode missing = frame(1L, "AFTER_COMMIT");
        assertThrows(IOException.class, () -> protocol(true).read(input(missing)));

        for (String type : new String[]{"MAY_WRITE", "BEFORE_COMMIT", "AFTER_ROLLBACK", "OUTCOME_UNKNOWN"}) {
            ObjectNode frame = frame(1L, type);
            frame.set("artifact", EtlFileOutputTestSupport.descriptor(SNAPSHOT));
            assertThrows(IOException.class, () -> protocol(true).read(input(frame)), type);
        }

        ObjectNode result = frame(1L, "RESULT").put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 1).put("batchedRows", 1)
                .put("valueBytes", 8).put("elapsedMillis", 1);
        result.set("artifact", EtlFileOutputTestSupport.descriptor(SNAPSHOT));
        assertThrows(IOException.class, () -> protocol(true).read(input(result)));
    }

    @Test
    void legacyProtocolStillRejectsArtifactOnAfterCommit() {
        ObjectNode frame = frame(1L, "AFTER_COMMIT");
        frame.set("artifact", EtlFileOutputTestSupport.descriptor(SNAPSHOT));
        assertThrows(IOException.class, () -> protocol(false).read(input(frame)));
    }

    @Test
    void jsonProtocolUsesTheFrozenFormatRatherThanAUnionOfAllowedDescriptors() throws Exception {
        ObjectNode snapshot = EtlFileOutputTestSupport.jsonSnapshot();
        String hash = EtlFileOutputTestSupport.hash(snapshot);
        ObjectNode json = frame(1, "AFTER_COMMIT").put("snapshotHash", hash);
        json.set("artifact", EtlFileOutputTestSupport.descriptor(snapshot));
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(RUN, 2, hash, NONCE, EtlArtifactFormat.JSON_ARRAY);
        assertEquals("JSON_ARRAY", protocol.read(input(json)).path("artifact").path("format").asText());

        for (String format : new String[]{"CSV", "NDJSON", "../out.json"}) {
            ObjectNode invalid = json.deepCopy();
            ((ObjectNode) invalid.get("artifact")).put("format", format);
            assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE,
                    EtlArtifactFormat.JSON_ARRAY).read(input(invalid)), format);
        }
        ObjectNode extra = json.deepCopy();
        ((ObjectNode) extra.get("artifact")).put("filename", "out.json");
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE,
                EtlArtifactFormat.JSON_ARRAY).read(input(extra)));
        ObjectNode tooSmall = json.deepCopy();
        ((ObjectNode) tooSmall.get("artifact")).put("sizeBytes", 1);
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE,
                EtlArtifactFormat.JSON_ARRAY).read(input(tooSmall)));
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE, true).read(input(json)));
    }

    @Test void ndjsonZeroBytesMustDescribeExactlyZeroRows() throws Exception {
        ObjectNode snapshot = EtlFileOutputTestSupport.ndjsonSnapshot();
        String hash = EtlFileOutputTestSupport.hash(snapshot);
        ObjectNode event = frame(1, "AFTER_COMMIT").put("snapshotHash", hash);
        ObjectNode descriptor = EtlFileOutputTestSupport.descriptor(snapshot)
                .put("sizeBytes", 0).put("rowCount", 0).put("sha256", EtlJdbcCompiler.hash(""));
        event.set("artifact", descriptor);
        assertEquals("NDJSON", new EtlWorkerProtocol(RUN, 2, hash, NONCE, EtlArtifactFormat.NDJSON)
                .read(input(event)).at("/artifact/format").asText());

        descriptor.put("rowCount", 1);
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE, EtlArtifactFormat.NDJSON)
                .read(input(event)));
        descriptor.put("rowCount", 0).put("sizeBytes", 1);
        assertThrows(IOException.class, () -> new EtlWorkerProtocol(RUN, 2, hash, NONCE, EtlArtifactFormat.NDJSON)
                .read(input(event)));
    }

    private static EtlWorkerProtocol protocol(boolean fileOutput) {
        return new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, fileOutput);
    }

    private static ObjectNode frame(long sequence, String type) {
        return EtlFileOutputTestSupport.JSON.createObjectNode().put("protocolVersion", 1).put("type", type)
                .put("runId", RUN).put("generation", 2L).put("snapshotHash", HASH)
                .put("nonce", NONCE).put("seq", sequence);
    }

    private static ByteArrayInputStream input(ObjectNode frame) {
        return new ByteArrayInputStream((frame.toString() + "\n").getBytes(StandardCharsets.UTF_8));
    }
}
