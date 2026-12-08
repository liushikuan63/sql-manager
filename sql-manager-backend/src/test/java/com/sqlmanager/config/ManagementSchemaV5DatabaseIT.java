package com.sqlmanager.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Explicit real-engine migration gate. The launcher owns two fresh local containers, never a user database. */
class ManagementSchemaV5DatabaseIT {
    @ParameterizedTest @ValueSource(strings = {"postgresql", "mysql"})
    void exactPreviousSchemaUpgradesAndResumesWithoutChangingLegacySummary(String engine) throws Exception {
        String url = System.getenv("ETL_METRICS_" + ("mysql".equals(engine) ? "MYSQL" : "PG") + "_URL");
        assertNotNull(url, "Dedicated local container required");
        assertTrue(url.matches("jdbc:" + engine + "://127\\.0\\.0\\.1:[0-9]{2,5}/metrics_test(?:\\?.*)?"));
        String credential = System.getenv("ETL_METRICS_DB_PASSWORD"); assertNotNull(credential);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, "mysql".equals(engine) ? "root" : "metrics", credential);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        try (Connection connection = ds.getConnection(); ResultSet tables = connection.getMetaData().getTables(
                connection.getCatalog(), "mysql".equals(engine) ? null : connection.getSchema(), "t_etl_%", new String[]{"TABLE"})) {
            assertFalse(tables.next(), "Fresh empty database required");
        }
        String oldScripts = System.getProperty("etl.previous.schema.scripts"); assertNotNull(oldScripts);
        new ResourceDatabasePopulator(new FileSystemResource(Paths.get(oldScripts,"schema-" + engine + ".sql").toFile())).execute(ds);
        try (URLClassLoader loader = ManagementSchemaV4BinaryIT.previousLoader()) {
            Class<?> previous = loader.loadClass("com.sqlmanager.config.ManagementSchemaManager");
            Object old = previous.getConstructor(DataSource.class,RuntimeExecutionGate.class,boolean.class)
                    .newInstance(ds,mock(RuntimeExecutionGate.class),true);
            previous.getMethod("prepareSqlInitialization").invoke(old); previous.getMethod("validateAndRecord").invoke(old);
            assertEquals(4,version(jdbc));
            String summary = "{\"status\":\"FAILED\",\"code\":\"INVALID_VALUE\",\"targetState\":\"NOT_STARTED\",\"readRows\":0,\"batchedRows\":0,\"valueBytes\":0,\"elapsedMillis\":0}";
            jdbc.update("INSERT INTO t_etl_run_result VALUES('historical',7,?,?,CURRENT_TIMESTAMP)",repeat('a',64),summary);
            Object before = jdbc.queryForList("SELECT * FROM t_etl_run_result");
            assertThrows(IllegalStateException.class,() -> manager(ds,false).prepareSqlInitialization());
            assertEquals(4,version(jdbc));
            jdbc.execute("CREATE TABLE t_etl_run_diagnostics(id VARCHAR(36) PRIMARY KEY)");
            assertThrows(IllegalStateException.class,() -> manager(ds,true).prepareSqlInitialization());
            assertEquals(4,version(jdbc)); jdbc.execute("DROP TABLE t_etl_run_diagnostics");
            ManagementSchemaManager first = manager(ds,true); first.prepareSqlInitialization(); script(ds,engine);
            assertEquals(4,version(jdbc));
            assertThrows(IllegalStateException.class,() -> manager(ds,false).prepareSqlInitialization());
            ManagementSchemaManager resumed = manager(ds,true); resumed.prepareSqlInitialization(); script(ds,engine); resumed.validateAndRecord();
            assertEquals(ManagementSchemaManager.CURRENT_VERSION,version(jdbc)); assertEquals(ManagementSchemaManager.CURRENT_VERSION,jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version",Integer.class));
            assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_result"));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics",Integer.class));
            assertEquals(summary,jdbc.queryForObject("SELECT summary_json FROM t_etl_run_result WHERE id='historical'",String.class));
            ManagementSchemaManager reopen = manager(ds,false); reopen.prepareSqlInitialization(); reopen.validateAndRecord();
            InvocationTargetException rejected = assertThrows(InvocationTargetException.class,() -> previous.getMethod("prepareSqlInitialization").invoke(old));
            assertTrue(rejected.getCause() instanceof IllegalStateException); assertEquals(ManagementSchemaManager.CURRENT_VERSION,version(jdbc));
            assertEquals(before,jdbc.queryForList("SELECT * FROM t_etl_run_result"));
        }
    }
    private static ManagementSchemaManager manager(DataSource ds, boolean enabled) { return new ManagementSchemaManager(ds,mock(RuntimeExecutionGate.class),enabled); }
    private static void script(DataSource ds,String engine) { new ResourceDatabasePopulator(new ClassPathResource("sql/schema-" + engine + ".sql")).execute(ds); }
    private static int version(JdbcTemplate jdbc) { return jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version",Integer.class); }
    private static String repeat(char c,int count) { char[] chars = new char[count]; java.util.Arrays.fill(chars,c); return new String(chars); }
}
