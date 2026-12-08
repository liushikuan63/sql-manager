package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** Actual H2 metadata/preflight checks; no reject observations are synthesized during migration. */
class ManagementSchemaV6Test {
    static final String TABLE = "t_etl_run_reject";

    @Test void freshSchemaAddsSeparateRejectStorageAndRecordsSixWithoutBackfill() {
        JdbcDataSource ds = ManagementSchemaV5Test.database();
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, false);
        manager.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds); manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        assertTrue(table(jdbc), "schema6 must create independent reject observation storage");
        assertEquals(6, version(jdbc));
        assertEquals(6, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE, Integer.class));
        ManagementSchemaV5Test.manager(ds, false).prepareSqlInitialization();
    }

    @Test void versionFiveRequiresExplicitUpgradeAndPreservesBothHistoricalJsonBytes() {
        JdbcDataSource ds = versionFive(); JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO t_etl_run_result VALUES('historical',7,?,'{ \"readRows\" : 0 }',CURRENT_TIMESTAMP)", hash());
        jdbc.update("INSERT INTO t_etl_run_diagnostics VALUES('historical',7,?,'{ \"version\" : 1 }',CURRENT_TIMESTAMP)", hash());
        Object summary = jdbc.queryForList("SELECT * FROM t_etl_run_result");
        Object diagnostics = jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics");
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, false).prepareSqlInitialization());
        assertFalse(table(jdbc)); assertEquals(5, version(jdbc));
        ManagementSchemaManager first = ManagementSchemaV5Test.manager(ds, true);
        first.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds);
        assertTrue(table(jdbc)); assertEquals(5, version(jdbc));
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, false).prepareSqlInitialization());
        ManagementSchemaManager resumed = ManagementSchemaV5Test.manager(ds, true);
        resumed.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds); resumed.validateAndRecord();
        assertEquals(6, version(jdbc)); assertEquals(summary, jdbc.queryForList("SELECT * FROM t_etl_run_result"));
        assertEquals(diagnostics, jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE, Integer.class));
        ManagementSchemaManager reopened = ManagementSchemaV5Test.manager(ds, false);
        reopened.prepareSqlInitialization(); reopened.validateAndRecord();
        assertEquals(summary, jdbc.queryForList("SELECT * FROM t_etl_run_result"));
        assertEquals(diagnostics, jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics"));
    }

    @Test void versionFiveCannotRepairMissingOldTablesOrMalformedNewStorage() {
        for (String damage : new String[]{"DROP TABLE t_etl_run_diagnostics", "DROP TABLE t_etl_run_result",
                "DROP TABLE t_migration_task_phase", "DROP TABLE t_migration_creation", "DROP TABLE t_validation_repair",
                "ALTER TABLE t_etl_run ALTER COLUMN execution_generation DROP NOT NULL"}) {
            JdbcDataSource ds = versionFive(); JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute(damage);
            assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, true).prepareSqlInitialization());
            assertEquals(5, version(jdbc)); assertFalse(table(jdbc));
        }
        for (String ddl : new String[]{"CREATE TABLE t_etl_run_reject(id VARCHAR(36) PRIMARY KEY)",
                rejectDdl("VARCHAR(63)", "TEXT", "NOT NULL", "PRIMARY KEY"),
                rejectDdl("BIGINT", "TEXT", "NOT NULL", "PRIMARY KEY"),
                rejectDdl("VARCHAR(64)", "TEXT", "NOT NULL", "PRIMARY KEY").replace("plan_hash VARCHAR(64) NOT NULL","plan_hash VARCHAR(64)"),
                rejectDdl("VARCHAR(64)", "VARCHAR(100)", "NOT NULL", "PRIMARY KEY"),
                rejectDdl("VARCHAR(64)", "TEXT", "", "PRIMARY KEY"),
                rejectDdl("VARCHAR(64)", "TEXT", "NOT NULL", "NOT NULL")}) {
            JdbcDataSource ds = versionFive(); JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute(ddl);
            assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, true).prepareSqlInitialization());
            assertEquals(5, version(jdbc));
        }
    }

    @Test void postDdlValidationOrLedgerDriftNeverAdvancesFive() {
        JdbcDataSource ds = versionFive(); JdbcTemplate jdbc = new JdbcTemplate(ds);
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, true);
        manager.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds);
        jdbc.execute("ALTER TABLE t_etl_run_reject ALTER COLUMN plan_hash DROP NOT NULL");
        assertThrows(IllegalStateException.class, manager::validateAndRecord); assertEquals(5, version(jdbc));
        jdbc.execute("ALTER TABLE t_etl_run_reject ALTER COLUMN plan_hash SET NOT NULL");
        jdbc.update("UPDATE t_management_schema_version SET schema_version=4,minimum_runtime_version=4");
        assertThrows(IllegalStateException.class, manager::validateAndRecord); assertEquals(4, version(jdbc));
    }

    @Test void currentMissingRejectAndFutureMarkersFailBeforeRepair() {
        JdbcDataSource malformed = versionFive(); JdbcTemplate malformedJdbc = new JdbcTemplate(malformed);
        malformedJdbc.execute(rejectDdl("VARCHAR(63)","TEXT","NOT NULL","PRIMARY KEY"));
        malformedJdbc.update("UPDATE t_management_schema_version SET schema_version=6,minimum_runtime_version=6");
        assertThrows(IllegalStateException.class,() -> ManagementSchemaV5Test.manager(malformed,true).prepareSqlInitialization());
        assertEquals(6,version(malformedJdbc));
        JdbcDataSource ds = versionFive(); JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.update("UPDATE t_management_schema_version SET schema_version=6,minimum_runtime_version=6");
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, true).prepareSqlInitialization());
        assertFalse(table(jdbc)); assertEquals(6, version(jdbc));
        jdbc.update("UPDATE t_management_schema_version SET schema_version=7,minimum_runtime_version=7");
        assertThrows(IllegalStateException.class, () -> ManagementSchemaV5Test.manager(ds, true).prepareSqlInitialization());
        assertFalse(table(jdbc)); assertEquals(7, version(jdbc));
    }

    static JdbcDataSource versionFive() {
        JdbcDataSource ds = ManagementSchemaV5Test.database(); ManagementSchemaV5Test.script(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds); jdbc.execute("DROP TABLE IF EXISTS " + TABLE);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',5,5,CURRENT_TIMESTAMP)"); return ds;
    }
    static boolean table(JdbcTemplate jdbc) { return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='PUBLIC' AND table_name='T_ETL_RUN_REJECT'", Integer.class) == 1; }
    static int version(JdbcTemplate jdbc) { return jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class); }
    static String hash() { char[] text = new char[64]; java.util.Arrays.fill(text, 'a'); return new String(text); }
    private static String rejectDdl(String plan, String observation, String generationNullability, String key) {
        return "CREATE TABLE t_etl_run_reject(id VARCHAR(36) " + key + ",execution_generation BIGINT " + generationNullability
                + ",snapshot_hash VARCHAR(64) NOT NULL,plan_hash " + plan + " NOT NULL,observation_json " + observation
                + " NOT NULL,create_time TIMESTAMP NOT NULL)";
    }
}
