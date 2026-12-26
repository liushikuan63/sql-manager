package com.sqlmanager.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.ResultSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** One invocation per fresh dedicated PostgreSQL16/MySQL8 container; no production databases. */
class ManagementSchemaV6DatabaseIT {
    @Test void previousFiveResumesThroughSevenPreservesBothJsonAndOldBinaryRefusesUpgrade() throws Exception {
        String engine = System.getenv("ETL_REJECT_DB_ENGINE");
        assertTrue("postgresql".equals(engine) || "mysql".equals(engine));
        assertEquals("etl-reject-storage-01a25237-r1",System.getenv("ETL_REJECT_RUN_LABEL"));
        String url = System.getenv("ETL_METRICS_" + ("mysql".equals(engine)?"MYSQL":"PG") + "_URL");
        assertNotNull(url); assertTrue(url.matches("jdbc:" + engine + "://127\\.0\\.0\\.1:[0-9]{2,5}/metrics_test(?:\\?.*)?"));
        String credential = System.getenv("ETL_METRICS_DB_PASSWORD"); assertNotNull(credential);
        DriverManagerDataSource ds = new DriverManagerDataSource(url,"mysql".equals(engine)?"root":"metrics",credential);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        try (Connection connection = ds.getConnection(); ResultSet tables = connection.getMetaData().getTables(
                connection.getCatalog(),"mysql".equals(engine)?null:connection.getSchema(),"%",new String[]{"TABLE"})) {
            assertFalse(tables.next(),"Migration requires the launcher's fresh empty default namespace");
        }
        ManagementSchemaV5BinaryIT.script(ds,engine);
        try (URLClassLoader loader = ManagementSchemaV5BinaryIT.previousLoader()) {
            Class<?> previous = ManagementSchemaV5BinaryIT.previousClass(loader);
            Object old = previous.getConstructor(DataSource.class,RuntimeExecutionGate.class,boolean.class)
                    .newInstance(ds,mock(RuntimeExecutionGate.class),true);
            previous.getMethod("prepareSqlInitialization").invoke(old); previous.getMethod("validateAndRecord").invoke(old);
            assertEquals(5,version(jdbc)); assertFalse(rejectTable(ds,engine));
            String summary = "{ \"status\" : \"FAILED\", \"readRows\" : 0 }";
            String diagnostics = "{ \"version\" : 1, \"nodes\" : [], \"events\" : [], \"eventsTruncated\" : false }";
            jdbc.update("INSERT INTO t_etl_run_result VALUES('historical',7,?,?,CURRENT_TIMESTAMP)",ManagementSchemaV6Test.hash(),summary);
            jdbc.update("INSERT INTO t_etl_run_diagnostics VALUES('historical',7,?,?,CURRENT_TIMESTAMP)",ManagementSchemaV6Test.hash(),diagnostics);
            Object summaries = jdbc.queryForList("SELECT * FROM t_etl_run_result");
            Object diagnosticRows = jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics");
            assertThrows(IllegalStateException.class,() -> manager(ds,false).prepareSqlInitialization());
            jdbc.execute("ALTER TABLE t_etl_run_diagnostics RENAME TO t_etl_run_diagnostics_saved");
            assertThrows(IllegalStateException.class,() -> manager(ds,true).prepareSqlInitialization());
            assertEquals(5,version(jdbc)); assertFalse(rejectTable(ds,engine));
            jdbc.execute("ALTER TABLE t_etl_run_diagnostics_saved RENAME TO t_etl_run_diagnostics");
            jdbc.execute("CREATE TABLE t_etl_run_reject(id VARCHAR(36) PRIMARY KEY)");
            assertThrows(IllegalStateException.class,() -> manager(ds,true).prepareSqlInitialization());
            assertEquals(5,version(jdbc)); jdbc.execute("DROP TABLE t_etl_run_reject");
            ManagementSchemaManager first = manager(ds,true); first.prepareSqlInitialization(); script(ds,engine);
            assertEquals(5,version(jdbc)); assertTrue(rejectTable(ds,engine));
            assertThrows(IllegalStateException.class,() -> manager(ds,false).prepareSqlInitialization());
            ManagementSchemaManager resumed = manager(ds,true); resumed.prepareSqlInitialization(); script(ds,engine); resumed.validateAndRecord();
            // Resuming the v6 reject-table step also completes the v7 compatibility baseline.
            assertEquals(7, version(jdbc));
            assertEquals(7, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
            assertEquals(summaries,jdbc.queryForList("SELECT * FROM t_etl_run_result"));
            assertEquals(diagnosticRows,jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics"));
            assertEquals(summary,jdbc.queryForObject("SELECT summary_json FROM t_etl_run_result",String.class));
            assertEquals(diagnostics,jdbc.queryForObject("SELECT diagnostics_json FROM t_etl_run_diagnostics",String.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject",Integer.class));
            ManagementSchemaManager reopen = manager(ds,false); reopen.prepareSqlInitialization(); reopen.validateAndRecord();
            Object ledger = jdbc.queryForList("SELECT * FROM t_management_schema_version");
            Object columns = columns(jdbc,engine);
            InvocationTargetException refusal = assertThrows(InvocationTargetException.class,() -> previous.getMethod("prepareSqlInitialization").invoke(old));
            assertTrue(refusal.getCause() instanceof IllegalStateException);
            assertEquals(ledger,jdbc.queryForList("SELECT * FROM t_management_schema_version")); assertEquals(columns,columns(jdbc,engine));
            assertEquals(summaries,jdbc.queryForList("SELECT * FROM t_etl_run_result"));
            assertEquals(diagnosticRows,jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics"));
        }
    }
    private static Object columns(JdbcTemplate jdbc,String engine) {
        return jdbc.queryForList("SELECT table_name,column_name,data_type,is_nullable FROM information_schema.columns WHERE table_schema="
                + ("mysql".equals(engine)?"DATABASE()":"current_schema()") + " ORDER BY table_name,ordinal_position");
    }
    private static boolean rejectTable(DataSource ds,String engine) throws Exception {
        try (Connection connection = ds.getConnection(); ResultSet tables = connection.getMetaData().getTables(
                connection.getCatalog(),"mysql".equals(engine)?null:connection.getSchema(),"t_etl_run_reject",new String[]{"TABLE"})) { return tables.next(); }
    }
    private static ManagementSchemaManager manager(DataSource ds,boolean enabled) { return new ManagementSchemaManager(ds,mock(RuntimeExecutionGate.class),enabled); }
    private static void script(DataSource ds,String engine) { new ResourceDatabasePopulator(new ClassPathResource("sql/schema-" + engine + ".sql")).execute(ds); }
    private static int version(JdbcTemplate jdbc) { return jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version",Integer.class); }
}
