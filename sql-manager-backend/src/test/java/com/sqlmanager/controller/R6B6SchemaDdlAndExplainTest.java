package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.schema.SchemaGovernanceService;
import com.sqlmanager.service.workbench.SqlWorkbenchService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class R6B6SchemaDdlAndExplainTest {

    @Test
    void schemaDdlApplyBlocksDestructiveWithoutConfirmation() throws Exception {
        String url = "jdbc:h2:mem:r6b6_ddl_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE TABLE t1 (id INT PRIMARY KEY)");
                st.execute("CREATE TABLE legacy_tmp (id INT PRIMARY KEY)");
            }
            DataSource ds = new DataSource();
            ds.setId(1L);
            ds.setName("r6b6");
            ds.setDbType("H2");
            DataSourceMapper mapper = Mockito.mock(DataSourceMapper.class);
            when(mapper.selectById(1L)).thenReturn(ds);
            JdbcConnectionFactory factory = Mockito.mock(JdbcConnectionFactory.class);
            when(factory.getConnection(any(DataSource.class))).thenAnswer(inv ->
                    DriverManager.getConnection(url, "sa", ""));

            SchemaGovernanceService service = new SchemaGovernanceService(mapper, factory, null, null);
            SchemaGovernanceController controller = new SchemaGovernanceController(service);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("datasourceId", 1L);
            body.put("statements", Arrays.asList("ALTER TABLE t1 ADD COLUMN c2 INT", "DROP TABLE legacy_tmp"));

            Result<?> dryRun = controller.dryRunDdl(body);
            assertEquals(0, dryRun.getCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> dryData = (Map<String, Object>) dryRun.getData();
            assertEquals(Boolean.TRUE, dryData.get("destructive"));

            Result<?> blocked = controller.applyDdl(body, null);
            assertEquals(400, blocked.getCode());
            assertEquals("DESTRUCTIVE_DDL_CONFIRM_REQUIRED", blocked.getMessage());

            body.put("confirmDestructive", true);
            body.put("confirmToken", dryData.get("confirmToken"));
            Result<?> applied = controller.applyDdl(body, null);
            assertEquals(0, applied.getCode(), String.valueOf(applied.getMessage()));
        }
    }

    @Test
    void workbenchExplainRejectsNonSelectAndWrapsSelect() throws Exception {
        String url = "jdbc:h2:mem:r6b6_exp_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE TABLE orders (id INT PRIMARY KEY)");
            }
            DataSource ds = new DataSource();
            ds.setId(2L);
            ds.setName("r6b6-exp");
            ds.setDbType("H2");
            DataSourceMapper mapper = Mockito.mock(DataSourceMapper.class);
            when(mapper.selectById(2L)).thenReturn(ds);
            JdbcConnectionFactory factory = Mockito.mock(JdbcConnectionFactory.class);
            when(factory.getConnection(any(DataSource.class))).thenAnswer(inv ->
                    DriverManager.getConnection(url, "sa", ""));
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(keep, true));

            SqlWorkbenchController controller = new SqlWorkbenchController(
                    new SqlWorkbenchService(mapper, factory, jdbc, null));

            Result<?> rejected = controller.explain(Collections.singletonMap("sql", "DELETE FROM orders WHERE id = 1"), null);
            assertEquals(400, rejected.getCode());

            Map<String, Object> okReq = new LinkedHashMap<>();
            okReq.put("datasourceId", 2L);
            okReq.put("sql", "SELECT * FROM orders LIMIT 10");
            Result<?> ok = controller.explain(okReq, null);
            assertEquals(0, ok.getCode(), String.valueOf(ok.getMessage()));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) ok.getData();
            assertEquals("EXPLAIN SELECT * FROM orders LIMIT 10", data.get("explainSql"));
        }
    }
}
