package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.nosql.NonRelationalEtlSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P7HardeningTest {

    @Test
    void externalSpillEngineCleansOwnedTempDirectory() throws Exception {
        Path ownedDir;
        try (ExternalSpillEngine engine = new ExternalSpillEngine(
                null, 1024L, ExternalSpillEngine.fieldComparator("id", true))) {
            java.lang.reflect.Field f = ExternalSpillEngine.class.getDeclaredField("spillDir");
            f.setAccessible(true);
            ownedDir = (Path) f.get(engine);
            assertTrue(Files.isDirectory(ownedDir));
            for (int i = 0; i < 40; i++) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", 40 - i);
                row.put("payload", "value-" + i + "-padding-to-trigger-disk-spill");
                engine.add(row);
            }
            List<Map<String, Object>> drained = new ArrayList<>();
            engine.drainSorted(drained::add);
            assertEquals(40, drained.size());
            assertEquals(1, drained.get(0).get("id"));
        }
        assertFalse(Files.exists(ownedDir), "Owned temp spillDir must be deleted on close()");
    }

    @Test
    void rejectReplayExecutorToleratesMalformedNdjsonLine(@TempDir Path tempDir) throws Exception {
        Path ndjson = tempDir.resolve("rejects.ndjson");
        Files.writeString(ndjson,
                "{\"record\":{\"id\":1,\"name\":\"ok\"}}\n"
                        + "{this-is-corrupted-json\n"
                        + "{\"record\":{\"id\":2,\"name\":\"ok2\"}}\n",
                StandardCharsets.UTF_8);

        List<Map<String, Object>> processed = new ArrayList<>();
        RejectReplayExecutor.ReplayResult res = RejectReplayExecutor.replayNdjson(
                ndjson,
                Map.of("replayed", true),
                rec -> {
                    processed.add(rec);
                    return true;
                });

        assertEquals(3, res.totalRead());
        assertEquals(2, res.replayedSucceeded());
        assertEquals(1, res.stillRejected());
        assertEquals(1, res.errors().size());
        assertEquals(2, processed.size());
        assertEquals(true, processed.get(0).get("replayed"));
    }

    @Test
    void redisSinkRejectsBlankKeyFieldBeforeNetwork() {
        List<Map<String, Object>> rows = List.of(Map.of("name", "alice"));
        assertThrows(IllegalArgumentException.class, () ->
                NonRelationalEtlSink.writeRedisBatch("redis.example.com", 6379, "", "   ", 0, rows, 2000));
    }

    @Test
    void elasticsearchSinkBlocksLoopbackSsrf() {
        List<Map<String, Object>> docs = List.of(Map.of("id", "1"));
        assertThrows(java.io.IOException.class, () ->
                NonRelationalEtlSink.writeElasticsearchBulk("http://127.0.0.1:9200", "idx", "id", docs, "ApiKey secret", 2000));
    }
}
