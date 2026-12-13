package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtlResultSummaryTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void projectsOnlySevenFieldsAndCanonicalizesIntegralTypesAndOrder() throws Exception {
        ObjectNode full = valid().put("protocolVersion", 1).put("type", "RESULT").put("runId", "not-retained")
                .put("generation", 2).put("snapshotHash", "not-retained").put("nonce", "not-retained").put("seq", 1);
        ObjectNode summary = EtlResultSummary.fromFrame(full);
        assertEquals(7, summary.size());
        assertEquals(valid(), json.readTree(summary.toString()));
        Iterator<String> names = summary.fieldNames();
        for (String expected : Arrays.asList("status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis")) {
            assertEquals(expected, names.next());
        }
        assertFalse(names.hasNext());
        assertTrue(summary.get("readRows").isLong());
        full.put("readRows", 99);
        assertEquals(7L, summary.path("readRows").longValue());

        ObjectNode reordered = json.createObjectNode().put("elapsedMillis", BigInteger.valueOf(11)).put("valueBytes", 32)
                .put("batchedRows", 5).put("readRows", 7).put("targetState", "COMMITTED").put("code", "NONE").put("status", "SUCCEEDED");
        assertEquals(summary, EtlResultSummary.normalize(reordered));
    }

    @Test
    void nonStartedDoesNotInventAZeroCounterRestrictionAndLargeLongsStayExact() {
        ObjectNode summary = valid().put("status", "FAILED").put("code", "INVALID_CONNECTION").put("targetState", "NOT_STARTED")
                .put("readRows", Long.MAX_VALUE).put("batchedRows", 9007199254740993L).put("valueBytes", Long.MAX_VALUE);
        assertEquals(9007199254740993L, EtlResultSummary.normalize(summary).path("batchedRows").longValue());
        assertEquals(Long.MAX_VALUE, EtlResultSummary.read(summary.toString()).path("readRows").longValue());
    }

    @Test
    void rejectsEveryMissingFieldNullAndNonObject() {
        List<String> fields = Arrays.asList("status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis");
        for (String field : fields) {
            ObjectNode missing = valid(); missing.remove(field);
            invalid(missing);
            invalid(valid().putNull(field));
        }
        invalid(null);
        invalid(json.createArrayNode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"password", "url", "nonce", "seq", "generation", "runId", "snapshotHash", "error", "rawRows", "committedRows"})
    void rejectsAnyExtraOrSensitiveField(String field) { invalid(valid().put(field, "must-not-be-persisted")); }

    @Test
    void rejectsUnsafeStatusCodePairsAndAllInvalidCounters() throws Exception {
        for (ObjectNode value : Arrays.asList(valid().put("code", "WRITE_FAILED"), valid().put("targetState", "UNKNOWN"),
                valid().put("status", "FAILED"), valid().put("code", "raw driver diagnostic"), valid().put("status", "UNKNOWN"),
                valid().put("status", "COMMIT_OUTCOME_UNKNOWN").put("code", "NONE").put("targetState", "UNKNOWN"))) {
            invalid(value);
        }
        for (String field : Arrays.asList("readRows", "batchedRows", "valueBytes", "elapsedMillis")) {
            invalid(valid().put(field, -1L));
            invalid(valid().put(field, "7"));
            invalid(valid().put(field, 7.0));
            invalid(valid().put(field, BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));
        }
        invalid(valid().put("batchedRows", 8));
    }

    @Test
    void persistedReadRejectsDuplicatesMultipleRootsAndOversizedJsonWithOnlySafeError() {
        String valid = valid().toString();
        for (String encoded : Arrays.asList((String) null, "{", "[]", "{}", valid + " {}",
                valid.replace("\"status\":", "\"status\":\"FAILED\",\"status\":"),
                valid.substring(0, valid.length() - 1) + ",\"extra\":true}", spaces(2049),
                "{\"status\":\"" + repeatChinese(800) + "\"}")) {
            EtlFlowException failure = assertThrows(EtlFlowException.class, () -> EtlResultSummary.read(encoded));
            assertEquals("ETL_RESULT_SUMMARY_CORRUPT", failure.getCode());
            assertEquals(503, failure.getStatus());
            assertNull(failure.getCause());
        }
    }

    @Test
    void partiallyCommittedIsOnlyLegalAsAFailedRunWithSevenFields() {
        ObjectNode partial = valid().put("status", "FAILED").put("code", "WRITE_FAILED").put("targetState", "PARTIALLY_COMMITTED");
        ObjectNode normalized = EtlResultSummary.normalize(partial.deepCopy());
        assertEquals(7, normalized.size());
        assertEquals("PARTIALLY_COMMITTED", normalized.path("targetState").asText());
        assertEquals("WRITE_FAILED", normalized.path("code").asText());
        invalid(partial.deepCopy().put("status", "SUCCEEDED").put("code", "NONE"));
        invalid(partial.deepCopy().put("status", "CANCELLED"));
        invalid(partial.deepCopy().put("targetState", "COMMITTED"));
    }

    private ObjectNode valid() {
        return json.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE").put("targetState", "COMMITTED")
                .put("readRows", 7).put("batchedRows", 5).put("valueBytes", 32).put("elapsedMillis", 11);
    }
    private static void invalid(JsonNode node) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> EtlResultSummary.normalize(node));
        assertEquals("ETL_INVALID_RESULT_SUMMARY", failure.getCode());
        assertEquals(422, failure.getStatus());
        assertNull(failure.getCause());
    }
    private static String spaces(int count) { char[] text = new char[count]; Arrays.fill(text, ' '); return new String(text); }
    private static String repeatChinese(int count) { char[] text = new char[count]; Arrays.fill(text, '中'); return new String(text); }
}
