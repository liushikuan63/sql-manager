package com.sqlmanager.service.ecosystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class P7EcosystemServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void capabilitiesOnlyAdvertisePublishableFormatsAndOutboundConnectors() {
        EcosystemService service = new EcosystemService(tempDir.toString());
        Map<String, Object> caps = service.getCapabilities();
        assertEquals("file-dag-v7", caps.get("capabilityVersion"));
        assertEquals(Arrays.asList("CSV", "JSON_ARRAY", "NDJSON", "XLSX"), caps.get("fileFormats"));
        assertEquals(Boolean.FALSE, caps.get("parquetSupported"));
        assertEquals(Arrays.asList("HTTP", "HTTPS"), caps.get("storageSchemes"));
        assertEquals(Arrays.asList("ELASTICSEARCH", "REDIS"), caps.get("nonRelationalConnectors"));
        Map<?, ?> spill = (Map<?, ?>) caps.get("externalSpill");
        assertEquals(Boolean.FALSE, spill.get("enabled"));
        assertEquals(Collections.emptyList(), spill.get("operators"));
        assertEquals(0L, spill.get("defaultMaxSpillBytes"));
        assertEquals(Boolean.TRUE, caps.get("rejectReplaySupported"));
        assertEquals("PATCHED_ONLY_NO_SOURCE_RESCAN", caps.get("rejectReplayMode"));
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

        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> service.replayRejects("run-1001", Collections.<String, Object>singletonMap("status", "FIXED")));
        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> service.replayRejects("run-1001", Collections.<String, Object>singletonMap("status", "FIXED")));

        assertEquals(2, listed.get("totalReturned"));
    }

    @Test
    void rejectsPathTraversalAndMissingRun() {
        EcosystemService service = new EcosystemService(tempDir.toString());
        assertThrows(IllegalArgumentException.class, () -> service.listRejects("../etc/passwd", 10));
        assertThrows(com.sqlmanager.service.etl.EtlFlowException.class,
                () -> service.replayRejects("missing-run", Collections.<String, Object>emptyMap()));
    }
}
