package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.TestExecutionGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Owning transactions and real Session-minted tokens; no physical file-confirmation claim. */
class EtlRejectRuntimeLifecycleTest extends EtlResultSummaryFixture {
    private static final String SESSION_NONCE = repeat('b', 64);
    @TempDir Path temporary;

    @Test void neverClaimedQueuedCancellationAndQueueRejectionAllowAnotherRunOnTheSameRoot() {
        for (String terminal : Arrays.asList("CANCELLED", "FAILED")) {
            Case value = queuedRejectRun();
            store.transitionRun(value.run, 1L, "QUEUED", terminal, NO_WRITE_ATTEMPT_CONFIRMED);
            assertEquals(terminal, store.getRun(value.run).get("status"));
            assertEquals(0, locks(value.run), "No child exists to mint ClosedExecution for an unclaimed queue entry");
            Map<String, Object> previous = store.getRun(value.run);
            Map<String, Object> next = store.createRun(7L, (String) previous.get("flowId"),
                    (String) previous.get("versionId"), "next-after-" + terminal, () -> { });
            assertEquals("QUEUED", next.get("status"));
            assertEquals(1, locks((String) next.get("id")));
            Object before = controls();
            assertCode("ETL_STATE_CONFLICT", 409,
                    () -> store.transitionRun(value.run, 1L, "QUEUED", "STARTING", NONE));
            assertEquals(before, controls(), "A cancelled queue entry must never be claimed after root reuse");
        }
    }

    @Test void aWinningClaimPreventsTheQueuedCancellationExemptionFromReleasingItsRoots() {
        Case value = queuedRejectRun();
        store.transitionRun(value.run, 1L, "QUEUED", "STARTING", NONE);
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.transitionRun(value.run,
                1L, "QUEUED", "CANCELLED", NO_WRITE_ATTEMPT_CONFIRMED));
        assertEquals(before, controls());
        assertEquals("STARTING", store.getRun(value.run).get("status"));
        assertEquals(1, locks(value.run));
        store.transitionRun(value.run, 2L, "STARTING", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
        assertEquals(1, locks(value.run), "NO_WRITE alone must not unlock a claimed generation");
    }

    @Test void concurrentClaimAndQueuedCancelHaveExactlyOneWinnerAndPreserveTheWinningFence() throws Exception {
        Case value = queuedRejectRun();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService contenders = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> claim = contenders.submit(() -> compete(start, value.run, "STARTING", NONE));
            Future<Boolean> cancel = contenders.submit(() -> compete(start, value.run, "CANCELLED", NO_WRITE_ATTEMPT_CONFIRMED));
            start.countDown();
            boolean claimed = claim.get(10L, TimeUnit.SECONDS);
            boolean cancelled = cancel.get(10L, TimeUnit.SECONDS);
            assertNotEquals(claimed, cancelled, "The parent run lock must arbitrate claim/cancel atomically");
            Map<String, Object> current = store.getRun(value.run);
            assertEquals(claimed ? "STARTING" : "CANCELLED", current.get("status"));
            assertEquals(claimed ? 2L : 1L, ((Number) current.get("executionGeneration")).longValue());
            assertEquals(claimed ? 1 : 0, locks(value.run));
            if (claimed) {
                assertEquals(2L, jdbc.queryForObject("SELECT execution_generation FROM t_etl_target_lock WHERE run_id=?", Long.class, value.run).longValue());
            } else {
                Map<String, Object> next = store.createRun(7L, (String) current.get("flowId"),
                        (String) current.get("versionId"), "next-after-race", () -> { });
                assertEquals(1, locks((String) next.get("id")));
            }
        } finally {
            start.countDown();
            contenders.shutdownNow();
            assertTrue(contenders.awaitTermination(5L, TimeUnit.SECONDS));
        }
    }

    @Test void rollbackKeepsRootReservationUntilRoleAndChildAreSettled() {
        String run = rejectRun().run;
        store.transitionRun(run, 2L, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED);
        assertEquals("FAILED", store.getRun(run).get("status"));
        assertEquals(1, locks(run), "Primary rollback does not settle an independent REJECT permit");
        assertNull(store.getRejectArtifactObservation(run, 2L, hash(run)));
    }

    @Test void primarySuccessAloneCannotReleaseAnIndependentRoleReservation() {
        String run = rejectRun().run;
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
        assertEquals(1, locks(run));
    }

    @Test void preWriteCancellationAloneStillKeepsTheWholeRoot() {
        String run = rejectRun().run;
        store.transitionRun(run, 2L, "RUNNING", "CANCEL_REQUESTED", NONE);
        store.transitionRun(run, 2L, "CANCEL_REQUESTED", "CANCELLED", NO_WRITE_ATTEMPT_CONFIRMED);
        assertEquals(1, locks(run));
        assertNull(store.getRejectArtifactObservation(run, 2L, hash(run)));
    }

    @Test void legacyPrimaryRollbackStillReleasesItsReservation() throws Exception {
        String run = runIn("RUNNING");
        store.transitionRun(run, 2L, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED);
        assertEquals(0, locks(run));
    }

    @Test void missingClosedExecutionCannotReleaseAReservation() {
        String run = rejectRun().run;
        store.transitionRun(run, 2L, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED);
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(null));
        assertEquals(before, controls());
        assertEquals(1, locks(run));
    }

    @Test void neverPermittedRollbackReleasesItsRootAndAllowsTheNextRunOnThatRoot() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
        Map<String, Object> run = store.getRun(value.run);
        assertTrue(value.closed.neverPermitted());
        assertCode("ETL_TARGET_BUSY", 409, () -> store.createRun(7L,
                (String) run.get("flowId"), (String) run.get("versionId"), "blocked", () -> { }));
        assertEquals(1, locks(value.run));
        store.releaseClosedRejectExecution(value.closed);
        assertEquals(0, locks(value.run));
        Map<String, Object> next = store.createRun(7L, (String) run.get("flowId"),
                (String) run.get("versionId"), "next", () -> { });
        assertEquals("QUEUED", next.get("status"));
        assertEquals(1, locks((String) next.get("id")));
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
        assertEquals(before, controls(), "A repeated old token must not touch the next run's reservation");
    }

    @Test void preWriteCancellationWithDurableNotStartedAndNeverPermittedRoleReleasesItsRoot() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "NOT_STARTED", true, false);
        assertEquals("CANCELLED", store.getRun(value.run).get("status"));
        assertEquals("FAILED", summary(value.run).path("status").asText());
        assertEquals("NOT_STARTED", summary(value.run).path("targetState").asText());
        store.releaseClosedRejectExecution(value.closed);
        assertEquals(0, locks(value.run));
    }

    @Test void preWriteFailureWithDurableNotStartedAndNeverPermittedRoleReleasesItsRoot() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "NOT_STARTED", false, false);
        assertEquals("FAILED", store.getRun(value.run).get("status"));
        store.releaseClosedRejectExecution(value.closed);
        assertEquals(0, locks(value.run));
    }

    @Test void unknownRoleRetainsReservationAfterPrimaryRollbackAndRealChildExit() throws Exception {
        for (String target : Arrays.asList("ROLLED_BACK", "NOT_STARTED")) {
            Completed value = completed("UNKNOWN", target, false, false);
            assertTrue(value.closed.neverPermitted());
            Object before = controls();
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
            assertEquals(before, controls());
            assertEquals(1, locks(value.run));
        }
    }

    @Test void unknownPrimaryRetainsReservationEvenWhenTheRoleWasNeverPermitted() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "UNKNOWN", false, false);
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(value.run).get("status"));
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
        assertEquals(before, controls());
        assertEquals(1, locks(value.run));
    }

    @Test void nullArtifactInDurableNotPublishedCannotEraseTheSessionsPermitHistory() throws Exception {
        // The real private-root authorization and owning Store mint the permit. The real
        // Session marks its ACK as potentially delivered before its RESULT.
        for (String target : Arrays.asList("ROLLED_BACK", "NOT_STARTED")) {
            Completed value = completed("UNKNOWN", target, false, true);
            assertFalse(value.closed.neverPermitted());
            jdbc.update("UPDATE t_etl_run_reject SET observation_json=? WHERE id=?",
                    role("NOT_PUBLISHED").toString(), value.run);
            Object before = controls();
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
            assertEquals(before, controls());
            assertEquals(1, locks(value.run));
        }
    }

    @Test void eachMissingDurableObservationRetainsTheWholeReservation() throws Exception {
        for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject")) {
            Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
            assertEquals(1, jdbc.update("DELETE FROM " + table + " WHERE id=?", value.run));
            Object before = controls();
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
            assertEquals(before, controls(), table);
            assertEquals(1, locks(value.run), table);
        }
    }

    @Test void anOtherwiseValidTokenCannotBeTransferredToAnotherStoreInstance() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> newStore().releaseClosedRejectExecution(value.closed));
        assertEquals(before, controls());
        assertEquals(1, locks(value.run));
        store.releaseClosedRejectExecution(value.closed);
        assertEquals(0, locks(value.run));
    }

    @Test void runStepAndRootFenceDriftCannotBePartiallyReleased() throws Exception {
        for (String drift : Arrays.asList("run-generation", "run-hash", "step-generation", "root-generation", "extra-root", "missing-root")) {
            Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
            if ("run-generation".equals(drift)) {
                jdbc.update("UPDATE t_etl_run SET execution_generation=3 WHERE id=?", value.run);
            } else if ("run-hash".equals(drift)) {
                jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", repeat('e', 64), value.run);
            } else if ("step-generation".equals(drift)) {
                jdbc.update("UPDATE t_etl_step_run SET execution_generation=3 WHERE run_id=?", value.run);
            } else if ("root-generation".equals(drift)) {
                jdbc.update("UPDATE t_etl_target_lock SET execution_generation=3 WHERE run_id=?", value.run);
            } else if ("extra-root".equals(drift)) {
                String extra = EtlJdbcCompiler.hash(UUID.randomUUID().toString());
                jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)",
                        extra, extra, value.run, 2L);
            } else {
                assertEquals(1, jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?", value.run));
            }
            Object before = controls();
            assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
            assertEquals(before, controls(), drift);
        }
    }

    @Test void durableObservationGenerationAndHashMustStillBelongToTheSameExecution() throws Exception {
        String[] tables = {"t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject"};
        String[] codes = {"ETL_RESULT_SUMMARY_CORRUPT", "ETL_NODE_DIAGNOSTICS_CORRUPT", "ETL_REJECT_ARTIFACT_CORRUPT"};
        for (int index = 0; index < tables.length; index++) {
            for (String column : Arrays.asList("execution_generation", "snapshot_hash")) {
                Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
                Object wrong = "execution_generation".equals(column) ? 3L : repeat('e', 64);
                jdbc.update("UPDATE " + tables[index] + " SET " + column + "=? WHERE id=?", wrong, value.run);
                Object before = controls();
                String code = codes[index];
                assertCode(code, 503, () -> store.releaseClosedRejectExecution(value.closed));
                assertEquals(before, controls());
                assertEquals(1, locks(value.run));
            }
        }
    }

    @Test void theRolePlanBindingIsReDerivedFromTheOwningSnapshot() throws Exception {
        Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
        jdbc.update("UPDATE t_etl_run_reject SET plan_hash=? WHERE id=?", repeat('e', 64), value.run);
        Object before = controls();
        assertCode("ETL_REJECT_ARTIFACT_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
        assertEquals(before, controls());
        assertEquals(1, locks(value.run));
    }

    @Test void deleteCountMismatchRollsBackTheEntireReservationRelease() throws Exception {
        JdbcTemplate reportingMismatch = new JdbcTemplate(dataSource) {
            @Override public int update(String sql, Object... args) {
                int changed = super.update(sql, args);
                return sql.startsWith("DELETE FROM t_etl_target_lock") ? 0 : changed;
            }
        };
        store = new EtlFlowStore(reportingMismatch, new DataSourceTransactionManager(dataSource), json);
        Completed value = completed("NOT_PUBLISHED", "ROLLED_BACK", false, false);
        Object before = controls();
        assertCode("ETL_STATE_CONFLICT", 409, () -> store.releaseClosedRejectExecution(value.closed));
        assertEquals(before, controls());
        assertEquals(1, locks(value.run), "The failed precise DELETE must be rolled back");
    }

    private Completed completed(String roleStatus, String target, boolean cancel, boolean permitRole) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(EtlRejectArtifactCapacityTest.nativeHost(),
                "Requires native POSIX/unix identity; a skip is not lifecycle acceptance");
        Path root = EtlRejectArtifactCapacityTest.privateRoot(temporary);
        Case value = rejectRun(queuedRejectRun(EtlRejectArtifactCapacityTest.frozen(root)));
        EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        EtlArtifactStore primary = mock(EtlArtifactStore.class);
        EtlRejectArtifactStore rejected = new EtlRejectArtifactStore(root.toString());
        EtlRunSession session = new EtlRunSession(store, admission, TestExecutionGate.ready(), value.run, 2L,
                value.hash, SESSION_NONCE, value.snapshot, primary, rejected);
        session.enableDiagnostics(value.snapshot);
        KeyPair key = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ObjectNode hello = json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        hello.putArray("diagnosticsVersions").add(1);
        hello.putArray("rejectArtifactVersions").add(1);
        ObjectNode start = frame(value, "START", 0L);
        start.remove("seq");
        start.put("diagnosticsVersion", 1).put("rejectArtifactVersion", 1).set("snapshot", value.snapshot);
        session.enableRejectArtifact(EtlWorkerProtocol.readHandshake(input(hello.toString()), true, true), start);
        if (cancel) store.transitionRun(value.run, 2L, "RUNNING", "CANCEL_REQUESTED", NONE);
        StringBuilder frames = new StringBuilder();
        long sequence = 0L;
        if (!"NOT_STARTED".equals(target) || permitRole) {
            append(frames, frame(value, "MAY_WRITE", ++sequence));
            if (permitRole) {
                ObjectNode candidate = EtlRejectArtifactCapacityTest.descriptor(
                        store.rejectPlan(value.run, 2L, value.hash), "");
                ObjectNode publish = frame(value, "REJECT_PUBLISH", ++sequence);
                publish.set("artifact", candidate);
                append(frames, publish);
            }
            if (!"NOT_STARTED".equals(target)) {
                append(frames, frame(value, "UNKNOWN".equals(target) ? "OUTCOME_UNKNOWN" : "AFTER_ROLLBACK", ++sequence));
            }
        }
        ObjectNode result = frame(value, "RESULT", ++sequence)
                .put("status", "UNKNOWN".equals(target) ? "ROLLBACK_OUTCOME_UNKNOWN" : "FAILED")
                .put("code", "UNKNOWN".equals(target) ? "ROLLBACK_FAILED" : cancel ? "CANCELLED" : "INVALID_VALUE")
                .put("targetState", target).put("readRows", 0L).put("batchedRows", 0L)
                .put("valueBytes", 0L).put("elapsedMillis", 1L);
        result.set("diagnostics", diagnostics(value.snapshot));
        result.set("rejectArtifact", role(roleStatus));
        append(frames, result);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Process child = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", executable).toString(), "-version")
                .redirectErrorStream(true).start();
        try {
            session.bindProcess(child);
            assertNull(session.closedExecution(), "A bound process alone is not a completed execution");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            session.exchange(input(frames.toString()), output);
            String[] acknowledgements = new String(output.toByteArray(), StandardCharsets.UTF_8).trim().split("\\n");
            assertEquals(sequence, acknowledgements.length);
            for (int index = 0; index < acknowledgements.length; index++) {
                JsonNode acknowledgement = json.readTree(acknowledgements[index]);
                assertEquals("ACKNOWLEDGED", acknowledgement.path("decision").asText());
                assertEquals(value.run, acknowledgement.path("runId").asText());
                assertEquals(value.hash, acknowledgement.path("snapshotHash").asText());
                assertEquals(2L, acknowledgement.path("generation").longValue());
                assertEquals(SESSION_NONCE, acknowledgement.path("nonce").asText());
                assertEquals(index + 1L, acknowledgement.path("seq").longValue());
            }
            assertNull(session.closedExecution(), "The real child exit must be explicitly observed after RESULT ACK");
            assertTrue(child.waitFor(10L, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            assertTrue(session.executionExited());
            EtlRunSession.ClosedExecution closed = session.closedExecution();
            assertNotNull(closed);
            assertSame(child, closed.process());
            assertTrue(closed.belongsTo(store));
            assertEquals(value.run, closed.runId());
            assertEquals(2L, closed.generation());
            assertEquals(value.hash, closed.snapshotHash());
            assertEquals(!permitRole, closed.neverPermitted());
            verifyNoInteractions(primary);
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
                assertFalse(entries.iterator().hasNext(), "A permit-only lifecycle must not publish files");
            }
            assertEquals(1, locks(value.run));
            return new Completed(value.run, closed);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5L, TimeUnit.SECONDS));
            }
        }
    }

    private ObjectNode frame(Case value, String type, long sequence) {
        return json.createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", value.run)
                .put("generation", 2L).put("snapshotHash", value.hash).put("nonce", SESSION_NONCE).put("seq", sequence);
    }

    private ObjectNode diagnostics(ObjectNode snapshot) {
        ObjectNode diagnostics = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            diagnostics.withArray("nodes").addObject().put("nodeId", node.path("id").asText()).put("kind", node.path("kind").asText())
                    .put("input", 0L).put("output", 0L).put("dropped", 0L).put("rejected", 0L).putNull("error");
        }
        diagnostics.putArray("events");
        return diagnostics;
    }

    private ObjectNode role(String status) {
        return json.createObjectNode().put("schemaVersion", 1).put("status", status).putNull("artifact");
    }

    private static void append(StringBuilder frames, ObjectNode frame) { frames.append(frame.toString()).append('\n'); }
    private static ByteArrayInputStream input(String frames) { return new ByteArrayInputStream((frames.endsWith("\n") ? frames : frames + "\n").getBytes(StandardCharsets.UTF_8)); }

    private int locks(String run) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run);
    }

    private boolean compete(CountDownLatch start, String run, String next, EtlFlowStore.OutcomeEvidence evidence) throws Exception {
        assertTrue(start.await(5L, TimeUnit.SECONDS));
        try {
            store.transitionRun(run, 1L, "QUEUED", next, evidence);
            return true;
        } catch (EtlFlowException lost) {
            assertEquals("ETL_STATE_CONFLICT", lost.getCode());
            assertEquals(409, lost.getStatus());
            return false;
        }
    }

    private Case rejectRun() { return rejectRun(queuedRejectRun()); }

    private Case rejectRun(Case value) {
        store.transitionRun(value.run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(value.run, 2L, "STARTING", "RUNNING", NONE);
        return value;
    }

    private Case queuedRejectRun() {
        ObjectNode original = EtlRejectSnapshotContractTest.snapshot();
        ObjectNode snapshot = EtlRejectSnapshotContract.compile(original.get("definition"),
                ((ObjectNode) original.at("/plan/source")).deepCopy(), EtlJdbcCompiler.hash(UUID.randomUUID().toString()));
        return queuedRejectRun(snapshot);
    }

    private Case queuedRejectRun(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Role lifetime", "", snapshot.get("definition")).get("id");
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy());
        String run = (String) store.createRun(7L, flow, (String) version.get("id"), "run", () -> { }).get("id");
        return new Case(run, hash(run), snapshot);
    }

    private static final class Case {
        final String run, hash;
        final ObjectNode snapshot;
        Case(String run, String hash, ObjectNode snapshot) { this.run = run; this.hash = hash; this.snapshot = snapshot; }
    }

    private static final class Completed {
        final String run;
        final EtlRunSession.ClosedExecution closed;
        Completed(String run, EtlRunSession.ClosedExecution closed) { this.run = run; this.closed = closed; }
    }
}
