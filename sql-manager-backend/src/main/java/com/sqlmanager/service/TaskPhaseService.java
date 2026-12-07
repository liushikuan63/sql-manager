package com.sqlmanager.service;

import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.MigrationTask;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Generation-bound facts. The task row lock serializes phase writes with generation changes.
 * Missing rows describe unknown history, even when a legacy task is marked completed. */
@Service
public class TaskPhaseService {
    private static final List<String> PHASES = Arrays.asList("STRUCTURE", "DATA", "CONSTRAINT", "VALIDATION");
    private static final List<String> STATES = Arrays.asList("UNKNOWN", "PENDING", "RUNNING", "SUCCEEDED", "FAILED", "SKIPPED", "INTERRUPTED");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RuntimeExecutionGate gate;

    public TaskPhaseService(JdbcTemplate jdbc, PlatformTransactionManager manager, RuntimeExecutionGate gate) {
        this.jdbc = jdbc;
        this.gate = gate;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(9)
    public void recoverInterrupted() {
        try {
            gate.assertOwnershipHeld();
            jdbc.update("UPDATE t_migration_task_phase SET status='INTERRUPTED',failure_code='PROCESS_INTERRUPTED',update_time=CURRENT_TIMESTAMP WHERE status IN ('PENDING','RUNNING')");
        } catch (RuntimeException failure) {
            gate.failClosed("TASK_PHASE_RECOVERY_FAILED");
            throw failure;
        }
    }

    public void beginMigration(MigrationTask task) {
        // Executed only after the worker's QUEUED -> RUNNING CAS, never on a page read.
        record(task.getId(), task.getExecutionGeneration(), "STRUCTURE", "PENDING", null, null);
        record(task.getId(), task.getExecutionGeneration(), "DATA", Integer.valueOf(1).equals(task.getMigrateMode()) ? "SKIPPED" : "PENDING", null, null);
    }

    public void record(Long taskId, Long generation, String phase, String status, String failureCode, Long reportId) {
        if (!PHASES.contains(phase) || !STATES.contains(status)
                || (failureCode != null && !failureCode.matches("[A-Za-z0-9_.]{1,80}"))) {
            throw new IllegalArgumentException("Invalid task phase fact");
        }
        if (taskId == null || generation == null) throw new IllegalArgumentException("Task phase identity required");
        gate.assertOwnershipHeld();
        transactions.execute(transaction -> {
            List<Long> current = jdbc.query("SELECT execution_generation FROM t_migration_task WHERE id=? AND deleted=0 FOR UPDATE",
                    (row, index) -> row.getLong(1), taskId);
            if (current.size() != 1 || !generation.equals(current.get(0))) {
                throw new IllegalStateException("Task generation changed before phase persistence");
            }
            List<Long> report = jdbc.query("SELECT related_report_id FROM t_migration_task_phase WHERE task_id=? AND execution_generation=? AND phase_code=?",
                    (row, index) -> { long value = row.getLong(1); return row.wasNull() ? null : value; }, taskId, generation, phase);
            // A late terminal write from an older validation cannot replace a newer job.
            if (!report.isEmpty() && reportId != null && report.get(0) != null && report.get(0) > reportId) return null;
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            if (report.isEmpty()) {
                jdbc.update("INSERT INTO t_migration_task_phase(task_id,execution_generation,phase_code,status,failure_code,related_report_id,update_time) VALUES(?,?,?,?,?,?,?)",
                        taskId, generation, phase, status, failureCode, reportId, now);
            } else {
                jdbc.update("UPDATE t_migration_task_phase SET status=?,failure_code=?,related_report_id=?,update_time=? WHERE task_id=? AND execution_generation=? AND phase_code=?",
                        status, failureCode, reportId, now, taskId, generation, phase);
            }
            gate.assertOwnershipHeld();
            return null;
        });
    }

    public void interruptOpen(Long taskId, Long generation, String failureCode) {
        gate.assertOwnershipHeld();
        jdbc.update("UPDATE t_migration_task_phase SET status='INTERRUPTED',failure_code=?,update_time=CURRENT_TIMESTAMP WHERE task_id=? AND execution_generation=? AND status IN ('PENDING','RUNNING')",
                failureCode, taskId, generation);
    }

    public void failRunning(Long taskId, Long generation, String failureCode, boolean unknown) {
        gate.assertOwnershipHeld();
        jdbc.update("UPDATE t_migration_task_phase SET status=?,failure_code=?,update_time=CURRENT_TIMESTAMP WHERE task_id=? AND execution_generation=? AND status='RUNNING'",
                unknown ? "UNKNOWN" : "FAILED", failureCode, taskId, generation);
        interruptOpen(taskId, generation, failureCode);
    }

    public List<Map<String, Object>> view(Long taskId, Long generation) {
        List<Map<String, Object>> stored = jdbc.query("SELECT phase_code,status,failure_code,related_report_id,update_time FROM t_migration_task_phase WHERE task_id=? AND execution_generation=?",
                (row, index) -> {
                    Map<String, Object> fact = new LinkedHashMap<>();
                    fact.put("phase", row.getString(1)); fact.put("status", row.getString(2));
                    fact.put("failureCode", row.getString(3));
                    long report = row.getLong(4); fact.put("relatedReportId", row.wasNull() ? null : report);
                    fact.put("updatedAt", row.getTimestamp(5).toLocalDateTime());
                    return fact;
                }, taskId, generation);
        List<Map<String, Object>> result = new ArrayList<>();
        for (String phase : PHASES) {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("phase", phase); fact.put("status", "UNKNOWN"); fact.put("failureCode", null);
            fact.put("relatedReportId", null); fact.put("updatedAt", null);
            for (Map<String, Object> actual : stored) if (phase.equals(actual.get("phase"))) fact = actual;
            result.add(fact);
        }
        return result;
    }
}
