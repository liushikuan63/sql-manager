package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Offline tests of evidence encoding only; never opens a JDBC connection. */
class EtlResultSummaryDatabaseSmokeTest {
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 12, 5, 1, 2, 3, 123456789);

    @Test
    void reproducesBareMapperFailureForMysqlDatetimeRepresentation() {
        InvalidDefinitionException failure = assertThrows(InvalidDefinitionException.class,
                () -> new ObjectMapper().writeValueAsBytes(rows(TIME).get("synthetic_table")));
        assertEquals(LocalDateTime.class, failure.getType().getRawClass());
    }

    @Test
    void mysqlDatetimeEvidenceIsDeterministicAndRetainsNanoseconds() throws Exception {
        Map<String, List<Map<String, Object>>> fixture = rows(TIME);
        Map<String, List<Map<String, Object>>> original = rows(TIME);
        ArrayNode evidence = EtlResultSummaryDatabaseSmoke.rowEvidence(fixture);
        assertEquals(evidence, EtlResultSummaryDatabaseSmoke.rowEvidence(fixture));
        assertNotEquals(evidence, EtlResultSummaryDatabaseSmoke.rowEvidence(rows(TIME.plusNanos(1))));
        assertEquals(original, fixture, "Encoding must not rewrite authoritative raw-row comparisons");
        assertEquals(1, evidence.size());
        assertEquals(3, evidence.get(0).size());
        assertEquals("synthetic_table", evidence.get(0).get("table").textValue());
        assertEquals(1, evidence.get(0).get("rows").intValue());
        assertTrue(evidence.get(0).get("sha256").textValue().matches("[a-f0-9]{64}"));
        assertFalse(evidence.toString().contains("2026-12-05"), "No raw temporal values in the receipt");
    }

    @Test
    void sqlTimestampEvidenceRetainsSubmillisecondPrecision() throws Exception {
        Timestamp first = Timestamp.valueOf(TIME);
        Timestamp nextNano = Timestamp.valueOf(TIME.plusNanos(1));
        assertEquals(first.getTime(), nextNano.getTime(), "Negative control differs below millisecond precision");
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(first)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(nextNano)));
        assertEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(first)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(Timestamp.valueOf(TIME))));
    }

    @Test
    void sqlTimestampEvidenceRetainsNegativeEpochNanoseconds() throws Exception {
        java.time.Instant instant = java.time.Instant.ofEpochSecond(-1, 999999998);
        Timestamp first = Timestamp.from(instant);
        Timestamp nextNano = Timestamp.from(instant.plusNanos(1));
        assertEquals(first.getTime(), nextNano.getTime());
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(first)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(nextNano)));
    }

    @Test
    void temporalTypesTextAndExactLargeIntegersDoNotCollapse() throws Exception {
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(TIME)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(Timestamp.valueOf(TIME))));
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(TIME)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(TIME.toString())));
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(9007199254740992L)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows(9007199254740993L)));
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(9007199254740993L)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows("9007199254740993")));
    }

    @Test
    void unknownValueTypesStillFailInsteadOfBeingOmittedOrStringified() {
        assertThrows(InvalidDefinitionException.class,
                () -> EtlResultSummaryDatabaseSmoke.rowEvidence(rows(new Object())));
    }

    @Test
    void nullEmptyAndMultipleRowsRemainObservable() throws Exception {
        assertNotEquals(EtlResultSummaryDatabaseSmoke.rowEvidence(rows(null)),
                EtlResultSummaryDatabaseSmoke.rowEvidence(rows("")));
        Map<String, List<Map<String, Object>>> empty = Collections.singletonMap("synthetic_table", Collections.emptyList());
        assertEquals(0, EtlResultSummaryDatabaseSmoke.rowEvidence(empty).get(0).get("rows").intValue());
        List<Map<String, Object>> two = new ArrayList<>(rows(TIME).get("synthetic_table"));
        two.add(rows(TIME.plusNanos(1)).get("synthetic_table").get(0));
        assertEquals(2, EtlResultSummaryDatabaseSmoke.rowEvidence(Collections.singletonMap("synthetic_table", two))
                .get(0).get("rows").intValue());
    }

    private static Map<String, List<Map<String, Object>>> rows(Object value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "synthetic");
        row.put("create_time", value);
        return Collections.singletonMap("synthetic_table", Collections.singletonList(row));
    }
}
