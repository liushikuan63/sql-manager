package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ParallelShardPlanner;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class R6B5EngineUpgradeTest {

    @Test
    void externalSpillEngineSortsAcrossDiskChunksAndCleansUp() throws Exception {
        Path tempDir = Files.createTempDirectory("r6b5-spill-test-");
        Comparator<Map<String, Object>> byId = Comparator.comparingInt(m -> ((Number) m.get("id")).intValue());
        List<Integer> drained = new ArrayList<>();

        try (ExternalSpillEngine engine = new ExternalSpillEngine(tempDir, 2048L, byId)) {
            for (int i = 500; i >= 1; i--) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", i);
                row.put("payload", "row-data-payload-" + i);
                engine.add(row);
            }
            assertTrue(engine.getSpillCount() >= 2, "Expected multiple disk spills under 2KB cap");
            engine.drainSorted(rec -> drained.add(((Number) rec.get("id")).intValue()));
        }

        assertEquals(500, drained.size());
        for (int i = 0; i < 500; i++) {
            assertEquals(i + 1, drained.get(i));
        }
        try (var stream = Files.list(tempDir)) {
            assertEquals(0L, stream.count(), "All spill chunk files must be removed on close()");
        } finally {
            Files.deleteIfExists(tempDir);
        }
    }

    @Test
    void parallelShardPlannerSplitsContiguouslyAndRespectsWatermark() throws Exception {
        List<ParallelShardPlanner.ShardRange> ranges = ParallelShardPlanner.plan(1L, 1000L, 4, 250L);
        assertEquals(4, ranges.size());
        assertEquals(251L, ranges.get(0).lowerInclusive());
        assertEquals(1000L, ranges.get(3).upperInclusive());

        List<Long> rows = ParallelShardPlanner.executeShards(ranges, range -> {
            List<Long> part = new ArrayList<>();
            for (long id = range.lowerInclusive(); id <= range.upperInclusive(); id++) {
                part.add(id);
            }
            return part;
        });
        assertEquals(750, rows.size());
        assertEquals(251L, rows.get(0));
        assertEquals(1000L, rows.get(rows.size() - 1));
    }
}
