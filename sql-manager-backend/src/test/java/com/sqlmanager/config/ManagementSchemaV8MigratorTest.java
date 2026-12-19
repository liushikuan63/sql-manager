package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural tests for the v8 migrator. These run the real shipped scripts, not a fixture copy,
 * so script drift is caught here.
 */
class ManagementSchemaV8MigratorTest {

    private static JdbcDataSource v7Database() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8mig-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_management_schema_version (scope VARCHAR(64) PRIMARY KEY,"
                + " schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL,"
                + " validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management',7,7,CURRENT_TIMESTAMP)");
        return dataSource;
    }

    private static ManagementSchemaV8Migrator migrator(JdbcDataSource dataSource) {
        return new ManagementSchemaV8Migrator(dataSource, ManagementDatabasePlatform.H2);
    }

    @Test
    void migratesV7ToV8AndAdvancesMarker() {
        JdbcDataSource dataSource = v7Database();
        ManagementSchemaV8Migrator.Phase phase = migrator(dataSource).migrate(7);

        assertEquals(ManagementSchemaV8Migrator.Phase.MARKER_ADVANCED, phase);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(8, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'", Integer.class)
                .intValue());
        assertEquals(7, jdbc.queryForObject(
                "SELECT minimum_runtime_version FROM t_management_schema_version WHERE scope='management'",
                Integer.class).intValue());
        for (String table : ManagementSchemaV8Migrator.REQUIRED_V8_TABLES) {
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name)=UPPER(?)",
                    Integer.class, table).intValue(), "missing " + table);
        }
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + ManagementSchemaV8Migrator.STATE_TABLE, Integer.class).intValue());
    }

    @Test
    void rerunIsIdempotentAndPreservesActivationTimestamp() {
        JdbcDataSource dataSource = v7Database();
        ManagementSchemaV8Migrator migrator = migrator(dataSource);
        migrator.migrate(7);

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Timestamp first = jdbc.queryForObject(
                "SELECT activated_at FROM " + ManagementSchemaV8Migrator.STATE_TABLE + " WHERE id=1",
                Timestamp.class);
        assertNotNull(first);

        // Second run starts from the already-advanced ledger and must not touch activation.
        migrator.migrate(8);
        Timestamp second = jdbc.queryForObject(
                "SELECT activated_at FROM " + ManagementSchemaV8Migrator.STATE_TABLE + " WHERE id=1",
                Timestamp.class);
        assertEquals(first.getTime(), second.getTime(), "activation must not be reset");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + ManagementSchemaV8Migrator.STATE_TABLE, Integer.class).intValue(),
                "state row must stay singleton");
    }

    @Test
    void activationDeadlineIsNinetyDaysAfterActivation() {
        JdbcDataSource dataSource = v7Database();
        migrator(dataSource).migrate(7);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Timestamp activated = jdbc.queryForObject(
                "SELECT activated_at FROM " + ManagementSchemaV8Migrator.STATE_TABLE + " WHERE id=1",
                Timestamp.class);
        Timestamp deadline = jdbc.queryForObject(
                "SELECT plaintext_deadline FROM " + ManagementSchemaV8Migrator.STATE_TABLE + " WHERE id=1",
                Timestamp.class);
        long expected = activated.getTime() + 90L * 24 * 60 * 60 * 1000;
        assertEquals(expected, deadline.getTime(), "deadline must be activation + 90 days");
    }

    @Test
    void markerIsNotAdvancedWhenGateFails() {
        JdbcDataSource dataSource = v7Database();
        // Corrupt the pointer column so the S1 metadata gate must reject the schema.
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE t_data_source ADD COLUMN current_credential_version_no INT NULL");
        ManagementSchemaV8Migrator migrator = migrator(dataSource);

        assertThrows(IllegalStateException.class, () -> migrator.migrate(7),
                "a wrong pointer type must fail the migration");
        assertEquals(7, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'",
                Integer.class).intValue(), "marker must not advance on failure");
    }

    @Test
    void refusesToSkipFromUnexpectedLedgerVersion() {
        JdbcDataSource dataSource = v7Database();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("UPDATE t_management_schema_version SET schema_version=5, minimum_runtime_version=5"
                + " WHERE scope='management'");
        assertThrows(IllegalStateException.class, () -> migrator(dataSource).migrate(5),
                "v8 is strictly the v7 -> v8 step; a v5 ledger must be refused rather than skipped");
        assertEquals(5, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version WHERE scope='management'",
                Integer.class).intValue(), "a refused migration must not move the marker");
    }

    @Test
    void triggerScriptSplitsOnDelimiterAndDropsCliDirectives() {
        String script = "-- header comment\n"
                + "DELIMITER $$\n"
                + "\n"
                + "CREATE TRIGGER `t1` BEFORE UPDATE ON `x`\n"
                + "FOR EACH ROW BEGIN\n"
                + "    IF USER() <> 'a' THEN\n"
                + "        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'no';\n"
                + "    END IF;\n"
                + "END$$\n"
                + "DELIMITER ;\n";
        List<String> statements = ManagementSchemaV8Migrator.splitTriggerScript(script);
        assertEquals(1, statements.size(), "one CREATE TRIGGER expected");
        String only = statements.get(0);
        assertTrue(only.startsWith("CREATE TRIGGER `t1`"), "must not contain the DELIMITER line");
        assertTrue(only.endsWith("END"), "trailing delimiter must be stripped");
        assertTrue(only.contains("SIGNAL SQLSTATE"), "body must keep its internal semicolons");
        assertTrue(!only.contains("DELIMITER"), "CLI directive must not reach the driver");
    }

    @Test
    void postgresV8ScriptPreservesDollarQuotedFunctionBody() throws Exception {
        try (java.io.InputStream in = new org.springframework.core.io.ClassPathResource("sql/migration/v8-pg12.sql").getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            String script = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            List<String> statements = ManagementSchemaV9Migrator.splitPostgresScript(script);
            long fnCount = statements.stream().filter(s -> s.contains("CREATE OR REPLACE FUNCTION etl_append_only_guard")).count();
            assertEquals(1L, fnCount, "dollar-quoted function must stay a single SQL statement");
            String fn = statements.stream().filter(s -> s.contains("CREATE OR REPLACE FUNCTION etl_append_only_guard")).findFirst().get();
            assertTrue(fn.contains("$$ LANGUAGE plpgsql"), "closing $$ delimiter must remain attached to function");
        }
    }

    @Test
    void postgresScriptSplitterHandlesQuotesCommentsAndTaggedDollarQuotes() {
        String script = "-- leading comment;\n"
                + "COMMENT ON TABLE t_a IS 'contains; semicolon and ''quoted;'' and $$literal$$'; -- inline ; comment\n"
                + "/* outer /* nested ; comment */ still comment ; */\n"
                + "CREATE FUNCTION f_test() RETURNS void AS $func$\n"
                + "BEGIN\n"
                + "    PERFORM 'a;b';\n"
                + "END;\n"
                + "$func$ LANGUAGE plpgsql;\n"
                + "SELECT 1;\n";
        List<String> statements = ManagementSchemaV9Migrator.splitPostgresScript(script);
        assertEquals(3, statements.size());
        assertTrue(statements.get(0).contains("contains; semicolon and ''quoted;'' and $$literal$$"));
        assertTrue(statements.get(1).startsWith("CREATE FUNCTION f_test()"));
        assertTrue(statements.get(1).contains("$func$ LANGUAGE plpgsql"));
        assertEquals("SELECT 1", statements.get(2));
    }
}
