package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.entity.MigrationShardCkpt;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 启动时孤儿任务恢复
 *
 * 背景：迁移任务在 worker 线程中执行，任务状态（运行中=2 / 排队中=7）仅存在于
 * 当前 JVM 的线程池与内存上下文中。后端进程重启（或异常崩溃）后，这些任务在
 * 数据库中仍停留在"运行中/排队中"，但实际已无线程在执行，形成"僵尸任务"，
 * 前端会持续显示为运行中。
 *
 * 恢复策略：应用启动完成后，将没有待确认提交的 status IN (2,7) 任务重置为
 * "待执行(1)"，处于取消中(8)的普通任务收尾为已取消(6)。检测到 commitPending
 * 或分片提交中记录时转为 commitOutcomeUnknown 并禁止自动重试，等待人工核对。
 */
@Slf4j
@Service
public class TaskRecoveryService {

    private final java.util.concurrent.atomic.AtomicBoolean recoveryStarted = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean postRecoveryStarted = new java.util.concurrent.atomic.AtomicBoolean();

    private static final String PENDING_SHARD_TASK_IDS_SQL =
            "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3";
    private static final String SHARD_CHECKPOINT_TABLE = "t_migration_shard_ckpt";
    private static final Pattern EXPLICIT_MISSING_SHARD_TABLE = Pattern.compile(
            "(?i)(?:(?:\\btable\\b|\\brelation\\b|\\bobject\\s+name\\b|表)[^\\r\\n]{0,160}"
                    + SHARD_CHECKPOINT_TABLE
                    + "[^\\r\\n]{0,120}(?:does(?:n't| not) exist|not found|不存在|未找到)"
                    + "|(?:unknown\\s+table|invalid\\s+object\\s+name)[^\\r\\n]{0,120}"
                    + SHARD_CHECKPOINT_TABLE + ")");

    @Autowired
    private com.sqlmanager.config.RuntimeExecutionGate executionGate;

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private MigrationShardCkptMapper shardCkptMapper;

    @Autowired
    private RowCountPrefetchService rowCountPrefetchService;

    @Autowired
    private TaskController taskController;

    /**
     * v3.21：WebSocket 事件端点——启动恢复/审计的状态变更同步广播。
     * 启动时刻通常无在线客户端（WS 尚未连入），此处事件用于同步恢复后的
     * 状态；推送失败不影响恢复流程。本服务不提供多实例 owner/lease 保证。
     */
    @Autowired
    private WsEventEndpoint wsEventEndpoint;

    /** v3.18：启动后是否自动执行尚未完成迁移任务（待执行1/失败4/已暂停5）；默认 false 更安全，需显式开启 */
    @Value("${migration.auto-resume-pending-on-startup:false}")
    private boolean autoResumePendingOnStartup;

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(10)
    public void recoverOrphanTasks() {
        try {
            executionGate.assertOwnershipHeld();
            if (!recoveryStarted.compareAndSet(false, true)) { return; }
            Set<Long> shardCommitPendingTaskIds = new LinkedHashSet<>();
            List<MigrationShardCkpt> pendingShardCommits;
            try {
                pendingShardCommits = shardCkptMapper.selectList(
                        new LambdaQueryWrapper<MigrationShardCkpt>()
                                .eq(MigrationShardCkpt::getStatus, 3));
            } catch (RuntimeException e) {
                if (isMissingShardCheckpointTable(e)) {
                    throw new IllegalStateException(
                            "管理库缺少 t_migration_shard_ckpt；请备份后临时启用 "
                                    + "APP_SCHEMA_MIGRATION_ENABLED 完成升级，再重启应用",
                            e);
                }
                throw e;
            }
            for (MigrationShardCkpt shard : pendingShardCommits) {
                if (shard.getTaskId() != null) {
                    shardCommitPendingTaskIds.add(shard.getTaskId());
                }
            }

            // A control request can move a task between RUNNING/QUEUED and
            // PAUSED/CANCELLING while startup recovery is executing. Match every
            // non-completed state in one SQL predicate so that transition cannot
            // make a durable commit intent fall through to ordinary recovery.
            taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 1, 2, 4, 5, 6, 7, 8)
                    .eq(MigrationTask::getFailureCode, CheckpointManager.COMMIT_PENDING_CODE)
                    .set(MigrationTask::getStatus, 4)
                    .set(MigrationTask::getFailureCode, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                    .set(MigrationTask::getLastError,
                            "目标库提交结果无法确认，禁止自动重试，请人工核对目标表和断点")
                    .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
            if (!shardCommitPendingTaskIds.isEmpty()) {
                taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .in(MigrationTask::getStatus, 1, 2, 4, 5, 6, 7, 8)
                        .in(MigrationTask::getId, shardCommitPendingTaskIds)
                        .set(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getFailureCode, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                        .set(MigrationTask::getLastError,
                                "目标库分片提交结果无法确认，禁止自动重试，请人工核对目标表和断点")
                        .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
            }
            LambdaUpdateWrapper<MigrationTask> finalizeCancellation =
                    new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getStatus, 8)
                    .and(w -> w.isNull(MigrationTask::getFailureCode)
                            .or().notIn(MigrationTask::getFailureCode,
                                    CheckpointManager.COMMIT_PENDING_CODE,
                                    CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE))
                    .set(MigrationTask::getStatus, 6)
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null)
                    .set(MigrationTask::getEndTime, java.time.LocalDateTime.now());
            if (!shardCommitPendingTaskIds.isEmpty()) {
                finalizeCancellation.notIn(MigrationTask::getId, shardCommitPendingTaskIds);
            }
            // Use a statement-time predicate in addition to the startup
            // snapshot. A shard intent written after selectList must still
            // prevent CANCELLING from being finalized as safely cancelled.
            finalizeCancellation.notInSql(MigrationTask::getId, PENDING_SHARD_TASK_IDS_SQL);
            taskMapper.update(null, finalizeCancellation);
            // Isolate shard intents that appeared after the initial query but
            // before cancellation finalization. This second sweep also leaves
            // them in a durable state that every execution entry point rejects.
            taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 1, 2, 4, 5, 6, 7, 8)
                    .inSql(MigrationTask::getId, PENDING_SHARD_TASK_IDS_SQL)
                    .set(MigrationTask::getStatus, 4)
                    .set(MigrationTask::getFailureCode,
                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                    .set(MigrationTask::getLastError,
                            "目标库分片提交结果无法确认，禁止自动重试，请人工核对目标表和断点")
                    .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
            List<MigrationTask> interrupted = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 2, 7));
            if (!interrupted.isEmpty()) {
                List<MigrationTask> recovered = new ArrayList<>();
                List<MigrationTask> commitUnknown = new ArrayList<>();
                String reason = "系统重启导致任务中断，已重置为待执行（断点保留，重新启动可续传）";
                for (MigrationTask task : interrupted) {
                    boolean requiresReconciliation = CheckpointManager.COMMIT_PENDING_CODE.equals(task.getFailureCode())
                            || CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE.equals(task.getFailureCode())
                            || shardCommitPendingTaskIds.contains(task.getId());
                    String recoveryReason = requiresReconciliation
                            ? "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试"
                            : reason;
                    // A task may be claimed by another node after the snapshot above.
                    // Keep the status predicate in this per-task CAS and only notify
                    // clients about records this process actually recovered.
                    LambdaUpdateWrapper<MigrationTask> recoveryUpdate =
                            new LambdaUpdateWrapper<MigrationTask>()
                                    .eq(MigrationTask::getId, task.getId())
                                    .in(MigrationTask::getStatus, 2, 7);
                    if (!requiresReconciliation) {
                        // If a live worker records an intent after our SELECT, this
                        // CAS must not overwrite it with restartInterrupted.
                        recoveryUpdate.and(w -> w.isNull(MigrationTask::getFailureCode)
                                .or().notIn(MigrationTask::getFailureCode,
                                        CheckpointManager.COMMIT_PENDING_CODE,
                                        CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE));
                        recoveryUpdate.notInSql(MigrationTask::getId,
                                PENDING_SHARD_TASK_IDS_SQL);
                    }
                    int updated = taskMapper.update(null, recoveryUpdate
                            .set(MigrationTask::getStatus, requiresReconciliation ? 4 : 1)
                            .set(MigrationTask::getFailureCode, requiresReconciliation
                                    ? CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE : "restartInterrupted")
                            .set(MigrationTask::getFailureArgs,
                                    requiresReconciliation ? task.getFailureArgs() : null)
                            .set(requiresReconciliation, MigrationTask::getEndTime,
                                    java.time.LocalDateTime.now())
                            .set(MigrationTask::getLastError, recoveryReason));
                    if (updated == 0 && !requiresReconciliation) {
                        // Close the SELECT -> UPDATE race: a commit marker that
                        // appeared after the snapshot is isolated instead of being
                        // left as an apparently running orphan.
                        int isolated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                .eq(MigrationTask::getId, task.getId())
                                .in(MigrationTask::getStatus, 2, 7)
                                .in(MigrationTask::getFailureCode,
                                        CheckpointManager.COMMIT_PENDING_CODE,
                                        CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                                .set(MigrationTask::getStatus, 4)
                                .set(MigrationTask::getFailureCode,
                                        CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                                .set(MigrationTask::getLastError,
                                        "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试")
                                .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
                        if (isolated == 1) {
                            requiresReconciliation = true;
                            recoveryReason = "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试";
                            updated = 1;
                        } else {
                            isolated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                    .eq(MigrationTask::getId, task.getId())
                                    .in(MigrationTask::getStatus, 2, 7)
                                    .inSql(MigrationTask::getId, PENDING_SHARD_TASK_IDS_SQL)
                                    .set(MigrationTask::getStatus, 4)
                                    .set(MigrationTask::getFailureCode,
                                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                                    .set(MigrationTask::getLastError,
                                            "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试")
                                    .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
                            if (isolated == 1) {
                                requiresReconciliation = true;
                                recoveryReason = "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试";
                                updated = 1;
                            }
                        }
                    }
                    if (updated == 1) {
                        if (requiresReconciliation) {
                            commitUnknown.add(task);
                        } else {
                            recovered.add(task);
                        }
                    }
                }
                if (recovered.isEmpty() && commitUnknown.isEmpty()) {
                    log.info("启动恢复：候选任务状态已被并发修改，无需处理");
                } else {
                    log.warn("启动恢复：{} 个普通中断任务已重置为待执行，{} 个提交结果未知任务已阻止重试",
                            recovered.size(), commitUnknown.size());
                    try {
                        for (MigrationTask task : recovered) {
                            wsEventEndpoint.publishTaskStatus(task.getId(), task.getProjectId(), task.getSrcTable(),
                                    1, task.getMigratedRows(), task.getTotalRows(), null,
                                    "restartInterrupted", null);
                        }
                        for (MigrationTask task : commitUnknown) {
                            wsEventEndpoint.publishTaskStatus(task.getId(), task.getProjectId(), task.getSrcTable(),
                                    4, task.getMigratedRows(), task.getTotalRows(),
                                    "系统在目标库批次提交与断点确认之间中断，提交结果需要人工核对，禁止自动重试",
                                    CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE, null);
                        }
                    } catch (Exception ex) {
                        log.warn("启动恢复事件广播失败（忽略）: {}", ex.getMessage());
                    }
                }
            } else {
                log.info("启动恢复：未发现需要处理的孤儿任务");
            }

            // 假完成任务审计：历史版本缺陷或异常路径可能将数据未迁移完的任务误标为"已完成"
            // （已迁移行数 < 源表总行数），启动时统一降级为需人工核对的失败。
            // 历史完成流程已经清除了断点，不能把目标端部分数据从头自动重放。
            auditFakeCompletedTasks();
            executionGate.assertOwnershipHeld();
            executionGate.complete(com.sqlmanager.config.RuntimeExecutionGate.Stage.TASK_RECOVERY_COMPLETE);
        } catch (Exception e) {
            executionGate.failClosed("TASK_RECOVERY_FAILED");
            log.error("启动恢复失败，已阻止应用进入可执行状态；请修复管理库连接、权限或超时后重启", e);
            throw new IllegalStateException(
                    "启动恢复失败，无法确认待处理的提交意图，应用已拒绝进入可执行状态", e);
        }
    }

    /** External IO must wait for BOTH independent recovery phases, not just this service. */
    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(30)
    public void resumeRecoveredWork() {
        try {
            executionGate.assertReady();
            if (!postRecoveryStarted.compareAndSet(false, true)) { return; }
            // 补偿预统计：重启会丢失上一进程的预统计队列，对所有待执行且尚未统计总量的任务
            // 重新提交异步预统计，让任务未启动即可显示真实进度分母（低并发限流，不影响源库）
            List<MigrationTask> needCount = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .eq(MigrationTask::getStatus, 1)
                    .and(w -> w.isNull(MigrationTask::getTotalRows).or().eq(MigrationTask::getTotalRows, 0)));
            if (!needCount.isEmpty()) {
                for (MigrationTask t : needCount) {
                    rowCountPrefetchService.ensureTotalRowsAsync(t.getId());
                }
                log.info("启动补偿：已提交 {} 个待执行任务的源表行数预统计", needCount.size());
            }

            // v3.18：启动自动执行未完成任务（可选开关）。提交结果未知的任务由
            // TaskController 再次失败关闭，不允许进入执行队列。
            // 仅对待执行(1)/失败(4)/已暂停(5)生效；已完成(3)/已取消(6)不会被重复启动；仅启动触发一次，失败不自动重试。
            if (autoResumePendingOnStartup) {
                log.warn("启动自动执行未完成任务：开关已开启（migration.auto-resume-pending-on-startup=true）");
                taskController.autoResumePendingTasks();
            } else {
                log.info("启动自动执行未完成任务：开关关闭（migration.auto-resume-pending-on-startup=false），如需自动续跑请开启");
            }
        } catch (Exception e) {
            executionGate.failClosed("POST_RECOVERY_SCHEDULING_FAILED");
            throw new IllegalStateException("启动后排队失败，运行门禁已关闭", e);
        }
    }

    private boolean isMissingShardCheckpointTable(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 12; depth++) {
            if (current instanceof SQLException) {
                SQLException sqlError = (SQLException) current;
                int chained = 0;
                while (sqlError != null && chained++ < 12) {
                    String sqlMessage = sqlError.getMessage();
                    if (sqlMessage != null && sqlMessage.toLowerCase(java.util.Locale.ROOT)
                            .contains(SHARD_CHECKPOINT_TABLE)) {
                        // The object name and the missing-object evidence must come
                        // from the same SQLException. Never combine a permission
                        // error for this table with an unrelated missing object
                        // later in the exception chain.
                        if (isMissingObjectCode(sqlError)
                                || EXPLICIT_MISSING_SHARD_TABLE.matcher(sqlMessage).find()) {
                            return true;
                        }
                    }
                    sqlError = sqlError.getNextException();
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isMissingObjectCode(SQLException error) {
        String sqlState = error.getSQLState();
        int vendorCode = error.getErrorCode();
        return "42S02".equalsIgnoreCase(sqlState)
                || "42P01".equalsIgnoreCase(sqlState)
                || "S0002".equalsIgnoreCase(sqlState)
                || vendorCode == 1146
                || vendorCode == 208;
    }

    /**
     * 审计假完成任务：status=3 但已迁移行数小于源表总行数的任务降级为失败(4)
     */
    private void auditFakeCompletedTasks() {
        try {
            List<MigrationTask> fakeCompleted = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .eq(MigrationTask::getStatus, 3)
                    .gt(MigrationTask::getTotalRows, 0)
                    .apply("COALESCE(migrated_rows, 0) < total_rows"));
            if (fakeCompleted.isEmpty()) {
                return;
            }
            int downgraded = 0;
            for (MigrationTask t : fakeCompleted) {
                long migrated = t.getMigratedRows() != null ? t.getMigratedRows() : 0L;
                String reason = "启动自检发现迁移数据不完整（历史假完成）：已迁移 "
                        + migrated + " 行，源表总行数 " + t.getTotalRows()
                        + " 行。历史断点已不可验证，请人工核对目标表后再处理，禁止自动重试";
                int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, t.getId())
                        .eq(MigrationTask::getStatus, 3)
                        .set(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getFailureCode, CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                        .set(MigrationTask::getFailureArgs, "migratedRows=" + migrated + ",totalRows=" + t.getTotalRows())
                        .set(MigrationTask::getLastError, reason));
                if (updated != 1) {
                    log.debug("启动审计：任务状态已被并发修改，跳过失败广播: taskId={}", t.getId());
                    continue;
                }
                downgraded++;
                // v3.21：广播假完成降级事件（尽力而为）
                try {
                    wsEventEndpoint.publishTaskStatus(t.getId(), t.getProjectId(), t.getSrcTable(),
                            4, t.getMigratedRows(), t.getTotalRows(), reason,
                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE,
                            "migratedRows=" + migrated + ",totalRows=" + t.getTotalRows());
                } catch (Exception ex) {
                    log.warn("启动审计事件广播失败（忽略）: taskId={}, {}", t.getId(), ex.getMessage());
                }
            }
            log.warn("启动审计：发现 {} 个假完成任务（已迁移行数 < 源表总行数），其中 {} 个已降级为需人工核对的失败(4)",
                    fakeCompleted.size(), downgraded);
        } catch (Exception e) {
            log.error("启动审计：假完成任务检查失败，请人工核查 status=3 且 migrated_rows < total_rows 的任务", e);
            throw new IllegalStateException("启动审计失败，无法确认历史完成任务的数据完整性", e);
        }
    }
}
