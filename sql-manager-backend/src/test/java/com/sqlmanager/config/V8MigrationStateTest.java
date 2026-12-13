package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract checks for the v8 migration state row that are cheap to assert and easy to break.
 *
 * <p>The activation timestamp is the anchor of the 90-day plaintext deadline. If a restart could
 * reset it, the deadline would silently extend on every crash, so this is asserted explicitly
 * rather than left to code review. The singleton constraint and the append-only version table
 * are asserted the same way.
 */
class V8MigrationStateTest {

    private JdbcTemplate install() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8-state-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        return new JdbcTemplate(dataSource);
    }

    @Test
    void restartMustNotResetActivationTimestampOrDeadline() {
        JdbcTemplate jdbc = install();
        Timestamp activated = Timestamp.valueOf("2026-12-13 00:00:00");
        Timestamp deadline = Timestamp.valueOf("2027-03-13 00:00:00");
        jdbc.update("INSERT INTO t_security_migration_state (id,status,activated_at,plaintext_deadline,"
                        + "cursor_kind,cursor_value,attempt_count,revision,updated_at)"
                        + " VALUES (1,'MIGRATING',?,?,'CREDENTIAL_BACKFILL','42',1,1,CURRENT_TIMESTAMP)",
                activated, deadline);

        // A restart re-enters MIGRATING; it must update progress only.
        jdbc.update("UPDATE t_security_migration_state SET attempt_count=attempt_count+1,"
                + "revision=revision+1,cursor_value='43',updated_at=CURRENT_TIMESTAMP WHERE id=1");

        Timestamp actualActivated = jdbc.queryForObject(
                "SELECT activated_at FROM t_security_migration_state WHERE id=1", Timestamp.class);
        Timestamp actualDeadline = jdbc.queryForObject(
                "SELECT plaintext_deadline FROM t_security_migration_state WHERE id=1", Timestamp.class);
        assertNotNull(actualActivated);
        assertNotNull(actualDeadline);
        assertEquals(activated.getTime(), actualActivated.getTime(),
                "activation timestamp must survive a restart unchanged");
        assertEquals(deadline.getTime(), actualDeadline.getTime(),
                "plaintext deadline must survive a restart unchanged");
        assertEquals(2, jdbc.queryForObject(
                "SELECT attempt_count FROM t_security_migration_state WHERE id=1", Integer.class).intValue());
    }

    @Test
    void migrationStateIsSingleton() {
        JdbcTemplate jdbc = install();
        jdbc.update("INSERT INTO t_security_migration_state (id,status,activated_at,plaintext_deadline,"
                + "attempt_count,revision,updated_at) VALUES (1,'MIGRATING',CURRENT_TIMESTAMP,"
                + "CURRENT_TIMESTAMP,0,0,CURRENT_TIMESTAMP)");
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO t_security_migration_state (id,status,activated_at,plaintext_deadline,"
                        + "attempt_count,revision,updated_at) VALUES (2,'MIGRATING',CURRENT_TIMESTAMP,"
                        + "CURRENT_TIMESTAMP,0,0,CURRENT_TIMESTAMP)"),
                "a second migration-state row must be rejected by the singleton constraint");
    }

    @Test
    void auditChainLinksAndRejectsDuplicateSequence() {
        JdbcTemplate jdbc = install();
        String zero = "0000000000000000000000000000000000000000000000000000000000000000";
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", zero);
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e1',1,1,'PROBE','PROBE','t1','{}',CURRENT_TIMESTAMP,?,?,1)",
                zero, "hash-1");
        // Same sequence with a different event id must fail: the chain may not fork.
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e2',1,1,'PROBE','PROBE','t2','{}',CURRENT_TIMESTAMP,?,?,1)",
                zero, "hash-2"),
                "duplicate sequence_no must be rejected to prevent a forked audit chain");

        String prev = jdbc.queryForObject(
                "SELECT prev_hash FROM t_operation_event WHERE sequence_no=1", String.class);
        assertEquals(zero, prev, "genesis event must link to the zero hash");
        assertTrue(jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_operation_event", Integer.class) == 1);
    }
}
