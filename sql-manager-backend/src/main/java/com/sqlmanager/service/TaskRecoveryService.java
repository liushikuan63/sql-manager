package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.controller.TaskController;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 启动时孤儿任务恢复
 *
 * 背景：迁移任务在 worker 线程中执行，任务状态（运行中=2 / 排队中=7）仅存在于
 * 当前 JVM 的线程池与内存上下文中。后端进程重启（或异常崩溃）后，这些任务在
 * 数据库中仍停留在"运行中/排队中"，但实际已无线程在执行，形成"僵尸任务"，
 * 前端会持续显示为运行中。
 *
 * 恢复策略：应用启动完成后，将所有 status IN (2,7) 的任务重置为"待执行(1)"；
 * 处于取消中(8)的任务保留取消意图并直接收尾为已取消(6)。
 * 并在 lastError 中记录重置原因。断点位点（lastPkValue/checkpointTime）予以保留，
 * 用户重新启动任务时可从断点续传，不会重复迁移已写入的数据批次之外的部分。
 */
@Slf4j
@Service
public class TaskRecoveryService {

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private RowCountPrefetchService rowCountPrefetchService;

    @Autowired
    private TaskController taskController;

    /**
     * v3.21：WebSocket 事件端点——启动恢复/审计的状态变更同步广播。
     * 启动时刻通常无在线客户端（WS 尚未连入），此处事件主要服务滚动重启后
     * 快速重连的用户与其已打开页面的一致性；推送失败不影响恢复流程。
     */
    @Autowired
    private WsEventEndpoint wsEventEndpoint;

    /** v3.18：启动后是否自动执行尚未完成迁移任务（待执行1/失败4/已暂停5）；默认 false 更安全，需显式开启 */
    @Value("${migration.auto-resume-pending-on-startup:false}")
    private boolean autoResumePendingOnStartup;

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOrphanTasks() {
        try {
            // CANCELLING(8) is only an in-process cleanup marker. A restarted
            // process has already released JDBC resources, so preserve the user's
            // cancellation intent and finalize it instead of resuming the task.
            taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getStatus, 8)
                    .set(MigrationTask::getStatus, 6)
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null)
                    .set(MigrationTask::getEndTime, java.time.LocalDateTime.now()));
            List<MigrationTask> interrupted = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 2, 7));
            if (!interrupted.isEmpty()) {
                List<MigrationTask> recovered = new ArrayList<>();
                String reason = "系统重启导致任务中断，已重置为待执行（断点保留，重新启动可续传）";
                for (MigrationTask task : interrupted) {
                    // A task may be claimed by another node after the snapshot above.
                    // Keep the status predicate in this per-task CAS and only notify
                    // clients about records this process actually recovered.
                    int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, task.getId())
                            .in(MigrationTask::getStatus, 2, 7)
                            .set(MigrationTask::getStatus, 1)
                            .set(MigrationTask::getFailureCode, "restartInterrupted")
                            .set(MigrationTask::getFailureArgs, null)
                            .set(MigrationTask::getLastError, reason));
                    if (updated == 1) {
                        recovered.add(task);
                    }
                }
                if (recovered.isEmpty()) {
                    log.info("启动恢复：候选任务状态已被并发修改，无需处理");
                } else {
                    log.warn("启动恢复：检测到 {} 个上一进程中断的孤儿任务（运行中/排队中），已全部重置为待执行(1)，可重新启动",
                            recovered.size());
                    try {
                        for (MigrationTask task : recovered) {
                            wsEventEndpoint.publishTaskStatus(task.getId(), task.getProjectId(), task.getSrcTable(),
                                    1, task.getMigratedRows(), task.getTotalRows(), null,
                                    "restartInterrupted", null);
                        }
                    } catch (Exception ex) {
                        log.warn("启动恢复事件广播失败（忽略）: {}", ex.getMessage());
                    }
                }
            } else {
                log.info("启动恢复：未发现需要处理的孤儿任务");
            }

            // 假完成任务审计：历史版本缺陷或异常路径可能将数据未迁移完的任务误标为"已完成"
            // （已迁移行数 < 源表总行数），启动时统一降级为"失败"并记录原因，
            // 避免前端继续展示虚假完成状态；用户可选择重试（目标表已有部分数据时建议配合覆盖建表策略）
            auditFakeCompletedTasks();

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

            // v3.18：启动自动执行未完成任务（可选开关）——复用 TaskController 的 safeSubmit/小表优先/executeMigration。
            // 仅对待执行(1)/失败(4)/已暂停(5)生效；已完成(3)/已取消(6)不会被重复启动；仅启动触发一次，失败不自动重试。
            if (autoResumePendingOnStartup) {
                log.warn("启动自动执行未完成任务：开关已开启（migration.auto-resume-pending-on-startup=true）");
                taskController.autoResumePendingTasks();
            } else {
                log.info("启动自动执行未完成任务：开关关闭（migration.auto-resume-pending-on-startup=false），如需自动续跑请开启");
            }
        } catch (Exception e) {
            // 恢复失败不应阻断应用启动，仅记录错误
            log.error("启动恢复：孤儿任务收尾失败，请人工检查 status=2/7/8 的任务", e);
        }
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
                        + " 行。请重试任务（目标表已有部分数据时建议先改用覆盖建表策略）";
                int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, t.getId())
                        .eq(MigrationTask::getStatus, 3)
                        .set(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getFailureCode, "dataIncomplete")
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
                            "dataIncomplete", "migratedRows=" + migrated + ",totalRows=" + t.getTotalRows());
                } catch (Exception ex) {
                    log.warn("启动审计事件广播失败（忽略）: taskId={}, {}", t.getId(), ex.getMessage());
                }
            }
            log.warn("启动审计：发现 {} 个假完成任务（已迁移行数 < 源表总行数），其中 {} 个已降级为失败(4)，可重试",
                    fakeCompleted.size(), downgraded);
        } catch (Exception e) {
            log.error("启动审计：假完成任务检查失败，请人工核查 status=3 且 migrated_rows < total_rows 的任务", e);
        }
    }
}
