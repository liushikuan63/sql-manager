package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EXP-08C schema decision: create the release ledger on new databases without bumping the ledger. */
class ManagementSchemaReleaseTest {
    @Test
    void freshSchemaCreatesReleaseLedgerAndKeepsManagementVersionSix() {
        JdbcDataSource ds = ManagementSchemaV5Test.database();
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, false);
        manager.prepareSqlInitialization();
        ManagementSchemaV5Test.script(ds);
        manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        assertEquals(6, ManagementSchemaManager.CURRENT_VERSION);
        assertEquals(6, jdbc.queryForObject(
                "SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_FLOW_RELEASE'", Integer.class));
        assertEquals("BIGINT", jdbc.queryForObject("SELECT data_type FROM information_schema.columns"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_FLOW_RELEASE' AND column_name='RELEASE_NO'", String.class));
        String insert = "INSERT INTO t_etl_flow_release (id,flow_id,release_no,version_id,version_no,snapshot_hash,"
                + "definition_hash,protocol_version,source_kind,action,create_by,create_time)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)";
        jdbc.update(insert, "release-1", "flow-1", 1L, "version-1", 1L, repeat('a'), repeat('a'), 1, "MANUAL", "RELEASE", 7L);
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update(insert, "release-2", "flow-1", 1L, "version-2", 2L, repeat('b'), repeat('b'), 1, "MANUAL", "RELEASE", 7L));
    }

    @Test
    void existingVersionSixDatabaseWithoutReleaseTableStillPreflights() {
        JdbcDataSource ds = ManagementSchemaV5Test.database();
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, false);
        manager.prepareSqlInitialization();
        ManagementSchemaV5Test.script(ds);
        manager.validateAndRecord();
        new JdbcTemplate(ds).execute("DROP TABLE t_etl_flow_release");

        ManagementSchemaV5Test.manager(ds, false).prepareSqlInitialization();
        ManagementSchemaV5Test.manager(ds, false).prepareSqlInitialization();
        assertEquals(6, new JdbcTemplate(ds).queryForObject(
                "SELECT schema_version FROM t_management_schema_version", Integer.class));
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        java.util.Arrays.fill(text, value);
        return new String(text);
    }

    @Test
    void allThreeDialectsDeclareTheSameReleaseContract() throws Exception {
        String[] columns = {"id", "flow_id", "release_no", "version_id", "version_no", "snapshot_hash",
                "definition_hash", "protocol_version", "source_kind", "source_ref", "source_commit",
                "source_export_hash", "action", "previous_release_id", "rollback_target_release_id",
                "create_by", "create_time", "uk_etl_release_no"};
        for (String dialect : new String[]{"h2", "mysql", "postgresql"}) {
            String ddl = resource("sql/schema-" + dialect + ".sql").toLowerCase(Locale.ROOT);
            assertTrue(ddl.contains("t_etl_flow_release"), dialect);
            assertTrue(ddl.contains("release_no bigint not null"), dialect);
            for (String column : columns) { assertTrue(ddl.contains(column), dialect + ":" + column); }
        }
    }

    private static String resource(String path) throws Exception {
        try (InputStream input = new ClassPathResource(path).getInputStream()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int length;
            while ((length = input.read(buffer)) != -1) { bytes.write(buffer, 0, length); }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
