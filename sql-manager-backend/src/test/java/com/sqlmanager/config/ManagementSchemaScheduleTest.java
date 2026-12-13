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

import static org.junit.jupiter.api.Assertions.*;

/** EXP-12A schema decision: create both schedule tables on new databases without bumping the ledger. */
class ManagementSchemaScheduleTest {
    @Test
    void freshSchemaCreatesScheduleAndSlotWithUniqueTriggerIdentity() {
        JdbcDataSource ds = ManagementSchemaV5Test.database();
        ManagementSchemaManager manager = ManagementSchemaV5Test.manager(ds, false);
        manager.prepareSqlInitialization();
        ManagementSchemaV5Test.script(ds);
        manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        assertEquals(7, ManagementSchemaManager.CURRENT_VERSION);
        assertEquals(7, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_SCHEDULE'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='PUBLIC' AND table_name='T_ETL_SCHEDULE_SLOT'", Integer.class));

        jdbc.update("INSERT INTO t_etl_schedule (id,name,flow_id,version_id,version_no,cron_expr,timezone,enabled,"
                        + "misfire_policy,misfire_grace_seconds,max_catchup_slots,overlap_policy,create_by,create_time,update_time)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "schedule-1", "daily", "flow-1", "version-1", 1L, "0 0 2 * * *", "UTC", 1, "SKIP", 60L, 10, "SKIP", 7L);
        String insertSlot = "INSERT INTO t_etl_schedule_slot (id,schedule_id,slot_key,planned_at_utc,local_planned_at,"
                + "status,attempts,create_time,update_time) VALUES(?,?,?,CURRENT_TIMESTAMP,?,?,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
        jdbc.update(insertSlot, "slot-1", "schedule-1", "schedule-1:2026-12-10T02:00:00Z", "2026-12-10T02:00:00", "PENDING");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(insertSlot, "slot-2", "schedule-1",
                "schedule-1:2026-12-10T02:00:00Z", "2026-12-10T02:00:00", "PENDING"));
    }

    @Test
    void allThreeDialectsDeclareTheSameScheduleContract() throws Exception {
        String[] columns = {"id", "name", "flow_id", "version_id", "version_no", "parameters_json", "parameters_hash",
                "cron_expr", "timezone", "enabled", "misfire_policy", "misfire_grace_seconds", "max_catchup_slots",
                "overlap_policy", "last_planned_at_utc", "create_by", "create_time", "update_time",
                "schedule_id", "slot_key", "planned_at_utc", "local_planned_at", "status", "run_id", "attempts",
                "next_attempt_at", "last_error", "uk_etl_schedule_slot"};
        for (String dialect : new String[]{"h2", "mysql", "postgresql"}) {
            String ddl = resource("sql/schema-" + dialect + ".sql").toLowerCase(Locale.ROOT);
            assertTrue(ddl.contains("t_etl_schedule"), dialect);
            assertTrue(ddl.contains("t_etl_schedule_slot"), dialect);
            assertTrue(ddl.contains("unique(schedule_id, slot_key)"), dialect + ":unique");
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
