package com.sqlmanager.service.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementSchemaV10Migrator;
import com.sqlmanager.config.ManagementSchemaV11Migrator;
import com.sqlmanager.service.alert.AlertCenterService;
import com.sqlmanager.service.etl.EtlRetryPolicy;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P6AlertAndObservabilityTest {

    private DataSource createH2AtV10() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:p6_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        jdbc.execute("INSERT INTO t_management_schema_version (scope, schema_version, minimum_runtime_version, validated_at) VALUES ('management', 9, 7, CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_etl_flow (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128), description VARCHAR(255), revision INT)");
        jdbc.execute("CREATE TABLE t_etl_run (id VARCHAR(64) PRIMARY KEY, status VARCHAR(32))");
        new ManagementSchemaV10Migrator(ds, ManagementDatabasePlatform.H2).migrate(9);
        return ds;
    }

    @Test
    void v11MigrationAndAlertCooldownDispatchWork() throws Exception {
        DataSource ds = createH2AtV10();
        new ManagementSchemaV11Migrator(ds, ManagementDatabasePlatform.H2).migrate(10);

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Integer version = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope = 'management'", Integer.class);
        assertEquals(11, version);

        // Start a real local HTTP webhook receiver
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            String hookUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            AlertCenterService alertService = new AlertCenterService(jdbc, new ObjectMapper());

            // Default SSRF policy must block loopback & cloud metadata webhooks
            Map<String, Object> metaChReq = new LinkedHashMap<>();
            metaChReq.put("name", "Metadata Probe");
            metaChReq.put("channelType", "WEBHOOK");
            metaChReq.put("config", Collections.singletonMap("webhookUrl", "http://169.254.169.254/latest/meta-data/"));
            Map<String, Object> metaCh = alertService.saveChannel(metaChReq, "tester");
            Map<String, Object> metaRes = alertService.testChannel(String.valueOf(metaCh.get("id")), "ssrf");
            assertEquals("FAILED", metaRes.get("status"));
            assertTrue(String.valueOf(metaRes.get("errorMessage")).contains("Blocked webhook"));

            Map<String, Object> chReq = new LinkedHashMap<>();
            chReq.put("name", "Ops Webhook");
            chReq.put("channelType", "WEBHOOK");
            chReq.put("config", Collections.singletonMap("webhookUrl", hookUrl));
            Map<String, Object> ch = alertService.saveChannel(chReq, "tester");
            String chId = String.valueOf(ch.get("id"));

            // Default policy rejects 127.0.0.1 until private webhooks are explicitly enabled
            Map<String, Object> blockedLoopback = alertService.testChannel(chId, "blocked-loopback");
            assertEquals("FAILED", blockedLoopback.get("status"));
            assertEquals(0, hits.get());

            // Explicitly allow private webhooks for local test server (metadata, IPv6 ULA & CGNAT remain blocked)
            alertService.setAllowPrivateWebhooks(true);
            Map<String, Object> metaStillBlocked = alertService.testChannel(String.valueOf(metaCh.get("id")), "ssrf2");
            assertEquals("FAILED", metaStillBlocked.get("status"));

            Map<String, Object> ipv6UlaChReq = new LinkedHashMap<>();
            ipv6UlaChReq.put("name", "IPv6 IMDSv2 Probe");
            ipv6UlaChReq.put("channelType", "WEBHOOK");
            ipv6UlaChReq.put("config", Collections.singletonMap("webhookUrl", "http://[fd00:ec2::254]/latest/meta-data/"));
            Map<String, Object> ipv6UlaCh = alertService.saveChannel(ipv6UlaChReq, "tester");
            Map<String, Object> ipv6Res = alertService.testChannel(String.valueOf(ipv6UlaCh.get("id")), "ssrf-v6");
            assertEquals("FAILED", ipv6Res.get("status"));
            assertTrue(String.valueOf(ipv6Res.get("errorMessage")).contains("Blocked webhook"));

            Map<String, Object> cgnatChReq = new LinkedHashMap<>();
            cgnatChReq.put("name", "CGNAT Probe");
            cgnatChReq.put("channelType", "WEBHOOK");
            cgnatChReq.put("config", Collections.singletonMap("webhookUrl", "http://100.64.0.1/internal"));
            Map<String, Object> cgnatCh = alertService.saveChannel(cgnatChReq, "tester");
            Map<String, Object> cgnatRes = alertService.testChannel(String.valueOf(cgnatCh.get("id")), "ssrf-cgnat");
            assertEquals("FAILED", cgnatRes.get("status"));
            assertTrue(String.valueOf(cgnatRes.get("errorMessage")).contains("Blocked webhook"));

            Map<String, Object> ruleReq = new LinkedHashMap<>();
            ruleReq.put("name", "Global Run Fail");
            ruleReq.put("scopeType", "GLOBAL");
            ruleReq.put("eventType", "RUN_FAILED");
            ruleReq.put("channelIds", Collections.singletonList(chId));
            ruleReq.put("cooldownSeconds", 300);
            alertService.saveRule(ruleReq);

            // First trigger -> SENT
            List<Map<String, Object>> first = alertService.evaluateAndDispatch("RUN_FAILED", "FLOW", "f1", "r1", "boom");
            assertEquals(1, first.size());
            assertEquals("SENT", first.get(0).get("status"));
            assertEquals(1, hits.get());

            // Second trigger within cooldown -> SUPPRESSED_COOLDOWN
            List<Map<String, Object>> second = alertService.evaluateAndDispatch("RUN_FAILED", "FLOW", "f1", "r2", "boom2");
            assertEquals(1, second.size());
            assertEquals("SUPPRESSED_COOLDOWN", second.get(0).get("status"));
            assertEquals(1, hits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retryPolicyCalculatesFixedAndExponentialBackoff() {
        EtlRetryPolicy exp = new EtlRetryPolicy(3, EtlRetryPolicy.BackoffMode.EXPONENTIAL, 1000L, 5000L, true);
        assertTrue(exp.shouldRetry(1, true));
        assertFalse(exp.shouldRetry(1, false));
        assertTrue(exp.shouldRetry(3, true));
        assertFalse(exp.shouldRetry(4, true));
        assertEquals(1000L, exp.computeDelayMs(1));
        assertEquals(2000L, exp.computeDelayMs(2));
        assertEquals(4000L, exp.computeDelayMs(3));
        assertEquals(5000L, exp.computeDelayMs(4));

        EtlRetryPolicy fixed = new EtlRetryPolicy(2, EtlRetryPolicy.BackoffMode.FIXED, 1500L, 10000L, false);
        assertTrue(fixed.shouldRetry(1, false));
        assertEquals(1500L, fixed.computeDelayMs(1));
        assertEquals(1500L, fixed.computeDelayMs(2));
    }

    @Test
    void observabilityRedactsSecretsAndExportsPrometheusMetrics() {
        DataSource ds = createH2AtV10();
        new ManagementSchemaV11Migrator(ds, ManagementDatabasePlatform.H2).migrate(10);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("INSERT INTO t_etl_flow (id, name, description, revision) VALUES ('f1', 'Orders Sync', '', 1)");
        jdbc.execute("INSERT INTO t_etl_run (id, status) VALUES ('r1', 'SUCCEEDED')");
        jdbc.execute("INSERT INTO t_etl_run (id, status) VALUES ('r2', 'FAILED')");

        ObservabilityService obs = new ObservabilityService(jdbc);
        Map<String, Object> evt = obs.publishRunLog("r1", "INFO", "n1", "Connecting with password=supersecret token:abc123");
        String msg = String.valueOf(evt.get("message"));
        assertFalse(msg.contains("supersecret"));
        assertFalse(msg.contains("abc123"));
        assertTrue(msg.contains("***"));

        String prom = obs.buildPrometheusMetrics();
        assertTrue(prom.contains("dataforge_etl_runs_total{status=\"SUCCEEDED\"} 1"));
        assertTrue(prom.contains("dataforge_etl_runs_total{status=\"FAILED\"} 1"));
        assertTrue(prom.contains("dataforge_jvm_heap_used_bytes"));

        Map<String, Object> trends = obs.getDashboardTrends();
        assertEquals(2L, trends.get("totalRuns"));
        assertEquals(50.0, trends.get("successRate"));

        Map<String, Object> dag = obs.getScheduleDag();
        List<?> nodes = (List<?>) dag.get("nodes");
        assertEquals(1, nodes.size());
    }
}
