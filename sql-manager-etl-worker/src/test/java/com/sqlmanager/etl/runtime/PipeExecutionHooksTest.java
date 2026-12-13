package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PipeExecutionHooksTest {
    @Test void requestsHaveExactlyTheFrozenIdentityAndStrictlyIncreasingSequences() throws Exception {
        ObjectNode frame = start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame),
                lines(ack(frame, 1, "ACKNOWLEDGED"), ack(frame, 2, "ACKNOWLEDGED"),
                        ack(frame, 3, "ACKNOWLEDGED"), ack(frame, 4, "ACKNOWLEDGED"), ack(frame, 5, "ACKNOWLEDGED")), output);
        hooks.checkMayWrite();
        assertEquals(ExecutionHooks.CommitDecision.ACKNOWLEDGED, hooks.beforeCommit());
        hooks.afterCommit(); hooks.afterRollback(); hooks.outcomeUnknown();
        List<ObjectNode> requests = frames(output);
        assertEquals(List.of("MAY_WRITE", "BEFORE_COMMIT", "AFTER_COMMIT", "AFTER_ROLLBACK", "OUTCOME_UNKNOWN"),
                requests.stream().map(n -> n.get("type").textValue()).toList());
        for (int i = 0; i < requests.size(); i++) {
            ObjectNode request = requests.get(i);
            assertEquals(i + 1, request.get("seq").longValue());
            assertEquals(7, request.size());
            for (String name : List.of("runId", "generation", "snapshotHash", "nonce")) assertEquals(frame.get(name), request.get(name));
        }
    }

    @Test void mismatchedIdentitySeqNonceAndGenerationAreNeverAck() throws Exception {
        List<Consumer<ObjectNode>> changes = List.of(
                n -> n.put("seq", 2), n -> n.put("generation", 8), n -> n.put("nonce", "ff".repeat(32)),
                n -> n.put("snapshotHash", "ee".repeat(32)), n -> n.put("runId", "12345678-1234-4234-9234-123456789abd"),
                n -> n.put("protocolVersion", 2), n -> n.put("type", "START"), n -> n.put("extra", true),
                n -> n.put("seq", "1"), n -> n.putNull("decision"), n -> n.put("decision", "SUCCEEDED"), n -> n.remove("nonce")
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = start(); ObjectNode response = ack(frame, 1, "ACKNOWLEDGED"); change.accept(response);
            PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), lines(response), new ByteArrayOutputStream());
            assertThrows(IOException.class, hooks::checkMayWrite);
        }
    }

    @Test void eofMalformedReplyAndTrailingRootCannotAcknowledgeAnything() throws Exception {
        ObjectNode frame = start();
        for (String response : List.of("", "{}\n", ack(frame, 1, "ACKNOWLEDGED").toString(),
                ack(frame, 1, "ACKNOWLEDGED") + " {}\n", "{\"x\":1,\"x\":2}\n")) {
            PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame),
                    new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)), new ByteArrayOutputStream());
            assertThrows(IOException.class, hooks::beforeCommit);
        }
    }

    @Test void lostBeforeCommitAckThrowsRatherThanDowngradingToRejected() throws Exception {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), new ByteArrayInputStream(new byte[0]), output);
        assertThrows(IOException.class, hooks::beforeCommit);
        assertEquals(List.of("BEFORE_COMMIT"), frames(output).stream().map(n -> n.get("type").textValue()).toList());
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("AFTER_ROLLBACK"));
    }

    @Test void onlyExplicitBeforeCommitRejectionCanReturnRejected() throws Exception {
        ObjectNode frame = start();
        PipeExecutionHooks rejected = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "REJECTED")), new ByteArrayOutputStream());
        assertEquals(ExecutionHooks.CommitDecision.REJECTED, rejected.beforeCommit());
        for (String decision : List.of("CANCELLED", "LEASE_LOST", "ADMISSION_DENIED")) {
            PipeExecutionHooks ambiguous = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, decision)), new ByteArrayOutputStream());
            assertThrows(IOException.class, ambiguous::beforeCommit);
        }
    }

    @Test void mayWriteIntentionalStopsBecomePreciseHaltCodes() throws Exception {
        ObjectNode frame = start();
        for (FailureCode code : List.of(FailureCode.CANCELLED, FailureCode.LEASE_LOST, FailureCode.ADMISSION_DENIED)) {
            PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, code.name())), new ByteArrayOutputStream());
            assertEquals(code, assertThrows(ExecutionHooks.Halt.class, hooks::checkMayWrite).code());
        }
        PipeExecutionHooks rejected = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "REJECTED")), new ByteArrayOutputStream());
        assertThrows(IOException.class, rejected::checkMayWrite);
    }

    @Test void durableOutcomeNotificationsRequireAcknowledgedNotJustAnyValidAck() throws Exception {
        ObjectNode frame = start();
        for (String decision : List.of("REJECTED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED")) {
            PipeExecutionHooks commit = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, decision)), new ByteArrayOutputStream());
            assertThrows(IOException.class, commit::afterCommit);
            PipeExecutionHooks rollback = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, decision)), new ByteArrayOutputStream());
            assertThrows(IOException.class, rollback::afterRollback);
            PipeExecutionHooks unknown = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, decision)), new ByteArrayOutputStream());
            assertThrows(IOException.class, unknown::outcomeUnknown);
        }
    }

    @Test void resultIsDataFreeAndContainsTheRealLibraryTargetState() throws Exception {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output);
        hooks.result(new ExecutionResult(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, FailureCode.COMMIT_ACK_FAILED,
                ExecutionResult.TargetState.UNKNOWN, 17, 13, 123456, 120));
        ObjectNode result = frames(output).get(0);
        Set<String> fields = new java.util.HashSet<>(); result.fieldNames().forEachRemaining(fields::add);
        assertEquals(Set.of("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "seq",
                "status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"), fields);
        assertEquals("COMMIT_OUTCOME_UNKNOWN", result.get("status").textValue());
        assertEquals("UNKNOWN", result.get("targetState").textValue());
        assertEquals(13, result.get("batchedRows").longValue());
        String text = output.toString(StandardCharsets.UTF_8);
        for (String secret : List.of("private-user", "private-source-password", "private-sink-password", "jdbc:mysql:", "SELECT ", "amount")) {
            assertFalse(text.contains(secret), secret);
        }
    }

    @Test void invalidResultStatesAndNegativeCountsAreNotSerialized() throws Exception {
        ObjectNode frame = start();
        List<java.util.function.Supplier<ExecutionResult>> invalid = List.of(
                () -> new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_VALUE, ExecutionResult.TargetState.COMMITTED, 0, 0, 0, 0),
                () -> new ExecutionResult(ExecutionResult.Status.SUCCEEDED, FailureCode.NONE, ExecutionResult.TargetState.UNKNOWN, 0, 0, 0, 0),
                () -> new ExecutionResult(ExecutionResult.Status.FAILED, FailureCode.INVALID_VALUE, ExecutionResult.TargetState.NOT_STARTED, -1, 0, 0, 0)
        );
        for (var factory : invalid) assertThrows(IllegalArgumentException.class, factory::get);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), lines(ack(frame, 1, "ACKNOWLEDGED")), output);
        assertThrows(IOException.class, () -> hooks.result(null));
        assertEquals(0, output.size());
    }

    @Test void oversizedAndCorruptUtf8AckFailClosed() throws Exception {
        ObjectNode frame = start();
        byte[] oversized = ("{\"x\":\"" + "x".repeat(WorkerJson.FRAME_BYTES) + "\"}\n").getBytes(StandardCharsets.UTF_8);
        byte[] corrupt = new byte[]{'{', '"', 'x', '"', ':', '"', (byte) 0xc0, (byte) 0xaf, '"', '}', '\n'};
        for (byte[] bytes : List.of(oversized, corrupt)) {
            PipeExecutionHooks hooks = new PipeExecutionHooks(WorkerStart.parse(frame), new ByteArrayInputStream(bytes), new ByteArrayOutputStream());
            assertThrows(IOException.class, hooks::checkMayWrite);
        }
    }
}
