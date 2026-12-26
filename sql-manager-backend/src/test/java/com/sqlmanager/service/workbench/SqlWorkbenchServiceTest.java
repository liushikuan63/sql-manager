package com.sqlmanager.service.workbench;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.controller.SqlWorkbenchController;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.OperationLog;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.OperationLogMapper;
import com.sqlmanager.service.workbench.SqlWorkbenchService.ExecuteRequest;
import com.sqlmanager.service.workbench.SqlWorkbenchService.ExportRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.mock.web.MockHttpServletRequest;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SqlWorkbenchServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcConnectionFactory factory = mock(JdbcConnectionFactory.class);
    private final OperationLogMapper audit = mock(OperationLogMapper.class);
    private final DataSource ds = new DataSource();
    private final List<OperationLog> events = new ArrayList<>();
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
    private SqlWorkbenchService service;
    private SqlWorkbenchController controller;
    private Connection db;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:wb_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE";
        db = DriverManager.getConnection(url);
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(db, true));
        ScriptUtils.executeSqlScript(db, new ClassPathResource("sql/migration/v10-h2.sql"));
        ds.setId(8L);
        ds.setDbType("H2");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(8L)).thenReturn(ds);
        when(factory.getConnection(ds)).thenAnswer(call -> DriverManager.getConnection(url));
        when(audit.insert(any(OperationLog.class))).thenAnswer(call -> {
            events.add(call.getArgument(0));
            return 1;
        });
        service = new SqlWorkbenchService(sources, factory, jdbc, audit);
        ReflectionTestUtils.setField(service, "executionGate", gate);
        ReflectionTestUtils.setField(service, "managementPlatform", ManagementDatabasePlatform.H2);
        controller = new SqlWorkbenchController(service);
        http.setAttribute("userId", 17L);
    }

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    private ExecuteRequest query(String schema, String sql) {
        ExecuteRequest req = new ExecuteRequest();
        req.setDatasourceId(8L);
        req.setSchemaName(schema);
        req.setSql(sql);
        return req;
    }

    private ExportRequest export(ExecuteRequest req, String format) {
        ExportRequest out = new ExportRequest();
        out.setDatasourceId(req.getDatasourceId());
        out.setSchemaName(req.getSchemaName());
        out.setSql(req.getSql());
        out.setMaxRows(req.getMaxRows());
        out.setFormat(format);
        return out;
    }

    private JsonNode run(ExecuteRequest req) throws Exception {
        return JSON.valueToTree(service.execute(17L, null, req));
    }

    private String content(ExecuteRequest req, String format) throws Exception {
        return (String) service.export(17L, null, export(req, format)).get("content");
    }

    private Result<?> convert(String schema, String sql) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("datasourceId", 8L);
        body.put("schemaName", schema);
        body.put("sql", sql);
        return controller.toEtlDraft(body);
    }

    private void assertDraftRefused(Result<?> response, String key) {
        assertEquals(400, response.getCode());
        assertEquals(key, response.getMessageKey());
        assertNull(response.getData());
        assertEquals(1, response.getMessageArgs().length);
        UUID.fromString((String) response.getMessageArgs()[0]);
    }

    @Test
    void draftRefusesScopeThatQuerySourcesCannotCarry() {
        ds.setDbType("POSTGRESQL");
        assertDraftRefused(convert("Sales", "SELECT * FROM \"Orders\""), "dfWorkbench.etlNamespace");
        assertDraftRefused(convert("Sales", "SELECT a.id FROM shop.orders a JOIN items b ON a.id=b.id"),
                "dfWorkbench.etlNamespace");
        assertDraftRefused(convert("Sales", "WITH x AS (SELECT id FROM orders) SELECT id FROM x"),
                "dfWorkbench.etlNamespace");
        assertDraftRefused(convert("Sales", "WITH \"X\" AS (SELECT id FROM shop.orders) SELECT id FROM x"),
                "dfWorkbench.etlNamespace");
        assertDraftRefused(convert("Sales", "SELECT current_schema FROM shop.orders"), "dfWorkbench.etlNamespace");
        ds.setDbType("MYSQL");
        assertDraftRefused(convert("catalog", "SELECT id FROM orders"), "dfWorkbench.etlNamespace");
        assertDraftRefused(convert(" ", "SELECT id FROM orders"), "dfWorkbench.etlNamespace");
        verifyNoInteractions(factory);
    }

    @Test
    void draftPreservesTheQueryContractInsteadOfRemovingLimitsOrAcceptingWorkbenchOnlySql() {
        ds.setDbType("POSTGRESQL");
        for (String sql : Arrays.asList("SELECT * FROM \"Orders\" LIMIT 50;", "SELECT TOP 50 id FROM orders",
                "SELECT 1 AS ok;", "SHOW TABLES", "EXPLAIN SELECT id FROM orders", "SELECT * FROM orders OFFSET 3",
                "SELECT * FROM (SELECT id FROM orders LIMIT 5) recent", "SELECT * FROM orders WHERE id = :low",
                "SELECT * FROM orders WHERE id = ?", "SELECT * FROM orders UNION SELECT * FROM archive")) {
            assertDraftRefused(convert("", sql), "dfWorkbench.etlQuery");
        }
        assertDraftRefused(convert("Sales", "SELECT * FROM orders LIMIT 50;"), "dfWorkbench.etlQuery");
        assertDraftRefused(convert("", "UPDATE orders SET id=1 WHERE id=2"), "dfWorkbench.invalid");
        verifyNoInteractions(factory);
    }

    @Test
    void draftRequiresAQueryCapableDialect() {
        ds.setDbType("ORACLE");
        assertDraftRefused(convert("", "SELECT id FROM orders"), "dfWorkbench.etlDialect");
        verifyNoInteractions(factory);
    }

    @Test
    void draftRetainsQualifiedPhysicalNamesAndAllowsDefaultNamespace() {
        ds.setDbType("PostgreSQL");
        String sql = "SELECT * FROM \"Sales\".\"Orders\"";
        Result<?> response = convert("", " " + sql + "; ");
        assertEquals(0, response.getCode());
        JsonNode config = JSON.valueToTree(response.getData()).at("/nodes/0/config");
        assertEquals(sql, config.path("querySql").asText());
        assertEquals("", config.path("schemaName").textValue());
        assertEquals("QUERY", config.path("sourceMode").asText());
        assertEquals(8L, config.path("datasourceId").asLong());
        ds.setDbType("MYSQL");
        assertEquals(0, convert(null, "SELECT id FROM orders").getCode());
        assertEquals(0, convert("sample", "SELECT id FROM `sample`.`orders`").getCode());
        assertEquals(0, convert("", "WITH x AS (SELECT id FROM sample.orders) SELECT id FROM x").getCode());
        verifyNoInteractions(factory);
    }

    @Test
    void draftWithExplicitTablesKeepsTheSameRowsAcrossTheNamespaceBoundary() {
        ds.setDbType("POSTGRESQL");
        jdbc.execute("CREATE SCHEMA \"Sales\"");
        jdbc.execute("CREATE TABLE \"Sales\".\"Orders\"(id INTEGER)");
        jdbc.execute("CREATE TABLE \"Orders\"(id INTEGER)");
        jdbc.execute("INSERT INTO \"Sales\".\"Orders\" VALUES (77)");
        jdbc.execute("INSERT INTO \"Orders\" VALUES (11)");
        String sql = "WITH x AS (SELECT id FROM \"Sales\".\"Orders\") SELECT id FROM x";
        Result<?> response = convert("Sales", sql);
        assertEquals(0, response.getCode());
        JsonNode config = JSON.valueToTree(response.getData()).at("/nodes/0/config");
        assertEquals(sql, config.path("querySql").asText());
        assertEquals("", config.path("schemaName").textValue());
        assertEquals(77, jdbc.queryForObject(config.path("querySql").asText(), Integer.class));
        assertEquals(11, jdbc.queryForObject("SELECT id FROM \"Orders\"", Integer.class));
        verifyNoInteractions(factory);
    }

    @Test
    void executeAndBothExportsUseSelectedNamespace() throws Exception {
        jdbc.execute("CREATE SCHEMA selected");
        jdbc.execute("CREATE TABLE sample AS SELECT 11 AS marker");
        jdbc.execute("CREATE TABLE selected.sample AS SELECT 22 AS marker");
        ExecuteRequest req = query(null, "SELECT marker FROM sample");
        assertEquals("11", run(req).at("/rows/0/marker").asText());
        req.setSchemaName("selected");
        assertEquals("22", run(req).at("/rows/0/marker").asText());
        assertEquals("marker\n22\n", content(req, "CSV"));
        assertEquals("22", JSON.readTree(content(req, "JSON")).at("/0/marker").asText());
    }

    @Test
    void quotedPhysicalTableUsesCurrentNamespaceWhileExplicitQualificationStillWins() throws Exception {
        jdbc.execute("CREATE SCHEMA \"Sales\"");
        jdbc.execute("CREATE SCHEMA sales");
        jdbc.execute("CREATE TABLE \"Sales\".\"Orders\" AS SELECT 'north' AS marker");
        jdbc.execute("CREATE TABLE sales.\"Orders\" AS SELECT 'south' AS marker");
        jdbc.execute("CREATE TABLE sales.orders AS SELECT 'folded' AS marker");
        ExecuteRequest req = query("Sales", "SELECT * FROM \"Orders\" LIMIT 50;");
        JsonNode first = run(req);
        assertEquals("north", first.at("/rows/0/marker").asText());
        req.setSchemaName("sales");
        assertEquals("south", run(req).at("/rows/0/marker").asText());
        assertEquals("marker\nsouth\n", content(req, "CSV"));
        assertEquals("south", JSON.readTree(content(req, "JSON")).at("/0/marker").asText());
        assertEquals("north", first.at("/rows/0/marker").asText());
        req.setSql("SELECT * FROM Sales.Orders LIMIT 50;");
        assertEquals("marker\nfolded\n", content(req, "CSV"));
        req.setSql("SELECT * FROM \"Sales\".\"Orders\" LIMIT 50;");
        assertEquals("north", run(req).at("/rows/0/marker").asText());
        assertEquals("marker\nnorth\n", content(req, "CSV"));
        assertEquals("north", JSON.readTree(content(req, "JSON")).at("/0/marker").asText());
    }

    @Test
    void explicitUnresolvableNamespaceNeverFallsBack() {
        for (String name : Arrays.asList("missing", "PUBLIC", " public ", "   ")) {
            ExecuteRequest req = query(name, "SELECT 11");
            assertThrows(Exception.class, () -> run(req));
            assertThrows(Exception.class, () -> content(req, "CSV"));
            assertThrows(Exception.class, () -> content(req, "JSON"));
        }
    }

    @Test
    void ignoredCatalogSwitchIsRejectedBeforeStatementCreation() throws Exception {
        ds.setDbType("MySQL");
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn("Main");
        doReturn(connection).when(factory).getConnection(ds);
        ExecuteRequest req = query("main", "SELECT 1");
        assertThrows(Exception.class, () -> run(req));
        assertThrows(Exception.class, () -> content(req, "JSON"));
        verify(connection, times(2)).setCatalog("main");
        verify(connection, never()).setSchema(anyString());
        verify(connection, never()).createStatement();
        verify(connection, times(2)).close();
    }

    @Test
    void catalogSelectionCoversTheSameMySqlFamilyAsTheTree() throws Exception {
        ExecuteRequest req = query("Sales", "SELECT * FROM `Orders` LIMIT 50;");
        for (String dialect : Arrays.asList("MySQL", "MariaDB", "TiDB", "Doris", "StarRocks", "OceanBase", "GBase8A")) {
            ds.setDbType(dialect);
            Connection connection = mock(Connection.class);
            when(connection.getCatalog()).thenReturn("sales");
            doReturn(connection).when(factory).getConnection(ds);
            assertThrows(SqlWorkbenchService.WorkbenchFailure.class, () -> run(req));
            assertThrows(SqlWorkbenchService.WorkbenchFailure.class, () -> content(req, "CSV"));
            verify(connection, times(2)).setCatalog("Sales");
            verify(connection, never()).setSchema(anyString());
            verify(connection, never()).createStatement();
        }
    }

    @Test
    void uniqueLabelsRemainCompatibleAndGeneratedKeysNeverStealAnAlias() throws Exception {
        ExecuteRequest simple = query("", "SELECT 1 AS a, 2 AS b");
        assertEquals("a,b\n1,2\n", content(simple, "CSV"));
        assertEquals(JSON.readTree("{\"a\":\"1\",\"b\":\"2\"}"), run(simple).at("/rows/0"));
        ExecuteRequest pair = query(null, "SELECT 1 AS id, 2 AS id");
        assertEquals("id,id\n1,2\n", content(pair, "CSV"));
        assertEquals("2", run(pair).at("/rows/0/id_2").asText());
        ExecuteRequest req = query(null, "SELECT 1 AS id, 2 AS id, NULL AS id, 3 AS id_2, 4 AS \"ID\"");
        JsonNode data = run(req);
        assertEquals("id,id,id,id_2,ID\n1,2,,3,4\n", content(req, "CSV"));
        assertEquals(data.get("rows"), JSON.readTree(content(req, "JSON")));
        assertEquals(JSON.readTree("{\"id\":\"1\",\"id_3\":\"2\",\"id_4\":null,\"id_2\":\"3\",\"ID\":\"4\"}"), data.at("/rows/0"));
        assertEquals("id", data.at("/columns/1/label").asText());
        assertEquals("id_3", data.at("/columns/1/key").asText());
        assertEquals(2, data.at("/columns/1/ordinal").asInt());
    }

    @Test
    void csvDistinguishesNullAndEmptyTextAtEachOrdinalAndPreservesBlankRecords() throws Exception {
        ExecuteRequest req = query(null, "SELECT NULL AS id, '' AS id");
        assertEquals("id,id\n,\"\"\n", content(req, "CSV"));
        assertEquals(JSON.readTree("[{\"id\":null,\"id_2\":\"\"}]"), JSON.readTree(content(req, "JSON")));
        req.setSql("SELECT '' AS id, NULL AS id");
        assertEquals("id,id\n\"\",\n", content(req, "CSV"));
        assertEquals(JSON.readTree("[{\"id\":\"\",\"id_2\":null}]"), JSON.readTree(content(req, "JSON")));
        req.setSql("SELECT CAST(NULL AS VARCHAR) AS id UNION ALL SELECT '' AS id");
        assertEquals("id\n\n\"\"\n", content(req, "CSV"));
        req.setSql("SELECT '' AS id WHERE 1 = 0");
        assertEquals("id\n", content(req, "CSV"));
        req.setSql("SELECT '' AS \"\"");
        assertEquals("\"\"\n\"\"\n", content(req, "CSV"));
    }

    @Test
    void onlyAnExtraRowProvesTruncationForQueryAndBothDownloads() throws Exception {
        for (int delta : new int[]{-1, 0, 1}) {
            JsonNode result = run(query(null, "SELECT * FROM SYSTEM_RANGE(1," + (500 + delta) + ")"));
            assertEquals(Math.min(500, 500 + delta), result.get("rows").size());
            assertEquals(delta > 0, result.get("truncated").booleanValue());
            assertEquals(500, result.path("maxRows").asInt());
            for (int cap : new int[]{3, 50000}) {
                ExecuteRequest req = query(null, "SELECT * FROM SYSTEM_RANGE(1," + (cap + delta) + ")");
                if (cap == 3) req.setMaxRows(cap);
                for (String format : Arrays.asList("CSV", "JSON")) {
                    Map<String, Object> out = service.export(17L, null, export(req, format));
                    String file = (String) out.get("content");
                    int count = "CSV".equals(format) ? file.split("\n").length - 1 : JSON.readTree(file).size();
                    assertEquals(Math.min(cap, cap + delta), count);
                    assertEquals(count, ((Number) out.get("rowCount")).intValue());
                    assertEquals(cap, out.get("maxRows"));
                    assertEquals(delta > 0, out.get("truncated"));
                }
            }
        }
    }

    @Test
    void historyIsNotCollectedByDefault() throws Exception {
        run(query(null, "SELECT 'fake_private_value' AS marker"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        assertEquals(1, events.size());
        assertFalse(events.toString().contains("fake_private_value"));
    }

    @Test
    void applicationSerializationPreservesExplicitNullInRows() throws Exception {
        ObjectMapper app = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        JsonNode data = app.valueToTree(controller.execute(query(null, "SELECT 1 AS id, NULL AS id"), http));
        assertTrue(data.at("/data/rows/0/id_2").isNull(), data.toString());
    }

    @Test
    void optedInHistoryIsOwnerScopedOrderedAndErrorTextFree() throws Exception {
        ExecuteRequest request = query(null, "SELECT 'user_owned' AS note;");
        request.setSaveHistory(true);
        assertTrue(run(request).path("historySaved").asBoolean());
        request.setSql("SELECT 1 FROM unavailable_table");
        Result<?> failure = controller.execute(request, http);
        assertEquals(500, failure.getCode());
        assertEquals(failure.getMessageArgs()[0], jdbc.queryForObject(
                "SELECT error_message FROM sql_query_history WHERE status='FAILED'", String.class));
        jdbc.update("UPDATE sql_query_history SET created_at = ? WHERE user_id = ?", Timestamp.from(Instant.now()), 17L);
        List<String> ids = jdbc.queryForList("SELECT id FROM sql_query_history ORDER BY id DESC", String.class);
        assertEquals(2, ids.size());
        for (int page = 1; page <= 2; page++) {
            Map<String, Object> reply = service.listHistory(17L, 8L, page, 1);
            assertEquals(2L, reply.get("total"));
            Map<?, ?> record = (Map<?, ?>) ((List<?>) reply.get("records")).get(0);
            assertEquals(ids.get(page - 1), record.get("id"));
            if (record.get("status").equals("SUCCESS")) {
                assertEquals("SELECT 'user_owned' AS note;", record.get("sql_text"));
            } else {
                assertEquals(failure.getMessageArgs()[0], record.get("error_message"));
            }
        }
        assertEquals(0L, service.listHistory(18L, 8L, 1, 20).get("total"));
        assertEquals(0L, service.listHistory(17L, 9L, 1, 20).get("total"));
        assertThrows(SqlWorkbenchService.WorkbenchFailure.class, () -> service.listHistory(null, null, 1, 20));
        assertThrows(SqlWorkbenchService.WorkbenchFailure.class, () -> service.listHistory(0L, 8L, 1, 20));
        assertThrows(SqlWorkbenchService.WorkbenchFailure.class, () -> service.execute(0L, null, request));
        assertEquals(6, events.stream().filter(e -> "WORKBENCH_HISTORY_READ".equals(e.getAction())).count());
        assertFalse(events.toString().contains("user_owned"));
        assertFalse(events.toString().contains("unavailable_table"));
    }

    @Test
    void expiryExcludesLegacyRowsAndNonExpiredHistory() throws Exception {
        ReflectionTestUtils.setField(service, "retentionDays", 3);
        ExecuteRequest req = query(null, "SELECT 1");
        req.setSaveHistory(true);
        String old = run(req).get("historyId").asText();
        String recent = run(req).get("historyId").asText();
        Timestamp beforeWindow = Timestamp.from(Instant.now().minus(4, ChronoUnit.DAYS));
        jdbc.update("UPDATE sql_query_history SET created_at = ? WHERE id = ?", beforeWindow, old);
        jdbc.update("INSERT INTO sql_query_history(id,user_id,datasource_id,sql_text,statement_type,status,error_message,created_at) "
                + "VALUES ('legacy',17,8,'old','SELECT','FAILED','unsafe_legacy_error',?)", beforeWindow);
        assertEquals(1L, service.listHistory(17L, 8L, 1, 20).get("total"));
        assertEquals(3, service.listHistory(17L, 8L, 1, 20).get("retentionDays"));
        service.expireWorkbenchRecords();
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        when(gate.isReady()).thenReturn(true);
        service.expireWorkbenchRecords();
        verify(gate).assertReady();
        List<String> remaining = jdbc.queryForList("SELECT id FROM sql_query_history", String.class);
        assertEquals(2, remaining.size());
        assertTrue(remaining.containsAll(Arrays.asList(recent, "legacy")));
        jdbc.update("UPDATE sql_query_history SET created_at = ? WHERE id = ?", Timestamp.from(Instant.now()), "legacy");
        assertFalse(service.listHistory(17L, 8L, 1, 20).toString().contains("unsafe_legacy_error"));
    }

    @Test
    void recordingFailuresAreCountedAndCommittedQueriesAreNotRetried() throws Exception {
        ExecuteRequest req = query(null, "SELECT 1");
        req.setSaveHistory(true);
        jdbc.execute("ALTER TABLE sql_query_history RENAME TO unavailable_history");
        doThrow(new IllegalStateException("fake_store_value")).when(audit).insert(any(OperationLog.class));
        JsonNode result = run(req);
        assertEquals(1, result.path("rowCount").asInt());
        assertFalse(result.path("historySaved").asBoolean());
        assertFalse(result.toString().contains("fake_store_value"));
        assertEquals(1L, service.getHistoryFailureCount());
        assertEquals(1L, service.getAuditFailureCount());
        verify(factory, times(1)).getConnection(ds);
        Result<?> unavailable = controller.history(8L, 1, 20, http);
        assertEquals(503, unavailable.getCode());
        assertEquals(2L, service.getHistoryFailureCount());
        assertEquals(2L, service.getAuditFailureCount());
    }

    private static final String INSERT_HISTORY = "INSERT INTO sql_query_history "
            + "(id,user_id,datasource_id,sql_text,statement_type,status,created_at) "
            + "VALUES (?,17,8,'fake_history_value','SELECT','SUCCESS',?)";

    private void addExpired(int start, int count) {
        Instant beforeWindow = Instant.now().minus(10, ChronoUnit.DAYS);
        List<Object[]> expired = new ArrayList<>();
        for (int i = start; i < start + count; i++) {
            // The newest record sorts first by id, so ordering by id would strand the oldest.
            expired.add(new Object[]{"wb2-" + String.format("%032x", i), Timestamp.from(beforeWindow.minusSeconds(i))});
        }
        jdbc.batchUpdate(INSERT_HISTORY, expired);
    }

    @Test
    void eachBatchRequiresOwnershipAndLosingItDoesNotExposeExpiredRows() {
        when(gate.isReady()).thenReturn(true);
        doNothing().doThrow(new IllegalStateException("lost owner")).doNothing().when(gate).assertReady();
        addExpired(0, 257);
        service.expireWorkbenchRecords();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        assertEquals(0L, service.listHistory(17L, null, 1, 20).get("total"));
        assertEquals(1L, service.getHistoryFailureCount());
        service.expireWorkbenchRecords();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        verify(gate, times(3)).assertReady();
    }

    @Test
    void catchesUpWithThreeHundredNewlyExpiredRowsForEachOfTwentyFourSweeps() {
        when(gate.isReady()).thenReturn(true);
        int peakBacklog = 0;
        for (int hour = 0; hour < 24; hour++) {
            addExpired(hour * 300, 300);
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class);
            assertTrue(count >= 300);
            service.expireWorkbenchRecords();
            peakBacklog = Math.max(peakBacklog, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        }
        assertEquals(0, peakBacklog);
        verify(gate, times(48)).assertReady();
        assertEquals(0L, service.getHistoryFailureCount());
    }

    @Test
    void sweepIsBoundedOldestFirstAndReportsBacklogWithoutLeakingHistory() {
        when(gate.isReady()).thenReturn(true);
        addExpired(0, 2049);
        Logger logger = (Logger) LoggerFactory.getLogger(SqlWorkbenchService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.expireWorkbenchRecords();
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
            assertEquals("wb2-00000000000000000000000000000000", jdbc.queryForObject("SELECT id FROM sql_query_history", String.class));
            assertEquals(0L, service.listHistory(17L, null, 1, 20).get("total"));
            verify(gate, times(8)).assertReady();
            assertEquals(1, appender.list.size());
            String message = appender.list.get(0).getFormattedMessage();
            assertTrue(message.contains("history.expire.backlog"));
            assertTrue(message.contains("deleted=2048"));
            assertTrue(message.contains("oldestRemainingAt="));
            assertEquals(1L, service.getHistoryBackloggedSweepCount());
            assertFalse(message.contains("fake_history_value"));
            assertFalse(message.contains("wb2-"));
            service.expireWorkbenchRecords();
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
            assertEquals(1, appender.list.size());
            assertEquals(1L, service.getHistoryBackloggedSweepCount());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void malformedMarkersAreNeitherDeletedNorAllowedToBlockAnAuthorizedBatch() {
        when(gate.isReady()).thenReturn(true);
        Timestamp oldest = Timestamp.from(Instant.now().minus(30, ChronoUnit.DAYS));
        List<Object[]> legacy = new ArrayList<>();
        for (int i = 0; i < 2050; i++) legacy.add(new Object[]{"wb2-!" + String.format("%031x", i), oldest});
        jdbc.batchUpdate(INSERT_HISTORY, legacy);
        jdbc.update(INSERT_HISTORY, "wb2-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", oldest);
        addExpired(0, 1);
        service.expireWorkbenchRecords();
        assertEquals(2051, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history WHERE id = 'wb2-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA'", Integer.class));
        assertEquals(2050, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history WHERE id LIKE 'wb2-!%'", Integer.class));
    }

    @Test
    void controlledLoggingContainsReferencesButNoDriverOrStorePayload() throws Exception {
        Logger serviceLog = (Logger) LoggerFactory.getLogger(SqlWorkbenchService.class);
        Logger controllerLog = (Logger) LoggerFactory.getLogger(SqlWorkbenchController.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLog.addAppender(appender);
        controllerLog.addAppender(appender);
        try {
            doThrow(new java.sql.SQLException("fake_driver_value")).when(factory).getConnection(ds);
            doThrow(new IllegalStateException("fake_store_value")).when(audit).insert(any(OperationLog.class));
            Result<?> failure = controller.export(export(query(null, "SELECT 'fake_request_value'"), "JSON"), http);
            assertEquals(500, failure.getCode());
            assertEquals(2, appender.list.size());
            for (ILoggingEvent line : appender.list) {
                assertTrue(line.getFormattedMessage().contains(failure.getMessageArgs()[0].toString()));
                assertFalse(line.getFormattedMessage().contains("fake_"));
                assertNull(line.getThrowableProxy());
            }
        } finally {
            serviceLog.detachAppender(appender);
            controllerLog.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void errorsAreCorrelatedWithoutBusinessText() {
        ExecuteRequest req = query(null, "SELECT fake_private_value FROM no_table");
        for (Result<?> failure : Arrays.asList(controller.execute(req, http), controller.export(export(req, "CSV"), http),
                controller.export(export(req, "JSON"), http))) {
            assertEquals(500, failure.getCode());
            assertFalse(failure.toString().contains("fake_private_value"));
            assertNull(failure.getData());
            assertTrue(events.stream().anyMatch(event -> event.getDetail().contains("status=FAILED")
                    && event.getDetail().contains("correlationId=" + failure.getMessageArgs()[0])));
            assertTrue(failure.getMessage().contains(failure.getMessageArgs()[0].toString()));
        }
        assertEquals(3, events.size());
        assertFalse(events.toString().contains("fake_private_value"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
    }
}
