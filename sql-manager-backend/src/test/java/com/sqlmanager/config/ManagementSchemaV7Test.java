package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EXP-15A: the staged management initializer must run the v7 owner preflight before any schema DDL,
 * backfill the initial OWNER rows, verify the v7 invariants and only then advance the ledger marker.
 *
 * <p>Every negative case below has to fail for its own reason; a green suite means the gate really
 * refused, not that the fixture never reached it.
 */
class ManagementSchemaV7Test {

    @Test
    void freshDatabaseRunsEnabledAdditiveV8ToV13MigrationsAfterRecordingVersionSeven() throws Exception {
        JdbcDataSource dataSource = database();
        runInitializer(dataSource, true, true, true, true, true, true);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(13, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        assertEquals(1, tableCount(jdbc, "T_ETL_RECONCILE_REPORT"));
        assertEquals(1, tableCount(jdbc, "T_ETL_REPLAY_RECEIPT"));
    }

    @Test
    void freshDatabaseWithAdditiveMigrationsDisabledRemainsAtVersionSeven() throws Exception {
        JdbcDataSource dataSource = database();
        runInitializer(dataSource, true, false, false, false, false, false);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class));
        assertEquals(0, tableCount(jdbc, "T_ETL_RECONCILE_REPORT"));
        assertEquals(0, tableCount(jdbc, "T_ETL_REPLAY_RECEIPT"));
    }

    @Test
    void freshDatabaseCreatesMemberTableAndRecordsVersionSeven() throws Exception {
        JdbcDataSource dataSource = database();
        runInitializer(dataSource, true);

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(7, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, tableCount(jdbc, "T_PROJECT_MEMBER"));
        assertEquals(1, tableCount(jdbc, "T_PROJECT_MEMBER_REQUEST"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING_USER", "DELETED_USER", "DISABLED_USER"})
    void everyInvalidOwnerVariantStopsBeforeTheMemberDdl(String variant) {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v6Schema(dataSource);
        jdbc.execute("DROP TABLE t_project_member");
        if (!"MISSING_USER".equals(variant)) {
            int deleted = "DELETED_USER".equals(variant) ? 1 : 0;
            int status = "DISABLED_USER".equals(variant) ? 0 : 1;
            jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                    + " VALUES(99,'owner-" + variant.toLowerCase() + "','x','owner','VIEWER',?,?)", status, deleted);
        }
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'bad',1,2,99,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");

        assertThrows(IllegalStateException.class, () -> runInitializer(dataSource, true), variant);

        assertEquals(0, tableCount(jdbc, "T_PROJECT_MEMBER"), "member DDL must not run before the owner preflight");
        assertEquals(6, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void validV6BackfillsEveryProjectIncludingSoftDeletedAndAdvancesMarkerLast() throws Exception {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v6Schema(dataSource);
        jdbc.execute("DROP TABLE t_project_member");
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(21,'owner-one','x','one','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(22,'owner-two','x','two','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'active',1,2,21,TIMESTAMP '2026-01-02 03:04:05',TIMESTAMP '2026-02-03 04:05:06',0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(2,'archived',1,2,22,TIMESTAMP '2026-03-04 05:06:07',TIMESTAMP '2026-04-05 06:07:08',1)");

        runInitializer(dataSource, true);

        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member WHERE role='OWNER' AND revision=1 AND deleted=0", Integer.class));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member WHERE create_by=user_id AND update_by=user_id", Integer.class));
        // Audit fields are inherited byte-exactly from the project row, including the archived project.
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member m JOIN t_migration_project p ON p.id=m.project_id"
                        + " WHERE m.create_by=p.create_by AND m.update_by=p.create_by"
                        + " AND m.create_time=p.create_time AND m.update_time=p.update_time", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member WHERE project_id=2 AND deleted=0", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT deleted FROM t_migration_project WHERE id=2", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member", Integer.class));
    }

    @Test
    void conflictingActiveMemberRowStopsTheUpgrade() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v6Schema(dataSource);
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(21,'owner-one','x','one','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'active',1,2,21,TIMESTAMP '2026-01-02 03:04:05',TIMESTAMP '2026-02-03 04:05:06',0)");
        jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted)"
                + " VALUES(1,21,'EDITOR',1,21,21,TIMESTAMP '2026-01-02 03:04:05',TIMESTAMP '2026-02-03 04:05:06',0)");

        assertThrows(IllegalStateException.class, () -> runInitializer(dataSource, true));

        assertEquals(6, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member", Integer.class));
    }

    @Test
    void midBackfillFailureRollsBackEveryMemberRowAndKeepsVersionSix() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v6Schema(dataSource);
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(21,'owner-one','x','one','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(22,'owner-two','x','two','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'first',1,2,21,TIMESTAMP '2026-01-02 03:04:05',TIMESTAMP '2026-02-03 04:05:06',0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(2,'second',1,2,22,TIMESTAMP '2026-03-04 05:06:07',TIMESTAMP '2026-04-05 06:07:08',0)");
        // Fails only on the second row: proves the backfill is one transaction, not row-by-row commits.
        jdbc.execute("ALTER TABLE t_project_member ADD CONSTRAINT ck_v7_test_fail CHECK (project_id <> 2)");
        ManagementSchemaManager schemaManager = manager(dataSource);
        schemaManager.prepareSqlInitialization();

        assertThrows(IllegalStateException.class, schemaManager::validateAndRecord);

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member", Integer.class),
                "a failed backfill must not leave the first project's owner behind");
        assertEquals(6, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void unversionedLegacySchemaBackfillsOwnersBeforeRecordingSeven() throws Exception {
        JdbcDataSource dataSource = database();
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP TABLE IF EXISTS t_management_schema_version");
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(31,'legacy-owner','x','legacy','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'legacy',1,2,31,TIMESTAMP '2025-05-06 07:08:09',TIMESTAMP '2025-06-07 08:09:10',0)");

        runInitializer(dataSource, true);

        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member"
                + " WHERE project_id=1 AND user_id=31 AND role='OWNER' AND deleted=0", Integer.class),
                "an adopted legacy project must not be recorded as version 7 without its owner row");
    }

    @Test
    void missingMemberIndexRefusesStartup() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v7Database(dataSource);
        jdbc.execute("DROP INDEX idx_project_member_active");

        assertThrows(IllegalStateException.class, () -> manager(dataSource).prepareSqlInitialization());

        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void missingMemberCheckConstraintRefusesStartup() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v7Database(dataSource);
        jdbc.execute("ALTER TABLE t_project_member DROP CONSTRAINT ck_project_member_role");

        assertThrows(IllegalStateException.class, () -> manager(dataSource).prepareSqlInitialization());
    }

    @Test
    void nullableMemberUserColumnRefusesStartup() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v7Database(dataSource);
        jdbc.execute("ALTER TABLE t_project_member ALTER COLUMN user_id SET NULL");

        assertThrows(IllegalStateException.class, () -> manager(dataSource).prepareSqlInitialization());
    }

    @Test
    void projectWithoutAnActiveOwnerRefusesStartup() {
        JdbcDataSource dataSource = database();
        JdbcTemplate jdbc = v7Database(dataSource);
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(41,'orphan-owner','x','orphan','VIEWER',1,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'unowned',1,2,41,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");

        assertThrows(IllegalStateException.class, () -> manager(dataSource).prepareSqlInitialization(),
                "version 7 with an unowned project must refuse startup instead of running silently");

        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void casRefusalLeavesTheLedgerUnchanged() throws Exception {
        JdbcDataSource dataSource = database();
        v7Database(dataSource);
        try (Connection connection = dataSource.getConnection()) {
            assertFalse(manager(dataSource).compareAndSetVersion(connection, 6),
                    "a stale expected version must report refusal, not overwrite the ledger");
        }
        assertEquals(7, new JdbcTemplate(dataSource)
                .queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void schemaLocationOverrideIsRejectedBeforeAnyScriptRuns() throws Exception {
        JdbcDataSource dataSource = database();
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        ManagementDatabaseConfiguration configuration = new ManagementDatabaseConfiguration();
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard = guardFor(dataSource, gate);
        assertThrows(IllegalStateException.class, () -> configuration.managementDatabaseScriptInitializer(
                dataSource, properties, ManagementDatabasePlatform.H2,
                guard, new ManagementSchemaManager(dataSource, gate, true), gate,
                "classpath:sql/custom-schema.sql", ""));
    }

    @Test
    void bootStandardSchemaLocationOverrideIsRejectedBeforeAnyScriptRuns() throws Exception {
        JdbcDataSource dataSource = database();
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        properties.setSchemaLocations(Collections.singletonList("classpath:sql/custom-schema.sql"));
        ManagementDatabaseConfiguration configuration = new ManagementDatabaseConfiguration();
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard = guardFor(dataSource, gate);
        assertThrows(IllegalStateException.class, () -> configuration.managementDatabaseScriptInitializer(
                dataSource, properties, ManagementDatabasePlatform.H2,
                guard, new ManagementSchemaManager(dataSource, gate, true), gate, "", ""));
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    private static void runInitializer(JdbcDataSource dataSource, boolean migrationEnabled) throws Exception {
        runInitializer(dataSource, migrationEnabled, false, false, false, false, false);
    }

    private static void runInitializer(JdbcDataSource dataSource, boolean migrationEnabled,
                                      boolean v8, boolean v9, boolean v10, boolean v11, boolean v12And13) throws Exception {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementInstanceGuard guard = guardFor(dataSource, gate)) {
            SqlDataSourceScriptDatabaseInitializer initializer = initializer(dataSource, guard, gate,
                    new ManagementSchemaManager(dataSource, gate, migrationEnabled), v8, v9, v10, v11, v12And13, v12And13);
            assertTrue(initializer.initializeDatabase());
        }
    }

    private static ManagementSchemaManager manager(JdbcDataSource dataSource) {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        gate.confirmOwnership();
        return new ManagementSchemaManager(dataSource, gate, true);
    }

    private static SqlDataSourceScriptDatabaseInitializer initializer(JdbcDataSource dataSource,
            ManagementInstanceGuard guard, RuntimeExecutionGate gate, ManagementSchemaManager manager) {
        return initializer(dataSource, guard, gate, manager, false, false, false, false, false, false);
    }

    private static SqlDataSourceScriptDatabaseInitializer initializer(JdbcDataSource dataSource,
            ManagementInstanceGuard guard, RuntimeExecutionGate gate, ManagementSchemaManager manager,
            boolean v8, boolean v9, boolean v10, boolean v11, boolean v12, boolean v13) {
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        SqlDataSourceScriptDatabaseInitializer initializer = new ManagementDatabaseConfiguration()
                .managementDatabaseScriptInitializer(dataSource, properties, ManagementDatabasePlatform.H2,
                        guard, manager, gate, "", "", v8, v9, v10, v11, v12, v13);
        initializer.setResourceLoader(new DefaultResourceLoader());
        return initializer;
    }

    private static ManagementInstanceGuard guardFor(JdbcDataSource dataSource, RuntimeExecutionGate gate) throws Exception {
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", dataSource.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "v7 test fixture", "isolated single-process H2 fixture");
        }
        return new ManagementInstanceGuard(gate, () -> ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", dataSource.getURL(), null, null, 2000), 1000);
    }

    /** A complete current schema script plus a version-6 ledger row. */
    private static JdbcTemplate v6Schema(JdbcDataSource dataSource) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,"
                + "schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',6,6,CURRENT_TIMESTAMP)");
        return jdbc;
    }

    /** A verified version-7 database produced by the real initializer. */
    private static JdbcTemplate v7Database(JdbcDataSource dataSource) {
        try {
            runInitializer(dataSource, true);
        } catch (Exception failure) {
            throw new IllegalStateException("v7 fixture initialisation failed", failure);
        }
        return new JdbcTemplate(dataSource);
    }

    private static JdbcDataSource database() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v7-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    private static int tableCount(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='" + table + "'", Integer.class);
    }
}
