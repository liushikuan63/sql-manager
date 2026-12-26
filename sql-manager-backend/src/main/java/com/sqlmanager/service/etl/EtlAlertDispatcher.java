package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.alert.AlertCenterService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Independent durable subscriber, not a fallback for the legacy LOG/FILE/WEBHOOK sink.
 * Each fact expands transactionally to a set of rule/channel deliveries. Only deliveries
 * perform I/O, outside that transaction, and every claim/ack is fenced by its attempt.
 */
@Component
public class EtlAlertDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(EtlAlertDispatcher.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final int BATCH = 128;
    private static final int LEASE_SECONDS = 600;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final EtlAlertFacts reader;
    private final AlertCenterService alerts;
    private ScheduledExecutorService worker;
    private RuntimeExecutionGate gate;
    private boolean enabled = true;
    private volatile boolean closed;

    @Autowired
    void configure(RuntimeExecutionGate gate, @Value("${sql-manager.alerts.terminal-enabled:true}") boolean enabled) {
        this.gate = gate;
        this.enabled = enabled;
    }

    private boolean ready() {
        return enabled && !closed && !Thread.currentThread().isInterrupted() && (gate == null || gate.isReady());
    }

    public EtlAlertDispatcher(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                              EtlAlertFacts reader, AlertCenterService alerts) {
        this.jdbc = jdbc;
        this.json = json;
        this.reader = reader;
        this.alerts = alerts;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!enabled || closed || worker != null) return;
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "etl-terminal-alerts");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                scanOnce();
            } catch (RuntimeException unavailable) {
                LOG.warn("ETL alert scan interrupted; outstanding intents remain in the outbox");
            }
        }, 1, 3, TimeUnit.SECONDS);
    }

    @PreDestroy
    public synchronized void close() {
        closed = true;
        if (worker != null) worker.shutdownNow();
    }

    /** No in-memory work queue. Bounded passes avoid starving retries behind new terminal facts. */
    public void scanOnce() {
        if (ready()) drain(false);
        if (ready()) drain(true);
    }

    private void drain(boolean deliveries) {
        String events = deliveries ? "event_type='ALERT_DELIVERY'" : "event_type IN ('ALERT_TERMINAL','ALERT_RESULT')";
        Instant now = Instant.now();
        List<Intent> rows = jdbc.query("SELECT id,run_id,execution_generation,snapshot_hash,event_type,dedupe_key,"
                        + "payload_json,status,attempts FROM t_etl_notify_outbox WHERE " + events
                        + " AND ((status='A_READY' AND (next_attempt_at IS NULL OR next_attempt_at<=?))"
                        + " OR (status='A_SENDING' AND update_time<?)) ORDER BY create_time,id LIMIT ?",
                (r, i) -> new Intent(r.getString(1), r.getString(2), r.getLong(3), r.getString(4), r.getString(5),
                        r.getString(6), r.getString(7), r.getString(8), r.getInt(9)),
                Timestamp.from(now), Timestamp.from(now.minusSeconds(LEASE_SECONDS)), BATCH);
        for (Intent row : rows) {
            if (!ready()) return;
            Instant claim = Instant.now();
            if (jdbc.update("UPDATE t_etl_notify_outbox SET status='A_SENDING',attempts=attempts+1,update_time=?"
                            + " WHERE id=? AND status=? AND attempts=? AND (next_attempt_at IS NULL OR next_attempt_at<=?)"
                            + " AND (status='A_READY' OR update_time<?)", Timestamp.from(claim), row.id, row.status,
                    row.attempt - 1, Timestamp.from(claim), Timestamp.from(claim.minusSeconds(LEASE_SECONDS))) != 1) continue;
            try {
                if (deliveries) deliver(row);
                else expand(row);
            } catch (EtlFlowException failure) {
                if (failure.getStatus() == 404) finish(row, "A_REVOKED", "RUN_REVOKED", null);
                else retry(row, "ALERT_FACTS_UNAVAILABLE");
            } catch (Exception failure) {
                retry(row, "ALERT_PROCESSING_FAILED");
            }
        }
    }

    private Map<String, Object> currentFacts(Intent row) {
        Map<String, Object> facts = reader.getRunFacts(row.run);
        if (facts == null || !row.run.equals(facts.get("id")) || !(facts.get("executionGeneration") instanceof Number)
                || facts.get("snapshotHash") == null || facts.get("status") == null) {
            retry(row, "ALERT_FACTS_INCOMPLETE");
            return null;
        }
        if (!row.hash.equals(facts.get("snapshotHash"))
                || ((Number) facts.get("executionGeneration")).longValue() != row.generation
                || !Arrays.asList("SUCCEEDED", "FAILED", "PARTIALLY_COMMITTED", "COMMIT_OUTCOME_UNKNOWN", "CANCELLED")
                        .contains(facts.get("status"))) {
            finish(row, "A_REVOKED", "RUN_REVOKED_OR_STALE", null);
            return null;
        }
        return facts;
    }

    private void expand(Intent row) throws Exception {
        if (row.attempt > MAX_ATTEMPTS) {
            finish(row, "A_DEAD", "ALERT_LEASE_EXHAUSTED", null);
            return;
        }
        Map<String, Object> facts = currentFacts(row);
        if (facts == null) return;
        JsonNode payload = json.readTree(row.payload);
        // A worker result (e.g. FAILED for a partial commit) is not the supervisor's terminal fact.
        if (!row.run.equals(payload.path("runId").asText()) || !payload.path("status").isTextual()
                || !row.key.equals(EtlNotifyOutbox.dedupeKey(row.run, row.type, row.generation, row.hash))) {
            finish(row, "A_DEAD", "ALERT_FACT_INVALID", null);
            return;
        }
        transactions.execute(tx -> {
            // Serialize sibling fact expansion, without ever holding a run lock during a channel call.
            if (!liveRun(row, facts, true)) return null;
            Timestamp now = Timestamp.from(Instant.now());
            alerts.forEachTerminalTarget(facts, (event, ruleId, channelId) -> EtlNotifyOutbox.enqueueDelivery(
                    jdbc, json, row.run, row.generation, row.hash, event, ruleId, channelId, now));
            if (!finish(row, "A_EXPANDED", null, null)) tx.setRollbackOnly();
            return null;
        });
    }

    private boolean liveRun(Intent row, Map<String, Object> facts, boolean lock) {
        List<String> states = jdbc.queryForList("SELECT status FROM t_etl_run WHERE id=? AND execution_generation=?"
                        + " AND snapshot_hash=? AND create_by>0" + (lock ? " FOR UPDATE" : ""),
                String.class, row.run, row.generation, row.hash);
        if (states.isEmpty()) {
            finish(row, "A_REVOKED", "RUN_REVOKED_OR_STALE", null);
            return false;
        }
        String current = states.get(0);
        String original = terminalStatus(row);
        if (!current.equals(original) && !("COMMIT_OUTCOME_UNKNOWN".equals(original) && auditedSettlement(row, current))) {
            finish(row, "A_DEAD", "ALERT_FACT_INVALID", null);
            return false;
        }
        if (!current.equals(facts.get("status"))) {
            // Settlement raced the facts read. getRunFacts takes a separate transaction and row
            // lock: never invoke it inside expansion's lock or send using pre-settlement metrics.
            retry(row, "ALERT_FACTS_CHANGED");
            return false;
        }
        return true;
    }

    // Queued deliveries and late results must not bypass the original transition's identity.
    // RUN_TERMINAL is also present when alerts were enabled only after the terminal transition.
    private String terminalStatus(Intent row) {
        String encoded = row.payload;
        if (!EtlNotifyOutbox.ALERT_TERMINAL.equals(row.type)) {
            String type = EtlNotifyOutbox.RUN_TERMINAL;
            List<String> payloads = jdbc.queryForList("SELECT payload_json FROM t_etl_notify_outbox WHERE dedupe_key=?"
                            + " AND run_id=? AND execution_generation=? AND snapshot_hash=? AND event_type=?",
                    String.class, EtlNotifyOutbox.dedupeKey(row.run, type, row.generation, row.hash),
                    row.run, row.generation, row.hash, type);
            if (payloads.isEmpty()) return null;
            encoded = payloads.get(0);
        }
        try {
            JsonNode terminal = json.readTree(encoded);
            return terminal != null && row.run.equals(terminal.path("runId").textValue())
                    ? terminal.path("status").textValue() : null;
        } catch (java.io.IOException invalid) {
            return null;
        }
    }

    private boolean auditedSettlement(Intent row, String current) {
        String decision;
        if ("FAILED".equals(current)) decision = "TARGET_NO_WRITE_CONFIRMED";
        else if ("SUCCEEDED".equals(current)) decision = "TARGET_COMMIT_CONFIRMED";
        else return false;
        // reconcileRun validated the observations and write permit at settlement. Bind its
        // immutable audit and evidence pair to this exact snapshot, not to today's freshness window.
        return jdbc.queryForList("SELECT e.phase FROM t_etl_run_reconcile a"
                        + " JOIN t_etl_run r ON r.id=a.run_id AND r.execution_generation=a.execution_generation"
                        + " AND r.status=a.to_status AND r.end_time=a.create_time"
                        + " JOIN t_etl_run_evidence e ON e.id=a.evidence_id AND e.run_id=r.id"
                        + " AND e.execution_generation=r.execution_generation AND e.snapshot_hash=r.snapshot_hash"
                        + " AND e.verdict_class='OBSERVED' AND e.adapter='COUNT_PK_DIGEST'"
                        + " JOIN t_etl_run_evidence b ON b.run_id=e.run_id AND b.execution_generation=e.execution_generation"
                        + " AND b.snapshot_hash=e.snapshot_hash AND b.target_key=e.target_key"
                        + " AND b.phase='BASELINE' AND b.verdict_class='OBSERVED' AND b.adapter=e.adapter"
                        + " WHERE r.id=? AND r.execution_generation=? AND r.snapshot_hash=? AND a.actor_id>0"
                        + " AND a.from_status='COMMIT_OUTCOME_UNKNOWN' AND a.to_status=? AND a.decision=?",
                String.class, row.run, row.generation, row.hash, current, decision)
                .stream().anyMatch(EtlRunEvidenceStore::isRecheck);
    }

    private void deliver(Intent row) throws Exception {
        JsonNode target = json.readTree(row.payload);
        String event = target.path("eventType").asText();
        String rule = target.path("ruleId").asText();
        String channel = target.path("channelId").asText();
        if (rule.isEmpty() || channel.isEmpty() || !row.key.equals(EtlNotifyOutbox.deliveryKey(
                row.run, row.generation, event, rule, channel))) {
            finish(row, "A_DEAD", "ALERT_TARGET_INVALID", null);
            return;
        }
        String result = alerts.terminalReceipt(row.key, row.generation);
        if (result == null) {
            if (row.attempt > MAX_ATTEMPTS) {
                finish(row, "A_DEAD", "ALERT_LEASE_EXHAUSTED", null);
                return;
            }
            Map<String, Object> facts = currentFacts(row);
            if (facts == null) return;
            if (!liveRun(row, facts, false)) return;
            if (!ready()) return; // Lost ownership: leave the claim for lease recovery.
            result = alerts.dispatchTerminal(facts, event, rule, channel, row.key, row.attempt);
        }
        switch (result) {
            case "SENT": finish(row, "A_SENT", null, null); break;
            case "SUPPRESSED_COOLDOWN": finish(row, "A_SUPPRESSED", result, null); break;
            case "SKIPPED_DISABLED": finish(row, "A_SKIPPED", result, null); break;
            default: retry(row, "ALERT_CHANNEL_FAILED");
        }
    }

    private void retry(Intent row, String code) {
        if (row.attempt >= MAX_ATTEMPTS) {
            finish(row, "A_DEAD", code, null);
        } else {
            finish(row, "A_READY", code, Timestamp.from(Instant.now().plusSeconds(EtlNotifyDispatcher.backoff(row.attempt))));
        }
    }

    private boolean finish(Intent row, String state, String code, Timestamp next) {
        int count = jdbc.update("UPDATE t_etl_notify_outbox SET status=?,last_error=?,next_attempt_at=?,update_time=?"
                        + " WHERE id=? AND status='A_SENDING' AND attempts=?", state, code, next,
                Timestamp.from(Instant.now()), row.id, row.attempt);
        if (count == 1 && "A_DEAD".equals(state)) LOG.warn("ETL alert exhausted id={} code={}", row.id, code);
        return count == 1;
    }

    private static final class Intent {
        final String id, run, hash, type, key, payload, status;
        final long generation;
        final int attempt;

        Intent(String id, String run, long generation, String hash, String type, String key, String payload,
               String status, int previousAttempts) {
            this.id = id;
            this.run = run;
            this.generation = generation;
            this.hash = hash;
            this.type = type;
            this.key = key;
            this.payload = payload;
            this.status = status;
            this.attempt = previousAttempts + 1;
        }
    }
}
