package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementSchemaV10MigratorTest {

    private static JdbcDataSource v7Database() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v10mig-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_management_schema_version (scope VARCHAR(64) PRIMARY KEY,"
                + " schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL,"
                + " validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management',7,7,CURRENT_TIMESTAMP)");
        return dataSource;
    }

    @Test
    void migratesV7ThroughV9ToV10AndRerunsIdempotently() {
        JdbcDataSource dataSource = v7Database();
        assertEquals(ManagementSchemaV8Migrator.Phase.MARKER_ADVANCED,
                new ManagementSchemaV8Migrator(dataSource, ManagementDatabasePlatform.H2).migrate(7));
        assertEquals(ManagementSchemaV9Migrator.Phase.MARKER_ADVANCED,
                new ManagementSchemaV9Migrator(dataSource, ManagementDatabasePlatform.H2).migrate(8));

        ManagementSchemaV10Migrator v10 = new ManagementSchemaV10Migrator(dataSource, ManagementDatabasePlatform.H2);
        assertEquals(ManagementSchemaV10Migrator.Phase.MARKER_ADVANCED, v10.migrate(9));

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(10, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class)
                .intValue());
        for (String table : ManagementSchemaV10Migrator.REQUIRED_TABLES) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class).intValue());
        }

        // Idempotent rerun at v10
        assertEquals(ManagementSchemaV10Migrator.Phase.MARKER_ADVANCED, v10.migrate(10));
    }

    @Test
    void rejectsSkippingV9() {
        JdbcDataSource dataSource = v7Database();
        ManagementSchemaV10Migrator v10 = new ManagementSchemaV10Migrator(dataSource, ManagementDatabasePlatform.H2);
        IllegalStateException err = assertThrows(IllegalStateException.class, () -> v10.migrate(8));
        assertTrue(err.getMessage().contains("requires ledger version 9"));
    }

    @Test
    void mysqlAndPostgresV10ScriptsSplitCleanly() throws Exception {
        String mysqlSql = new String(org.springframework.util.StreamUtils.copyToByteArray(
                new ClassPathResource("sql/migration/v10-mysql57.sql").getInputStream()), StandardCharsets.UTF_8);
        List<String> mysqlStmts = ManagementSchemaV9Migrator.splitSqlScript(mysqlSql, ManagementDatabasePlatform.MYSQL);
        assertEquals(2, mysqlStmts.size());

        String pgSql = new String(org.springframework.util.StreamUtils.copyToByteArray(
                new ClassPathResource("sql/migration/v10-pg12.sql").getInputStream()), StandardCharsets.UTF_8);
        List<String> pgStmts = ManagementSchemaV9Migrator.splitSqlScript(pgSql, ManagementDatabasePlatform.POSTGRESQL);
        assertTrue(pgStmts.size() >= 5);
    }
}
