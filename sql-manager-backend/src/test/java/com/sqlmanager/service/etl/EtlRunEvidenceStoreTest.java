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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EXP-16A A6/A7: append-only evidence with an idempotent replay and a conflict on any other value. */
class EtlRunEvidenceStoreTest {
    private static final String RUN = "30000000-0000-0000-0000-000000000001";
    private static final String HASH = repeat('a', 64);
    private static final String TARGET = repeat('b', 64);
    private static final String OBSERVATION =
            "{\"count\":2,\"pkDigest\":\"" + repeat('c', 64) + "\",\"pkDigestAlgo\":\"SHA-256\","
                    + "\"sampledAt\":\"2026-12-11T00:00:00Z\",\"elapsedMillis\":3}";

    private JdbcTemplate jdbc;
    private EtlRunEvidenceStore store;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:evidence-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlRunEvidenceStore(jdbc, new DataSourceTransactionManager(dataSource), new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void theSameIdempotencyKeyReplaysAndAKeyWithDifferentRequestConflicts() {
        Map<String, Object> first = store.observe(7L, "key-1", RUN, 1L, HASH, TARGET,
                "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        Map<String, Object> replay = store.observe(7L, "key-1", RUN, 1L, HASH, TARGET,
                "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        assertEquals(first.get("observationHash"), replay.get("observationHash"));
        assertCode("ETL_IDEMPOTENCY_CONFLICT", 409, () -> store.observe(7L, "key-1", RUN, 1L,
                HASH, TARGET, "RECHECK", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertEquals(1, store.list(RUN).size());
    }

    @Test
    void recordsBaselineAndRecheckEvidenceWithAnIdempotencyKey() {
        store.observe(7L, "key-1", RUN, 1L, HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        store.observe(7L, "key-2", RUN, 1L, HASH, TARGET, "RECHECK", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        List<Map<String, Object>> rows = store.list(RUN);
        assertEquals(2, rows.size());
        assertEquals("BASELINE", rows.get(0).get("phase"));
        assertEquals("RECHECK", rows.get(1).get("phase"));
        assertEquals("OBSERVED", rows.get(0).get("verdictClass"));
        assertEquals(2, ((com.fasterxml.jackson.databind.JsonNode) rows.get(0).get("observation")).path("count").asInt());
        assertEquals(TARGET, rows.get(0).get("targetKey"));
    }

    @Test
    void theSameObservationForTheSameKeyIsIdempotent() {
        Map<String, Object> first = store.observe(7L, "key-3", RUN, 1L, HASH, TARGET,
                "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        Map<String, Object> replay = store.observe(7L, "key-3", RUN, 1L, HASH, TARGET,
                "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        assertEquals(first.get("observationHash"), replay.get("observationHash"));
        assertTrue(String.valueOf(first.get("id")).length() > 0);
        assertEquals(first.get("id"), replay.get("id"));
        assertEquals("OBSERVED", store.list(RUN).get(0).get("verdictClass"));
    }

    @Test
    void aDifferentObservationForTheSameKeyIsAConflict() {
        store.observe(7L, "key-4", RUN, 1L, HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION);
        String other = OBSERVATION.replace("\"count\":2", "\"count\":3");
        assertCode("ETL_EVIDENCE_CONFLICT", 409, () -> store.observe(7L, "key-5", RUN, 1L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", other));
        assertEquals(1, store.list(RUN).size());
    }

    @Test
    void invalidPayloadsAreRejectedBeforeAnySql() {
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.observe(7L, "id-1", RUN, 0L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.observe(7L, "id-2", RUN, 1L,
                "not-a-hash", TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.observe(7L, "id-3", RUN, 1L,
                HASH, TARGET, "MIDDLE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.observe(7L, "id-4", RUN, 1L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", "{\"url\":\"jdbc:postgresql://private\"}"));
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> store.observe(7L, "id-5", RUN, 1L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", "{\"pad\":\"" + repeat('x', 9000) + "\"}"));
    }

    @Test
    void aMissingTableIsReportedAsUnavailable() {
        jdbc.execute("DROP TABLE t_etl_run_evidence");
        assertCode("ETL_EVIDENCE_UNAVAILABLE", 503, () -> store.observe(7L, "id-6", RUN, 1L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertCode("ETL_IDEMPOTENCY_KEY_REQUIRED", 400, () -> store.observe(7L, "bad key", RUN, 1L,
                HASH, TARGET, "BASELINE", "COUNT_PK_DIGEST", "OBSERVED", OBSERVATION));
        assertCode("ETL_EVIDENCE_UNAVAILABLE", 503, () -> store.list(RUN));
    }

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }

    private static String repeat(char value, int count) {
        StringBuilder text = new StringBuilder(count);
        for (int index = 0; index < count; index++) text.append(value);
        return text.toString();
    }
}
