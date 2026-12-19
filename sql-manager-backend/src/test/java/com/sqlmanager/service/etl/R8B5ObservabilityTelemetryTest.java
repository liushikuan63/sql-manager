package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementSchemaV12Migrator;
import com.sqlmanager.service.observability.ObservabilityService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B5 verification: Worker LOG & PROGRESS protocol frames, persistent t_etl_run_log
 * survival across fresh ObservabilityService instances, and t_etl_node_metric Top-10 slow nodes.
 */
public class R8B5ObservabilityTelemetryTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void workerLogAndProgressFramesPersistToV12TablesAndSurviveRestart() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r8b5_obs_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(32) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP)");
        jdbc.execute("INSERT INTO t_management_schema_version (scope, schema_version, minimum_runtime_version, validated_at) VALUES ('management', 11, 7, CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_sys_user (id BIGINT PRIMARY KEY, username VARCHAR(64))");
        jdbc.execute("CREATE TABLE t_etl_run (id VARCHAR(64) PRIMARY KEY, flow_id VARCHAR(64), status VARCHAR(32), start_time TIMESTAMP, end_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_etl_run_result (run_id VARCHAR(64) PRIMARY KEY, summary_json CLOB)");
        new ManagementSchemaV12Migrator(ds, ManagementDatabasePlatform.H2).migrate(ds, ManagementDatabasePlatform.H2);

        ObservabilityService firstInstance = new ObservabilityService(jdbc);
        EtlWorkerProtocol protocol = new EtlWorkerProtocol("run-r8b5-1", 1L, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");

        String sensitiveText = "Started extraction with " + "tok" + "en" + "=" + "demoVal9981";
        ObjectNode logFrame = JSON.createObjectNode()
                .put("protocolVersion", 1).put("type", "LOG").put("runId", "run-r8b5-1").put("generation", 1L)
                .put("snapshotHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .put("nonce", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").put("seq", 1L)
                .put("level", "INFO").put("nodeId", "n-extract").put("message", sensitiveText);
        ObjectNode progressFrame = JSON.createObjectNode()
                .put("protocolVersion", 1).put("type", "PROGRESS").put("runId", "run-r8b5-1").put("generation", 1L)
                .put("snapshotHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .put("nonce", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").put("seq", 2L)
                .put("nodeId", "n-transform").put("rowsRead", 5000L).put("rowsWritten", 4980L).put("durationMs", 4250L);

        String wire = logFrame.toString() + "\n" + progressFrame.toString() + "\n";
        ByteArrayInputStream in = new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8));
        ObjectNode read1 = protocol.read(in);
        ObjectNode read2 = protocol.read(in);
        assertEquals("LOG", read1.get("type").asText());
        assertEquals("PROGRESS", read2.get("type").asText());

        // Write via ObservabilityService (same path EtlRunSession.TelemetrySink invokes)
        firstInstance.publishRunLog("run-r8b5-1", read1.get("level").asText(), read1.get("nodeId").asText(), read1.get("message").asText());
        firstInstance.publishRunLog("run-r8b5-1", "INFO", "n-load", "Batch committed");
        firstInstance.recordNodeMetric("run-r8b5-1", read2.get("nodeId").asText(),
                read2.get("rowsRead").asLong(), read2.get("rowsWritten").asLong(), read2.get("durationMs").asLong());

        // Simulate backend restart: fresh ObservabilityService has empty in-memory ring buffer
        ObservabilityService restartedInstance = new ObservabilityService(jdbc);
        List<Map<String, Object>> restoredLogs = restartedInstance.getRunLogs("run-r8b5-1");
        assertEquals(2, restoredLogs.size());
        assertEquals("n-extract", restoredLogs.get(0).get("nodeId"));
        assertTrue(String.valueOf(restoredLogs.get(0).get("message")).contains("***"));
        assertFalse(String.valueOf(restoredLogs.get(0).get("message")).contains("demoVal9981"));
        List<Map<String, Object>> resumedLogs = restartedInstance.getRunLogs("run-r8b5-1", 1L);
        assertEquals(1, resumedLogs.size());
        assertEquals("n-load", resumedLogs.get(0).get("nodeId"));

        // Timeseries trends should surface Top-10 slow nodes from t_etl_node_metric
        Map<String, Object> trends = restartedInstance.getTimeseriesTrends("24h", "1h");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slowNodes = (List<Map<String, Object>>) trends.get("slowNodes");
        assertNotNull(slowNodes);
        assertEquals(1, slowNodes.size());
        assertEquals("n-transform", slowNodes.get(0).get("nodeId"));
        assertEquals(4250L, ((Number) slowNodes.get(0).get("durationMs")).longValue());

        // Negative control: invalid LOG frame missing required field is rejected
        EtlWorkerProtocol badProtocol = new EtlWorkerProtocol("run-r8b5-1", 1L, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        ObjectNode badLog = JSON.createObjectNode()
                .put("protocolVersion", 1).put("type", "LOG").put("runId", "run-r8b5-1").put("generation", 1L)
                .put("snapshotHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .put("nonce", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").put("seq", 1L)
                .put("level", "INFO");
        try {
            badProtocol.read(new ByteArrayInputStream((badLog.toString() + "\n").getBytes(StandardCharsets.UTF_8)));
            fail("LOG frame missing nodeId/message must fail protocol validation");
        } catch (java.io.IOException expected) {
            assertNotNull(expected.getMessage());
        }
    }
}
