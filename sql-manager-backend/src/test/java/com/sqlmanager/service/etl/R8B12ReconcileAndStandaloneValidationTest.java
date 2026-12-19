package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B12 (REQ-R8-18):
 * Verifies post-run reconciliation persistence, standalone dual-table validation without migration task,
 * one-row mismatch detection, read-only repair SQL export (never auto-applied), and query-failure negative control.
 */
class R8B12ReconcileAndStandaloneValidationTest {

    private JdbcDataSource newH2(String prefix) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private EtlReconcileService newService(JdbcDataSource mgmtDs) {
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report ("
                + "run_id VARCHAR(64) PRIMARY KEY, "
                + "source_count BIGINT NOT NULL DEFAULT 0, "
                + "target_count BIGINT NOT NULL DEFAULT 0, "
                + "reject_count BIGINT NOT NULL DEFAULT 0, "
                + "diff_count BIGINT NOT NULL DEFAULT 0, "
                + "status VARCHAR(32) NOT NULL DEFAULT 'PENDING', "
                + "detail_json TEXT, "
                + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        return new EtlReconcileService(jdbc, null, null, null, new ObjectMapper());
    }

    @Test
    void reconcileRunResolvesFrozenVersionSnapshotFromRealRunShapeAndUsesJdbcPath() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_auto_reconcile");
        JdbcDataSource srcDs = newH2("src_auto_reconcile");
        JdbcDataSource dstDs = newH2("dst_auto_reconcile");
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, source_count BIGINT NOT NULL DEFAULT 0, target_count BIGINT NOT NULL DEFAULT 0, reject_count BIGINT NOT NULL DEFAULT 0, diff_count BIGINT NOT NULL DEFAULT 0, status VARCHAR(32) NOT NULL DEFAULT 'PENDING', detail_json TEXT, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        try (Connection source = srcDs.getConnection(); Connection target = dstDs.getConnection(); Statement sourceSql = source.createStatement(); Statement targetSql = target.createStatement()) {
            sourceSql.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
            targetSql.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
            sourceSql.execute("INSERT INTO orders VALUES (1,10),(2,20)");
            targetSql.execute("INSERT INTO orders VALUES (1,10),(2,20)");

            com.sqlmanager.mapper.DataSourceMapper mapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
            com.sqlmanager.entity.DataSource srcEntity = new com.sqlmanager.entity.DataSource();
            srcEntity.setId(1L);
            srcEntity.setDeleted(0);
            com.sqlmanager.entity.DataSource dstEntity = new com.sqlmanager.entity.DataSource();
            dstEntity.setId(2L);
            dstEntity.setDeleted(0);
            org.mockito.Mockito.when(mapper.selectById(1L)).thenReturn(srcEntity);
            org.mockito.Mockito.when(mapper.selectById(2L)).thenReturn(dstEntity);

            com.sqlmanager.common.security.JdbcConnectionFactory connections = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);
            org.mockito.Mockito.when(connections.getConnection(srcEntity)).thenReturn(source);
            org.mockito.Mockito.when(connections.getConnection(dstEntity)).thenReturn(target);

            ObjectMapper mapperJson = new ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode snapshot = mapperJson.readTree("{\"capabilityVersion\":\"jdbc-batch-v1\",\"plan\":{\"source\":{\"connectionId\":1,\"table\":\"orders\"},\"sink\":{\"connectionId\":2,\"table\":\"orders\"}},\"definition\":{\"nodes\":[]}}");
            ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot).putArray("connections")
                    .addObject().put("id", 1L).put("configurationHash", com.sqlmanager.service.etl.EtlJdbcCompiler.configurationHash(srcEntity)).put("credentialRef", "datasource:1");
            ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot).withArray("connections")
                    .addObject().put("id", 2L).put("configurationHash", com.sqlmanager.service.etl.EtlJdbcCompiler.configurationHash(dstEntity)).put("credentialRef", "datasource:2");
            String snapshotHash = new String(new char[64]).replace('\0', 'a');
            com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
            org.mockito.Mockito.when(flowStore.getVersion("flow-auto", "version-auto"))
                    .thenReturn(new java.util.LinkedHashMap<String, Object>() {{ put("snapshotHash", snapshotHash); put("snapshot", snapshot); }});
            Map<String, Object> run = new java.util.LinkedHashMap<>();
            run.put("id", "run-auto"); run.put("flowId", "flow-auto"); run.put("versionId", "version-auto");
            run.put("snapshotHash", snapshotHash); run.put("status", "SUCCEEDED");
            run.put("rejectedRows", 0L); run.put("readRows", 2L); run.put("writtenRows", 2L);
            org.mockito.Mockito.when(flowStore.getRun("run-auto")).thenReturn(run);

            EtlReconcileService service = new EtlReconcileService(jdbc, mapper, connections, flowStore, mapperJson);
            Map<String, Object> report = service.reconcileRun("run-auto");
            assertEquals("MATCHED", report.get("status"));
            @SuppressWarnings("unchecked") Map<String, Object> detail = (Map<String, Object>) report.get("detail");
            assertEquals("JDBC_TABLE_CHECKSUM", detail.get("mode"));
            assertEquals("FULL", detail.get("coverageMode"));
            assertEquals(Boolean.TRUE, detail.get("schemaCompatible"));
        }
    }

    @Test
    void reconcileRunFailsClosedOnChangedFrozenConnection() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_changed_connection");
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, source_count BIGINT NOT NULL DEFAULT 0, target_count BIGINT NOT NULL DEFAULT 0, reject_count BIGINT NOT NULL DEFAULT 0, diff_count BIGINT NOT NULL DEFAULT 0, status VARCHAR(32) NOT NULL DEFAULT 'PENDING', detail_json TEXT, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        ObjectMapper mapperJson = new ObjectMapper();
        com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        String hash = String.join("", java.util.Collections.nCopies(64, "a"));
        com.fasterxml.jackson.databind.JsonNode snapshot = mapperJson.readTree("{\"connections\":[{\"id\":1,\"configurationHash\":\"bad-hash\",\"credentialRef\":\"datasource:1\"}],\"plan\":{\"source\":{\"connectionId\":1,\"table\":\"orders\"},\"sink\":{\"connectionId\":2,\"table\":\"orders\"}}}");
        org.mockito.Mockito.when(flowStore.getVersion("flow-changed", "version-changed")).thenReturn(new java.util.LinkedHashMap<String, Object>() {{ put("snapshotHash", hash); put("snapshot", snapshot); }});
        java.util.Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("flowId", "flow-changed"); run.put("versionId", "version-changed"); run.put("snapshotHash", hash); run.put("status", "SUCCEEDED");
        org.mockito.Mockito.when(flowStore.getRun("run-changed")).thenReturn(run);
        com.sqlmanager.entity.DataSource current = new com.sqlmanager.entity.DataSource();
        current.setId(1L);
        com.sqlmanager.mapper.DataSourceMapper mapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
        org.mockito.Mockito.when(mapper.selectById(1L)).thenReturn(current);
        com.sqlmanager.common.security.JdbcConnectionFactory connections = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);
        EtlReconcileService service = new EtlReconcileService(jdbc, mapper, connections, flowStore, mapperJson);
        Map<String, Object> report = service.reconcileRun("run-changed");
        assertEquals("ERROR", report.get("status"));
        assertFalse(Boolean.TRUE.equals(report.get("matched")));
        org.mockito.Mockito.verifyNoInteractions(connections);
    }

    @Test
    void reconcileRunFailsClosedWhenFrozenSnapshotOmitsConnectionRefs() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_missing_connection_refs");
        JdbcDataSource srcDs = newH2("src_missing_connection_refs");
        JdbcDataSource dstDs = newH2("dst_missing_connection_refs");
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, source_count BIGINT NOT NULL DEFAULT 0, target_count BIGINT NOT NULL DEFAULT 0, reject_count BIGINT NOT NULL DEFAULT 0, diff_count BIGINT NOT NULL DEFAULT 0, status VARCHAR(32) NOT NULL DEFAULT 'PENDING', detail_json TEXT, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        try (Connection source = srcDs.getConnection(); Connection target = dstDs.getConnection();
             Statement sourceSql = source.createStatement(); Statement targetSql = target.createStatement()) {
            sourceSql.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
            targetSql.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
            sourceSql.execute("INSERT INTO orders VALUES (1,10)");
            targetSql.execute("INSERT INTO orders VALUES (1,10)");

            com.sqlmanager.mapper.DataSourceMapper mapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
            com.sqlmanager.entity.DataSource srcEntity = new com.sqlmanager.entity.DataSource();
            srcEntity.setId(1L);
            srcEntity.setDeleted(0);
            com.sqlmanager.entity.DataSource dstEntity = new com.sqlmanager.entity.DataSource();
            dstEntity.setId(2L);
            dstEntity.setDeleted(0);
            org.mockito.Mockito.when(mapper.selectById(1L)).thenReturn(srcEntity);
            org.mockito.Mockito.when(mapper.selectById(2L)).thenReturn(dstEntity);
            com.sqlmanager.common.security.JdbcConnectionFactory connections = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);
            org.mockito.Mockito.when(connections.getConnection(srcEntity)).thenReturn(source);
            org.mockito.Mockito.when(connections.getConnection(dstEntity)).thenReturn(target);

            ObjectMapper mapperJson = new ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode snapshot = mapperJson.createObjectNode();
            snapshot.put("capabilityVersion", "jdbc-batch-v1");
            snapshot.putObject("plan").putObject("source").put("connectionId", 1L).put("table", "orders");
            snapshot.with("plan").putObject("sink").put("connectionId", 2L).put("table", "orders");
            snapshot.putArray("connections").addObject().put("id", 1L)
                    .put("configurationHash", EtlJdbcCompiler.configurationHash(srcEntity))
                    .put("credentialRef", "datasource:1");
            String snapshotHash = String.join("", java.util.Collections.nCopies(64, "a"));
            com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
            org.mockito.Mockito.when(flowStore.getVersion("flow-missing-refs", "version-missing-refs"))
                    .thenReturn(new java.util.LinkedHashMap<String, Object>() {{ put("snapshotHash", snapshotHash); put("snapshot", snapshot); }});
            Map<String, Object> run = new java.util.LinkedHashMap<>();
            run.put("flowId", "flow-missing-refs"); run.put("versionId", "version-missing-refs");
            run.put("snapshotHash", snapshotHash); run.put("status", "SUCCEEDED");
            org.mockito.Mockito.when(flowStore.getRun("run-missing-refs")).thenReturn(run);

            EtlReconcileService service = new EtlReconcileService(jdbc, mapper, connections, flowStore, mapperJson);
            Map<String, Object> report = service.reconcileRun("run-missing-refs");
            assertEquals("ERROR", report.get("status"));
            assertFalse(Boolean.TRUE.equals(report.get("matched")));
            org.mockito.Mockito.verifyNoInteractions(connections);
        }
    }

    @Test
    void reconcileRunFailsClosedOnMultipleJdbcSinks() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_multi_sink");
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, source_count BIGINT NOT NULL DEFAULT 0, target_count BIGINT NOT NULL DEFAULT 0, reject_count BIGINT NOT NULL DEFAULT 0, diff_count BIGINT NOT NULL DEFAULT 0, status VARCHAR(32) NOT NULL DEFAULT 'PENDING', detail_json TEXT, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        ObjectMapper mapper = new ObjectMapper();
        com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        String hash = String.join("", java.util.Collections.nCopies(64, "a"));
        com.fasterxml.jackson.databind.JsonNode snapshot = mapper.readTree("{\"plan\":{\"sources\":[{\"connectionId\":1,\"table\":\"orders\"}],\"sinks\":[{\"kind\":\"JDBC_SINK\",\"connectionId\":2,\"table\":\"orders\"},{\"kind\":\"JDBC_SINK\",\"connectionId\":3,\"table\":\"orders_archive\"}]}}");
        org.mockito.Mockito.when(flowStore.getVersion("flow-multi", "version-multi")).thenReturn(new java.util.LinkedHashMap<String, Object>() {{ put("snapshotHash", hash); put("snapshot", snapshot); }});
        java.util.Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("flowId", "flow-multi"); run.put("versionId", "version-multi"); run.put("snapshotHash", hash); run.put("status", "SUCCEEDED"); run.put("rejectedRows", 0L); run.put("readRows", 2L); run.put("writtenRows", 2L);
        org.mockito.Mockito.when(flowStore.getRun("run-multi")).thenReturn(run);
        com.sqlmanager.common.security.JdbcConnectionFactory connections = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);
        com.sqlmanager.mapper.DataSourceMapper dataSourceMapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
        EtlReconcileService service = new EtlReconcileService(jdbc, dataSourceMapper, connections, flowStore, mapper);
        Map<String, Object> report = service.reconcileRun("run-multi");
        assertEquals("ERROR", report.get("status"));
        assertFalse(Boolean.TRUE.equals(report.get("matched")));
        org.mockito.Mockito.verifyNoInteractions(connections);
    }
    @Test
    void fullCoverageStandaloneDetailMatchesPersistedTopLevelVerdict() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_full_standalone");
        JdbcDataSource srcDs = newH2("src_full_standalone");
        JdbcDataSource dstDs = newH2("dst_full_standalone");
        EtlReconcileService service = newService(mgmtDs);
        try (Connection src = srcDs.getConnection(); Connection dst = dstDs.getConnection();
             Statement source = src.createStatement(); Statement target = dst.createStatement()) {
            source.execute("CREATE TABLE same_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            target.execute("CREATE TABLE same_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            source.execute("INSERT INTO same_rows VALUES (1,'same')");
            target.execute("INSERT INTO same_rows VALUES (1,'same')");
            Map<String, Object> report = service.runStandaloneOnConnections(src, null, "same_rows", "same_rows",
                    dst, null, "same_rows", "same_rows", "id", 10);
            assertEquals("MATCHED", report.get("status"));
            assertEquals(Boolean.TRUE, report.get("matched"));
            @SuppressWarnings("unchecked") Map<String, Object> detail = (Map<String, Object>) report.get("detail");
            assertEquals(Boolean.TRUE, detail.get("matched"));
            Map<String, Object> persisted = service.getReport(String.valueOf(report.get("jobId")));
            @SuppressWarnings("unchecked") Map<String, Object> persistedDetail = (Map<String, Object>) persisted.get("detail");
            assertEquals(Boolean.TRUE, persisted.get("matched"));
            assertEquals(Boolean.TRUE, persistedDetail.get("matched"));
        }
    }

    @Test
    void typedCanonicalPreventsNullSentinelAndNumericTextCollisionsAndIgnoresRowOrder() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_typed");
        JdbcDataSource srcDs = newH2("src_typed");
        JdbcDataSource dstDs = newH2("dst_typed");
        EtlReconcileService service = newService(mgmtDs);
        try (Connection src = srcDs.getConnection(); Connection dst = dstDs.getConnection();
             Statement source = src.createStatement(); Statement target = dst.createStatement()) {
            source.execute("CREATE TABLE typed_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            target.execute("CREATE TABLE typed_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            source.execute("INSERT INTO typed_rows VALUES (1, NULL), (2, 'same')");
            target.execute("INSERT INTO typed_rows VALUES (2, 'same'), (1, '<NULL>')");
            Map<String, Object> nullCollision = service.reconcileConnections("typed-null-" + UUID.randomUUID(), src,
                    "typed_rows", dst, "typed_rows", 0L, 20);
            assertEquals("MISMATCH", nullCollision.get("status"));
            assertFalse(Boolean.TRUE.equals(nullCollision.get("matched")));

            source.execute("DROP TABLE typed_rows");
            target.execute("DROP TABLE typed_rows");
            source.execute("CREATE TABLE typed_rows (id INT PRIMARY KEY, payload INT)");
            target.execute("CREATE TABLE typed_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            source.execute("INSERT INTO typed_rows VALUES (1, 1)");
            target.execute("INSERT INTO typed_rows VALUES (1, '1')");
            Map<String, Object> typeCollision = service.reconcileConnections("typed-number-" + UUID.randomUUID(), src,
                    "typed_rows", dst, "typed_rows", 0L, 20);
            assertEquals("MISMATCH", typeCollision.get("status"));
        }
    }

    @Test
    void boundedStandaloneSampleNeverClaimsFullMatchOrRepairsUnsampledRows() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_sampled");
        JdbcDataSource srcDs = newH2("src_sampled");
        JdbcDataSource dstDs = newH2("dst_sampled");
        EtlReconcileService service = newService(mgmtDs);
        try (Connection src = srcDs.getConnection(); Connection dst = dstDs.getConnection();
             Statement source = src.createStatement(); Statement target = dst.createStatement()) {
            source.execute("CREATE TABLE sample_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            target.execute("CREATE TABLE sample_rows (id INT PRIMARY KEY, payload VARCHAR(32))");
            source.execute("INSERT INTO sample_rows VALUES (1,'10'),(2,'20'),(3,'30')");
            target.execute("INSERT INTO sample_rows VALUES (1,'10'),(2,'999'),(3,'30')");
            Map<String, Object> report = service.runStandaloneOnConnections(src, null, "sample_rows", "sample_rows",
                    dst, null, "sample_rows", "sample_rows", "id", 2);
            assertEquals("MISMATCH", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            @SuppressWarnings("unchecked") List<Map<String, Object>> sampleDiffs = (List<Map<String, Object>>) report.get("diffs");
            assertEquals(1, sampleDiffs.size());
            assertEquals(Boolean.FALSE, report.get("repairSqlAvailable"));
            @SuppressWarnings("unchecked") Map<String, Object> detail = (Map<String, Object>) report.get("detail");
            assertNotNull(detail);
            assertFalse(String.valueOf(detail.get("repairSql")).contains("UPDATE sample_rows SET"));
            assertFalse(String.valueOf(detail.get("repairSql")).contains("INSERT INTO sample_rows"));
        }
    }

    @Test
    void reconcileMatchesDetectsMismatchAndFailsClosedOnQueryError() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt");
        JdbcDataSource srcDs = newH2("src");
        JdbcDataSource dstDs = newH2("dst");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection srcConn = srcDs.getConnection();
             Connection dstConn = dstDs.getConnection();
             Statement srcStmt = srcConn.createStatement();
             Statement dstStmt = dstConn.createStatement()) {
            srcStmt.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT, note VARCHAR(64))");
            dstStmt.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT, note VARCHAR(64))");
            srcStmt.execute("INSERT INTO orders VALUES (1, 100, 'ok'), (2, 200, 'paid')");
            dstStmt.execute("INSERT INTO orders VALUES (1, 100, 'ok'), (2, 200, 'paid')");

            String matchRunId = "run-" + UUID.randomUUID();
            Map<String, Object> match = service.reconcileConnections(matchRunId, srcConn, "orders", dstConn, "orders", 0L, 100);
            assertEquals("MATCHED", match.get("status"));
            assertEquals(Boolean.TRUE, match.get("matched"));
            assertEquals(2L, ((Number) match.get("sourceCount")).longValue());
            assertEquals(2L, ((Number) match.get("targetCount")).longValue());
            assertEquals(0L, ((Number) match.get("diffCount")).longValue());

            // Durable reload by runId
            Map<String, Object> loaded = service.getReport(matchRunId);
            assertNotNull(loaded);
            assertEquals("MATCHED", loaded.get("status"));
            assertEquals(2L, ((Number) loaded.get("sourceCount")).longValue());

            // One-row mismatch with identical row count -> must NOT match
            dstStmt.execute("UPDATE orders SET amount = 999 WHERE id = 2");
            String mismatchRunId = "run-" + UUID.randomUUID();
            Map<String, Object> mismatch = service.reconcileConnections(mismatchRunId, srcConn, "orders", dstConn, "orders", 0L, 100);
            assertEquals("MISMATCH", mismatch.get("status"));
            assertEquals(Boolean.FALSE, mismatch.get("matched"));
            assertTrue(((Number) mismatch.get("diffCount")).longValue() >= 1L);

            // Missing source table -> MUST record ERROR, never 0 / MATCHED
            String errRunId = "run-" + UUID.randomUUID();
            Map<String, Object> errorReport = service.reconcileConnections(errRunId, srcConn, "non_existent_table", dstConn, "orders", 0L, 100);
            assertEquals("ERROR", errorReport.get("status"));
            assertEquals(Boolean.FALSE, errorReport.get("matched"));
            assertEquals(-1L, ((Number) errorReport.get("sourceCount")).longValue());
        }
    }

    @Test
    void standaloneDualTableValidationProducesReadOnlyRepairSqlWithoutAutoApplying() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_standalone");
        JdbcDataSource srcDs = newH2("src_standalone");
        JdbcDataSource dstDs = newH2("dst_standalone");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection srcConn = srcDs.getConnection();
             Connection dstConn = dstDs.getConnection();
             Statement srcStmt = srcConn.createStatement();
             Statement dstStmt = dstConn.createStatement()) {
            srcStmt.execute("CREATE TABLE accounts (id INT PRIMARY KEY, name VARCHAR(64), balance INT)");
            dstStmt.execute("CREATE TABLE accounts (id INT PRIMARY KEY, name VARCHAR(64), balance INT)");
            srcStmt.execute("INSERT INTO accounts VALUES (1, 'Alice', 500), (2, 'Bob', 800), (3, 'Cara', 300)");
            dstStmt.execute("INSERT INTO accounts VALUES (1, 'Alice', 500), (2, 'Bob', 100), (4, 'Extra', 50)");

            Map<String, Object> report = service.runStandaloneOnConnections(
                    srcConn, null, "accounts", "accounts",
                    dstConn, null, "accounts", "accounts",
                    "id", 500);
            assertEquals("MISMATCH", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            assertEquals(3L, ((Number) report.get("sourceCount")).longValue());
            assertEquals(3L, ((Number) report.get("targetCount")).longValue());
            assertEquals(Boolean.TRUE, report.get("repairSqlReadOnly"));
            assertEquals(Boolean.FALSE, report.get("repairSqlAutoApplied"));

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> diffs = (List<Map<String, Object>>) report.get("diffs");
            assertEquals(3, diffs.size()); // MISSING_IN_TARGET(3), VALUE_MISMATCH(2), EXTRA_IN_TARGET(4)

            String jobId = String.valueOf(report.get("jobId"));
            Map<String, Object> sqlArtifact = service.getRepairSql(jobId);
            assertNotNull(sqlArtifact);
            assertEquals(Boolean.TRUE, sqlArtifact.get("readOnly"));
            assertEquals(Boolean.FALSE, sqlArtifact.get("autoApplied"));
            String sql = String.valueOf(sqlArtifact.get("sql"));
            Map<String, Object> persisted = service.getReport(jobId);
            assertNotNull(persisted);
            @SuppressWarnings("unchecked") Map<String, Object> persistedDetail = (Map<String, Object>) persisted.get("detail");
            assertEquals(Boolean.FALSE, persisted.get("matched"));
            assertEquals(Boolean.FALSE, persistedDetail.get("matched"));
            assertTrue(sql.contains("READ-ONLY REPAIR SQL ARTIFACT"), sql);
            assertTrue(sql.contains("INSERT INTO accounts"), sql);
            assertTrue(sql.contains("UPDATE accounts SET"), sql);
            assertTrue(sql.contains("-- REVIEW BEFORE EXECUTING: DELETE FROM accounts"), sql);

            // Target DB MUST remain untouched (repair SQL is read-only pending human approval)
            try (java.sql.ResultSet rs = dstStmt.executeQuery("SELECT balance FROM accounts WHERE id = 2")) {
                assertTrue(rs.next());
                assertEquals(100, rs.getInt(1), "Target table must not be modified automatically");
            }

            // Negative: querying missing table fails loudly with SQLException (never 0/MATCHED)
            assertThrows(SQLException.class, () -> service.runStandaloneOnConnections(
                    srcConn, null, "missing_tbl", "missing_tbl",
                    dstConn, null, "accounts", "accounts",
                    "id", 500));
        }
    }

    @Test
    void concurrentReconcileReportUpsertsForSameRunIdSucceedWithoutDuplicateKeyFailure() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_reconcile_race");
        JdbcDataSource srcDs = newH2("src_reconcile_race");
        JdbcDataSource dstDs = newH2("dst_reconcile_race");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection setupSrc = srcDs.getConnection(); Connection setupDst = dstDs.getConnection();
             Statement s1 = setupSrc.createStatement(); Statement s2 = setupDst.createStatement()) {
            s1.execute("CREATE TABLE items (id INT PRIMARY KEY, v VARCHAR(32))");
            s2.execute("CREATE TABLE items (id INT PRIMARY KEY, v VARCHAR(32))");
            s1.execute("INSERT INTO items VALUES (1,'a'),(2,'b')");
            s2.execute("INSERT INTO items VALUES (1,'a'),(2,'b')");
        }

        String sharedRunId = "run-concurrent-reconcile";
        int threads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Map<String, Object>>> futures = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try (Connection src = srcDs.getConnection(); Connection dst = dstDs.getConnection()) {
                        ready.countDown();
                        start.await();
                        return service.reconcileConnections(sharedRunId, src, "items", dst, "items", 0L, 100);
                    }
                }));
            }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            for (java.util.concurrent.Future<Map<String, Object>> f : futures) {
                Map<String, Object> report = f.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("MATCHED", report.get("status"));
                assertEquals(Boolean.TRUE, report.get("matched"));
            }
            Map<String, Object> stored = service.getReport(sharedRunId);
            assertNotNull(stored);
            assertEquals("MATCHED", stored.get("status"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reconcileDetectsConcurrentMutationBetweenCountAndRowScanAsIncomplete() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_reconcile_mut");
        JdbcDataSource srcDs = newH2("src_reconcile_mut");
        JdbcDataSource dstDs = newH2("dst_reconcile_mut");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection realSrc = srcDs.getConnection(); Connection realDst = dstDs.getConnection();
             Statement s1 = realSrc.createStatement(); Statement s2 = realDst.createStatement()) {
            s1.execute("CREATE TABLE live_orders (id INT PRIMARY KEY, amount INT)");
            s2.execute("CREATE TABLE live_orders (id INT PRIMARY KEY, amount INT)");
            s1.execute("INSERT INTO live_orders VALUES (1,10),(2,20)");
            s2.execute("INSERT INTO live_orders VALUES (1,10),(2,20)");

            java.util.concurrent.atomic.AtomicBoolean mutated = new java.util.concurrent.atomic.AtomicBoolean(false);
            Connection mutatingDst = (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    R8B12ReconcileAndStandaloneValidationTest.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1
                                && String.valueOf(args[0]).startsWith("SELECT * FROM ")
                                && !String.valueOf(args[0]).contains("WHERE 1=0")
                                && mutated.compareAndSet(false, true)) {
                            try (Statement writer = realDst.createStatement()) {
                                writer.execute("INSERT INTO live_orders VALUES (3,30)");
                            }
                        }
                        try {
                            return method.invoke(realDst, args);
                        } catch (java.lang.reflect.InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    });

            Map<String, Object> report = service.reconcileConnections(
                    "run-mutated", realSrc, "live_orders", mutatingDst, "live_orders", 0L, 100);
            assertEquals("INCOMPLETE", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            @SuppressWarnings("unchecked")
            Map<String, Object> detail = (Map<String, Object>) report.get("detail");
            assertEquals("INCONSISTENT_SNAPSHOT", detail.get("coverageMode"));
            assertEquals("CONCURRENT_MUTATION_DETECTED", detail.get("inconclusiveReason"));
        }
    }

    @Test
    void standaloneDualTableWithDifferentRowCountsStillProducesInsertDiffAndRepairSqlOnFullScan() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_standalone_diff_counts");
        JdbcDataSource srcDs = newH2("src_standalone_diff_counts");
        JdbcDataSource dstDs = newH2("dst_standalone_diff_counts");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection srcConn = srcDs.getConnection(); Connection dstConn = dstDs.getConnection();
             Statement s1 = srcConn.createStatement(); Statement s2 = dstConn.createStatement()) {
            s1.execute("CREATE TABLE items (id INT PRIMARY KEY, name VARCHAR(32))");
            s2.execute("CREATE TABLE items (id INT PRIMARY KEY, name VARCHAR(32))");
            s1.execute("INSERT INTO items VALUES (1,'A'),(2,'B'),(3,'C')");
            s2.execute("INSERT INTO items VALUES (1,'A'),(2,'B')");

            Map<String, Object> report = service.runStandaloneOnConnections(
                    srcConn, null, "items", "items", dstConn, null, "items", "items", "id", 100);
            assertEquals("MISMATCH", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> diffs = (List<Map<String, Object>>) report.get("diffs");
            assertEquals(1, diffs.size());
            assertEquals("MISSING_IN_TARGET", diffs.get(0).get("diffType"));
            Map<String, Object> sqlArtifact = service.getRepairSql(String.valueOf(report.get("jobId")));
            assertTrue(String.valueOf(sqlArtifact.get("sql")).contains("INSERT INTO items"));
        }
    }

    @Test
    void standaloneDualTableRejectsCompositePrimaryKeyEvenOnFullScan() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_standalone_comp_pk");
        JdbcDataSource srcDs = newH2("src_standalone_comp_pk");
        JdbcDataSource dstDs = newH2("dst_standalone_comp_pk");
        EtlReconcileService service = newService(mgmtDs);

        try (Connection srcConn = srcDs.getConnection(); Connection dstConn = dstDs.getConnection();
             Statement s1 = srcConn.createStatement(); Statement s2 = dstConn.createStatement()) {
            s1.execute("CREATE TABLE comp_items (tenant_id INT, id INT, val INT, PRIMARY KEY (tenant_id, id))");
            s2.execute("CREATE TABLE comp_items (tenant_id INT, id INT, val INT, PRIMARY KEY (tenant_id, id))");
            s1.execute("INSERT INTO comp_items VALUES (1,10,100),(2,20,200)");
            s2.execute("INSERT INTO comp_items VALUES (1,10,100),(2,20,999)");

            Map<String, Object> report = service.runStandaloneOnConnections(
                    srcConn, null, "comp_items", "comp_items", dstConn, null, "comp_items", "comp_items", null, 100);
            assertEquals("INCOMPLETE", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            assertEquals(Boolean.FALSE, report.get("repairSqlAvailable"));
            @SuppressWarnings("unchecked")
            Map<String, Object> detail = (Map<String, Object>) report.get("detail");
            assertEquals("COMPOSITE_KEY_UNSUPPORTED", detail.get("inconclusiveReason"));
        }
    }

    @Test
    void reconcileRunUsesCounterOnlyForNonJdbcFileSnapshotWithEmptyConnections() throws Exception {
        JdbcDataSource mgmtDs = newH2("mgmt_file_counter");
        JdbcTemplate jdbc = new JdbcTemplate(mgmtDs);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, source_count BIGINT NOT NULL DEFAULT 0, target_count BIGINT NOT NULL DEFAULT 0, reject_count BIGINT NOT NULL DEFAULT 0, diff_count BIGINT NOT NULL DEFAULT 0, status VARCHAR(32) NOT NULL DEFAULT 'PENDING', detail_json TEXT, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        ObjectMapper mapperJson = new ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode snapshot = mapperJson.readTree(
                "{\"capabilityVersion\":\"file-output-v9-quality-reject-v1\",\"connections\":[],\"plan\":{\"source\":{\"kind\":\"FILE_SOURCE\"},\"sink\":{\"kind\":\"FILE_SINK\"}}}");
        String hash = String.join("", java.util.Collections.nCopies(64, "b"));
        EtlFlowStore flowStore = org.mockito.Mockito.mock(EtlFlowStore.class);
        org.mockito.Mockito.when(flowStore.getVersion("flow-file", "ver-file"))
                .thenReturn(new java.util.LinkedHashMap<String, Object>() {{ put("snapshotHash", hash); put("snapshot", snapshot); }});
        Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("flowId", "flow-file"); run.put("versionId", "ver-file"); run.put("snapshotHash", hash);
        run.put("status", "SUCCEEDED"); run.put("readRows", 5L); run.put("writtenRows", 5L); run.put("rejectedRows", 0L);
        org.mockito.Mockito.when(flowStore.getRun("run-file")).thenReturn(run);
        com.sqlmanager.mapper.DataSourceMapper dsMapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
        com.sqlmanager.common.security.JdbcConnectionFactory connFactory = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);

        EtlReconcileService service = new EtlReconcileService(jdbc, dsMapper, connFactory, flowStore, mapperJson);
        Map<String, Object> report = service.reconcileRun("run-file");
        assertEquals("COUNTER_ONLY", report.get("status"));
        assertEquals(Boolean.FALSE, report.get("matched"));
        org.mockito.Mockito.verifyNoInteractions(connFactory);
    }
}
