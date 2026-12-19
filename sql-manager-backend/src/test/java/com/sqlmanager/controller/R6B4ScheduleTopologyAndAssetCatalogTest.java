package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.service.etl.EtlScheduleStore;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class R6B4ScheduleTopologyAndAssetCatalogTest {

    @Test
    @SuppressWarnings("unchecked")
    void scheduleTopologyComputesTopoOrderAndDetectsCycles() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r6b4_topo_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_etl_schedule ("
                + "id VARCHAR(64) PRIMARY KEY, name VARCHAR(120), flow_id VARCHAR(64), "
                + "version_id VARCHAR(64), cron_expr VARCHAR(64), enabled INT)");
        jdbc.execute("CREATE TABLE t_etl_schedule_dependency ("
                + "id VARCHAR(64) PRIMARY KEY, upstream_schedule_id VARCHAR(64), "
                + "downstream_schedule_id VARCHAR(64), window_offset_seconds BIGINT)");

        jdbc.update("INSERT INTO t_etl_schedule VALUES ('s1','ODS','f1','v1','0 0 * * * *',1)");
        jdbc.update("INSERT INTO t_etl_schedule VALUES ('s2','DWD','f2','v1','0 10 * * * *',1)");
        jdbc.update("INSERT INTO t_etl_schedule VALUES ('s3','ADS','f3','v1','0 20 * * * *',1)");
        jdbc.update("INSERT INTO t_etl_schedule_dependency VALUES ('d1','s1','s2',0)");
        jdbc.update("INSERT INTO t_etl_schedule_dependency VALUES ('d2','s2','s3',0)");

        EtlScheduleStore store = new EtlScheduleStore(jdbc, new DataSourceTransactionManager(ds), new ObjectMapper());
        Map<String, Object> topo = store.topology();
        assertEquals(Boolean.FALSE, topo.get("hasCycle"));
        List<String> order = (List<String>) topo.get("topoOrder");
        assertEquals(3, order.size());
        assertEquals("s1", order.get(0));
        assertEquals("s2", order.get(1));
        assertEquals("s3", order.get(2));

        // Inject cycle s3 -> s1
        jdbc.update("INSERT INTO t_etl_schedule_dependency VALUES ('d3','s3','s1',0)");
        Map<String, Object> cyclic = store.topology();
        assertEquals(Boolean.TRUE, cyclic.get("hasCycle"));
    }
}
