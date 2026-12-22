package com.sqlmanager.service.etl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.alert.AlertCenterService;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit -Dtest=ScheduledRunAlertIT: disposable DF28 PostgreSQL 16 (destroyed by the runner),
 * in-memory H2 control plane, packaged Java 21 workers and a test-only loopback webhook.
 * No background scanners: the test controls when the durable facts become eligible for dispatch.
 */
@Timeout(180)
class ScheduledRunAlertIT extends EtlResultSummaryFixture {
    private static final long ACTOR = 7L;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private final RuntimeExecutionGate gate = TestExecutionGate.ready();
    private final BlockingQueue<Process> children = new LinkedBlockingQueue<>();
    private final Map<String, JsonNode> received = new ConcurrentHashMap<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String source = "df28_joint_in_" + suffix;
    private final String sink = "df28_joint_out_" + suffix;
    private final ObjectNode parameters = json.createObjectNode().put("low", "0");
    private String flow, version, snapshotHash;
    private DataSourceTransactionManager transactions;
    private DataSourceMapper sources;
    private JdbcConnectionFactory connections;

    @BeforeEach void prepareAlerts() {
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v11-h2.sql"),
                new ClassPathResource("sql/migration/v12-h2.sql")).execute(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        store.setAlertsEnabled(true);
    }

    @Test void failedTerminalEnqueueAlsoRollsBackRecovery() throws Exception {
        String run = runIn("QUEUED");
        jdbc.execute("ALTER TABLE t_etl_notify_outbox ADD CONSTRAINT refuse_terminal CHECK (event_type <> 'ALERT_TERMINAL')");
        EtlRunService service = new EtlRunService(store, null, null, admission(), null, null, gate, json, "", "");
        try {
            assertCode("ETL_RECOVERY_FAILED", 503, service::recoverUnfinishedRuns);
            assertFalse(gate.isReady());
            assertEquals("QUEUED", newStore().getRun(run).get("status"));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE run_id=?", Integer.class, run));
        } finally {
            service.close();
        }
    }

    private EtlAdmissionGuard admission() {
        return new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
    }

    @Test void twoSchedulesAndManualFailureReachOnlyTheirOwnRules() throws Exception {
        String workerJava = required("DF28_WORKER_JAVA");
        String workerJar = required("DF28_WORKER_JAR");
        assertTrue(required("DF28_PG_CONTAINER").startsWith("df28-"));
        int port = Integer.parseInt(required("DF28_PG_PORT"));
        assertTrue(port >= 10000 && port <= 65535);
        assertEquals("df28_it", required("DF28_PG_DATABASE"));
        assertEquals("df28_owner", required("DF28_PG_USER"));
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/df28_it?connectTimeout=5&socketTimeout=15";
        try (Connection db = DriverManager.getConnection(url, "df28_owner", required("DF28_PG_PASSWORD"));
             Statement setup = db.createStatement()) {
            assertEquals(16, db.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", db.getCatalog());
            assertEquals("df28_owner", db.getMetaData().getUserName());
            DataSourcePasswordCipher cipher = prepareFixtures(db, setup, port);
            EtlFileStore files = new EtlFileStore("");
            EtlHttpPolicy http = new EtlHttpPolicy("");
            DataSourceCredentialResolver credentials = new DataSourceCredentialResolver(cipher);
            connections = new JdbcConnectionFactory(credentials, gate, null);
            EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, connections, gate, files, http);
            compiler.setCredentialResolver(credentials);
            flow = (String) store.create(ACTOR, "create", "Scheduled rollback", "", graph()).get("id");
            Map<String, Object> published = store.publish(ACTOR, flow, 1L, "publish", compiler::compile);
            version = (String) published.get("id");
            snapshotHash = (String) published.get("snapshotHash");
            assertNotNull(snapshotHash);
            EtlRunService runs = new EtlRunService(store, files, http, admission(), sources, cipher, gate, json,
                    workerJava, workerJar) {
                @Override Process startWorker(String[] command, boolean reject) throws IOException {
                    Process child = super.startWorker(command, reject);
                    children.add(child);
                    return child;
                }
            };
            try {
                runs.setDataSourceCredentialResolver(credentials);
                runs.recoverUnfinishedRuns();
                exerciseSchedules(runs, setup);
            } finally {
                runs.close();
            }
        }
    }

    private void exerciseSchedules(EtlRunService runs, Statement setup) throws Exception {
        EtlScheduleStore schedules = new EtlScheduleStore(jdbc, transactions, json, Clock.fixed(START, ZoneOffset.UTC));
        String first = schedule(schedules, 1);
        String second = schedule(schedules, 2);
        Map<String, List<String>> bindings = new LinkedHashMap<>();
        // This listener only observes the INSERT transaction. A post-commit slot patch is too late.
        store.setRunInsertListener((id, flowId, versionId, frozen) -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(flow, flowId);
            assertEquals(version, versionId);
            bindings.put(id, jdbc.queryForList("SELECT s.schedule_id FROM t_etl_schedule_slot s "
                    + "JOIN t_etl_run r ON r.id=s.run_id WHERE s.run_id=? AND s.status='TRIGGERED' "
                    + "AND r.status='QUEUED' AND r.execution_generation=1", String.class, id));
        });
        AlertCenterService alerts = new AlertCenterService(jdbc, json);
        HttpServer receiver = receiver();
        try {
            // Explicitly allowed only on this isolated instance, never a change to application defaults.
            alerts.setAllowPrivateWebhooks(true);
            Map<String, Object> hook = new LinkedHashMap<>();
            hook.put("channelType", "WEBHOOK");
            hook.put("name", "Joint test");
            hook.put("config", Collections.singletonMap("webhookUrl", "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook"));
            String channel = (String) alerts.saveChannel(hook, "tester").get("id");
            String global = rule(alerts, channel, null);
            String scoped = rule(alerts, channel, first);
            Map<String, String> origins = new LinkedHashMap<>();
            for (String schedule : Arrays.asList(first, second)) {
                Clock due = Clock.fixed(START.plusSeconds(first.equals(schedule) ? 60 : 120), ZoneOffset.UTC);
                EtlScheduleService scanner = new EtlScheduleService(schedules, runs, gate, due);
                scanner.scanOnce();
                String run = jdbc.queryForObject("SELECT run_id FROM t_etl_schedule_slot WHERE schedule_id=? "
                        + "AND status='TRIGGERED' AND attempts=1", String.class, schedule);
                assertNotNull(run);
                assertEquals(Collections.singletonList(schedule), bindings.get(run));
                origins.put(run, schedule);
                checkFailure(run, schedule, setup);
                scanner.scanOnce();
                assertEquals(origins.size(), jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
            }
            // Even the identical public idempotency key cannot attach a manual run to a trusted slot.
            String key = "sched:" + first + ":" + jdbc.queryForObject(
                    "SELECT slot_key FROM t_etl_schedule_slot WHERE schedule_id=?", String.class, first);
            String manual = (String) runs.createRun(ACTOR, flow, version, key, parameters).get("id");
            assertEquals(Collections.emptyList(), bindings.get(manual));
            origins.put(manual, null);
            checkFailure(manual, null, setup);
            assertEquals(3, origins.size());
            assertEquals(origins.keySet(), bindings.keySet());
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_schedule_slot", Integer.class));
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run WHERE status='FAILED'", Integer.class));
            assertTrue(children.isEmpty());
            assertEquals(0, attempts.get());
            assertTrue(alerts.listDeliveries(20).isEmpty());
            for (int pass = 0; pass < 2; pass++) {
                // First pass has only persisted state. Reopening and rescanning must not redeliver.
                EtlAlertDispatcher dispatcher = new EtlAlertDispatcher(jdbc, transactions, json, newStore(), alerts);
                try { dispatcher.scanOnce(); } finally { dispatcher.close(); }
                checkDeliveries(alerts, origins, channel, global, scoped, first);
            }
        } finally {
            receiver.stop(0);
        }
    }

    private String schedule(EtlScheduleStore schedules, int minute) {
        return (String) schedules.create(ACTOR, "Schedule " + minute, flow, version, "0 " + minute + " 0 * * *",
                "UTC", parameters, "SKIP", 30L, 1, "SKIP", true).get("id");
    }

    private void checkFailure(String run, String schedule, Statement setup) throws Exception {
        Process child = children.poll(10, TimeUnit.SECONDS);
        assertNotNull(child, "No worker for " + run);
        assertTrue(child.waitFor(35, TimeUnit.SECONDS), "Worker still running: " + run);
        assertEquals(1, child.exitValue(), "Worker must fail after a confirmed rollback");
        Map<String, Object> facts = newStore().getRunFacts(run);
        assertEquals(run, facts.get("id"));
        assertEquals(flow, facts.get("flowId"));
        assertEquals(snapshotHash, facts.get("snapshotHash"));
        assertEquals(2L, facts.get("executionGeneration"));
        assertEquals(schedule, facts.get("scheduleId"));
        assertEquals("FAILED", facts.get("status"));
        assertEquals("WRITE_FAILED", facts.get("errorCode"));
        assertEquals(2L, facts.get("readRows"));
        assertNull(facts.get("writtenRows"));
        JsonNode summary = summary(run);
        assertNotNull(summary);
        assertEquals("FAILED", summary.path("status").asText());
        assertEquals("WRITE_FAILED", summary.path("code").asText());
        assertEquals("ROLLED_BACK", summary.path("targetState").asText());
        assertEquals(2L, summary.path("readRows").asLong(-1));
        assertEquals(1L, summary.path("batchedRows").asLong(-1));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=? "
                + "AND execution_generation=2 AND snapshot_hash=?", Integer.class, run, snapshotHash));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run));
        try (ResultSet rows = setup.executeQuery("SELECT id FROM public." + sink + " ORDER BY id")) {
            assertTrue(rows.next());
            assertEquals(2L, rows.getLong(1), "The successful first batch must roll back");
            assertFalse(rows.next());
        }
        Map<String, Object> posted = new EtlReconcileService(jdbc, sources, connections, newStore(), json).reconcileRun(run);
        Map<String, Object> saved = new EtlReconcileService(jdbc, sources, connections, newStore(), json).getReport(run);
        for (Map<String, Object> report : Arrays.asList(posted, saved)) {
            assertNotNull(report);
            assertEquals(run, report.get("runId"));
            assertEquals(2L, report.get("executionGeneration"));
            assertEquals(snapshotHash, report.get("snapshotHash"));
            assertEquals("INCOMPLETE", report.get("status"));
            assertEquals(false, report.get("matched"));
            assertEquals(2L, report.get("sourceCount"));
            assertEquals(facts.get("rejectedRows"), report.get("rejectCount"));
            assertEquals("UNKNOWN", report.get("diffCountKind"));
            for (String field : Arrays.asList("targetCount", "counterGap", "diffCount", "exactDiffCount")) {
                assertTrue(report.containsKey(field), field);
                assertNull(report.get(field), field);
            }
        }
        checkEvents(run, "A_READY");
    }

    private void checkEvents(String run, String state) {
        assertEquals(Arrays.asList("ALERT_RESULT", "ALERT_TERMINAL"), jdbc.queryForList(
                "SELECT event_type FROM t_etl_notify_outbox WHERE run_id=? AND execution_generation=2 "
                        + "AND snapshot_hash=? AND status=? ORDER BY event_type", String.class, run, snapshotHash, state));
    }

    private static String rule(AlertCenterService alerts, String channel, String schedule) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("name", schedule == null ? "Global failure" : "First schedule failure");
        target.put("scopeType", schedule == null ? "GLOBAL" : "SCHEDULE");
        if (schedule != null) target.put("scopeId", schedule);
        target.put("eventType", "RUN_FAILED");
        target.put("channelIds", Collections.singletonList(channel));
        target.put("cooldownSeconds", 0);
        return (String) alerts.saveRule(target).get("id");
    }

    private HttpServer receiver() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            try {
                attempts.incrementAndGet();
                String key = exchange.getRequestHeaders().getFirst("X-DataForge-Delivery-Id");
                if (!"POST".equals(exchange.getRequestMethod()) || key == null || key.trim().isEmpty()) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                JsonNode payload = json.readTree(exchange.getRequestBody());
                boolean unique = received.putIfAbsent(key, payload) == null;
                exchange.sendResponseHeaders(unique ? 204 : 409, -1);
            } finally { exchange.close(); }
        });
        server.start();
        return server;
    }

    private void checkDeliveries(AlertCenterService alerts, Map<String, String> origins, String channel,
                                 String global, String scoped, String first) throws Exception {
        assertEquals(4, attempts.get());
        assertEquals(4, received.size());
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_notify_outbox WHERE event_type='ALERT_DELIVERY'", Integer.class));
        Map<String, String> expected = new HashMap<>();
        origins.forEach((run, schedule) -> {
            checkEvents(run, "A_EXPANDED");
            expected.put(run + ":" + global, run);
            if (first.equals(schedule)) expected.put(run + ":" + scoped, run);
        });
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> log : alerts.listDeliveries(20)) {
            String run = (String) log.get("runId");
            String rule = (String) log.get("ruleId");
            String key = (String) log.get("deliveryKey");
            assertNotNull(run);
            assertEquals(run, expected.remove(run + ":" + rule), "Wrong or duplicate rule for " + run);
            assertEquals(2L, log.get("executionGeneration"));
            assertEquals("RUN_FAILED", log.get("eventType"));
            assertEquals(channel, log.get("channelId"));
            assertEquals("SENT", log.get("status"));
            assertEquals(204, log.get("httpStatus"));
            assertTrue(seen.add(key));
            JsonNode intent = json.readTree(jdbc.queryForObject("SELECT payload_json FROM t_etl_notify_outbox "
                    + "WHERE run_id=? AND execution_generation=2 AND snapshot_hash=? AND dedupe_key=? "
                    + "AND event_type='ALERT_DELIVERY' AND status='A_SENT' AND attempts=1", String.class, run, snapshotHash, key));
            assertEquals(rule, intent.path("ruleId").asText());
            assertEquals(channel, intent.path("channelId").asText());
            assertEquals("RUN_FAILED", intent.path("eventType").asText());
            JsonNode payload = received.get(key);
            assertNotNull(payload, "Missing webhook for " + key);
            assertEquals("RUN_FAILED", payload.path("eventType").asText());
            String schedule = origins.get(run);
            assertEquals("ETL run=" + run + " generation=2 flow=" + flow + (schedule == null ? "" : " schedule=" + schedule)
                    + " status=FAILED rule=" + rule + " delivery=" + key, payload.path("message").asText());
        }
        assertTrue(expected.isEmpty(), "Missing rules: " + expected.keySet());
        assertEquals(received.keySet(), seen);
    }

    private ObjectNode graph() {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        graph.putArray("parameters").addObject().put("name", "low").put("type", "INT64").put("required", true);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("sourceMode", "QUERY")
                .put("querySql", "SELECT id FROM public." + source + " WHERE id > :low ORDER BY id");
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings")
                .addObject().put("source", "id").put("target", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", sink).put("batchSize", 1);
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return graph;
    }

    private DataSourcePasswordCipher prepareFixtures(Connection db, Statement setup, int port) throws Exception {
        String role = "df28_joint_" + suffix;
        String secret = UUID.randomUUID().toString();
        // Bind the ephemeral login as a value; no owner privileges or owner credential go to a worker.
        try (PreparedStatement login = db.prepareStatement("SELECT set_config('df28.joint_login', ?, false)")) {
            login.setString(1, secret);
            login.execute();
        }
        setup.execute("DO $$ BEGIN EXECUTE format('CREATE ROLE " + role
                + " LOGIN PASSWORD %L', current_setting('df28.joint_login')); END $$");
        setup.execute("CREATE TABLE public." + source + "(id BIGINT PRIMARY KEY)");
        setup.execute("CREATE TABLE public." + sink + "(id BIGINT PRIMARY KEY)");
        setup.execute("INSERT INTO public." + source + " VALUES (1),(2)");
        setup.execute("INSERT INTO public." + sink + " VALUES (2)");
        setup.execute("GRANT EXECUTE ON FUNCTION pg_control_system() TO " + role);
        setup.execute("GRANT SELECT ON public." + source + " TO " + role);
        setup.execute("GRANT SELECT,INSERT ON public." + sink + " TO " + role);

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(config);
        SqlSessionFactory sessions = factory.getObject();
        sessions.getConfiguration().addMapper(DataSourceMapper.class);
        sources = new SqlSessionTemplate(sessions).getMapper(DataSourceMapper.class);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(Base64.getEncoder().encodeToString(key));
        DataSource ref = new DataSource();
        ref.setId(1L);
        ref.setName("Joint fixture");
        ref.setDbType("POSTGRESQL");
        ref.setDbName("df28_it");
        ref.setHost("127.0.0.1");
        ref.setPort(port);
        ref.setUsername(role);
        ref.setPassword(cipher.encrypt(secret));
        ref.setCharset("UTF-8");
        ref.setDeleted(0);
        ref.setCreateBy(ACTOR);
        ref.setCreateTime(LocalDateTime.now());
        ref.setUpdateTime(ref.getCreateTime());
        assertEquals(1, sources.insert(ref));
        assertEquals(role, sources.selectById(1L).getUsername());
        return cipher;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.trim().isEmpty(), "Missing isolated fixture: " + name);
        return value;
    }
}
