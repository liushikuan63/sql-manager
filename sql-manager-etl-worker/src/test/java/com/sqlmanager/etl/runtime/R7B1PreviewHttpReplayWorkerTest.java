package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class R7B1PreviewHttpReplayWorkerTest {

    @Test
    void rejectReplayExecutorReplaysPatchedRowsOnly(@TempDir Path tempDir) throws Exception {
        Path rejectFile = tempDir.resolve("run-1.ndjson");
        Files.writeString(rejectFile,
                "{\"id\":1,\"price\":\"NaN\",\"_rejectReason\":\"BAD_NUMBER\"}\n"
                        + "{\"id\":2,\"price\":\"NaN\",\"_rejectReason\":\"BAD_NUMBER\"}\n",
                StandardCharsets.UTF_8);

        List<Map<String, Object>> delivered = new ArrayList<>();
        RejectReplayExecutor.ReplayResult summary = RejectReplayExecutor.replayNdjson(
                rejectFile,
                Map.of("price", 42),
                rec -> {
                    delivered.add(rec);
                    return true;
                });

        assertEquals(2, summary.totalRead());
        assertEquals(2, summary.replayedSucceeded());
        assertEquals(0, summary.stillRejected());
        assertEquals(2, delivered.size());
        assertEquals(42, delivered.get(0).get("price"));
    }
}
