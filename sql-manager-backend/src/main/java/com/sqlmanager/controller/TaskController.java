package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.engine.migration.MigrationExecutor;
import com.sqlmanager.engine.validation.RowCountValidator;
import com.sqlmanager.engine.validation.ValidationExecutor;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;

/**
 * 迁移任务控制器
 *
 * 提供任务进度查询、启停控制、断点查询等 REST 接口。
 * 异步执行迁移任务，前端通过轮询 /progress 接口获取实时进度。
 */
@Slf4j
@RestController
@RequestMapping("/tasks")
@Api(tags = "迁移任务管理")
public class TaskController {

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private MigrationExecutor migrationExecutor;

    @Autowired
    private CheckpointManager checkpointManager;

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private RowCountValidator rowCountValidator;

    @Autowired
    private ValidationReportMapper validationReportMapper;

    /** 线程池：用于异步执行迁移任务 */
    private final ExecutorService executorService = new ThreadPoolExecutor(
            3, 5, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(100),
            r -> {
                Thread t = new Thread(r, "migration-worker-" + System.currentTimeMillis());
                t.setDaemon(true);
                return t;
            }
    );

    /** 运行中的迁移上下文（供进度查询和取消操作使用） */
    private final Map<Long, MigrationContext> runningContexts = new ConcurrentHashMap<>();

    /**
     * 获取任务实时进度（含速率、ETA、批次信息、断点位点）
     * 前端每 5 秒轮询一次此接口
     */
    @ApiOperation("获取任务实时进度（含速率/ETA/批次/断点）")
    @GetMapping("/{taskId}/progress")
    public Result<Map<String, Object>> progress(@PathVariable Long taskId) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }

        Map<String, Object> data = new HashMap<>();
        data.put("taskId", task.getId());
        data.put("status", task.getStatus());
        data.put("totalRows", task.getTotalRows());
        data.put("migratedRows", task.getMigratedRows());

        // 计算进度百分比
        double percent = task.getTotalRows() != null && task.getTotalRows() > 0
                ? (double) task.getMigratedRows() / task.getTotalRows() * 100 : 0;
        data.put("progress", Math.round(percent * 100) / 100.0);

        // 从运行中的上下文获取实时速率和批次信息
        MigrationContext ctx = runningContexts.get(taskId);
        if (ctx != null) {
            // 实时速率（行/秒）
            data.put("speed", Math.round(ctx.getSpeed() * 100) / 100.0);

            // 预计剩余时间（秒）
            long remainingMs = ctx.getEstimatedRemainingMs();
            data.put("estimatedRemainingSec", remainingMs > 0 ? remainingMs / 1000 : -1);

            // 当前批次号
            data.put("currentBatch", ctx.getCurrentBatchNumber());

            // 本批速率（行/秒）
            if (ctx.getLastBatchMs() > 0) {
                data.put("lastBatchSpeed", Math.round(
                        (double) ctx.getLastBatchRows() / ctx.getLastBatchMs() * 1000 * 100) / 100.0);
            }

            // 错误行数
            data.put("errorRows", ctx.getErrorRows());
        }

        // 断点位点信息（从 DB 读取，前端可展示续传状态）
        if (task.getLastPkValue() != null) {
            data.put("lastPkValue", task.getLastPkValue());
            data.put("checkpointTime", task.getCheckpointTime());
        }

        return Result.success(data);
    }

    /**
     * 查询任务断点详情（用于任务详情页展示断点位置和续传状态）
     */
    @ApiOperation("查询任务断点详情")
    @GetMapping("/{taskId}/checkpoint")
    public Result<Map<String, Object>> checkpoint(@PathVariable Long taskId) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }

        Map<String, Object> data = new HashMap<>();
        data.put("taskId", taskId);
        data.put("hasCheckpoint", task.getLastPkValue() != null);
        data.put("lastPkValue", task.getLastPkValue());
        data.put("migratedRows", task.getMigratedRows());
        data.put("totalRows", task.getTotalRows());
        data.put("checkpointTime", task.getCheckpointTime());

        // 判断是否正在运行
        data.put("isRunning", runningContexts.containsKey(taskId));

        return Result.success(data);
    }

    /**
     * 任务操作（启动/暂停/继续/取消/重试）
     * 状态流转：
     *   待执行(1) → start → 运行中(2)
     *   运行中(2) → pause → 已暂停(5)
     *   已暂停(5) → resume → 运行中(2)（从断点续传）
     *   运行中(2)/已暂停(5) → cancel → 已取消(6)
     *   失败(4) → retry → 待执行(1) → 可再次 start
     */
    @ApiOperation("任务操作（启动/暂停/继续/取消/重试）")
    @PostMapping("/{taskId}/{action}")
    public Result<?> action(@PathVariable Long taskId, @PathVariable String action) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }

        switch (action) {
            case "start":
                if (task.getStatus() != 1 && task.getStatus() != 4 && task.getStatus() != 5) {
                    return Result.fail(400, "当前状态不允许启动");
                }
                task.setStatus(2); // 运行中
                task.setStartTime(LocalDateTime.now());
                task.setLastError(null);
                taskMapper.updateById(task);
                // 异步执行迁移
                executorService.submit(() -> executeMigration(task));
                break;

            case "pause":
                if (task.getStatus() != 2) {
                    return Result.fail(400, "当前状态不允许暂停");
                }
                // 设置取消标志（MigrationExecutor 循环中检查此标志）
                MigrationContext pauseCtx = runningContexts.get(taskId);
                if (pauseCtx != null) {
                    pauseCtx.setCancelled(true);
                }
                task.setStatus(5); // 已暂停
                taskMapper.updateById(task);
                break;

            case "resume":
                if (task.getStatus() != 5) {
                    return Result.fail(400, "当前状态不允许继续");
                }
                task.setStatus(2); // 运行中
                taskMapper.updateById(task);
                // 从断点续传（CheckpointManager.loadCheckpoint 会自动从 DB 恢复位点）
                executorService.submit(() -> executeMigration(task));
                break;

            case "cancel":
                MigrationContext cancelCtx = runningContexts.get(taskId);
                if (cancelCtx != null) {
                    cancelCtx.setCancelled(true);
                }
                task.setStatus(6); // 已取消
                task.setEndTime(LocalDateTime.now());
                taskMapper.updateById(task);
                break;

            case "retry":
                if (task.getStatus() != 4) {
                    return Result.fail(400, "当前状态不允许重试");
                }
                task.setStatus(1); // 待执行
                task.setLastError(null);
                task.setMigratedRows(0L);
                task.setLastPkValue(null);
                task.setCheckpointTime(null);
                taskMapper.updateById(task);
                break;

            default:
                return Result.fail(400, "未知操作: " + action);
        }
        return Result.success("操作成功");
    }

    /**
     * 异步执行迁移任务（在 worker 线程中运行）
     */
    private void executeMigration(MigrationTask task) {
        Long taskId = task.getId();
        log.info("开始异步执行迁移任务: taskId={}", taskId);

        Connection srcConn = null;
        Connection destConn = null;

        try {
            // 获取项目信息
            MigrationProject project = projectMapper.selectById(task.getProjectId());
            if (project == null) {
                throw new RuntimeException("项目不存在: " + task.getProjectId());
            }

            // 获取源/目标数据源
            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            DataSource destDs = dataSourceMapper.selectById(project.getDestSourceId());
            if (srcDs == null || destDs == null) {
                throw new RuntimeException("数据源不存在");
            }

            // 构建 JDBC 连接
            srcConn = JdbcUtil.getConnection(srcDs);
            destConn = JdbcUtil.getConnection(destDs);
            destConn.setAutoCommit(false);

            // 构建迁移上下文
            MigrationContext context = MigrationContext.builder()
                    .taskId(taskId)
                    .projectId(task.getProjectId())
                    .sourceConnection(srcConn)
                    .targetConnection(destConn)
                    .srcDbType(srcDs.getDbType())
                    .destDbType(destDs.getDbType())
                    .srcSchema(task.getSrcSchema())
                    .srcTable(task.getSrcTable())
                    .destSchema(task.getDestSchema())
                    .destTable(task.getDestTable())
                    .batchSize(task.getBatchSize() != null ? task.getBatchSize() : 10000)
                    .batchIntervalMs(task.getBatchIntervalMs() != null ? task.getBatchIntervalMs() : 0)
                    .whereCondition(task.getWhereCondition())
                    .conflictStrategy(project.getConflictStrategy() != null ? project.getConflictStrategy() : 1)
                    .migrateMode(task.getMigrateMode() != null ? task.getMigrateMode() : 3)
                    .build();

            // 注册上下文（供进度查询和取消操作使用）
            runningContexts.put(taskId, context);

            // 执行迁移（MigrationExecutor 内部会分批读取、转换、写入、保存断点）
            migrationExecutor.execute(context);

            // 更新任务状态为已完成
            task = taskMapper.selectById(taskId);
            task.setStatus(3); // 已完成
            task.setEndTime(LocalDateTime.now());
            task.setMigratedRows(context.getMigratedRows());
            task.setTotalRows(context.getTotalRows());
            taskMapper.updateById(task);

            log.info("迁移任务完成: taskId={}, 迁移{}行", taskId, context.getMigratedRows());

        } catch (Exception e) {
            log.error("迁移任务失败: taskId={}", taskId, e);
            task = taskMapper.selectById(taskId);
            // 如果是暂停导致的取消，状态已在 pause 操作中设为 5
            if (task.getStatus() != 5 && task.getStatus() != 6) {
                task.setStatus(4); // 失败
                task.setEndTime(LocalDateTime.now());
            }
            task.setLastError(e.getMessage());
            taskMapper.updateById(task);
        } finally {
            runningContexts.remove(taskId);
            // 关闭 JDBC 连接，防止连接泄漏
            try { if (srcConn != null) srcConn.close(); } catch (Exception ex) { log.warn("关闭源连接失败", ex); }
            try { if (destConn != null) destConn.close(); } catch (Exception ex) { log.warn("关闭目标连接失败", ex); }
        }
    }

    @ApiOperation("发起数据校验")
    @PostMapping("/{taskId}/validate")
    public Result<?> validate(@PathVariable Long taskId, @RequestBody(required = false) Map<String, Object> params) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }
        if (task.getStatus() != 3) {
            return Result.fail(400, "只有已完成的任务才能发起校验");
        }

        Connection srcConn = null;
        Connection destConn = null;
        try {
            MigrationProject project = projectMapper.selectById(task.getProjectId());
            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            DataSource destDs = dataSourceMapper.selectById(project.getDestSourceId());

            srcConn = JdbcUtil.getConnection(srcDs);
            destConn = JdbcUtil.getConnection(destDs);

            ValidationExecutor.ValidationContext context = ValidationExecutor.ValidationContext.builder()
                    .taskId(taskId)
                    .sourceConnection(srcConn)
                    .targetConnection(destConn)
                    .srcDbType(srcDs.getDbType())
                    .destDbType(destDs.getDbType())
                    .srcSchema(task.getSrcSchema())
                    .srcTable(task.getSrcTable())
                    .destSchema(task.getDestSchema())
                    .destTable(task.getDestTable())
                    .build();

            ValidationExecutor.ValidationResult result = rowCountValidator.validate(context);

            // 保存校验结果到数据库
            com.sqlmanager.entity.ValidationReport report = new com.sqlmanager.entity.ValidationReport();
            report.setTaskId(taskId);
            report.setCheckType(result.getCheckType());
            report.setSrcCount(result.getSrcCount());
            report.setDestCount(result.getDestCount());
            report.setDiffCount(result.getDiffCount());
            report.setResult(result.getResult());
            report.setDurationMs(result.getDurationMs());
            validationReportMapper.insert(report);

            Map<String, Object> data = new HashMap<>();
            data.put("reportId", report.getId());
            data.put("checkType", result.getCheckType());
            data.put("srcCount", result.getSrcCount());
            data.put("destCount", result.getDestCount());
            data.put("diffCount", result.getDiffCount());
            data.put("result", result.getResult() == 1 ? "一致" : "不一致");
            data.put("durationMs", result.getDurationMs());
            return Result.success(data);
        } catch (Exception e) {
            log.error("校验失败: taskId={}", taskId, e);
            return Result.fail(500, "校验失败: " + e.getMessage());
        } finally {
            try { if (srcConn != null) srcConn.close(); } catch (Exception ex) { log.warn("关闭源连接失败", ex); }
            try { if (destConn != null) destConn.close(); } catch (Exception ex) { log.warn("关闭目标连接失败", ex); }
        }
    }
}
