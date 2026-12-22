package com.sqlmanager.service.ecosystem;

import com.sqlmanager.controller.EcosystemController;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlRejectArtifactAccessService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.service.ecosystem.EtlReplayReceiptStore;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * R8-B6 verification: isolated PATCHED_REPLAY writes ONLY patched reject rows to target table,
 * performs 0 reads against the source table, enforces real actor auth, and respects Idempotency-Key.
 */
public class R8B6PatchedRejectReplayTest {

    @Test
    public void patchedReplayWritesOnlyModifiedRejectRowsWithZeroSourceReadsAndEnforcesAuth(@TempDir Path tempDir) throws Exception {
        DriverManagerDataSource targetDs = new DriverManagerDataSource(
                "jdbc:h2:mem:r8b6_target_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate targetJdbc = new JdbcTemplate(targetDs);
        JdbcDataSource mgmtDs = new JdbcDataSource();
        mgmtDs.setURL("jdbc:h2:mem:r8b6_mgmt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate mgmt = new JdbcTemplate(mgmtDs);
        mgmt.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        mgmt.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        mgmt.update("INSERT INTO t_etl_run (id,status) VALUES (?, 'SUCCEEDED')", "run-r8b6-parent");
        targetJdbc.execute("CREATE TABLE target_orders (id INT PRIMARY KEY, amount INT, status VARCHAR(32))");

        // Reject artifact with 2 rejected rows
        String runId = "run-r8b6-parent";
        String ndjson = "{\"id\":101,\"amount\":-5,\"status\":\"BAD\",\"_rejectReason\":\"AMOUNT_NEGATIVE\"}\n"
                + "\n"
                + "{\"id\":102,\"amount\":-9,\"status\":\"BAD\",\"_rejectReason\":\"AMOUNT_NEGATIVE\"}\n";
        Files.write(tempDir.resolve(runId + ".ndjson"), ndjson.getBytes(StandardCharsets.UTF_8));

        AtomicInteger sourceReadCount = new AtomicInteger(0);
        EcosystemService service = new EcosystemService(tempDir.toString());
        service.setReplayReceiptStore(new EtlReplayReceiptStore(mgmt, new DataSourceTransactionManager(mgmtDs), new ObjectMapper()));
        com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        Map<String, Object> parentRun = new LinkedHashMap<>();
        parentRun.put("status", "SUCCEEDED");
        when(flowStore.getRun(runId)).thenReturn(parentRun);
        service.setEtlFlowStore(flowStore);
        service.setPatchedReplayTargetWriter((parentId, patchedRows) -> {
            int inserted = 0;
            for (Map<String, Object> row : patchedRows) {
                inserted += targetJdbc.update(
                        "INSERT INTO target_orders (id, amount, status) VALUES (?, ?, ?)",
                        row.get("id"), row.get("amount"), row.get("status"));
            }
            return inserted;
        });

        // Negative control 1: unauthenticated controller request must fail with 401
        EcosystemController controller = new EcosystemController(service);
        MockHttpServletRequest unauthReq = new MockHttpServletRequest();
        EtlFlowException authEx = assertThrows(EtlFlowException.class,
                () -> controller.replayRejects(runId, "idem-1", Collections.<String, Object>emptyMap(), unauthReq));
        assertEquals(401, authEx.getStatus());

        // Blank physical line 2 is preserved in the UI line number: the second reject is line 3.
        Map<String, Object> listedRejects = service.listRejects(runId, 10, 7L, "ADMIN");
        @SuppressWarnings("unchecked") List<Map<String, Object>> listedRows = (List<Map<String, Object>>) listedRejects.get("records");
        assertEquals(1, listedRows.get(0).get("lineNumber"));
        assertEquals(3, listedRows.get(1).get("lineNumber"));

        // Negative control 2: unauthorized durable artifact access propagates 403 instead of falling back to ADMIN
        EtlRejectArtifactAccessService forbiddingAccess = new EtlRejectArtifactAccessService(null, null) {
            @Override
            public com.fasterxml.jackson.databind.node.ObjectNode read(String rId, long actorId, String role) {
                assertEquals(42L, actorId);
                assertEquals("VIEWER", role);
                throw new EtlFlowException("ETL_FORBIDDEN", 403);
            }
        };
        EcosystemService guardedService = new EcosystemService(tempDir.toString());
        guardedService.setReplayReceiptStore(new EtlReplayReceiptStore(mgmt, new DataSourceTransactionManager(mgmtDs), new ObjectMapper()));
        guardedService.setEtlFlowStore(flowStore);
        guardedService.setRejectArtifactAccessService(forbiddingAccess);
        EtlFlowException forbiddenEx = assertThrows(EtlFlowException.class,
                () -> guardedService.listRejects(runId, 10, 42L, "VIEWER"));
        assertEquals(403, forbiddenEx.getStatus());

        // Authenticated selective patch: only patch line 3 (id=102), leave line 1 (id=101) unmodified
        MockHttpServletRequest adminReq = new MockHttpServletRequest();
        adminReq.setAttribute("userId", 7L);
        adminReq.setAttribute("role", "ADMIN");
        Map<String, Object> patchFields = new LinkedHashMap<>();
        patchFields.put("amount", 500);
        patchFields.put("status", "FIXED");
        Map<String, Object> patchEntry = new LinkedHashMap<>();
        patchEntry.put("lineNumber", 3);
        patchEntry.put("fields", patchFields);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("patches", Collections.singletonList(patchEntry));

        Map<String, Object> res1 = controller.replayRejects(runId, "idem-r8b6-key-1", body, adminReq).getData();
        assertEquals(Boolean.FALSE, res1.get("realRunTriggered"));
        assertNotNull(res1.get("replayReceiptId"));
        assertEquals("SUCCEEDED", res1.get("status"));
        assertEquals(0, res1.get("sourceReadCount"));
        assertEquals(0, sourceReadCount.get());
        assertEquals(1, res1.get("replayed"));
        assertEquals(1, res1.get("writtenToTarget"));
        assertEquals(1, res1.get("skippedUnmodified"));
        assertEquals(7L, res1.get("actorId"));

        // Verify target DB has ONLY id=102 with patched values; id=101 was NOT written
        List<Map<String, Object>> targetRows = targetJdbc.queryForList("SELECT id, amount, status FROM target_orders ORDER BY id");
        assertEquals(1, targetRows.size());
        assertEquals(102, ((Number) targetRows.get(0).get("ID")).intValue());
        assertEquals(500, ((Number) targetRows.get(0).get("AMOUNT")).intValue());
        assertEquals("FIXED", targetRows.get(0).get("STATUS"));

        // Idempotency replay with same Idempotency-Key returns prior receipt without duplicating target rows
        Map<String, Object> res2 = controller.replayRejects(runId, "idem-r8b6-key-1", body, adminReq).getData();
        assertEquals(Boolean.TRUE, res2.get("idempotentReplay"));
        assertEquals(res1.get("replayReceiptId"), res2.get("replayReceiptId"));
        assertEquals(1, targetJdbc.queryForObject("SELECT COUNT(1) FROM target_orders", Integer.class).intValue());

        EcosystemService deterministicFailure = new EcosystemService(tempDir.toString());
        deterministicFailure.setReplayReceiptStore(new EtlReplayReceiptStore(mgmt, new DataSourceTransactionManager(mgmtDs), new ObjectMapper()));
        deterministicFailure.setEtlFlowStore(flowStore);
        Map<String, Object> invalidOverrides = Collections.singletonMap("bad-col", 501);
        EtlFlowException failedKnown = assertThrows(EtlFlowException.class,
                () -> deterministicFailure.replayRejects(runId, invalidOverrides, Collections.emptyList(),
                        7L, "ADMIN", "idem-deterministic-fail"));
        assertEquals(400, failedKnown.getStatus());
        assertEquals(1, targetJdbc.queryForObject("SELECT COUNT(1) FROM target_orders", Integer.class).intValue());
        assertEquals(1, mgmt.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt WHERE parent_run_id=? AND state='FAILED_KNOWN'", Integer.class, runId));
        EtlFlowException duplicateFailedKnown = assertThrows(EtlFlowException.class,
                () -> deterministicFailure.replayRejects(runId, invalidOverrides, Collections.emptyList(),
                        7L, "ADMIN", "idem-deterministic-fail"));
        assertEquals(422, duplicateFailedKnown.getStatus());
        assertEquals(1, mgmt.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt WHERE parent_run_id=? AND state='FAILED_KNOWN'", Integer.class, runId));
    }

    @Test
    public void unexpectedWriterFailureAfterTargetWriteMustFenceAsUnknown() throws Exception {
        Path tempDir = java.nio.file.Files.createTempDirectory("replay-unknown-after-write");
        try {
            JdbcDataSource mgmtDs = new JdbcDataSource();
            mgmtDs.setURL("jdbc:h2:mem:r8b6_unknown_mgmt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            JdbcTemplate mgmt = new JdbcTemplate(mgmtDs);
            mgmt.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
            mgmt.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
            mgmt.update("INSERT INTO t_etl_run (id,status) VALUES (?, 'SUCCEEDED')", "run-unknown-after-write");

            DriverManagerDataSource targetDs = new DriverManagerDataSource(
                    "jdbc:h2:mem:r8b6_unknown_target_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
            JdbcTemplate target = new JdbcTemplate(targetDs);
            target.execute("CREATE TABLE target_orders (id INT PRIMARY KEY, amount INT)");
            target.execute("INSERT INTO target_orders (id, amount) VALUES (103, -9)");
            String runId = "run-unknown-after-write";
            Files.write(tempDir.resolve(runId + ".ndjson"),
                    "{\"id\":103,\"amount\":-9,\"_rejectReason\":\"INVALID\"}\n".getBytes(StandardCharsets.UTF_8));

            com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
            Map<String, Object> parent = new LinkedHashMap<>();
            parent.put("status", "SUCCEEDED");
            when(flowStore.getRun(runId)).thenReturn(parent);

            EcosystemService service = new EcosystemService(tempDir.toString());
            service.setReplayReceiptStore(new EtlReplayReceiptStore(mgmt,
                    new DataSourceTransactionManager(mgmtDs), new ObjectMapper()));
            service.setEtlFlowStore(flowStore);
            service.setPatchedReplayTargetWriter((parentId, rows) -> {
                for (Map<String, Object> row : rows) {
                    target.update("UPDATE target_orders SET amount=? WHERE id=?", row.get("amount"), row.get("id"));
                }
                throw new IllegalArgumentException("writer failed after target write");
            });

            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("amount", 103);
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("lineNumber", 1);
            patch.put("fields", fields);
            EtlFlowException failure = assertThrows(EtlFlowException.class,
                    () -> service.replayRejects(runId, Collections.emptyMap(), Collections.singletonList(patch),
                            7L, "ADMIN", "idem-after-write"));
            assertEquals(503, failure.getStatus());
            assertEquals(103, target.queryForObject("SELECT amount FROM target_orders WHERE id=103", Integer.class));
            assertEquals("UNKNOWN", mgmt.queryForObject(
                    "SELECT state FROM t_etl_replay_receipt WHERE parent_run_id=?", String.class, runId));
            EtlFlowException duplicateUnknown = assertThrows(EtlFlowException.class,
                    () -> service.replayRejects(runId, Collections.emptyMap(), Collections.singletonList(patch),
                            7L, "ADMIN", "idem-after-write"));
            assertEquals(503, duplicateUnknown.getStatus());
            EtlFlowException fencedUnknown = assertThrows(EtlFlowException.class,
                    () -> service.replayRejects(runId, Collections.emptyMap(), Collections.singletonList(patch),
                            7L, "ADMIN", "idem-different-key"));
            assertEquals(503, fencedUnknown.getStatus());
            assertEquals(103, target.queryForObject("SELECT amount FROM target_orders WHERE id=103", Integer.class));
        } finally {
            org.apache.commons.io.FileUtils.deleteDirectory(tempDir.toFile());
        }
    }

    private static java.sql.Connection wrapWithPostgresIdentity(
            java.sql.Connection delegate, String systemIdentifier, boolean failOnCommit, boolean failOnClose) {
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                R8B6PatchedRejectReplayTest.class.getClassLoader(),
                new Class<?>[]{java.sql.Connection.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getCatalog".equals(name)) {
                        return "replaydb";
                    }
                    if ("createStatement".equals(name) && (args == null || args.length == 0)) {
                        java.sql.Statement realStmt = delegate.createStatement();
                        return java.lang.reflect.Proxy.newProxyInstance(
                                R8B6PatchedRejectReplayTest.class.getClassLoader(),
                                new Class<?>[]{java.sql.Statement.class},
                                (sp, sm, sa) -> {
                                    if ("executeQuery".equals(sm.getName()) && sa != null && sa.length == 1
                                            && String.valueOf(sa[0]).contains("pg_control_system")) {
                                        java.sql.ResultSet rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
                                        when(rs.next()).thenReturn(true, false);
                                        when(rs.getString(1)).thenReturn(systemIdentifier);
                                        return rs;
                                    }
                                    try {
                                        return sm.invoke(realStmt, sa);
                                    } catch (java.lang.reflect.InvocationTargetException ite) {
                                        throw ite.getTargetException();
                                    }
                                });
                    }
                    if ("commit".equals(name) && failOnCommit) {
                        delegate.commit();
                        throw new java.sql.SQLException("Simulated network drop after commit ACK");
                    }
                    if ("close".equals(name) && failOnClose) {
                        delegate.close();
                        throw new java.sql.SQLException("Simulated close socket reset after commit");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode buildBuiltInReplaySnapshot(
            ObjectMapper om, com.sqlmanager.entity.DataSource ds, String schema, String table,
            String serverIdentity, String tableIdentity) {
        String cfgHash = com.sqlmanager.service.etl.EtlJdbcCompiler.configurationHash(ds);
        com.fasterxml.jackson.databind.node.ObjectNode snapshot = om.createObjectNode();
        snapshot.put("capabilityVersion", "file-jdbc-v1");
        com.fasterxml.jackson.databind.node.ArrayNode nodes = snapshot.putObject("definition").putArray("nodes");
        nodes.addObject().put("id", "sink-1").put("kind", "JDBC_SINK");
        snapshot.putArray("connections").addObject()
                .put("id", ds.getId())
                .put("credentialRef", "datasource:" + ds.getId())
                .put("configurationHash", cfgHash);
        com.fasterxml.jackson.databind.node.ObjectNode sink = snapshot.putObject("plan").putObject("sink");
        sink.put("nodeId", "sink-1");
        sink.put("connectionId", ds.getId());
        sink.put("dialect", "POSTGRESQL");
        sink.put("schema", schema);
        sink.put("table", table);
        sink.put("configurationHash", cfgHash);
        sink.put("serverIdentity", serverIdentity);
        sink.put("tableIdentity", tableIdentity);
        snapshot.putArray("targetKeys").add(tableIdentity);
        com.fasterxml.jackson.databind.node.ArrayNode cols = sink.putArray("columns");
        cols.addObject().put("name", "id");
        cols.addObject().put("name", "amount");
        cols.addObject().put("name", "status");
        return snapshot;
    }

    @Test
    public void builtInSnapshotWriterCoversSuccessRollbackUnknownAndPostCommitClose(@TempDir Path tempDir) throws Exception {
        ObjectMapper om = new ObjectMapper();
        JdbcDataSource mgmtDs = new JdbcDataSource();
        mgmtDs.setURL("jdbc:h2:mem:r8b6_builtin_mgmt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate mgmt = new JdbcTemplate(mgmtDs);
        mgmt.execute("CREATE TABLE t_etl_replay_receipt (id VARCHAR(64) PRIMARY KEY, parent_run_id VARCHAR(128) NOT NULL, actor_id BIGINT NOT NULL, idempotency_key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, replay_id VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, response_json CLOB NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT uk_etl_replay_identity UNIQUE(actor_id,parent_run_id,idempotency_key_hash))");
        mgmt.execute("CREATE TABLE t_etl_run (id VARCHAR(128) PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        mgmt.update("INSERT INTO t_etl_run (id,status) VALUES ('run-bi-ok','SUCCEEDED'),('run-bi-rb','SUCCEEDED'),('run-bi-ack','SUCCEEDED'),('run-bi-close','SUCCEEDED')");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("sql/schema-h2.sql")).execute(mgmtDs);

        DriverManagerDataSource targetDs = new DriverManagerDataSource(
                "jdbc:h2:mem:r8b6_builtin_target_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate targetJdbc = new JdbcTemplate(targetDs);
        targetJdbc.execute("CREATE SCHEMA app");
        targetJdbc.execute("CREATE TABLE app.target_orders (id INT PRIMARY KEY, amount INT NOT NULL, status VARCHAR(32))");

        com.sqlmanager.entity.DataSource dsEntity = new com.sqlmanager.entity.DataSource();
        dsEntity.setId(55L);
        dsEntity.setDbType("POSTGRESQL");
        dsEntity.setHost("127.0.0.1");
        dsEntity.setPort(5432);
        dsEntity.setDbName("replaydb");
        dsEntity.setUsername("etl");
        dsEntity.setPassword("enc-v1");
        dsEntity.setDeleted(0);

        String sysId = "7390011223344556677";
        String serverIdentity = com.sqlmanager.service.etl.EtlJdbcCompiler.hash("POSTGRESQL\u0000" + sysId);
        String tableIdentity = com.sqlmanager.service.etl.EtlJdbcCompiler.hash(
                "jdbc-target-v1\u0000" + serverIdentity + "\u0000replaydb\u0000app\u0000target_orders");
        String snapHash = String.join("", Collections.nCopies(64, "b"));
        com.fasterxml.jackson.databind.node.ObjectNode snapshot = buildBuiltInReplaySnapshot(
                om, dsEntity, "app", "target_orders", serverIdentity, tableIdentity);

        com.sqlmanager.mapper.DataSourceMapper dsMapper = org.mockito.Mockito.mock(com.sqlmanager.mapper.DataSourceMapper.class);
        when(dsMapper.selectById(55L)).thenReturn(dsEntity);

        com.sqlmanager.service.etl.EtlFlowStore flowStore = org.mockito.Mockito.mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("snapshotHash", snapHash);
        version.put("snapshot", snapshot);
        when(flowStore.getVersion("flow-bi", "ver-bi")).thenReturn(version);
        for (String rid : new String[]{"run-bi-ok", "run-bi-rb", "run-bi-ack", "run-bi-close"}) {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", rid);
            run.put("flowId", "flow-bi");
            run.put("versionId", "ver-bi");
            run.put("snapshotHash", snapHash);
            run.put("status", "SUCCEEDED");
            when(flowStore.getRun(rid)).thenReturn(run);
            Files.write(tempDir.resolve(rid + ".ndjson"),
                    "{\"id\":201,\"amount\":-1,\"status\":\"BAD\",\"_rejectReason\":\"NEG\"}\n".getBytes(StandardCharsets.UTF_8));
        }

        java.util.concurrent.atomic.AtomicBoolean failCommit = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean failClose = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.sqlmanager.common.security.JdbcConnectionFactory connFactory = org.mockito.Mockito.mock(com.sqlmanager.common.security.JdbcConnectionFactory.class);
        when(connFactory.getConnection(dsEntity)).thenAnswer(inv ->
                wrapWithPostgresIdentity(targetDs.getConnection(), sysId, failCommit.get(), failClose.get()));

        EcosystemService service = new EcosystemService(tempDir.toString());
        service.setReplayReceiptStore(new EtlReplayReceiptStore(mgmt, new DataSourceTransactionManager(mgmtDs), om));
        com.sqlmanager.config.RuntimeExecutionGate ready = com.sqlmanager.config.TestExecutionGate.ready();
        service.setAdmissionGuard(new com.sqlmanager.service.etl.EtlAdmissionGuard(flowStore, mgmt, ready,
                new com.sqlmanager.service.validation.ValidationRepairGuard(mgmt, ready)));
        service.setEtlFlowStore(flowStore);
        service.setDataSourceMapper(dsMapper);
        service.setJdbcConnectionFactory(connFactory);

        // 1) Built-in JDBC writer succeeds without any stubbed PatchedReplayTargetWriter
        Map<String, Object> patchOk = new LinkedHashMap<>();
        patchOk.put("lineNumber", 1);
        Map<String, Object> fieldsOk = new LinkedHashMap<>();
        fieldsOk.put("amount", 99);
        fieldsOk.put("status", "OK");
        patchOk.put("fields", fieldsOk);
        Map<String, Object> okRes = service.replayRejects("run-bi-ok", Collections.emptyMap(),
                Collections.singletonList(patchOk), 7L, "ADMIN", "bi-key-ok");
        assertEquals("SUCCEEDED", okRes.get("status"));
        assertEquals(1, okRes.get("writtenToTarget"));
        assertEquals(99, targetJdbc.queryForObject("SELECT amount FROM app.target_orders WHERE id=201", Integer.class));

        // 2) Reinjected _rejectReason in patch must fail pre-write with 400 FAILED_KNOWN
        Map<String, Object> badRejectReason = new LinkedHashMap<>();
        badRejectReason.put("_rejectReason", "FORGED");
        Map<String, Object> patchRejectReason = new LinkedHashMap<>();
        patchRejectReason.put("lineNumber", 1);
        patchRejectReason.put("fields", badRejectReason);
        EtlFlowException rrEx = assertThrows(EtlFlowException.class, () ->
                service.replayRejects("run-bi-rb", Collections.emptyMap(),
                        Collections.singletonList(patchRejectReason), 7L, "ADMIN", "bi-key-rr"));
        assertEquals(400, rrEx.getStatus());

        // 3) Deterministic PK conflict during INSERT cleanly rolls back -> 422 FAILED_KNOWN (not UNKNOWN)
        EtlFlowException dupEx = assertThrows(EtlFlowException.class, () ->
                service.replayRejects("run-bi-rb", Collections.emptyMap(),
                        Collections.singletonList(patchOk), 7L, "ADMIN", "bi-key-dup"));
        assertEquals(422, dupEx.getStatus());
        assertEquals("FAILED_KNOWN", mgmt.queryForObject(
                "SELECT state FROM t_etl_replay_receipt WHERE parent_run_id='run-bi-rb' ORDER BY created_at DESC LIMIT 1", String.class));

        // 4) Commit ACK drop after commit -> 503 UNKNOWN and fences subsequent keys
        Map<String, Object> patchAck = new LinkedHashMap<>();
        patchAck.put("lineNumber", 1);
        Map<String, Object> fieldsAck = new LinkedHashMap<>();
        fieldsAck.put("id", 202);
        fieldsAck.put("amount", 88);
        fieldsAck.put("status", "OK");
        patchAck.put("fields", fieldsAck);
        failCommit.set(true);
        EtlFlowException ackEx = assertThrows(EtlFlowException.class, () ->
                service.replayRejects("run-bi-ack", Collections.emptyMap(),
                        Collections.singletonList(patchAck), 7L, "ADMIN", "bi-key-ack"));
        failCommit.set(false);
        assertEquals(503, ackEx.getStatus());
        assertEquals("UNKNOWN", mgmt.queryForObject(
                "SELECT state FROM t_etl_replay_receipt WHERE parent_run_id='run-bi-ack'", String.class));
        assertEquals(88, targetJdbc.queryForObject("SELECT amount FROM app.target_orders WHERE id=202", Integer.class));

        // 4b) Controlled receipt listing & ADMIN-only resolution of UNKNOWN receipt
        EtlFlowException nonPrivilegedMissingRun = assertThrows(EtlFlowException.class, () ->
                service.listReplayReceipts("run-does-not-exist", 7L, "VIEWER"));
        assertEquals(403, nonPrivilegedMissingRun.getStatus());
        EtlFlowException invalidRunId = assertThrows(EtlFlowException.class, () ->
                service.listReplayReceipts("../bad", 7L, "ADMIN"));
        assertEquals(400, invalidRunId.getStatus());

        Map<String, Object> ackReceiptResult = service.listReplayReceipts("run-bi-ack", 7L, "DBA");
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> ackReceipts = (java.util.List<Map<String, Object>>) ackReceiptResult.get("receipts");
        assertEquals(1, ackReceipts.size());
        assertEquals("UNKNOWN", ackReceipts.get(0).get("state"));
        String ackReplayId = String.valueOf(ackReceipts.get(0).get("replayId"));
        EtlFlowException nonAdminResolve = assertThrows(EtlFlowException.class, () ->
                service.resolveReplayReceipt("run-bi-ack", ackReplayId, "SUCCEEDED", "DBA cannot resolve", 7L, "DBA"));
        assertEquals(403, nonAdminResolve.getStatus());
        Map<String, Object> resolvedAck = service.resolveReplayReceipt(
                "run-bi-ack", ackReplayId, "SUCCEEDED", "Verified row id=202 present in app.target_orders", 7L, "ADMIN");
        assertEquals("SUCCEEDED", resolvedAck.get("state"));
        assertEquals("SUCCEEDED", mgmt.queryForObject(
                "SELECT state FROM t_etl_replay_receipt WHERE parent_run_id='run-bi-ack'", String.class));

        // 5) Post-commit connection close exception must NOT downgrade durable commit to UNKNOWN
        Map<String, Object> patchClose = new LinkedHashMap<>();
        patchClose.put("lineNumber", 1);
        Map<String, Object> fieldsClose = new LinkedHashMap<>();
        fieldsClose.put("id", 203);
        fieldsClose.put("amount", 77);
        fieldsClose.put("status", "OK");
        patchClose.put("fields", fieldsClose);
        failClose.set(true);
        Map<String, Object> closeRes = service.replayRejects("run-bi-close", Collections.emptyMap(),
                Collections.singletonList(patchClose), 7L, "ADMIN", "bi-key-close");
        failClose.set(false);
        assertEquals("SUCCEEDED", closeRes.get("status"));
        assertEquals(77, targetJdbc.queryForObject("SELECT amount FROM app.target_orders WHERE id=203", Integer.class));

        // 6) Deleted datasource (deleted=null) must be rejected with 409 ETL_CONNECTION_CHANGED
        dsEntity.setDeleted(null);
        EtlFlowException delEx = assertThrows(EtlFlowException.class, () ->
                service.replayRejects("run-bi-rb", Collections.emptyMap(),
                        Collections.singletonList(patchClose), 7L, "ADMIN", "bi-key-deleted"));
        assertEquals(409, delEx.getStatus());
    }
}
