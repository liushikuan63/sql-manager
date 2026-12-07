package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtlFileOutputSessionTest {
    private static final String RUN = EtlFileOutputTestSupport.RUN;
    private static final String NONCE = EtlFileOutputTestSupport.NONCE;
    private ObjectNode snapshot;
    private String hash;
    private ObjectNode descriptor;
    private final AtomicReference<String> status = new AtomicReference<>("STARTING");
    private EtlFlowStore store;
    private EtlAdmissionGuard admission;
    private RuntimeExecutionGate gate;
    private EtlArtifactStore artifacts;
    private EtlRunSession session;

    @BeforeEach
    void setup() { setup(EtlFileOutputTestSupport.snapshot()); }

    private void setupFormat(String format) {
        setup(EtlFileOutputTestSupport.snapshot(format));
    }

    private void setup(ObjectNode frozenSnapshot) {
        snapshot = frozenSnapshot;
        hash = EtlFileOutputTestSupport.hash(snapshot);
        descriptor = EtlFileOutputTestSupport.descriptor(snapshot);
        status.set("STARTING");
        store = mock(EtlFlowStore.class);
        admission = mock(EtlAdmissionGuard.class);
        gate = TestExecutionGate.ready();
        artifacts = mock(EtlArtifactStore.class);
        when(store.getRun(RUN)).thenAnswer(call -> run());
        when(store.checkExecutionLease(eq(RUN), eq(2L), eq(hash))).thenAnswer(call -> run());
        when(store.transitionRun(eq(RUN), eq(2L), anyString(), anyString(), any())).thenAnswer(call -> {
            String before = call.getArgument(2);
            String after = call.getArgument(3);
            if (!status.compareAndSet(before, after)) throw new EtlFlowException("ETL_STATE_CONFLICT", 409);
            return run();
        });
        when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor))
                .thenReturn(EtlFileOutputTestSupport.metadata(snapshot));
        session = new EtlRunSession(store, admission, gate, RUN, 2L, hash, NONCE, snapshot, artifacts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void confirmsArtifactBeforeDurableSuccessAndResultSummary(String format) throws Exception {
        setupFormat(format);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();
        doAnswer(call -> {
            assertEquals(4, acknowledgements.toString("UTF-8").split("\\n").length,
                    "RESULT must not be acknowledged before its summary is durable");
            ObjectNode summary = call.getArgument(3);
            assertEquals("SUCCEEDED", summary.path("status").asText());
            assertEquals("COMMITTED", summary.path("targetState").asText());
            assertEquals(1L, summary.path("batchedRows").longValue());
            return null;
        }).when(store).recordResultSummary(eq(RUN), eq(2L), eq(hash), any());

        session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                afterCommit(4), result(5, 1)), acknowledgements);

        assertEquals("SUCCEEDED", status.get());
        InOrder ordered = inOrder(artifacts, store);
        ordered.verify(artifacts).confirm(snapshot, RUN, 2L, hash, descriptor);
        ordered.verify(store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED",
                EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
        ordered.verify(store).recordResultSummary(eq(RUN), eq(2L), eq(hash), any());
        assertEquals(5, acknowledgements.toString("UTF-8").split("\\n").length);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void failedArtifactConfirmationDoesNotMarkRunSuccessfulOrAcknowledgeAfterCommit(String format) throws Exception {
        setupFormat(format);
        EtlFlowException unavailable = new EtlFlowException("ETL_ARTIFACT_UNAVAILABLE", 409);
        when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor)).thenThrow(unavailable);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertSame(unavailable, assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"), afterCommit(4)),
                acknowledgements)));

        assertEquals("COMMITTING", status.get());
        assertNoSuccessOrResultAcknowledgement(acknowledgements);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void mismatchedResultRowsCannotBePersistedOrAcknowledgedAfterCommit(String format) throws Exception {
        setupFormat(format);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertThrows(IOException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                        afterCommit(4), result(5, 2)), acknowledgements));

        assertEquals("SUCCEEDED", status.get());
        assertEquals(4, acknowledgements.toString("UTF-8").split("\\n").length);
        verify(store, never()).recordResultSummary(anyString(), anyLong(), anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void summaryPersistenceFailureDoesNotSendResultAcknowledgement(String format) throws Exception {
        setupFormat(format);
        EtlFlowException unavailable = new EtlFlowException("SYNTHETIC_SUMMARY_UNAVAILABLE", 503);
        doThrow(unavailable).when(store).recordResultSummary(eq(RUN), eq(2L), eq(hash), any());
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertSame(unavailable, assertThrows(EtlFlowException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                        afterCommit(4), result(5, 1)), acknowledgements)));

        assertEquals("SUCCEEDED", status.get());
        assertEquals(4, acknowledgements.toString("UTF-8").split("\\n").length);
        verify(store).recordResultSummary(eq(RUN), eq(2L), eq(hash), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rejectsAValidDescriptorForTheOtherFormatBeforeConfirming(String format) throws Exception {
        setupFormat(format);
        ObjectNode afterCommit = afterCommit(4);
        ((ObjectNode) afterCommit.get("artifact")).put("format", "CSV".equals(format) ? "JSON_ARRAY" : "CSV");
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertThrows(IOException.class, () -> session.exchange(input(event(1, "MAY_WRITE"),
                event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"), afterCommit), acknowledgements));

        assertEquals("COMMITTING", status.get());
        verifyNoInteractions(artifacts);
        assertNoSuccessOrResultAcknowledgement(acknowledgements);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void changedExecutionIdentityDuringConfirmationCannotMarkSuccessOrAcknowledge(String format) throws Exception {
        for (String field : new String[]{"id", "executionGeneration", "snapshotHash"}) {
            setupFormat(format);
            when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor)).thenAnswer(call -> {
                Map<String, Object> replacement = run();
                replacement.put(field, "executionGeneration".equals(field) ? 3L
                        : "snapshotHash".equals(field) ? EtlJdbcCompiler.hash("replacement-snapshot") : "replacement-run");
                when(store.getRun(RUN)).thenReturn(replacement);
                return EtlFileOutputTestSupport.metadata(snapshot);
            });
            ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

            EtlFlowException denied = assertThrows(EtlFlowException.class, () -> session.exchange(
                    input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"), afterCommit(4)),
                    acknowledgements));

            assertEquals("ETL_EXECUTION_LEASE_LOST", denied.getCode(), field);
            assertEquals("COMMITTING", status.get(), field);
            assertNoSuccessOrResultAcknowledgement(acknowledgements);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void changedRunStateDuringConfirmationCannotMarkSuccessOrAcknowledge(String format) throws Exception {
        setupFormat(format);
        when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor)).thenAnswer(call -> {
            status.set("COMMIT_OUTCOME_UNKNOWN");
            return EtlFileOutputTestSupport.metadata(snapshot);
        });
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertThrows(IOException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"), afterCommit(4)),
                acknowledgements));

        session.interrupted();
        assertEquals("COMMIT_OUTCOME_UNKNOWN", status.get());
        assertNoSuccessOrResultAcknowledgement(acknowledgements);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void lostReadinessDuringConfirmationCannotMarkSuccessOrAcknowledge(String format) throws Exception {
        setupFormat(format);
        when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor)).thenAnswer(call -> {
            gate.failClosed("SYNTHETIC_OWNERSHIP_LOST");
            return EtlFileOutputTestSupport.metadata(snapshot);
        });
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        assertThrows(RuntimeException.class, () -> session.exchange(
                input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"), afterCommit(4)),
                acknowledgements));

        assertFalse(gate.isReady());
        assertEquals("COMMITTING", status.get());
        assertNoSuccessOrResultAcknowledgement(acknowledgements);
    }

    @Test
    void emptyNdjsonConfirmsBeforePersistingZeroRowSuccess() throws Exception {
        setupFormat("NDJSON");
        descriptor.put("sizeBytes", 0L).put("rowCount", 0L).put("sha256", EtlJdbcCompiler.hash(""));
        ObjectNode metadata = EtlFileOutputTestSupport.metadata(snapshot);
        metadata.put("sizeBytes", 0L).put("rowCount", 0L).put("sha256", EtlJdbcCompiler.hash(""));
        when(artifacts.confirm(snapshot, RUN, 2L, hash, descriptor)).thenReturn(metadata);
        ByteArrayOutputStream acknowledgements = new ByteArrayOutputStream();

        session.exchange(input(event(1, "MAY_WRITE"), event(2, "BEFORE_COMMIT"), event(3, "MAY_WRITE"),
                afterCommit(4), result(5, 0)), acknowledgements);

        assertEquals("SUCCEEDED", status.get());
        verify(store).recordResultSummary(eq(RUN), eq(2L), eq(hash), argThat(summary ->
                summary.path("batchedRows").longValue() == 0 && summary.path("readRows").longValue() == 0));
        assertEquals(5, acknowledgements.toString("UTF-8").split("\n").length);
    }

    private void assertNoSuccessOrResultAcknowledgement(ByteArrayOutputStream acknowledgements) throws Exception {
        assertEquals(3, acknowledgements.toString("UTF-8").split("\n").length);
        verify(store, never()).transitionRun(anyString(), anyLong(), anyString(), eq("SUCCEEDED"), any());
        verify(store, never()).recordResultSummary(anyString(), anyLong(), anyString(), any());
    }

    private ObjectNode event(long sequence, String type) {
        return EtlFileOutputTestSupport.JSON.createObjectNode().put("protocolVersion", 1).put("type", type)
                .put("runId", RUN).put("generation", 2L).put("snapshotHash", hash)
                .put("nonce", NONCE).put("seq", sequence);
    }

    private ObjectNode afterCommit(long sequence) {
        ObjectNode frame = event(sequence, "AFTER_COMMIT");
        frame.set("artifact", descriptor.deepCopy());
        return frame;
    }

    private ObjectNode result(long sequence, long rows) {
        return event(sequence, "RESULT").put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", rows).put("batchedRows", rows)
                .put("valueBytes", 8).put("elapsedMillis", 2);
    }

    private Map<String, Object> run() {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN);
        run.put("executionGeneration", 2L);
        run.put("snapshotHash", hash);
        run.put("status", status.get());
        return run;
    }

    private static ByteArrayInputStream input(ObjectNode... frames) {
        StringBuilder encoded = new StringBuilder();
        for (ObjectNode frame : frames) encoded.append(frame).append('\n');
        return new ByteArrayInputStream(encoded.toString().getBytes(StandardCharsets.UTF_8));
    }
}
