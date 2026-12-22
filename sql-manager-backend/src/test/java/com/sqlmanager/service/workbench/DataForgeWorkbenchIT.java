package com.sqlmanager.service.workbench;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.controller.SqlWorkbenchController;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.OperationLogMapper;
import com.sqlmanager.service.workbench.SqlWorkbenchService.ExecuteRequest;
import com.sqlmanager.service.workbench.SqlWorkbenchService.ExportRequest;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.BufferedReader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Explicit only: -Dtest=DataForgeWorkbenchIT test. Both disposable engines are required.
 * Set DF28_{PG,MYSQL}_{CONTAINER,PORT,DATABASE,USER,PASSWORD}; use df28-* containers,
 * loopback high ports and a fresh df28_it database. The launcher owns container cleanup.
 * Only the source registry and connection supplier are stubs: each query opens a fresh
 * driver connection, and both history and MyBatis audit use real, session-local tables.
 */
class DataForgeWorkbenchIT {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String LOOPBACK = "127.0.0.1";
    private static final long SOURCE = 28L;
    private static final long USER = 701L;
    private static final long REJECTED_USER = 702L;
    private static final Pattern CORRELATION = Pattern.compile(
            "correlationId=([a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12})");

    private enum Engine {
        POSTGRESQL("PG", "postgresql"), MYSQL("MYSQL", "mysql");

        final String prefix;
        final String protocol;

        Engine(String env, String protocol) {
            this.prefix = "DF28_" + env + "_";
            this.protocol = protocol;
        }

        private String required(String key) {
            String value = System.getenv(prefix + key);
            assertTrue(value != null && !value.trim().isEmpty(), "Missing " + prefix + key);
            return value;
        }

        DriverManagerDataSource database() {
            assertTrue(required("CONTAINER").matches("df28-[A-Za-z0-9_.-]+"), "Not a df28- fixture");
            assertTrue("df28_it".equals(required("DATABASE")), "Only df28_it may be used");
            String port = required("PORT");
            assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535,
                    "Expected a dedicated loopback high port");
            return new DriverManagerDataSource("jdbc:" + protocol + "://" + LOOPBACK + ":" + port + "/df28_it",
                    required("USER"), required("PASSWORD"));
        }
    }

    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String table = "df28_rows_" + suffix;
    private final String selected = "df28_alt_" + suffix;
    private final String missing = "df28_absent_" + suffix;
    private JdbcTemplate jdbc;
    private SqlWorkbenchService service;
    private SqlWorkbenchController controller;

    @ParameterizedTest(name = "{0}: F01/F07/F10/F19")
    @EnumSource(Engine.class)
    void realDriverRoundTrip(Engine engine) throws Exception {
        DriverManagerDataSource db = engine.database();
        try (Connection management = db.getConnection()) {
            assertEquals("df28_it", management.getCatalog());
            assertEquals(engine == Engine.MYSQL ? "MySQL" : "PostgreSQL",
                    management.getMetaData().getDatabaseProductName());
            SingleConnectionDataSource local = new SingleConnectionDataSource(management, true);
            jdbc = new JdbcTemplate(local);
            seed(engine);
            try (SqlSession session = auditSession(local)) {
                DataSource source = new DataSource();
                source.setId(SOURCE);
                source.setDbType(engine.name());
                source.setDbName("df28_it");
                DataSourceMapper sources = mock(DataSourceMapper.class);
                when(sources.selectById(SOURCE)).thenReturn(source);
                JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
                when(connections.getConnection(source)).thenAnswer(call -> db.getConnection());
                service = new SqlWorkbenchService(sources, connections, jdbc, session.getMapper(OperationLogMapper.class));
                controller = new SqlWorkbenchController(service);
                assertAll(engine.name(),
                        () -> checkScope(),
                        () -> checkColumns(engine),
                        () -> checkLimits(null, null, 500),
                        () -> checkLimits(null, 7, 7),
                        () -> checkLimits("CSV", null, 50_000),
                        () -> checkLimits("CSV", 7, 7),
                        () -> checkLimits("JSON", null, 50_000),
                        () -> checkLimits("JSON", 7, 7),
                        () -> checkPrivacy(management));
            }
        }
    }

    private void seed(Engine engine) {
        // Identifiers are generated locally; never reuse an existing table or schema.
        jdbc.execute("CREATE SCHEMA " + selected);
        for (String name : Arrays.asList(table, selected + "." + table)) {
            jdbc.execute("CREATE TABLE " + name + " (item_no INT PRIMARY KEY, marker VARCHAR(12) NOT NULL)");
        }
        for (int digit = 0; digit < 10; digit++) {
            jdbc.update("INSERT INTO " + table + " VALUES (?,?)", digit, "origin");
        }
        // A single portable INSERT produces the contiguous [1, 50001] fixture on either driver.
        String digits = " CROSS JOIN " + table;
        jdbc.update("INSERT INTO " + selected + "." + table + " (item_no, marker) SELECT n, ? FROM ("
                + "SELECT 1+a.item_no+10*b.item_no+100*c.item_no+1000*d.item_no+10000*e.item_no AS n FROM "
                + table + " a" + digits + " b" + digits + " c" + digits + " d" + digits + " e) numbers WHERE n <= ?",
                "selected", 50_001);
        assertEquals(50_001, jdbc.queryForObject("SELECT COUNT(*) FROM " + selected + "." + table
                + " WHERE item_no BETWEEN 1 AND 50001 AND marker = 'selected'", Integer.class));
        assertEquals("origin", jdbc.queryForObject("SELECT marker FROM " + table + " WHERE item_no=1", String.class));

        // Deliberately reject one user on both writes to exercise the two failure counters.
        String reject = "CHECK (user_id <> " + REJECTED_USER + ")";
        jdbc.execute("CREATE TEMPORARY TABLE sql_query_history (id VARCHAR(36) PRIMARY KEY, user_id BIGINT NOT NULL, "
                + "datasource_id BIGINT NOT NULL, schema_name VARCHAR(128), sql_text TEXT NOT NULL, "
                + "statement_type VARCHAR(32), allow_write BOOLEAN, status VARCHAR(24), row_count BIGINT, "
                + "duration_ms BIGINT, error_message TEXT, created_at TIMESTAMP, " + reject + ")");
        String idType = engine == Engine.MYSQL ? "BIGINT AUTO_INCREMENT" : "BIGSERIAL";
        jdbc.execute("CREATE TEMPORARY TABLE t_operation_log (id " + idType + " PRIMARY KEY, user_id BIGINT NOT NULL, "
                + "action VARCHAR(128), target VARCHAR(256), detail TEXT, ip_address VARCHAR(64), create_time TIMESTAMP, "
                + reject + ")");
    }

    private SqlSession auditSession(SingleConnectionDataSource dataSource) throws Exception {
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        SqlSessionFactory factory = bean.getObject();
        factory.getConfiguration().addMapper(OperationLogMapper.class);
        return factory.openSession(true);
    }

    private ExecuteRequest query(String schema, String sql, Integer limit) {
        ExecuteRequest request = new ExecuteRequest();
        request.setDatasourceId(SOURCE);
        request.setSchemaName(schema);
        request.setSql(sql);
        request.setMaxRows(limit);
        return request;
    }

    private ExportRequest export(String schema, String sql, String format, Integer limit) {
        ExportRequest request = new ExportRequest();
        request.setDatasourceId(SOURCE);
        request.setSchemaName(schema);
        request.setSql(sql);
        request.setFormat(format);
        request.setMaxRows(limit);
        return request;
    }

    private void checkScope() throws Exception {
        String sql = "SELECT marker FROM " + table + " WHERE item_no=1";
        checkProjection(sql, null, "marker", "marker", "origin");
        checkProjection(sql, selected, "marker", "marker", "selected");
        // A constant projection would succeed even when PostgreSQL silently accepted a missing search_path.
        for (String statement : Arrays.asList(sql, "SELECT 1 AS item_no")) {
            checkFailure(missing, statement, null);
            checkFailure(missing, statement, "CSV");
            checkFailure(missing, statement, "JSON");
        }
    }

    private void checkColumns(Engine engine) throws Exception {
        String from = " FROM " + table + " WHERE item_no=1";
        checkProjection("SELECT 1 AS id, 2 AS other_id" + from, selected, "id,other_id", "id,other_id", "1", "2");
        checkProjection("SELECT 1 AS id, 2 AS id" + from, selected, "id,id", "id,id_2", "1", "2");
        String upper = engine == Engine.MYSQL ? "`ID`" : "\"ID\"";
        checkProjection("SELECT 1 AS id, 2 AS id, NULL AS id, 3 AS id_2, 4 AS " + upper + ", marker" + from,
                selected, "id,id,id,id_2,ID,marker", "id,id_3,id_4,id_2,ID,marker", "1", "2", null, "3", "4", "selected");
    }

    private void checkProjection(String sql, String schema, String labels, String keys, String... values) throws Exception {
        String[] names = labels.split(",");
        String[] fields = keys.split(",");
        for (String format : new String[]{null, "CSV", "JSON"}) {
            Map<String, Object> result = format == null ? service.execute(USER, LOOPBACK, query(schema, sql, null))
                    : service.export(USER, LOOPBACK, export(schema, sql, format, null));
            assertEquals(1, ((Number) result.get("rowCount")).intValue());
            JsonNode columns = JSON.valueToTree(result.get("columns"));
            assertEquals(values.length, columns.size());
            for (int i = 0; i < fields.length; i++) {
                JsonNode col = columns.get(i);
                assertEquals(i + 1, col.path("ordinal").asInt());
                assertEquals(names[i], col.path("label").textValue());
                assertEquals(fields[i], col.path("key").textValue());
            }
            if ("CSV".equals(format)) {
                // These fixtures intentionally contain no delimiter, quote or newline in any field.
                try (BufferedReader csv = new BufferedReader(new StringReader((String) result.get("content")))) {
                    assertEquals(labels, csv.readLine());
                    String[] cells = csv.readLine().split(",", -1);
                    assertEquals(values.length, cells.length);
                    for (int i = 0; i < cells.length; i++) assertEquals(values[i] == null ? "" : values[i], cells[i]);
                    assertNull(csv.readLine());
                }
            } else {
                JsonNode rows = format == null ? JSON.valueToTree(result.get("rows"))
                        : JSON.readTree((String) result.get("content"));
                assertTrue(rows.isArray());
                assertEquals(1, rows.size());
                JsonNode row = rows.get(0);
                assertEquals(fields.length, row.size());
                for (int i = 0; i < fields.length; i++) {
                    assertTrue(row.has(fields[i]), fields[i]);
                    if (values[i] == null) assertTrue(row.get(fields[i]).isNull());
                    else assertEquals(values[i], row.get(fields[i]).asText());
                }
            }
        }
    }

    private void checkLimits(String format, Integer requested, int cap) throws Exception {
        for (int size = cap - 1; size <= cap + 1; size++) {
            int sourceRows = jdbc.queryForObject("SELECT COUNT(*) FROM " + selected + "." + table
                    + " WHERE item_no <= ?", Integer.class, size);
            assertEquals(size, sourceRows);
            String sql = "SELECT item_no, marker FROM " + table + " WHERE item_no <= " + size + " ORDER BY item_no";
            Map<String, Object> result = format == null ? service.execute(USER, LOOPBACK, query(selected, sql, requested))
                    : service.export(USER, LOOPBACK, export(selected, sql, format, requested));
            int expected = Math.min(sourceRows, cap);
            String context = (format == null ? "execute" : format) + " cap=" + cap + " source=" + size;
            assertEquals(cap, ((Number) result.get("maxRows")).intValue(), context);
            assertEquals(expected, ((Number) result.get("rowCount")).intValue(), context);
            assertEquals(sourceRows > cap, result.get("truncated"), context);
            if ("CSV".equals(format)) {
                try (BufferedReader csv = new BufferedReader(new StringReader((String) result.get("content")))) {
                    assertEquals("item_no,marker", csv.readLine(), context);
                    for (int i = 1; i <= expected; i++) assertEquals(i + ",selected", csv.readLine(), context);
                    assertNull(csv.readLine(), context);
                }
            } else {
                JsonNode rows = format == null ? JSON.valueToTree(result.get("rows"))
                        : JSON.readTree((String) result.get("content"));
                assertTrue(rows.isArray(), context);
                assertEquals(expected, rows.size(), context);
                int n = 0;
                for (JsonNode row : rows) {
                    assertEquals(Integer.toString(++n), row.path("item_no").asText(), context);
                    assertEquals("selected", row.path("marker").textValue(), context);
                }
            }
        }
    }

    private Result<?> checkFailure(String schema, String sql, String format) {
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log", Integer.class);
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setAttribute("userId", USER);
        http.setRemoteAddr(LOOPBACK);
        Result<?> result = format == null ? controller.execute(query(schema, sql, null), http)
                : controller.export(export(schema, sql, format, null), http);
        assertNotEquals(0, result.getCode());
        assertNull(result.getData());
        assertEquals(before + 1, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log", Integer.class));
        String detail = jdbc.queryForObject("SELECT detail FROM t_operation_log ORDER BY id DESC LIMIT 1", String.class);
        Matcher id = CORRELATION.matcher(detail);
        assertTrue(id.find(), "Missing error correlation in audit");
        assertTrue(result.getMessage().contains(id.group(1)), "Response and audit have different correlation IDs");
        return result;
    }

    private void checkPrivacy(Connection management) throws Exception {
        String fiction = "df28_fiction_" + suffix;
        String failingSql = "SELECT " + fiction + " FROM " + table;
        // Establish that this driver's actual error includes the synthetic marker before testing redaction.
        try (Statement raw = management.createStatement()) {
            SQLException error = assertThrows(SQLException.class, () -> raw.executeQuery(failingSql));
            assertTrue(error.getMessage().contains(fiction));
        }
        Logger log = (Logger) LoggerFactory.getLogger("com.sqlmanager");
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        log.addAppender(events);
        try {
            log.warn("df28 IT log capture control");
            assertFalse(events.list.isEmpty());
            int before = jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log", Integer.class);
            Map<String, Object> success = service.execute(USER, LOOPBACK,
                    query(selected, "SELECT '" + fiction + "' AS sample", null));
            assertEquals(fiction, JSON.valueToTree(success).path("rows").get(0).path("sample").asText());
            assertEquals(before + 1, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log", Integer.class));
            for (String format : new String[]{null, "CSV", "JSON"}) {
                Result<?> failure = checkFailure(selected, failingSql, format);
                assertFalse(JSON.writeValueAsString(failure).contains(fiction));
            }
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history", Integer.class));
            assertFalse(jdbc.queryForList("SELECT * FROM t_operation_log").toString().contains(fiction));
            for (ILoggingEvent event : events.list) {
                assertFalse(event.getFormattedMessage().contains(fiction));
                if (event.getThrowableProxy() != null) {
                    assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains(fiction));
                }
            }
        } finally {
            log.detachAppender(events);
            events.stop();
        }

        // The opt-in control has no business literal. A silently broken history table must not pass the test.
        String clean = "SELECT marker FROM " + table + " WHERE item_no=1";
        ExecuteRequest optIn = JSON.readValue("{\"saveHistory\":true}", ExecuteRequest.class);
        optIn.setDatasourceId(SOURCE);
        optIn.setSchemaName(selected);
        optIn.setSql(clean);
        service.execute(USER, LOOPBACK, optIn);
        assertEquals(clean, jdbc.queryForObject("SELECT sql_text FROM sql_query_history WHERE user_id=?", String.class, USER));
        Map<String, Object> own = service.listHistory(USER, SOURCE, 1, 10);
        assertEquals(1, ((Number) own.get("total")).intValue());
        assertEquals(1, ((List<?>) own.get("records")).size());
        assertFalse(own.toString().contains(fiction));
        Map<String, Object> other = service.listHistory(USER + 10, SOURCE, 1, 10);
        assertEquals(0, ((Number) other.get("total")).intValue());
        assertTrue(((List<?>) other.get("records")).isEmpty());
        assertFalse(jdbc.queryForList("SELECT * FROM t_operation_log").toString().contains(clean));

        BeanWrapperImpl counters = new BeanWrapperImpl(service);
        assertEquals(0L, counters.getPropertyValue("historyFailureCount"));
        assertEquals(0L, counters.getPropertyValue("auditFailureCount"));
        service.execute(REJECTED_USER, LOOPBACK, optIn);
        assertEquals(1L, counters.getPropertyValue("historyFailureCount"));
        assertEquals(1L, counters.getPropertyValue("auditFailureCount"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sql_query_history WHERE user_id=?", Integer.class, REJECTED_USER));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_log WHERE user_id=?", Integer.class, REJECTED_USER));
    }
}
