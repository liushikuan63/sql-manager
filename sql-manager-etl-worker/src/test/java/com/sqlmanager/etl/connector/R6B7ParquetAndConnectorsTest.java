package com.sqlmanager.etl.connector;

import com.sqlmanager.etl.connector.file.ParquetRecordCodec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class R6B7ParquetAndConnectorsTest {

    @Test
    void parquetCodecRoundTripsColumnarRowsAndRejectsCorruptMagic() throws Exception {
        Path file = Files.createTempFile("r6b7-test-", ".parquet");
        try {
            Map<String, Object> r1 = new LinkedHashMap<>();
            r1.put("id", 1);
            r1.put("name", "alpha");
            Map<String, Object> r2 = new LinkedHashMap<>();
            r2.put("id", 2);
            r2.put("name", "beta");

            ParquetRecordCodec.write(file, Arrays.asList("id", "name"), Arrays.asList(r1, r2));
            List<Map<String, Object>> readBack = ParquetRecordCodec.read(file);
            assertEquals(2, readBack.size());
            assertEquals(1, ((Number) readBack.get(0).get("id")).intValue());
            assertEquals("beta", readBack.get(1).get("name"));

            Files.writeString(file, "NOT_A_PARQUET_FILE", StandardCharsets.UTF_8);
            IOException ex = assertThrows(IOException.class, () -> ParquetRecordCodec.read(file));
            assertTrue(ex.getMessage().contains("INVALID_PARQUET_MAGIC"));
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
