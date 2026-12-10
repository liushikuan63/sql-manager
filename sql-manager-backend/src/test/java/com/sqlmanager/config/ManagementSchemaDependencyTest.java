package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EXP-12B schema decision: both new tables exist on fresh databases without bumping the ledger. */
class ManagementSchemaDependencyTest {
    @Test
    void freshSchemaCreatesDependencyAndRerunTablesWithTheirUniqueKeys() {
        JdbcDataSource ds = ManagementSchemaV5Test.database();
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, false);
        manager.prepareSqlInitialization();
        ManagementSchemaV5Test.script(ds);
        manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        assertEquals(6, ManagementSchemaManager.CURRENT_VERSION);
        assertEquals(6, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_SCHEDULE_DEPENDENCY'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_RUN_RERUN'", Integer.class));

        String insertDependency = "INSERT INTO t_etl_schedule_dependency (id,upstream_schedule_id,"
                + "downstream_schedule_id,window_offset_seconds,create_by,create_time,update_time)"
                + " VALUES(?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
        jdbc.update(insertDependency, "dependency-1", "schedule-a", "schedule-b", 0L, 7L);
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update(insertDependency, "dependency-2", "schedule-a", "schedule-b", 0L, 7L));

        String insertRerun = "INSERT INTO t_etl_run_rerun (run_id,rerun_of_run_id,original_version_id,"
                + "original_snapshot_hash,original_parameters_hash,create_by,create_time)"
                + " VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP)";
        jdbc.update(insertRerun, "run-2", "run-1", "version-1", repeat('a'), null, 7L);
        // rerun_of_run_id is deliberately not unique: the same original run may be rerun again.
        jdbc.update(insertRerun, "run-3", "run-1", "version-1", repeat('a'), null, 7L);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_rerun"
                + " WHERE rerun_of_run_id='run-1'", Integer.class));
    }

    @Test
    void allThreeDialectsDeclareTheSameDependencyAndRerunContract() throws Exception {
        String[] columns = {"t_etl_schedule_dependency", "upstream_schedule_id", "downstream_schedule_id",
                "window_offset_seconds", "uk_etl_schedule_dependency",
                "unique(upstream_schedule_id, downstream_schedule_id)",
                "t_etl_run_rerun", "run_id", "rerun_of_run_id", "original_version_id",
                "original_snapshot_hash", "original_parameters_hash"};
        for (String dialect : new String[]{"h2", "mysql", "postgresql"}) {
            String ddl = resource("sql/schema-" + dialect + ".sql").toLowerCase(Locale.ROOT);
            for (String column : columns) { assertTrue(ddl.contains(column), dialect + ":" + column); }
        }
        for (String dialect : new String[]{"h2", "mysql", "postgresql"}) {
            String ddl = resource("sql/schema-" + dialect + ".sql").toLowerCase(Locale.ROOT);
            // §2.1 placement: the dependency table follows the slot unique key and the rerun table
            // follows the dependency table in every dialect.
            assertTrue(ddl.indexOf("uk_etl_schedule_slot") < ddl.indexOf("t_etl_schedule_dependency"), dialect);
            assertTrue(ddl.indexOf("t_etl_schedule_dependency") < ddl.indexOf("t_etl_run_rerun"), dialect);
            assertTrue(ddl.contains("window_offset_seconds bigint not null default 0"), dialect);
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

    private static String repeat(char value) {
        char[] text = new char[64];
        java.util.Arrays.fill(text, value);
        return new String(text);
    }
}
