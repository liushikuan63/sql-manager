package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Real Store transactions and protocol Session, with no worker or external data source. */
class EtlResultSummarySessionIntegrationTest extends EtlResultSummaryFixture {
    private static final String SESSION_NONCE = "result-summary-test-session";

    @Test
    void independentConnectionSeesCommittedSummaryBeforeResultAckWriteStarts() throws Exception {
        String run = runIn("STARTING");
        String hash = hash(run);
        ObjectNode expected = observation("SUCCEEDED", "NONE", "COMMITTED");
        JdbcDataSource observerDataSource = new JdbcDataSource();
        observerDataSource.setURL(dataSource.getURL());
        observerDataSource.setUser(dataSource.getUser());
        observerDataSource.setPassword(dataSource.getPassword());
        JdbcTemplate observer = new JdbcTemplate(observerDataSource);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(store, new EtlAdmissionGuard(store, jdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(jdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        InspectingOutput output = new InspectingOutput(observer, run, expected);

        session.exchange(input(run, hash, expected), output);

        assertEquals(5, output.frames);
        assertTrue(output.resultAckObserved);
        assertEquals(expected.toString(), observer.queryForObject(
                "SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, run));
        assertEquals("SUCCEEDED", observer.queryForObject(
                "SELECT status FROM t_etl_run WHERE id=?", String.class, run));
        assertEquals(0L, observer.queryForObject(
                "SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Long.class, run));
    }

    @Test
    void summaryInsertIsRolledBackWhenPostInsertPersistenceFailsAndResultAckIsNotSent() throws Exception {
        String run = runIn("SUCCEEDED");
        String hash = hash(run);
        ObjectNode expected = observation("SUCCEEDED", "NONE", "COMMITTED");
        Map<String, List<Map<String, Object>>> before = controls();
        FailingAfterInsertJdbcTemplate failingJdbc = new FailingAfterInsertJdbcTemplate(dataSource);
        EtlFlowStore failingStore = new EtlFlowStore(failingJdbc, new DataSourceTransactionManager(dataSource), json);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(failingStore, new EtlAdmissionGuard(failingStore, failingJdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(failingJdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        CapturingOutput output = new CapturingOutput();

        EtlFlowException failure = assertThrows(EtlFlowException.class,
                () -> session.exchange(input(frame(run, hash, 1, "RESULT").setAll(expected)), output));
        assertEquals("ETL_STORE_UNAVAILABLE", failure.getCode());
        assertTrue(failingJdbc.insertExecuted);
        assertEquals(1, failingJdbc.pendingSummaryRows);
        session.interrupted();

        assertEquals(0, output.frames, "RESULT ACK must not precede a successful summary commit");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        assertEquals(before, controls());
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
    }

    @Test
    void realSummaryRemainsDurableWhenResultAckOutputThrows() throws Exception {
        String run = runIn("STARTING");
        String hash = hash(run);
        ObjectNode expected = observation("SUCCEEDED", "NONE", "COMMITTED");
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(store, new EtlAdmissionGuard(store, jdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(jdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        CapturingOutput output = new CapturingOutput() {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                if (++frames == 5) { throw new IOException("simulated-result-ack-write-failure"); }
                captured.write(bytes, offset, length);
            }
        };

        IOException failure = assertThrows(IOException.class,
                () -> session.exchange(input(run, hash, expected), output));
        assertEquals("simulated-result-ack-write-failure", failure.getMessage());
        session.interrupted();

        assertEquals(5, output.frames);
        assertEquals(expected, summary(run));
        assertEquals("SUCCEEDED", store.getRun(run).get("status"));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Long.class, run));
    }

    @Test
    void firstFrameResultUnknownCommitsSummaryBeforeAckAndKeepsReservation() throws Exception {
        String run = runIn("RUNNING");
        String hash = hash(run);
        Object locksBefore = jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run);
        List<Map<String, Object>> stepsBefore = jdbc.queryForList("SELECT * FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", run);
        ObjectNode expected = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(store, new EtlAdmissionGuard(store, jdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(jdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        CapturingOutput output = new CapturingOutput();

        session.exchange(input(frame(run, hash, 1, "RESULT").setAll(expected)), output);

        assertEquals(1, output.frames);
        assertEquals(expected, summary(run));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(2L, store.getRun(run).get("executionGeneration"));
        assertEquals(hash, store.getRun(run).get("snapshotHash"));
        assertEquals(locksBefore, jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run));
        assertUnknownStepTransition(stepsBefore, run);
    }

    @Test
    void firstFrameResultUnknownSummaryPersistenceFailureKeepsUnknownAndReservationWithoutAck() throws Exception {
        String run = runIn("RUNNING");
        String hash = hash(run);
        Object locksBefore = jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run);
        List<Map<String, Object>> stepsBefore = jdbc.queryForList("SELECT * FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", run);
        ObjectNode expected = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        FailingAfterInsertJdbcTemplate failingJdbc = new FailingAfterInsertJdbcTemplate(dataSource);
        EtlFlowStore failingStore = new EtlFlowStore(failingJdbc, new DataSourceTransactionManager(dataSource), json);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(failingStore, new EtlAdmissionGuard(failingStore, failingJdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(failingJdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        CapturingOutput output = new CapturingOutput();

        EtlFlowException failure = assertThrows(EtlFlowException.class,
                () -> session.exchange(input(frame(run, hash, 1, "RESULT").setAll(expected)), output));
        assertEquals("ETL_STORE_UNAVAILABLE", failure.getCode());
        assertTrue(failingJdbc.insertExecuted);
        assertEquals(1, failingJdbc.pendingSummaryRows);
        session.interrupted();

        assertEquals(0, output.frames);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, run));
        Map<String, Object> current = store.getRun(run);
        assertEquals("COMMIT_OUTCOME_UNKNOWN", current.get("status"));
        assertEquals(2L, current.get("executionGeneration"));
        assertEquals(hash, current.get("snapshotHash"));
        assertEquals(locksBefore, jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run));
        assertUnknownStepTransition(stepsBefore, run);
    }

    @Test
    void firstFrameResultUnknownAckFailureKeepsCommittedObservationAndReservation() throws Exception {
        String run = runIn("RUNNING");
        String hash = hash(run);
        Object locksBefore = jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run);
        ObjectNode expected = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlRunSession session = new EtlRunSession(store, new EtlAdmissionGuard(store, jdbc, gate, new com.sqlmanager.service.validation.ValidationRepairGuard(jdbc, gate)), gate,
                run, 2L, hash, SESSION_NONCE);
        CapturingOutput output = new CapturingOutput() {
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                frames++;
                throw new IOException("simulated-result-ack-write-failure");
            }
        };

        IOException failure = assertThrows(IOException.class,
                () -> session.exchange(input(frame(run, hash, 1, "RESULT").setAll(expected)), output));
        assertEquals("simulated-result-ack-write-failure", failure.getMessage());
        session.interrupted();

        assertEquals(1, output.frames);
        assertEquals(expected, summary(run));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", store.getRun(run).get("status"));
        assertEquals(locksBefore, jdbc.queryForList("SELECT * FROM t_etl_target_lock WHERE run_id=?", run));
    }

    private ByteArrayInputStream input(String run, String hash, ObjectNode result) {
        ObjectNode outcome = frame(run, hash, 5, "RESULT").setAll(result);
        return input(frame(run, hash, 1, "MAY_WRITE"), frame(run, hash, 2, "BEFORE_COMMIT"),
                frame(run, hash, 3, "MAY_WRITE"), frame(run, hash, 4, "AFTER_COMMIT"), outcome);
    }

    private ByteArrayInputStream input(ObjectNode... frames) {
        StringBuilder text = new StringBuilder();
        for (ObjectNode frame : frames) { text.append(frame).append('\n'); }
        return new ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void assertUnknownStepTransition(List<Map<String, Object>> before, String run) {
        List<Map<String, Object>> after = jdbc.queryForList(
                "SELECT * FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", run);
        assertEquals(before.size(), after.size());
        for (int i = 0; i < before.size(); i++) {
            Map<String, Object> stableBefore = new java.util.HashMap<>(before.get(i));
            Map<String, Object> stableAfter = new java.util.HashMap<>(after.get(i));
            stableBefore.remove("STATUS");
            stableBefore.remove("UPDATE_TIME");
            stableAfter.remove("STATUS");
            stableAfter.remove("UPDATE_TIME");
            assertEquals(stableBefore, stableAfter);
            assertEquals("COMMIT_OUTCOME_UNKNOWN", after.get(i).get("STATUS"));
            assertEquals(2L, ((Number) after.get(i).get("EXECUTION_GENERATION")).longValue());
        }
    }

    private ObjectNode frame(String run, String hash, int seq, String type) {
        return json.createObjectNode().put("protocolVersion", 1).put("type", type).put("runId", run)
                .put("generation", 2).put("snapshotHash", hash).put("nonce", SESSION_NONCE).put("seq", seq);
    }

    private static class CapturingOutput extends OutputStream {
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        int frames;
        @Override public void write(int value) { captured.write(value); }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            frames++;
            captured.write(bytes, offset, length);
        }
    }

    private static final class InspectingOutput extends CapturingOutput {
        private final JdbcTemplate observer;
        private final String run;
        private final ObjectNode expected;
        boolean resultAckObserved;
        InspectingOutput(JdbcTemplate observer, String run, ObjectNode expected) {
            this.observer = observer;
            this.run = run;
            this.expected = expected;
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (frames == 4) {
                String committed = observer.queryForObject(
                        "SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, run);
                assertEquals(expected.toString(), committed, "summary must be committed before the first RESULT ACK byte");
                assertEquals("SUCCEEDED", observer.queryForObject(
                        "SELECT status FROM t_etl_run WHERE id=?", String.class, run));
                resultAckObserved = true;
            }
            super.write(bytes, offset, length);
        }
    }

    private static final class FailingAfterInsertJdbcTemplate extends JdbcTemplate {
        boolean insertExecuted;
        int pendingSummaryRows;

        FailingAfterInsertJdbcTemplate(javax.sql.DataSource dataSource) {
            super(dataSource);
        }

        @Override public int update(String sql, Object... args) {
            int updated = super.update(sql, args);
            if (sql.toUpperCase(java.util.Locale.ROOT).contains("INSERT INTO T_ETL_RUN_RESULT")) {
                insertExecuted = true;
                pendingSummaryRows = queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class);
                throw new DataAccessResourceFailureException("simulated-post-insert-summary-failure");
            }
            return updated;
        }
    }
}
