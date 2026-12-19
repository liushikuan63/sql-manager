package com.sqlmanager.service.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.service.etl.EtlScheduleService;
import com.sqlmanager.service.etl.EtlScheduleStore;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R8B13ScheduleTopologyAndBackfillDryRunTest {

    @Test
    @SuppressWarnings("unchecked")
    void kahnTopologicalLayoutOrdersUpstreamBeforeDownstream() {
        SingleConnectionDataSource ds = new SingleConnectionDataSource(
                "jdbc:h2:mem:r8b13_kahn;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "", true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_etl_flow (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128), description VARCHAR(255), revision INT)");
        jdbc.execute("CREATE TABLE t_etl_schedule (id VARCHAR(64) PRIMARY KEY, flow_id VARCHAR(64))");
        jdbc.execute("CREATE TABLE t_etl_schedule_dependency (upstream_schedule_id VARCHAR(64), downstream_schedule_id VARCHAR(64))");

        jdbc.update("INSERT INTO t_etl_flow VALUES ('f1', 'Extract', 'step 1', 1)");
        jdbc.update("INSERT INTO t_etl_flow VALUES ('f2', 'Transform', 'step 2', 1)");
        jdbc.update("INSERT INTO t_etl_flow VALUES ('f3', 'Load', 'step 3', 1)");
        jdbc.update("INSERT INTO t_etl_schedule VALUES ('s1', 'f1'), ('s2', 'f2'), ('s3', 'f3')");
        jdbc.update("INSERT INTO t_etl_schedule_dependency VALUES ('s1', 's2'), ('s2', 's3')");

        ObservabilityService obs = new ObservabilityService(jdbc);
        Map<String, Object> dag = obs.getScheduleDag();
        assertEquals("KAHN_TOPOLOGICAL", dag.get("layout"));

        List<Map<String, Object>> nodes = (List<Map<String, Object>>) dag.get("nodes");
        assertEquals(3, nodes.size());
        Map<String, Object> n1 = findNode(nodes, "flow-f1");
        Map<String, Object> n2 = findNode(nodes, "flow-f2");
        Map<String, Object> n3 = findNode(nodes, "flow-f3");
        assertEquals(0, ((Number) n1.get("layer")).intValue());
        assertEquals(1, ((Number) n2.get("layer")).intValue());
        assertEquals(2, ((Number) n3.get("layer")).intValue());
        int x1 = ((Number) ((Map<String, Object>) n1.get("position")).get("x")).intValue();
        int x2 = ((Number) ((Map<String, Object>) n2.get("position")).get("x")).intValue();
        int x3 = ((Number) ((Map<String, Object>) n3.get("position")).get("x")).intValue();
        assertTrue(x1 < x2 && x2 < x3, "Upstream nodes must sit left of downstream nodes");

        List<Map<String, Object>> edges = (List<Map<String, Object>>) dag.get("edges");
        assertEquals(2, edges.size());
        assertEquals("s1", edges.get(0).get("upstreamScheduleId"));
    }

    @Test
    void backfillDryRunComputesPreviewWithoutPersistingSlots() {
        SingleConnectionDataSource ds = new SingleConnectionDataSource(
                "jdbc:h2:mem:r8b13_dryrun;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "", true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_etl_schedule ("
                + "id VARCHAR(64) PRIMARY KEY, name VARCHAR(120), flow_id VARCHAR(64), version_id VARCHAR(64), "
                + "version_no INT, parameters_json CLOB, parameters_hash VARCHAR(64), "
                + "cron_expr VARCHAR(128), timezone VARCHAR(64), enabled BOOLEAN, "
                + "misfire_policy VARCHAR(32), misfire_grace_seconds INT, max_catchup_slots INT, "
                + "overlap_policy VARCHAR(32), last_planned_at_utc TIMESTAMP, "
                + "create_by BIGINT, create_time TIMESTAMP, update_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_etl_schedule_dependency ("
                + "upstream_schedule_id VARCHAR(64), downstream_schedule_id VARCHAR(64), "
                + "window_offset_seconds INT DEFAULT 0, create_by BIGINT, create_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_etl_schedule_slot ("
                + "id VARCHAR(64) PRIMARY KEY, schedule_id VARCHAR(64), slot_key VARCHAR(200) UNIQUE, "
                + "planned_at_utc TIMESTAMP, local_planned_at VARCHAR(64), status VARCHAR(32), "
                + "run_id VARCHAR(64), attempts INT, next_attempt_at TIMESTAMP, last_error VARCHAR(255), "
                + "create_time TIMESTAMP, update_time TIMESTAMP)");

        String schedId = "30000000-0000-0000-0000-000000000013";
        jdbc.update("INSERT INTO t_etl_schedule (id, name, flow_id, version_id, version_no, parameters_json, parameters_hash, "
                + "cron_expr, timezone, enabled, misfire_policy, misfire_grace_seconds, max_catchup_slots, overlap_policy, "
                + "create_by, create_time, update_time) "
                + "VALUES (?, 'Hourly', '10000000-0000-0000-0000-000000000001', '20000000-0000-0000-0000-000000000001', 1, '{}', '0000', "
                + "'0 0 * * * *', 'UTC', TRUE, 'SKIP', 60, 10, 'SKIP', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", schedId);

        EtlScheduleStore store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), new ObjectMapper());
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-16T12:00:00Z"), ZoneOffset.UTC);
        EtlScheduleService service = new EtlScheduleService(store, null, null, fixedClock);

        Map<String, Object> preview = service.backfill(1L, schedId,
                "2026-12-16T08:00:00Z", "2026-12-16T11:00:00Z", true);
        assertEquals(true, preview.get("dryRun"));
        assertEquals(3, ((Number) preview.get("considered")).intValue());
        assertEquals(3, ((Number) preview.get("wouldCreate")).intValue());
        assertEquals(0, ((Number) preview.get("created")).intValue());

        Integer slotRowsAfterDryRun = jdbc.queryForObject("SELECT COUNT(1) FROM t_etl_schedule_slot", Integer.class);
        assertEquals(0, slotRowsAfterDryRun.intValue(), "dryRun must not insert any rows into t_etl_schedule_slot");
    }

    private static Map<String, Object> findNode(List<Map<String, Object>> nodes, String id) {
        for (Map<String, Object> node : nodes) {
            if (id.equals(node.get("id"))) {
                return node;
            }
        }
        throw new AssertionError("Node not found: " + id);
    }
}
