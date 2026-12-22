package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** EXP-13A: the watermark ledger only moves forward and only with the expected generation/hash. */
class EtlWatermarkStoreTest {
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private EtlWatermarkStore store;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-watermark-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlWatermarkStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void firstAdvanceInsertsAndLoadReturnsTheCursor() {
        assertNull(store.load("flow-1", "version-1", "source"));
        Map<String, Object> row = store.advance("flow-1", "version-1", "source", EtlWatermarkStore.hash("seed"), 0L,
                "run-1", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L));
        assertEquals(2L, ((Number) row.get("committedGeneration")).longValue());
        Map<String, Object> loaded = store.load("flow-1", "version-1", "source");
        assertNotNull(loaded);
        assertEquals(EtlWatermarkStore.hash(EtlWatermarkStore.cursor(
                        Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L))), loaded.get("cursorHash"));
        assertEquals(2L, ((Number) loaded.get("committedGeneration")).longValue());
    }

    @Test
    void secondAdvanceMovesForwardOnlyWithTheExpectedHashAndGeneration() {
        Map<String, Object> first = store.advance("flow-1", "version-1", "source", EtlWatermarkStore.hash("seed"), 0L,
                "run-1", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L));
        String hash = (String) first.get("cursorHash");
        Map<String, Object> second = store.advance("flow-1", "version-1", "source", hash, 2L, "run-2", 3L,
                Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(20L));
        assertEquals(3L, ((Number) second.get("committedGeneration")).longValue());
        assertEquals(EtlWatermarkStore.hash(EtlWatermarkStore.cursor(
                        Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(20L))), second.get("cursorHash"));
    }

    @Test
    void staleGenerationOrHashIsAConflict() {
        Map<String, Object> first = store.advance("flow-1", "version-1", "source", EtlWatermarkStore.hash("seed"), 0L,
                "run-1", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L));
        String hash = (String) first.get("cursorHash");
        assertCode("ETL_WATERMARK_CONFLICT", 409, () -> store.advance("flow-1", "version-1", "source", hash, 1L,
                "run-2", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(20L)));
        assertCode("ETL_WATERMARK_CONFLICT", 409, () -> store.advance("flow-1", "version-1", "source",
                EtlWatermarkStore.hash("other"), 2L, "run-2", 2L, Arrays.asList("id"), Arrays.asList("INT64"),
                Arrays.asList(20L)));
    }

    @Test
    void nonIncreasingCursorIsRejectedAndExactReplayIsIdempotent() {
        Map<String, Object> first = store.advance("flow-1", "version-1", "source", EtlWatermarkStore.hash("seed"), 0L,
                "run-1", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L));
        String hash = (String) first.get("cursorHash");
        Map<String, Object> replay = store.advance("flow-1", "version-1", "source", hash, 2L, "run-1", 2L,
                Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(10L));
        assertEquals(2L, ((Number) replay.get("committedGeneration")).longValue());
        assertCode("ETL_WATERMARK_STALE", 409, () -> store.advance("flow-1", "version-1", "source", hash, 2L,
                "run-2", 3L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(5L)));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_watermark", Long.class));
    }

    @Test
    void compositeCursorComparesLexicographically() {
        Map<String, Object> first = store.advance("flow-1", "version-1", "source", EtlWatermarkStore.hash("seed"), 0L,
                "run-1", 1L, Arrays.asList("ts", "id"), Arrays.asList("STRING", "INT64"),
                Arrays.asList("2026-12-11T00:00:00Z", 5L));
        String hash = (String) first.get("cursorHash");
        Map<String, Object> next = store.advance("flow-1", "version-1", "source", hash, 1L, "run-2", 2L,
                Arrays.asList("ts", "id"), Arrays.asList("STRING", "INT64"),
                Arrays.asList("2026-12-11T00:00:00Z", 6L));
        assertEquals(2L, ((Number) next.get("committedGeneration")).longValue());
    }

    @Test
    void decimalRoundTripAndTypedTemporalAndByteOrder() {
        java.math.BigDecimal exact = new java.math.BigDecimal("9007199254740993.10");
        store.advance("flow-1", "version-1", "source", null, 0, "run-1", 2,
                Arrays.asList("id"), Arrays.asList("DECIMAL"), Arrays.asList(exact));
        com.fasterxml.jackson.databind.JsonNode cursor = (com.fasterxml.jackson.databind.JsonNode)
                store.load("flow-1", "version-1", "source").get("cursor");
        assertEquals(exact, cursor.at("/values/0").decimalValue());
        for (String[] pair : new String[][] {
                {"INSTANT", "2026-01-02T00:00:00Z", "2026-01-02T00:00:00.100Z"},
                {"BINARY", "AA==", "/w=="}, {"BINARY", "AA==", "AAE="},
                {"DECIMAL", "9007199254740993.10", "9007199254740993.11"}}) {
            assertTrue(EtlWatermarkStore.compare(Arrays.asList(pair[2]), Arrays.asList(pair[1]), Arrays.asList(pair[0])) > 0, pair[0]);
            assertTrue(EtlWatermarkStore.compare(Arrays.asList(pair[1]), Arrays.asList(pair[2]), Arrays.asList(pair[0])) < 0, pair[0]);
        }
        assertEquals(0, EtlWatermarkStore.compare(Arrays.asList("2026-01-02T00:00:00Z"),
                Arrays.asList("2026-01-02T00:00:00.000Z"), Arrays.asList("INSTANT")));
    }

    @Test
    void missingExpectedRowOrMismatchedHashCannotResetTheCursor() {
        assertCode("ETL_WATERMARK_CONFLICT", 409, () -> store.advance("f", "v", "n", EtlWatermarkStore.hash("prior"),
                2L, "run-2", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(2L)));
        assertNull(store.load("f", "v", "n"));
        store.advance("f", "v", "n", null, 0L, "run-1", 2L, Arrays.asList("id"), Arrays.asList("INT64"), Arrays.asList(1L));
        String id = EtlWatermarkStore.identity("f", "v", "n");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_watermark WHERE id=?", Integer.class, id));
        assertEquals(1, jdbc.update("UPDATE t_etl_watermark SET cursor_hash=? WHERE id=?", EtlWatermarkStore.hash("other"), id));
        assertCode("ETL_WATERMARK_STALE", 503, () -> store.load("f", "v", "n"));
    }

    @Test
    void identityIsStableAndVersionScoped() {
        assertEquals(EtlWatermarkStore.identity("f", "v", "s"), EtlWatermarkStore.identity("f", "v", "s"));
        assertNotEquals(EtlWatermarkStore.identity("f", "v1", "s"), EtlWatermarkStore.identity("f", "v2", "s"));
    }

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }
}
