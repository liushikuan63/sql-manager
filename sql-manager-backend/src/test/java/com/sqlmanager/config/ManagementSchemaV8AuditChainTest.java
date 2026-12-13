package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit-chain backfill behaviour. The important property is not that genesis gets created, but
 * that an inconsistent or tampered chain is DETECTED instead of being silently rebuilt.
 */
class ManagementSchemaV8AuditChainTest {

    private static JdbcDataSource migratedDatabase() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8ac-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_security_migration_state (id,status,activated_at,plaintext_deadline,"
                + "attempt_count,revision,updated_at) VALUES (1,'MARKER_ADVANCED',CURRENT_TIMESTAMP,"
                + "CURRENT_TIMESTAMP,0,0,CURRENT_TIMESTAMP)");
        return dataSource;
    }

    @Test
    void emptyChainGetsGenesis() {
        JdbcDataSource dataSource = migratedDatabase();
        ManagementSchemaV8Backfill.Result result =
                new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        assertTrue(result.complete);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_event_head", Integer.class).intValue());
        assertEquals(ManagementSchemaV8Backfill.ZERO_HASH, jdbc.queryForObject(
                "SELECT last_hash FROM t_operation_event_head WHERE id=1", String.class));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT last_sequence FROM t_operation_event_head WHERE id=1", Long.class).longValue());
    }

    @Test
    void genesisIsNotRewrittenOnSecondRun() {
        JdbcDataSource dataSource = migratedDatabase();
        ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);
        backfill.initializeAuditChain();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e1',1,1,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                ManagementSchemaV8Backfill.ZERO_HASH, "hash1");
        jdbc.update("UPDATE t_operation_event_head SET last_sequence=1,last_hash='hash1' WHERE id=1");

        ManagementSchemaV8Backfill.Result second = backfill.initializeAuditChain();
        assertTrue(second.complete, "a valid chain must verify");
        assertEquals(1L, jdbc.queryForObject(
                "SELECT last_sequence FROM t_operation_event_head WHERE id=1", Long.class).longValue(),
                "genesis must not be rewritten over existing progress");
    }

    @Test
    void eventsWithoutHeadAreReportedCorruptNotRebuilt() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e1',1,1,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                ManagementSchemaV8Backfill.ZERO_HASH, "hash1");

        ManagementSchemaV8Backfill.Result result =
                new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        assertFalse(result.complete, "orphaned events must not be accepted");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_event_head", Integer.class)
                .intValue(), "a head must NOT be fabricated");
        assertEquals("CORRUPT", jdbc.queryForObject(
                "SELECT status FROM t_security_migration_state WHERE id=1", String.class));
    }

    @Test
    void tamperedLinkIsDetected() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e1',1,1,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                ManagementSchemaV8Backfill.ZERO_HASH, "hash1");
        // Break the link: sequence 2 must point at hash1, not at a wrong hash.
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e2',2,1,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                "WRONG-PREV", "hash2");
        jdbc.update("UPDATE t_operation_event_head SET last_sequence=2,last_hash='hash2' WHERE id=1");

        ManagementSchemaV8Backfill.Result result =
                new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        assertFalse(result.complete, "a broken prev_hash link must fail verification");
        assertEquals("CORRUPT", jdbc.queryForObject(
                "SELECT status FROM t_security_migration_state WHERE id=1", String.class));
    }

    @Test
    void headDisagreeingWithLastEventIsDetected() {
        JdbcDataSource dataSource = migratedDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        jdbc.update("INSERT INTO t_operation_event (event_id,sequence_no,actor_id,action,target_type,"
                        + "target_id,detail_json,occurred_at,prev_hash,event_hash,algorithm_version)"
                        + " VALUES ('e1',1,1,'A','T','1','{}',CURRENT_TIMESTAMP,?,?,1)",
                ManagementSchemaV8Backfill.ZERO_HASH, "hash1");
        // Head claims a different hash than the last event actually has.
        jdbc.update("UPDATE t_operation_event_head SET last_sequence=1,last_hash='not-hash1' WHERE id=1");

        ManagementSchemaV8Backfill.Result result =
                new ManagementSchemaV8Backfill(dataSource).initializeAuditChain();
        assertFalse(result.complete, "head/last-event disagreement must fail");
        assertEquals("CORRUPT", jdbc.queryForObject(
                "SELECT status FROM t_security_migration_state WHERE id=1", String.class));
    }
}
