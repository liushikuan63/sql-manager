package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.engine.migration.MigrationExecutor;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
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

    @Autowired
    private MetadataExtractorFactory metadataExtractorFactory;

    @Autowired
    private DDLGeneratorFactory ddlGeneratorFactory;

    @Autowired
    private TypeMappingEngine typeMappingEngine;

    @Autowired
    private com.sqlmanager.service.RowCountPrefetchService rowCountPrefetchService;

    /**
     * 迁移任务线程池
     *
     * 设计要点：
     * 1. 迁移任务以 JDBC IO 为主，线程大部分时间阻塞等待网络/磁盘，
     *    因此核心线程数设置较大（10），最大线程数 20，足以支撑一键执行场景下
     *    数十个任务并发；同时避免无限制扩张压垮数据库连接资源。
     * 2. 队列容量扩大至 1000，可承载单项目 100~200 张表的一键执行请求，
     *    超出部分进入排队状态而非被直接拒绝。
     * 3. 拒绝策略使用 CallerRunsPolicy：当线程与队列均满时，由提交任务的
     *    调用线程（HTTP 工作线程）自己执行该任务，起到自然限流作用，
     *    保证任务不丢失、不抛 RejectedExecutionException。
     * 4. 线程命名采用 migration-worker-N 便于日志排查。
     */
    private final ThreadPoolExecutor executorService = new ThreadPoolExecutor(
            10, 20, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1000),
            new ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "migration-worker-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    /** 运行中的迁移上下文（供进度查询和取消操作使用） */
    private final Map<Long, MigrationContext> runningContexts = new ConcurrentHashMap<>();

    /**
     * 安全提交迁移任务到线程池
     *
     * 提交结果枚举：
     * - SUBMITTED : 已提交到线程池（立即或排队执行）
     * - CALLER_RUN: 线程池已满，由调用线程同步执行（CallerRunsPolicy 触发）
     * - REJECTED  : 提交被拒绝（理论上不会发生，因已配置 CallerRunsPolicy）
     */
    public enum SubmitStatus { SUBMITTED, CALLER_RUN, REJECTED }

    private SubmitStatus safeSubmit(Runnable task) {
        try {
            executorService.execute(task);
            return SubmitStatus.SUBMITTED;
        } catch (RejectedExecutionException e) {
            // CallerRunsPolicy 触发时，任务由调用线程执行；此处记录 WARN
            log.warn("线程池已满，任务将由调用线程同步执行 (poolSize={}, active={}, queue={})",
                    executorService.getPoolSize(), executorService.getActiveCount(),
                    executorService.getQueue().size());
            return SubmitStatus.CALLER_RUN;
        }
    }

    /**
     * 小表优先排序：按预统计 total_rows 升序重排待提交任务（方案 B）
     *
     * 需求背景：一键执行/批量启动时，若按任务创建顺序提交，大表会长期占用
     * worker 线程阻塞后续小表，延长中小表的等待时间。本方法在提交线程池前按
     * 预统计行数升序排序，让数据量小的表优先进入 FIFO 队列被执行。
     *
     * 方案取舍：
     * - 方案 A：线程池队列换成 PriorityBlockingQueue + 自定义 Comparator。
     *   缺点：PriorityBlockingQueue 无容量上限，会破坏现有
     *   「队列 1000 + CallerRunsPolicy」的自然限流设计（队列永不充满，
     *   CallerRunsPolicy 永不触发，任务不再由调用线程同步兜底执行）；
     *   且优先级队列在元素入队时定序，与方案 B 提交时定序效果等价。
     * - 方案 B（采用）：提交前对任务列表排序，再逐个 safeSubmit 进入既有
     *   FIFO 队列。改动最小、不动线程池结构与拒绝策略；优先级调度只影响
     *   提交顺序，不改变已排队任务的暂停/取消能力（状态机与断点续传不受影响）。
     *
     * 排序键与兜底策略（保证确定性、可复现）：
     * 1. totalRows 已统计（>0）的任务按行数升序排前（小表优先）；
     * 2. totalRows 为 null/0（预统计未完成、统计失败或空表）的任务统一排在
     *    已统计任务之后，组内按任务 id 升序兜底，避免因预统计完成时序不同
     *    导致排序结果随机变动；这些任务执行时仍由 MigrationExecutor 现场
     *    统计行数兜底，排序位次不影响迁移正确性。
     *
     * @param tasks 待排序的任务列表（原地排序）
     */
    private void sortTasksSmallFirst(List<MigrationTask> tasks) {
        tasks.sort(Comparator
                .comparingLong((MigrationTask t) -> t.getTotalRows() != null && t.getTotalRows() > 0
                        ? t.getTotalRows() : Long.MAX_VALUE)
                .thenComparingLong(MigrationTask::getId));
    }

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

        // 失败原因（前端展示用）
        if (task.getLastError() != null) {
            data.put("lastError", task.getLastError());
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
     *   待执行(1)/失败(4)/已暂停(5) → start → 排队中(7) → 运行中(2)
     *   排队中(7)/运行中(2) → pause → 已暂停(5)
     *   已暂停(5) → resume → 排队中(7) → 运行中(2)（从断点续传）
     *   排队中(7)/运行中(2)/已暂停(5) → cancel → 已取消(6)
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
                task.setStatus(7); // 排队中（提交线程池后先标记为排队，worker 真正开始执行时再转为运行中）
                taskMapper.updateById(task);
                // 显式清除 lastError（MyBatis-Plus updateById 默认跳过 null 字段）
                taskMapper.update(new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .set(MigrationTask::getLastError, null));
                // 异步执行迁移（单任务启动无需排序：小表优先仅在 execute-all/
                // batch-action 集中提交场景生效，排序逻辑见 sortTasksSmallFirst）
                safeSubmit(() -> executeMigration(task));
                // 异步预统计源表行数（不阻塞提交流程），让排队期间即可显示真实进度分母
                rowCountPrefetchService.ensureTotalRowsAsync(taskId);
                break;

            case "pause":
                if (task.getStatus() != 2 && task.getStatus() != 7) {
                    return Result.fail(400, "当前状态不允许暂停");
                }
                // 设置取消标志（MigrationExecutor 循环中检查此标志；排队中任务无上下文，
                // worker 开始执行时会检查状态并跳过）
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
                task.setStatus(7); // 排队中（worker 开始执行时转为运行中）
                taskMapper.updateById(task);
                // 从断点续传（CheckpointManager.loadCheckpoint 会自动从 DB 恢复位点）
                safeSubmit(() -> executeMigration(task));
                rowCountPrefetchService.ensureTotalRowsAsync(taskId);
                break;

            case "cancel":
                // 仅排队中(7)/运行中(2)/已暂停(5)可取消；已完成/失败/待执行等状态不允许，
                // 防止误操作把终态任务改回已取消、破坏状态机一致性（并发竞态由 worker 侧 CAS 兜底）
                if (task.getStatus() != 2 && task.getStatus() != 5 && task.getStatus() != 7) {
                    return Result.fail(400, "当前状态不允许取消");
                }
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
                task.setMigratedRows(0L);
                task.setLastPkValue(null);
                task.setCheckpointTime(null);
                taskMapper.updateById(task);
                // 显式清除 lastError（MyBatis-Plus updateById 默认跳过 null 字段）
                taskMapper.update(new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .set(MigrationTask::getLastError, null));
                break;

            default:
                return Result.fail(400, "未知操作: " + action);
        }
        return Result.success("操作成功");
    }

    /**
     * 异步执行迁移任务（在 worker 线程中运行）
     * 
     * 完整流程：
     * 1. 建立源/目标 JDBC 连接
     * 2. 采集源表元数据（列定义、主键、索引）
     * 3. 构建列映射关系（源列 → 目标列，含类型转换）
     * 4. [结构迁移] 生成并执行目标 DDL（migrateMode=1 或 3）
     * 5. [数据迁移] 分批读取 → 转换 → 写入（migrateMode=2 或 3）
     */
    private void executeMigration(MigrationTask task) {
        Long taskId = task.getId();
        String tableFullName = (task.getSrcSchema() != null ? task.getSrcSchema() + "." : "") + task.getSrcTable();
        log.info("开始异步执行迁移任务: taskId={}, 源表={}", taskId, tableFullName);

        // worker 线程真正开始执行时，将任务从"排队中(7)"原子转为"运行中(2)"。
        // 使用 CAS 式条件更新（WHERE status=7）而非先查后改，避免与排队期间的
        // 暂停/取消、启动孤儿恢复等并发操作互相覆盖状态；更新影响行数为 0 说明
        // 状态已被其他操作改变，直接跳过执行
        int casUpdated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getStatus, 7)
                .set(MigrationTask::getStatus, 2)
                .set(MigrationTask::getStartTime, LocalDateTime.now()));
        if (casUpdated == 0) {
            MigrationTask current = taskMapper.selectById(taskId);
            log.info("任务已不处于排队中状态 (status={})，跳过执行: taskId={}",
                    current != null ? current.getStatus() : null, taskId);
            return;
        }
        task = taskMapper.selectById(taskId);
        if (task == null) {
            log.warn("任务在状态转换后被删除，跳过执行: taskId={}", taskId);
            return;
        }

        Connection srcConn = null;
        Connection destConn = null;

        try {
            // ===== 阶段 1: 获取项目和数据源信息 =====
            MigrationProject project = projectMapper.selectById(task.getProjectId());
            if (project == null) {
                throw new RuntimeException("项目不存在: projectId=" + task.getProjectId());
            }

            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            DataSource destDs = dataSourceMapper.selectById(project.getDestSourceId());
            if (srcDs == null) {
                throw new RuntimeException("源数据源不存在: sourceId=" + project.getSrcSourceId());
            }
            if (destDs == null) {
                throw new RuntimeException("目标数据源不存在: sourceId=" + project.getDestSourceId());
            }

            // ===== 阶段 2: 建立 JDBC 连接 =====
            try {
                srcConn = JdbcUtil.getConnection(srcDs);
            } catch (Exception e) {
                throw new RuntimeException("源数据库连接失败 [" + srcDs.getDbType() + "@" + srcDs.getHost() + ":" + srcDs.getPort() + "/" + srcDs.getDbName() + "]: " + e.getMessage(), e);
            }
            try {
                destConn = JdbcUtil.getConnection(destDs);
                destConn.setAutoCommit(false);
            } catch (Exception e) {
                throw new RuntimeException("目标数据库连接失败 [" + destDs.getDbType() + "@" + destDs.getHost() + ":" + destDs.getPort() + "/" + destDs.getDbName() + "]: " + e.getMessage(), e);
            }

            // ===== 阶段 3: 采集源表元数据 =====
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            TableMeta sourceTableMeta;
            try {
                sourceTableMeta = extractor.extractFullTable(srcConn, task.getSrcSchema(), task.getSrcTable());
            } catch (Exception e) {
                throw new RuntimeException("源表元数据采集失败 [" + tableFullName + "]: " + e.getMessage(), e);
            }
            if (sourceTableMeta == null || sourceTableMeta.getColumns() == null || sourceTableMeta.getColumns().isEmpty()) {
                throw new RuntimeException("源表不存在或无列定义: " + tableFullName);
            }

            // 提取主键列列表
            java.util.List<String> pkColumns = new java.util.ArrayList<>();
            if (sourceTableMeta.getPrimaryKey() != null && sourceTableMeta.getPrimaryKey().getColumnNames() != null) {
                pkColumns.addAll(sourceTableMeta.getPrimaryKey().getColumnNames());
            }
            log.info("源表 {} 采集到 {} 列, 主键: {}", tableFullName, sourceTableMeta.getColumns().size(), pkColumns);

            // ===== 阶段 4: 构建列映射关系（源列 → 目标列 + 类型转换） =====
            java.util.List<MigrationContext.ColumnMapping> columnMappings = new java.util.ArrayList<>();
            java.util.List<ColumnMeta> targetColumns = new java.util.ArrayList<>();
            for (ColumnMeta srcCol : sourceTableMeta.getColumns()) {
                TypeMatchResult matchResult = typeMappingEngine.mapType(
                        srcDs.getDbType(), destDs.getDbType(), srcCol);
                String destType = matchResult != null && matchResult.getDestType() != null
                        ? matchResult.getDestType() : srcCol.getOriginalTypeName();

                columnMappings.add(MigrationContext.ColumnMapping.builder()
                        .srcColumnName(srcCol.getColumnName())
                        .srcJdbcType(srcCol.getJdbcType() != null ? srcCol.getJdbcType() : 0)
                        .srcTypeName(srcCol.getOriginalTypeName())
                        .destColumnName(srcCol.getColumnName()) // 同名映射
                        .destTypeName(destType)
                        .destJdbcType(srcCol.getJdbcType() != null ? srcCol.getJdbcType() : 0)
                        .ordinalPosition(srcCol.getOrdinalPosition())
                        .build());

                // 构建目标列元数据（用于 DDL 生成）
                targetColumns.add(ColumnMeta.builder()
                        .columnName(srcCol.getColumnName())
                        .originalTypeName(destType)
                        .jdbcType(srcCol.getJdbcType())
                        .nullable(srcCol.isNullable())
                        .autoIncrement(srcCol.isAutoIncrement())
                        .primaryKey(srcCol.isPrimaryKey())
                        .defaultValue(srcCol.getDefaultValue())
                        .build());
            }

            // 构建目标表元数据
            TableMeta targetTableMeta = TableMeta.builder()
                    .schemaName(task.getDestSchema())
                    .tableName(task.getDestTable())
                    .columns(targetColumns)
                    .primaryKey(sourceTableMeta.getPrimaryKey())
                    .indexes(sourceTableMeta.getIndexes())
                    .build();

            // ===== 阶段 5: 结构迁移（migrateMode=1 或 3） =====
            // 建表策略 createTableStrategy: 1=自动建表(默认，已存在时按旧 conflictStrategy 处理)
            //   2=覆盖建表(无条件 DROP+CREATE) 3=跳过建表 4=仅当不存在时建表；
            // 未设置时默认 1，行为与历史版本完全一致（向后兼容）
            int migrateMode = task.getMigrateMode() != null ? task.getMigrateMode() : 3;
            int createTableStrategy = project.getCreateTableStrategy() != null ? project.getCreateTableStrategy() : 1;
            if (migrateMode == 1 || migrateMode == 3) {
                try {
                    DDLGenerator ddlGenerator = ddlGeneratorFactory.getGenerator(destDs.getDbType());
                    boolean tableExists = targetTableExists(destConn, task.getDestSchema(), task.getDestTable());
                    String ddl = null;
                    switch (createTableStrategy) {
                        case 2: // 覆盖建表：无论是否存在均先 DROP 再 CREATE，目标表数据将被清空
                            log.warn("建表策略=覆盖建表: 目标表 {}.{} 将被删除并重建，原有数据将被清空！",
                                    task.getDestSchema(), task.getDestTable());
                            ddl = ddlGenerator.handleConflict(targetTableMeta, 2);
                            break;
                        case 3: // 跳过建表：不执行任何 DDL，要求目标表已存在
                            if (!tableExists) {
                                throw new RuntimeException("建表策略为[跳过建表]但目标表不存在: "
                                        + task.getDestSchema() + "." + task.getDestTable()
                                        + "，请先在目标库创建该表或改用其他建表策略");
                            }
                            log.info("建表策略=跳过建表: 目标表 {}.{} 已存在，不执行 DDL，直接进入数据迁移",
                                    task.getDestSchema(), task.getDestTable());
                            break;
                        case 4: // 仅当不存在时建表（IF NOT EXISTS 语义）
                            if (tableExists) {
                                log.info("建表策略=仅当不存在时建表: 目标表 {}.{} 已存在，跳过建表",
                                        task.getDestSchema(), task.getDestTable());
                            } else {
                                ddl = ddlGenerator.handleConflict(targetTableMeta, 1);
                            }
                            break;
                        default: // 1=自动建表：不存在则创建；已存在时按旧 conflictStrategy 处理（向后兼容）
                            int conflict = project.getConflictStrategy() != null ? project.getConflictStrategy() : 1;
                            ddl = ddlGenerator.handleConflict(targetTableMeta, conflict);
                            break;
                    }
                    if (ddl != null) {
                        log.info("执行目标 DDL (建表策略={}): {}", createTableStrategy, ddl);
                        executeDdlScript(destConn, ddl);
                    }
                    destConn.commit();
                    // 覆盖建表（DROP+CREATE）后目标表数据已清空，历史断点位点随之失效：
                    // 必须同步清除，否则执行阶段会误判"断点与目标表数据不一致"而拒绝续传。
                    // 清除后任务从头迁移，与"重建表"语义一致（正常续传场景断点仍保留）
                    if (createTableStrategy == 2) {
                        checkpointManager.clearCheckpoint(taskId);
                        log.info("覆盖建表已完成，同步清除断点位点: taskId={}", taskId);
                    }
                    log.info("结构迁移完成: 目标表 {}.{}", task.getDestSchema(), task.getDestTable());
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException("目标表 DDL 执行失败 [" + task.getDestTable() + "]: " + e.getMessage(), e);
                }
            }

            // 如果仅结构迁移（mode=1），直接完成
            if (migrateMode == 1) {
                task = taskMapper.selectById(taskId);
                task.setStatus(3);
                task.setEndTime(LocalDateTime.now());
                task.setTotalRows(0L);
                task.setMigratedRows(0L);
                taskMapper.updateById(task);
                log.info("仅结构迁移完成: taskId={}", taskId);
                return;
            }

            // ===== 阶段 6: 构建迁移上下文并执行数据迁移 =====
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
                    .sourceTableMeta(sourceTableMeta)
                    .targetTableMeta(targetTableMeta)
                    .primaryKeyColumns(pkColumns)
                    .columnMappings(columnMappings)
                    .batchSize(task.getBatchSize() != null ? task.getBatchSize() : 10000)
                    .batchIntervalMs(task.getBatchIntervalMs() != null ? task.getBatchIntervalMs() : 0)
                    .whereCondition(task.getWhereCondition())
                    .conflictStrategy(project.getConflictStrategy() != null ? project.getConflictStrategy() : 1)
                    .createTableStrategy(createTableStrategy)
                    .migrateMode(migrateMode)
                    // 预统计行数透传：执行器优先复用预统计值，避免对大表重复 COUNT(*)
                    .totalRows(task.getTotalRows() != null ? task.getTotalRows() : 0L)
                    .build();

            runningContexts.put(taskId, context);
            migrationExecutor.execute(context);

            // 重读任务最新状态：执行期间被暂停/取消的任务（executor 检测到 cancelled 提前退出，
            // 数据未迁移完属预期行为），保留其状态，不得覆盖为已完成或失败
            task = taskMapper.selectById(taskId);
            if (task != null && task.getStatus() != null
                    && (task.getStatus() == 5 || task.getStatus() == 6)) {
                log.info("任务执行期间已被暂停/取消，保留当前状态不标记完成或失败: taskId={}, status={}",
                        taskId, task.getStatus());
                return;
            }

            // 完整性校验：非空表的已迁移行数必须达到总行数，否则判定为数据不完整，标记失败
            long totalRowCount = context.getTotalRows();
            long migratedRowCount = context.getMigratedRows();
            if (totalRowCount > 0 && migratedRowCount < totalRowCount) {
                log.warn("迁移数据不完整: taskId={}, 已迁移{}行 / 总行数{}行，标记为失败",
                        taskId, migratedRowCount, totalRowCount);
                taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 2)
                        .set(MigrationTask::getStatus, 4) // 失败
                        .set(MigrationTask::getEndTime, LocalDateTime.now())
                        .set(MigrationTask::getMigratedRows, migratedRowCount)
                        .set(MigrationTask::getTotalRows, totalRowCount)
                        .set(MigrationTask::getLastError, "迁移数据不完整：已迁移 " + migratedRowCount
                                + " 行，源表总行数 " + totalRowCount + " 行"));
                return;
            }

            // 更新任务状态为已完成：条件更新，仅允许仍处于"运行中"的任务转为已完成，
            // 防止与并发的暂停/取消操作互相覆盖
            int completedUpdated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 2)
                    .set(MigrationTask::getStatus, 3)
                    .set(MigrationTask::getEndTime, LocalDateTime.now())
                    .set(MigrationTask::getMigratedRows, context.getMigratedRows())
                    .set(MigrationTask::getTotalRows, context.getTotalRows()));
            if (completedUpdated == 0) {
                log.warn("任务状态已被并发修改（非运行中），放弃标记为已完成: taskId={}", taskId);
                return;
            }
            // 显式清除 lastError（MyBatis-Plus updateById 默认跳过 null 字段，需用 UpdateWrapper）
            taskMapper.update(new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .set(MigrationTask::getLastError, null));

            log.info("迁移任务完成: taskId={}, 迁移{}行", taskId, context.getMigratedRows());

        } catch (Exception e) {
            log.error("迁移任务失败: taskId={}, 源表={}", taskId, tableFullName, e);
            String errorMsg = e.getMessage();
            if (errorMsg != null && errorMsg.length() > 500) {
                errorMsg = errorMsg.substring(0, 500) + "...";
            }
            task = taskMapper.selectById(taskId);
            // 任务可能已被并发删除，空防护；暂停/取消状态保留不覆盖为失败
            if (task != null && task.getStatus() != 5 && task.getStatus() != 6) {
                task.setStatus(4); // 失败
                task.setEndTime(LocalDateTime.now());
                task.setLastError(errorMsg);
                taskMapper.updateById(task);
            }
        } finally {
            runningContexts.remove(taskId);
            // 关闭前显式回滚：部分驱动在 Connection.close() 时隐式提交未决事务，
            // 显式回滚保证失败批次不落库（阿里手册：事务需明确提交/回滚）
            try { if (destConn != null && !destConn.isClosed()) destConn.rollback(); } catch (Exception ex) { log.warn("关闭前回滚失败: taskId={}", taskId, ex); }
            try { if (srcConn != null) srcConn.close(); } catch (Exception ex) { log.warn("关闭源连接失败", ex); }
            try { if (destConn != null) destConn.close(); } catch (Exception ex) { log.warn("关闭目标连接失败", ex); }
        }
    }

    /**
     * 检查目标表是否已存在（用于建表策略分支判断）
     * 兼容大小写敏感的方言：原名与大写名各探测一次
     */
    private boolean targetTableExists(Connection conn, String schema, String table) {
        try {
            java.sql.DatabaseMetaData meta = conn.getMetaData();
            String[] candidates = { table, table != null ? table.toUpperCase() : null };
            for (String name : candidates) {
                if (name == null) continue;
                try (java.sql.ResultSet rs = meta.getTables(null, schema, name, new String[]{"TABLE"})) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("目标表存在性检查失败 (schema={}, table={}): {}", schema, table, e.getMessage());
        }
        return false;
    }

    /**
     * 执行 DDL 脚本（按分号拆分为多条语句依次执行）
     */
    private void executeDdlScript(Connection conn, String ddl) throws java.sql.SQLException {
        try (java.sql.Statement stmt = conn.createStatement()) {
            for (String sql : ddl.split(";")) {
                String trimmed = sql.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }
    }

    /**
     * 批量任务操作（启动/暂停/取消）
     * 仅对符合状态条件的任务生效，不符合的自动跳过
     */
    @ApiOperation("批量任务操作（启动/暂停/取消）")
    @PostMapping("/batch-action")
    public Result<?> batchAction(@RequestBody Map<String, Object> params) {
        @SuppressWarnings("unchecked")
        List<Number> taskIdNums = (List<Number>) params.get("taskIds");
        String action = (String) params.get("action");
        if (taskIdNums == null || taskIdNums.isEmpty()) {
            return Result.fail(400, "请选择要操作的任务");
        }
        if (action == null || action.isEmpty()) {
            return Result.fail(400, "请指定操作类型");
        }

        int successCount = 0;
        int skipCount = 0;
        int queuedCount = 0;
        // 去重：前端多选可能重复提交同一 taskId，重复启动会让两个 worker 并发执行同一任务
        // （第二个 worker 的 CAS 虽会拦截，但会留下重复的队列项与日志噪音，提前去重更干净）
        java.util.Set<Long> processedIds = new java.util.HashSet<>();

        // 启动场景：先收集可启动任务，按 total_rows 升序排序（小表优先）后再逐个提交，
        // 让数据量小的表先进入线程池执行、大表自动排在 FIFO 队列后面；
        // 暂停/取消与执行顺序无关，保持原逐个处理逻辑
        if ("start".equals(action)) {
            List<MigrationTask> startTasks = new ArrayList<>();
            for (Number num : taskIdNums) {
                Long taskId = num.longValue();
                if (!processedIds.add(taskId)) {
                    continue; // 重复 taskId 直接跳过，不计数
                }
                MigrationTask task = taskMapper.selectById(taskId);
                if (task == null) { skipCount++; continue; }
                // 状态预过滤：仅待执行(1)/失败(4)/已暂停(5)可启动，其余自动跳过
                if (task.getStatus() == 1 || task.getStatus() == 4 || task.getStatus() == 5) {
                    startTasks.add(task);
                } else {
                    skipCount++;
                }
            }

            // 小表优先排序（见 sortTasksSmallFirst 的方案取舍与 null/0 兜底策略）
            sortTasksSmallFirst(startTasks);

            for (MigrationTask task : startTasks) {
                Long taskId = task.getId();
                task.setStatus(7); // 排队中（worker 真正开始执行时再转为运行中）
                task.setLastError(null);
                taskMapper.updateById(task);
                // 显式清除 lastError（MyBatis-Plus updateById 默认跳过 null 字段）
                taskMapper.update(new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .set(MigrationTask::getLastError, null));
                SubmitStatus st = safeSubmit(() -> executeMigration(task));
                rowCountPrefetchService.ensureTotalRowsAsync(taskId);
                if (st == SubmitStatus.CALLER_RUN) {
                    queuedCount++;
                }
                successCount++;
            }
        } else {
            for (Number num : taskIdNums) {
                Long taskId = num.longValue();
                if (!processedIds.add(taskId)) {
                    continue; // 重复 taskId 直接跳过，不计数
                }
                MigrationTask task = taskMapper.selectById(taskId);
                if (task == null) { skipCount++; continue; }

                boolean ok = false;
                switch (action) {
                    case "pause":
                        if (task.getStatus() == 2 || task.getStatus() == 7) {
                            MigrationContext ctx = runningContexts.get(taskId);
                            if (ctx != null) ctx.setCancelled(true);
                            task.setStatus(5);
                            taskMapper.updateById(task);
                            ok = true;
                        }
                        break;
                    case "cancel":
                        if (task.getStatus() == 2 || task.getStatus() == 5 || task.getStatus() == 7) {
                            MigrationContext ctx = runningContexts.get(taskId);
                            if (ctx != null) ctx.setCancelled(true);
                            task.setStatus(6);
                            task.setEndTime(LocalDateTime.now());
                            taskMapper.updateById(task);
                            ok = true;
                        }
                        break;
                }
                if (ok) successCount++; else skipCount++;
            }
        }

        Map<String, Object> data = new HashMap<>();
        data.put("successCount", successCount);
        data.put("skipCount", skipCount);
        data.put("queuedCount", queuedCount);
        if (queuedCount > 0) {
            data.put("message", "当前并发任务已满，部分任务排队中，系统将自动执行");
        }
        return Result.success(data);
    }

    /**
     * 一键执行项目下所有待执行任务
     */
    @ApiOperation("一键执行项目下所有待执行任务")
    @PostMapping("/project/{projectId}/execute-all")
    public Result<?> executeAll(@PathVariable Long projectId) {
        List<MigrationTask> pendingTasks = taskMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MigrationTask>()
                        .eq(MigrationTask::getProjectId, projectId)
                        .eq(MigrationTask::getStatus, 1));

        if (pendingTasks.isEmpty()) {
            return Result.fail(400, "没有待执行的任务");
        }

        // 小表优先：按预统计 total_rows 升序排序后再逐个提交，
        // 让数据量小的表先进入线程池执行、大表自动排在队列后面
        // （排序键与 null/0 兜底策略见 sortTasksSmallFirst）
        sortTasksSmallFirst(pendingTasks);

        int started = 0;
        int queued = 0;
        for (MigrationTask task : pendingTasks) {
            task.setStatus(7); // 排队中（worker 真正开始执行时再转为运行中）
            task.setLastError(null);
            taskMapper.updateById(task);
            // 显式清除 lastError（MyBatis-Plus updateById 默认跳过 null 字段）
            taskMapper.update(new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, task.getId())
                    .set(MigrationTask::getLastError, null));
            SubmitStatus st = safeSubmit(() -> executeMigration(task));
            rowCountPrefetchService.ensureTotalRowsAsync(task.getId());
            if (st == SubmitStatus.CALLER_RUN) {
                queued++;
            }
            started++;
        }

        Map<String, Object> data = new HashMap<>();
        data.put("startedCount", started);
        data.put("queuedCount", queued);
        if (queued > 0) {
            data.put("message", "当前并发任务已满，部分任务排队中，系统将自动执行");
        }
        return Result.success(data);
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
