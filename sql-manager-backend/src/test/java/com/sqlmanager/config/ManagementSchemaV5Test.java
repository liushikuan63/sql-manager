package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ManagementSchemaV5Test {
    @Test void freshSchemaRecordsCurrentAndDoesNotInventHistoricalObservations() {
        JdbcDataSource ds = database(); ManagementSchemaManager manager = manager(ds, false);
        manager.prepareSqlInitialization(); script(ds); manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics", Integer.class));
        manager(ds, false).prepareSqlInitialization();
    }

    @Test void versionFourUpgradeIsExplicitPreservesSummaryBytesAndCanResumeBeforeLedgerAdvance() {
        JdbcDataSource ds = versionFour(); JdbcTemplate jdbc = new JdbcTemplate(ds);
        String summary = "{\"status\":\"FAILED\",\"code\":\"INVALID_VALUE\",\"targetState\":\"NOT_STARTED\",\"readRows\":0,\"batchedRows\":0,\"valueBytes\":0,\"elapsedMillis\":0}";
        jdbc.update("INSERT INTO t_etl_run_result VALUES('historical',7,?, ?,CURRENT_TIMESTAMP)", repeat('a',64), summary);
        Object before = jdbc.queryForList("SELECT * FROM t_etl_run_result");
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        assertFalse(table(ds)); assertEquals(4, version(jdbc));
        ManagementSchemaManager first = manager(ds, true); first.prepareSqlInitialization(); script(ds);
        assertTrue(table(ds)); assertEquals(4, version(jdbc));
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        ManagementSchemaManager resumed = manager(ds, true); resumed.prepareSqlInitialization(); script(ds); resumed.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, version(jdbc)); assertEquals(before, jdbc.queryForList("SELECT * FROM t_etl_run_result"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics", Integer.class));
        ManagementSchemaManager reopened = manager(ds, false); reopened.prepareSqlInitialization(); reopened.validateAndRecord();
        assertEquals(before, jdbc.queryForList("SELECT * FROM t_etl_run_result"));
    }

    @Test void existingMalformedDiagnosticsNeverCountAsAnAbsentNewTable() {
        for (String ddl : new String[]{"CREATE TABLE t_etl_run_diagnostics(id VARCHAR(36) PRIMARY KEY)",
                "CREATE TABLE t_etl_run_diagnostics(id VARCHAR(36) NOT NULL,execution_generation BIGINT NOT NULL,snapshot_hash VARCHAR(64) NOT NULL,diagnostics_json TEXT NOT NULL,create_time TIMESTAMP NOT NULL)",
                "CREATE TABLE t_etl_run_diagnostics(id VARCHAR(36) PRIMARY KEY,execution_generation BIGINT,snapshot_hash VARCHAR(64) NOT NULL,diagnostics_json TEXT NOT NULL,create_time TIMESTAMP NOT NULL)",
                "CREATE TABLE t_etl_run_diagnostics(id VARCHAR(36) PRIMARY KEY,execution_generation BIGINT NOT NULL,snapshot_hash VARCHAR(64) NOT NULL,diagnostics_json VARCHAR(100) NOT NULL,create_time TIMESTAMP NOT NULL)"}) {
            JdbcDataSource ds = versionFour(); JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute(ddl);
            assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
            assertEquals(4, version(jdbc));
        }
    }

    @Test void versionFourMayNotRepairMissingOrCorruptOldContracts() {
        for (String ddl : new String[]{"DROP TABLE t_etl_run_result", "DROP TABLE t_migration_task_phase",
                "DROP TABLE t_migration_creation", "DROP TABLE t_validation_repair",
                "ALTER TABLE t_etl_run ALTER COLUMN execution_generation DROP NOT NULL"}) {
            JdbcDataSource ds = versionFour(); JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute(ddl);
            assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
            assertFalse(table(ds)); assertEquals(4, version(jdbc));
        }
    }

    @Test void finalValidationFailureOrLedgerDriftCannotAdvanceVersion() {
        JdbcDataSource ds = versionFour(); JdbcTemplate jdbc = new JdbcTemplate(ds);
        ManagementSchemaManager manager = manager(ds, true); manager.prepareSqlInitialization(); script(ds);
        jdbc.execute("ALTER TABLE t_etl_run_diagnostics ALTER COLUMN diagnostics_json DROP NOT NULL");
        assertThrows(IllegalStateException.class, manager::validateAndRecord); assertEquals(4, version(jdbc));
        jdbc.execute("ALTER TABLE t_etl_run_diagnostics ALTER COLUMN diagnostics_json SET NOT NULL");
        jdbc.update("UPDATE t_management_schema_version SET schema_version=3,minimum_runtime_version=3");
        assertThrows(IllegalStateException.class, manager::validateAndRecord); assertEquals(3, version(jdbc));
    }

    @Test void currentMissingDiagnosticsAndFutureVersionRefuseBeforeAnyDdl() {
        JdbcDataSource ds = database(); ManagementSchemaManager manager = manager(ds, false);
        manager.prepareSqlInitialization(); script(ds); manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute("DROP TABLE t_etl_run_diagnostics");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(table(ds)); assertEquals(ManagementSchemaManager.CURRENT_VERSION, version(jdbc));
        jdbc.update("UPDATE t_management_schema_version SET schema_version=?,minimum_runtime_version=?",
                ManagementSchemaManager.CURRENT_VERSION + 1, ManagementSchemaManager.CURRENT_VERSION + 1);
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(table(ds)); assertEquals(ManagementSchemaManager.CURRENT_VERSION + 1, version(jdbc));
    }

    static JdbcDataSource versionFour() {
        JdbcDataSource ds = database(); script(ds); JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP TABLE t_etl_run_diagnostics");
        jdbc.execute("DROP TABLE t_etl_run_reject");
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',4,4,CURRENT_TIMESTAMP)"); return ds;
    }
    static JdbcDataSource database() { JdbcDataSource ds = new JdbcDataSource(); ds.setURL("jdbc:h2:mem:diagnostics-schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"); return ds; }
    static void script(JdbcDataSource ds) { new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds); }
    static ManagementSchemaManager manager(JdbcDataSource ds, boolean enabled) { return new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), enabled); }
    private static int version(JdbcTemplate jdbc) { return jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class); }
    private static boolean table(JdbcDataSource ds) { return new JdbcTemplate(ds).queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='PUBLIC' AND table_name='T_ETL_RUN_DIAGNOSTICS'", Integer.class) == 1; }
    private static String repeat(char c, int count) { char[] chars = new char[count]; java.util.Arrays.fill(chars,c); return new String(chars); }
}
