package com.sqlmanager.service.ecosystem;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.controller.EcosystemController;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementInstanceGuard;
import com.sqlmanager.config.ManagementLockSession;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import com.sqlmanager.service.etl.EtlJdbcCompiler;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlRejectArtifactAccessService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Statement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RejectReplaySafetyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "run-parent";
    private static final String ARTIFACT = "artifact-1";
    private static final String HASH = String.join("", Collections.nCopies(64, "a"));
    private final EtlFlowStore flows = mock(EtlFlowStore.class);
    private final EtlRejectArtifactAccessService access = mock(EtlRejectArtifactAccessService.class);
    private final JdbcDataSource ds = new JdbcDataSource();
    private final ObjectNode snapshot = JSON.createObjectNode();
    private final AtomicInteger writes = new AtomicInteger();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final Map<String, Object> parent = new LinkedHashMap<>();
    private final ObjectNode descriptor = JSON.createObjectNode().put("artifactId", ARTIFACT);
    private int pageBytes;
    private JdbcTemplate db;
    private EcosystemService service;
    private EtlFlowStore worker;
    private EtlAdmissionGuard admission;
    private Runnable beforeCommit = () -> { };
    private EtlReplayReceiptStore receipts;
    private EcosystemController controller;
    @TempDir Path directory;

    @BeforeEach void setup() {
        ds.setURL("jdbc:h2:mem:replay_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v13-h2.sql")).execute(ds);
        db = new JdbcTemplate(ds);
        worker = new EtlFlowStore(db, new DataSourceTransactionManager(ds), JSON);
        RuntimeExecutionGate ready = TestExecutionGate.ready();
        admission = new EtlAdmissionGuard(worker, db, ready, new ValidationRepairGuard(db, ready));
        db.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,"
                + "execution_generation,create_by,create_time,update_time) VALUES (?, 'flow', 'version', 1, 2, ?,"
                + "'SUCCEEDED', 2, 7, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", RUN, HASH);
        db.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(32), schema_version INT)");
        db.update("INSERT INTO t_management_schema_version VALUES ('management',13)");
        parent.put("id", RUN);
        parent.put("flowId", "flow");
        parent.put("versionId", "version");
        parent.put("status", "SUCCEEDED");
        parent.put("snapshotHash", HASH);
        when(flows.getRun(RUN)).thenReturn(parent);
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("snapshotHash", HASH);
        version.put("snapshot", snapshot);
        snapshot.put("capabilityVersion", "file-output-v9-quality-reject-v1");
        when(flows.getVersion("flow", "version")).thenReturn(version);
        ObjectNode obs = JSON.createObjectNode().put("status", "CONFIRMED");
        obs.set("artifact", descriptor);
        when(access.read(RUN, 7L, "ADMIN")).thenReturn(obs);
        artifact(10000);
        receipts = new EtlReplayReceiptStore(db, new DataSourceTransactionManager(ds), JSON);
        service = new EcosystemService(directory.toString());
        service.setEtlFlowStore(flows);
        service.setReplayReceiptStore(receipts);
        service.setAdmissionGuard(admission);
        service.setRejectArtifactAccessService(access);
        service.setPatchedReplayTargetWriter((runId, records) -> writes.addAndGet(records.size()));
        controller = new EcosystemController(service);
        request.setAttribute("userId", 7L);
        request.setAttribute("role", "ADMIN");
    }

    private void artifact(int count) {
        StringBuilder data = new StringBuilder();
        int[] offsets = new int[count + 1];
        for (int i = 1; i <= count; i++) {
            data.append("{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":1,\"record\":{\"id\":")
                    .append(i).append(",\"amount\":-1}}\n");
            offsets[i] = data.length(); // ASCII fixture; each character occupies one byte
        }
        byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
        descriptor.put("runId", RUN).put("snapshotHash", HASH).put("rowCount", count).put("sizeBytes", bytes.length)
                .put("sha256", com.sqlmanager.service.etl.EtlJdbcCompiler.hash(data.toString()));
        when(access.openPage(eq(RUN), eq(ARTIFACT), eq(7L), eq("ADMIN"), anyInt(), anyInt())).thenAnswer(inv -> {
            int first = Math.min(count, (Integer) inv.getArgument(4));
            int last = Math.min(count, first + (Integer) inv.getArgument(5));
            pageBytes = offsets[last] - offsets[first];
            return new EtlRejectArtifactAccessService.Download(descriptor, new ByteArrayInputStream(bytes, offsets[first], pageBytes));
        });
    }

    private static Map<String, Object> patch(int line, Object amount) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("lineNumber", line);
        patch.put("fields", Collections.singletonMap("amount", amount));
        return patch;
    }

    private Map<String, Object> replay(String key, int line, int amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("artifactId", ARTIFACT);
        body.put("patches", Collections.singletonList(patch(line, amount)));
        return controller.replayRejects(RUN, key, body, request).getData();
    }

    @Test void fileRejectIsReadableButCannotClaimOrWriteEvenWithInjectedWriter() throws Exception {
        Map<String,Object> page = service.listRejects(RUN, 1, 7L, "ADMIN");
        assertEquals(1, page.get("totalReturned"));
        assertEquals("ETL_REPLAY_UNSUPPORTED", assertThrows(EtlFlowException.class, () -> replay("file-key", 1, 10)).getCode());
        assertEquals(false, page.get("replaySupported"));
        assertEquals("ETL_REPLAY_UNSUPPORTED", page.get("replayUnavailableReason"));
        assertEquals(0, writes.get());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM t_etl_replay_receipt", Integer.class));
        try (java.util.stream.Stream<Path> files = Files.list(directory)) { assertEquals(0, files.count()); }
    }

    @Test void smallPageDoesNotMaterializeEntireVerifiedDownload() {
        Map<String,Object> first = service.listRejects(RUN, 1, 7L, "ADMIN");
        verify(access).openPage(RUN, ARTIFACT, 7L, "ADMIN", 0, 1);
        verify(access, never()).open(anyString(), anyString(), anyLong(), anyString());
        assertTrue(pageBytes > 0 && pageBytes < 128);
        assertEquals(1, first.get("nextAfterLine"));
        assertEquals(true, first.get("hasMore"));
        assertEquals(10000, first.get("total"));
        assertEquals(ARTIFACT, first.get("artifactId"));
    }

    @Test void cursorPinsArtifactAndUsesPhysicalLinesAcrossPageBoundaries() {
        for (int line : Arrays.asList(201, 2001, 10000)) {
            Map<String, Object> page = controller.listRejects(RUN, 1, line - 1, ARTIFACT, request).getData();
            assertEquals(1, page.get("totalReturned"));
            assertEquals(line, page.get("nextAfterLine"));
            assertEquals(line != 10000, page.get("hasMore"));
            assertEquals(line, JSON.valueToTree(page).at("/records/0/lineNumber").intValue());
            assertEquals(line, JSON.valueToTree(page).at("/records/0/payload/record/id").intValue());
            assertTrue(pageBytes > 0 && pageBytes < 128);
            verify(access).openPage(RUN, ARTIFACT, 7L, "ADMIN", line - 1, 1);
        }
        Map<String, Object> empty = controller.listRejects(RUN, 2000, 10000, ARTIFACT, request).getData();
        assertEquals(0, empty.get("totalReturned"));
        assertEquals(10000, empty.get("nextAfterLine"));
        assertEquals(false, empty.get("hasMore"));
        assertEquals(400, assertThrows(EtlFlowException.class,
                () -> controller.listRejects(RUN, 1, -1, ARTIFACT, request)).getStatus());
        assertEquals(409, assertThrows(EtlFlowException.class,
                () -> controller.listRejects(RUN, 1, 200, "other", request)).getStatus());
        verify(access, never()).open(anyString(), anyString(), anyLong(), anyString());
    }

    @Test void fileReceiptsRemainReadableButResolutionIsNotAWriteBackDoor() {
        String id = receipts.claim(7L, RUN, "old", HASH, "writer").replayId();
        receipts.finish(7L, RUN, "old", HASH, "writer", "UNKNOWN", null);
        assertEquals(1, service.listReplayReceipts(RUN, 7L, "ADMIN").get("total"));
        assertThrows(EtlFlowException.class, () -> service.resolveReplayReceipt(RUN, id, "SUCCEEDED", "operator", 7L, "ADMIN"));
        assertEquals("UNKNOWN", receipts.listReceipts(RUN).get(0).get("state"));
    }

    @Test void duplicateMustNotReclassifyAnActiveOwnerAsUnknown() {
        String id = receipts.claim(7L, RUN, "old", HASH, "writer").replayId();
        assertEquals(1, db.update("UPDATE t_etl_replay_receipt SET response_json=? WHERE replay_id=?",
                "{\"state\":\"UNKNOWN\"}", id));
        assertThrows(EtlFlowException.class, () -> receipts.claim(7L, RUN, "old", HASH, "other"));
        assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
        assertThrows(EtlFlowException.class, () -> receipts.resolveReceipt(RUN, id, "FAILED_KNOWN", "operator", 7L));
    }

    private enum Crash { NONE, AFTER_CLAIM, BEFORE_COMMIT, AFTER_COMMIT, LOST_ACK }
    private static final class SimulatedCrash extends Error { }
    private Crash crash = Crash.NONE;
    private String systemId = "0123456789";
    private final JdbcDataSource targetSource = new JdbcDataSource();
    private JdbcTemplate target;

    private boolean mysql;
    private String sqlMode = "STRICT_TRANS_TABLES";

    // H2 target transactions with synthetic product, server identity and MySQL session replies.
    private void jdbc() throws Exception { jdbc("target_rows", "amount", false); }

    private void jdbc(String table, String amount, boolean identity) throws Exception {
        targetSource.setURL("jdbc:h2:mem:target_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        target = new JdbcTemplate(targetSource);
        String namespace = "public";
        if (mysql) {
            try (Connection connection = targetSource.getConnection()) { namespace = connection.getCatalog(); }
            target.execute("CREATE SCHEMA " + namespace);
        }
        String auto = mysql ? "GENERATED BY DEFAULT AS IDENTITY " : "GENERATED ALWAYS AS IDENTITY ";
        target.execute("CREATE TABLE " + namespace + "." + EtlJdbcCompiler.quoted("POSTGRESQL", table) + "(id BIGINT "
                + (identity ? auto : "") + "PRIMARY KEY, "
                + EtlJdbcCompiler.quoted("POSTGRESQL", amount) + " BIGINT NOT NULL)");
        DataSource source = new DataSource();
        source.setId(55L);
        source.setDeleted(0);
        source.setDbType(mysql ? "MYSQL" : "POSTGRESQL");
        source.setPort(5432);
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectById(55L)).thenReturn(source);
        service.setDataSourceMapper(mapper);
        JdbcConnectionFactory factory = mock(JdbcConnectionFactory.class);
        when(factory.getConnection(source)).thenAnswer(invocation -> {
            if (crash == Crash.AFTER_CLAIM) throw new SimulatedCrash();
            return targetConnection();
        });
        service.setJdbcConnectionFactory(factory);
        snapshot.put("capabilityVersion", "file-jdbc-quality-reject-v1").put("protocolVersion", 2);
        snapshot.putObject("definition").putArray("nodes").addObject().put("id", "sink").put("kind", "JDBC_SINK");
        String configHash = EtlJdbcCompiler.configurationHash(source);
        snapshot.putArray("connections").addObject().put("id", 55).put("credentialRef", "datasource:55").put("configurationHash", configHash);
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode config = plan.putArray("steps").addObject().put("kind", "ASSERT").putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", amount).put("value", 1);
        config.putObject("quality").put("action", "REJECT");
        plan.putObject("budgets").put("writeMode", "INSERT").put("maxValueBytes", 4096);
        ObjectNode reject = plan.putObject("reject");
        reject.putObject("budget").put("maxFieldBytes", 65536);
        ArrayNode fields = plan.putObject("source").putArray("fields"), mappings = plan.putArray("mappings");
        for (String name : Arrays.asList("id", amount)) {
            fields.addObject().put("name", name).put("type", "INT64").put("nullable", false);
            mappings.addObject().put("source", name).put("target", name);
        }
        reject.set("recordFields", fields.deepCopy());
        try (Connection c = targetSource.getConnection()) {
            String catalog = c.getCatalog();
            DatabaseMetaData meta = c.getMetaData();
            String serverId = EtlJdbcCompiler.hash(source.getDbType() + "\u0000" + systemId);
            String tableId = EtlJdbcCompiler.hash("jdbc-target-v1\u0000" + serverId + "\u0000" + catalog
                    + (mysql ? "" : "\u0000public") + "\u0000" + table);
            snapshot.putArray("targetKeys").add(tableId).add(HASH);
            ObjectNode sink = plan.putObject("sink").put("nodeId", "sink").put("connectionId", 55)
                    .put("dialect", source.getDbType()).put("configurationHash", configHash).put("serverIdentity", serverId)
                    .put("tableIdentity", tableId).put("catalog", catalog).put("schema", mysql ? "" : "public").put("table", table)
                    .put("serverMajorVersion", mysql ? 8 : 16).put("driverName", meta.getDriverName()).put("driverVersion", meta.getDriverVersion());
            sink.putArray("primaryKeys").add("id");
            ArrayNode columns = sink.putArray("columns");
            try (ResultSet r = meta.getColumns(catalog, namespace, table, "%")) {
                while (r.next()) columns.addObject().put("name", r.getString("COLUMN_NAME"))
                        .put("sqlType", r.getInt("DATA_TYPE")).put("typeName", r.getString("TYPE_NAME"))
                        .put("precision", r.getInt("COLUMN_SIZE")).put("scale", r.getInt("DECIMAL_DIGITS"))
                        .put("nullable", false).put("generated", false).put("autoIncrement", "YES".equals(r.getString("IS_AUTOINCREMENT")))
                        .put("defaultPresent", r.getString("COLUMN_DEF") != null);
            }
            assertEquals(2, columns.size());
        }
    }

    private Connection targetConnection() throws Exception {
        Connection real = targetSource.getConnection();
        Connection conn = mock(Connection.class, org.mockito.AdditionalAnswers.delegatesTo(real));
        DatabaseMetaData meta = mock(DatabaseMetaData.class, org.mockito.AdditionalAnswers.delegatesTo(real.getMetaData()));
        doReturn(mysql ? 8 : 16).when(meta).getDatabaseMajorVersion();
        doReturn(mysql ? "MySQL" : "PostgreSQL").when(meta).getDatabaseProductName();
        if (mysql) {
            doAnswer(invocation -> {
                PreparedStatement engine = mock(PreparedStatement.class);
                ResultSet result = mock(ResultSet.class);
                when(result.next()).thenReturn(true, false);
                when(result.getString(1)).thenReturn("InnoDB");
                when(engine.executeQuery()).thenReturn(result);
                return engine;
            }).when(conn).prepareStatement("SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME=?");
        }
        doReturn(meta).when(conn).getMetaData();
        doAnswer(inv -> {
            Statement statement = mock(Statement.class, org.mockito.AdditionalAnswers.delegatesTo(real.createStatement()));
            ResultSet identity = mock(ResultSet.class);
            when(identity.next()).thenReturn(true, false);
            when(identity.getString(1)).thenReturn(systemId);
            if (mysql) {
                doReturn(false).when(statement).execute("SET SESSION time_zone = '+00:00'");
                when(identity.getString(3)).thenReturn(sqlMode);
                doReturn(identity).when(statement).executeQuery("SELECT @@server_uuid, @@lower_case_table_names, @@SESSION.sql_mode");
                ResultSet mode = mock(ResultSet.class);
                when(mode.next()).thenReturn(true, false);
                when(mode.getString(1)).thenReturn(sqlMode);
                doReturn(mode).when(statement).executeQuery("SELECT @@session.sql_mode");
            } else doReturn(identity).when(statement).executeQuery("SELECT system_identifier::text FROM pg_control_system()");
            return statement;
        }).when(conn).createStatement();
        doAnswer(inv -> {
            beforeCommit.run();
            if (crash == Crash.BEFORE_COMMIT) throw new SimulatedCrash();
            real.commit();
            if (crash == Crash.AFTER_COMMIT) throw new SimulatedCrash();
            if (crash == Crash.LOST_ACK) throw new java.sql.SQLException("acknowledgement lost");
            return null;
        }).when(conn).commit();
        return conn;
    }

    private int rows() { return target.queryForObject("SELECT COUNT(*) FROM public.target_rows", Integer.class); }

    private void noPatchedData() throws Exception {
        try (java.util.stream.Stream<Path> files = Files.list(directory)) { assertEquals(0, files.count()); }
        for (String json : db.queryForList("SELECT response_json FROM t_etl_replay_receipt", String.class)) {
            assertFalse(json.contains("samplePatched"));
            assertFalse(json.contains("patchedArtifactPath"));
            assertFalse(json.contains("amount"));
        }
    }

    @Test void jdbcWritesOnlySelectedPhysicalRowsAndRejectsCrossKeyOverlap() throws Exception {
        jdbc();
        Map<String,Object> page = controller.listRejects(RUN, 1, 2000, ARTIFACT, request).getData();
        assertEquals(true, page.get("replaySupported"));
        assertNull(page.get("replayUnavailableReason"));
        assertEquals("amount", JSON.valueToTree(page).at("/replayFields/1/name").textValue());
        assertEquals(400, assertThrows(EtlFlowException.class, () -> replay("outside", 10001, 10)).getStatus());
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        Map<String,Object> ok = replay("one", 2001, 7);
        assertEquals("SUCCEEDED", ok.get("status"));
        assertEquals(9999, ok.get("skippedUnmodified"));
        assertEquals(Collections.singletonList(2001), ok.get("selectedLines"));
        assertEquals(ARTIFACT, ok.get("artifactId"));
        assertEquals(1, ok.get("writtenToTarget"));
        assertEquals(7, target.queryForObject("SELECT amount FROM public.target_rows WHERE id=2001", Integer.class));
        assertEquals(true, replay("one", 2001, 7).get("idempotentReplay"));
        assertEquals(true, replay("two", 2001, 7).get("idempotentReplay"));
        assertEquals(409, assertThrows(EtlFlowException.class, () -> replay("one", 201, 9)).getStatus());
        assertEquals(409, assertThrows(EtlFlowException.class, () -> replay("other", 2001, 8)).getStatus());
        assertEquals(409, assertThrows(EtlFlowException.class, () -> receipts.claim(8L, RUN, "other-user", HASH,
                "token", ARTIFACT, Arrays.asList(201, 2001))).getStatus());
        Map<String,Object> requestBody = new LinkedHashMap<>();
        requestBody.put("artifactId", ARTIFACT);
        requestBody.put("patches", Arrays.asList(patch(10000, 11), patch(201, "22"), patch(202, 9)));
        Map<String,Object> multiple = controller.replayRejects(RUN, "many", requestBody, request).getData();
        assertEquals(Arrays.asList(201, 202, 10000), multiple.get("selectedLines"));
        verify(access).openPage(RUN, ARTIFACT, 7L, "ADMIN", 200, 2);
        assertEquals(Arrays.asList(22, 9, 7, 11), target.queryForList("SELECT amount FROM public.target_rows ORDER BY id", Integer.class));
        assertEquals(2, receipts.listReceipts(RUN).size());
        assertEquals(0, writes.get()); // Cannot override snapshot writer via legacy hook.
        noPatchedData();
    }

    @Test void reopenedReceiptListReportsTheDurablePostResultAndPreservesZero() throws Exception {
        jdbc();
        MockMvc postApi = MockMvcBuilders.standaloneSetup(controller).build();
        postApi.perform(post("/ecosystem/runs/{id}/rejects/replay", RUN)
                        .requestAttr("userId", 7L).requestAttr("role", "ADMIN").header("Idempotency-Key", "reopen")
                        .contentType("application/json").content(replayBody("1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.selectedLines[0]").value(1))
                .andExpect(jsonPath("$.data.writtenToTarget").value(1)).andExpect(jsonPath("$.data.failed").value(0));
        String saved = db.queryForObject("SELECT response_json FROM t_etl_replay_receipt WHERE parent_run_id=?", String.class, RUN);
        String replayId = JSON.readTree(saved).path("replayId").textValue();
        assertEquals(1, JSON.readTree(saved).at("/receipt/writtenToTarget").intValue());
        assertTrue(JSON.readTree(saved).at("/receipt/failed").isIntegralNumber());
        EcosystemService reopened = new EcosystemService(directory.toString());
        reopened.setEtlFlowStore(flows);
        reopened.setReplayReceiptStore(new EtlReplayReceiptStore(db, new DataSourceTransactionManager(ds), JSON));
        MockMvc readApi = MockMvcBuilders.standaloneSetup(new EcosystemController(reopened)).build();
        readApi.perform(get("/ecosystem/runs/{id}/rejects/receipts", RUN).requestAttr("userId", 7L).requestAttr("role", "ADMIN"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.receipts[0].replayId").value(replayId))
                .andExpect(jsonPath("$.data.receipts[0].selectedLines[0]").value(1))
                .andExpect(jsonPath("$.data.receipts[0].writtenToTarget").value(1))
                .andExpect(jsonPath("$.data.receipts[0].failed").value(0))
                .andExpect(jsonPath("$.data.receipts[0].receipt").doesNotExist())
                .andExpect(jsonPath("$.data.receipts[0].ownerToken").doesNotExist());
        readApi.perform(get("/ecosystem/runs/{id}/rejects/receipts", RUN).requestAttr("userId", 7L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        assertEquals(saved, db.queryForObject("SELECT response_json FROM t_etl_replay_receipt WHERE parent_run_id=?", String.class, RUN));
        assertEquals(true, replay("reopen", 1, 7).get("idempotentReplay"));
        assertEquals(1, rows());
        assertFalse(worker.hasTargetLocks());
    }

    private Map<String, Object> storedSummary(String id, String saved) {
        assertEquals(1, db.update("UPDATE t_etl_replay_receipt SET response_json=? WHERE replay_id=?", saved, id));
        Map<String, Object> item = receipts.listReceipts(RUN).get(0);
        assertEquals(id, item.get("replayId"));
        assertEquals(saved, db.queryForObject("SELECT response_json FROM t_etl_replay_receipt WHERE replay_id=?", String.class, id));
        return item;
    }

    private static void assertNoCounts(Map<String, Object> item) {
        assertFalse(item.containsKey("writtenToTarget"));
        assertFalse(item.containsKey("failed"));
    }

    @Test void receiptCountsAreIndependentAndOnlyExactBoundedNumbersAreReturned() throws Exception {
        String id = receipts.claim(7L, RUN, "legacy", HASH, "token").replayId();
        receipts.finish(7L, RUN, "legacy", HASH, "token", "SUCCEEDED", Collections.singletonMap("writtenToTarget", 1));
        Map<String,Object> legacy = receipts.listReceipts(RUN).get(0);
        assertEquals(1, legacy.get("writtenToTarget"));
        assertFalse(legacy.containsKey("failed"));
        ObjectNode envelope = JSON.createObjectNode().put("state", "SUCCEEDED").put("replayId", id);
        ObjectNode counts = envelope.putObject("receipt");
        counts.put("failed", 0).put("samplePatched", "private-value").put("patchedArtifactPath", "private-path")
                .put("ownerToken", "private-token").put("idempotencyKey", "private-key").put("fields", "private-fields");
        for (String raw : Arrays.asList("-1", "1.0", "1.2", "1e0", "100001", "4294967297", "18446744073709551617",
                "null", "true", "\"1\"", "[1]", "{\"fields\":\"private-record\"}")) {
            counts.set("writtenToTarget", JSON.readTree(raw));
            Map<String, Object> listed = storedSummary(id, envelope.toString());
            assertFalse(listed.containsKey("writtenToTarget"), raw);
            assertEquals(0, listed.get("failed"), raw);
            assertFalse(JSON.writeValueAsString(listed).contains("private-"));
        }
        counts.put("writtenToTarget", 1).put("failed", -1);
        Map<String, Object> listed = storedSummary(id, envelope.toString());
        assertFalse(listed.containsKey("failed"));
        assertEquals(1, listed.get("writtenToTarget"));
        counts.removeAll();
        envelope.put("writtenToTarget", 9).put("failed", 0); // never trust counters outside receipt
        assertNoCounts(storedSummary(id, envelope.toString()));
    }

    @Test void receiptCountsRejectContradictoryDamagedAndMismatchedEvidence() throws Exception {
        jdbc();
        String id = (String) replay("real", 1, 7).get("replayReceiptId");
        String saved = db.queryForObject("SELECT response_json FROM t_etl_replay_receipt WHERE replay_id=?", String.class, id);
        ObjectNode original = (ObjectNode) JSON.readTree(saved);
        for (String key : Arrays.asList("replayReceiptId", "replayRunId", "actorId", "parentRunId", "status")) {
            ObjectNode altered = original.deepCopy();
            ((ObjectNode) altered.get("receipt")).put(key, "other");
            assertNoCounts(storedSummary(id, altered.toString()));
        }
        assertNoCounts(storedSummary(id, original.deepCopy().put("replayId", "other").toString()));
        assertNoCounts(storedSummary(id, original.deepCopy().put("state", "UNKNOWN").toString()));
        assertNoCounts(storedSummary(id, original.deepCopy().put("corruptedEnvelope", true).toString()));
        ObjectNode alteredResult = original.deepCopy();
        ((ObjectNode) alteredResult.path("receipt")).put("replayed", 2);
        assertNoCounts(storedSummary(id, alteredResult.toString()));
        ObjectNode invalidAudit = original.deepCopy();
        invalidAudit.putObject("manualResolution").put("ownerToken", "private-token").putObject("reason").put("fields", "private-patch");
        invalidAudit.putObject("interruption").put("record", "private-row");
        Map<String, Object> audit = storedSummary(id, invalidAudit.toString());
        assertNoCounts(audit);
        assertFalse(JSON.writeValueAsString(audit).contains("private-"));
        ObjectNode wrongSize = original.deepCopy();
        ((ObjectNode) wrongSize.get("receipt")).put("writtenToTarget", 2).put("failed", 3);
        assertNoCounts(storedSummary(id, wrongSize.toString()));
        ObjectNode malformedLines = original.deepCopy();
        malformedLines.putArray("selectedLines").add(1).addObject().put("patches", "private-record");
        Map<String, Object> invalid = storedSummary(id, malformedLines.toString());
        assertNoCounts(invalid);
        assertFalse(JSON.writeValueAsString(invalid).contains("private-record"));
        for (String damaged : Arrays.asList("{", saved + "{}", saved.replace("\"failed\":0", "\"failed\":7,\"failed\":0"))) {
            Map<String, Object> listed = storedSummary(id, damaged);
            assertNoCounts(listed);
            assertEquals(true, listed.get("corruptedEnvelope"));
        }
        assertEquals(1, rows());
        assertFalse(worker.hasTargetLocks());
    }

    @Test void receiptCountsDoNotGuessFromSelectionsUnknownOrOperatorResolutions() throws Exception {
        String id = receipts.claim(7L, RUN, "investigate", HASH, "token", ARTIFACT, Collections.singletonList(1)).replayId();
        assertNoCounts(receipts.listReceipts(RUN).get(0));
        Map<String,Object> stale = new LinkedHashMap<>();
        stale.put("writtenToTarget", 1);
        stale.put("failed", 0);
        receipts.finish(7L, RUN, "investigate", HASH, "token", "UNKNOWN", stale);
        assertNoCounts(receipts.listReceipts(RUN).get(0));
        receipts.resolveReceipt(RUN, id, "SUCCEEDED", "externally reviewed", 7L);
        Map<String, Object> review = receipts.listReceipts(RUN).get(0);
        assertTrue(review.containsKey("manualResolution"));
        assertEquals(Collections.singletonList(1), review.get("selectedLines"));
        assertNoCounts(review);
    }

    @Test void receiptCountsPreserveExplicitZeroWritesAndFailuresWithoutGuessingMissingFields() {
        receipts.claim(7L, RUN, "known", HASH, "token");
        Map<String,Object> counts = new LinkedHashMap<>();
        counts.put("writtenToTarget", 0);
        counts.put("failed", 1);
        receipts.finish(7L, RUN, "known", HASH, "token", "FAILED_KNOWN", counts);
        Map<String, Object> known = receipts.listReceipts(RUN).get(0);
        assertEquals(0, known.get("writtenToTarget"));
        assertEquals(1, known.get("failed"));
        receipts.claim(7L, RUN, "old", HASH, "token");
        receipts.finish(7L, RUN, "old", HASH, "token", "PATCHED_ONLY", null);
        assertNoCounts(receipts.listReceipts(RUN).stream().filter(row -> "PATCHED_ONLY".equals(row.get("state"))).findFirst().get());
        receipts.claim(7L, RUN, "patch", EtlJdbcCompiler.hash("patch"), "token");
        receipts.finish(7L, RUN, "patch", EtlJdbcCompiler.hash("patch"), "token", "PATCHED_ONLY",
                Collections.singletonMap("writtenToTarget", 0));
        assertEquals(1, receipts.listReceipts(RUN).stream().filter(row -> "PATCHED_ONLY".equals(row.get("state"))
                && Integer.valueOf(0).equals(row.get("writtenToTarget")) && !row.containsKey("failed")).count());
    }

    @Test void postgresAlwaysIdentityKeepsTheRequestedId() throws Exception {
        jdbc("target_rows", "amount", true);
        assertTrue(snapshot.at("/plan/sink/columns/0/autoIncrement").asBoolean());
        assertEquals("SUCCEEDED", replay("identity", 201, 7).get("status"));
        assertEquals(201, target.queryForObject("SELECT id FROM public.target_rows", Integer.class));
    }

    @Test void mysqlAutoIncrementRequiresExactZeroModeOnTheWritingSession() throws Exception {
        mysql = true;
        jdbc("target_rows", "amount", true);
        String table = snapshot.at("/plan/sink/catalog").textValue() + ".target_rows";
        assertTrue(snapshot.at("/plan/sink/columns/0/autoIncrement").asBoolean());
        for (String mode : Arrays.asList("STRICT_TRANS_TABLES", "STRICT_ALL_TABLES,NO_AUTO_VALUE_ON_ZERO_suffix")) {
            sqlMode = mode;
            EtlFlowException failure = assertThrows(EtlFlowException.class, () -> replay("mode" + mode.length(), 201, 7));
            assertEquals("ETL_CONNECTION_CHANGED", failure.getCode());
            assertEquals(409, failure.getStatus());
            assertEquals(0, target.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        assertEquals(2, receipts.listReceipts(RUN).stream().filter(r -> "FAILED_KNOWN".equals(r.get("state"))).count());
        sqlMode = "STRICT_ALL_TABLES,NO_AUTO_VALUE_ON_ZERO";
        Map<String,Object> zero = new LinkedHashMap<>();
        zero.put("id", 0); zero.put("amount", 7);
        Map<String,Object> patch = patch(201, 7);
        patch.put("fields", zero);
        assertEquals("SUCCEEDED", service.replayRejects(RUN, null, Collections.singletonList(patch),
                7L, "ADMIN", "mysql-zero", ARTIFACT).get("status"));
        assertEquals(0, target.queryForObject("SELECT id FROM " + table, Integer.class));
    }

    @Test void mysqlOrdinaryColumnsDoNotNeedAutoIncrementMode() throws Exception {
        mysql = true;
        jdbc();
        assertEquals("SUCCEEDED", replay("regular", 201, 7).get("status"));
        String table = snapshot.at("/plan/sink/catalog").textValue() + ".target_rows";
        assertEquals(201, target.queryForObject("SELECT id FROM " + table, Integer.class));
    }

    @Test void frozenQuotedTableAndUnicodeColumnRequireExactPhysicalMatch() throws Exception {
        String name = "\u6807\u8bb0";
        jdbc("order-items", name, false);
        Map<String,Object> correction = patchNamed(201, name);
        assertEquals("SUCCEEDED", service.replayRejects(RUN, null, Collections.singletonList(correction),
                7L, "ADMIN", "unicode", ARTIFACT).get("status"));
        String table = "public.\"order-items\"";
        assertEquals(7, target.queryForObject("SELECT \"" + name + "\" FROM " + table + " WHERE id=201", Integer.class));
        target.execute("ALTER TABLE " + table + " RENAME COLUMN \"" + name + "\" TO different");
        assertEquals("ETL_CONNECTION_CHANGED", assertThrows(EtlFlowException.class,
                () -> service.replayRejects(RUN, null, Collections.singletonList(patchNamed(202, name)),
                        7L, "ADMIN", "unicode-drift", ARTIFACT)).getCode());
        assertEquals(1, target.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
    }

    private Map<String,Object> patchNamed(int line, String name) {
        String row = "{\"record\":{\"id\":" + line + ",\"" + name + "\":-1}}\n";
        when(access.openPage(RUN, ARTIFACT, 7L, "ADMIN", line - 1, 1)).thenAnswer(invocation ->
                new EtlRejectArtifactAccessService.Download(descriptor, new ByteArrayInputStream(row.getBytes(StandardCharsets.UTF_8))));
        Map<String,Object> correction = patch(line, 7);
        correction.put("fields", Collections.singletonMap(name, 7));
        return correction;
    }

    @Test void blockedByAnotherClaimIsDifferentFromTheCallersOwnUnknownOrApplying() throws Exception {
        jdbc();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        crash = Crash.AFTER_CLAIM;
        assertThrows(SimulatedCrash.class, () -> replay("b", 201, 7));
        crash = Crash.NONE;
        apiError(mvc, "b", 7, 409, "ETL_REPLAY_IN_PROGRESS", false);
        apiError(mvc, "a", 8, 409, "ETL_REPLAY_IN_PROGRESS", true);
        assertEquals(1, receipts.listReceipts(RUN).size());
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard owner = guard(gate)) {
            new ReplayStartupRecovery(gate, receipts, service).recover();
            apiError(mvc, "b", 7, 503, "ETL_REPLAY_OUTCOME_UNKNOWN", false);
            apiError(mvc, "b", 8, 409, "ETL_IDEMPOTENCY_CONFLICT", false);
            apiError(mvc, "a", 8, 503, "ETL_REPLAY_OUTCOME_UNKNOWN", true);
            assertEquals(1, receipts.listReceipts(RUN).size());
            assertEquals("UNKNOWN", receipts.listReceipts(RUN).get(0).get("state"));
            assertEquals(0, rows());
        }
    }

    private String replayBody(String lineToken) {
        // Deliberately do not round-trip the token through a JS/Java floating-point number.
        return "{\"artifactId\":\"" + ARTIFACT + "\",\"patches\":[{\"lineNumber\":" + lineToken + ",\"fields\":{\"amount\":7}}]}";
    }

    @Test void replayRequiresAnIntegerJsonTokenBeforeClaimEvenWhenJacksonRoundedIt() throws Exception {
        jdbc();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String rounded = "1.00000000000000001";
        Object number = ((Map<?, ?>) ((List<?>) JSON.readValue(replayBody(rounded), Map.class).get("patches")).get(0)).get("lineNumber");
        assertEquals(Double.valueOf(1.0), number); // The untyped @RequestBody Map has already rounded it.
        for (String token : Arrays.asList(rounded, "1.0", "1e0", "10E-1", "1.5", "1e309", "0", "-1", "2147483648",
                "4294967297", "18446744073709551617", "\"1\"", "true", "null")) {
            mvc.perform(post("/ecosystem/runs/{id}/rejects/replay", RUN)
                            .requestAttr("userId", 7L).requestAttr("role", "ADMIN").header("Idempotency-Key", "first-line")
                            .contentType("application/json").content(replayBody(token)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_INVALID_ARGUMENT"));
            assertTrue(receipts.listReceipts(RUN).isEmpty(), token);
            assertFalse(worker.hasTargetLocks(), token);
            assertEquals(0, rows(), token);
        }
        verify(access, never()).openPage(anyString(), anyString(), anyLong(), anyString(), anyInt(), anyInt());
        for (boolean duplicate : new boolean[]{false, true}) {
            mvc.perform(post("/ecosystem/runs/{id}/rejects/replay", RUN)
                            .requestAttr("userId", 7L).requestAttr("role", "ADMIN").header("Idempotency-Key", "first-line")
                            .contentType("application/json").content(replayBody("1")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.selectedLines[0]").value(1))
                    .andExpect(jsonPath("$.data.idempotentReplay").value(duplicate));
        }
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
        assertEquals(7, target.queryForObject("SELECT amount FROM public.target_rows WHERE id=1", Integer.class));
        assertFalse(worker.hasTargetLocks());
    }

    @Test void integerJsonMapperModesShareTheSameReplayIdentityAndDecimalModeCannotClaim() throws Exception {
        jdbc();
        ObjectMapper decimalMapper = JSON.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        for (String token : Arrays.asList("1e0", "1.0", "1.00000000000000001")) {
            Map<String, Object> body = decimalMapper.readValue(replayBody(token), Map.class);
            assertEquals(400, assertThrows(EtlFlowException.class,
                    () -> controller.replayRejects(RUN, "integer-modes", body, request)).getStatus());
        }
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        assertFalse(worker.hasTargetLocks());
        assertEquals(0, rows());
        for (ObjectMapper mapper : Arrays.asList(JSON, JSON.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS),
                JSON.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS))) {
            Map<String, Object> body = mapper.readValue(replayBody("1"), Map.class);
            assertEquals(mapper != JSON, controller.replayRejects(RUN, "integer-modes", body, request).getData().get("idempotentReplay"));
        }
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
        assertFalse(worker.hasTargetLocks());
    }

    @Test void firstLostAckDoesNotExposeNeverClaimed() throws Exception {
        jdbc();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        crash = Crash.LOST_ACK;
        apiError(mvc, "lost", 7, 503, "ETL_REPLAY_OUTCOME_UNKNOWN", false);
        assertEquals(1, rows());
        apiError(mvc, "other", 8, 503, "ETL_REPLAY_OUTCOME_UNKNOWN", true);
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
    }

    private void apiError(MockMvc mvc, String key, int amount, int status, String code, boolean blocked) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("artifactId", ARTIFACT);
        body.put("patches", Collections.singletonList(patch(201, amount)));
        mvc.perform(post("/ecosystem/runs/{id}/rejects/replay", RUN)
                .requestAttr("userId", 7L).requestAttr("role", "ADMIN").header("Idempotency-Key", key)
                .contentType("application/json").content(JSON.writeValueAsBytes(body)))
                .andExpect(status().is(status)).andExpect(jsonPath("$.code").value(status))
                .andExpect(jsonPath("$.messageKey").value("etl.error." + code))
                .andExpect(blocked ? jsonPath("$.data.replayClaimed").value(false) : jsonPath("$.data.replayClaimed").doesNotExist());
    }

    @Test void onceOnlyDoesNotDependOnTheObjectMapperIntegerClass() throws Exception {
        jdbc();
        assertEquals("SUCCEEDED", replay("first", 201, 7).get("status"));
        for (com.fasterxml.jackson.databind.DeserializationFeature feature : Arrays.asList(
                com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS,
                com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)) {
            EtlReplayReceiptStore restart = new EtlReplayReceiptStore(db, new DataSourceTransactionManager(ds),
                    JSON.copy().enable(feature));
            assertEquals(409, assertThrows(EtlFlowException.class, () -> restart.claim(8L, RUN, "second", HASH,
                    "token", ARTIFACT, Arrays.asList(201, 202))).getStatus());
        }
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
    }

    @Test void incompleteSuccessfulEvidenceDoesNotAllowWritingAgain() throws Exception {
        jdbc();
        String id = (String) replay("first", 201, 7).get("replayReceiptId");
        String saved = db.queryForObject("SELECT response_json FROM t_etl_replay_receipt WHERE replay_id=?", String.class, id);
        ObjectNode corrupted = (ObjectNode) JSON.readTree(saved);
        corrupted.putArray("selectedLines");
        assertEquals(1, db.update("UPDATE t_etl_replay_receipt SET response_json=? WHERE replay_id=?", corrupted.toString(), id));
        assertEquals(409, assertThrows(EtlFlowException.class, () -> receipts.claim(8L, RUN, "second", HASH,
                "token", ARTIFACT, Arrays.asList(201, 202))).getStatus());
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
    }

    @Test void invalidCorrectionsOrPhysicalTargetDriftNeverWrite() throws Exception {
        jdbc();
        assertThrows(EtlFlowException.class, () -> replay("predicate", 201, -3));
        assertEquals("FAILED_KNOWN", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(422, assertThrows(EtlFlowException.class, () -> replay("predicate", 201, -3)).getStatus());
        systemId = "another_server";
        assertEquals("ETL_CONNECTION_CHANGED", assertThrows(EtlFlowException.class, () -> replay("server", 201, 9)).getCode());
        systemId = "0123456789";
        target.execute("ALTER TABLE public.target_rows ADD COLUMN extra BIGINT");
        assertEquals("ETL_CONNECTION_CHANGED", assertThrows(EtlFlowException.class, () -> replay("columns", 201, 9)).getCode());
        assertEquals(0, rows());
        assertEquals(3, receipts.listReceipts(RUN).size());
        noPatchedData();
    }

    private ManagementInstanceGuard guard(RuntimeExecutionGate gate) throws Exception {
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("fixture", "recover interrupted receipts", "isolated H2 test");
        }
        ManagementInstanceGuard guard = new ManagementInstanceGuard(gate, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000), 1000);
        guard.start();
        gate.complete(RuntimeExecutionGate.Stage.SQL_INITIALIZED);
        gate.complete(RuntimeExecutionGate.Stage.SCHEMA_VALIDATED);
        return guard;
    }

    @Test void crashAfterClaim() throws Exception { interrupted(Crash.AFTER_CLAIM, 0); }
    @Test void crashBeforeCommit() throws Exception { interrupted(Crash.BEFORE_COMMIT, 0); }
    @Test void crashAfterCommitBeforeReceipt() throws Exception { interrupted(Crash.AFTER_COMMIT, 1); }

    private void interrupted(Crash at, int committedRows) throws Exception {
        jdbc();
        crash = at;
        assertThrows(SimulatedCrash.class, () -> replay("crash", 201, 10));
        crash = Crash.NONE;
        assertEquals(committedRows, rows());
        Map<String,Object> original = receipts.listReceipts(RUN).get(0);
        String id = (String) original.get("replayId");
        assertEquals("APPLYING", original.get("state"));
        assertTrue(worker.isTargetLocked(tableKey()));
        assertEquals(409, assertThrows(EtlFlowException.class, () -> replay("different", 201, 10)).getStatus());
        assertThrows(IllegalStateException.class,
                () -> new ReplayStartupRecovery(new RuntimeExecutionGate(60000), receipts, service).recover());
        assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard owner = guard(gate)) {
            ReplayStartupRecovery recovery = new ReplayStartupRecovery(gate, receipts, service);
            recovery.recover();
            Map<String,Object> recovered = receipts.listReceipts(RUN).get(0);
            assertEquals("UNKNOWN", recovered.get("state"));
            assertTrue(worker.isTargetLocked(tableKey()));
            assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class, () -> startWorker(tableKey())).getCode());
            assertEquals(id, recovered.get("replayId"));
            assertEquals(Collections.singletonList(201), recovered.get("selectedLines"));
            assertEquals("EXCLUSIVE_STARTUP_RECOVERY", JSON.valueToTree(recovered).at("/interruption/reason").asText());
            assertEquals(503, assertThrows(EtlFlowException.class, () -> replay("crash", 201, 10)).getStatus());
            assertEquals(503, assertThrows(EtlFlowException.class, () -> replay("other", 2001, 10)).getStatus());
            assertEquals(committedRows, rows());
            assertEquals(403, assertThrows(EtlFlowException.class,
                    () -> service.resolveReplayReceipt(RUN, id, "SUCCEEDED", "checked", 7L, "DBA")).getStatus());
            String state = committedRows == 1 ? "SUCCEEDED" : "FAILED_KNOWN";
            assertTrue(worker.isTargetLocked(tableKey()));
            service.resolveReplayReceipt(RUN, id, state, "verified externally", 7L, "ADMIN");
            assertFalse(worker.hasTargetLocks());
            assertTrue(receipts.listReceipts(RUN).get(0).containsKey("manualResolution"));
            if (committedRows == 1) {
                assertEquals(true, replay("crash", 201, 10).get("idempotentReplay"));
                assertEquals(409, assertThrows(EtlFlowException.class, () -> replay("alter", 201, 11)).getStatus());
            } else {
                assertEquals(422, assertThrows(EtlFlowException.class, () -> replay("crash", 201, 10)).getStatus());
                assertEquals(false, replay("explicit-retry", 201, 10).get("idempotentReplay"));
            }
            assertEquals(1, rows());
            receipts.claim(8L, RUN, "active", HASH, "token");
            recovery.recover(); // Event replay in this JVM must not recover a new writer.
            assertEquals("APPLYING", receipts.listReceipts(RUN).stream().filter(r -> r.get("actorId").equals(8L))
                    .findFirst().get().get("state"));
        }
        noPatchedData();
    }

    private String tableKey() { return snapshot.at("/plan/sink/tableIdentity").textValue(); }

    // Exercise the real run admission and worker reservation INSERT, not just a lock-table query.
    private String startWorker(String key) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        for (String kind : Arrays.asList("JDBC_SOURCE", "MAP", "JDBC_SINK")) {
            nodes.addObject().put("id", "node" + nodes.size()).put("kind", kind).putObject("config");
        }
        graph.putArray("edges");
        String flow = (String) worker.create(7L, java.util.UUID.randomUUID().toString(), "Worker", "", graph).get("id");
        String version = (String) worker.publish(7L, flow, 1L, "publish", definition -> {
            ObjectNode plan = JSON.createObjectNode().put("protocolVersion", 1);
            plan.set("definition", definition);
            plan.putArray("connections");
            plan.putArray("targetKeys").add(key);
            return plan;
        }).get("id");
        return (String) admission.admitRun(() -> worker.createRun(7L, flow, version, "start", admission::checkNewRun)).get("id");
    }

    private void cancelWorker(String id) {
        worker.transitionRun(id, 1L, "QUEUED", "CANCEL_REQUESTED", EtlFlowStore.OutcomeEvidence.NONE);
        worker.transitionRun(id, 1L, "CANCEL_REQUESTED", "CANCELLED", EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED);
    }

    @Test void workerAndLegacyLeasesFenceNewClaimsButNotCommittedReceipts() throws Exception {
        jdbc();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String id = startWorker(tableKey());
        assertTrue(worker.isTargetLocked(tableKey()));
        apiError(mvc, "retry", 8, 409, "ETL_TARGET_BUSY", true);
        assertEquals(0, rows());
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        assertEquals(id, db.queryForObject("SELECT run_id FROM t_etl_target_lock WHERE target_key=?", String.class, tableKey()));
        cancelWorker(id);
        try (EtlAdmissionGuard.LegacyLease lease = admission.enterLegacy()) {
            apiError(mvc, "retry", 8, 409, "ETL_LEGACY_TARGET_UNRESOLVED", true);
            assertTrue(receipts.listReceipts(RUN).isEmpty());
            assertFalse(worker.hasTargetLocks());
        }
        assertEquals(false, replay("retry", 201, 8).get("idempotentReplay"));
        assertFalse(worker.hasTargetLocks());
        String queued = startWorker(tableKey());
        assertEquals(true, replay("retry", 201, 8).get("idempotentReplay"));
        assertEquals(true, replay("other-key", 201, 8).get("idempotentReplay"));
        assertEquals(1, receipts.listReceipts(RUN).size());
        assertEquals(1, rows());
        cancelWorker(queued);
        assertFalse(worker.hasTargetLocks());
    }

    @Test void workerCannotClaimLiveReplayTableButOtherTargetsRemainIndependent() throws Exception {
        jdbc();
        CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
        beforeCommit = () -> {
            arrived.countDown();
            try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
        };
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> live = executor.submit(() -> replay("live", 201, 7));
            assertTrue(arrived.await(5, TimeUnit.SECONDS));
            assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class, () -> startWorker(tableKey())).getCode());
            assertEquals("ETL_TARGET_RESERVED", assertThrows(EtlFlowException.class, () -> admission.enterLegacy()).getCode());
            assertTrue(worker.isTargetLocked(tableKey()));
            assertFalse(worker.isTargetLocked(HASH)); // immutable reject root is not a replay write target
            String other = startWorker(HASH);
            release.countDown();
            assertEquals("SUCCEEDED", live.get(5, TimeUnit.SECONDS).get("status"));
            assertFalse(worker.isTargetLocked(tableKey()));
            assertTrue(worker.isTargetLocked(HASH));
            cancelWorker(other);
            assertFalse(worker.hasTargetLocks());
            assertEquals(1, rows());
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void validationRepairAndKnownRollbackLeaveNoDanglingReservation() throws Exception {
        jdbc();
        db.update("INSERT INTO t_validation_repair (id,report_id,task_id,execution_generation,create_by,status,target_state,manifest,"
                + "create_time,update_time) VALUES ('repair',1,1,1,7,'UNKNOWN','UNKNOWN','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        assertEquals("ETL_LEGACY_TARGET_UNRESOLVED", assertThrows(EtlFlowException.class, () -> replay("try", 201, 7)).getCode());
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        assertFalse(worker.hasTargetLocks());
        assertEquals(1, db.update("UPDATE t_validation_repair SET status='FAILED' WHERE id='repair'"));
        target.update("INSERT INTO public.target_rows VALUES (201, 42)");
        assertEquals(422, assertThrows(EtlFlowException.class, () -> replay("try", 201, 7)).getStatus());
        assertEquals("FAILED_KNOWN", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(42, target.queryForObject("SELECT amount FROM public.target_rows WHERE id=201", Integer.class));
        assertFalse(worker.hasTargetLocks());
        cancelWorker(startWorker(tableKey()));
    }

    @Test void historicalUnknownWithoutLockGainsOneBeforeReadinessAndReleasesOnlyOnResolution() throws Exception {
        jdbc();
        String id = receipts.claim(7L, RUN, "old", HASH, "old-token").replayId();
        receipts.finish(7L, RUN, "old", HASH, "old-token", "UNKNOWN", null);
        assertFalse(worker.hasTargetLocks());
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard owner = guard(gate)) {
            new ReplayStartupRecovery(gate, receipts, service).recover();
            assertTrue(worker.isTargetLocked(tableKey()));
            EtlReplayReceiptStore restart = new EtlReplayReceiptStore(db, new DataSourceTransactionManager(ds), JSON);
            new ReplayStartupRecovery(gate, restart, service).recover();
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock", Integer.class));
            assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class, () -> startWorker(tableKey())).getCode());
            assertEquals(403, assertThrows(EtlFlowException.class,
                    () -> service.resolveReplayReceipt(RUN, id, "SUCCEEDED", "premature", 7L, "DBA")).getStatus());
            assertTrue(worker.isTargetLocked(tableKey()));
            service.resolveReplayReceipt(RUN, id, "FAILED_KNOWN", "verified rollback", 7L, "ADMIN");
            assertFalse(worker.hasTargetLocks());
            cancelWorker(startWorker(tableKey()));
        }
    }

    @Test void startupAndManualResolutionNeverStealAWorkerReservation() throws Exception {
        jdbc();
        String id = receipts.claim(7L, RUN, "old", HASH, "old-token").replayId();
        receipts.finish(7L, RUN, "old", HASH, "old-token", "UNKNOWN", null);
        String other = startWorker(tableKey());
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard owner = guard(gate)) {
            assertThrows(IllegalStateException.class, () -> new ReplayStartupRecovery(gate, receipts, service).recover());
            assertEquals("CLOSED:REPLAY_RECOVERY_FAILED", gate.getStateDescription());
        }
        assertEquals(409, assertThrows(EtlFlowException.class,
                () -> service.resolveReplayReceipt(RUN, id, "FAILED_KNOWN", "verified rollback", 7L, "ADMIN")).getStatus());
        assertEquals("UNKNOWN", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(other, db.queryForObject("SELECT run_id FROM t_etl_target_lock WHERE target_key=?", String.class, tableKey()));
        assertEquals(0, rows());
        cancelWorker(other);
    }

    @Test void missingGuardAndMismatchBetweenSinkAndWorkerKeyCannotWrite() throws Exception {
        jdbc();
        service.setAdmissionGuard(null);
        assertEquals("ETL_RUN_ADMISSION_FAILED", assertThrows(EtlFlowException.class,
                () -> replay("no-guard", 201, 7)).getCode());
        service.setAdmissionGuard(admission);
        snapshot.putArray("targetKeys").add(HASH).add(tableKey());
        // QualityReplay rejects an inconsistent standard snapshot even before artifact access.
        EtlFlowException mismatch = assertThrows(EtlFlowException.class, () -> replay("wrong-table", 201, 7));
        assertEquals("ETL_REPLAY_UNSUPPORTED", mismatch.getCode());
        assertEquals(422, mismatch.getStatus());
        assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class, () -> service.jdbcTarget(RUN)).getCode());
        assertTrue(receipts.listReceipts(RUN).isEmpty());
        assertFalse(worker.hasTargetLocks());
        assertEquals(0, rows());
    }

    @Test void incorrectReservationOwnerCannotWriteOrMarkClaimFinished() throws Exception {
        jdbc();
        EtlReplayReceiptStore.Claim claimed = receipts.claimTarget(7L, RUN, "owner", HASH, "writer", ARTIFACT,
                Collections.singletonList(201), tableKey(), admission);
        String owner = "rpl-" + claimed.replayId().substring(7).replace("-", "");
        assertEquals(owner, db.queryForObject("SELECT run_id FROM t_etl_target_lock WHERE target_key=?", String.class, tableKey()));
        assertEquals(1, db.update("UPDATE t_etl_target_lock SET execution_generation=2 WHERE run_id=? AND target_key=? AND execution_generation=1",
                owner, tableKey()));
        assertEquals(409, assertThrows(EtlFlowException.class, () -> receipts.withWriter(7L, RUN, "owner", HASH,
                "writer", tableKey(), writes::incrementAndGet)).getStatus());
        assertEquals(0, writes.get());
        assertEquals(409, assertThrows(EtlFlowException.class, () -> receipts.finish(7L, RUN, "owner", HASH,
                "writer", "FAILED_KNOWN", null, tableKey())).getStatus());
        assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(2, db.queryForObject("SELECT execution_generation FROM t_etl_target_lock WHERE run_id=?", Integer.class, owner));
    }

    @Test void lostCommitAckImmediatelyBecomesUnknown() throws Exception {
        jdbc();
        crash = Crash.LOST_ACK;
        assertEquals(503, assertThrows(EtlFlowException.class, () -> replay("lost", 201, 10)).getStatus());
        assertEquals(1, rows());
        assertEquals("UNKNOWN", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(503, assertThrows(EtlFlowException.class, () -> replay("another", 201, 10)).getStatus());
        assertTrue(worker.isTargetLocked(tableKey()));
        assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class, () -> startWorker(tableKey())).getCode());
        assertEquals(1, rows());
        noPatchedData();
    }

    @Test void readyRuntimeCannotDisplaceLiveWriterEvenIfTimestampIsOld() throws Exception {
        jdbc();
        String id = receipts.claim(7L, RUN, "busy", HASH, "token").replayId();
        assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
        assertEquals(1, db.update("UPDATE t_etl_replay_receipt SET updated_at=? WHERE replay_id=?", new java.sql.Timestamp(0), id));
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try (ManagementInstanceGuard owner = guard(gate)) {
            gate.complete(RuntimeExecutionGate.Stage.TASK_RECOVERY_COMPLETE);
            gate.complete(RuntimeExecutionGate.Stage.VALIDATION_RECOVERY_COMPLETE);
            assertTrue(gate.isReady());
            Future<Integer> live = pool.submit(() -> receipts.withWriter(7L, RUN, "busy", HASH, "token", () -> {
                started.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                return 1;
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(EtlFlowException.class, () -> receipts.recoverInterrupted(gate, service::jdbcTarget));
            assertEquals("APPLYING", receipts.claim(7L, RUN, "busy", HASH, "another-attempt").state());
            assertEquals(409, assertThrows(EtlFlowException.class,
                    () -> receipts.resolveReceipt(RUN, id, "FAILED_KNOWN", "premature", 8L)).getStatus());
            assertEquals(409, assertThrows(EtlFlowException.class, () -> receipts.claim(8L, RUN, "another", HASH, "other")).getStatus());
            assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
            release.countDown();
            assertEquals(1, live.get(5, TimeUnit.SECONDS));
            assertEquals("SUCCEEDED", receipts.finish(7L, RUN, "busy", HASH, "token", "SUCCEEDED", null).state());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void startupSkipsHistoricalFileReceiptsAndPreV13ManagementSchemas() throws Exception {
        receipts.claim(7L, RUN, "old", HASH, "token");
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard owner = guard(gate)) {
            new ReplayStartupRecovery(gate, receipts, service).recover();
            assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
            jdbc();
            assertEquals(13, db.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
            db.update("UPDATE t_management_schema_version SET schema_version=12 WHERE scope='management'");
            new ReplayStartupRecovery(gate, receipts, service).recover();
            assertEquals("APPLYING", receipts.listReceipts(RUN).get(0).get("state"));
        }
    }
}
