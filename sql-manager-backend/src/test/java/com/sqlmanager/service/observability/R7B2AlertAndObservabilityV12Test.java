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

    @Test
    @SuppressWarnings("unchecked")
    void v12MigrationAndRealTimeseriesTrendsReturnNonZeroMetrics() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r7b2_v12_test;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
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
}
