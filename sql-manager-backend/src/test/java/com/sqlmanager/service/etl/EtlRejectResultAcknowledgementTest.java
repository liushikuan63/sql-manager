package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.h2.jdbcx.JdbcDataSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the D2 persistence/ACK collaborator against real owning H2 state.
 * It does not enable REJECT in the production EtlRunSession path.
 */
class EtlRejectResultAcknowledgementTest extends EtlResultSummaryFixture {
    private static final String NONCE = repeatChars('b', 64);

    @Test
    void independentConnectionSeesAllThreeRowsBeforeFirstAckByte() throws Exception {
        ObjectNode snapshot = frozen();
        String run = owningRun(snapshot, "FAILED");
        String hash = runHash(run);
        JdbcTemplate observer = independentObserver();
        EtlWorkerProtocol protocol = selected(snapshot, run, hash);
        ObjectNode frame = selectedResult(protocol, result(snapshot, run, hash,
                "FAILED", "INVALID_VALUE", "NOT_STARTED", unknownReject()));
        BeforeAckOutput output = new BeforeAckOutput(observer, run);

        EtlResultAcknowledgement.persistAndAcknowledge(store, protocol, run, 2L, hash,
                frame, "ACKNOWLEDGED", output);

        assertTrue(output.observed, "the independent read must happen before the first ACK byte");
        assertEquals(1, output.frames);
        assertThreeObservations(observer, run);
        assertEquals("FAILED", observer.queryForObject(
                "SELECT status FROM t_etl_run WHERE id=?", String.class, run));
    }

    @Test
    void thirdInsertFailureRollsBackThreeRowsAndEmitsNoAck() throws Exception {
        ObjectNode snapshot = frozen();
        String run = owningRun(snapshot, "FAILED");
        String hash = runHash(run);
        EtlWorkerProtocol protocol = selected(snapshot, run, hash);
        ObjectNode frame = selectedResult(protocol, result(snapshot, run, hash,
                "FAILED", "INVALID_VALUE", "NOT_STARTED", unknownReject()));
        JdbcTemplate failingJdbc = new ThirdInsertFailureJdbcTemplate(dataSource, run);
        EtlFlowStore failingStore = new EtlFlowStore(failingJdbc,
                new DataSourceTransactionManager(dataSource), json);
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        EtlFlowException failure = assertThrows(EtlFlowException.class, () ->
                EtlResultAcknowledgement.persistAndAcknowledge(failingStore, protocol, run, 2L,
                        hash, frame, "ACKNOWLEDGED", output));

        assertEquals("ETL_STORE_UNAVAILABLE", failure.getCode());
        assertTrue(((ThirdInsertFailureJdbcTemplate) failingJdbc).thirdInsertObserved);
        assertEquals(0, output.size(), "no ACK byte may follow a rolled-back observation");
        assertObservationCounts(0, run);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ackWriteOrFlushFailureLeavesCommittedThreeRows(boolean failFlush) throws Exception {
        ObjectNode snapshot = frozen();
        String run = owningRun(snapshot, "FAILED");
        String hash = runHash(run);
        EtlWorkerProtocol protocol = selected(snapshot, run, hash);
        ObjectNode frame = selectedResult(protocol, result(snapshot, run, hash,
                "FAILED", "INVALID_VALUE", "NOT_STARTED", unknownReject()));
        FailingAckOutput output = new FailingAckOutput(failFlush);

        assertThrows(IOException.class, () -> EtlResultAcknowledgement.persistAndAcknowledge(
                store, protocol, run, 2L, hash, frame, "ACKNOWLEDGED", output));

        assertThreeObservations(jdbc, run);
        assertEquals("FAILED", store.getRun(run).get("status"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run),
                "the reservation remains until the owning Session closes the child");
        assertTrue(output.attempted);
    }

    @Test
    void unknownMainOutcomeRetainsLocksWhileThirdObservationIsIndependent() throws Exception {
        ObjectNode snapshot = frozen();
        String run = owningRun(snapshot, "COMMIT_OUTCOME_UNKNOWN");
        String hash = runHash(run);
        Object controlsBefore = controls();
        Object locksBefore = jdbc.queryForList(
                "SELECT * FROM t_etl_target_lock WHERE run_id=? ORDER BY id", run);
        EtlWorkerProtocol protocol = selected(snapshot, run, hash);
        ObjectNode frame = selectedResult(protocol, result(snapshot, run, hash,
                "COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN", unknownReject()));

        EtlResultAcknowledgement.persistAndAcknowledge(store, protocol, run, 2L, hash,
                frame, "ACKNOWLEDGED", new ByteArrayOutputStream());

        assertThreeObservations(jdbc, run);
        assertEquals(controlsBefore, controls());
        assertEquals(locksBefore, jdbc.queryForList(
                "SELECT * FROM t_etl_target_lock WHERE run_id=? ORDER BY id", run));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals("UNKNOWN", summary(run).path("targetState").asText());
    }

    @Test
    void firstConfirmedObservationIsRejectedWithoutAnyAckByte() throws Exception {
        ObjectNode snapshot = frozen();
        String run = owningRun(snapshot, "FAILED");
        String hash = runHash(run);
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash);
        ObjectNode confirmed = reject("CONFIRMED", emptyArtifact(plan));
        EtlWorkerProtocol protocol = selected(snapshot, run, hash);
        ObjectNode frame = selectedResult(protocol, result(snapshot, run, hash,
                "FAILED", "INVALID_VALUE", "NOT_STARTED", confirmed));
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        EtlFlowException failure = assertThrows(EtlFlowException.class, () ->
                EtlResultAcknowledgement.persistAndAcknowledge(store, protocol, run, 2L,
                        hash, frame, "ACKNOWLEDGED", output));

        assertEquals("ETL_REJECT_ARTIFACT_CONFLICT", failure.getCode());
        assertEquals(0, output.size());
        assertObservationCounts(0, run);
    }

    private EtlWorkerProtocol selected(ObjectNode snapshot, String run, String hash) throws Exception {
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(run, 2L, hash, NONCE);
        java.security.KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ObjectNode hello = json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                .put("publicKey", Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        hello.putArray("diagnosticsVersions").add(1);
        hello.putArray("rejectArtifactVersions").add(1);
        EtlWorkerProtocol.Handshake handshake = EtlWorkerProtocol.readHandshake(
                input(hello), true, true);
        protocol.enableDiagnostics(snapshot);
        protocol.enableRejectArtifact(handshake, start(snapshot, run, hash));
        return protocol;
    }

    private ObjectNode selectedResult(EtlWorkerProtocol protocol, ObjectNode raw) throws Exception {
        return protocol.read(input(raw));
    }

    private ObjectNode result(ObjectNode snapshot, String run, String hash, String status,
                              String code, String target, ObjectNode reject) {
        ObjectNode result = json.createObjectNode().put("protocolVersion", 1).put("type", "RESULT")
                .put("runId", run).put("generation", 2L).put("snapshotHash", hash)
                .put("nonce", NONCE).put("seq", 1).put("status", status).put("code", code)
                .put("targetState", target).put("readRows", 0).put("batchedRows", 0)
                .put("valueBytes", 0).put("elapsedMillis", 1);
        result.set("diagnostics", diagnostics(snapshot));
        result.set("rejectArtifact", reject);
        return result;
    }

    private ObjectNode diagnostics(ObjectNode snapshot) {
        ObjectNode value = json.createObjectNode().put("version", 1).put("eventsTruncated", false);
        ArrayNode nodes = value.putArray("nodes");
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            nodes.addObject().put("nodeId", node.path("id").asText())
                    .put("kind", node.path("kind").asText()).put("input", 0)
                    .put("output", 0).put("dropped", 0).put("rejected", 0).putNull("error");
        }
        value.putArray("events");
        return value;
    }

    private ObjectNode start(ObjectNode snapshot, String run, String hash) {
        return json.createObjectNode().put("protocolVersion", 1).put("type", "START")
                .put("runId", run).put("generation", 2L).put("snapshotHash", hash)
                .put("nonce", NONCE).put("diagnosticsVersion", 1)
                .put("rejectArtifactVersion", 1).set("snapshot", snapshot.deepCopy());
    }

    private ObjectNode unknownReject() {
        return reject("NOT_PUBLISHED", null);
    }

    private ObjectNode reject(String status, ObjectNode artifact) {
        ObjectNode value = json.createObjectNode().put("schemaVersion", 1).put("status", status);
        if (artifact == null) value.putNull("artifact"); else value.set("artifact", artifact);
        return value;
    }

    private ObjectNode emptyArtifact(EtlRejectArtifactContract.Plan plan) {
        return plan.identity().put("rowCount", 0).put("sizeBytes", 0)
                .put("sha256", EtlJdbcCompiler.hash(""));
    }

    private ObjectNode frozen() {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        EtlRejectSnapshotContractTest.node(snapshot, "/plan/reject/budget").put("maxRows", 0)
                .put("maxBytes", 65536).put("maxFieldBytes", 512).put("maxEnvelopeBytes", 4096);
        return snapshot;
    }

    private String owningRun(ObjectNode snapshot, String phase) {
        String flow = (String) store.create(7L, java.util.UUID.randomUUID().toString(),
                "Reject acknowledgement", "", snapshot.get("definition")).get("id");
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy());
        String run = (String) store.createRun(7L, flow, (String) version.get("id"), "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        if ("FAILED".equals(phase)) {
            store.transitionRun(run, 2L, "STARTING", phase, NO_WRITE_ATTEMPT_CONFIRMED);
        } else {
            store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
            if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) {
                store.transitionRun(run, 2L, "RUNNING", phase, NONE);
            } else {
                assertEquals("RUNNING", phase);
            }
        }
        return run;
    }

    private JdbcTemplate independentObserver() {
        JdbcDataSource observer = new JdbcDataSource();
        observer.setURL(dataSource.getURL()); observer.setUser(dataSource.getUser());
        observer.setPassword(dataSource.getPassword());
        return new JdbcTemplate(observer);
    }

    private void assertThreeObservations(JdbcTemplate observer, String run) {
        assertEquals(1, observer.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        assertEquals(1, observer.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_diagnostics WHERE id=?", Integer.class, run));
        assertEquals(1, observer.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Integer.class, run));
    }

    private void assertObservationCounts(int expected, String run) {
        assertEquals(expected, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        assertEquals(expected, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_diagnostics WHERE id=?", Integer.class, run));
        assertEquals(expected, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Integer.class, run));
    }

    private static ByteArrayInputStream input(ObjectNode value) {
        return new ByteArrayInputStream((value.toString() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private String runHash(String run) {
        return (String) store.getRun(run).get("snapshotHash");
    }

    private static String repeatChars(char value, int count) {
        char[] chars = new char[count]; Arrays.fill(chars, value); return new String(chars);
    }

    private final class BeforeAckOutput extends OutputStream {
        private final JdbcTemplate observer;
        private final String run;
        boolean observed;
        int frames;
        BeforeAckOutput(JdbcTemplate observer, String run) { this.observer = observer; this.run = run; }
        @Override public void write(byte[] bytes, int offset, int length) {
            if (!observed) { assertThreeObservations(observer, run); observed = true; }
            frames++;
        }
        @Override public void write(int value) { }
    }

    private static final class FailingAckOutput extends OutputStream {
        private final boolean failFlush;
        boolean attempted;
        FailingAckOutput(boolean failFlush) { this.failFlush = failFlush; }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            attempted = true;
            if (!failFlush) throw new IOException("simulated-ack-write-failure");
        }
        @Override public void write(int value) { attempted = true; }
        @Override public void flush() throws IOException {
            if (failFlush) throw new IOException("simulated-ack-flush-failure");
        }
    }

    private static final class ThirdInsertFailureJdbcTemplate extends JdbcTemplate {
        private final String run;
        boolean thirdInsertObserved;
        ThirdInsertFailureJdbcTemplate(javax.sql.DataSource source, String run) {
            super(source); this.run = run;
        }
        @Override public int update(String sql, Object... args) {
            int updated = super.update(sql, args);
            if (sql.toUpperCase(java.util.Locale.ROOT).contains("INSERT INTO T_ETL_RUN_REJECT")) {
                assertEquals(1, updated);
                assertEquals(1, queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
                assertEquals(1, queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics WHERE id=?", Integer.class, run));
                assertEquals(1, queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Integer.class, run));
                thirdInsertObserved = true;
                throw new DataAccessResourceFailureException("after actual owning third insert");
            }
            return updated;
        }
    }
}
