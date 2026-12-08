package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ManagementSchemaV2Test {
    private static final String[] ETL_TABLES = {"t_etl_run_reject", "t_etl_run_diagnostics", "t_etl_run_result", "t_etl_target_lock", "t_etl_request", "t_etl_step_run",
            "t_etl_run", "t_etl_flow_version", "t_etl_flow"};

    @Test
    void freshInstallRecordsCurrentVersionOnlyAfterCompleteValidation() {
        JdbcDataSource ds = database();
        ManagementSchemaManager manager = manager(ds, false);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        for (String table : ETL_TABLES) {
            assertEquals(0, jdbc(ds).queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        manager(ds, false).prepareSqlInitialization();
    }

    @Test
    void explicitVersionTwoUpgradeCreatesOnlyTheNewResultTableAtBootBoundary() {
        JdbcDataSource ds = versionTwoWithoutResult();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        assertFalse(tableExists(ds, "t_etl_run_result"));
        script(ds);
        manager.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertTrue(tableExists(ds, "t_etl_run_result"));
    }

    @Test
    void versionTwoMissingLegacyTableCannotBeRepaired() {
        JdbcDataSource ds = versionTwoWithoutResult();
        jdbc(ds).execute("DROP TABLE t_etl_flow");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(tableExists(ds, "t_etl_flow"));
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionTwoMalformedResultTableIsNotTreatedAsAbsent() {
        JdbcDataSource ds = versionTwoWithoutResult();
        jdbc(ds).execute("CREATE TABLE t_etl_run_result (id VARCHAR(36) PRIMARY KEY)");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionTwoRequiresExplicitUpgradeWithoutCreatingResultOrAdvancingLedger() {
        JdbcDataSource ds = versionTwoWithoutResult();
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        assertFalse(tableExists(ds, "t_etl_run_result"));
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(2, jdbc(ds).queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionTwoUpgradePreservesExistingRowsAndRecordsMinimumRuntime() {
        JdbcDataSource ds = versionTwoWithoutResult();
        JdbcTemplate jdbc = jdbc(ds);
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES(91,'preserve-v2-account','synthetic-hash')");
        jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,execution_generation,last_pk_value,failure_code,failure_args) VALUES(92,1,'s','a','d','b',37,'checkpoint-v2','task.commitOutcomeUnknown','[\"intent-v2\"]')");
        jdbc.update("INSERT INTO t_migration_shard_ckpt(task_id,shard_no,status,last_pk_value) VALUES(92,0,3,'intent-v2')");
        Object users = jdbc.queryForList("SELECT * FROM t_sys_user ORDER BY id");
        Object tasks = jdbc.queryForList("SELECT * FROM t_migration_task ORDER BY id");
        Object checkpoints = jdbc.queryForList("SELECT * FROM t_migration_shard_ckpt ORDER BY task_id,shard_no");
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        assertEquals(users, jdbc.queryForList("SELECT * FROM t_sys_user ORDER BY id"));
        assertEquals(tasks, jdbc.queryForList("SELECT * FROM t_migration_task ORDER BY id"));
        assertEquals(checkpoints, jdbc.queryForList("SELECT * FROM t_migration_shard_ckpt ORDER BY task_id,shard_no"));
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class));
    }

    @Test
    void versionTwoPrecreatedResultRequiresExplicitReentryAndCompleteValidation() {
        JdbcDataSource ds = versionTwoWithoutResult();
        ManagementSchemaManager first = manager(ds, true);
        first.prepareSqlInitialization();
        script(ds);
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        ManagementSchemaManager resumed = manager(ds, true);
        resumed.prepareSqlInitialization();
        script(ds);
        resumed.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionTwoOldColumnCorruptionIsRefusedBeforeDdl() {
        JdbcDataSource ds = versionTwoWithoutResult();
        jdbc(ds).execute("ALTER TABLE t_etl_run ALTER COLUMN execution_generation DROP NOT NULL");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(tableExists(ds, "t_etl_run_result"));
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionTwoFinalResultValidationFailureDoesNotAdvanceLedger() {
        JdbcDataSource ds = versionTwoWithoutResult();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("ALTER TABLE t_etl_run_result ALTER COLUMN summary_json DROP NOT NULL");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        assertEquals(2, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(2, jdbc(ds).queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionOneRequiresExplicitUpgradeWithoutSideEffects() {
        JdbcDataSource ds = versionOne();
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        assertEquals(1, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertFalse(tableExists(ds, "t_etl_flow"));
    }

    @Test
    void explicitVersionOneUpgradePreservesIntentAccountsAndCheckpoints() {
        JdbcDataSource ds = versionOne();
        JdbcTemplate jdbc = jdbc(ds);
        jdbc.update("INSERT INTO t_sys_user(id,username,password) VALUES(91,'preserve-account','not-a-real-hash')");
        jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,execution_generation,last_pk_value,failure_code,failure_args) VALUES(92,1,'s','a','d','b',37,'checkpoint-9','task.commitOutcomeUnknown','[\"intent\"]')");
        jdbc.update("INSERT INTO t_migration_shard_ckpt(task_id,shard_no,status,last_pk_value) VALUES(92,0,3,'intent-pk')");
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals("not-a-real-hash", jdbc.queryForObject("SELECT password FROM t_sys_user WHERE id=91", String.class));
        assertEquals(37L, jdbc.queryForObject("SELECT execution_generation FROM t_migration_task WHERE id=92", Long.class));
        assertEquals("checkpoint-9", jdbc.queryForObject("SELECT last_pk_value FROM t_migration_task WHERE id=92", String.class));
        assertEquals("task.commitOutcomeUnknown", jdbc.queryForObject("SELECT failure_code FROM t_migration_task WHERE id=92", String.class));
        assertEquals("[\"intent\"]", jdbc.queryForObject("SELECT failure_args FROM t_migration_task WHERE id=92", String.class));
        assertEquals(3, jdbc.queryForObject("SELECT status FROM t_migration_shard_ckpt WHERE task_id=92", Integer.class));
    }

    @Test
    void interruptedTableCreationCanResumeButNeverImplicitly() {
        JdbcDataSource ds = versionOne();
        manager(ds, true).prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("DROP TABLE t_etl_target_lock");
        jdbc(ds).execute("DROP TABLE t_etl_request");
        jdbc(ds).execute("DROP TABLE t_etl_step_run");
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        ManagementSchemaManager resumed = manager(ds, true);
        resumed.prepareSqlInitialization();
        script(ds);
        resumed.validateAndRecord();
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void versionOneCorruptionIsNotRepairedAsAnUpgrade() {
        JdbcDataSource ds = versionOne();
        jdbc(ds).execute("ALTER TABLE t_migration_task DROP COLUMN execution_generation");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(tableExists(ds, "t_etl_flow"));
    }

    @Test
    void missingRevisionUniquenessRefusesLedgerAdvance() {
        JdbcDataSource ds = versionOne();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("ALTER TABLE t_etl_flow_version DROP CONSTRAINT uk_etl_version_revision");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        assertEquals(1, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void nullableRequestFingerprintAndMissingTargetUniquenessAreRejected() {
        JdbcDataSource ds = versionOne();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("ALTER TABLE t_etl_request ALTER COLUMN request_hash DROP NOT NULL");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        jdbc(ds).execute("ALTER TABLE t_etl_request ALTER COLUMN request_hash SET NOT NULL");
        jdbc(ds).execute("ALTER TABLE t_etl_target_lock DROP CONSTRAINT uk_etl_target_key");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        assertEquals(1, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void eachIdentityConstraintAndPrimaryKeyIsActuallyRequired() {
        String[][] constraints = {{"t_etl_flow_version", "uk_etl_version_no"},
                {"t_etl_step_run", "uk_etl_step_node"}, {"t_etl_request", "uk_etl_request_key"}};
        for (String[] constraint : constraints) {
            JdbcDataSource ds = versionOne();
            ManagementSchemaManager manager = manager(ds, true);
            manager.prepareSqlInitialization();
            script(ds);
            jdbc(ds).execute("ALTER TABLE " + constraint[0] + " DROP CONSTRAINT " + constraint[1]);
            assertThrows(IllegalStateException.class, manager::validateAndRecord);
            assertEquals(1, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
            assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        }
        JdbcDataSource ds = versionOne();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("ALTER TABLE t_etl_run DROP PRIMARY KEY");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
    }

    @Test
    void queuedRunTimesMustRemainNullable() {
        JdbcDataSource ds = versionOne();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).execute("ALTER TABLE t_etl_run ALTER COLUMN start_time SET NOT NULL");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        assertEquals(1, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void currentVersionAlsoRefusesCorruptTablesWithoutRepairingThem() {
        JdbcDataSource ds = database();
        ManagementSchemaManager manager = manager(ds, false);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        jdbc(ds).execute("ALTER TABLE t_etl_flow ALTER COLUMN revision INT NOT NULL");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void futureVersionAndLedgerDriftRefuseWithoutOverwritingVersion() {
        JdbcDataSource ds = versionOne();
        jdbc(ds).update("UPDATE t_management_schema_version SET schema_version=?,minimum_runtime_version=?",
                ManagementSchemaManager.CURRENT_VERSION + 1, ManagementSchemaManager.CURRENT_VERSION + 1);
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertFalse(tableExists(ds, "t_etl_flow"));
        jdbc(ds).update("UPDATE t_management_schema_version SET schema_version=1,minimum_runtime_version=1");
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        jdbc(ds).update("UPDATE t_management_schema_version SET schema_version=0,minimum_runtime_version=0");
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        assertEquals(0, jdbc(ds).queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    private static JdbcDataSource versionTwoWithoutResult() {
        JdbcDataSource ds = database();
        script(ds);
        jdbc(ds).execute("DROP TABLE t_etl_run_result");
        jdbc(ds).execute("DROP TABLE t_etl_run_diagnostics");
        jdbc(ds).execute("DROP TABLE t_etl_run_reject");
        jdbc(ds).execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        jdbc(ds).update("INSERT INTO t_management_schema_version VALUES('management',2,2,CURRENT_TIMESTAMP)");
        return ds;
    }
    private static JdbcDataSource versionOne() {
        JdbcDataSource ds = database();
        script(ds);
        for (String table : ETL_TABLES) { jdbc(ds).execute("DROP TABLE IF EXISTS " + table); }
        jdbc(ds).execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        jdbc(ds).update("INSERT INTO t_management_schema_version VALUES('management',1,1,CURRENT_TIMESTAMP)");
        return ds;
    }
    private static JdbcDataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:etl-schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
    private static JdbcTemplate jdbc(JdbcDataSource ds) { return new JdbcTemplate(ds); }
    private static void script(JdbcDataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
    }
    private static boolean tableExists(JdbcDataSource ds, String table) {
        return jdbc(ds).queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='PUBLIC' AND table_name=?",
                Integer.class, table.toUpperCase(java.util.Locale.ROOT)) > 0;
    }
    private static ManagementSchemaManager manager(JdbcDataSource ds, boolean enabled) {
        return new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), enabled);
    }
}
