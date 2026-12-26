package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** EXP-16A: a baseline failure is advisory; an explicit RECHECK failure is surfaced; empty list is 404. */
class EtlRunEvidenceServiceTest {
    private static final String RUN = "30000000-0000-0000-0000-000000000001";
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String HASH = repeat('a', 64);
    private static final String TARGET = repeat('b', 64);

    private final EtlFlowStore store = mock(EtlFlowStore.class);
    private final EtlRunEvidenceStore evidence = mock(EtlRunEvidenceStore.class);
    private final EtlTargetEvidenceAdapter adapter = mock(EtlTargetEvidenceAdapter.class);
    private final EtlRunEvidenceService service = new EtlRunEvidenceService(store, evidence, adapter,
            Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));

    @Test
    void aBaselineFailureIsRecordedAsUnavailableInsteadOfBlockingTheRun() throws Exception {
        when(store.getRun(RUN)).thenReturn(run());
        when(store.getVersion(FLOW, VERSION)).thenReturn(version());
        when(adapter.observe(any(), anyInt())).thenThrow(new EtlFlowException("ETL_EVIDENCE_UNAVAILABLE", 503));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phase", "BASELINE");
        row.put("id", "evidence-row-1");
        when(evidence.observe(eq(0L), anyString(), eq(RUN), eq(7L), eq(HASH), eq(TARGET), eq("BASELINE"),
                eq("COUNT_PK_DIGEST"), eq("UNAVAILABLE"), anyString())).thenReturn(row);
        assertEquals(row, service.observe(0L, "baseline-key", RUN, "BASELINE"));
        verify(evidence).observe(eq(0L), anyString(), eq(RUN), eq(7L), eq(HASH), eq(TARGET), eq("BASELINE"),
                eq("COUNT_PK_DIGEST"), eq("UNAVAILABLE"), anyString());
    }

    @Test
    void recheckNeverSamplesBeforeAnOutcomeIsKnownOrAwaitingReconciliation() throws Exception {
        Map<String, Object> running = run();
        when(store.getRun(RUN)).thenReturn(running);
        when(store.getVersion(FLOW, VERSION)).thenReturn(version());
        for (String status : new String[]{"RUNNING", "COMMITTING"}) {
            running.put("status", status);
            assertCode("ETL_EVIDENCE_INSUFFICIENT", 409, () -> service.observe(7L, "early", RUN, "RECHECK"));
        }
        verify(adapter, never()).observe(any(), anyInt());
    }

    @Test
    void anExplicitRecheckFailureIsSurfacedAndNothingIsWritten() throws Exception {
        Map<String, Object> unknown = run();
        unknown.put("status", "COMMIT_OUTCOME_UNKNOWN");
        when(store.getRun(RUN)).thenReturn(unknown);
        when(store.getVersion(FLOW, VERSION)).thenReturn(version());
        when(adapter.observe(any(), anyInt())).thenThrow(new EtlFlowException("ETL_EVIDENCE_UNAVAILABLE", 503));
        assertCode("ETL_EVIDENCE_UNAVAILABLE", 503, () -> service.observe(7L, "recheck-key", RUN, "RECHECK"));
        verify(evidence, never()).observe(anyLong(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aSuccessfulObservationIsStoredWithItsVerdict() throws Exception {
        when(store.getRun(RUN)).thenReturn(run());
        when(store.getVersion(FLOW, VERSION)).thenReturn(version());
        EtlTargetEvidenceAdapter.Observation observation =
                new EtlTargetEvidenceAdapter.Observation(2L, repeat('c', 64), false, "2026-12-11T00:00:00Z", 4L);
        when(adapter.observe(any(), anyInt())).thenReturn(observation);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phase", "BASELINE");
        row.put("id", "evidence-row-1");
        when(evidence.observe(eq(7L), anyString(), eq(RUN), eq(7L), eq(HASH), eq(TARGET), eq("BASELINE"),
                eq("COUNT_PK_DIGEST"), eq("OBSERVED"), anyString())).thenReturn(row);
        assertEquals(row, service.observe(7L, "baseline-key", RUN, "BASELINE"));
    }

    @Test
    void anEmptyEvidenceListIsNotFound() throws Exception {
        when(evidence.list(RUN)).thenReturn(java.util.Collections.emptyList());
        assertCode("ETL_EVIDENCE_NOT_FOUND", 404, () -> service.list(RUN));
    }

    @Test
    void theEvidenceViewCarriesTheRunHeaderAndRows() throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phase", "BASELINE");
        row.put("id", "evidence-row-1");
        row.put("adapter", "COUNT_PK_DIGEST");
        row.put("verdictClass", "OBSERVED");
        row.put("observation", new ObjectMapper().readTree("{\"count\":2}"));
        row.put("observationHash", repeat('d', 64));
        row.put("createTime", "2026-12-11T00:00:00Z");
        row.put("targetKey", TARGET);
        when(evidence.list(RUN)).thenReturn(java.util.Collections.singletonList(row));
        when(store.getRun(RUN)).thenReturn(run());
        ObjectNode view = service.list(RUN);
        assertEquals(RUN, view.path("runId").asText());
        assertEquals(7L, view.path("generation").asLong());
        assertEquals(1, view.path("rows").size());
        assertEquals("BASELINE", view.path("rows").get(0).path("phase").asText());
        assertEquals(2, view.path("rows").get(0).path("observation").path("count").asInt());
    }

    private Map<String, Object> run() {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN);
        run.put("flowId", FLOW);
        run.put("versionId", VERSION);
        run.put("status", "RUNNING");
        run.put("snapshotHash", HASH);
        run.put("executionGeneration", 7L);
        return run;
    }

    private Map<String, Object> version() throws Exception {
        String snapshot = "{\"plan\":{\"sink\":{\"connectionId\":2,\"dialect\":\"POSTGRESQL\","
                + "\"catalog\":\"TARGET\",\"schema\":\"PUBLIC\",\"table\":\"target_rows\","
                + "\"tableIdentity\":\"" + TARGET + "\",\"primaryKeys\":[\"id\"]},"
                + "\"budgets\":{\"maxRows\":10000}}}";
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("snapshot", new ObjectMapper().readTree(snapshot));
        version.put("snapshotHash", HASH);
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
