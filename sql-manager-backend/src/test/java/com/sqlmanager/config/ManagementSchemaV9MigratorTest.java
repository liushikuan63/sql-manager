package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementSchemaV9MigratorTest {

    private static JdbcDataSource v7Database() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v9mig-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_management_schema_version (scope VARCHAR(64) PRIMARY KEY,"
                + " schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL,"
                + " validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management',7,7,CURRENT_TIMESTAMP)");
        return dataSource;
    }

    @Test
    void migratesV7ThroughV8ToV9AndRerunsIdempotently() {
        JdbcDataSource dataSource = v7Database();
        ManagementSchemaV8Migrator v8 = new ManagementSchemaV8Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertEquals(ManagementSchemaV8Migrator.Phase.MARKER_ADVANCED, v8.migrate(7));

        ManagementSchemaV9Migrator v9 = new ManagementSchemaV9Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertEquals(ManagementSchemaV9Migrator.Phase.MARKER_ADVANCED, v9.migrate(8));

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(9, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class)
                .intValue());
        assertEquals(7, jdbc.queryForObject(
                "SELECT minimum_runtime_version FROM t_management_schema_version WHERE scope='management'", Integer.class)
                .intValue());
        for (String table : ManagementSchemaV9Migrator.REQUIRED_TABLES) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class).intValue(),
                    "expected empty table " + table);
        }

        // Idempotent rerun at v9
        assertEquals(ManagementSchemaV9Migrator.Phase.MARKER_ADVANCED, v9.migrate(9));
    }

    @Test
    void freshDatabaseUpgradesDirectlyToV9AndRestartsCompatibly() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:v9fresh-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "fresh v9 fixture", "isolated H2 fixture");
        }
        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);

        RuntimeExecutionGate gate1 = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard1 = new ManagementInstanceGuard(gate1, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000), 1000);
        ManagementSchemaManager manager1 = new ManagementSchemaManager(ds, gate1, false, true);
        SqlDataSourceScriptDatabaseInitializer init1 = new ManagementDatabaseConfiguration()
                .managementDatabaseScriptInitializer(ds, properties, ManagementDatabasePlatform.H2,
                        guard1, manager1, gate1, "", "", true, true);
        init1.setResourceLoader(new DefaultResourceLoader());
        init1.initializeDatabase();
        gate1.complete(RuntimeExecutionGate.Stage.TASK_RECOVERY_COMPLETE);
        gate1.complete(RuntimeExecutionGate.Stage.VALIDATION_RECOVERY_COMPLETE);
        guard1.close();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        assertEquals(9, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class)
                .intValue());
        for (String table : ManagementSchemaV9Migrator.REQUIRED_TABLES) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class).intValue());
        }

        // Restart against the freshly upgraded v9 DB (clean owner release as on controlled shutdown)
        jdbc.update("DELETE FROM sql_manager_guard.t_runtime_owner WHERE scope = 'management-runtime-v1'");
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "restart v9 fixture", "isolated H2 fixture");
        }
        RuntimeExecutionGate gate2 = new RuntimeExecutionGate(60000);
        ManagementInstanceGuard guard2 = new ManagementInstanceGuard(gate2, () -> ManagementLockSession.open(
                ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", ds.getURL(), null, null, 2000), 1000);
        ManagementSchemaManager manager2 = new ManagementSchemaManager(ds, gate2, false, true);
        SqlDataSourceScriptDatabaseInitializer init2 = new ManagementDatabaseConfiguration()
                .managementDatabaseScriptInitializer(ds, properties, ManagementDatabasePlatform.H2,
                        guard2, manager2, gate2, "", "", true, true);
        init2.setResourceLoader(new DefaultResourceLoader());
        init2.initializeDatabase();
        assertEquals(ManagementSchemaManager.Branch.COMPATIBLE, manager2.branch());
        assertEquals(Integer.valueOf(9), manager2.preflightVersion());
        guard2.close();
    }

    @Test
    void v9MigratorRejectsSkippingV8() {
        JdbcDataSource dataSource = v7Database();
        ManagementSchemaV9Migrator v9 = new ManagementSchemaV9Migrator(dataSource, ManagementDatabasePlatform.H2);
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> v9.migrate(7));
        assertTrue(error.getMessage().contains("requires ledger version 8"));
    }

    @Test
    void splitsMysqlAndPostgresV9ScriptsWithoutDelimiterOrDollarQuoteCorruption() throws Exception {
        String mysqlSql = new String(org.springframework.util.StreamUtils.copyToByteArray(
                new ClassPathResource("sql/migration/v9-mysql57.sql").getInputStream()),
                java.nio.charset.StandardCharsets.UTF_8);
        java.util.List<String> mysqlStmts = ManagementSchemaV9Migrator.splitSqlScript(
                mysqlSql, ManagementDatabasePlatform.MYSQL);
        assertTrue(mysqlStmts.size() >= 8);
        for (String stmt : mysqlStmts) {
            assertTrue(!stmt.toUpperCase(java.util.Locale.ROOT).contains("DELIMITER "),
                    "MySQL statement must not contain DELIMITER directive: " + stmt);
        }

        String pgSql = new String(org.springframework.util.StreamUtils.copyToByteArray(
                new ClassPathResource("sql/migration/v9-pg12.sql").getInputStream()),
                java.nio.charset.StandardCharsets.UTF_8);
        java.util.List<String> pgStmts = ManagementSchemaV9Migrator.splitSqlScript(
                pgSql, ManagementDatabasePlatform.POSTGRESQL);
        assertTrue(pgStmts.size() >= 8);
        boolean foundPlpgsql = false;
        for (String stmt : pgStmts) {
            int dollarCount = stmt.split("\\$\\$", -1).length - 1;
            assertEquals(0, dollarCount % 2, "Unbalanced $$ dollar-quote in PG statement: " + stmt);
            if (stmt.contains("LANGUAGE plpgsql")) {
                foundPlpgsql = true;
                assertTrue(stmt.contains("CREATE OR REPLACE FUNCTION") || stmt.contains("CREATE FUNCTION"));
            }
        }
        assertTrue(foundPlpgsql, "Expected at least one intact PL/pgSQL function statement");
    }
}
