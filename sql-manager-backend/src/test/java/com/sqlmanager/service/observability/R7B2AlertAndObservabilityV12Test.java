package com.sqlmanager.service.observability;

import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementSchemaV12Migrator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R7B2AlertAndObservabilityV12Test {

    private JdbcTemplate migratedDatabase() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r7b2_v12_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        jdbc.execute("CREATE TABLE t_management_schema_version ("
                + "scope VARCHAR(32) PRIMARY KEY, schema_version INT NOT NULL, "
                + "minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_management_schema_version (scope, schema_version, minimum_runtime_version) "
                + "VALUES ('management', 11, 7)");
        jdbc.execute("CREATE TABLE t_sys_user (id BIGINT PRIMARY KEY, username VARCHAR(64), status INT)");
        jdbc.execute("CREATE TABLE t_etl_run (id VARCHAR(64) PRIMARY KEY, status VARCHAR(32), start_time TIMESTAMP, end_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_etl_run_result (id VARCHAR(64) PRIMARY KEY, summary_json CLOB)");

        ManagementSchemaV12Migrator migrator = new ManagementSchemaV12Migrator(ds, ManagementDatabasePlatform.H2);
        migrator.migrate(ds, ManagementDatabasePlatform.H2);

        Integer version = jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope = 'management'", Integer.class);
        assertEquals(12, version);
        return jdbc;
    }

    @Test
    @SuppressWarnings("unchecked")
    void v12MigrationAndRealTimeseriesTrendsReturnNonZeroMetrics() {
        JdbcTemplate jdbc = migratedDatabase();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO t_etl_run (id, status, start_time, end_time) VALUES (?, ?, ?, ?)",
                "run-r7b2-1", "SUCCEEDED", Timestamp.from(now.minusSeconds(120)), Timestamp.from(now.minusSeconds(60)));
        jdbc.update("INSERT INTO t_etl_run_result (id, summary_json) VALUES (?, ?)",
                "run-r7b2-1", "{\"readRows\":1500,\"batchedRows\":1480}");

        ObservabilityService obs = new ObservabilityService(jdbc);
        Map<String, Object> trends = obs.getTimeseriesTrends("24h", "1h");
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) trends.get("buckets");
        long totalRead = 0L;
        long totalWritten = 0L;
        long totalSucceeded = 0L;
        for (Map<String, Object> b : buckets) {
            totalRead += ((Number) b.get("rowsRead")).longValue();
            totalWritten += ((Number) b.get("rowsWritten")).longValue();
            totalSucceeded += ((Number) b.get("succeeded")).longValue();
        }
        assertEquals(1L, totalSucceeded);
        assertEquals(1500L, totalRead);
        assertEquals(1480L, totalWritten);
        List<Map<String, Object>> slowNodes = (List<Map<String, Object>>) trends.get("slowNodes");
        assertTrue(!slowNodes.isEmpty());
        assertEquals("run-r7b2-1", slowNodes.get(0).get("runId"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void throughputAveragesEveryObservedRunIncludingZeroWithinItsBucket() {
        JdbcTemplate jdbc = migratedDatabase();
        Instant now = Instant.now();
        addRun(jdbc, "a", now.minusSeconds(100), 10, 100);
        addRun(jdbc, "b", now.minusSeconds(200), 20, 400);
        addRun(jdbc, "c", now.minusSeconds(300), 30, 900);
        addRun(jdbc, "zero", now.minusSeconds(4000), 10, 0);
        addRun(jdbc, "positive", now.minusSeconds(4100), 10, 200);
        addRun(jdbc, "only-zero", now.minusSeconds(7600), 10, 0);
        jdbc.update("INSERT INTO t_etl_run (id, status, start_time, end_time) VALUES (?, ?, ?, ?)",
                "unmeasured", "SUCCEEDED", Timestamp.from(now.minusSeconds(11200)), Timestamp.from(now.minusSeconds(11100)));
        jdbc.update("INSERT INTO t_etl_run (id, status, start_time) VALUES (?, ?, ?)",
                "running", "RUNNING", Timestamp.from(now.minusSeconds(4200)));

        Map<String, Object> trends = new ObservabilityService(jdbc).getTimeseriesTrends("24h", "1h");
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) trends.get("buckets");
        assertEquals(20.0d, buckets.get(23).get("avgThroughputRps"));
        assertEquals(3L, buckets.get(23).get("throughputSampleCount"));
        assertEquals(10.0d, buckets.get(22).get("avgThroughputRps"));
        assertEquals(2L, buckets.get(22).get("throughputSampleCount"));
        assertEquals(0.0d, buckets.get(21).get("avgThroughputRps"));
        assertEquals(1L, buckets.get(21).get("throughputSampleCount"));
        assertEquals(0L, buckets.get(20).get("throughputSampleCount"));
        assertEquals(0L, buckets.get(19).get("throughputSampleCount"));
        assertEquals(0.0d, buckets.get(19).get("avgThroughputRps"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallbackRanksActualMillisecondsAndThroughputUsesFractionalSeconds() {
        JdbcTemplate jdbc = migratedDatabase();
        Instant base = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 100);
        addRunMillis(jdbc, "crosses-two-boundaries", base.plusMillis(900), 1200, 120);
        addRunMillis(jdbc, "longer", base.minusSeconds(3), 1500, 150);
        addRunMillis(jdbc, "short", base.minusSeconds(4), 250, 25);
        addRunMillis(jdbc, "whole-second-clock", base.minusSeconds(5), 0, 100);
        addRunMillis(jdbc, "backwards", base.minusSeconds(6), -1, 999);

        Map<String, Object> trends = new ObservabilityService(jdbc).getTimeseriesTrends("24h", "1h");
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) trends.get("buckets");
        assertEquals(4L, buckets.get(23).get("throughputSampleCount"));
        assertEquals(100.0d, buckets.get(23).get("avgThroughputRps"));
        List<Map<String, Object>> slow = (List<Map<String, Object>>) trends.get("slowNodes");
        assertEquals(4, slow.size());
        assertEquals("longer", slow.get(0).get("runId"));
        assertEquals(1500L, slow.get(0).get("durationMs"));
        assertEquals(1200L, slow.get(1).get("durationMs"));
        assertEquals(250L, slow.get(2).get("durationMs"));
        assertEquals(0L, slow.get(2).get("durationSeconds"));
        assertEquals(0L, slow.get(3).get("durationMs"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void slowNodeRankingFiltersByObservationTimeBeforeTakingTen() {
        JdbcTemplate jdbc = migratedDatabase();
        Instant now = Instant.now();
        String insert = "INSERT INTO t_etl_node_metric (run_id, node_id, duration_ms, created_at) VALUES (?, ?, ?, ?)";
        jdbc.update(insert, "old", "expired", 5000, Timestamp.from(now.minusSeconds(8 * 86400)));
        jdbc.update(insert, "future", "future", 4000, Timestamp.from(now.plusSeconds(3600)));
        jdbc.update(insert, "weekly", "week", 3000, Timestamp.from(now.minusSeconds(2 * 86400)));
        for (int i = 1; i <= 11; i++) {
            jdbc.update(insert, "daily", "node-" + i, i, Timestamp.from(now.minusSeconds(60)));
        }

        ObservabilityService obs = new ObservabilityService(jdbc);
        List<Map<String, Object>> day = (List<Map<String, Object>>) obs.getTimeseriesTrends("24h", "1h").get("slowNodes");
        List<Map<String, Object>> week = (List<Map<String, Object>>) obs.getTimeseriesTrends("7d", "1d").get("slowNodes");
        assertEquals(10, day.size());
        assertEquals("node-11", day.get(0).get("nodeId"));
        assertEquals("node-2", day.get(9).get("nodeId"));
        assertEquals(10, week.size());
        assertEquals("week", week.get(0).get("nodeId"));
        assertEquals("node-3", week.get(9).get("nodeId"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallbackRanksAllRunsInRangeWhenNoNodeMetricIsAvailable() {
        JdbcTemplate jdbc = migratedDatabase();
        Instant now = Instant.now();
        addRun(jdbc, "expired", now.minusSeconds(2 * 86400), 900, 1);
        for (int i = 1; i <= 11; i++) {
            addRun(jdbc, "run-" + i, now.minusSeconds(60L * i), i, 1);
        }
        Map<String, Object> trends = new ObservabilityService(jdbc).getTimeseriesTrends("24h", "1h");
        List<Map<String, Object>> daily = (List<Map<String, Object>>) trends.get("slowNodes");
        assertEquals(10, daily.size());
        assertEquals("run-11", daily.get(0).get("runId"));
        assertEquals("run-2", daily.get(9).get("runId"));
    }

    private void addRun(JdbcTemplate jdbc, String runId, Instant started, int seconds, int written) {
        addRunMillis(jdbc, runId, started, seconds * 1000L, written);
    }

    private void addRunMillis(JdbcTemplate jdbc, String runId, Instant started, long millis, int written) {
        jdbc.update("INSERT INTO t_etl_run (id, status, start_time, end_time) VALUES (?, ?, ?, ?)",
                runId, "SUCCEEDED", Timestamp.from(started), Timestamp.from(started.plusMillis(millis)));
        jdbc.update("INSERT INTO t_etl_run_result (id, summary_json) VALUES (?, ?)",
                runId, "{\"batchedRows\":" + written + "}");
    }
}
