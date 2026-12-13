package com.sqlmanager.service.validation;

import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.service.DestinationIdentityGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/** Durable unresolved repairs survive restart and logical deletion of their owners.
 * Target-scoped callers hold DestinationIdentityGuard while checking and mutating admission. */
@Component
public class ValidationRepairGuard {
    private static final String ACTIVE = "('APPLYING','COMMITTING','VERIFYING','UNKNOWN')";
    private static final String KNOWN = "('PREVIEWED','APPLYING','COMMITTING','VERIFYING','SUCCEEDED','FAILED','INVALIDATED','UNKNOWN')";
    private final JdbcTemplate jdbc;
    private final RuntimeExecutionGate gate;

    public ValidationRepairGuard(JdbcTemplate jdbc, RuntimeExecutionGate gate) {
        this.jdbc = jdbc;
        this.gate = gate;
    }

    public void assertNoUnresolvedRepairs() {
        guarded(() -> {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair WHERE status IN " + ACTIVE, Long.class);
            if (count == null) throw unavailable();
            if (count != 0L) throw protectedState();
        });
    }

    public void assertTaskSafe(Long taskId) {
        guarded(() -> checkTarget(targetFor("SELECT p.dest_source_id FROM t_migration_task t JOIN t_migration_project p ON p.id=t.project_id WHERE t.id=?", taskId)));
    }

    public void assertProjectSafe(Long projectId) {
        guarded(() -> checkTarget(targetFor("SELECT dest_source_id FROM t_migration_project WHERE id=?", projectId)));
    }

    public void assertDataSourceSafe(Long dataSourceId) {
        guarded(() -> {
            List<Long> referencing = jdbc.queryForList("SELECT COUNT(*) FROM t_validation_repair r LEFT JOIN t_migration_task t ON t.id=r.task_id LEFT JOIN t_migration_project p ON p.id=t.project_id WHERE r.status IN "
                    + ACTIVE + " AND (p.src_source_id=? OR p.dest_source_id=? OR p.id IS NULL)", Long.class, dataSourceId, dataSourceId);
            if (referencing.size() != 1 || referencing.get(0) == null) throw unavailable();
            if (referencing.get(0) != 0L) throw protectedState();
            checkTarget(dataSourceId);
        });
    }

    /** Diagnostics deliberately exclude manifests, row keys and row values. */
    public List<Map<String, Object>> diagnostics(Long taskId) {
        gate.assertOwnershipHeld();
        return jdbc.query("SELECT id,status,target_state FROM t_validation_repair WHERE task_id=? ORDER BY create_time DESC,id DESC LIMIT 20", (row, index) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", row.getString(1)); value.put("status", row.getString(2)); value.put("targetState", row.getString(3));
            return value;
        }, taskId);
    }

    private void checkTarget(Long dataSourceId) {
        List<Map<String, Object>> ids = jdbc.queryForList("SELECT p.src_source_id,p.dest_source_id FROM t_validation_repair r LEFT JOIN t_migration_task t ON t.id=r.task_id LEFT JOIN t_migration_project p ON p.id=t.project_id WHERE r.status IN " + ACTIVE);
        if (ids.isEmpty()) return;
        DataSource target = source(dataSourceId);
        for (Map<String, Object> row : ids) {
            for (String field : new String[]{"src_source_id", "dest_source_id"}) {
                Object protectedId = row.get(field);
                if (!(protectedId instanceof Number) || target == null) throw protectedState();
                DataSource reserved = source(((Number) protectedId).longValue());
                if (reserved == null || DestinationIdentityGuard.isSameTarget(target, reserved)) throw protectedState();
            }
        }
    }

    private Long targetFor(String query, Long id) {
        List<Long> ids = jdbc.queryForList(query, Long.class, id);
        return ids.size() == 1 ? ids.get(0) : null;
    }

    private DataSource source(Long id) {
        if (id == null) return null;
        List<DataSource> rows = jdbc.query("SELECT db_type,host,port,db_name FROM t_data_source WHERE id=?", (row, index) -> {
            DataSource source = new DataSource(); source.setId(id);
            source.setDbType(row.getString(1)); source.setHost(row.getString(2));
            source.setPort(row.getInt(3)); source.setDbName(row.getString(4));
            return source;
        }, id);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private void guarded(Runnable operation) {
        try {
            gate.assertOwnershipHeld();
            Long unknown = jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_repair WHERE status IS NULL OR status NOT IN " + KNOWN, Long.class);
            if (unknown == null || unknown != 0L) throw unavailable();
            operation.run();
        }
        catch (ValidationRepairException expected) { throw expected; }
        catch (RuntimeException failure) { throw unavailable(); }
    }

    private static ValidationRepairException protectedState() { return new ValidationRepairException(409, "protected"); }
    private static ValidationRepairException unavailable() { return new ValidationRepairException(503, "unavailable"); }
}
