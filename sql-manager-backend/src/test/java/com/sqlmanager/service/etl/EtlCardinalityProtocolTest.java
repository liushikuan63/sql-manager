package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** EXP-10 versioned cardinality: the expectation always comes from the trusted snapshot. */
class EtlCardinalityProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String HASH = repeat('a');
    private static final String NONCE = repeat('b');

    @Test
    void legacyExpectationKeepsTheBatchedRowsCeiling() throws Exception {
        assertNotNull(legacy().read(input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3))));
        assertThrows(IOException.class, () -> legacy().read(input(result("SUCCEEDED", "NONE", "COMMITTED", 1, 2))));
    }

    @Test
    void statefulExpectationAcceptsExpansionAndGlobalAggregationOfAnEmptyInput() throws Exception {
        assertNotNull(stateful().read(input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 7)
                .put("cardinalityVersion", 1))));
        assertNotNull(stateful().read(input(result("SUCCEEDED", "NONE", "COMMITTED", 0, 1)
                .put("cardinalityVersion", 1))));
        // No expansion at all stays legal too.
        assertNotNull(stateful().read(input(result("SUCCEEDED", "NONE", "COMMITTED", 5, 5)
                .put("cardinalityVersion", 1))));
    }

    @Test
    void expectedVersionOneRejectsAMissingOrDifferentField() {
        assertThrows(IOException.class, () -> stateful().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3))));
        assertThrows(IOException.class, () -> stateful().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).put("cardinalityVersion", 2))));
        assertThrows(IOException.class, () -> stateful().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).put("cardinalityVersion", 0))));
        assertThrows(IOException.class, () -> stateful().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).put("cardinalityVersion", "1"))));
        assertThrows(IOException.class, () -> stateful().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).putNull("cardinalityVersion"))));
    }

    @Test
    void expectedVersionZeroRejectsAnyCardinalityVersionField() {
        assertThrows(IOException.class, () -> legacy().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).put("cardinalityVersion", 1))));
        assertThrows(IOException.class, () -> legacy().read(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3).put("cardinalityVersion", 0))));
    }

    @Test
    void validateResultEnforcesTheExplicitExpectation() {
        ObjectNode expansion = result("SUCCEEDED", "NONE", "COMMITTED", 1, 2);
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion, 0));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion, 1));
        ObjectNode versioned = result("SUCCEEDED", "NONE", "COMMITTED", 1, 2).put("cardinalityVersion", 1);
        assertDoesNotThrow(() -> EtlWorkerProtocol.validateResult(versioned, 1));
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(versioned, 0));
        // An unknown expectation is never silently treated as legacy.
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(versioned, 2));
        // The legacy overload keeps the historical bound.
        assertThrows(IOException.class, () -> EtlWorkerProtocol.validateResult(expansion));
        assertDoesNotThrow(() -> EtlWorkerProtocol.validateResult(result("SUCCEEDED", "NONE", "COMMITTED", 3, 3)));
    }

    @Test
    void expectationIsDerivedOnlyFromTheTrustedSnapshotCapability() {
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(null));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(snapshot("file-chain-v4")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(snapshot("http-chain-v3-retry-v1")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(snapshot("file-chain-v4-quality-v1")));
        assertEquals(0, EtlWorkerProtocol.cardinalityExpectation(snapshot("jdbc-chain-v3")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(snapshot("file-chain-v5")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(snapshot("file-chain-v5-quality-v1")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(snapshot("http-chain-v4-retry-v1")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(snapshot("http-chain-v4-retry-v1-quality-v1")));
        assertEquals(1, EtlWorkerProtocol.cardinalityExpectation(snapshot("jdbc-chain-v4")));
    }

    @Test
    void aStatefulProtocolRefusesASnapshotWhoseCapabilityDisagrees() {
        ObjectNode statefulSnapshot = snapshot("file-chain-v5");
        String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(statefulSnapshot).toString());
        // A protocol created for a legacy run cannot adopt a stateful snapshot.
        EtlWorkerProtocol legacy = new EtlWorkerProtocol(RUN, 2L, hash, NONCE);
        assertThrows(IOException.class, () -> legacy.enableDiagnostics(statefulSnapshot));
        // And a stateful protocol cannot adopt a legacy snapshot.
        ObjectNode legacySnapshot = snapshot("file-chain-v4");
        String legacyHash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(legacySnapshot).toString());
        EtlWorkerProtocol stateful = new EtlWorkerProtocol(RUN, 2L, legacyHash, NONCE, null, 1);
        assertThrows(IOException.class, () -> stateful.enableDiagnostics(legacySnapshot));
        // The matching pair is accepted.
        assertDoesNotThrow(() -> new EtlWorkerProtocol(RUN, 2L, hash, NONCE, null, 1)
                .enableDiagnostics(statefulSnapshot));
    }

    @Test
    void theSevenFieldSummaryStaysUnchangedAndKeepsItsOwnStrictness() {
        ObjectNode full = result("SUCCEEDED", "NONE", "COMMITTED", 0, 1)
                .put("cardinalityVersion", 1).put("protocolVersion", 1).put("type", "RESULT")
                .put("runId", RUN).put("generation", 2).put("snapshotHash", HASH).put("nonce", NONCE).put("seq", 1);
        ObjectNode summary = EtlResultSummary.fromFrame(full);
        assertEquals(7, summary.size());
        assertFalse(summary.has("cardinalityVersion"));
        // The only expansion a seven-field summary can describe survives normalization.
        assertEquals(1, EtlResultSummary.normalize(projection(0, 1)).path("batchedRows").longValue());
        // Any other expansion is still rejected by the summary contract.
        EtlFlowException failure = assertThrows(EtlFlowException.class,
                () -> EtlResultSummary.normalize(projection(1, 2)));
        assertEquals("ETL_INVALID_RESULT_SUMMARY", failure.getCode());
        assertEquals(422, failure.getStatus());
        // The summary is strict about its seven fields only.
        assertThrows(EtlFlowException.class, () -> EtlResultSummary.normalize(projection(0, 1).put("extra", 1)));
    }

    private static ObjectNode projection(long readRows, long batchedRows) {
        return JSON.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", readRows).put("batchedRows", batchedRows)
                .put("valueBytes", 10).put("elapsedMillis", 5);
    }

    @Test
    void aLegacyRunSessionRejectsAVersionedResultFrame() {
        EtlRunSession session = new EtlRunSession(store(), mock(EtlAdmissionGuard.class),
                TestExecutionGate.ready(), RUN, 2L, HASH, NONCE);
        assertThrows(IOException.class, () -> session.exchange(
                input(result("SUCCEEDED", "NONE", "COMMITTED", 1, 2).put("cardinalityVersion", 1)),
                new ByteArrayOutputStream()));
    }

    private static EtlWorkerProtocol legacy() {
        return new EtlWorkerProtocol(RUN, 2L, HASH, NONCE);
    }

    private static EtlWorkerProtocol stateful() {
        return new EtlWorkerProtocol(RUN, 2L, HASH, NONCE, null, 1);
    }

    private static ObjectNode snapshot(String capability) {
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", capability);
        snapshot.putObject("definition").putArray("nodes").addObject().put("id", "file").put("kind", "FILE_SOURCE");
        snapshot.putObject("plan").putObject("budgets").put("maxRows", 10);
        return snapshot;
    }

    private static EtlFlowStore store() {
        EtlFlowStore store = mock(EtlFlowStore.class);
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN);
        run.put("executionGeneration", 2L);
        run.put("snapshotHash", HASH);
        run.put("status", "RUNNING");
        when(store.getRun(RUN)).thenReturn(run);
        return store;
    }

    static ObjectNode result(String status, String code, String target, long readRows, long batchedRows) {
        return JSON.createObjectNode().put("protocolVersion", 1).put("type", "RESULT").put("runId", RUN)
                .put("generation", 2).put("snapshotHash", HASH).put("nonce", NONCE).put("seq", 1)
                .put("status", status).put("code", code).put("targetState", target)
                .put("readRows", readRows).put("batchedRows", batchedRows)
                .put("valueBytes", 10).put("elapsedMillis", 5);
    }

    private static ByteArrayInputStream input(ObjectNode frame) {
        return new ByteArrayInputStream((frame.toString() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String repeat(char value) {
        char[] chars = new char[64];
        Arrays.fill(chars, value);
        return new String(chars);
    }
}
