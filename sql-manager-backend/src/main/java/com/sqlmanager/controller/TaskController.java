package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.common.util.SqlStatementSplitter;
import com.sqlmanager.config.WsEventEndpoint;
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
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
import com.sqlmanager.engine.validation.RowCountValidator;
import com.sqlmanager.engine.validation.ValidationExecutor;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.TaskSchedulingService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.Types;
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
    private JdbcConnectionFactory jdbcConnectionFactory;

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

    @Autowired
    private TaskSchedulingService taskSchedulingService;

    /**
     * v3.21：WebSocket 事件端点——任务状态机流转点向所有在线客户端广播实时事件。
     * 推送为尽力而为：任何失败均被吞掉，绝不影响迁移主流程。
     */
    @Autowired
    private WsEventEndpoint wsEventEndpoint;

    /** v3.21：发布任务状态事件（异常全吞，事件通道故障不影响业务） */
    private void publishStatus(MigrationTask task, int status, String lastError) {
        publishStatus(task, status,
                task != null ? task.getMigratedRows() : null,
                task != null ? task.getTotalRows() : null, lastError);
    }

    /** v3.21：带精确行数的事件发布（完成/失败收尾点用 context 实时值，比 task 快照新） */
    private void publishStatus(MigrationTask task, int status, Long migratedRows, Long totalRows, String lastError) {
        try {
            if (task == null) {
                return;
            }
            wsEventEndpoint.publishTaskStatus(task.getId(), task.getProjectId(), task.getSrcTable(),
                    status, migratedRows, totalRows, lastError,
                    status == 4 ? task.getFailureCode() : null,
                    status == 4 ? task.getFailureArgs() : null);
        } catch (Exception e) {
            log.warn("WebSocket 状态事件发布失败（忽略）: taskId={}, {}", task.getId(), e.getMessage());
        }
    }

    /**
     * 迁移任务线程池（v3.6 起核心/最大线程数与队列容量改为 application.yml 可配）
     *
     * 设计要点：
     * 1. 迁移任务以 JDBC IO 为主，线程大部分时间阻塞等待网络/磁盘，
     *    属于典型的 IO 密集场景：并发上限主要受源库连接数与目标库写入能力约束，
     *    而非 CPU。v3.6 吞吐调优将核心线程由 10 提升为 16、最大由 20 提升为 32，
     *    缓解一键执行数百张表时大表段（百万行级任务）排队积压问题；
     *    若源库（如 Oracle processes 参数受限）告警增多，可回退 10/20。
     * 2. 队列容量 1000，可承载单项目数百张表的一键执行请求，
     *    超出部分会被显式拒绝并保留原任务状态；队列不宜再调大，避免长时间
     *    排队掩盖系统已满的事实。
     * 3. 拒绝策略使用 AbortPolicy：绝不允许迁移任务回退到 HTTP 请求线程同步执行，
     *    由调用方原子恢复任务状态并明确通知调用者稍后重试。
     * 4. 线程命名采用 migration-worker-N 便于日志排查。
     */
    @Value("${migration.executor-core-pool-size:16}")
    private int executorCorePoolSize;

    @Value("${migration.executor-max-pool-size:32}")
    private int executorMaxPoolSize;

    @Value("${migration.executor-queue-capacity:1000}")
    private int executorQueueCapacity;

    /** 任务未显式指定 batch_size 时的默认批次大小（行），可由 application.yml 的 migration.default-batch-size 覆盖 */
    @Value("${migration.default-batch-size:10000}")
    private int defaultBatchSize;

    /**
     * v3.15：读批次大小（行，默认 1000）：与写批次 batch_size 分离。
     * 每单次 SELECT 仅薄扫 readBatchSize 行，从源头降低源库瞬时压力，
     * 避免 Oracle JDBC 驱动因查询过慢主动 cancel 触发 ORA-01013；
     * 读小批先聚合，攒够 writeBatchSize 再一次性批量写，兼顾目标库吞吐。
     * 任务级无独立字段，沿用全局默认，由 application.yml 的 migration.read-batch-size 覆盖。
     */
    @Value("${migration.read-batch-size:1000}")
    private int readBatchSize;

    /** v3.18：BLOB/CLOB 大字段表专用读批次（默认 300），lob 表优先生效，非 lob 表回退 read-batch-size */
    @Value("${migration.lob-read-batch-size:300}")
    private int lobReadBatchSize;

    /** v3.18：BLOB/CLOB 大字段表专用写批聚合阈值（默认 1500），避免大字段聚合成大批次长事务 */
    @Value("${migration.lob-write-batch-size:1500}")
    private int lobWriteBatchSize;

    // ===== v3.27：自适应读批大小 =====
    @Value("${migration.adaptive-read-batch-enabled:true}")
    private boolean adaptiveReadBatchEnabled;
    @Value("${migration.adaptive-read-batch-max:20000}")
    private int adaptiveReadBatchMax;
    @Value("${migration.adaptive-read-batch-min:1}")
    private int adaptiveReadBatchMin;
    @Value("${migration.adaptive-fast-threshold-ms:500}")
    private long adaptiveFastThresholdMs;
    @Value("${migration.adaptive-slow-threshold-ms:5000}")
    private long adaptiveSlowThresholdMs;
    @Value("${migration.adaptive-fast-threshold-count:3}")
    private int adaptiveFastThresholdCount;
    @Value("${migration.adaptive-slow-threshold-count:2}")
    private int adaptiveSlowThresholdCount;

    // ===== v3.28：自适应写批大小 =====
    @Value("${migration.adaptive-write-batch-enabled:true}")
    private boolean adaptiveWriteBatchEnabled;
    @Value("${migration.adaptive-write-batch-max:50000}")
    private int adaptiveWriteBatchMax;
    @Value("${migration.adaptive-write-batch-min:1000}")
    private int adaptiveWriteBatchMin;
    @Value("${migration.adaptive-write-fast-threshold-ms:1000}")
    private long adaptiveWriteFastThresholdMs;
    @Value("${migration.adaptive-write-slow-threshold-ms:5000}")
    private long adaptiveWriteSlowThresholdMs;
    @Value("${migration.adaptive-write-fast-threshold-count:3}")
    private int adaptiveWriteFastThresholdCount;
    @Value("${migration.adaptive-write-slow-threshold-count:2}")
    private int adaptiveWriteSlowThresholdCount;

    /** v3.19：单大表表内分片并行读分片数（0/1=关，默认 0）——仅对数字单列主键大表生效，需分片级断点 */
    @Value("${migration.table-shard-parallel:0}")
    private int tableShardParallel;

    /**
     * v3.17：是否迁移目标表二级索引（true=迁移，false=不迁移，保持现状）。
     * 索引迁移与建表解耦为独立 DDL（二级索引由 generateCreateIndexes 单独生成，
     * 主键已含于 CREATE TABLE），此前未调用该生成器导致目标库二级索引从未被迁移。
     */
    @Value("${migration.migrate-secondary-indexes:true}")
    private boolean migrateSecondaryIndexes;

    /**
     * v3.17：目标表二级索引创建时机：
     * BEFORE_DATA=随建表（数据迁移前）创建；AFTER_DATA=数据迁移完成后创建（先导数据后建索引，
     * 提升大表数据装载速度）；NONE=不创建。与 migrate-secondary-indexes 配合生效。
     */
    @Value("${migration.index-create-timing:AFTER_DATA}")
    private String indexCreateTiming;

    /**
     * v3.25：排序前有限等待预统计回填的时长（毫秒），application.yml migration.sort-key-prefetch-timeout-ms 可配。
     * 原默认 15s：批量 971 任务场景下 4 并发 COUNT 仅能回填几十个表，其余落 null/0 兜底组
     * 退化为按任务 id 排序，导致「大表先占 worker、小表排队」——小表优先语义失效。
     * 调大至 60s：多数小表 COUNT 秒级即可回填参与排序（配合 prefetch-pool-size 提升并发）。
     */
    @Value("${migration.sort-key-prefetch-timeout-ms:60000}")
    private long sortKeyPrefetchTimeoutMs;

    /** 迁移执行线程池（@PostConstruct 中按 application.yml 配置创建） */
    private ThreadPoolExecutor executorService;

    @PostConstruct
    public void initExecutor() {
        executorService = new ThreadPoolExecutor(
                executorCorePoolSize, executorMaxPoolSize, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(executorQueueCapacity),
                new ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "migration-worker-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        log.info("迁移线程池已创建: 核心={}, 最大={}, 队列={}, 拒绝策略=AbortPolicy",
                executorCorePoolSize, executorMaxPoolSize, executorQueueCapacity);
    }

    @PreDestroy
    public void shutdownExecutor() {
        if (executorService != null) {
            executorService.shutdown();
        }
    }

    /** 运行中的迁移上下文（供进度查询和取消操作使用） */
    private final Map<Long, MigrationContext> runningContexts = new ConcurrentHashMap<>();

    /**
     * 安全提交迁移任务到线程池
     *
     * 提交结果枚举：
     * - SUBMITTED : 已提交到线程池（立即或排队执行）
     * - REJECTED  : 线程池已满或正在关闭，调用方必须恢复任务原状态
     */
    public enum SubmitStatus { SUBMITTED, REJECTED }

    private SubmitStatus safeSubmit(Runnable task) {
        try {
            if (executorService.isShutdown()) {
                return SubmitStatus.REJECTED;
            }
            executorService.execute(task);
            return SubmitStatus.SUBMITTED;
        } catch (RejectedExecutionException e) {
            log.warn("迁移任务提交被拒绝 (poolSize={}, active={}, queue={})",
                    executorService.getPoolSize(), executorService.getActiveCount(),
                    executorService.getQueue().size());
            return SubmitStatus.REJECTED;
        }
    }

    /**
     * Performs the state transition to QUEUED before submission, then rolls it
     * back when the bounded executor rejects the work. The worker always sees a
     * persisted status of 7 before it can enter {@link #executeMigration}.
     */
    private boolean enqueueMigration(MigrationTask task, int expectedStatus) {
        Long taskId = task.getId();
        // A paused worker can still be rolling back an interrupted JDBC batch.
        // Do not queue a second worker for the same task until that first worker
        // removes its context in finally.
        if (expectedStatus == 5 && runningContexts.containsKey(taskId)) {
            return false;
        }
        String previousError = task.getLastError();
        String previousFailureCode = task.getFailureCode();
        String previousFailureArgs = task.getFailureArgs();
        // This commits under the owning project's row lock before safeSubmit can
        // start a worker. A project delete therefore cannot race an enqueue.
        if (!taskSchedulingService.markQueued(taskId, task.getProjectId(), expectedStatus)) {
            return false;
        }
        task.setStatus(7);
        task.setFailureCode(null);
        task.setFailureArgs(null);
        task.setLastError(null);
        if (safeSubmit(() -> executeMigration(task)) == SubmitStatus.SUBMITTED) {
            rowCountPrefetchService.ensureTotalRowsAsync(taskId);
            publishStatus(task, 7, null);
            return true;
        }

        taskSchedulingService.restoreRejectedQueue(taskId, expectedStatus, previousError,
                previousFailureCode, previousFailureArgs);
        task.setStatus(expectedStatus);
        task.setFailureCode(previousFailureCode);
        task.setFailureArgs(previousFailureArgs);
        task.setLastError(previousError);
        publishStatus(task, expectedStatus, previousError);
        return false;
    }

    /** Raised when a pause, cancellation, deletion, or state race stops a worker. */
    private static final class TaskStoppedException extends RuntimeException {
        private TaskStoppedException(String message) {
            super(message);
        }
    }

    /**
     * Checks durable task state at boundaries that can trigger external DDL or JDBC work.
     * The in-memory context makes a current JDBC operation interruptible; the durable
     * check also closes the narrow window before that context has been fully constructed.
     */
    private void assertTaskStillRunnable(Long taskId, MigrationContext context) {
        if (context != null && context.isCancelled()) {
            throw new TaskStoppedException("任务已被暂停或取消");
        }
        MigrationTask current = taskMapper.selectById(taskId);
        if (current == null || current.getStatus() == null || current.getStatus() != 2) {
            throw new TaskStoppedException("任务状态已变化，停止执行");
        }
    }

    private boolean pauseTask(MigrationTask task) {
        if (task == null || task.getStatus() == null || (task.getStatus() != 2 && task.getStatus() != 7)) {
            return false;
        }
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, task.getId())
                .eq(MigrationTask::getStatus, task.getStatus())
                .set(MigrationTask::getStatus, 5));
        if (updated != 1) {
            return false;
        }
        task.setStatus(5);
        MigrationContext context = runningContexts.get(task.getId());
        if (context != null) {
            context.setCancelled(true);
            interruptJdbcQuietly(context);
        }
        publishStatus(task, 5, null);
        return true;
    }

    private boolean cancelTask(MigrationTask task) {
        if (task == null || task.getStatus() == null
                || (task.getStatus() != 2 && task.getStatus() != 5 && task.getStatus() != 7)) {
            return false;
        }
        LocalDateTime endTime = LocalDateTime.now();
        // A queued task has no worker and a fully stopped paused task has no live
        // context, so both can become cancelled immediately. A live worker instead
        // enters CANCELLING(8) and remains an active task until its JDBC resources
        // have been rolled back and closed in executeMigration's finally block.
        MigrationContext context = runningContexts.get(task.getId());
        int targetStatus = (task.getStatus() == 2 || context != null) ? 8 : 6;
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, task.getId())
                .eq(MigrationTask::getStatus, task.getStatus())
                .set(MigrationTask::getStatus, targetStatus)
                .set(targetStatus == 6, MigrationTask::getEndTime, endTime));
        if (updated != 1) {
            return false;
        }
        task.setStatus(targetStatus);
        if (targetStatus == 6) {
            task.setEndTime(endTime);
        }
        if (context != null) {
            context.setCancelled(true);
            interruptJdbcQuietly(context);
        }
        publishStatus(task, targetStatus, null);
        return true;
    }

    /** Marks a worker-owned cancelling task as cancelled after JDBC cleanup completes. */
    private void finishCancellationAfterCleanup(Long taskId) {
        LocalDateTime endTime = LocalDateTime.now();
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getStatus, 8)
                .set(MigrationTask::getStatus, 6)
                .set(MigrationTask::getEndTime, endTime));
        if (updated == 1) {
            MigrationTask task = taskMapper.selectById(taskId);
            if (task != null) {
                task.setStatus(6);
                task.setEndTime(endTime);
                publishStatus(task, 6, null);
            }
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
     *   「有界队列 + 显式拒绝」的过载保护设计（队列永不充满，
     *   调用方无法得到明确的拒绝结果）；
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
     * v3.18：启动时自动执行尚未完成迁移任务（待执行1/失败4/已暂停5）。
     * 由 TaskRecoveryService 在 ApplicationReadyEvent 中按 migration.auto-resume-pending-on-startup 开关调用。
     * 复用 safeSubmit（线程池有界拒绝）+ 小表优先排序（v3.5 sortTasksSmallFirst）；已完成(3)/已取消(6)
     * 不在范围，不会被重复启动。仅启动触发一次，任务失败落库为失败(4)，等待人工/下次启动，不无限重试（安全护栏）。
     */
    public void autoResumePendingTasks() {
        try {
            List<MigrationTask> pending = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 1, 4, 5)
                    .orderByAsc(MigrationTask::getId));
            if (pending.isEmpty()) {
                log.info("启动自动执行：无待执行/失败/已暂停任务，跳过");
                return;
            }
            // 小表优先（v3.5）：totalRows 升序，null/0 兜底排后
            sortTasksSmallFirst(pending);
            int submitted = 0;
            for (MigrationTask task : pending) {
                Integer previousStatus = task.getStatus();
                if (previousStatus != null && enqueueMigration(task, previousStatus)) {
                    submitted++;
                }
            }
            log.warn("启动自动执行：已提交 {} 个未完成任务（状态1/4/5），小表优先排序，仅一次，失败不自动重试", submitted);
        } catch (Exception e) {
            log.error("启动自动执行失败（不阻断启动）: {}", e.getMessage(), e);
        }
    }

    /**
     * v3.11：排序前刷新排序键——对 total_rows 缺失的任务做有限等待的同步预统计并重新加载。
     *
     * 根因背景：新建任务首次 execute-all/batch-action 时，异步预统计尚未回填，
     * total_rows 几乎全为 null/0，此时直接排序会让所有任务落入兜底组退化为按
     * 任务 id 排序，小表优先（v3.5）语义失效。此方法在排序前对缺失任务批量同步
     * 预统计（有限超时，默认 15s，application.yml migration.sort-key-prefetch-timeout-ms
     * 可配）：小表 COUNT 秒级完成即可拿到真实行数参与排序；超时未完成的大表仍按
     * null/0 兜底排后，不影响迁移正确性。
     */
    private void refreshSortKeyWithPrefetch(List<MigrationTask> tasks) {
        refreshSortKeyWithPrefetch(tasks, sortKeyPrefetchTimeoutMs);
    }

    /** v3.25：带超时参数的预统计回填（分批提权循环内用较短批内超时，见 submitSmallFirstBatched） */
    private void refreshSortKeyWithPrefetch(List<MigrationTask> tasks, long timeoutMs) {
        java.util.List<Long> missing = new java.util.ArrayList<>();
        for (MigrationTask t : tasks) {
            if (t.getTotalRows() == null || t.getTotalRows() <= 0) {
                missing.add(t.getId());
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        log.info("排序前发现 {} 个任务 total_rows 缺失，执行有限等待预统计（{}ms 内）",
                missing.size(), timeoutMs);
        rowCountPrefetchService.prefetchAndWait(missing, timeoutMs);
        // 预统计已回写 DB，重新加载这些任务的 total_rows 作为排序键
        for (MigrationTask t : tasks) {
            if (t.getTotalRows() == null || t.getTotalRows() <= 0) {
                MigrationTask fresh = taskMapper.selectById(t.getId());
                if (fresh != null && fresh.getTotalRows() != null) {
                    t.setTotalRows(fresh.getTotalRows());
                }
            }
        }
        long resolved = tasks.stream().filter(t -> t.getTotalRows() != null && t.getTotalRows() > 0).count();
        log.info("排序键刷新完成: {} 个任务拥有真实 total_rows / 共 {} 个", resolved, tasks.size());
    }

    /** v3.25：每批提交数量（分批提权循环粒度；基数 = 迁移线程池核心数 16 的 3 倍，兼顾轮数与提权灵敏度） */
    private static final int SUBMIT_BATCH_SIZE = 48;

    /** v3.25：首批预统计等待时长（ms）。一轮全量提交 COUNT 后，仅首轮短等即可并入多数秒级完成的小表 */
    private static final long BATCH_PREFETCH_TIMEOUT_MS = 20000;

    /**
     * v3.25 分批提权提交（替换一次性提交，解决「大表先占 worker、后回填小表无法插队」）：
     *
     * 思路：不把全部任务一次性塞进线程池 FIFO 队列（一旦入队顺序即固化），而是循环：
     *   1. 首轮对全部缺失 total_rows 的任务提交一轮预统计（后台 COUNT 持续回填，仅短等待并入已知小表）；
     *   2. 后续每轮只从 DB 重载 newly 回填的 total_rows（不重复提交 COUNT），已回填的新小表自然排到本轮前部；
     *   3. 每次取当前池中 total_rows 最小的 BATCH 个提交（未回填 MAX 垫底顺延）→ 移除 → 循环。
     *
     * 效果：正在回填的「新发现小表」在后续批次中不断提前（动态提权），未回填大表持续顺延；
     * 整体排队顺序持续趋近真实小表优先，且不浪费源库 COUNT（每任务仅一轮）。
     *
     * @param pending 待提交任务（保持 status=1 的池）
     * @return 实际提交数
     */
    private int submitSmallFirstBatched(List<MigrationTask> pending) {
        List<MigrationTask> todo = new ArrayList<>(pending);
        boolean prefetchFired = false;
        int submitted = 0;
        while (!todo.isEmpty()) {
            if (!prefetchFired) {
                // 首轮：全量提交预统计（后台 COUNT 持续跑），短等 20s 并入多数小表
                refreshSortKeyWithPrefetch(todo, BATCH_PREFETCH_TIMEOUT_MS);
                prefetchFired = true;
            } else {
                // 后续轮：不重复提交 COUNT，仅重载已回填行数，让新回填小表在本轮提权
                for (MigrationTask t : todo) {
                    if (t.getTotalRows() == null || t.getTotalRows() <= 0) {
                        MigrationTask fresh = taskMapper.selectById(t.getId());
                        if (fresh != null && fresh.getTotalRows() != null) {
                            t.setTotalRows(fresh.getTotalRows());
                        }
                    }
                }
            }
            // 按最新 total_rows 升序（未回填 MAX 垫底，id 兜底保持确定性）
            sortTasksSmallFirst(todo);
            int batch = Math.min(SUBMIT_BATCH_SIZE, todo.size());
            List<MigrationTask> head = new ArrayList<>(todo.subList(0, batch));
            for (MigrationTask task : head) {
                Long taskId = task.getId();
                // 提交前复查 DB 状态（防止提交循环期间被并发 pause/cancel 的任务误入队）：
                // 仅待执行(1)/失败(4)/已暂停(5)可提交，其余跳过
                MigrationTask current = taskMapper.selectById(taskId);
                int stNow = current != null && current.getStatus() != null ? current.getStatus() : 1;
                if (stNow != 1 && stNow != 4 && stNow != 5) {
                    continue;
                }
                if (enqueueMigration(current, stNow)) {
                    submitted++;
                }
            }
            todo.removeAll(head.subList(0, batch));
        }
        return submitted;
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

        // v3.18：运行中优先用上下文实时进度（Migrator 逐读批更新，避免大表/慢读表因写批聚合长期显示 0）；
        // 否则回退 DB task 值（已完成/排队/失败/待执行）
        MigrationContext ctx = runningContexts.get(taskId);
        long liveMigrated = (ctx != null) ? ctx.getMigratedRows()
                : (task.getMigratedRows() != null ? task.getMigratedRows() : 0L);
        long liveTotal = (ctx != null) ? ctx.getTotalRows()
                : (task.getTotalRows() != null ? task.getTotalRows() : 0L);
        data.put("totalRows", liveTotal);
        data.put("migratedRows", liveMigrated);

        // 计算进度百分比
        double percent = liveTotal > 0 ? (double) liveMigrated / liveTotal * 100 : 0;
        data.put("progress", Math.round(percent * 100) / 100.0);

        // 从运行中的上下文获取实时速率和批次信息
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
        if (task.getFailureCode() != null) {
            data.put("failureCode", task.getFailureCode());
        }
        if (task.getFailureArgs() != null) {
            data.put("failureArgs", task.getFailureArgs());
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
     *   排队中(7) → cancel → 已取消(6)；运行中(2)/收尾中的已暂停(5) → 取消中(8) → 已取消(6)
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
                if (!enqueueMigration(task, task.getStatus())) {
                    return Result.fail(429, "迁移执行队列已满，请稍后重试");
                }
                break;

            case "pause":
                if (!pauseTask(task)) {
                    return Result.fail(400, "当前状态不允许暂停");
                }
                break;

            case "resume":
                if (task.getStatus() != 5) {
                    return Result.fail(400, "当前状态不允许继续");
                }
                if (runningContexts.containsKey(taskId)) {
                    return Result.fail(409, "暂停任务正在关闭数据库连接，请稍后再继续");
                }
                if (!enqueueMigration(task, task.getStatus())) {
                    return Result.fail(429, "迁移执行队列已满，请稍后重试");
                }
                break;

            case "cancel":
                if (!cancelTask(task)) {
                    return Result.fail(400, "当前状态不允许取消");
                }
                break;

            case "retry":
                int reset = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getStatus, 1)
                        .set(MigrationTask::getMigratedRows, 0L)
                        .set(MigrationTask::getLastPkValue, null)
                        .set(MigrationTask::getCheckpointTime, null)
                        .set(MigrationTask::getFailureCode, null)
                        .set(MigrationTask::getFailureArgs, null)
                        .set(MigrationTask::getLastError, null));
                if (reset != 1) {
                    return Result.fail(400, "当前状态不允许重试");
                }
                task.setStatus(1); // 待执行
                task.setMigratedRows(0L);
                task.setLastPkValue(null);
                task.setCheckpointTime(null);
                task.setFailureCode(null);
                task.setFailureArgs(null);
                task.setLastError(null);
                publishStatus(task, 1, null);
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
        // A cancellation can win immediately after the queue-to-running CAS. In
        // that case no external work has begun, so finalize it without publishing a
        // misleading running event.
        if (task.getStatus() == null || task.getStatus() != 2) {
            if (task.getStatus() != null && task.getStatus() == 8) {
                finishCancellationAfterCleanup(taskId);
            }
            log.info("任务在 worker 初始化前已被状态操作拦截: taskId={}, status={}",
                    taskId, task.getStatus());
            return;
        }
        MigrationContext context = MigrationContext.builder()
                .taskId(taskId)
                .projectId(task.getProjectId())
                .build();
        // Register the minimal context before opening connections. Pause/cancel can
        // therefore interrupt even the setup phases rather than waiting for data IO.
        runningContexts.put(taskId, context);
        // v3.21：已从排队中(7)真正转为运行中(2)，广播实时事件
        publishStatus(task, 2, null);

        Connection srcConn = null;
        Connection destConn = null;

        try {
            assertTaskStillRunnable(taskId, context);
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
                srcConn = jdbcConnectionFactory.getConnection(srcDs);
                context.setSourceConnection(srcConn);
                assertTaskStillRunnable(taskId, context);
            } catch (Exception e) {
                if (e instanceof TaskStoppedException) {
                    throw (TaskStoppedException) e;
                }
                throw new RuntimeException("源数据库连接失败 [" + srcDs.getDbType() + "@" + srcDs.getHost() + ":" + srcDs.getPort() + "/" + srcDs.getDbName() + "]: " + e.getMessage(), e);
            }
            try {
                destConn = jdbcConnectionFactory.getConnection(destDs);
                destConn.setAutoCommit(false);
                context.setTargetConnection(destConn);
                assertTaskStillRunnable(taskId, context);
            } catch (Exception e) {
                if (e instanceof TaskStoppedException) {
                    throw (TaskStoppedException) e;
                }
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
            assertTaskStillRunnable(taskId, context);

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
                String destType;
                if (matchResult != null && matchResult.getDestType() != null) {
                    destType = matchResult.getDestType();
                } else {
                    // v3.8 加固：映射规则未命中时，源类型名直接透传到目标库可能不可执行
                    // （如 Oracle UROWID 在 PG/瀚高不存在，曾导致 DDL 报“类型 urowid 不存在”而整任务失败）。
                    // 按 JDBC 类型分类降级：字符类统一降级 VARCHAR(4000)（可执行且不丢文本数据），
                    // 其余类型保留原名透传并输出 WARN，交由 DDL 阶段兜底
                    Integer jdbcType = srcCol.getJdbcType();
                    if (jdbcType != null && (jdbcType == Types.VARCHAR || jdbcType == Types.CHAR
                            || jdbcType == Types.LONGVARCHAR || jdbcType == Types.NVARCHAR)) {
                        log.warn("列 {} 类型 {} 未命中映射规则，降级为 VARCHAR(4000)（v3.8 加固）",
                                srcCol.getColumnName(), srcCol.getOriginalTypeName());
                        destType = "VARCHAR(4000)";
                    } else {
                        log.warn("列 {} 类型 {} 未命中映射规则，保留原始类型透传（可能不被目标库支持）",
                                srcCol.getColumnName(), srcCol.getOriginalTypeName());
                        destType = srcCol.getOriginalTypeName();
                    }
                }

                // 类型名称会被 DDL 生成器直接写入 SQL，不能像数据值一样使用 JDBC 参数。
                // 映射命中、历史规则和原始类型回退都必须经过同一声明语法校验。
                SqlTypeExpressionValidator.ValidationResult typeValidation = SqlTypeExpressionValidator.validate(
                        destType, destDs.getDbType(), false);
                if (!typeValidation.isValid()) {
                    throw new IllegalStateException("列 " + srcCol.getColumnName()
                            + " 的目标类型表达式不安全或无法解析: " + typeValidation.getReason());
                }
                destType = typeValidation.getNormalized();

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
                    assertTaskStillRunnable(taskId, context);
                    DDLGenerator ddlGenerator = ddlGeneratorFactory.getGenerator(destDs.getDbType());
                    boolean tableExists = targetTableExists(destConn, task.getDestSchema(), task.getDestTable(), destDs.getDbType());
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
                        assertTaskStillRunnable(taskId, context);
                        log.info("执行目标 DDL (建表策略={}): {}", createTableStrategy, ddl);
                        executeDdlScript(destConn, ddl);
                    }
                    destConn.commit();
                    assertTaskStillRunnable(taskId, context);
                    // 覆盖建表（DROP+CREATE）后目标表数据已清空，历史断点位点随之失效：
                    // 必须同步清除，否则执行阶段会误判"断点与目标表数据不一致"而拒绝续传。
                    // 清除后任务从头迁移，与"重建表"语义一致（正常续传场景断点仍保留）
                    if (createTableStrategy == 2) {
                        checkpointManager.clearCheckpoint(taskId);
                        log.info("覆盖建表已完成，同步清除断点位点: taskId={}", taskId);
                    }
                    // v3.17 索引迁移：BEFORE_DATA 时随结构迁移创建二级索引；结构-only(migrateMode=1)
                    // 时即使配置 AFTER_DATA 也须在此创建（无数据阶段可等待）。索引为独立 DDL 单元，
                    // 与建表解耦，便于按需选择创建时机；失败仅记 WARN 不阻断迁移（数据不受影响）。
                    if (migrateSecondaryIndexes
                            && ("BEFORE_DATA".equalsIgnoreCase(indexCreateTiming) || migrateMode == 1)) {
                        executeIndexDdl(destConn, ddlGenerator, targetTableMeta);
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
                assertTaskStillRunnable(taskId, context);
                int completed = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 2)
                        .set(MigrationTask::getStatus, 3)
                        .set(MigrationTask::getEndTime, LocalDateTime.now())
                        .set(MigrationTask::getTotalRows, 0L)
                        .set(MigrationTask::getMigratedRows, 0L)
                        .set(MigrationTask::getFailureCode, null)
                        .set(MigrationTask::getFailureArgs, null)
                        .set(MigrationTask::getLastError, null));
                if (completed != 1) {
                    log.info("仅结构迁移完成前任务状态已变化，保留当前状态: taskId={}", taskId);
                    return;
                }
                task.setStatus(3);
                task.setTotalRows(0L);
                task.setMigratedRows(0L);
                task.setEndTime(LocalDateTime.now());
                log.info("仅结构迁移完成: taskId={}", taskId);
                publishStatus(task, 3, null);
                return;
            }

            // ===== 阶段 6: 构建迁移上下文并执行数据迁移 =====
            MigrationContext fullContext = MigrationContext.builder()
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
                    .batchSize(task.getBatchSize() != null ? task.getBatchSize() : defaultBatchSize)
                    .readBatchSize(readBatchSize)
                    .lobReadBatchSize(lobReadBatchSize)
                    .lobWriteBatchSize(lobWriteBatchSize)
                    // v3.27 自适应读批大小：读批快的表自动加大到 20000，慢/超时降到 1
                    .adaptiveReadBatchEnabled(adaptiveReadBatchEnabled)
                    .currentReadBatchSize(0) // 0 表示使用 effectiveReadBatchSize() 的初始值
                    .maxAdaptiveReadBatchSize(adaptiveReadBatchMax)
                    .minAdaptiveReadBatchSize(adaptiveReadBatchMin)
                    .adaptiveFastThresholdMs(adaptiveFastThresholdMs)
                    .adaptiveSlowThresholdMs(adaptiveSlowThresholdMs)
                    .adaptiveFastThresholdCount(adaptiveFastThresholdCount)
                    .adaptiveSlowThresholdCount(adaptiveSlowThresholdCount)
                    // v3.28 自适应写批大小：写批快的表自动加大到 50000，慢/超时降到 1000
                    .adaptiveWriteBatchEnabled(adaptiveWriteBatchEnabled)
                    .currentWriteBatchSize(0) // 0 表示使用 effectiveWriteBatchSize() 的初始值
                    .maxAdaptiveWriteBatchSize(adaptiveWriteBatchMax)
                    .minAdaptiveWriteBatchSize(adaptiveWriteBatchMin)
                    .adaptiveWriteFastThresholdMs(adaptiveWriteFastThresholdMs)
                    .adaptiveWriteSlowThresholdMs(adaptiveWriteSlowThresholdMs)
                    .adaptiveWriteFastThresholdCount(adaptiveWriteFastThresholdCount)
                    .adaptiveWriteSlowThresholdCount(adaptiveWriteSlowThresholdCount)
                    // v3.18：源表含 BLOB/CLOB 等大对象列则为 LOB 表（走独立更小读写批次 + 无主键 ROWID 游标）
                    .lobTable(MigrationContext.hasLobColumn(sourceTableMeta))
                    .batchIntervalMs(task.getBatchIntervalMs() != null ? task.getBatchIntervalMs() : 0)
                    .whereCondition(task.getWhereCondition())
                    // v3.19 按时间范围迁移：透传时间窗口，BatchReader 在 WHERE 附加 (time_field >= 'start' AND time_field <= 'end')
                    .timeField(task.getTimeField())
                    .timeStart(task.getTimeStart())
                    .timeEnd(task.getTimeEnd())
                    // v3.25 忽略重复主键：源表窗口内存在重复主键时目标写入用 ON CONFLICT DO NOTHING 跳过
                    .ignoreDup(task.getIgnoreDup() != null && task.getIgnoreDup())
                    // v3.19 分片并行读：透传分片数 + 连接工厂（分片各自独有连接，避免共享游标/连接跨线程不安全）
                    .tableShardParallel(tableShardParallel)
                    .srcConnSupplier(() -> { try { return jdbcConnectionFactory.getConnection(srcDs); } catch (Exception e) { throw new RuntimeException("分片打开源连接失败: " + e.getMessage(), e); } })
                    .destConnSupplier(() -> { try { return jdbcConnectionFactory.getConnection(destDs); } catch (Exception e) { throw new RuntimeException("分片打开目标连接失败: " + e.getMessage(), e); } })
                    .conflictStrategy(project.getConflictStrategy() != null ? project.getConflictStrategy() : 1)
                    .createTableStrategy(createTableStrategy)
                    .migrateMode(migrateMode)
                    // 预统计行数透传：执行器优先复用预统计值，避免对大表重复 COUNT(*)
                    .totalRows(task.getTotalRows() != null ? task.getTotalRows() : 0L)
                    .cancelled(context.isCancelled())
                    .build();

            runningContexts.replace(taskId, context, fullContext);
            context = fullContext;
            assertTaskStillRunnable(taskId, context);
            migrationExecutor.execute(context);

            // 重读任务最新状态：执行期间被暂停/取消的任务（executor 检测到 cancelled 提前退出，
            // 数据未迁移完属预期行为），保留其状态，不得覆盖为已完成或失败
            task = taskMapper.selectById(taskId);
            if (task != null && task.getStatus() != null
                    && (task.getStatus() == 5 || task.getStatus() == 6 || task.getStatus() == 8)) {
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
                        .set(MigrationTask::getFailureCode, "dataIncomplete")
                        .set(MigrationTask::getFailureArgs, "migratedRows=" + migratedRowCount + ",totalRows=" + totalRowCount)
                        .set(MigrationTask::getLastError, "迁移数据不完整：已迁移 " + migratedRowCount
                                + " 行，源表总行数 " + totalRowCount + " 行"));
                task.setFailureCode("dataIncomplete");
                task.setFailureArgs("migratedRows=" + migratedRowCount + ",totalRows=" + totalRowCount);
                publishStatus(task, 4, migratedRowCount, totalRowCount,
                        "迁移数据不完整：已迁移 " + migratedRowCount + " 行，源表总行数 " + totalRowCount + " 行");
                return;
            }

            // v3.9：已迁移行数超过预统计快照（migrated > total）的核对——total_rows 是任务提交
            // 时刻的 COUNT 快照，活跃业务表在迁移期间持续增长会使 migrated 超过快照值（正常现象）；
            // 但若目标表残留历史数据或写入异常，migrated 也会虚高。用目标表实际行数与 migrated_rows
            // 核对：相等说明数据写入完整（源表增长导致），同步更新 total_rows 供前端展示；
            // 不等说明目标表与迁移记录不一致，标记失败避免假完成。
            // v3.13 放宽：不再要求 totalRowCount > 0（total=0 且 migrated>0 同样需要核对并回填分母，
            // 消除「x / 0 行」的收尾盲区）
            if (migratedRowCount > totalRowCount) {
                try {
                    long destRowCount = countTargetRows(destConn, task.getDestSchema(), task.getDestTable(), destDs.getDbType());
                    if (destRowCount == migratedRowCount) {
                        log.info("已迁移行数超过预统计快照（源表迁移期间增长，目标表{}行与迁移行数一致）: " +
                                "taskId={}, 快照{}行 -> 实际{}行", taskId, totalRowCount, migratedRowCount);
                        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                .eq(MigrationTask::getId, taskId)
                                .eq(MigrationTask::getStatus, 2)
                                .set(MigrationTask::getTotalRows, migratedRowCount));
                    } else {
                        log.warn("目标表行数与迁移行数不一致: taskId={}, 目标表{}行, 已迁移{}行, 快照{}行，标记失败",
                                taskId, destRowCount, migratedRowCount, totalRowCount);
                        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                .eq(MigrationTask::getId, taskId)
                                .eq(MigrationTask::getStatus, 2)
                                .set(MigrationTask::getStatus, 4)
                                .set(MigrationTask::getEndTime, LocalDateTime.now())
                                .set(MigrationTask::getMigratedRows, migratedRowCount)
                                .set(MigrationTask::getFailureCode, "targetRowMismatch")
                                .set(MigrationTask::getFailureArgs, "targetRows=" + destRowCount + ",migratedRows=" + migratedRowCount)
                                .set(MigrationTask::getLastError, "目标表行数(" + destRowCount + ")与迁移行数("
                                        + migratedRowCount + ")不一致，疑似重复写入或写入异常"));
                        task.setFailureCode("targetRowMismatch");
                        task.setFailureArgs("targetRows=" + destRowCount + ",migratedRows=" + migratedRowCount);
                        publishStatus(task, 4, migratedRowCount, null,
                                "目标表行数(" + destRowCount + ")与迁移行数(" + migratedRowCount + ")不一致，疑似重复写入或写入异常");
                        return;
                    }
                } catch (Exception e) {
                    // 目标库连接已进入收尾阶段，核对失败不阻断完成（历史行为兼容）
                    log.warn("目标表行数核对失败（不阻断完成，请人工关注）: taskId={}, {}", taskId, e.getMessage());
                }
            }

            // v3.17 索引迁移：AFTER_DATA 时在数据迁移完成后创建二级索引（先导数据、后建索引，
            // 避免大表数据装载期间逐行维护索引开销，显著提升装载速度）。失败仅记 WARN，
            // 数据已迁移完成，索引缺失可由运维人工补建（不阻断完成标记）。
            if (migrateSecondaryIndexes
                    && "AFTER_DATA".equalsIgnoreCase(indexCreateTiming) && migrateMode != 1) {
                try {
                    assertTaskStillRunnable(taskId, context);
                    DDLGenerator idxGen = ddlGeneratorFactory.getGenerator(destDs.getDbType());
                    executeIndexDdl(destConn, idxGen, context.getTargetTableMeta());
                } catch (Exception e) {
                    log.warn("数据迁移完成后创建索引失败（数据已迁移，请人工关注）: taskId={}, 表={}, 原因={}",
                            taskId, tableFullName, e.getMessage());
                }
            }

            // 更新任务状态为已完成：条件更新，仅允许仍处于"运行中"的任务转为已完成，
            // 防止与并发的暂停/取消操作互相覆盖
            assertTaskStillRunnable(taskId, context);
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
                    .set(MigrationTask::getFailureCode, null)
                    .set(MigrationTask::getFailureArgs, null)
                    .set(MigrationTask::getLastError, null));

            log.info("迁移任务完成: taskId={}, 迁移{}行", taskId, context.getMigratedRows());
            publishStatus(task, 3, context.getMigratedRows(), context.getTotalRows(), null);

        } catch (TaskStoppedException e) {
            log.info("任务按暂停/取消状态停止: taskId={}, 原因={}", taskId, e.getMessage());
        } catch (Exception e) {
            log.error("迁移任务失败: taskId={}, 源表={}", taskId, tableFullName, e);
            String errorMsg = e.getMessage();
            if (errorMsg != null && errorMsg.length() > 500) {
                errorMsg = errorMsg.substring(0, 500) + "...";
            }
            task = taskMapper.selectById(taskId);
            // A pause/cancel can close a driver connection and surface as a JDBC
            // exception. Preserve its durable state instead of converting it to a
            // failure. Other failures use a 2 -> 4 CAS so a concurrent state change
            // cannot be overwritten.
            if (task != null && task.getStatus() != null
                    && (task.getStatus() == 5 || task.getStatus() == 6 || task.getStatus() == 8)) {
                log.info("任务异常发生时已被暂停/取消，保留当前状态: taskId={}, status={}",
                        taskId, task.getStatus());
            } else if (taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 2)
                    .set(MigrationTask::getStatus, 4)
                    .set(MigrationTask::getEndTime, LocalDateTime.now())
                    .set(MigrationTask::getFailureCode, "executionFailed")
                    .set(MigrationTask::getFailureArgs, null)
                    .set(MigrationTask::getLastError, errorMsg)) == 1) {
                if (task == null) {
                    task = new MigrationTask();
                    task.setId(taskId);
                }
                task.setStatus(4);
                task.setEndTime(LocalDateTime.now());
                task.setFailureCode("executionFailed");
                task.setFailureArgs(null);
                task.setLastError(errorMsg);
                publishStatus(task, 4, errorMsg);
            }
        } finally {
            // 关闭前显式回滚：部分驱动在 Connection.close() 时隐式提交未决事务，
            // 显式回滚保证失败批次不落库（阿里手册：事务需明确提交/回滚）
            try { if (destConn != null && !destConn.isClosed()) destConn.rollback(); } catch (Exception ex) { log.warn("关闭前回滚失败: taskId={}", taskId, ex); }
            try { if (srcConn != null) srcConn.close(); } catch (Exception ex) { log.warn("关闭源连接失败", ex); }
            try { if (destConn != null) destConn.close(); } catch (Exception ex) { log.warn("关闭目标连接失败", ex); }
            // Do this last: project deletion treats CANCELLING(8) as active until
            // rollback and both JDBC connections have completed their cleanup.
            finishCancellationAfterCleanup(taskId);
            runningContexts.remove(taskId);
        }
    }

    /**
     * v3.12：暂停时主动关闭任务的 JDBC 连接，使当前批次立即中断、worker 快速释放。
     * 幂等：连接可能已被 executor 收尾关闭，重复 close 安全（异常静默吞掉）；
     * 关闭连接会隐式回滚当前未提交批次，断点仍停留在上一批，恢复时续传无损。
     */
    private void interruptJdbcQuietly(MigrationContext ctx) {
        try {
            if (ctx.getSourceConnection() != null && !ctx.getSourceConnection().isClosed()) {
                ctx.getSourceConnection().close();
            }
        } catch (Exception e) {
            log.warn("暂停时关闭源连接失败（忽略）: taskId={}, {}", ctx.getTaskId(), e.getMessage());
        }
        try {
            if (ctx.getTargetConnection() != null && !ctx.getTargetConnection().isClosed()) {
                ctx.getTargetConnection().close();
            }
        } catch (Exception e) {
            log.warn("暂停时关闭目标连接失败（忽略）: taskId={}, {}", ctx.getTaskId(), e.getMessage());
        }
    }

    /**
     * 查询目标表实际行数（v3.9 完成校验核对用）
     * v3.22：委托统一方言工具引用标识符（PG 内核折叠小写），与 DDL 生成器/写入路径一致；
     * MySQL 走反引号（原双引号手工拼接在 MySQL 下可能失败，由调用方 catch 降级为 WARN 不阻断完成）
     */
    private long countTargetRows(Connection conn, String schema, String table, String dbType) throws Exception {
        String full = com.sqlmanager.common.util.SqlDialectUtil.quoteTableName(schema, table, dbType);
        try (java.sql.Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + full)) {
            return rs.next() ? rs.getLong(1) : -1L;
        }
    }

    /**
     * 检查目标表是否已存在（用于建表策略分支判断）
     * v3.22：PG 内核按存储字面量精确匹配标识符，且各版本迁移产生的大小写形态不同
     * （v3.9~v3.21 双引号大写 "USERS"、v3.22 起折叠小写 "users"），
     * 故枚举原始名/大写/小写候选；PG 系 schema 同样按折叠规则归一，与 DDL 引用一致
     */
    private boolean targetTableExists(Connection conn, String schema, String table, String dbType) {
        try {
            java.sql.DatabaseMetaData meta = conn.getMetaData();
            java.util.Set<String> candidates = new java.util.LinkedHashSet<>();
            if (table != null) {
                candidates.add(table);
                candidates.add(table.toUpperCase());
                candidates.add(table.toLowerCase());
            }
            boolean pgFamily = "POSTGRESQL".equalsIgnoreCase(dbType) || "HIGHGO".equalsIgnoreCase(dbType);
            String schemaPattern = pgFamily ? com.sqlmanager.common.util.SqlDialectUtil.foldPgCase(schema) : schema;
            for (String name : candidates) {
                try (java.sql.ResultSet rs = meta.getTables(null, schemaPattern, name, new String[]{"TABLE"})) {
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
     * v3.17：执行目标表二级索引迁移（生成并逐条执行 CREATE INDEX）。
     * 索引迁移与建表解耦为独立 DDL：generateCreateIndexes 仅产出非主键二级索引（主键已含于
     * CREATE TABLE）。单条索引创建失败按 WARN 记录并继续，避免索引 DDL 问题阻断整个迁移；
     * 数据完整性不受影响，索引缺失可由运维在目标库补建。
     */
    private void executeIndexDdl(Connection conn, DDLGenerator generator, TableMeta tableMeta) {
        java.util.List<String> idxSqls;
        try {
            idxSqls = generator.generateCreateIndexes(tableMeta);
        } catch (Exception e) {
            log.warn("生成索引 DDL 失败: 表={}, 原因={}",
                    tableMeta != null ? tableMeta.getTableName() : null, e.getMessage());
            return;
        }
        if (idxSqls == null || idxSqls.isEmpty()) {
            log.info("目标表 {} 无二级索引需迁移", tableMeta != null ? tableMeta.getTableName() : null);
            return;
        }
        for (String sql : idxSqls) {
            try (java.sql.Statement st = conn.createStatement()) {
                st.execute(sql);
                log.info("创建索引成功: 表={}, SQL={}", tableMeta.getTableName(), sql);
            } catch (java.sql.SQLException e) {
                log.warn("创建索引失败（继续）: 表={}, SQL={}, 原因={}",
                        tableMeta.getTableName(), sql, e.getMessage());
            }
        }
    }

    /** 执行 DDL 脚本，仅按 SQL 上下文之外的分号分割语句。 */
    private void executeDdlScript(Connection conn, String ddl) throws java.sql.SQLException {
        try (java.sql.Statement stmt = conn.createStatement()) {
            for (String sql : SqlStatementSplitter.split(ddl)) {
                stmt.execute(sql);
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

            // v3.25：分批提权提交（内部循环：预统计回填→ 最新 total_rows 排序→ 每批取小者提交），
            // 解决一次性提交时「后回填小表无法插队、未回填大表占 worker」的问题；
            // 期间任务状态已被置 1（重置），预统计前置（v3.11）由分批循环首轮统一承担
            int started = submitSmallFirstBatched(startTasks);
            successCount += started;
            if (started < startTasks.size()) {
                skipCount += (startTasks.size() - started);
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
                        ok = pauseTask(task);
                        break;
                    case "cancel":
                        ok = cancelTask(task);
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
        // v3.11：排序前有限等待预统计回填（见 refreshSortKeyWithPrefetch），
        // 避免新建任务首次提交时 total_rows 全空退化为按任务 id 排序
        // v3.25：分批提权提交（小表优先 + 后回填小表动态插队），代替一次性 FIFO 提交
        int started = submitSmallFirstBatched(pendingTasks);
        int rejected = pendingTasks.size() - started;

        Map<String, Object> data = new HashMap<>();
        data.put("startedCount", started);
        data.put("rejectedCount", rejected);
        if (rejected > 0) {
            data.put("message", "迁移执行队列已满，未提交的任务保持待执行状态，请稍后重试");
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

            srcConn = jdbcConnectionFactory.getConnection(srcDs);
            destConn = jdbcConnectionFactory.getConnection(destDs);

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
