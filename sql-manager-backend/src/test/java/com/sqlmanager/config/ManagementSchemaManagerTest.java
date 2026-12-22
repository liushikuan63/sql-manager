package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagementSchemaManagerTest {
    private static JdbcDataSource schema8Runtime() {
        JdbcDataSource ds = Schema8CompatFixture.create();
        // The credential-only fixture needs an installed audit chain before a runtime restart.
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v8-h2.sql")).execute(ds);
        assertTrue(new ManagementSchemaV8Backfill(ds).initializeAuditChain().complete);
        return ds;
    }

    @Test
    void initializerStartsCompatibleRuntimeForSchemaEightWithoutRunningDdlOrDataScripts() throws Exception {
        JdbcDataSource ds = schema8Runtime();
        // Claim the independent single-process fixture guard before opening the initializer.
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard;
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "schema8 compat fixture", "isolated H2 fixture");
        }
        guard = new ManagementInstanceGuard(gate, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000), 1000);
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        ManagementSchemaManager manager = new ManagementSchemaManager(ds, gate, false, true);
        SqlDataSourceScriptDatabaseInitializer initializer = new ManagementDatabaseConfiguration()
                .managementDatabaseScriptInitializer(ds, properties, ManagementDatabasePlatform.H2,
                        guard, manager, gate, "", "");
        initializer.setResourceLoader(new DefaultResourceLoader());

        assertFalse(initializer.initializeDatabase(), "schema8 compat must not execute v7 baseline/data scripts");
        assertFalse(gate.isReady(), "compat runtime must remain in the bounded old-feature startup stages");
        assertTrue(gate.getStateDescription().contains("SCHEMA_VALIDATED"));
        assertTrue(gate.getStateDescription().contains("TASK_RECOVERY_COMPLETE"));
        assertTrue(gate.getStateDescription().contains("VALIDATION_RECOVERY_COMPLETE"));
        assertFalse(gate.isReady());
        assertEquals(8, version(ds));
        guard.close();
    }

    @Test
    void schemaEightWithCompatReadDisabledFailsBeforeCompletingSqlInitialization() throws Exception {
        JdbcDataSource ds = schema8Runtime();
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard;
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "schema8 disabled compat fixture", "isolated H2 fixture");
        }
        guard = new ManagementInstanceGuard(gate, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000), 1000);
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        ManagementSchemaManager manager = new ManagementSchemaManager(ds, gate, false, false);
        SqlDataSourceScriptDatabaseInitializer initializer = new ManagementDatabaseConfiguration()
                .managementDatabaseScriptInitializer(ds, properties, ManagementDatabasePlatform.H2,
                        guard, manager, gate, "", "");
        initializer.setResourceLoader(new DefaultResourceLoader());

        assertThrows(IllegalStateException.class, initializer::initializeDatabase);
        assertFalse(gate.isReady());
        try (Connection connection = ds.getConnection()) {
            assertEquals(8, new org.springframework.jdbc.core.JdbcTemplate(ds)
                    .queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        } finally {
            guard.close();
        }
    }

    @Test
    void compatibleRuntimeAcceptsOnlySchemaEightWithMinimumSevenAndValidCredentialTables() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
            statement.execute("CREATE TABLE t_data_source_credential_version (datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,key_id VARCHAR(32) NOT NULL,cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,digest_algorithm VARCHAR(32) NOT NULL,created_by BIGINT NOT NULL,created_at TIMESTAMP NOT NULL,PRIMARY KEY(datasource_id,version_no),UNIQUE(datasource_id,version_no))");
            statement.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
            statement.execute("INSERT INTO t_management_schema_version VALUES('management',8,7,CURRENT_TIMESTAMP)");
        }
        ManagementSchemaManager compatible = new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), false, true);
        compatible.prepareSqlInitialization();
        compatible.validateAndRecord();
        assertEquals(8, version(ds));
    }

    @Test
    void compatibleRuntimeRejectsMalformedLedgerAndFutureSchema() throws Exception {
        for (String ledger : new String[]{"8,8", "9,8", "8,6"}) {
            JdbcDataSource ds = database();
            script(ds);
            try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
                statement.execute("CREATE TABLE t_data_source_credential_version (datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,key_id VARCHAR(32) NOT NULL,cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,digest_algorithm VARCHAR(32) NOT NULL,created_by BIGINT NOT NULL,created_at TIMESTAMP NOT NULL,PRIMARY KEY(datasource_id,version_no),UNIQUE(datasource_id,version_no))");
                statement.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
                statement.execute("INSERT INTO t_management_schema_version VALUES('management'," + ledger + ",CURRENT_TIMESTAMP)");
            }
            ManagementSchemaManager compat = new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), false, true);
            assertThrows(IllegalStateException.class, compat::prepareSqlInitialization, ledger);
        }
    }

    private static int version(JdbcDataSource ds) {
        return new org.springframework.jdbc.core.JdbcTemplate(ds).queryForObject(
                "SELECT schema_version FROM t_management_schema_version", Integer.class);
    }

    @Test
    void compatibleRuntimeRejectsMissingCredentialTableAndDanglingPointer() throws Exception {
        JdbcDataSource missing = database();
        script(missing);
        org.springframework.jdbc.core.JdbcTemplate missingJdbc = new org.springframework.jdbc.core.JdbcTemplate(missing);
        missingJdbc.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
        ledger8(missing);
        assertThrows(IllegalStateException.class,
                () -> new ManagementSchemaManager(missing, mock(RuntimeExecutionGate.class), false, true)
                        .prepareSqlInitialization());

        JdbcDataSource dangling = Schema8CompatFixture.create();
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(dangling);
        jdbc.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,create_by)"
                + " VALUES(1,'source','MYSQL','localhost',3306,'db','user','v1:placeholder',1)");
        jdbc.update("UPDATE t_data_source SET current_credential_version_no=4 WHERE id=1");
        assertThrows(IllegalStateException.class,
                () -> new ManagementSchemaManager(dangling, mock(RuntimeExecutionGate.class), false, true)
                        .prepareSqlInitialization());
    }

    private static void ledger8(JdbcDataSource ds) {
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,"
                + "schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',8,7,CURRENT_TIMESTAMP)");
    }

    @Test
    void futureVersionRefusesBeforeAnyLegacyDdl() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
            statement.execute("INSERT INTO t_management_schema_version VALUES ('management',99,99,CURRENT_TIMESTAMP)");
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN execution_generation");
        }
        ManagementSchemaManager manager = manager(ds, true);
        assertThrows(IllegalStateException.class, manager::prepareSqlInitialization);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
    }

    @Test
    void noImplicitLegacyUpgradeAndNoCrossSchemaColumnFalsePositive() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN execution_generation");
            statement.execute("CREATE SCHEMA decoy");
            statement.execute("CREATE TABLE decoy.t_migration_task (execution_generation BIGINT)");
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
        assertThrows(IllegalStateException.class, manager(ds, false)::prepareSqlInitialization);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
            assertFalse(ManagementSchemaManager.columnExists(connection, "t_migration_task", "execution_generation"));
        }
    }

    @Test
    void explicitUpgradePreservesAllDurableTaskAndAccountDataAndIsReentrant() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO t_sys_user(id,username,password,role,status,deleted) VALUES(11,'existing','unchanged-hash','ADMIN',1,0)");
            statement.execute("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,last_pk_value,migrated_rows,failure_code,execution_generation) VALUES(13,7,'s','a','d','b',4,'991',17,'task.commitPending',23)");
            statement.execute("INSERT INTO t_migration_shard_ckpt(task_id,shard_no,last_pk_value,migrated_rows,status) VALUES(13,0,'990',16,3)");
            statement.execute("ALTER TABLE t_migration_task DROP COLUMN time_end");
        }
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        manager.validateAndRecord();
        ManagementSchemaManager restarted = manager(ds, false);
        restarted.prepareSqlInitialization();
        restarted.validateAndRecord();
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT last_pk_value,migrated_rows,failure_code,execution_generation FROM t_migration_task WHERE id=13")) {
                assertTrue(rows.next()); assertEquals("991", rows.getString(1)); assertEquals(17L, rows.getLong(2));
                assertEquals("task.commitPending", rows.getString(3)); assertEquals(23L, rows.getLong(4));
            }
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT password FROM t_sys_user WHERE id=11")) {
                assertTrue(rows.next()); assertEquals("unchanged-hash", rows.getString(1));
            }
            try (java.sql.ResultSet rows = statement.executeQuery("SELECT status FROM t_migration_shard_ckpt WHERE task_id=13")) {
                assertTrue(rows.next()); assertEquals(3, rows.getInt(1));
            }
        }
    }

    @Test
    void validationCannotBypassTheDefaultDisabledLegacyPreflight() throws Exception {
        JdbcDataSource ds = database();
        script(ds);
        assertThrows(IllegalStateException.class, manager(ds, false)::validateAndRecord);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
        }
    }

    @Test
    void metadataFailureIsNotAMissingColumn() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getMetaData()).thenThrow(new SQLException("metadata denied"));
        assertThrows(SQLException.class, () -> ManagementSchemaManager.columnExists(connection, "t_migration_task", "id"));
    }

    @Test
    void incompleteSchemaNeverAdvancesVersion() throws Exception {
        JdbcDataSource ds = database();
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        assertThrows(IllegalStateException.class, manager::validateAndRecord);
        try (Connection connection = ds.getConnection()) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_management_schema_version"));
        }
    }

    private static JdbcDataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:guard-schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
    private static void script(JdbcDataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
    }
    private static ManagementSchemaManager manager(JdbcDataSource ds, boolean upgrade) {
        return new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), upgrade);
    }
}
