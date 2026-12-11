package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtlRunSessionTest {
    private static final String RUN = EtlWorkerProtocolTest.frame(1).path("runId").asText();
    private static final String HASH = EtlWorkerProtocolTest.frame(1).path("snapshotHash").asText();
    private static final String NONCE = EtlWorkerProtocolTest.frame(1).path("nonce").asText();
    private final AtomicReference<String> status = new AtomicReference<>("STARTING");
    private EtlFlowStore store;
    private EtlAdmissionGuard admission;
    private RuntimeExecutionGate gate;
    private EtlRunSession session;

    @BeforeEach void setup() {
        store = mock(EtlFlowStore.class);
        admission = mock(EtlAdmissionGuard.class);
        gate = TestExecutionGate.ready();
        when(store.getRun(RUN)).thenAnswer(call -> run());
        when(store.checkExecutionLease(eq(RUN), eq(2L), eq(HASH))).thenAnswer(call -> run());
        when(store.transitionRun(eq(RUN), eq(2L), anyString(), anyString(), any())).thenAnswer(call -> {
            String before = call.getArgument(2);
            String after = call.getArgument(3);
            if (!status.compareAndSet(before, after)) throw new EtlFlowException("ETL_STATE_CONFLICT", 409);
            return run();
        });
        session = new EtlRunSession(store, admission, gate, RUN, 2L, HASH, NONCE);
    }

    @Test
    void fileOutputConfirmsArtifactBeforeSuccessAndRequiresMatchingResultRows() throws Exception {
        ObjectNode snapshot = EtlFileOutputTestSupport.snapshot();
        String hash = EtlFileOutputTestSupport.hash(snapshot);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        ObjectNode artifact = EtlFileOutputTestSupport.descriptor(snapshot);
        when(artifacts.confirm(snapshot, RUN, 2L, hash, artifact)).thenReturn(artifact);
        when(store.getRun(RUN)).thenAnswer(call -> {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", RUN); run.put("executionGeneration", 2L); run.put("snapshotHash", hash); run.put("status", status.get());
            return run;
        });
        when(store.checkExecutionLease(eq(RUN), eq(2L), eq(hash))).thenAnswer(call -> {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", RUN); run.put("executionGeneration", 2L); run.put("snapshotHash", hash); run.put("status", status.get());
            return run;
        });
        EtlRunSession fileSession = new EtlRunSession(store, admission, gate, RUN, 2L, hash, NONCE, snapshot, artifacts);
        ByteArrayOutputStream ack = new ByteArrayOutputStream();
        fileSession.exchange(input(fileEvent(1, "MAY_WRITE", hash), fileEvent(2, "BEFORE_COMMIT", hash), fileEvent(3, "MAY_WRITE", hash),
                fileEvent(4, "AFTER_COMMIT", hash).set("artifact", artifact),
                fileEvent(5, "RESULT", hash).put("status", "SUCCEEDED").put("code", "NONE").put("targetState", "COMMITTED")
                        .put("readRows", 1).put("batchedRows", 1).put("valueBytes", 8).put("elapsedMillis", 2)), ack);
        assertEquals("SUCCEEDED", status.get());
        verify(artifacts).confirm(snapshot, RUN, 2L, hash, artifact);
        verify(store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
    }

    @Test void permitPersistenceFailureDeniesMAY_WRITEWithoutWritingAckBytes() throws Exception {
        when(store.getRun(RUN)).thenReturn(run());
        EtlFlowException persistence = new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        doThrow(persistence).when(store).recordWritePermit(RUN, 2L);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE")), output));
        assertTrue(output.toString("UTF-8").contains("\"decision\":\"ADMISSION_DENIED\""));
        assertFalse(output.toString("UTF-8").contains("\"decision\":\"ACKNOWLEDGED\""));
        verify(store).recordWritePermit(RUN, 2L);
    }

    @Test void permitIsDurablyRecordedBeforeMayWriteAckBytes() throws Exception {
        List<String> events = new ArrayList<>();
        doAnswer(call -> { events.add("permit"); return null; }).when(store).recordWritePermit(RUN, 2L);
        EventOutput output = new EventOutput(events);
        session.exchange(input(event(1, "MAY_WRITE"), result(2, "FAILED", "ADMISSION_DENIED", "NOT_STARTED")), output);
        assertEquals("permit", events.get(0));
        assertTrue(events.get(1).contains("\"decision\":\"ACKNOWLEDGED\""));
    }

    @Test void commitRequiresDurableIntentAndAnotherLeaseCheckBeforeSuccess() throws Exception {
        ByteArrayOutputStream ack = new ByteArrayOutputStream();
        session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                event(4, "AFTER_COMMIT"), result(5, "SUCCEEDED", "NONE", "COMMITTED")), ack);
        assertEquals("SUCCEEDED", status.get());
        verify(store, times(3)).checkExecutionLease(RUN, 2L, HASH);
        org.mockito.InOrder ordered = inOrder(store);
        ordered.verify(store).transitionRun(RUN, 2L, "STARTING", "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
        ordered.verify(store).transitionRun(RUN, 2L, "RUNNING", "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
        ordered.verify(store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
        assertEquals(5, ack.toString("UTF-8").split("\n").length);
        verify(store, times(2)).recordWritePermit(RUN, 2L);
    }

    @Test
    void resultSummaryIsRecordedBeforeResultAckBytes() throws Exception {
        List<String> events = new ArrayList<>();
        doAnswer(call -> { events.add("summary"); return null; }).when(store)
                .recordResultSummary(eq(RUN), eq(2L), eq(HASH), any());
        EventOutput output = new EventOutput(events);
        session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                event(4, "AFTER_COMMIT"), result(5, "SUCCEEDED", "NONE", "COMMITTED")), output);
        assertEquals("summary", events.get(events.size() - 2));
        assertTrue(events.get(events.size() - 1).contains("\"seq\":5"));
        verify(store).recordResultSummary(eq(RUN), eq(2L), eq(HASH), any());
    }

    @Test void negotiatedResultPersistsSummaryAndDiagnosticsTogetherBeforeAck() throws Exception {
        ObjectNode result = selectDiagnostics();
        List<String> events = new ArrayList<>();
        doAnswer(call -> {
            com.fasterxml.jackson.databind.JsonNode observed = call.getArgument(4);
            assertEquals("real_map", observed.at("/nodes/0/nodeId").textValue());
            assertEquals(0L, observed.at("/nodes/0/input").longValue());
            assertEquals(1, observed.path("version").intValue());
            events.add("observation"); return null;
        }).when(store).recordResultObservation(eq(RUN), eq(2L), eq(result.path("snapshotHash").asText()), any(), any());
        EventOutput output = new EventOutput(events);
        session.exchange(input(result), output);
        assertEquals("observation", events.get(0));
        assertEquals(1, output.acks.size()); assertTrue(output.acks.get(0).contains("\"seq\":1"));
        verify(store, never()).recordResultSummary(anyString(), anyLong(), anyString(), any());
    }

    @Test void diagnosticsPersistenceFailureSuppressesAllResultAckBytesAndKeepsDurableStatus() throws Exception {
        ObjectNode result = selectDiagnostics();
        EtlFlowException failure = new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        doThrow(failure).when(store).recordResultObservation(eq(RUN), eq(2L), eq(result.path("snapshotHash").asText()), any(), any());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertSame(failure, assertThrows(EtlFlowException.class, () -> session.exchange(input(result), output)));
        assertEquals(0, output.size()); assertEquals("FAILED", status.get());
        session.interrupted(); assertEquals("FAILED", status.get());
    }

    private ObjectNode selectDiagnostics() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        ObjectNode snapshot = json.createObjectNode();
        snapshot.putObject("definition").putArray("nodes").addObject().put("id", "real_map").put("kind", "MAP");
        snapshot.putObject("plan").putObject("budgets").put("maxRows", 10);
        String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
        when(store.getRun(RUN)).thenAnswer(call -> { Map<String, Object> current = run(); current.put("snapshotHash", hash); return current; });
        session = new EtlRunSession(store, admission, gate, RUN, 2L, hash, NONCE);
        session.enableDiagnostics(snapshot);
        ObjectNode result = fileEvent(1, "RESULT", hash).put("status", "FAILED").put("code", "INVALID_CONNECTION")
                .put("targetState", "NOT_STARTED").put("readRows", 0).put("batchedRows", 0).put("valueBytes", 0).put("elapsedMillis", 2);
        ObjectNode data = result.putObject("diagnostics").put("version", 1).put("eventsTruncated", false);
        data.putArray("nodes").addObject().put("nodeId", "real_map").put("kind", "MAP").put("input", 0).put("output", 0)
                .put("dropped", 0).put("rejected", 0).putNull("error");
        data.putArray("events"); return result;
    }

    @Test
    void resultSummaryFailureSuppressesResultAckWithoutDowngradingDurableStatus() {
        EtlFlowException failure = new EtlFlowException("ETL_STORE_UNAVAILABLE", 503);
        doThrow(failure).when(store).recordResultSummary(eq(RUN), eq(2L), eq(HASH), any());
        EventOutput output = new EventOutput(new ArrayList<>());
        assertSame(failure, assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                        event(4, "AFTER_COMMIT"), result(5, "SUCCEEDED", "NONE", "COMMITTED")), output)));
        assertEquals("SUCCEEDED", status.get());
        assertEquals(4, output.acks.size());
        assertFalse(output.acks.get(output.acks.size() - 1).contains("\"seq\":5"));
    }

    @Test void disconnectBeforeAnyPermitIsNotCalledRollbackConfirmation() {
        assertThrows(IOException.class, () -> session.exchange(input(), new ByteArrayOutputStream()));
        session.interrupted();
        assertEquals("FAILED", status.get());
        verify(store).transitionRun(RUN, 2L, "STARTING", "FAILED", EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        verify(store, never()).checkExecutionLease(anyString(), anyLong(), anyString());
    }

    @Test void disconnectAfterPermitKeepsAnUnknownOutcomeRatherThanInventingRollback() {
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE")), new ByteArrayOutputStream()));
        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", status.get());
        verify(store).transitionRun(RUN, 2L, "RUNNING", "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
    }

    @Test void lostCommitIntentAckNeverReleasesTheReservation() {
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT")), new FailingOutput(2)));
        assertEquals("COMMITTING", status.get());
        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", status.get());
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), anyString(), eq(EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED));
    }

    @Test void lostPostCommitAckCannotUndoAnAlreadyDurableCommitConfirmation() {
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"),
                event(3, "MAY_WRITE"), event(4, "AFTER_COMMIT")), new FailingOutput(4)));
        assertEquals("SUCCEEDED", status.get());
        session.interrupted();
        assertEquals("SUCCEEDED", status.get());
    }

    @Test void firstPermitAckLossIsConservativelyUnknown() {
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE")), new FailingOutput(1)));
        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", status.get());
    }

    @Test void cancellationBeforeAnyConnectionUsesExplicitNotStartedEvidence() throws Exception {
        status.set("CANCEL_REQUESTED");
        ByteArrayOutputStream acks = new ByteArrayOutputStream();
        session.exchange(input(event(1, "MAY_WRITE"), result(2, "FAILED", "CANCELLED", "NOT_STARTED")), acks);
        assertTrue(acks.toString("UTF-8").contains("\"decision\":\"CANCELLED\""));
        assertEquals("CANCELLED", status.get());
        verify(store).transitionRun(RUN, 2L, "CANCEL_REQUESTED", "CANCELLED", EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
    }

    @Test void preCommitCancellationIsRejectedThenRequiresRealRollbackEvidence() throws Exception {
        FailingOutput output = new FailingOutput(0) {
            @Override public void flush() {
                if (frames == 1) status.set("CANCEL_REQUESTED");
            }
        };
        session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "AFTER_ROLLBACK"),
                result(4, "FAILED", "COMMIT_REJECTED", "ROLLED_BACK")), output);
        assertTrue(output.bytes.toString("UTF-8").contains("\"decision\":\"REJECTED\""));
        assertEquals("CANCELLED", status.get());
        verify(store).transitionRun(RUN, 2L, "CANCEL_REQUESTED", "CANCELLED", EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), eq("COMMITTING"), any());
    }

    @Test void contradictoryNotStartedResultAfterCommitIntentCannotUnlock() {
        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"),
                result(3, "FAILED", "INVALID_CONNECTION", "NOT_STARTED")), new ByteArrayOutputStream()));
        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", status.get());
    }

    @Test void staleGenerationIsNeverAcknowledgedOrRewritten() {
        Map<String, Object> wrong = run();
        wrong.put("executionGeneration", 3L);
        when(store.getRun(RUN)).thenReturn(wrong);
        ByteArrayOutputStream acks = new ByteArrayOutputStream();
        assertThrows(EtlFlowException.class, () -> session.exchange(input(event(1, "MAY_WRITE")), acks));
        assertThrows(EtlFlowException.class, session::interrupted);
        assertEquals(0, acks.size());
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), anyString(), any());
    }

    @Test void deniedLeaseCannotBecomeAnAcknowledgedWrite() throws Exception {
        when(store.checkExecutionLease(RUN, 2L, HASH)).thenThrow(new EtlFlowException("ETL_STATE_CONFLICT", 409));
        ByteArrayOutputStream acks = new ByteArrayOutputStream();
        session.exchange(input(event(1, "MAY_WRITE"), result(2, "FAILED", "ADMISSION_DENIED", "NOT_STARTED")), acks);
        assertTrue(acks.toString("UTF-8").contains("\"decision\":\"ADMISSION_DENIED\""));
        assertEquals("FAILED", status.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "executionGeneration", "snapshotHash"})
    void rollbackConflictCannotReleaseAnotherFencedExecution(String changedField) throws Exception {
        doAnswer(call -> {
            status.set("CANCEL_REQUESTED");
            Map<String, Object> changed = run();
            changed.put(changedField, "executionGeneration".equals(changedField) ? 3L : "different-execution");
            when(store.getRun(RUN)).thenReturn(changed);
            throw new EtlFlowException("ETL_STATE_CONFLICT", 409);
        }).when(store).transitionRun(RUN, 2L, "RUNNING", "FAILED",
                EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
        ByteArrayOutputStream acks = new ByteArrayOutputStream();
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "AFTER_ROLLBACK")), acks));
        assertEquals("ETL_EXECUTION_LEASE_LOST", failure.getCode());
        assertEquals(1, acks.toString("UTF-8").split("\n").length);
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), eq("CANCELLED"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", "FAILED", "CANCELLED"})
    void rollbackConflictDoesNotRetryForAnyOtherState(String nextStatus) throws Exception {
        EtlFlowException conflict = new EtlFlowException("ETL_STATE_CONFLICT", 409);
        doAnswer(call -> {
            status.set(nextStatus);
            throw conflict;
        }).when(store).transitionRun(RUN, 2L, "RUNNING", "FAILED",
                EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
        ByteArrayOutputStream acks = new ByteArrayOutputStream();
        assertSame(conflict, assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "AFTER_ROLLBACK")), acks)));
        assertEquals(1, acks.toString("UTF-8").split("\n").length);
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), eq("CANCELLED"), any());
    }

    @Test
    void rollbackPersistenceFailureIsNotRetriedAsCancellation() {
        EtlFlowException failure = new EtlFlowException("ETL_STORAGE_UNAVAILABLE", 503);
        doAnswer(call -> {
            status.set("CANCEL_REQUESTED");
            throw failure;
        }).when(store).transitionRun(RUN, 2L, "RUNNING", "FAILED",
                EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
        assertSame(failure, assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "AFTER_ROLLBACK")), new ByteArrayOutputStream())));
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), eq("CANCELLED"), any());
    }

    private Map<String, Object> run() {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN); run.put("executionGeneration", 2L); run.put("snapshotHash", HASH); run.put("status", status.get());
        return run;
    }
    private static ObjectNode event(int seq, String type) { return EtlWorkerProtocolTest.frame(seq).put("type", type); }
    private static ObjectNode fileEvent(int seq, String type, String hash) {
        return EtlWorkerProtocolTest.frame(seq).put("type", type).put("snapshotHash", hash);
    }
    private static ObjectNode result(int seq, String state, String code, String target) {
        return event(seq, "RESULT").put("status", state).put("code", code).put("targetState", target)
                .put("readRows", 1).put("batchedRows", 1).put("valueBytes", 8).put("elapsedMillis", 2);
    }
    private static ByteArrayInputStream input(ObjectNode... frames) {
        StringBuilder text = new StringBuilder();
        for (ObjectNode frame : frames) text.append(frame).append('\n');
        return new ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static class EventOutput extends OutputStream {
        final List<String> events;
        final List<String> acks = new ArrayList<>();
        EventOutput(List<String> events) { this.events = events; }
        @Override public void write(int value) { }
        @Override public void write(byte[] value, int offset, int count) {
            String ack = new String(value, offset, count, StandardCharsets.UTF_8);
            events.add(ack);
            acks.add(ack);
        }
    }

    private static class FailingOutput extends OutputStream {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int failAt;
        int frames;
        FailingOutput(int failAt) { this.failAt = failAt; }
        @Override public void write(int value) { bytes.write(value); }
        @Override public void write(byte[] value, int offset, int count) throws IOException {
            if (++frames == failAt) throw new IOException("simulated-lost-ack");
            bytes.write(value, offset, count);
        }
    }
}
