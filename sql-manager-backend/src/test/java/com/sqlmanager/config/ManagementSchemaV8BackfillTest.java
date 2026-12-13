package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural tests for the v8 data backfill: cursor resumability, byte-exact copying,
 * and refusal to fabricate a mapping it cannot prove.
 */
class ManagementSchemaV8BackfillTest {

    private static JdbcDataSource migratedDatabase() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8bf-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_management_schema_version (scope VARCHAR(64) PRIMARY KEY,"
                + " schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL,"
                + " validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management',8,7,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_security_migration_state (id,status,activated_at,plaintext_deadline,"
                + "attempt_count,revision,updated_at) VALUES (1,'MARKER_ADVANCED',CURRENT_TIMESTAMP,"
                + "CURRENT_TIMESTAMP,0,0,CURRENT_TIMESTAMP)");
        return dataSource;
    }

    private static long insertDatasource(JdbcTemplate jdbc, String name, String password) {
        jdbc.update("INSERT INTO t_data_source (name,db_type,host,port,db_name,username,"
                        + "password,charset,create_by) VALUES (?,'MYSQL','h',3306,'d','u',?,'utf8mb4',1)",
                name, password);
        return jdbc.queryForObject("SELECT MAX(id) FROM t_data_source", Long.class);
    }

    @Test
    void copiesLegacyPasswordByteExactlyIntoVersionOne() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        long id = insertDatasource(jdbc, "src-a", "v1:abc123");

        ManagementSchemaV8Backfill.Result result = new ManagementSchemaV8Backfill(dataSource)
                .backfillCredentialVersions(1L);

        assertEquals(1, result.written);
        assertEquals(1, jdbc.queryForObject(
                "SELECT current_credential_version_no FROM t_data_source WHERE id=?", Integer.class, id)
                .intValue(), "pointer must CAS from NULL to 1");
        String copied = jdbc.queryForObject(
                "SELECT cipher_text FROM t_data_source_credential_version WHERE datasource_id=? AND version_no=1",
                String.class, id);
        assertEquals("v1:abc123", copied, "version 1 must hold the legacy value byte-exactly");
        // The S1 reader requires a non-empty digest and algorithm for version 1.
        assertNotNull(jdbc.queryForObject(
                "SELECT credential_digest FROM t_data_source_credential_version WHERE datasource_id=?", String.class, id));
        assertEquals("SHA256-MARKER", jdbc.queryForObject(
                "SELECT digest_algorithm FROM t_data_source_credential_version WHERE datasource_id=?", String.class, id));
    }

    @Test
    void rerunDoesNotDuplicateOrRewrite() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        long id = insertDatasource(jdbc, "src-b", "v1:xyz");
        ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);

        assertEquals(1, backfill.backfillCredentialVersions(1L).written);
        ManagementSchemaV8Backfill.Result second = backfill.backfillCredentialVersions(1L);
        assertEquals(0, second.written, "a rerun must not write again");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_data_source_credential_version WHERE datasource_id=?", Integer.class, id)
                .intValue(), "exactly one version row");
    }

    @Test
    void resumesFromStoredCursorInsteadOfRestarting() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        long first = insertDatasource(jdbc, "src-c", "v1:one");
        long second = insertDatasource(jdbc, "src-d", "v1:two");
        ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);

        // Simulate a crash after the first datasource was committed and the cursor persisted.
        assertEquals(ManagementSchemaV8Backfill.Outcome.WRITTEN,
                backfill.backfillOneDatasource(first, 1L));
        backfill.writeCursor(ManagementSchemaV8Backfill.CREDENTIAL_CURSOR, Long.toString(first));

        ManagementSchemaV8Backfill.Result resumed = backfill.backfillCredentialVersions(1L);
        assertEquals(1, resumed.written, "only the remaining datasource should be written");
        assertNotNull(jdbc.queryForObject(
                "SELECT current_credential_version_no FROM t_data_source WHERE id=?", Integer.class, second));
    }

    @Test
    void emptyLegacyPasswordIsNotFabricated() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        long id = insertDatasource(jdbc, "src-e", "   ");
        ManagementSchemaV8Backfill.Result result = new ManagementSchemaV8Backfill(dataSource)
                .backfillCredentialVersions(1L);
        assertEquals(0, result.written, "a blank legacy value must not be turned into a version row");
        assertNull(jdbc.queryForObject(
                "SELECT current_credential_version_no FROM t_data_source WHERE id=?", Integer.class, id));
    }

    @Test
    void snapshotMapSkipsUnknownDatasourceInsteadOfInventing() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                + "create_by,update_by,create_time,update_time) VALUES ('f1','n','d',1,'{}','h',1,1,"
                + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,"
                + "snapshot_json,snapshot_hash,create_by,create_time) VALUES ('v1','f1',1,0,1,"
                + "'{\"source\":\"datasource:999\"}','h1',1,CURRENT_TIMESTAMP)");

        ManagementSchemaV8Backfill.Result result = new ManagementSchemaV8Backfill(dataSource).backfillSnapshotMap();
        assertEquals(0, result.written, "an unknown datasource must not be mapped");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM legacy_snapshot_hash_map", Integer.class)
                .intValue());
    }

    @Test
    void snapshotMapRecordsKnownDatasource() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        long id = insertDatasource(jdbc, "src-f", "v1:known");
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                + "create_by,update_by,create_time,update_time) VALUES ('f2','n','d',1,'{}','h',1,1,"
                + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,"
                + "snapshot_json,snapshot_hash,create_by,create_time) VALUES ('v2','f2',1,0,1,?, 'h2',1,"
                + "CURRENT_TIMESTAMP)", "{\"source\":\"datasource:" + id + "\"}");

        ManagementSchemaV8Backfill.Result result = new ManagementSchemaV8Backfill(dataSource).backfillSnapshotMap();
        assertEquals(1, result.written);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM legacy_snapshot_hash_map", Integer.class)
                .intValue());
        // Idempotent: a second pass must not duplicate.
        new ManagementSchemaV8Backfill(dataSource).backfillSnapshotMap();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM legacy_snapshot_hash_map", Integer.class)
                .intValue());
    }

    @Test
    void cursorRoundTripsAndDefaultsToZero() {
        JdbcDataSource dataSource = migratedDatabase();
        ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);
        assertEquals(0L, backfill.readCursor(ManagementSchemaV8Backfill.CREDENTIAL_CURSOR));
        backfill.writeCursor(ManagementSchemaV8Backfill.CREDENTIAL_CURSOR, "42");
        assertEquals(42L, backfill.readCursor(ManagementSchemaV8Backfill.CREDENTIAL_CURSOR));
    }

    @Test
    void markerDigestIsStableAndNotTheRawValue() {
        String a = ManagementSchemaV8Backfill.markerDigest(1L, "v1:abc");
        String b = ManagementSchemaV8Backfill.markerDigest(1L, "v1:abc");
        String c = ManagementSchemaV8Backfill.markerDigest(2L, "v1:abc");
        assertEquals(a, b, "digest must be deterministic");
        assertTrue(!a.equals(c), "digest must bind the datasource id");
        assertEquals(64, a.length(), "SHA-256 hex length");
        assertTrue(!a.contains("abc"), "digest must not leak the value");
    }
}
