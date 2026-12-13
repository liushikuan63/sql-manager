package com.sqlmanager.service;

import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.MigrationTask;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TaskPhaseServiceTest {
    private JdbcTemplate jdbc;
    private TaskPhaseService service;

    @BeforeEach
    void setup() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:task-phases-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,execution_generation) VALUES(1,2,'s','a','d','b',3,7)");
        service = new TaskPhaseService(jdbc, new DataSourceTransactionManager(dataSource), TestExecutionGate.ready());
    }

    @Test
    void legacyCompletedTaskHasFourUnknownPhasesAndReadDoesNotCreateHistory() {
        for (Map<String, Object> phase : service.view(1L, 7L)) assertEquals("UNKNOWN", phase.get("status"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_migration_task_phase", Integer.class));
    }

    @Test
    void staleGenerationCannotOverwriteFactsAndRestartInterruptsOnlyOpenRecords() {
        service.record(1L, 7L, "STRUCTURE", "SUCCEEDED", null, null);
        service.record(1L, 7L, "DATA", "RUNNING", null, null);
        service.record(1L, 7L, "CONSTRAINT", "PENDING", null, null);
        jdbc.update("UPDATE t_migration_task SET execution_generation=8 WHERE id=1");
        assertThrows(IllegalStateException.class, () -> service.record(1L, 7L, "DATA", "SUCCEEDED", null, null));
        service.recoverInterrupted();
        assertEquals("SUCCEEDED", fact("STRUCTURE", 7L).get("status"));
        assertEquals("INTERRUPTED", fact("DATA", 7L).get("status"));
        assertEquals("INTERRUPTED", fact("CONSTRAINT", 7L).get("status"));
        assertEquals("UNKNOWN", fact("DATA", 8L).get("status"));
    }

    @Test
    void newestValidationOwnsPhaseAndDataDifferencesDoNotChangeExecutionFact() {
        service.record(1L, 7L, "VALIDATION", "SUCCEEDED", null, 41L);
        service.record(1L, 7L, "VALIDATION", "PENDING", null, 42L);
        service.record(1L, 7L, "VALIDATION", "FAILED", "VALIDATION_FAILED", 41L);
        assertEquals("PENDING", fact("VALIDATION", 7L).get("status"));
        assertEquals(42L, fact("VALIDATION", 7L).get("relatedReportId"));
        service.record(1L, 7L, "VALIDATION", "SUCCEEDED", null, 42L);
        assertEquals("SUCCEEDED", fact("VALIDATION", 7L).get("status"));
    }

    @Test
    void onlyClaimedMigrationCreatesPendingFactsAndUnknownOutcomeStaysUnknown() {
        MigrationTask task = new MigrationTask(); task.setId(1L); task.setExecutionGeneration(7L); task.setMigrateMode(1);
        service.beginMigration(task);
        assertEquals("SKIPPED", fact("DATA", 7L).get("status"));
        service.record(1L, 7L, "STRUCTURE", "RUNNING", null, null);
        service.failRunning(1L, 7L, "commitOutcomeUnknown", true);
        assertEquals("UNKNOWN", fact("STRUCTURE", 7L).get("status"));
        assertEquals("commitOutcomeUnknown", fact("STRUCTURE", 7L).get("failureCode"));
        assertEquals("UNKNOWN", fact("CONSTRAINT", 7L).get("status"));
    }

    private Map<String, Object> fact(String code, Long generation) {
        List<Map<String, Object>> phases = service.view(1L, generation);
        return phases.stream().filter(phase -> code.equals(phase.get("phase"))).findFirst().get();
    }
}
