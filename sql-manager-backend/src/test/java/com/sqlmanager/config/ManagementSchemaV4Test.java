package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ManagementSchemaV4Test {
    @Test
    void freshSchemaPersistsCurrentVersionAndGenerationBoundPhaseIdentity() {
        JdbcDataSource ds = database();
        ManagementSchemaManager manager = manager(ds, false);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        jdbc.update("INSERT INTO t_migration_task_phase(task_id,execution_generation,phase_code,status,update_time) VALUES(9,2,'DATA','SUCCEEDED',CURRENT_TIMESTAMP)");
        assertThrows(RuntimeException.class, () -> jdbc.update("INSERT INTO t_migration_task_phase(task_id,execution_generation,phase_code,status,update_time) VALUES(9,2,'DATA','FAILED',CURRENT_TIMESTAMP)"));
        jdbc.update("INSERT INTO t_migration_task_phase(task_id,execution_generation,phase_code,status,update_time) VALUES(9,3,'DATA','PENDING',CURRENT_TIMESTAMP)");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_task_phase", Integer.class));
        jdbc.update("INSERT INTO t_migration_creation(user_id,idempotency_key,request_hash,create_time) VALUES(1,'request','hash',CURRENT_TIMESTAMP)");
        assertThrows(RuntimeException.class, () -> jdbc.update("INSERT INTO t_migration_creation(user_id,idempotency_key,request_hash,create_time) VALUES(1,'request','hash',CURRENT_TIMESTAMP)"));
        jdbc.update("INSERT INTO t_migration_creation(user_id,idempotency_key,request_hash,create_time) VALUES(2,'request','hash',CURRENT_TIMESTAMP)");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_creation", Integer.class));
    }

    @Test
    void versionThreeUpgradeRequiresOptInAndPreservesUnknownCommitFacts() {
        JdbcDataSource ds = versionThree();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,execution_generation,last_pk_value,failure_code) VALUES(92,1,'s','a','d','b',37,'sensitive-key','commitOutcomeUnknown')");
        Object before = jdbc.queryForList("SELECT * FROM t_migration_task");
        assertThrows(IllegalStateException.class, () -> manager(ds, false).prepareSqlInitialization());
        assertEquals(3, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization();
        script(ds);
        manager.validateAndRecord();
        assertEquals(before, jdbc.queryForList("SELECT * FROM t_migration_task"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_task_phase", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_creation", Integer.class));
        assertEquals(ManagementSchemaManager.CURRENT_VERSION, jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class));
    }

    @Test
    void malformedExistingPhaseTableAndCurrentSchemaMissingPhaseAreRefused() {
        JdbcDataSource ds = versionThree();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_migration_task_phase(task_id BIGINT PRIMARY KEY)");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertEquals(3, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        jdbc.execute("DROP TABLE t_migration_task_phase");
        jdbc.update("UPDATE t_management_schema_version SET schema_version=4,minimum_runtime_version=4");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
    }

    @Test
    void existingCreationContractCannotBeSilentlyRepairedOrOmitted() {
        JdbcDataSource ds = versionThree();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_migration_creation(user_id BIGINT PRIMARY KEY)");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        assertEquals(3, jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class));
        jdbc.execute("DROP TABLE t_migration_creation");
        script(ds);
        jdbc.execute("DROP TABLE t_migration_creation");
        jdbc.update("UPDATE t_management_schema_version SET schema_version=4,minimum_runtime_version=4");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
    }

    @Test
    void repairLedgerMustBeCompleteAndExistingUnknownStateIsPreserved() {
        JdbcDataSource ds = versionThree();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_validation_repair(id VARCHAR(64) PRIMARY KEY)");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
        jdbc.execute("DROP TABLE t_validation_repair");
        ManagementSchemaManager manager = manager(ds, true);
        manager.prepareSqlInitialization(); script(ds); manager.validateAndRecord();
        jdbc.update("INSERT INTO t_validation_repair VALUES('repair',1,2,3,4,'UNKNOWN','UNKNOWN','{}',NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        Object before = jdbc.queryForList("SELECT * FROM t_validation_repair");
        manager(ds, false).prepareSqlInitialization();
        assertEquals(before, jdbc.queryForList("SELECT * FROM t_validation_repair"));
        jdbc.execute("DROP TABLE t_validation_repair");
        assertThrows(IllegalStateException.class, () -> manager(ds, true).prepareSqlInitialization());
    }

    private static JdbcDataSource versionThree() {
        JdbcDataSource ds = database();
        script(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP TABLE IF EXISTS t_etl_run_diagnostics");
        jdbc.execute("DROP TABLE IF EXISTS t_etl_run_reject");
        jdbc.execute("DROP TABLE IF EXISTS t_migration_task_phase");
        jdbc.execute("DROP TABLE IF EXISTS t_migration_creation");
        jdbc.execute("DROP TABLE IF EXISTS t_validation_repair");
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',3,3,CURRENT_TIMESTAMP)");
        return ds;
    }
    private static JdbcDataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:phase-schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
    private static void script(JdbcDataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
    }
    private static ManagementSchemaManager manager(JdbcDataSource ds, boolean enabled) {
        return new ManagementSchemaManager(ds, mock(RuntimeExecutionGate.class), enabled);
    }
}
