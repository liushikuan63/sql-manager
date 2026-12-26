package com.sqlmanager.service.validation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;

/** A preview owns a server-created typed manifest. Each UUID has one target transaction at most.
 * Management configuration locks and the target lease span admission through verification.
 * COMMITTING is committed independently before JDBC commit, so a lost acknowledgement stays protected. */
@Slf4j
@Service
public class ValidationRepairService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate scopeTransaction;
    private final TransactionTemplate ledgerTransaction;
    private final RuntimeExecutionGate gate;
    private final MigrationTaskMapper tasks;
    private final MigrationProjectMapper projects;
    private final DataSourceMapper sources;
    private final ValidationReportMapper reports;
    private final JdbcConnectionFactory connections;
    private final ObjectMapper json;
    private final ValidationJobService jobs;
    private final EtlAdmissionGuard admission;
    private final ValidationRepairGuard protection;
    private final ValidationRepairSnapshot snapshots;

    public ValidationRepairService(JdbcTemplate jdbc, PlatformTransactionManager transactions, RuntimeExecutionGate gate,
            MigrationTaskMapper tasks, MigrationProjectMapper projects, DataSourceMapper sources,
            ValidationReportMapper reports, JdbcConnectionFactory connections, ObjectMapper json,
            ValidationJobService jobs, EtlAdmissionGuard admission, ValidationRepairGuard protection,
            ValidationRepairSnapshot snapshots) {
        this.jdbc = jdbc; this.gate = gate; this.tasks = tasks; this.projects = projects; this.sources = sources;
        this.reports = reports; this.connections = connections; this.json = json; this.jobs = jobs;
        this.admission = admission; this.protection = protection; this.snapshots = snapshots;
        this.scopeTransaction = transaction(transactions);
        this.ledgerTransaction = transaction(transactions);
    }

    private static TransactionTemplate transaction(PlatformTransactionManager transactions) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(8)
    public void recover() {
        try {
            gate.assertOwnershipHeld();
            // An interrupted verification leaves the comparison unknown, but a persisted
            // COMMITTED still proves that the target acknowledged the transaction.
            ledgerTransaction.execute(status -> jdbc.update("UPDATE t_validation_repair SET status='UNKNOWN',"
                    + "target_state=CASE WHEN target_state='COMMITTED' THEN 'COMMITTED' ELSE 'UNKNOWN' END,"
                    + "update_time=? WHERE status IN ('APPLYING','COMMITTING','VERIFYING')",
                    Timestamp.valueOf(LocalDateTime.now())));
        } catch (RuntimeException failure) {
            gate.failClosed("REPAIR_RECOVERY_FAILED");
            throw failure;
        }
    }

    public ValidationRepairView preview(Long reportId, Long actor) {
        gate.assertReady();
        ValidationReport record = reports.selectById(reportId);
        if (record == null) throw problem(404, "reportNotFound");
        return withScope(record.getTaskId(), reportId, scope -> {
            requireReport(jobs.view(scope.report), scope);
            protection.assertTaskSafe(scope.task.getId());
            assertIdle(scope);
            try (EtlAdmissionGuard.LegacyLease ignored = admission.enterLegacy()) {
                ValidationRepairManifest manifest = readSnapshot(scope);
                if (manifest.getChanges().isEmpty()) throw problem(409, "noDifferences");
                manifest.setReportId(reportId);
                manifest.setConfigurationHash(configuration(scope));
                String encoded = encode(manifest);
                if (encoded.getBytes(StandardCharsets.UTF_8).length > 2 * 1024 * 1024) throw problem(422, "limitExceeded");
                String id = UUID.randomUUID().toString();
                LocalDateTime now = LocalDateTime.now();
                ledgerTransaction.execute(status -> {
                    gate.assertOwnershipHeld();
                    if (jdbc.update("INSERT INTO t_validation_repair(id,report_id,task_id,execution_generation,create_by,status,target_state,manifest,create_time,update_time) VALUES(?,?,?,?,?,'PREVIEWED','UNTOUCHED',?,?,?)",
                            id, reportId, scope.task.getId(), scope.task.getExecutionGeneration(), actor, encoded,
                            Timestamp.valueOf(now), Timestamp.valueOf(now)) != 1) throw problem(503, "unavailable");
                    return null;
                });
                return view(required(id, actor));
            }
        });
    }

    public ValidationRepairView apply(String id, Long actor, boolean confirmDedicatedTarget) {
        gate.assertReady();
        Repair observed = required(id, actor);
        if (!"PREVIEWED".equals(observed.status)) return view(observed);
        if (!confirmDedicatedTarget) throw problem(400, "confirmationRequired");
        return withScope(observed.taskId, observed.reportId, scope -> {
            Repair repair = required(id, actor);
            if (!"PREVIEWED".equals(repair.status)) return view(repair);
            protection.assertTaskSafe(scope.task.getId());
            assertIdle(scope);
            try (EtlAdmissionGuard.LegacyLease ignored = admission.enterLegacy()) {
                ValidationRepairManifest manifest = manifest(repair);
                if (!Objects.equals(manifest.getConfigurationHash(), configuration(scope))
                        || !Objects.equals(manifest.getExecutionGeneration(), scope.task.getExecutionGeneration())) {
                    transition(id, "PREVIEWED", "INVALIDATED", "UNTOUCHED", error("snapshotChanged"));
                    return view(required(id, actor));
                }
                transition(id, "PREVIEWED", "APPLYING", "UNTOUCHED", null);
                return execute(repair, manifest, scope, actor);
            }
        });
    }

    public ValidationRepairView detail(String id, Long actor) {
        gate.assertReady();
        return view(required(id, actor));
    }

    public List<ValidationRepairView> history(Long reportId, Long actor) {
        gate.assertReady();
        List<Repair> records = jdbc.query("SELECT * FROM t_validation_repair WHERE report_id=? AND create_by=? ORDER BY CASE WHEN status NOT IN ('PREVIEWED','SUCCEEDED','FAILED','INVALIDATED') THEN 0 ELSE 1 END,update_time DESC,id DESC LIMIT 20",
                (row, index) -> read(row), reportId, actor);
        List<ValidationRepairView> result = new ArrayList<>();
        for (Repair record : records) result.add(view(record));
        return result;
    }

    private ValidationRepairView execute(Repair repair, ValidationRepairManifest manifest, Scope scope, Long actor) {
        Connection source = null;
        Connection target = null;
        boolean commitAttempted = false;
        boolean committed = false;
        try {
            source = open(scope.source, true);
            target = open(scope.target, false);
            ValidationRepairManifest current = snapshots.inspect(source, target, scope.task, scope.source, scope.target);
            if (!sameSnapshot(current, manifest)) throw problem(409, "snapshotChanged");
            snapshots.apply(target, scope.target, scope.task, manifest);
            ValidationRepairManifest compared = snapshots.inspect(source, target, scope.task, scope.source, scope.target);
            requireMatch(compared, manifest);
            // This independent management commit must be acknowledged before target.commit is invoked.
            transition(repair.id, "APPLYING", "COMMITTING", "UNCONFIRMED", null);
            gate.assertOwnershipHeld();
            commitAttempted = true;
            target.commit();
            committed = true;
            transition(repair.id, "COMMITTING", "VERIFYING", "COMMITTED", null);
            boolean closed = finishRead(source) & close(target);
            source = null; target = null;
            if (!closed) throw problem(503, "outcomeUnknown");
            ValidationRepairManifest verified = readSnapshot(scope);
            requireMatch(verified, manifest);
            transition(repair.id, "VERIFYING", "SUCCEEDED", "COMMITTED", success(manifest, verified));
        } catch (Exception failure) {
            log.error("差异修复未完成: repairId={},commitAttempted={},commitAcknowledged={}", repair.id, commitAttempted, committed, failure);
            boolean rolledBack = !commitAttempted && rollback(target);
            boolean closed = finishRead(source) & close(target);
            String state = commitAttempted || !rolledBack || !closed ? "UNKNOWN"
                    : failure instanceof ValidationRepairException && "validation.repairFlow.snapshotChanged".equals(((ValidationRepairException) failure).getMessageKey()) ? "INVALIDATED" : "FAILED";
            String targetState = "UNKNOWN".equals(state) ? (committed ? "COMMITTED" : "UNKNOWN") : "ROLLED_BACK";
            String reason = "UNKNOWN".equals(state) ? "outcomeUnknown"
                    : failure instanceof ValidationRepairException ? ((ValidationRepairException) failure).getMessageKey().substring("validation.repairFlow.".length()) : "executionFailed";
            markFailure(repair.id, state, targetState, error(reason));
        }
        return view(required(repair.id, actor));
    }

    private ValidationRepairManifest readSnapshot(Scope scope) {
        Connection source = null;
        Connection target = null;
        try {
            source = open(scope.source, true);
            target = open(scope.target, true);
            return snapshots.inspect(source, target, scope.task, scope.source, scope.target);
        } catch (ValidationRepairException expected) {
            throw expected;
        } catch (Exception failure) {
            log.error("读取差异修复快照失败: taskId={}", scope.task.getId(), failure);
            throw problem(503, "unavailable");
        } finally {
            boolean closed = finishRead(source) & finishRead(target);
            if (!closed) throw problem(503, "unavailable");
        }
    }

    private Connection open(DataSource dataSource, boolean readOnly) throws Exception {
        Connection connection = connections.getConnection(dataSource);
        try {
            connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            connection.setReadOnly(readOnly);
            connection.setAutoCommit(false);
            return connection;
        } catch (Exception failure) {
            close(connection);
            throw failure;
        }
    }

    private <T> T withScope(Long taskId, Long reportId, Function<Scope, T> action) {
        return scopeTransaction.execute(status -> {
            gate.assertReady();
            MigrationTask observed = tasks.selectById(taskId);
            MigrationProject project = observed == null ? null : projects.selectById(observed.getProjectId());
            if (project == null || project.getSrcSourceId() == null || project.getDestSourceId() == null) throw problem(409, "taskChanged");
            SortedSet<Long> ids = new TreeSet<>(Arrays.asList(project.getSrcSourceId(), project.getDestSourceId()));
            for (Long id : ids) {
                List<Long> locked = jdbc.queryForList("SELECT id FROM t_data_source WHERE id=? AND deleted=0 FOR UPDATE", Long.class, id);
                if (locked.size() != 1) throw problem(409, "taskChanged");
            }
            DataSource source = sources.selectById(project.getSrcSourceId());
            DataSource target = sources.selectById(project.getDestSourceId());
            if (source == null || target == null) throw problem(409, "taskChanged");
            DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(target);
            if (lease == null) throw problem(409, "targetBusy");
            // A migration can target this repair's source through another data-source entry.
            // Both nonblocking leases remain held until the management scope commits.
            try (DestinationIdentityGuard.Lease ignored = lease;
                 DestinationIdentityGuard.Lease sourceLease = DestinationIdentityGuard.tryAcquire(source)) {
                if (sourceLease == null) throw problem(409, "targetBusy");
                lease.releaseAfterTransaction();
                sourceLease.releaseAfterTransaction();
                List<Long> locked = jdbc.queryForList("SELECT id FROM t_migration_project WHERE id=? AND deleted=0 FOR UPDATE", Long.class, project.getId());
                MigrationProject current = projects.selectById(project.getId());
                MigrationTask task = tasks.selectById(taskId);
                if (locked.size() != 1 || current == null || task == null || !Objects.equals(task.getProjectId(), current.getId())
                        || !Objects.equals(current.getSrcSourceId(), source.getId()) || !Objects.equals(current.getDestSourceId(), target.getId())) throw problem(409, "taskChanged");
                if (!Integer.valueOf(3).equals(task.getStatus()) || task.getExecutionGeneration() == null
                        || Integer.valueOf(1).equals(task.getMigrateMode()) || CheckpointManager.hasUnresolvedFailureCode(task.getFailureCode())) throw problem(409, "taskChanged");
                ValidationReport report = reports.selectById(reportId);
                if (report == null || report.getCheckType() == null || !Objects.equals(taskId, report.getTaskId())) throw problem(422, "reportUnsupported");
                MigrationTask physical = repairTask(task, target);
                if (DestinationIdentityGuard.isSameTarget(source, target) && Objects.equals(physical.getSrcTable(), physical.getDestTable())
                        && Objects.equals(namespace(source, physical.getSrcSchema()), namespace(target, physical.getDestSchema()))) throw problem(422, "unsupported");
                return action.apply(new Scope(physical, task, report, current, source, target));
            }
        });
    }

    private void assertIdle(Scope scope) {
        Set<Long> related = new HashSet<>();
        List<Map<String, Object>> active = jdbc.queryForList("SELECT t.id,t.status,t.project_id,p.dest_source_id FROM t_migration_task t JOIN t_migration_project p ON p.id=t.project_id");
        Map<Long, DataSource> endpoints = new HashMap<>();
        for (Map<String, Object> row : active) {
            Long targetId = number(row.get("dest_source_id"));
            DataSource target = endpoints.computeIfAbsent(targetId, sources::selectById);
            if (target == null) throw problem(503, "unavailable");
            if (!DestinationIdentityGuard.isSameTarget(scope.target, target)
                    && !DestinationIdentityGuard.isSameTarget(scope.source, target)) continue;
            related.add(number(row.get("id")));
            if (Arrays.asList(2L, 5L, 7L, 8L).contains(number(row.get("status")))) throw problem(409, "targetBusy");
        }
        if (jobs.hasActiveJobs(related)) throw problem(409, "targetBusy");
        for (Long taskId : related) {
            Long pending = jdbc.queryForObject("SELECT COUNT(*) FROM t_validation_report WHERE task_id=? AND result=0", Long.class, taskId);
            if (pending == null) throw problem(503, "unavailable");
            if (pending != 0) throw problem(409, "targetBusy");
        }
    }

    // 只从已锁定的任务推导实际写入表，报告中的名称仅用于核对。
    private MigrationTask repairTask(MigrationTask task, DataSource target) {
        String schema = ValidationJobService.writeTargetName(target, task.getDestSchema());
        String table = ValidationJobService.writeTargetName(target, task.getDestTable());
        if (Objects.equals(task.getDestSchema(), schema) && Objects.equals(task.getDestTable(), table)) return task;
        MigrationTask physical = json.convertValue(task, MigrationTask.class);
        physical.setDestSchema(schema);
        physical.setDestTable(table);
        return physical;
    }

    private void requireReport(ValidationReportView report, Scope scope) {
        if (report == null || report.isLegacy() || !"SUCCEEDED".equals(report.getStatus()) || !Integer.valueOf(2).equals(report.getResult())
                || !Objects.equals(report.getTaskId(), scope.task.getId()) || report.getScope() == null) throw problem(422, "reportUnsupported");
        Map<String, Object> range = report.getScope();
        if (!(range.get("target") instanceof Map)) throw problem(422, "reportUnsupported");
        Map<?, ?> target = (Map<?, ?>) range.get("target");
        if (scope.targetNameChanged() || target.containsKey("configuredTable")) {
            if (!Objects.equals(target.get("configuredSchema"), scope.configured.getDestSchema())
                    || !Objects.equals(target.get("configuredTable"), scope.configured.getDestTable())) throw problem(422, "reportUnsupported");
        }
        if (!Objects.equals(number(range.get("executionGeneration")), scope.task.getExecutionGeneration())
                || !sameEndpoint(range.get("source"), scope.source, scope.task.getSrcSchema(), scope.task.getSrcTable(), scope.task)
                || !sameEndpoint(range.get("target"), scope.target, scope.task.getDestSchema(), scope.task.getDestTable(), null)) throw problem(409, "taskChanged");
    }

    private boolean sameEndpoint(Object raw, DataSource endpoint, String schema, String table, MigrationTask task) {
        if (!(raw instanceof Map)) return false;
        Map<?, ?> value = (Map<?, ?>) raw;
        boolean same = Objects.equals(number(value.get("dataSourceId")), endpoint.getId())
                && Objects.equals(value.get("dbType"), endpoint.getDbType()) && Objects.equals(value.get("schema"), schema) && Objects.equals(value.get("table"), table);
        return same && (task == null || Objects.equals(value.get("whereCondition"), task.getWhereCondition())
                && Objects.equals(value.get("timeField"), task.getTimeField()) && Objects.equals(value.get("timeStart"), task.getTimeStart()) && Objects.equals(value.get("timeEnd"), task.getTimeEnd()));
    }

    private String configuration(Scope scope) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("taskId", scope.task.getId()); config.put("projectId", scope.project.getId());
        config.put("generation", scope.task.getExecutionGeneration()); config.put("mode", scope.task.getMigrateMode());
        config.put("sourceSchema", scope.task.getSrcSchema()); config.put("sourceTable", scope.task.getSrcTable());
        config.put("targetSchema", scope.task.getDestSchema()); config.put("targetTable", scope.task.getDestTable());
        // 旧 PREVIEWED 只绑定了配置名；实际名称有变化时让原清单失效。
        if (scope.targetNameChanged()) {
            config.put("configuredSchema", scope.configured.getDestSchema());
            config.put("configuredTable", scope.configured.getDestTable());
        }
        config.put("where", scope.task.getWhereCondition()); config.put("timeField", scope.task.getTimeField());
        config.put("timeStart", scope.task.getTimeStart()); config.put("timeEnd", scope.task.getTimeEnd());
        config.put("source", endpointConfiguration(scope.source)); config.put("target", endpointConfiguration(scope.target));
        return snapshots.hash(config);
    }

    private Map<String, Object> endpointConfiguration(DataSource endpoint) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", endpoint.getId()); value.put("identity", DestinationIdentityGuard.fingerprint(endpoint));
        value.put("database", endpoint.getDbName()); value.put("username", endpoint.getUsername());
        value.put("credentialHash", snapshots.hash(endpoint.getPassword())); value.put("charset", endpoint.getCharset());
        return value;
    }

    private boolean sameSnapshot(ValidationRepairManifest current, ValidationRepairManifest expected) {
        return Objects.equals(current.getSourceHash(), expected.getSourceHash()) && Objects.equals(current.getTargetHash(), expected.getTargetHash())
                && Objects.equals(current.getColumns(), expected.getColumns()) && Objects.equals(current.getPrimaryKey(), expected.getPrimaryKey())
                && Objects.equals(current.getChanges(), expected.getChanges());
    }

    private void requireMatch(ValidationRepairManifest current, ValidationRepairManifest expected) {
        if (!Objects.equals(current.getSourceHash(), expected.getSourceHash()) || !Objects.equals(current.getSourceHash(), current.getTargetHash())
                || !Objects.equals(current.getColumns(), expected.getColumns())) throw problem(409, "snapshotChanged");
    }

    private void transition(String id, String before, String after, String target, Map<String, Object> result) {
        try {
            ledgerTransaction.execute(status -> {
                gate.assertOwnershipHeld();
                if (jdbc.update("UPDATE t_validation_repair SET status=?,target_state=?,result_json=?,update_time=? WHERE id=? AND status=?",
                        after, target, result == null ? null : encode(result), Timestamp.valueOf(LocalDateTime.now()), id, before) != 1) throw problem(409, "protected");
                return null;
            });
        } catch (RuntimeException failure) {
            // One independent read reconciles a lost management acknowledgement without replaying target DML.
            Repair saved = find(id);
            if (saved == null || !after.equals(saved.status) || !target.equals(saved.targetState)) throw problem(503, "unavailable");
        }
    }

    private void markFailure(String id, String state, String target, Map<String, Object> result) {
        try {
            ledgerTransaction.execute(status -> {
                gate.assertOwnershipHeld();
                if (jdbc.update("UPDATE t_validation_repair SET status=?,target_state=?,result_json=?,update_time=? WHERE id=? AND status IN ('APPLYING','COMMITTING','VERIFYING')",
                        state, target, encode(result), Timestamp.valueOf(LocalDateTime.now()), id) != 1) throw problem(503, "unavailable");
                return null;
            });
        } catch (RuntimeException failure) {
            Repair saved = find(id);
            if (saved == null || !state.equals(saved.status) || !target.equals(saved.targetState)) throw problem(503, "unavailable");
        }
    }

    private Map<String, Object> success(ValidationRepairManifest manifest, ValidationRepairManifest verified) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String operation : Arrays.asList("INSERT", "UPDATE", "DELETE")) {
            result.put(operation.toLowerCase(Locale.ROOT) + "Count", manifest.getChanges().stream().filter(change -> operation.equals(change.getOperation())).count());
        }
        result.put("verification", "MATCH"); result.put("verifiedRows", verified.getSourceRows());
        result.put("verifiedColumns", verified.getColumns().size()); result.put("finishedAt", LocalDateTime.now().toString());
        result.put("consistency", "LIVE_READS_NO_SHARED_SNAPSHOT");
        return result;
    }

    private Map<String, Object> error(String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("errorKey", "validation.repairFlow." + reason); result.put("finishedAt", LocalDateTime.now().toString());
        return result;
    }

    private Repair required(String id, Long actor) {
        if (id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw problem(404, "notFound");
        Repair repair = find(id);
        if (repair == null) throw problem(404, "notFound");
        if (!Objects.equals(repair.actor, actor)) throw problem(403, "forbidden");
        return repair;
    }

    private Repair find(String id) {
        List<Repair> rows = jdbc.query("SELECT * FROM t_validation_repair WHERE id=?", (row, index) -> read(row), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Repair read(java.sql.ResultSet row) throws java.sql.SQLException {
        Repair repair = new Repair();
        repair.id = row.getString("id"); repair.reportId = row.getLong("report_id"); repair.taskId = row.getLong("task_id");
        repair.generation = row.getLong("execution_generation"); repair.actor = row.getLong("create_by");
        repair.status = row.getString("status"); repair.targetState = row.getString("target_state");
        repair.manifest = row.getString("manifest"); repair.result = row.getString("result_json");
        repair.created = row.getTimestamp("create_time").toLocalDateTime().toString();
        repair.updated = row.getTimestamp("update_time").toLocalDateTime().toString();
        return repair;
    }

    private ValidationRepairManifest manifest(Repair repair) {
        try {
            ValidationRepairManifest value = json.readValue(repair.manifest, ValidationRepairManifest.class);
            if (value.getVersion() != 1 || !Objects.equals(value.getTaskId(), repair.taskId) || !Objects.equals(value.getReportId(), repair.reportId)
                    || !Objects.equals(value.getExecutionGeneration(), repair.generation)) throw problem(503, "unavailable");
            return value;
        } catch (Exception failure) { throw problem(503, "unavailable"); }
    }

    private ValidationRepairView view(Repair repair) {
        ValidationRepairManifest manifest = manifest(repair);
        ValidationRepairView view = new ValidationRepairView();
        view.setId(repair.id); view.setReportId(repair.reportId); view.setTaskId(repair.taskId); view.setExecutionGeneration(repair.generation);
        view.setStatus(repair.status); view.setTargetState(repair.targetState); view.setCreateTime(repair.created); view.setUpdateTime(repair.updated);
        view.setSourceRows(manifest.getSourceRows()); view.setTargetRows(manifest.getTargetRows());
        view.setColumns(manifest.getColumns()); view.setChanges(manifest.getChanges());
        view.setRowLimit(ValidationRepairSnapshot.ROW_LIMIT); view.setChangeLimit(ValidationRepairSnapshot.CHANGE_LIMIT);
        try { view.setResult(repair.result == null ? Collections.emptyMap() : json.readValue(repair.result, new TypeReference<Map<String, Object>>() { })); }
        catch (Exception invalid) { throw problem(503, "unavailable"); }
        return view;
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw problem(503, "unavailable"); }
    }

    private boolean rollback(Connection connection) {
        if (connection == null) return true;
        try { connection.rollback(); return true; }
        catch (Exception failure) { log.error("差异修复回滚未确认", failure); return false; }
    }
    private boolean close(Connection connection) {
        if (connection == null) return true;
        try { connection.close(); return true; }
        catch (Exception failure) { log.error("差异修复连接关闭未确认", failure); return false; }
    }
    private boolean finishRead(Connection connection) { return rollback(connection) & close(connection); }
    private static Long number(Object value) { return value instanceof Number ? ((Number) value).longValue() : null; }
    private static String namespace(DataSource source, String schema) {
        return schema == null || schema.isEmpty() ? "MYSQL".equals(source.getDbType()) ? source.getDbName() : "public" : schema;
    }
    private static ValidationRepairException problem(int status, String key) { return new ValidationRepairException(status, key); }

    private static final class Scope {
        final MigrationTask task; final MigrationProject project; final DataSource source; final DataSource target;
        final MigrationTask configured;
        final ValidationReport report;
        Scope(MigrationTask task, MigrationTask configured, ValidationReport report, MigrationProject project, DataSource source, DataSource target) {
            this.task = task; this.project = project; this.source = source; this.target = target;
            this.configured = configured; this.report = report;
        }

        boolean targetNameChanged() {
            return !Objects.equals(task.getDestSchema(), configured.getDestSchema())
                    || !Objects.equals(task.getDestTable(), configured.getDestTable());
        }
    }
    private static final class Repair {
        String id, status, targetState, manifest, result, created, updated;
        Long reportId, taskId, generation, actor;
    }
}
