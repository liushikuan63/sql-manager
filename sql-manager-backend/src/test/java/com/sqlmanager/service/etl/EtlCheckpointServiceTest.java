package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** EXP-13C C1-C6: the read-only checkpoint view of the 13A watermark ledger. */
class EtlCheckpointServiceTest {
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String RUN = "30000000-0000-0000-0000-000000000001";
    private static final String NODE = "read";

    private final EtlWatermarkStore watermarks = mock(EtlWatermarkStore.class);
    private final EtlFlowStore store = mock(EtlFlowStore.class);
    private final EtlRunService runs = mock(EtlRunService.class);
    private final EtlCheckpointService service = new EtlCheckpointService(watermarks, store, runs);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void flowCheckpointReturnsTheExactLedgerView() throws Exception {
        when(watermarks.load(FLOW, VERSION, NODE)).thenReturn(row());
        ObjectNode view = service.flowCheckpoint(FLOW, VERSION, NODE);
        assertEquals(1, view.path("stateVersion").asInt());
        assertEquals("id", view.path("cursor").path("cols").get(0).asText());
        assertEquals("42", view.path("cursor").path("values").get(0).asText());
        assertEquals(7L, view.path("committedGeneration").asLong());
        assertEquals(RUN, view.path("committedRunId").asText());
        assertEquals("2026-12-11T00:00:00Z", view.path("committedAt").asText());
        assertTrue(view.path("cursorHash").asText().matches("[0-9a-f]{64}"));
    }

    @Test
    void absentRowIsNotFound() {
        when(watermarks.load(FLOW, VERSION, NODE)).thenReturn(null);
        assertCode("ETL_CHECKPOINT_ABSENT", 404, () -> service.flowCheckpoint(FLOW, VERSION, NODE));
    }

    @Test
    void ledgerFailureIsUnavailable() {
        when(watermarks.load(FLOW, VERSION, NODE)).thenThrow(new EtlFlowException("ETL_WATERMARK_STALE", 503));
        assertCode("ETL_CHECKPOINT_UNAVAILABLE", 503, () -> service.flowCheckpoint(FLOW, VERSION, NODE));
    }

    @Test
    void aCursorHashThatDoesNotMatchItsJsonIsCorruption() {
        Map<String, Object> corrupt = row();
        corrupt.put("cursorHash", repeat('0', 64));
        when(watermarks.load(FLOW, VERSION, NODE)).thenReturn(corrupt);
        assertCode("ETL_CHECKPOINT_CORRUPT", 503, () -> service.flowCheckpoint(FLOW, VERSION, NODE));
    }

    @Test
    void invalidIdentifiersAreRejectedBeforeTheLedgerIsTouched() {
        assertCode("ETL_INVALID_ARGUMENT", 422, () -> service.flowCheckpoint("bad id", VERSION, NODE));
        assertCode("ETL_INVALID_ARGUMENT", 422, () -> service.flowCheckpoint(FLOW, VERSION, "bad\u0000node"));
    }

    @Test
    void runViewSeparatesTheLoadedCursorFromThisRunsCommittedCursor() throws Exception {
        when(store.getRun(RUN)).thenReturn(run());
        when(runs.loadedWatermark(RUN)).thenReturn(row());
        when(store.getVersion(FLOW, VERSION)).thenReturn(version(true));
        when(watermarks.load(FLOW, VERSION, NODE)).thenReturn(row());
        ObjectNode view = service.runCheckpoint(RUN);
        assertEquals(RUN, view.path("loaded").path("committedRunId").asText());
        assertTrue(view.path("watermark").asBoolean());
        assertEquals(7L, view.path("committed").path("committedGeneration").asLong());
        assertEquals(repeat('a', 64), view.path("snapshotHash").asText());
    }

    @Test
    void aCursorAdvancedByAnotherRunIsNeverReportedAsThisRunsCheckpoint() throws Exception {
        Map<String, Object> other = row();
        other.put("committedRunId", "30000000-0000-0000-0000-000000000099");
        when(store.getRun(RUN)).thenReturn(run());
        when(runs.loadedWatermark(RUN)).thenReturn(null);
        when(store.getVersion(FLOW, VERSION)).thenReturn(version(true));
        when(watermarks.load(FLOW, VERSION, NODE)).thenReturn(other);
        ObjectNode view = service.runCheckpoint(RUN);
        assertTrue(view.path("loaded").isNull());
        assertTrue(view.path("committed").isNull());
        assertTrue(view.path("watermark").asBoolean());
    }

    @Test
    void aFlowWithoutAWatermarkHasNoRunCheckpoint() throws Exception {
        when(store.getRun(RUN)).thenReturn(run());
        when(runs.loadedWatermark(RUN)).thenReturn(null);
        when(store.getVersion(FLOW, VERSION)).thenReturn(version(false));
        ObjectNode view = service.runCheckpoint(RUN);
        assertTrue(view.path("loaded").isNull());
        assertTrue(view.path("committed").isNull());
        assertFalse(view.path("watermark").asBoolean());
        assertNull(view.get("cursor"));
    }

    private Map<String, Object> row() {
        String cursorJson = EtlWatermarkStore.cursor(java.util.Collections.singletonList("id"),
                java.util.Collections.singletonList("INT64"), java.util.Collections.singletonList("42"));
        Map<String, Object> row = new LinkedHashMap<>();
        try {
            row.put("cursor", json.readTree(cursorJson));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
        row.put("cursorJson", cursorJson);
        row.put("cursorHash", EtlWatermarkStore.hash(cursorJson));
        row.put("committedGeneration", 7L);
        row.put("committedRunId", RUN);
        row.put("committedAt", "2026-12-11T00:00:00Z");
        row.put("stateVersion", 1);
        return row;
    }

    private Map<String, Object> run() {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN);
        run.put("flowId", FLOW);
        run.put("versionId", VERSION);
        run.put("status", "SUCCEEDED");
        run.put("snapshotHash", repeat('a', 64));
        return run;
    }

    private Map<String, Object> version(boolean watermark) throws Exception {
        String plan = watermark
                ? "{\"plan\":{\"source\":{\"nodeId\":\"read\",\"watermarkMode\":\"APPEND_ONLY\"}}}"
                : "{\"plan\":{\"source\":{\"nodeId\":\"read\"}}}";
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("snapshot", json.readTree(plan));
        return version;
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
