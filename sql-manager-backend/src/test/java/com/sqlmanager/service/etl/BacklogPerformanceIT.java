package com.sqlmanager.service.etl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.alert.AlertCenterService;
import com.sqlmanager.service.alert.BacklogChannelSpy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.Constructor;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Explicit A/B only: -Dtest=BacklogPerformanceIT -Ddf28.variant=baseline|candidate test.
 * Alternate revisions in fresh forks with identical JVM limits. Each path runs twice (first/repeat
 * in that VM, fresh H2 each time); retain all DF28 lines. No worker process, network or scheduler
 * sleeps. These are service/transaction measurements, not cron latency or external delivery SLAs.
 */
class BacklogPerformanceIT {
    private static final int HELD = 200, READY = 8, SCANS = 4;
    private static final int CAPACITY = 64, FAILURES = 96;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC);
    private final String variant = System.getProperty("df28.variant", "candidate");
    private final boolean baseline = "baseline".equals(variant);
    private final ObjectMapper json = new ObjectMapper();
    private final Logger spring = (Logger) LoggerFactory.getLogger("org.springframework");
    private final Level originalLevel = spring.getLevel();
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tx;
    private EtlFlowStore store;
    private int sample;

    @BeforeEach
    void open(RepetitionInfo repetition) throws Exception {
        assertTrue(baseline || "candidate".equals(variant), "df28.variant must be baseline or candidate");
        if (spring.isDebugEnabled()) spring.setLevel(Level.INFO); // don't time per-statement console I/O
        sample = repetition.getCurrentRepetition();
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:queue-" + UUID.randomUUID() + ";LOCK_TIMEOUT=10000");
        keepAlive = db.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v11-h2.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new DataSourceTransactionManager(db);
        store = new EtlFlowStore(jdbc, tx, json);
        log("fixture db=fresh h2=%s java=%s processors=%d heapBytes=%d producerThreads=1",
                keepAlive.getMetaData().getDatabaseProductVersion(), System.getProperty("java.version"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
    }

    @AfterEach
    void close() throws Exception {
        spring.setLevel(originalLevel);
        if (keepAlive != null) keepAlive.close();
    }

    private void log(String format, Object... values) {
        System.out.printf(Locale.ROOT, "DF28 variant=%s sample=%d %s%n", variant, sample,
                String.format(Locale.ROOT, format, values));
    }

    private static double ms(long nanos) { return nanos / 1_000_000.0; }

    // Real flow/version, target reservation, generation changes and terminal transaction. Only the
    // published snapshot is a fixture. Distinct targets keep the scheduler test admission-independent.
    private final class Flow {
        final String id, version;

        Flow(int index) {
            ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
            graph.putArray("nodes").addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config");
            graph.withArray("nodes").addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config");
            graph.putArray("edges");
            id = (String) store.create(7L, "create-" + index, "perf-" + index, "", graph).get("id");
            version = (String) store.publish(7L, id, 1L, "publish-" + index, definition -> {
                ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1);
                snapshot.set("definition", definition.deepCopy());
                snapshot.putArray("connections");
                snapshot.putArray("targetKeys").add(String.format(Locale.ROOT, "%064d", index));
                return snapshot;
            }).get("id");
        }

        String terminal(int sequence, boolean success) {
            String run = (String) store.createRun(7L, id, version, "queue-" + sequence, () -> {}).get("id");
            if (!success && sequence % 2 == 0) {
                store.transitionRun(run, 1L, "QUEUED", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
            } else {
                store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
                if (!success) {
                    store.transitionRun(run, 2L, "STARTING", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
                } else {
                    store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
                    store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
                    store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
                }
            }
            return run;
        }
    }

    @RepeatedTest(2)
    void dependencyBacklog() {
        // Exactly one downstream slot per timestamp, one upstream, zero offset. Count real lookups,
        // not the rows a second copy of the scheduler query would have returned.
        Map<Instant, String> slotByWindow = new HashMap<>();
        Set<String> checked = new HashSet<>(), seen = new HashSet<>();
        EtlScheduleStore schedules = new EtlScheduleStore(jdbc, tx, json, CLOCK) {
            @Override public SlotRecord upstreamSlot(String scheduleId, Instant window) {
                String slot = slotByWindow.get(window);
                assertNotNull(slot, "unexpected dependency window");
                checked.add(slot);
                return super.upstreamSlot(scheduleId, window);
            }
        };
        Flow parent = new Flow(1);
        String upstream = schedule(schedules, parent);
        Set<String> ready = new HashSet<>(), blocked = new HashSet<>();
        for (int i = 0; i < HELD + READY; i++) {
            String child = schedule(schedules, new Flow(i + 2));
            schedules.replaceDependencies(7L, child, Collections.singletonList(upstream));
            Instant window = CLOCK.instant().minusSeconds((HELD + READY - i) * 60L);
            String local = window.atOffset(ZoneOffset.UTC).toLocalDateTime().toString();
            String id = schedules.insertSlotIfAbsent(child, child + ":" + window, window, local, "WAITING_DEPENDENCY").id;
            slotByWindow.put(window, id);
            if (i >= HELD) {
                EtlScheduleStore.SlotRecord source = schedules.insertSlotIfAbsent(upstream, upstream + ":" + window,
                        window, local, "PENDING");
                String successfulRun = parent.terminal(i, true);
                if (baseline) {
                    ReflectionTestUtils.invokeMethod(schedules, "markTriggered", source.id, successfulRun);
                } else {
                    ReflectionTestUtils.invokeMethod(EtlScheduleStore.class, "bindTriggered", jdbc, source,
                            successfulRun, CLOCK.instant());
                }
                ready.add(id);
            } else {
                blocked.add(id);
            }
        }
        assertEquals(HELD + READY, count("SELECT COUNT(*) FROM t_etl_schedule_slot WHERE status='WAITING_DEPENDENCY'"));
        assertEquals(READY, count("SELECT COUNT(*) FROM t_etl_run WHERE status='SUCCEEDED'"));
        // Stop at durable admission, without launching a worker. Use the real store so that candidate
        // schedule binding and the run reservation still happen in the same transaction.
        EtlRunService runs = mock(EtlRunService.class);
        Set<String> admissions = new HashSet<>();
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            String key = call.getArgument(3);
            assertTrue(admissions.add(key), "duplicate trigger: " + key);
            return store.createRun(call.getArgument(0), call.getArgument(1), call.getArgument(2), key, () -> {});
        });
        EtlScheduleService service = new EtlScheduleService(schedules, runs, mock(RuntimeExecutionGate.class), CLOCK);
        Set<String> triggered = new HashSet<>();
        long begin = System.nanoTime(), maxWait = 0;
        int lastRound = 0, bySecond = 0;
        for (int round = 1; round <= SCANS; round++) {
            checked.clear();
            long start = System.nanoTime();
            service.scanOnce();
            long end = System.nanoTime();
            int prior = seen.size();
            seen.addAll(checked);
            List<String> bound = jdbc.queryForList("SELECT s.id FROM t_etl_schedule_slot s JOIN t_etl_run r ON r.id=s.run_id "
                    + "WHERE s.schedule_id<>? AND s.status='TRIGGERED' AND r.status='QUEUED'", String.class, upstream);
            int newlyBound = bound.size() - triggered.size();
            if (triggered.size() < READY) {
                maxWait = end - begin; // all eight ready at start; right-censored if not yet admitted
                lastRound = round;
            }
            triggered.addAll(bound);
            if (round == 2) bySecond = triggered.size();
            log("F03 round=%d scanMs=%.3f distinctSlots=%d firstSeen=%d cumulative=%d newRuns=%d readyLeft=%d "
                            + "maxReadyWaitMs=%.3f waitRounds=%d censored=%s", round, ms(end - start), checked.size(),
                    seen.size() - prior, seen.size(), newlyBound, READY - triggered.size(), ms(maxWait), lastRound,
                    triggered.size() < READY);
            assertFalse(checked.isEmpty());
            if (baseline) assertEquals(blocked, checked, "baseline must revisit the same 200 IDs");
            assertTrue(ready.containsAll(bound), "a blocked slot ran");
            assertEquals(triggered.size(), bound.size());
            assertEquals(triggered.size(), admissions.size());
            assertEquals(triggered.size(), count("SELECT COUNT(DISTINCT run_id) FROM t_etl_schedule_slot "
                    + "WHERE schedule_id<>? AND status='TRIGGERED'", upstream));
        }
        assertEquals(HELD + READY - triggered.size(), count("SELECT COUNT(*) FROM t_etl_schedule_slot "
                + "WHERE status='WAITING_DEPENDENCY' AND run_id IS NULL"));
        assertEquals(baseline ? HELD : HELD + READY, seen.size());
        assertEquals(baseline ? 0 : READY, bySecond, "ready slots must progress within two scans");
        assertEquals(baseline ? Collections.emptySet() : ready, triggered);
    }

    private String schedule(EtlScheduleStore schedules, Flow flow) {
        String id = (String) schedules.create(7L, flow.id, flow.id, flow.version, "0 * * * * *", "UTC", null,
                "SKIP", 60L, 10, "ALLOW", true).get("id");
        schedules.updateCursor(id, CLOCK.instant()); // fixed backlog only, no new cron occurrences
        return id;
    }

    private int count(String sql, Object... args) { return jdbc.queryForObject(sql, Integer.class, args); }

    @RepeatedTest(2)
    void terminalBacklog() throws Exception {
        Inbox inbox = new Inbox();
        BacklogChannelSpy alerts = new BacklogChannelSpy(jdbc, json, inbox::send);
        inbox.rule(alerts, "a@df28.invalid");
        inbox.rule(alerts, "b@df28.invalid");
        Flow flow = new Flow(1);
        CountDownLatch first = new CountDownLatch(1), both = new CountDownLatch(2), release = new CountDownLatch(1);
        EtlReconcileService slow = mock(EtlReconcileService.class);
        when(slow.reconcileRun(anyString())).thenAnswer(call -> {
            first.countDown();
            both.countDown();
            assertTrue(release.await(90, TimeUnit.SECONDS), "slow reconcile timed out");
            return Collections.emptyMap();
        });
        long begin, releaseAt;
        int beforeRestart;
        Set<String> retained = new HashSet<>();
        try (RuntimeInstance running = new RuntimeInstance(alerts, slow)) {
            running.post(flow.terminal(0, true));
            assertTrue(first.await(10, TimeUnit.SECONDS), "no slow consumer");
            begin = System.nanoTime();
            for (int i = 1; i <= FAILURES; i++) {
                String run = flow.terminal(i, false);
                Set<String> routes = inbox.expect(run, i % 2 == 0 ? 1 : 2);
                if (i > FAILURES - CAPACITY) retained.addAll(routes);
                running.post(run);
                if (i == CAPACITY) {
                    // The pool starts its second worker only when the 64-place queue is full.
                    running.post(flow.terminal(FAILURES + 1, true));
                    assertTrue(both.await(10, TimeUnit.SECONDS), "second consumer did not block");
                }
            }
            long loaded = System.nanoTime();
            int depth = running.pool.getQueue().size();
            assertEquals(CAPACITY, depth);
            assertEquals(2, running.pool.getActiveCount());
            assertEquals(FAILURES, count("SELECT COUNT(*) FROM t_etl_run WHERE status='FAILED'"));
            assertEquals(FAILURES + 2, count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type='RUN_TERMINAL'"));
            int facts = count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type='ALERT_TERMINAL'");
            assertEquals(baseline ? 0 : FAILURES + 2, facts);
            long dispatch = System.nanoTime();
            running.scan(); // one dispatcher pass while both reconciliations are still blocked
            double passMs = ms(System.nanoTime() - dispatch);
            int whileBlocked = inbox.sent.size();
            log("F15 loadMs=%.3f terminalRuns=%d expected=%d active=%d queue=%d alertFacts=%d "
                            + "sentWhileBlocked=%d dbPending=%d legacyTerminalRows=%d firstPassMs=%.3f", ms(loaded - begin),
                    FAILURES + 2, inbox.expected.size(), running.pool.getActiveCount(), depth, facts, whileBlocked,
                    pending(), count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type='RUN_TERMINAL'"), passMs);
            assertEquals(2, running.pool.getActiveCount());
            if (baseline) assertEquals(0, whileBlocked);
            else {
                assertTrue(whileBlocked > 0 && pending() > 0, "require progress AND durable restart backlog");
                assertEquals(1, count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type='ALERT_DELIVERY' "
                        + "AND status='A_READY' AND attempts=1 AND next_attempt_at IS NOT NULL"));
            }
            releaseAt = System.nanoTime();
            release.countDown();
            running.drain(); // drain even the old in-memory queue; shutdown must not create the observed loss
            beforeRestart = inbox.sent.size();
            long discardedHooks = FAILURES + 2L - running.pool.getCompletedTaskCount();
            log("F15 beforeRestart=%d attempts=%d dbPending=%d releaseDrainMs=%.3f discardedPostRunTasks=%d",
                    beforeRestart, inbox.attempts, pending(), ms(System.nanoTime() - releaseAt), discardedHooks);
            assertEquals(FAILURES - CAPACITY, discardedHooks);
            if (baseline) assertEquals(retained, inbox.tried, "oldest failed runs were evicted");
        } finally {
            release.countDown();
        }
        assertTrue(beforeRestart > 0 && beforeRestart < inbox.expected.size());
        long reboot = System.nanoTime();
        store = new EtlFlowStore(jdbc, tx, json);
        try (RuntimeInstance restarted = new RuntimeInstance(new BacklogChannelSpy(jdbc, json, inbox::send), slow)) {
            double restartMs = ms(System.nanoTime() - reboot);
            for (int pass = 1; pass <= 4 && pending() > 0; pass++) {
                // Honor production backoff. No UPDATE of pending rows or synthetic redelivery.
                Timestamp due = jdbc.queryForObject("SELECT MIN(next_attempt_at) FROM t_etl_notify_outbox "
                        + "WHERE status='A_READY'", Timestamp.class);
                if (due != null && count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE status='A_READY' "
                        + "AND next_attempt_at IS NULL") == 0) {
                    long delay = Math.max(0, due.getTime() - System.currentTimeMillis() + 2);
                    assertTrue(delay < 15000, "unexpected retry delay");
                    TimeUnit.MILLISECONDS.sleep(delay);
                }
                long scan = System.nanoTime();
                restarted.scan();
                log("F15 pass=%d scanMs=%.3f delivered=%d pending=%d elapsedSinceRestartMs=%.3f", pass,
                        ms(System.nanoTime() - scan), inbox.sent.size(), pending(), ms(System.nanoTime() - reboot));
            }
            restarted.drain();
            long settled = System.nanoTime();
            int previousAttempts = inbox.attempts;
            restarted.scan(); // a further replay must not duplicate successful deliveries
            assertEquals(previousAttempts, inbox.attempts);
            int debt = pending();
            int dropped = inbox.expected.size() - inbox.tried.size();
            int missing = inbox.expected.size() - inbox.sent.size();
            int retries = inbox.attempts - inbox.tried.size();
            int dead = count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE status='A_DEAD'");
            log("F15 expected=%d sent=%d recoveredAfterRestart=%d attempts=%d retries=%d duplicates=%d "
                            + "neverAttempted=%d missing=%d lossRate=%.6f dbPending=%d dead=%d restartMs=%.3f "
                            + "settleMs=%.3f recoveryMs=%s totalMs=%.3f", inbox.expected.size(), inbox.sent.size(),
                    inbox.sent.size() - beforeRestart, inbox.attempts, retries, inbox.duplicates, dropped, missing,
                    (double) missing / inbox.expected.size(), debt, dead, restartMs, ms(settled - reboot),
                    missing == 0 && debt == 0 ? String.format(Locale.ROOT, "%.3f", ms(settled - releaseAt)) : "NA",
                    ms(settled - begin));
            assertEquals(0, debt + dead + inbox.duplicates);
            assertEquals(FAILURES * 2, inbox.expected.size());
            assertEquals(1, count("SELECT COUNT(*) FROM etl_alert_delivery_log WHERE status='FAILED'"));
            assertEquals(inbox.attempts, count("SELECT COUNT(*) FROM etl_alert_delivery_log"));
            List<String> logs = jdbc.query("SELECT d.run_id,r.execution_generation,d.rule_id,d.channel_id "
                            + "FROM etl_alert_delivery_log d JOIN t_etl_run r ON r.id=d.run_id WHERE d.status='SENT'",
                    (rs, row) -> rs.getString(1) + ":" + rs.getLong(2) + ":" + rs.getString(3) + ":" + rs.getString(4));
            assertEquals(inbox.sent.size(), logs.size());
            assertEquals(inbox.sent, new HashSet<>(logs));
            assertEquals(baseline ? 0 : 1, retries);
            if (baseline) {
                assertEquals((FAILURES - CAPACITY) * 2, dropped);
                assertEquals(dropped + 1, missing);
                assertEquals(beforeRestart, inbox.sent.size());
            } else {
                assertEquals(inbox.expected, inbox.sent);
                assertEquals(inbox.expected.size(), new HashSet<>(inbox.deliveryIds.values()).size());
                assertEquals(inbox.expected.size(), count("SELECT COUNT(*) FROM t_etl_notify_outbox "
                        + "WHERE event_type='ALERT_DELIVERY' AND status='A_SENT'"));
                assertEquals(inbox.expected.size() + retries, count("SELECT SUM(attempts) FROM t_etl_notify_outbox "
                        + "WHERE event_type='ALERT_DELIVERY'"));
            }
        }
    }

    private int pending() {
        return count("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE status IN ('A_READY','A_SENDING')");
    }

    /** True restart of service objects against the same H2, not a JVM or database restart. Only the
     * test sink is retained. Reflection bridges the private legacy hook and the new dispatcher API. */
    private final class RuntimeInstance implements AutoCloseable {
        private final EtlRunService runs;
        private final ThreadPoolExecutor pool;
        private final Object dispatcher;

        RuntimeInstance(AlertCenterService alerts, EtlReconcileService slow) throws Exception {
            if (!baseline) ReflectionTestUtils.invokeMethod(store, "setAlertsEnabled", true);
            RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
            when(gate.isReady()).thenReturn(true);
            runs = new EtlRunService(store, null, null, null, null, new EtlAdmissionGuard(store, jdbc, gate, null),
                    null, null, gate, json, "", "");
            runs.setAutoReconcileEnabled(true);
            runs.setReconcileService(slow);
            if (baseline) ReflectionTestUtils.invokeMethod(runs, "setAlertCenterService", alerts);
            pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(runs, "postRunNotifier");
            runs.recoverUnfinishedRuns();
            if (baseline) dispatcher = null;
            else {
                String pkg = EtlFlowStore.class.getPackage().getName();
                Constructor<?> constructor = Class.forName(pkg + ".EtlAlertDispatcher").getDeclaredConstructor(
                        JdbcTemplate.class, PlatformTransactionManager.class, ObjectMapper.class,
                        Class.forName(pkg + ".EtlAlertFacts"), AlertCenterService.class);
                dispatcher = constructor.newInstance(jdbc, tx, json, store, alerts);
            }
        }

        void post(String run) { ReflectionTestUtils.invokeMethod(runs, "schedulePostRunNotify", run); }
        void scan() { if (dispatcher != null) ReflectionTestUtils.invokeMethod(dispatcher, "scanOnce"); }
        void drain() throws InterruptedException {
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "post-run queue did not drain");
        }
        @Override public void close() {
            try { if (dispatcher != null) ReflectionTestUtils.invokeMethod(dispatcher, "close"); }
            finally { runs.close(); }
        }
    }

    /** One distinct mailbox per rule lets us identify legacy messages lacking a rule or generation.
     * Refuse exactly the first SMTP attempt; measure retries by actual calls, not outbox row count. */
    private final class Inbox {
        final Pattern runToken = Pattern.compile("\\brun[= ]([0-9a-f-]{36})\\b");
        final Map<String, String> routes = new HashMap<>(), deliveryIds = new HashMap<>();
        final Map<String, Integer> generations = new HashMap<>();
        final Set<String> expected = new HashSet<>(), tried = new HashSet<>(), sent = new HashSet<>();
        int attempts, duplicates;

        void rule(AlertCenterService alerts, String mailbox) {
            Map<String, Object> config = new HashMap<>(), channel = new HashMap<>(), rule = new HashMap<>();
            config.put("smtpHost", "192.0.2.1"); // numeric TEST-NET, transport overridden; no DNS
            config.put("to", mailbox);
            channel.put("name", mailbox);
            channel.put("channelType", "EMAIL");
            channel.put("config", config);
            String channelId = (String) alerts.saveChannel(channel, "fixture").get("id");
            rule.put("name", mailbox);
            rule.put("eventType", "RUN_FAILED");
            rule.put("scopeType", "GLOBAL");
            rule.put("channelIds", Collections.singletonList(channelId));
            rule.put("cooldownSeconds", 0);
            routes.put(mailbox, alerts.saveRule(rule).get("id") + ":" + channelId);
        }

        Set<String> expect(String run, int generation) {
            generations.put(run, generation);
            Set<String> deliveries = new HashSet<>();
            for (String route : routes.values()) deliveries.add(run + ":" + generation + ":" + route);
            expected.addAll(deliveries);
            return deliveries;
        }

        synchronized int send(String to, String body) {
            Matcher match = runToken.matcher(body);
            assertTrue(match.find(), "missing run ID");
            String run = match.group(1), route = routes.get(to);
            String key = run + ":" + generations.get(run) + ":" + route;
            assertTrue(expected.contains(key), "unexpected delivery: " + key);
            if (!baseline) {
                assertTrue(body.contains(" generation=" + generations.get(run) + " "));
                assertTrue(body.contains(" rule=" + route.split(":")[0] + " "));
                Matcher delivery = Pattern.compile("\\bdelivery=(\\S+)").matcher(body);
                assertTrue(delivery.find(), "missing delivery ID");
                String old = deliveryIds.put(key, delivery.group(1));
                if (old != null) assertEquals(old, delivery.group(1), "retry changed delivery ID");
            }
            tried.add(key);
            if (++attempts == 1) return 451;
            if (!sent.add(key)) duplicates++;
            return 250;
        }
    }
}
