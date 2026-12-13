package com.sqlmanager.service.ecosystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P7EcosystemServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void capabilitiesExposeFileFormatsStorageNoSqlAndSpill() {
        EcosystemService service = new EcosystemService(tempDir.toString());
        Map<String, Object> caps = service.getCapabilities();
        assertEquals("file-dag-v9", caps.get("capabilityVersion"));
        assertTrue(((List<?>) caps.get("fileFormats")).contains("XLSX"));
        assertTrue(((List<?>) caps.get("storageSchemes")).contains("S3"));
        assertTrue(((List<?>) caps.get("nonRelationalConnectors")).contains("ELASTICSEARCH"));
        assertEquals(Boolean.TRUE, caps.get("rejectReplaySupported"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectListingAndIdempotentReplayWithOverrides() throws Exception {
        EcosystemService service = new EcosystemService(tempDir.toString());
        Path rejectFile = tempDir.resolve("run-1001.ndjson");
        String ndjson = "{\"id\":1,\"status\":\"INVALID\",\"_rejectReason\":\"BAD_STATUS\"}\n"
                + "{\"id\":2,\"status\":\"INVALID\",\"_rejectReason\":\"BAD_STATUS\"}\n";
        Files.write(rejectFile, ndjson.getBytes(StandardCharsets.UTF_8));

        Map<String, Object> listed = service.listRejects("run-1001", 50);
        assertEquals(2, listed.get("totalReturned"));

        Map<String, Object> replay1 = service.replayRejects("run-1001", Collections.<String, Object>singletonMap("status", "FIXED"));
        Map<String, Object> replay2 = service.replayRejects("run-1001", Collections.<String, Object>singletonMap("status", "FIXED"));

        assertEquals("run-1001", replay1.get("parentRunId"));
        assertNotEquals(replay1.get("replayRunId"), replay2.get("replayRunId"));
        assertEquals(2, replay1.get("replayed"));
        assertEquals(0, replay1.get("failed"));
        List<Map<String, Object>> sample = (List<Map<String, Object>>) replay1.get("samplePatched");
        assertEquals("FIXED", sample.get(0).get("status"));
        assertTrue(!sample.get(0).containsKey("_rejectReason"));
    }

    @Test
    void rejectsPathTraversalAndMissingRun() {
        EcosystemService service = new EcosystemService(tempDir.toString());
        assertThrows(IllegalArgumentException.class, () -> service.listRejects("../etc/passwd", 10));
        assertThrows(IllegalArgumentException.class, () -> service.replayRejects("missing-run", Collections.<String, Object>emptyMap()));
    }
}
