package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.alert.AlertCenterService;
import com.sun.net.httpserver.HttpServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlAlertDispatcherTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Map<String, Object>> facts = new ConcurrentHashMap<>();
    private final List<String> keys = Collections.synchronizedList(new ArrayList<>());
    private final List<String> messages = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failures = new AtomicInteger();
    private static final String HASH = String.join("", Collections.nCopies(64, "a"));
    private HttpServer receiver;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private AlertCenterService alerts;
    private String channel;

    @BeforeEach
    void setup() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:terminal-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v11-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        manager = new DataSourceTransactionManager(ds);
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/hook", x -> {
            try {
                keys.add(x.getRequestHeaders().getFirst("X-DataForge-Delivery-Id"));
                messages.add(json.readTree(x.getRequestBody()).path("message").asText());
                x.sendResponseHeaders(failures.getAndDecrement() > 0 ? 503 : 204, -1);
            } finally {
                x.close();
            }
        });
        receiver.start();
        alerts = new AlertCenterService(jdbc, json);
        alerts.setAllowPrivateWebhooks(true);
        channel = addChannel("first");
    }

    @AfterEach
    void cleanup() {
        if (receiver != null) receiver.stop(0);
    }

    private String addChannel(String name) {
        return (String) alerts.saveChannel(map("name", name, "channelType", "WEBHOOK", "config",
                map("webhookUrl", "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook")), "test").get("id");
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    private String rule(String event, String scope, String id, Object threshold) {
        return (String) alerts.saveRule(map("name", "ops", "scopeType", scope, "scopeId", id, "eventType", event,
                "cooldownSeconds", 0, "channelIds", Arrays.asList(channel, channel), "threshold", threshold)).get("id");
    }

    private void record(String run, long generation, String status, Map<String, Object> extra) {
        Map<String, Object> header = map("id", run, "createBy", 3L, "flowId", "flow", "status", status,
                "executionGeneration", generation, "snapshotHash", HASH);
        header.putAll(extra);
        facts.put(run, header);
        new TransactionTemplate(manager).execute(tx -> {
            jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,"
                            + "status,execution_generation,create_by,create_time,update_time)"
                            + " VALUES(?,'flow','v',1,1,?,?,?,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                    run, HASH, status, generation);
            enqueue(run, EtlNotifyOutbox.RUN_TERMINAL);
            return null;
        });
    }

    private void enqueue(String run, String type) {
        Map<String, Object> header = facts.get(run);
        EtlNotifyOutbox.enqueue(jdbc, json, run, (Long) header.get("executionGeneration"), HASH, type,
                map("runId", run, "status", header.get("status")), Timestamp.from(Instant.now()), true);
    }

    private EtlAlertDispatcher dispatcher() {
        return new EtlAlertDispatcher(jdbc, manager, json, facts::get, alerts);
    }

    private int count(String event, String state) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type=? AND status=?",
                Integer.class, event, state);
    }

    private Set<String> sentRuns(String rule) {
        List<String> rows = jdbc.queryForList("SELECT run_id FROM etl_alert_delivery_log WHERE rule_id=? AND status='SENT'",
                String.class, rule);
        assertEquals(rows.size(), new HashSet<>(rows).size(), "duplicate delivery for a single-channel rule");
        return new HashSet<>(rows);
    }

    @Test
    void terminalAndResultMatchTheUnionOnceIncludingTrustedScheduleButNotManualIdempotencyHints() {
        String global = rule("RUN_FAILED", "GLOBAL", null, null);
        String flow = rule("RUN_FAILED", "FLOW", "flow", null);
        String schedule = rule("RUN_FAILED", "SCHEDULE", "one", null);
        String timeout = rule("RUN_TIMEOUT", "SCHEDULE", "one", null);
        String offline = rule("WORKER_OFFLINE", "FLOW", "flow", null);
        rule("RUN_FAILED", "FLOW", "other", null);
        record("a", 12L, "FAILED", map("scheduleId", "one"));
        record("b", 1L, "FAILED", map("scheduleId", "two", "errorCode", "WORKER_EXITED"));
        record("manual", 1L, "FAILED", map("idempotencyKey", "schedule:one", "errorCode", "TIMEOUT"));
        enqueue("b", EtlNotifyOutbox.RUN_RESULT_RECORDED);
        dispatcher().scanOnce();
        assertEquals(8, keys.size());
        assertTrue(sentRuns(timeout).isEmpty());
        facts.get("a").put("errorCode", "TIMEOUT");
        enqueue("a", EtlNotifyOutbox.RUN_RESULT_RECORDED);
        dispatcher().scanOnce();
        dispatcher().scanOnce();
        assertEquals(new HashSet<>(Arrays.asList("a", "b", "manual")), sentRuns(global));
        assertEquals(sentRuns(global), sentRuns(flow));
        assertEquals(Collections.singleton("a"), sentRuns(schedule));
        assertEquals(Collections.singleton("a"), sentRuns(timeout));
        assertEquals(Collections.singleton("b"), sentRuns(offline));
        assertEquals(9, keys.size());
        assertEquals(9, new HashSet<>(keys).size());
        assertEquals(9, count("ALERT_DELIVERY", "A_SENT"));
        assertEquals(3, count("RUN_TERMINAL", "READY"));
        assertEquals(2, count("RUN_RESULT_RECORDED", "READY"));
        assertTrue(messages.stream().anyMatch(m -> m.contains("run=a generation=12 flow=flow schedule=one") && m.contains("rule=" + timeout)));
        assertTrue(messages.stream().noneMatch(m -> m.contains("run=manual") && m.contains("schedule=")));
        for (Map<String, Object> log : alerts.listDeliveries(50)) {
            assertTrue(keys.contains(log.get("deliveryKey")));
            assertEquals("a".equals(log.get("runId")) ? 12L : 1L, log.get("executionGeneration"));
            assertEquals(1, log.get("attempt"));
            assertEquals(204, log.get("httpStatus"));
        }
    }

    @Test
    void lateWorkerResultUsesTheFencedRunStateWhenWorkerStatusDiffers() {
        String failed = rule("RUN_FAILED", "GLOBAL", null, null);
        String rejected = rule("REJECT_THRESHOLD", "FLOW", "flow", map("rejectedRows", 1));
        String offline = rule("WORKER_OFFLINE", "FLOW", "flow", null);
        record("partial", 2L, "PARTIALLY_COMMITTED", map());
        record("cancel", 3L, "CANCELLED", map());
        dispatcher().scanOnce();
        assertEquals(Collections.singleton("partial"), sentRuns(failed));
        assertTrue(sentRuns(rejected).isEmpty());
        // Worker protocol reports FAILED with PARTIALLY_COMMITTED target state, or FAILED with
        // cancellation code. The result observation is not the authoritative terminal state.
        facts.get("partial").put("rejectedRows", 2L);
        facts.get("cancel").put("errorCode", "LEASE_LOST");
        for (String run : Arrays.asList("partial", "cancel")) {
            EtlNotifyOutbox.enqueue(jdbc, json, run, (Long) facts.get(run).get("executionGeneration"), HASH,
                    EtlNotifyOutbox.RUN_RESULT_RECORDED, map("runId", run, "status", "FAILED"), Timestamp.from(Instant.now()), true);
        }
        dispatcher().scanOnce();
        assertEquals(Collections.singleton("partial"), sentRuns(rejected));
        assertEquals(Collections.singleton("partial"), sentRuns(failed));
        assertEquals(Collections.singleton("cancel"), sentRuns(offline));
        assertEquals(2, count("ALERT_RESULT", "A_EXPANDED"));
        assertEquals(3, new HashSet<>(keys).size());
    }

    // Drive the real store through its UNKNOWN transition, immutable evidence checks and settlement.
    // This standalone store has no Spring configuration; opt its terminal fact into alerts explicitly.
    private String unknownRun(EtlFlowStore store, boolean permit) {
        String key = UUID.randomUUID().toString();
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
        graph.putArray("edges");
        for (String kind : Arrays.asList("JDBC_SOURCE", "MAP", "JDBC_SINK")) {
            graph.withArray("nodes").addObject().put("id", kind).put("kind", kind).putObject("config");
        }
        String flow = (String) store.create(7L, "create-" + key, "audit", "", graph).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish-" + key, definition -> {
            ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1);
            snapshot.set("definition", definition.deepCopy());
            snapshot.putArray("connections");
            snapshot.putArray("targetKeys").add(HASH);
            return snapshot;
        }).get("id");
        String run = (String) store.createRun(7L, flow, version, "run-" + key, () -> {}).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
        if (permit) store.recordWritePermit(run, 2L);
        Map<String, Object> state = store.transitionRun(run, 2L, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
        String hash = (String) state.get("snapshotHash");
        EtlNotifyOutbox.enqueue(jdbc, json, run, 2L, hash, EtlNotifyOutbox.RUN_TERMINAL,
                map("runId", run, "status", state.get("status"), "endTime", null), Timestamp.from(Instant.now()), true);
        Instant sampled = Instant.parse((String) state.get("updateTime")).plusSeconds(1);
        for (String phase : Arrays.asList("BASELINE", "RECHECK")) {
            String observation = json.createObjectNode().put("count", permit && "RECHECK".equals(phase) ? 3 : 2)
                    .put("pkDigest", HASH).put("sampledAt", sampled.toString()).toString();
            assertEquals(1, jdbc.update("INSERT INTO t_etl_run_evidence (id,run_id,execution_generation,snapshot_hash,"
                            + "target_key,phase,adapter,verdict_class,observation_json,observation_hash,create_time)"
                            + " VALUES(?,?,2,?,?,?,'COUNT_PK_DIGEST','OBSERVED',?,?,CURRENT_TIMESTAMP)",
                    phase + run, run, hash, HASH, phase, observation, EtlWatermarkStore.hash(observation)));
        }
        return run;
    }

    private void settle(EtlFlowStore store, String run, boolean commit) {
        if (commit) {
            // A prior deployment may already have an audited successful settlement in its backlog.
            // Today's COUNT_PK_DIGEST adapter cannot establish a new commit decision.
            store.transitionRun(run, 2L, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED",
                    EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
            assertEquals(1, jdbc.update("INSERT INTO t_etl_run_reconcile (id,run_id,execution_generation,evidence_id,"
                            + "decision,from_status,to_status,actor_id,create_time) SELECT ?,id,execution_generation,?,"
                            + "'TARGET_COMMIT_CONFIRMED','COMMIT_OUTCOME_UNKNOWN',status,7,end_time FROM t_etl_run WHERE id=?",
                    "legacy-" + run, "RECHECK" + run, run));
            return;
        }
        assertEquals("FAILED", store.reconcileRun(7L, run, 2L, "RECHECK" + run,
                "TARGET_NO_WRITE_CONFIRMED", "audit-" + run).get("toStatus"));
    }

    @Test
    void backlogWithoutResultUsesOnlyTheAuditedSettlementAndSendsFailureOnce() {
        String failed = rule("RUN_FAILED", "GLOBAL", null, null);
        EtlFlowStore store = new EtlFlowStore(jdbc, manager, json);
        String noWrite = unknownRun(store, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run_evidence SET phase='RECHECK:00000001' WHERE id=?", "RECHECK" + noWrite));
        settle(store, noWrite, false);
        String committed = unknownRun(store, true);
        settle(store, committed, true);
        assertEquals(2, count("ALERT_TERMINAL", "A_READY"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reconcile", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class));
        new EtlAlertDispatcher(jdbc, manager, json, store::getRun, alerts).scanOnce();
        new EtlAlertDispatcher(jdbc, manager, json, store::getRun, alerts).scanOnce();
        assertEquals(Collections.singleton(noWrite), sentRuns(failed));
        assertEquals(2, count("ALERT_TERMINAL", "A_EXPANDED"));
        assertEquals(0, count("ALERT_TERMINAL", "A_DEAD"));
        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("run=" + noWrite + " generation=2"));
        assertTrue(messages.get(0).contains("status=FAILED"));
    }

    @Test
    void settlementBetweenFactsReadAndRunLockRequiresFreshFactsInsteadOfRevocation() {
        String failed = rule("RUN_FAILED", "GLOBAL", null, null);
        EtlFlowStore store = new EtlFlowStore(jdbc, manager, json);
        String run = unknownRun(store, false);
        new EtlAlertDispatcher(jdbc, manager, json, id -> {
            Map<String, Object> before = store.getRun(id);
            settle(store, id, false);
            return before;
        }, alerts).scanOnce();
        assertTrue(keys.isEmpty());
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET next_attempt_at=CURRENT_TIMESTAMP"
                + " WHERE run_id=? AND event_type='ALERT_TERMINAL' AND status='A_READY'", run));
        new EtlAlertDispatcher(jdbc, manager, json, store::getRun, alerts).scanOnce();
        assertEquals(Collections.singleton(run), sentRuns(failed));
        assertEquals(1, keys.size());
        assertTrue(messages.get(0).contains("status=FAILED"));
    }

    @Test
    void mismatchesWithoutMatchingAuditDecisionGenerationAndSnapshotRemainInvalid() {
        rule("RUN_FAILED", "GLOBAL", null, null);
        EtlFlowStore store = new EtlFlowStore(jdbc, manager, json);
        String wrongDecision = unknownRun(store, false);
        settle(store, wrongDecision, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run_reconcile SET decision='TARGET_COMMIT_CONFIRMED' WHERE run_id=?", wrongDecision));
        String wrongGeneration = unknownRun(store, false);
        settle(store, wrongGeneration, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run_reconcile SET execution_generation=3 WHERE run_id=?", wrongGeneration));
        String wrongHash = unknownRun(store, false);
        settle(store, wrongHash, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run_evidence SET snapshot_hash='other' WHERE run_id=? AND phase='RECHECK'", wrongHash));
        String wrongRun = unknownRun(store, false);
        settle(store, wrongRun, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run_reconcile SET evidence_id=? WHERE run_id=?", "RECHECK" + wrongDecision, wrongRun));
        String missing = unknownRun(store, false);
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET status='FAILED',end_time=CURRENT_TIMESTAMP WHERE id=?", missing));
        new EtlAlertDispatcher(jdbc, manager, json, store::getRun, alerts).scanOnce();
        assertTrue(keys.isEmpty());
        assertEquals(5, count("ALERT_TERMINAL", "A_DEAD"));
        assertEquals(0, count("ALERT_DELIVERY", "A_SENT"));
    }

    @Test
    void queuedDeliveriesAlsoFenceUnknownSettlementsBeforeRetryingFailedChannels() {
        String failed = rule("RUN_FAILED", "GLOBAL", null, null);
        EtlFlowStore store = new EtlFlowStore(jdbc, manager, json);
        failures.set(3);
        EtlAlertDispatcher scan = new EtlAlertDispatcher(jdbc, manager, json, store::getRun, alerts);
        String noWrite = unknownRun(store, false);
        scan.scanOnce();
        settle(store, noWrite, false);
        String committed = unknownRun(store, true);
        scan.scanOnce();
        settle(store, committed, true);
        String invalid = unknownRun(store, false);
        scan.scanOnce();
        assertEquals(3, count("ALERT_DELIVERY", "A_READY"));
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET status='FAILED',end_time=CURRENT_TIMESTAMP WHERE id=?", invalid));
        for (String id : Arrays.asList(noWrite, committed, invalid)) {
            assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET next_attempt_at=CURRENT_TIMESTAMP"
                    + " WHERE run_id=? AND event_type='ALERT_DELIVERY' AND status='A_READY'", id));
        }
        scan.scanOnce();
        assertEquals(Collections.singleton(noWrite), sentRuns(failed));
        assertEquals(4, keys.size());
        assertEquals(keys.get(0), keys.get(3));
        assertEquals(1, count("ALERT_DELIVERY", "A_SKIPPED"));
        assertEquals(1, count("ALERT_DELIVERY", "A_DEAD"));
    }

    @Test
    void independentStrictThresholdsUseOnlyKnownMeasurements() {
        String low = rule("REJECT_THRESHOLD", "FLOW", "flow", map("rejectedRows", 1));
        String high = rule("REJECT_THRESHOLD", "FLOW", "flow", map("rejectedRows", 3));
        String elapsed = rule("SLA_BREACH", "FLOW", "flow", map("durationMs", 2));
        String faster = rule("SLA_BREACH", "FLOW", "flow", map("durationMs", 1));
        for (int n = 0; n <= 4; n++) {
            record("r" + n, 5, "SUCCEEDED", map("rejectedRows", (long) n, "durationMs", (long) n));
        }
        record("unknown", 2, "SUCCEEDED", map("timeoutMs", 1L, "durationMs", 2L));
        record("known", 1, "SUCCEEDED", map("durationMs", 2L));
        record("missing", 1, "SUCCEEDED", map("timeoutSeconds", 1L));
        dispatcher().scanOnce();
        assertEquals(new HashSet<>(Arrays.asList("r2", "r3", "r4")), sentRuns(low));
        assertEquals(Collections.singleton("r4"), sentRuns(high));
        assertEquals(new HashSet<>(Arrays.asList("r3", "r4")), sentRuns(elapsed));
        assertEquals(new HashSet<>(Arrays.asList("r2", "r3", "r4", "unknown", "known")), sentRuns(faster));
        assertEquals(11, keys.size());
        assertEquals(11, alerts.listDeliveries(50).size());
        assertTrue(messages.stream().anyMatch(m -> m.contains("rejectedRows=4")));
    }

    @Test
    void legacySlaRuleIsVisiblyInvalidAndRetainedWithoutInterpretingTimeoutAsSla() throws Exception {
        assertEquals(1, jdbc.update("INSERT INTO etl_alert_rule (id,name,scope_type,event_type,channel_ids_json,threshold_json)"
                + " VALUES ('legacy','old','GLOBAL','SLA_BREACH',?,NULL)", json.writeValueAsString(Collections.singletonList(channel))));
        String active = rule("SLA_BREACH", "GLOBAL", null, map("durationMs", 1200));
        record("late", 2, "SUCCEEDED", map("durationMs", 2000L, "timeoutSeconds", 1L));
        dispatcher().scanOnce();
        assertEquals(Collections.singleton("late"), sentRuns(active));
        assertTrue(sentRuns("legacy").isEmpty());
        assertEquals(1, keys.size());
        assertEquals(1, count("ALERT_TERMINAL", "A_EXPANDED"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM etl_alert_rule WHERE id='legacy'"
                + " AND threshold_json IS NULL AND enabled=TRUE", Integer.class));
        Map<String, Object> legacy = alerts.listRules().stream().filter(rule -> "legacy".equals(rule.get("id")))
                .findFirst().orElseThrow(AssertionError::new);
        assertNull(legacy.get("threshold"));
        assertEquals(false, legacy.get("thresholdValid"));
    }

    @Test
    void retriesUseSameReceiverKeyAndDoNotSuppressSiblingChannelsOrRepeatCommittedReceipts() {
        String second = addChannel("other");
        alerts.saveRule(map("name", "ops", "eventType", "RUN_FAILED", "cooldownSeconds", 180,
                "channelIds", Arrays.asList(channel, second)));
        record("a", 2, "FAILED", map());
        failures.set(1);
        dispatcher().scanOnce();
        assertEquals(2, keys.size());
        assertEquals(1, count("ALERT_DELIVERY", "A_READY"));
        assertEquals(1, count("ALERT_DELIVERY", "A_SENT"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM etl_alert_delivery_log WHERE status='FAILED' AND http_status=503", Integer.class));
        dispatcher().scanOnce();
        assertEquals(2, keys.size(), "backoff is active");
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET next_attempt_at=CURRENT_TIMESTAMP WHERE dedupe_key=?", keys.get(0)));
        dispatcher().scanOnce();
        assertEquals(3, keys.size());
        assertEquals(keys.get(0), keys.get(2));
        assertNotEquals(keys.get(0), keys.get(1));
        assertTrue(alerts.listDeliveries(10).stream().anyMatch(r -> keys.get(0).equals(r.get("deliveryKey"))
                && "SENT".equals(r.get("status")) && Integer.valueOf(2).equals(r.get("attempt"))));
        // Simulate the interval after committing the receipt but before the outbox acknowledgement.
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET status='A_SENDING',update_time=? WHERE dedupe_key=?",
                Timestamp.from(Instant.now().minusSeconds(601)), keys.get(0)));
        record("b", 2, "FAILED", map());
        dispatcher().scanOnce();
        assertEquals(3, keys.size());
        assertEquals(2, count("ALERT_DELIVERY", "A_SENT"));
        assertEquals(2, count("ALERT_DELIVERY", "A_SUPPRESSED"));
        assertEquals(5, alerts.listDeliveries(20).size());
    }

    @Test
    void expiredLeaseReclaimedButCurrentLeaseAndClosedGateDoNotDispatch() {
        rule("RUN_FAILED", "GLOBAL", null, null);
        record("a", 5, "FAILED", map());
        EtlAlertDispatcher closed = dispatcher();
        closed.configure(new RuntimeExecutionGate(1000), true);
        closed.scanOnce();
        assertEquals(1, count("ALERT_TERMINAL", "A_READY"));
        closed.close();
        closed.scanOnce();
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET status='A_SENDING',attempts=1"
                + " WHERE run_id='a' AND event_type='ALERT_TERMINAL' AND status='A_READY'"));
        dispatcher().scanOnce();
        assertTrue(keys.isEmpty());
        assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET update_time=? WHERE run_id='a' AND status='A_SENDING'",
                Timestamp.from(Instant.now().minusSeconds(601))));
        dispatcher().scanOnce();
        assertEquals(1, keys.size());
        assertEquals(1, count("ALERT_TERMINAL", "A_EXPANDED"));
    }

    @Test
    void rolledBackFactRevokedRunAndStaleGenerationCannotReachAChannel() {
        rule("RUN_FAILED", "GLOBAL", null, null);
        new TransactionTemplate(manager).execute(tx -> {
            record("rolledback", 1, "FAILED", map());
            assertEquals(1, count("ALERT_TERMINAL", "A_READY"));
            tx.setRollbackOnly();
            return null;
        });
        assertEquals(0, count("ALERT_TERMINAL", "A_READY"));
        record("revoked", 1, "FAILED", map());
        assertEquals(1, jdbc.update("UPDATE t_etl_run SET create_by=0 WHERE id='revoked'"));
        record("stale", 1, "FAILED", map());
        facts.get("stale").put("executionGeneration", 2L);
        dispatcher().scanOnce();
        assertEquals(2, count("ALERT_TERMINAL", "A_REVOKED"));
        assertTrue(keys.isEmpty());
        assertTrue(alerts.listDeliveries(5).isEmpty());
    }

    @Test
    void exhaustedDeliveryDoesNotBlockOtherRunsAndDeadLettersRemainVisible() {
        rule("RUN_FAILED", "GLOBAL", null, null);
        failures.set(5);
        record("a", 1, "FAILED", map());
        for (int i = 1; i <= 5; i++) {
            if (i > 1) assertEquals(1, jdbc.update("UPDATE t_etl_notify_outbox SET next_attempt_at=CURRENT_TIMESTAMP"
                    + " WHERE run_id='a' AND status='A_READY' AND event_type='ALERT_DELIVERY'"));
            dispatcher().scanOnce();
            assertEquals(i, keys.size());
        }
        assertEquals(1, new HashSet<>(keys).size());
        assertEquals(1, count("ALERT_DELIVERY", "A_DEAD"));
        assertEquals(5, alerts.listDeliveries(20).size());
        record("b", 1, "FAILED", map());
        dispatcher().scanOnce();
        assertEquals(6, keys.size());
        assertEquals(1, count("ALERT_DELIVERY", "A_SENT"));
    }

    @Test
    void blockedReconciliationAndOverflowDoNotLoseCommittedEventsAcrossCompetingScansAndRestart() throws Exception {
        String global = rule("REJECT_THRESHOLD", "GLOBAL", null, null);
        String flow = rule("REJECT_THRESHOLD", "FLOW", "flow", null);
        EtlFlowStore store = mock(EtlFlowStore.class);
        when(store.getRun(anyString())).thenAnswer(inv -> facts.get(inv.getArgument(0)));
        EtlReconcileService slow = mock(EtlReconcileService.class);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        when(slow.reconcileRun(anyString())).thenAnswer(inv -> {
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            return null;
        });
        EtlRunService runs = new EtlRunService(store, null, null, null, null, null, null, json, "", "");
        runs.setReconcileService(slow);
        ExecutorService pair = Executors.newFixedThreadPool(2);
        try {
            Set<String> expected = new HashSet<>();
            for (int i = 0; i < 70; i++) {
                String run = "batch-" + i;
                expected.add(run);
                record(run, i + 1L, "SUCCEEDED", map("rejectedRows", 2L));
                enqueue(run, EtlNotifyOutbox.RUN_RESULT_RECORDED);
                runs.schedulePostRunNotify(run);
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "both reconciliation workers must be blocked");
            assertEquals(70, count("ALERT_TERMINAL", "A_READY"));
            assertEquals(70, count("ALERT_RESULT", "A_READY"));
            EtlAlertDispatcher first = dispatcher();
            EtlAlertDispatcher second = dispatcher();
            Future<?> a = pair.submit(first::scanOnce);
            Future<?> b = pair.submit(second::scanOnce);
            a.get(20, TimeUnit.SECONDS);
            b.get(20, TimeUnit.SECONDS);
            first.close();
            second.close();
            assertFalse(keys.isEmpty(), "alerts must progress while reconciliation remains blocked");
            dispatcher().scanOnce();
            dispatcher().scanOnce();
            assertEquals(140, keys.size());
            assertEquals(140, new HashSet<>(keys).size());
            assertEquals(140, count("ALERT_DELIVERY", "A_SENT"));
            assertEquals(expected, sentRuns(global));
            assertEquals(expected, sentRuns(flow));
            for (Map<String, Object> log : alerts.listDeliveries(200)) {
                assertEquals(facts.get(log.get("runId")).get("executionGeneration"), log.get("executionGeneration"));
                assertTrue(keys.contains(log.get("deliveryKey")));
            }
        } finally {
            release.countDown();
            pair.shutdownNow();
            runs.close();
        }
    }
}
