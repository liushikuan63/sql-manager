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
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * R8-B11 (REQ-R8-16, REQ-R8-17):
 * - Real JDBC execution of controlled DDL with t_schema_baseline snapshot & one-time confirm token
 * - Real JDBC EXPLAIN execution on H2 & non-SELECT rejection
 */
class R8B11SchemaDdlAndRealExplainTest {

    @Test
    void schemaDdlApplyExecutesAgainstRealTargetDbAndPersistsBaseline() throws Exception {
        String mgmtUrl = "jdbc:h2:mem:r8b11_mgmt_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        String targetUrl = "jdbc:h2:mem:r8b11_target_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";

        try (Connection mgmtConn = DriverManager.getConnection(mgmtUrl, "sa", "");
             Connection targetKeepAlive = DriverManager.getConnection(targetUrl, "sa", "")) {
            JdbcTemplate mgmtJdbc = new JdbcTemplate(new SingleConnectionDataSource(mgmtConn, true));
            mgmtJdbc.execute("CREATE TABLE t_schema_baseline ("
                    + "id VARCHAR(64) PRIMARY KEY, datasource_id BIGINT NOT NULL, schema_name VARCHAR(128) NOT NULL, "
                    + "snapshot_json CLOB NOT NULL, ddl_executed CLOB, operator_id BIGINT NOT NULL DEFAULT 0, "
                    + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");

            DataSource targetDs = new DataSource();
            targetDs.setId(42L);
            targetDs.setName("r8b11-target");
            targetDs.setDbType("H2");

            DataSourceMapper dsMapper = Mockito.mock(DataSourceMapper.class);
            when(dsMapper.selectById(42L)).thenReturn(targetDs);

            JdbcConnectionFactory connFactory = Mockito.mock(JdbcConnectionFactory.class);
            when(connFactory.getConnection(any(DataSource.class))).thenAnswer(inv ->
                    DriverManager.getConnection(targetUrl, "sa", ""));

            SchemaGovernanceService service = new SchemaGovernanceService(dsMapper, connFactory, null, null);
            service.setJdbcTemplate(mgmtJdbc);
            SchemaGovernanceController controller = new SchemaGovernanceController(service);

            // 1. Safe DDL: CREATE TABLE executes on real H2 target DB and archives baseline
            Map<String, Object> createBody = new LinkedHashMap<>();
            createBody.put("datasourceId", 42L);
            createBody.put("schemaName", "PUBLIC");
            createBody.put("statements", Collections.singletonList("CREATE TABLE r8b11_orders (id INT PRIMARY KEY, amount INT)"));
            Result<?> created = controller.applyDdl(createBody, null);
            assertEquals(0, created.getCode(), String.valueOf(created.getMessage()));
            @SuppressWarnings("unchecked")
            Map<String, Object> createdData = (Map<String, Object>) created.getData();
            assertEquals(Boolean.TRUE, createdData.get("applied"));
            assertEquals(1, createdData.get("executedCount"));
            assertNotNull(createdData.get("baselineId"));

            // Verify table actually exists on target DB
            try (Statement st = targetKeepAlive.createStatement()) {
                st.executeUpdate("INSERT INTO r8b11_orders (id, amount) VALUES (1, 99)");
                try (ResultSet rs = st.executeQuery("SELECT amount FROM r8b11_orders WHERE id = 1")) {
                    assertTrue(rs.next());
                    assertEquals(99, rs.getInt(1));
                }
            }

            // 2. Destructive DDL: blocked without confirmDestructive and without valid one-time confirmToken
            Map<String, Object> dropBody = new LinkedHashMap<>();
            dropBody.put("datasourceId", 42L);
            dropBody.put("schemaName", "PUBLIC");
            dropBody.put("statements", Collections.singletonList("DROP TABLE r8b11_orders"));

            Result<?> dryRun = controller.dryRunDdl(dropBody);
            assertEquals(0, dryRun.getCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> dryData = (Map<String, Object>) dryRun.getData();
            assertEquals(Boolean.TRUE, dryData.get("destructive"));
            String confirmToken = String.valueOf(dryData.get("confirmToken"));
            assertNotNull(confirmToken);

            Result<?> blockedNoConfirm = controller.applyDdl(dropBody, null);
            assertEquals(400, blockedNoConfirm.getCode());
            assertEquals("DESTRUCTIVE_DDL_CONFIRM_REQUIRED", blockedNoConfirm.getMessage());

            dropBody.put("confirmDestructive", true);
            Result<?> blockedNoToken = controller.applyDdl(dropBody, null);
            assertEquals(400, blockedNoToken.getCode());
            assertEquals("DDL_CONFIRM_TOKEN_REQUIRED", blockedNoToken.getMessage());

            // 3. Valid one-time token executes DROP TABLE on real target DB
            dropBody.put("confirmToken", confirmToken);
            Result<?> dropped = controller.applyDdl(dropBody, null);
            assertEquals(0, dropped.getCode(), String.valueOf(dropped.getMessage()));

            // 4. Reusing the same one-time confirm token MUST be rejected
            Result<?> replayBlocked = controller.applyDdl(dropBody, null);
            assertEquals(400, replayBlocked.getCode());
            assertEquals("DDL_CONFIRM_TOKEN_INVALID", replayBlocked.getMessage());

            // 5. GET /schema/baselines returns the 2 archived snapshots
            Result<?> baselinesRes = controller.listBaselines(42L, "PUBLIC");
            assertEquals(0, baselinesRes.getCode());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> baselines = (List<Map<String, Object>>) baselinesRes.getData();
            assertEquals(2, baselines.size());
        }
    }

    @Test
    void workbenchExplainExecutesRealJdbcExplainAndRejectsNonSelect() throws Exception {
        String url = "jdbc:h2:mem:r8b11_wb_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection keepAlive = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keepAlive.createStatement()) {
                st.execute("CREATE TABLE r8b11_items (id INT PRIMARY KEY, title VARCHAR(64))");
                st.execute("INSERT INTO r8b11_items VALUES (1, 'alpha')");
            }
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(keepAlive, true));

            DataSource ds = new DataSource();
            ds.setId(7L);
            ds.setName("r8b11-wb");
            ds.setDbType("H2");

            DataSourceMapper dsMapper = Mockito.mock(DataSourceMapper.class);
            when(dsMapper.selectById(7L)).thenReturn(ds);
            JdbcConnectionFactory connFactory = Mockito.mock(JdbcConnectionFactory.class);
            when(connFactory.getConnection(any(DataSource.class))).thenAnswer(inv ->
                    DriverManager.getConnection(url, "sa", ""));

            SqlWorkbenchService service = new SqlWorkbenchService(dsMapper, connFactory, jdbc, null);
            SqlWorkbenchController controller = new SqlWorkbenchController(service);

            // Non-SELECT rejected
            Map<String, Object> badReq = new LinkedHashMap<>();
            badReq.put("datasourceId", 7L);
            badReq.put("sql", "DELETE FROM r8b11_items WHERE id = 1");
            Result<?> rejected = controller.explain(badReq, null);
            assertEquals(400, rejected.getCode());

            // Real SELECT EXPLAIN executes against H2 and returns non-empty columns & rows
            Map<String, Object> okReq = new LinkedHashMap<>();
            okReq.put("datasourceId", 7L);
            okReq.put("sql", "SELECT id, title FROM r8b11_items WHERE id = 1");
            Result<?> ok = controller.explain(okReq, null);
            assertEquals(0, ok.getCode(), String.valueOf(ok.getMessage()));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) ok.getData();
            assertEquals("EXPLAIN SELECT id, title FROM r8b11_items WHERE id = 1", data.get("explainSql"));
            assertEquals(Boolean.TRUE, data.get("readOnly"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) data.get("rows");
            assertNotNull(rows);
            assertFalse(rows.isEmpty(), "Real EXPLAIN must return actual database plan rows");

            // The H2 plan above is valid for the workbench but H2 is not an ETL QUERY dialect.
            Map<String, Object> draftReq = new LinkedHashMap<>();
            draftReq.put("datasourceId", 7L);
            draftReq.put("schemaName", "PUBLIC");
            draftReq.put("sql", "SELECT id, title FROM r8b11_items");
            assertEquals("dfWorkbench.etlDialect", controller.toEtlDraft(draftReq).getMessageKey());
            ds.setDbType("MYSQL");
            assertEquals("dfWorkbench.etlNamespace", controller.toEtlDraft(draftReq).getMessageKey());
            draftReq.put("sql", "SELECT id, title FROM PUBLIC.r8b11_items");
            Result<?> draftRes = controller.toEtlDraft(draftReq);
            assertEquals(0, draftRes.getCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> draft = (Map<String, Object>) draftRes.getData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> nodes = (List<Map<String, Object>>) draft.get("nodes");
            @SuppressWarnings("unchecked")
            Map<String, Object> cfg = (Map<String, Object>) nodes.get(0).get("config");
            assertEquals("QUERY", cfg.get("sourceMode"));
            assertEquals(draftReq.get("sql"), cfg.get("querySql"));
            assertEquals("", cfg.get("schemaName"));
        }
    }
}
