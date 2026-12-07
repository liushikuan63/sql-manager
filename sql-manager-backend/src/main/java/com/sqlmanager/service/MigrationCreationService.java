package com.sqlmanager.service;

import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import lombok.Data;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** One management transaction commits the request key, project and every checked task. */
@Service
public class MigrationCreationService {
    private final MigrationPreflightService preflight;
    private final MigrationProjectMapper projects;
    private final MigrationTaskMapper tasks;
    private final DataSourceMapper sources;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RuntimeExecutionGate gate;
    private final ValidationRepairGuard repairs;

    public MigrationCreationService(MigrationPreflightService preflight, MigrationProjectMapper projects,
            MigrationTaskMapper tasks, DataSourceMapper sources, JdbcTemplate jdbc,
            PlatformTransactionManager manager, RuntimeExecutionGate gate, ValidationRepairGuard repairs) {
        this.preflight = preflight; this.projects = projects; this.tasks = tasks; this.sources = sources;
        this.jdbc = jdbc; this.transaction = new TransactionTemplate(manager); this.gate = gate; this.repairs = repairs;
        this.transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Map<String, Object> create(Request request, Long userId) {
        if (request == null || userId == null || request.getIdempotencyKey() == null
                || !request.getIdempotencyKey().matches("[A-Za-z0-9_-]{16,64}")
                || request.getExpectedHash() == null || !request.getExpectedHash().matches("[0-9a-f]{64}"))
            throw MigrationPreflightService.problem(400, "m3.invalidRequest", "缺少有效的预检摘要或创建幂等键");
        MigrationConfiguration configuration = preflight.normalize(request.getConfiguration());
        String requestHash = preflight.hash(Arrays.asList(configuration, request.getExpectedHash()));
        Map<String, Object> existing = replay(userId, request.getIdempotencyKey(), requestHash, configuration.getTasks().size());
        if (existing != null) return existing;
        try {
            return transaction.execute(status -> {
                gate.assertReady();
                jdbc.update("INSERT INTO t_migration_creation(user_id,idempotency_key,request_hash,project_id,create_time)"
                        + " VALUES(?,?,?,NULL,CURRENT_TIMESTAMP)", userId, request.getIdempotencyKey(), requestHash);
                Long sourceId = configuration.getProject().getSrcSourceId();
                Long targetId = configuration.getProject().getDestSourceId();
                DataSource first = sources.selectActiveByIdForUpdate(Math.min(sourceId, targetId));
                DataSource second = sources.selectActiveByIdForUpdate(Math.max(sourceId, targetId));
                if (first == null || second == null)
                    throw MigrationPreflightService.problem(404, "m3.sourceMissing", "源数据源或目标数据源不存在");
                DataSource destination = Objects.equals(first.getId(), targetId) ? first : second;
                try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(destination)) {
                    if (lease == null) throw MigrationPreflightService.problem(409, "validation.targetBusy", "目标正在处理其它操作，请稍后重试");
                    lease.releaseAfterTransaction();
                    repairs.assertDataSourceSafe(targetId);
                    MigrationPreflightService.Report checked = preflight.inspect(configuration);
                    if (!checked.isValid())
                        throw MigrationPreflightService.problem(422, "m3.preflightFailed", "实时预检未通过，请修正后重新预检");
                    if (!request.getExpectedHash().equals(checked.getPlanHash()))
                        throw MigrationPreflightService.problem(409, "m3.preflightChanged", "数据源配置、元数据或迁移范围已变化，请重新预检");
                    MigrationConfiguration normalized = checked.getConfiguration();
                    MigrationProject project = normalized.getProject().entity(userId);
                    if (projects.insert(project) != 1 || project.getId() == null) throw new IllegalStateException("Project insertion not confirmed");
                    for (MigrationConfiguration.Task task : normalized.getTasks()) {
                        MigrationTask entity = task.entity(project.getId());
                        if (tasks.insert(entity) != 1 || entity.getId() == null) throw new IllegalStateException("Task insertion not confirmed");
                    }
                    if (jdbc.update("UPDATE t_migration_creation SET project_id=? WHERE user_id=? AND idempotency_key=? AND project_id IS NULL",
                            project.getId(), userId, request.getIdempotencyKey()) != 1) throw new IllegalStateException("Creation acknowledgement not confirmed");
                    gate.assertReady();
                    return result(project.getId(), normalized.getTasks().size(), false);
                }
            });
        } catch (DuplicateKeyException duplicate) {
            Map<String, Object> committed = replay(userId, request.getIdempotencyKey(), requestHash, configuration.getTasks().size());
            if (committed != null) return committed;
            throw MigrationPreflightService.problem(409, "m3.creationPending", "创建申请正在处理中，请使用相同幂等键重试");
        }
    }

    private Map<String, Object> replay(Long userId, String key, String hash, int count) {
        List<Map<String, Object>> records = jdbc.queryForList("SELECT request_hash,project_id FROM t_migration_creation WHERE user_id=? AND idempotency_key=?", userId, key);
        if (records.isEmpty()) return null;
        Map<String, Object> row = records.get(0);
        if (!hash.equals(row.get("request_hash")))
            throw MigrationPreflightService.problem(409, "m3.idempotencyConflict", "该幂等键已经用于不同的迁移配置");
        Object projectId = row.get("project_id");
        if (!(projectId instanceof Number)) throw MigrationPreflightService.problem(409, "m3.creationPending", "创建申请尚未确认完成，请使用相同幂等键重试");
        Long id = ((Number) projectId).longValue();
        if (projects.selectById(id) == null) throw MigrationPreflightService.problem(410, "m3.projectDeleted", "该创建申请对应的项目已被删除");
        return result(id, count, true);
    }

    private Map<String, Object> result(Long id, int count, boolean replayed) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id); result.put("taskCount", count); result.put("replayed", replayed);
        return result;
    }

    @Data
    public static class Request {
        private MigrationConfiguration configuration;
        private String expectedHash;
        private String idempotencyKey;
    }
}
