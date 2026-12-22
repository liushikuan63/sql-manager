package com.sqlmanager.service.workbench;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementInstanceGuard;
import com.sqlmanager.config.ManagementLockSession;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.mapper.OperationLogMapper;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit only: -Dtest=DataForgeHistoryExpiryIT test. Each engine needs a disposable
 * DF28_{PG,MYSQL}_{CONTAINER,PORT,DATABASE,USER,PASSWORD} fixture with CREATE DATABASE.
 * Never reuse a database for the real management owner. Only the launcher disposes of
 * the containers; the owner is never cleared and the business tables are session-local.
 */
class DataForgeHistoryExpiryIT {
    private static final int EXPIRED = 2_049;
    private static final String RECENT = "wb2-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String NO_TIME = "wb2-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String LEGACY = "12345678-1234-4567-89ab-123456789abc";
    private static final String INSERT = "INSERT INTO sql_query_history "
            + "(id,user_id,datasource_id,sql_text,statement_type,status,error_message,created_at) "
            + "VALUES (?,?,28,'SELECT 28','SELECT',?,?,?)";

    @Test
    void postgresqlHistoryExpiry() throws Exception {
        exercise(new Fixture(ManagementDatabasePlatform.POSTGRESQL));
    }

    @Test
    void mysqlHistoryExpiry() throws Exception {
        exercise(new Fixture(ManagementDatabasePlatform.MYSQL));
    }

    private static final class Fixture {
        final ManagementDatabasePlatform platform;
        final String prefix;
        final String base;
        final String name = "df28_expiry_" + UUID.randomUUID().toString().replace("-", "");

        Fixture(ManagementDatabasePlatform platform) {
            this.platform = platform;
            boolean mysql = platform == ManagementDatabasePlatform.MYSQL;
            prefix = mysql ? "DF28_MYSQL_" : "DF28_PG_";
            assertTrue(required("CONTAINER").matches("df28-[A-Za-z0-9_.-]+"), "Not a df28- fixture");
            assertTrue("df28_it".equals(required("DATABASE")), "Expected the disposable df28_it catalog");
            String port = required("PORT");
            assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535,
                    "Expected a dedicated loopback high port");
            base = (mysql ? "jdbc:mysql" : "jdbc:postgresql") + "://127.0.0.1:" + port + "/";
        }

        String required(String key) {
            String value = System.getenv(prefix + key);
            assertTrue(value != null && !value.trim().isEmpty(), "Missing " + prefix + key);
            return value;
        }

        Connection connect(String catalog) throws SQLException {
            Connection connection = DriverManager.getConnection(base + catalog, required("USER"), required("PASSWORD"));
            try {
                assertEquals(catalog, connection.getCatalog());
                assertEquals(platform == ManagementDatabasePlatform.MYSQL ? "MySQL" : "PostgreSQL",
                        connection.getMetaData().getDatabaseProductName());
                assertTrue(connection.getAutoCommit());
                return connection;
            } catch (SQLException | AssertionError failure) {
                connection.close();
                throw failure;
            }
        }

        ManagementLockSession lock() throws SQLException {
            return ManagementLockSession.open(platform, "GUARDED", base + name,
                    required("USER"), required("PASSWORD"), 5_000);
        }

        void createFreshDatabase() throws SQLException {
            // CREATE without IF NOT EXISTS: a collision must fail before opening that catalog.
            try (Connection entry = connect("df28_it"); Statement ddl = entry.createStatement()) {
                ddl.execute("CREATE DATABASE " + name);
            }
            try (Connection empty = connect(name)) {
                JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(empty, true));
                String scope = platform == ManagementDatabasePlatform.MYSQL
                        ? "table_schema = DATABASE()" : "table_schema NOT IN ('information_schema','pg_catalog')";
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE "
                        + scope, Integer.class), "Expected an empty, exclusively created database");
            }
            try (ManagementLockSession offline = lock()) {
                assertTrue(offline.acquire());
                assertTrue(offline.proveHeld());
                offline.initializeOwner("df28-expiry-it", "New empty disposable test catalog",
                        "Created unique database, verified no business tables and closed all fixture connections");
            }
        }
    }

    private void exercise(Fixture fixture) throws Exception {
        fixture.createFreshDatabase();
        RuntimeExecutionGate owner = new RuntimeExecutionGate(60_000);
        try (ManagementInstanceGuard guard = new ManagementInstanceGuard(owner, fixture::lock, 3_000);
             Connection connection = fixture.connect(fixture.name)) {
            guard.start();
            owner.assertOwnershipHeld();
            SingleConnectionDataSource local = new SingleConnectionDataSource(connection, true);
            JdbcTemplate jdbc = new JdbcTemplate(local);
            createTables(jdbc, fixture.platform);
            owner.complete(RuntimeExecutionGate.Stage.SQL_INITIALIZED);
            Set<String> preserved = seed(jdbc);
            Set<String> before = new HashSet<>(preserved);
            for (int i = 0; i < EXPIRED; i++) before.add(expiredId(i));
            assertEquals(EXPIRED + preserved.size(), before.size());
            checkHistory(jdbc, before);
            owner.complete(RuntimeExecutionGate.Stage.SCHEMA_VALIDATED);
            // A newly created empty catalog with only the owner and these temporary tables
            // has no task or validation jobs to recover. Production still owns the real lock.
            owner.complete(RuntimeExecutionGate.Stage.TASK_RECOVERY_COMPLETE);
            owner.complete(RuntimeExecutionGate.Stage.VALIDATION_RECOVERY_COMPLETE);
            owner.assertReady();
            try (SqlSession session = auditSession(local)) {
                OperationLogMapper audit = session.getMapper(OperationLogMapper.class);
                SqlWorkbenchService service = service(fixture.platform, jdbc, audit, owner);
                checkReadScope(service);
                List<Map<String, Object>> auditBefore = auditRows(jdbc);
                assertEquals(5, auditBefore.size(), "Two old audits and three history reads");
                RuntimeExecutionGate contender = new RuntimeExecutionGate(60_000);
                try (ManagementInstanceGuard second = new ManagementInstanceGuard(contender, fixture::lock, 3_000)) {
                    assertThrows(IllegalStateException.class, second::start);
                    assertEquals("CLOSED:MANAGEMENT_INSTANCE_ALREADY_RUNNING", contender.getStateDescription());
                    sweep(service(fixture.platform, jdbc, audit, contender), 0L);
                    checkHistory(jdbc, before);
                    assertEquals(auditBefore, auditRows(jdbc));
                }
                owner.assertReady();
                sweep(service, 1L);
                Set<String> backlog = new HashSet<>(preserved);
                backlog.add(expiredId(0)); // newest expiry, not the greatest key
                checkHistory(jdbc, backlog);
                assertEquals(auditBefore, auditRows(jdbc));
                sweep(service, 1L);
                checkHistory(jdbc, preserved);
                assertEquals(auditBefore, auditRows(jdbc));
                sweep(service, 1L); // idempotent empty pass
                checkHistory(jdbc, preserved);
                assertEquals(auditBefore, auditRows(jdbc));
                owner.assertReady();
            }
        }
        assertFalse(owner.isReady());
        System.out.println("DF28_F19_EXPIRY_PASS engine=" + fixture.platform
                + " contenderDeleted=0 ownerDeleted=2048,1,0 backlogSweeps=1 auditUnchanged=5");
    }

    private static void createTables(JdbcTemplate jdbc, ManagementDatabasePlatform platform) {
        boolean mysql = platform == ManagementDatabasePlatform.MYSQL;
        String timestamp = mysql ? "DATETIME(6)" : "TIMESTAMP(6)";
        // Deliberately relax v10's timestamp NOT NULL to test unknown dates. MySQL's
        // case-insensitive collation must not turn an uppercase marker into an eligible id.
        jdbc.execute("CREATE TEMPORARY TABLE sql_query_history (id VARCHAR(36) PRIMARY KEY, "
                + "user_id BIGINT NOT NULL, datasource_id BIGINT NOT NULL, schema_name VARCHAR(128), "
                + "sql_text TEXT NOT NULL, statement_type VARCHAR(32) NOT NULL, allow_write BOOLEAN DEFAULT FALSE, "
                + "status VARCHAR(24) NOT NULL, row_count BIGINT DEFAULT 0, duration_ms BIGINT DEFAULT 0, "
                + "error_message TEXT, created_at " + timestamp + " NULL)"
                + (mysql ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci" : ""));
        jdbc.execute("CREATE TEMPORARY TABLE t_operation_log (id " + (mysql ? "BIGINT AUTO_INCREMENT" : "BIGSERIAL")
                + " PRIMARY KEY, user_id BIGINT NOT NULL, action VARCHAR(128), target VARCHAR(256), "
                + "detail TEXT, ip_address VARCHAR(64), create_time " + timestamp + ")");
    }

    private static String expiredId(int i) {
        return String.format(Locale.ROOT, "wb2-%032x", i);
    }

    private static Set<String> seed(JdbcTemplate jdbc) {
        Instant now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", Timestamp.class).toInstant();
        Timestamp oldest = Timestamp.from(now.minus(40, ChronoUnit.DAYS));
        Instant sevenDaysAgo = now.minus(7, ChronoUnit.DAYS);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < EXPIRED; i++) {
            rows.add(new Object[]{expiredId(i), i % 2 == 0 ? 701L : 702L, i == 0 ? "FAILED" : "SUCCESS",
                    i == 0 ? "00000000-0000-0000-0000-000000000000" : null,
                    Timestamp.from(sevenDaysAgo.minusSeconds(3_600L + i))});
        }
        Set<String> preserved = new HashSet<>();
        for (String bad : new String[]{LEGACY, "wb2-123", "wb2-CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC",
                "WB2-dddddddddddddddddddddddddddddddd", "wb2-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeg"}) {
            assertTrue(preserved.add(bad));
            rows.add(new Object[]{bad, 701L, "FAILED", "synthetic invalid marker", oldest});
        }
        rows.add(new Object[]{RECENT, 701L, "SUCCESS", null, Timestamp.from(sevenDaysAgo.plusSeconds(3_600L))});
        rows.add(new Object[]{NO_TIME, 702L, "SUCCESS", null, null});
        assertTrue(preserved.add(RECENT));
        assertTrue(preserved.add(NO_TIME));
        jdbc.batchUpdate(INSERT, rows);
        for (String action : new String[]{"WORKBENCH_SQL_EXECUTE", "UNRELATED"}) {
            assertEquals(1, jdbc.update("INSERT INTO t_operation_log (user_id,action,target,detail,create_time) "
                    + "VALUES (701,?,'datasource:28',?,?)", action,
                    "wb2:correlationId=00000000-0000-0000-0000-000000000000, status=FAILED", oldest));
        }
        return preserved;
    }

    private static SqlSession auditSession(SingleConnectionDataSource local) throws Exception {
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(local);
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(config);
        SqlSessionFactory factory = bean.getObject();
        factory.getConfiguration().addMapper(OperationLogMapper.class);
        return factory.openSession(true);
    }

    private static SqlWorkbenchService service(ManagementDatabasePlatform platform, JdbcTemplate jdbc,
                                               OperationLogMapper audit, RuntimeExecutionGate gate) {
        SqlWorkbenchService service = new SqlWorkbenchService(null, null, jdbc, audit);
        ReflectionTestUtils.setField(service, "executionGate", gate);
        ReflectionTestUtils.setField(service, "managementPlatform", platform);
        return service;
    }

    private static void checkReadScope(SqlWorkbenchService service) throws Exception {
        Map<String, Object> own = service.listHistory(701L, 28L, 1, 10);
        assertEquals(7, own.get("retentionDays"));
        assertEquals(1L, own.get("total"));
        List<?> records = (List<?>) own.get("records");
        assertEquals(1, records.size());
        assertEquals(RECENT, ((Map<?, ?>) records.get(0)).get("id"));
        Map<String, Object> other = service.listHistory(702L, 28L, 1, 10);
        assertEquals(0L, other.get("total"));
        assertTrue(((List<?>) other.get("records")).isEmpty());
        RuntimeException denied = assertThrows(RuntimeException.class, () -> service.listHistory(null, 28L, 1, 10));
        assertEquals(403, denied.getClass().getField("code").getInt(denied));
        assertEquals(0L, counter(service, "getAuditFailureCount"));
    }

    private static void checkHistory(JdbcTemplate jdbc, Set<String> expected) {
        List<String> ids = jdbc.queryForList("SELECT id FROM sql_query_history", String.class);
        assertEquals(expected.size(), ids.size());
        assertEquals(expected, new HashSet<>(ids));
    }

    private static List<Map<String, Object>> auditRows(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT * FROM t_operation_log ORDER BY id");
    }

    // Keep the isolated test source compilable before the workbench branch is integrated.
    // Missing public methods fail the test; no replacement SQL or fallback engine is used.
    private static void sweep(SqlWorkbenchService service, long backlogSweeps) throws Exception {
        SqlWorkbenchService.class.getMethod("expireWorkbenchRecords").invoke(service);
        assertEquals(0L, counter(service, "getHistoryFailureCount"), "Expiry errors must not be swallowed");
        assertEquals(0L, counter(service, "getAuditFailureCount"));
        assertEquals(backlogSweeps, counter(service, "getHistoryBackloggedSweepCount"));
    }

    private static long counter(SqlWorkbenchService service, String method) throws Exception {
        return ((Number) SqlWorkbenchService.class.getMethod(method).invoke(service)).longValue();
    }
}
