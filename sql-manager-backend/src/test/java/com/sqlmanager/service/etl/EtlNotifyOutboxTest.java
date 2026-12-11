package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.ManagementSchemaManager;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EXP-12C: the outbox row is written in the terminal transaction, delivered at least once, and
 * deduplicated by dedupe_key. Dedupe is a read, never a caught unique-key violation: PostgreSQL
 * would abort the whole transaction, and H2 would not reveal the difference.
 */
class EtlNotifyOutboxTest {
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private EtlFlowStore store;
    private int targets;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-notify-outbox-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), json);
    }

    @Test
    void terminalTransitionWritesExactlyOneRowInTheSameTransaction() {
        String run = succeededRun();
        assertEquals(1L, count("t_etl_notify_outbox"));
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM t_etl_notify_outbox");
        assertEquals(run, row.get("RUN_ID"));
        assertEquals("RUN_TERMINAL", row.get("EVENT_TYPE"));
        assertEquals("READY", row.get("STATUS"));
        assertEquals(0, ((Number) row.get("ATTEMPTS")).intValue());
        JsonNode payload = read((String) row.get("PAYLOAD_JSON"));
        assertEquals(new HashSet<>(Arrays.asList("runId", "status", "endTime")), keys(payload));
        assertEquals(run, payload.get("runId").textValue());
        assertEquals("SUCCEEDED", payload.get("status").textValue());
        assertFalse(payload.get("endTime").isNull());
    }

    @Test
    void outboxInsertFailureRollsBackTheTerminalTransition() {
        String run = queuedRun();
        advance(run, "STARTING", "RUNNING", "COMMITTING");
        JdbcTemplate failing = new FailingOutboxJdbcTemplate(dataSource);
        EtlFlowStore failingStore = new EtlFlowStore(failing, new DataSourceTransactionManager(dataSource), json);
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> failingStore.transitionRun(
                run, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED));
        assertEquals("ETL_STORE_UNAVAILABLE", failure.getCode());
        assertEquals("COMMITTING", jdbc.queryForObject("SELECT status FROM t_etl_run WHERE id=?", String.class, run));
        assertEquals(0L, count("t_etl_notify_outbox"));
    }

    @Test
    void terminalRowPrecedesTheResultRowAndBothAreDistinct() {
        String run = succeededRun();
        store.recordResultSummary(run, generationOf(run), hashOf(run), summary("SUCCEEDED"));
        assertEquals(2L, count("t_etl_notify_outbox"));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT event_type,dedupe_key,payload_json FROM t_etl_notify_outbox ORDER BY event_type");
        assertEquals("RUN_RESULT_RECORDED", rows.get(0).get("EVENT_TYPE"));
        assertEquals("RUN_TERMINAL", rows.get(1).get("EVENT_TYPE"));
        assertNotEquals(rows.get(0).get("DEDUPE_KEY"), rows.get(1).get("DEDUPE_KEY"));
        assertEquals(new HashSet<>(Arrays.asList("runId", "status")),
                keys(read((String) rows.get(0).get("PAYLOAD_JSON"))));
    }

    @Test
    void repeatedResultAndManualDuplicateStayIdempotent() {
        String run = succeededRun();
        String hash = hashOf(run);
        ObjectNode summary = summary("SUCCEEDED");
        store.recordResultSummary(run, generationOf(run), hash, summary);
        store.recordResultSummary(run, generationOf(run), hash, summary);
        assertEquals(2L, count("t_etl_notify_outbox"));

        String dedupe = (String) jdbc.queryForObject(
                "SELECT dedupe_key FROM t_etl_notify_outbox WHERE event_type='RUN_TERMINAL'", String.class);
        Timestamp now = Timestamp.from(Instant.now());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run);
        payload.put("status", "SUCCEEDED");
        EtlNotifyOutbox.enqueue(jdbc, json, run, generationOf(run), hash, EtlNotifyOutbox.RUN_TERMINAL, payload, now);
        assertEquals(2L, count("t_etl_notify_outbox"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_etl_notify_outbox WHERE dedupe_key=?", Long.class, dedupe));
    }

    @Test
    void deliveryMovesReadyToSentWithOnlyTheWhitelistedPayload() {
        succeededRun();
        List<EtlNotifyDispatcher.Delivery> seen = new ArrayList<>();
        EtlNotifyDispatcher dispatcher = new EtlNotifyDispatcher(jdbc, json, seen::add);

        assertEquals(1, dispatcher.scanOnce());
        assertEquals(1, seen.size());
        Map<String, Object> row = jdbc.queryForMap("SELECT status,attempts,last_error FROM t_etl_notify_outbox");
        assertEquals("SENT", row.get("STATUS"));
        assertEquals(1, ((Number) row.get("ATTEMPTS")).intValue());
        assertNull(row.get("LAST_ERROR"));
        assertEquals(new HashSet<>(Arrays.asList("runId", "status", "endTime")),
                keys(read(seen.get(0).payloadJson)));
    }

    @Test
    void failuresBackOffAndTheFifthAttemptBecomesDead() {
        succeededRun();
        EtlNotifyDispatcher dispatcher = new EtlNotifyDispatcher(jdbc, json, delivery -> {
            throw new IllegalStateException("channel down");
        });

        List<Long> delays = new ArrayList<>();
        for (int attempt = 1; attempt <= 4; attempt++) {
            dispatcher.scanOnce();
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status,attempts,next_attempt_at,last_error FROM t_etl_notify_outbox");
            assertEquals("READY", row.get("STATUS"));
            assertEquals(attempt, ((Number) row.get("ATTEMPTS")).intValue());
            assertEquals("ETL_NOTIFY_CHANNEL_UNAVAILABLE", row.get("LAST_ERROR"));
            delays.add(((Timestamp) row.get("NEXT_ATTEMPT_AT")).getTime());
            jdbc.update("UPDATE t_etl_notify_outbox SET next_attempt_at=NULL");
        }
        assertTrue(delays.get(1) > delays.get(0));
        assertTrue(delays.get(2) > delays.get(1));

        dispatcher.scanOnce();
        Map<String, Object> dead = jdbc.queryForMap("SELECT status,attempts FROM t_etl_notify_outbox");
        assertEquals("DEAD", dead.get("STATUS"));
        assertEquals(5, ((Number) dead.get("ATTEMPTS")).intValue());
    }

    @Test
    void expiredSendingLeaseIsReclaimedWithoutCountingAnAttempt() {
        String run = succeededRun();
        Timestamp stale = Timestamp.from(Instant.now().minusSeconds(11 * 60L));
        jdbc.update("UPDATE t_etl_notify_outbox SET status='SENDING',attempts=2,update_time=?", stale);
        EtlNotifyDispatcher dispatcher = new EtlNotifyDispatcher(jdbc, json, delivery -> { });

        dispatcher.scanOnce();
        Map<String, Object> row = jdbc.queryForMap("SELECT status,attempts FROM t_etl_notify_outbox");
        assertEquals("SENT", row.get("STATUS"));
        assertEquals(3, ((Number) row.get("ATTEMPTS")).intValue(),
                "reclaim itself must not add an attempt; only the claim does");
    }

    @Test
    void sensitivePayloadKeysAreRejectedAndNothingIsWritten() {
        String run = queuedRun();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run);
        payload.put("status", "SUCCEEDED");
        payload.put("token", "should-not-be-here");
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> EtlNotifyOutbox.enqueue(
                jdbc, json, run, 1L, repeat('a'), EtlNotifyOutbox.RUN_TERMINAL, payload, Timestamp.from(Instant.now())));
        assertEquals("ETL_NOTIFY_PAYLOAD_INVALID", failure.getCode());
        assertEquals(422, failure.getStatus());
        assertEquals(0L, count("t_etl_notify_outbox"));
    }

    @Test
    void deletedRunIsSkippedRevokedAndNeverRetried() {
        String run = succeededRun();
        jdbc.update("DELETE FROM t_etl_step_run WHERE run_id=?", run);
        jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=?", run);
        jdbc.update("DELETE FROM t_etl_run WHERE id=?", run);
        EtlNotifyDispatcher dispatcher = new EtlNotifyDispatcher(jdbc, json, delivery -> { });

        dispatcher.scanOnce();
        Map<String, Object> row = jdbc.queryForMap("SELECT status,attempts FROM t_etl_notify_outbox");
        assertEquals("SKIPPED_REVOKED", row.get("STATUS"));
        assertEquals(1, ((Number) row.get("ATTEMPTS")).intValue());
        dispatcher.scanOnce();
        assertEquals(1, ((Number) jdbc.queryForObject(
                "SELECT attempts FROM t_etl_notify_outbox", Integer.class)).intValue());
    }

    @Test
    void allThreeDialectsDeclareTheOutboxContractAndTheLedgerIsAtLeastSix() throws Exception {
        String[] columns = {"t_etl_notify_outbox", "run_id", "execution_generation", "snapshot_hash",
                "event_type", "dedupe_key", "payload_json", "status", "attempts", "next_attempt_at",
                "last_error", "uk_etl_notify_outbox", "unique(dedupe_key)"};
        for (String dialect : new String[]{"h2", "mysql", "postgresql"}) {
            String ddl = resource("sql/schema-" + dialect + ".sql").toLowerCase(Locale.ROOT);
            for (String column : columns) { assertTrue(ddl.contains(column), dialect + ":" + column); }
        }
        Field version = ManagementSchemaManager.class.getDeclaredField("CURRENT_VERSION");
        version.setAccessible(true);
        // Hard pin: the outbox contract belongs to schema 6 and the current release is schema 7.
        assertEquals(7, version.getInt(null));
    }

    // ------------------------------------------------------------------------ fixtures

    private String succeededRun() {
        String run = queuedRun();
        advance(run, "STARTING", "RUNNING", "COMMITTING", "SUCCEEDED");
        return run;
    }

    private String queuedRun() {
        String flow = (String) store.create(7L, "flow-" + UUID.randomUUID(), "Notify flow", "", graph()).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish-" + UUID.randomUUID(),
                definition -> snapshot(definition, target())).get("id");
        return (String) store.createRun(7L, flow, version, "run-" + UUID.randomUUID(), null, () -> {}).get("id");
    }

    private void advance(String run, String... statuses) {
        long generation = 1L;
        String status = "QUEUED";
        for (String next : statuses) {
            EtlFlowStore.OutcomeEvidence evidence = "SUCCEEDED".equals(next)
                    ? EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED
                    : ("FAILED".equals(next) || "CANCELLED".equals(next))
                    ? EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED
                    : EtlFlowStore.OutcomeEvidence.NONE;
            store.transitionRun(run, generation, status, next, evidence);
            if ("QUEUED".equals(status) && "STARTING".equals(next)) { generation++; }
            status = next;
        }
    }

    private String hashOf(String run) {
        return jdbc.queryForObject("SELECT snapshot_hash FROM t_etl_run WHERE id=?", String.class, run);
    }

    private long generationOf(String run) {
        return jdbc.queryForObject("SELECT execution_generation FROM t_etl_run WHERE id=?", Long.class, run);
    }

    private String target() {
        return String.format(Locale.ROOT, "%064d", ++targets);
    }

    private ObjectNode graph() {
        try {
            return (ObjectNode) json.readTree("{\"protocolVersion\":1,\"nodes\":["
                    + "{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},"
                    + "{\"id\":\"map\",\"kind\":\"MAP\",\"config\":{}},"
                    + "{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[],"
                    + "\"parameters\":[{\"name\":\"window\",\"type\":\"STRING\",\"required\":false}]}");
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private ObjectNode snapshot(JsonNode definition, String target) {
        ObjectNode node = json.createObjectNode().put("protocolVersion", 1);
        node.set("definition", definition.deepCopy());
        node.putArray("connections");
        node.withArray("targetKeys").add(target);
        return node;
    }

    private ObjectNode summary(String status) {
        ObjectNode summary = json.createObjectNode();
        summary.put("status", status);
        summary.put("code", "NONE");
        summary.put("targetState", "COMMITTED");
        summary.put("readRows", 1L);
        summary.put("batchedRows", 1L);
        summary.put("valueBytes", 1L);
        summary.put("elapsedMillis", 1L);
        return summary;
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private JsonNode read(String payload) {
        try {
            return json.readTree(payload);
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static java.util.Set<String> keys(JsonNode node) {
        java.util.Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }

    private static String resource(String path) throws Exception {
        try (InputStream input = new ClassPathResource(path).getInputStream()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int length;
            while ((length = input.read(buffer)) != -1) { bytes.write(buffer, 0, length); }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Fails after the outbox insert itself, to prove the run transition is rolled back with it. */
    private static final class FailingOutboxJdbcTemplate extends JdbcTemplate {
        FailingOutboxJdbcTemplate(javax.sql.DataSource dataSource) {
            super(dataSource);
        }

        @Override public int update(String sql, Object... args) {
            int updated = super.update(sql, args);
            if (sql.toUpperCase(Locale.ROOT).contains("INSERT INTO T_ETL_NOTIFY_OUTBOX")) {
                throw new DataAccessResourceFailureException("simulated-post-insert-outbox-failure");
            }
            return updated;
        }
    }
}
