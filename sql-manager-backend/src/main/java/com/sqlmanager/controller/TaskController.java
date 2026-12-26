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
import com.sqlmanager.engine.migration.BatchReader;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.CheckpointReconciliationRequiredException;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.engine.migration.MigrationExecutor;
import com.sqlmanager.engine.migration.MigrationMode;
import com.sqlmanager.engine.validation.RowCountValidator;
import com.sqlmanager.engine.validation.ValidationExecutor;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.engine.validation.ValidationScopeException;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.ProjectDependencyPlanner;
import com.sqlmanager.service.TargetConstraintInstaller;
import com.sqlmanager.service.TargetForeignKeyInspector;
import com.sqlmanager.service.TargetTablePlanner;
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
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

    private static final String PENDING_SHARD_TASK_IDS_SQL =
            "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3";
    private static final int DEPENDENCY_COORDINATOR_MAX_ATTEMPTS = 3;
    private static final long DEPENDENCY_RECOVERY_RETRY_DELAY_MS = 5_000L;

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private com.sqlmanager.service.ProjectAccessService projectAccess;

    @Autowired
    private com.sqlmanager.service.TaskPhaseService taskPhases;

    @Autowired
    private com.sqlmanager.service.TaskDiagnosticsService taskDiagnostics;

    @Autowired
    private MigrationExecutor migrationExecutor;

    @Autowired
    private CheckpointManager checkpointManager;

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private com.sqlmanager.config.RuntimeExecutionGate executionGate;

    @Autowired
    private com.sqlmanager.service.etl.EtlAdmissionGuard etlAdmission;

    @Autowired
    private com.sqlmanager.service.validation.ValidationRepairGuard repairGuard;

    @Autowired
    private JdbcConnectionFactory jdbcConnectionFactory;

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private RowCountValidator rowCountValidator;

    @Autowired
    private com.sqlmanager.service.validation.ValidationJobService validationJobService;

    @Autowired
    private ValidationReportMapper validationReportMapper;

    @Autowired
    private MetadataExtractorFactory metadataExtractorFactory;

    @Autowired
    private DDLGeneratorFactory ddlGeneratorFactory;

    @Autowired
    private TargetTablePlanner targetTablePlanner;

    @Autowired
    private TargetForeignKeyInspector targetForeignKeyInspector = new TargetForeignKeyInspector();

    @Autowired
    private TargetConstraintInstaller targetConstraintInstaller = new TargetConstraintInstaller();

    @Autowired
    private com.sqlmanager.service.RowCountPrefetchService rowCountPrefetchService;

    @Autowired
    private TaskSchedulingService taskSchedulingService;

    @Autowired
    private ProjectDependencyPlanner projectDependencyPlanner;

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

    /**
     * v3.29：在线孤儿排队巡检。协调器进程消失或线程池拒绝后，仍可能有任务停留在
     * QUEUED(7) 且无人认领；启动期恢复只能覆盖重启场景，因此需要一个在线巡检。
     */
    @Value("${migration.orphan-queued-scan-enabled:true}")
    private boolean orphanQueuedScanEnabled;

    @Value("${migration.orphan-queued-scan-interval-ms:60000}")
    private long orphanQueuedScanIntervalMs;

    /** 迁移执行线程池（@PostConstruct 中按 application.yml 配置创建） */
    private ThreadPoolExecutor executorService;
    private ScheduledExecutorService dependencyRecoveryExecutor;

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
        dependencyRecoveryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dependency-recovery");
            t.setDaemon(true);
            return t;
        });
        if (orphanQueuedScanEnabled && orphanQueuedScanIntervalMs > 0L) {
            dependencyRecoveryExecutor.scheduleWithFixedDelay(
                    this::sweepOrphanQueuedTasksSafely,
                    orphanQueuedScanIntervalMs, orphanQueuedScanIntervalMs,
                    TimeUnit.MILLISECONDS);
            log.info("排队任务孤儿巡检已启用: intervalMs={}", orphanQueuedScanIntervalMs);
        }
        log.info("迁移线程池已创建: 核心={}, 最大={}, 队列={}, 拒绝策略=AbortPolicy",
                executorCorePoolSize, executorMaxPoolSize, executorQueueCapacity);
    }

    @PreDestroy
    public void shutdownExecutor() {
        if (dependencyRecoveryExecutor != null) {
            dependencyRecoveryExecutor.shutdownNow();
        }
        pendingDependencyRecoveries.clear();
        dependencyRecoveryTaskOwners.clear();
        if (executorService != null) {
            executorService.shutdown();
        }
    }

    /** 运行中的迁移上下文（供进度查询和取消操作使用） */
    private final Map<Long, MigrationContext> runningContexts = new ConcurrentHashMap<>();

    /**
     * Covers the worker lifecycle from before QUEUED -> RUNNING CAS until final cleanup.
     * runningContexts is populated slightly later, so it cannot by itself prevent a
     * pause/resume ABA from admitting a second worker during initialization.
     */
    private final Map<Long, Object> workerClaims = new ConcurrentHashMap<>();

    /** One owner per active/recovering dependency task; delayed recovery chains are deduplicated by plan. */
    private final Map<String, DependencyRecovery> pendingDependencyRecoveries = new ConcurrentHashMap<>();
    private final Map<Long, String> dependencyRecoveryTaskOwners = new ConcurrentHashMap<>();

    /** 巡检候选：连续两个周期都无人认领才判定为孤儿，避免入队窗口误判。 */
    private final Set<Long> unownedQueuedCandidates = ConcurrentHashMap.newKeySet();

    /**
     * 安全提交迁移任务到线程池
     *
     * 提交结果枚举：
     * - SUBMITTED : 已提交到线程池（立即或排队执行）
     * - REJECTED  : 线程池已满或正在关闭，调用方必须恢复任务原状态
     */
    public enum SubmitStatus { SUBMITTED, REJECTED }

    private SubmitStatus safeSubmit(Runnable task) {
        executionGate.assertReady();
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
        executionGate.assertReady();
        Long taskId = task.getId();
        if (expectedStatus != 1 && expectedStatus != 4 && expectedStatus != 5) {
            return false;
        }
        if (requiresManualReconciliation(task)) {
            return false;
        }
        if (dependencyRecoveryTaskOwners.containsKey(taskId)) {
            return false;
        }
        // A worker can publish PAUSED/FAILED before its JDBC rollback and close
        // finish. Never queue a replacement for any restartable state until the
        // previous worker releases its lifecycle claim.
        if (hasLiveWorker(taskId)) {
            return false;
        }
        String previousError = task.getLastError();
        String previousFailureCode = task.getFailureCode();
        String previousFailureArgs = task.getFailureArgs();
        // This commits under the owning project's row lock before safeSubmit can
        // start a worker. A project delete therefore cannot race an enqueue.
        try {
            if (!taskSchedulingService.markQueued(taskId, task.getProjectId(), expectedStatus)) {
                return false;
            }
        } catch (com.sqlmanager.service.validation.ValidationRepairException protectedRepair) {
            throw protectedRepair;
        } catch (RuntimeException e) {
            // The transaction may have committed status=7 even though the proxy
            // lost the commit acknowledgement. Keep an owner and reconcile the
            // durable state online so a queued row is never left without a worker.
            failQueuedTask(task, e);
            String reason = safeMessage(e);
            throw new DependencyRejectedException("task.queueFailed",
                    "迁移任务无法安全排队: " + reason, e, reason);
        }
        task.setStatus(7);
        task.setFailureCode(null);
        task.setFailureArgs(null);
        task.setLastError(null);
        publishStatus(task, 7, null);
        if (safeSubmit(() -> executeMigration(task)) == SubmitStatus.SUBMITTED) {
            rowCountPrefetchService.ensureTotalRowsAsync(taskId);
            return true;
        }

        boolean restored;
        try {
            restored = taskSchedulingService.restoreRejectedQueue(taskId, expectedStatus, previousError,
                    previousFailureCode, previousFailureArgs);
        } catch (RuntimeException e) {
            failQueuedTask(task, e);
            String reason = safeMessage(e);
            throw new DependencyRejectedException("task.queueFailed",
                    "迁移执行线程池拒绝任务后无法确认原状态恢复结果: " + reason,
                    e, reason);
        }
        if (restored) {
            task.setStatus(expectedStatus);
            task.setFailureCode(previousFailureCode);
            task.setFailureArgs(previousFailureArgs);
            task.setLastError(previousError);
            publishStatus(task, expectedStatus, previousError);
        } else {
            // A concurrent pause/cancel may legitimately win. Recovery only changes
            // a row that is still orphaned in QUEUED and otherwise preserves it.
            failQueuedTask(task, new IllegalStateException("排队原状态恢复未命中任何任务"));
        }
        return false;
    }

    private boolean hasLiveWorker(Long taskId) {
        return taskId != null
                && (workerClaims.containsKey(taskId) || runningContexts.containsKey(taskId));
    }

    /**
     * Plans physical foreign-key dependencies before any selected task changes state.
     * A related task group uses one worker as a completion barrier: each child starts
     * only after all selected parent tasks have durably reached COMPLETED.
     */
    private DependencySubmission submitDependencyAware(List<MigrationTask> requestedTasks) {
        executionGate.assertReady();
        if (requestedTasks == null || requestedTasks.isEmpty()) {
            return DependencySubmission.empty();
        }
        Long projectId = requestedTasks.get(0).getProjectId();
        for (MigrationTask task : requestedTasks) {
            if (task == null || task.getProjectId() == null || !task.getProjectId().equals(projectId)) {
                throw new DependencyRejectedException("task.dependencyPlan.sameProject",
                        "强关联分析要求任务属于同一个迁移项目");
            }
            if (requiresManualReconciliation(task)) {
                throw new DependencyRejectedException("task.dependencyPlan.manualReconciliation",
                        "任务 " + task.getId()
                                + " 存在未核对的目标库状态，禁止启动或自动重试；请先人工核对目标表和断点",
                        task.getId());
            }
        }

        MigrationProject project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new DependencyRejectedException("task.dependencyPlan.projectMissing",
                    "迁移项目不存在，无法分析强关联");
        }
        DataSource source = dataSourceMapper.selectById(project.getSrcSourceId());
        if (source == null) {
            throw new DependencyRejectedException("task.dependencyPlan.sourceMissing",
                    "源数据源不存在，无法分析强关联");
        }
        try {
            for (MigrationTask task : requestedTasks) {
                if (!Integer.valueOf(MigrationMode.STRUCTURE_ONLY).equals(task.getMigrateMode())) {
                    ValidationQueryScope.sourcePredicate(task, source.getDbType());
                }
            }
        } catch (ValidationScopeException unsupported) {
            throw new DependencyRejectedException("project.task.filterUnsupported",
                    "当前源库或过滤表达式不支持可靠的范围迁移，请简化过滤或改用受支持源库", unsupported);
        }
        DataSource destination = dataSourceMapper.selectById(project.getDestSourceId());
        if (destination == null) {
            throw new DependencyRejectedException("task.dependencyPlan.destinationMissing",
                    "目标数据源不存在，无法锁定目标写入身份");
        }

        try (DestinationIdentityGuard.Lease ignored = DestinationIdentityGuard.acquire(destination)) {
            return submitDependencyAwareLocked(requestedTasks, projectId, project, source, destination);
        }
    }

    private DependencySubmission submitDependencyAwareLocked(List<MigrationTask> requestedTasks,
                                                               Long projectId,
                                                               MigrationProject project,
                                                               DataSource source,
                                                               DataSource destination) {
        List<MigrationTask> projectTasks = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                .eq(MigrationTask::getProjectId, projectId));
        DestinationTaskScope destinationScope = loadDestinationScopeTasks(
                project, projectTasks, destination);
        Set<String> targetConflicts = findTargetWriteConflicts(
                destinationScope.tasks, projectId, destinationScope.defaultNamespaces);
        if (!targetConflicts.isEmpty()) {
            String conflicts = targetConflicts.toString();
            throw new DependencyRejectedException("task.dependencyPlan.targetConflict",
                    "指向同一物理目标库的多个任务写入相同目标表，无法建立安全的强关联屏障: "
                            + conflicts, conflicts);
        }
        Set<Long> selectedIds = new LinkedHashSet<>();
        for (MigrationTask task : requestedTasks) {
            selectedIds.add(task.getId());
        }

        ProjectDependencyPlanner.DependencyPlan plan;
        try (Connection connection = jdbcConnectionFactory.getConnection(source)) {
            plan = projectDependencyPlanner.inspect(connection, source.getDbType(), projectTasks, selectedIds);
        } catch (Exception e) {
            String reason = safeMessage(e);
            throw new DependencyRejectedException("task.dependencyPlan.inspectFailed",
                    "无法安全分析表间外键依赖: " + reason, e, reason);
        }

        if (!plan.getCyclicComponents().isEmpty()) {
            String cycles = describeCycles(plan.getCyclicComponents());
            throw new DependencyRejectedException("task.dependencyPlan.cycle",
                    "检测到循环或自引用外键依赖，当前任务模型没有安全的延迟约束或两阶段回填能力，已拒绝执行: "
                            + cycles, cycles);
        }
        if (!plan.getBlockedUnselectedParentTaskIds().isEmpty()) {
            String parentIds = plan.getBlockedUnselectedParentTaskIds().toString();
            throw new DependencyRejectedException("task.dependencyPlan.unselectedParent",
                    "存在尚未完成且未包含在本次执行中的父任务，已拒绝启动子任务: " + parentIds,
                    parentIds);
        }
        if (!plan.getPartialParentTaskIds().isEmpty()) {
            String parentIds = plan.getPartialParentTaskIds().toString();
            throw new DependencyRejectedException("task.dependencyPlan.partialParent",
                    "强关联父任务必须迁移完整数据；仅结构或带 WHERE/时间窗口的父任务"
                            + "无法保证子表引用完整，已拒绝执行: " + parentIds,
                    parentIds);
        }
        if (!plan.getExternalParentTables().isEmpty()) {
            String parentTables = plan.getExternalParentTables().toString();
            throw new DependencyRejectedException("task.dependencyPlan.externalParent",
                    "外键父表未纳入当前迁移项目，无法验证目标父数据，已拒绝执行: " + parentTables,
                    parentTables);
        }

        verifyDataOnlyTargetRelations(plan, projectTasks, destination);

        if (!plan.hasInternalDependencies()) {
            int submitted;
            if (requestedTasks.size() == 1) {
                MigrationTask current = taskMapper.selectById(requestedTasks.get(0).getId());
                submitted = current != null && current.getStatus() != null
                        && enqueueMigration(current, current.getStatus()) ? 1 : 0;
            } else {
                submitted = submitSmallFirstBatched(requestedTasks);
            }
            return new DependencySubmission(submitted, plan.getPhysicalRelationCount(), false,
                    plan.getExternalParentTables());
        }

        int submitted = enqueueDependencyPlan(plan);
        return new DependencySubmission(submitted, plan.getPhysicalRelationCount(), true,
                plan.getExternalParentTables());
    }

    static Set<String> findTargetWriteConflicts(Collection<MigrationTask> tasks) {
        return findTargetWriteConflicts(tasks, null, Collections.emptyMap());
    }

    private static Set<String> findTargetWriteConflicts(Collection<MigrationTask> tasks,
                                                        Long focusProjectId,
                                                        Map<Long, String> defaultNamespaces) {
        if (tasks == null) {
            return Collections.emptySet();
        }
        List<MigrationTask> candidates = new ArrayList<>();
        for (MigrationTask task : tasks) {
            if (task == null || task.getDestTable() == null
                    || task.getDestTable().trim().isEmpty()) {
                continue;
            }
            candidates.add(task);
        }
        Set<String> conflicts = new LinkedHashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            MigrationTask left = candidates.get(i);
            String leftSchema = effectiveConflictSchema(left, defaultNamespaces);
            String leftTable = normalizedIdentifier(left.getDestTable());
            for (int j = i + 1; j < candidates.size(); j++) {
                MigrationTask right = candidates.get(j);
                if (focusProjectId != null
                        && !focusProjectId.equals(left.getProjectId())
                        && !focusProjectId.equals(right.getProjectId())) {
                    continue;
                }
                String rightSchema = effectiveConflictSchema(right, defaultNamespaces);
                String rightTable = normalizedIdentifier(right.getDestTable());
                if (!leftTable.equals(rightTable)
                        || (!leftSchema.isEmpty() && !rightSchema.isEmpty()
                        && !leftSchema.equals(rightSchema))) {
                    continue;
                }
                String leftDisplay = (leftSchema.isEmpty() ? "<default>" : leftSchema)
                        + "." + left.getDestTable().trim();
                String rightDisplay = (rightSchema.isEmpty() ? "<default>" : rightSchema)
                        + "." + right.getDestTable().trim();
                conflicts.add(leftDisplay + " <-> " + rightDisplay
                        + " projects=[" + left.getProjectId() + ", " + right.getProjectId() + "]"
                        + " taskIds=[" + left.getId() + ", " + right.getId() + "]");
            }
        }
        return conflicts;
    }

    private DestinationTaskScope loadDestinationScopeTasks(MigrationProject project,
                                                           List<MigrationTask> projectTasks,
                                                           DataSource destination) {
        if (project.getDestSourceId() == null) {
            return new DestinationTaskScope(projectTasks, Collections.emptyMap());
        }
        List<Long> equivalentDestinationIds = new ArrayList<>();
        Map<Long, DataSource> dataSourcesById = new HashMap<>();
        List<DataSource> allDataSources = dataSourceMapper.selectList(null);
        if (allDataSources != null) {
            for (DataSource candidate : allDataSources) {
                if (candidate != null && candidate.getId() != null) {
                    dataSourcesById.put(candidate.getId(), candidate);
                }
                if (candidate != null && candidate.getId() != null
                        && DestinationIdentityGuard.isSameTarget(destination, candidate)) {
                    equivalentDestinationIds.add(candidate.getId());
                }
            }
        }
        if (equivalentDestinationIds.isEmpty()) {
            equivalentDestinationIds.add(project.getDestSourceId());
        }
        List<MigrationProject> destinationProjects = projectMapper.selectList(
                new LambdaQueryWrapper<MigrationProject>()
                        .in(MigrationProject::getDestSourceId, equivalentDestinationIds));
        if (destinationProjects == null || destinationProjects.isEmpty()) {
            return new DestinationTaskScope(projectTasks, Collections.emptyMap());
        }
        List<Long> projectIds = new ArrayList<>();
        Map<Long, String> defaultNamespaces = new HashMap<>();
        for (MigrationProject destinationProject : destinationProjects) {
            if (destinationProject != null && destinationProject.getId() != null) {
                projectIds.add(destinationProject.getId());
                String namespace = firstConfiguredNamespace(destinationProject.getDestSchema());
                DataSource projectDestination = dataSourcesById.get(destinationProject.getDestSourceId());
                if (namespace == null && projectDestination != null) {
                    String dbType = projectDestination.getDbType() == null ? ""
                            : projectDestination.getDbType().trim().toUpperCase(Locale.ROOT);
                    if ("MYSQL".equals(dbType)) {
                        namespace = trimToNull(projectDestination.getDbName());
                    } else if ("ORACLE".equals(dbType) || "DAMENG".equals(dbType)
                            || "DM".equals(dbType)) {
                        namespace = trimToNull(projectDestination.getUsername());
                    }
                }
                if (namespace != null) {
                    defaultNamespaces.put(destinationProject.getId(), namespace);
                }
            }
        }
        if (projectIds.isEmpty()) {
            return new DestinationTaskScope(projectTasks, defaultNamespaces);
        }
        List<MigrationTask> destinationTasks = taskMapper.selectList(
                new LambdaQueryWrapper<MigrationTask>()
                        .in(MigrationTask::getProjectId, projectIds));
        return new DestinationTaskScope(
                destinationTasks == null ? projectTasks : destinationTasks, defaultNamespaces);
    }

    private static String effectiveConflictSchema(MigrationTask task,
                                                  Map<Long, String> defaultNamespaces) {
        String explicit = normalizedIdentifier(task.getDestSchema());
        if (!explicit.isEmpty() || task.getProjectId() == null || defaultNamespaces == null) {
            return explicit;
        }
        return normalizedIdentifier(defaultNamespaces.get(task.getProjectId()));
    }

    private static String firstConfiguredNamespace(String schemas) {
        if (schemas == null) {
            return null;
        }
        for (String schema : schemas.split(",")) {
            String normalized = trimToNull(schema);
            if (normalized != null) {
                return normalized;
            }
        }
        return null;
    }

    private static String normalizedIdentifier(String identifier) {
        return identifier == null ? "" : identifier.trim().toLowerCase(Locale.ROOT);
    }

    private static final class DestinationTaskScope {
        private final List<MigrationTask> tasks;
        private final Map<Long, String> defaultNamespaces;

        private DestinationTaskScope(List<MigrationTask> tasks,
                                     Map<Long, String> defaultNamespaces) {
            this.tasks = tasks;
            this.defaultNamespaces = defaultNamespaces;
        }
    }

    private int enqueueDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan) {
        List<QueuedTaskSnapshot> queued = new ArrayList<>();
        List<MigrationTask> currentTasks = new ArrayList<>();
        for (MigrationTask planned : plan.getOrderedTasks()) {
            MigrationTask current = taskMapper.selectById(planned.getId());
            if (current == null || current.getStatus() == null
                    || (current.getStatus() != 1 && current.getStatus() != 4 && current.getStatus() != 5)
                    || requiresManualReconciliation(current)
                    || dependencyRecoveryTaskOwners.containsKey(current.getId())
                    || hasLiveWorker(current.getId())) {
                return 0;
            }
            queued.add(new QueuedTaskSnapshot(current));
            currentTasks.add(current);
        }
        String planKey = dependencyPlanKey(plan);
        if (!claimDependencyPlan(plan, planKey)) {
            return 0;
        }
        try {
            taskSchedulingService.markDependencyGroupQueued(
                    currentTasks.get(0).getProjectId(), currentTasks);
        } catch (TaskSchedulingService.QueueGroupRejectedException e) {
            releaseDependencyPlan(plan, planKey);
            log.info("强关联任务组排队状态已变化，整组未提交: {}", e.getMessage());
            return 0;
        } catch (com.sqlmanager.service.validation.ValidationRepairException protectedRepair) {
            releaseDependencyPlan(plan, planKey);
            throw protectedRepair;
        } catch (RuntimeException e) {
            // A transaction-proxy exception can mean "commit succeeded but the
            // acknowledgement was lost". Do not release the plan ownership until
            // online recovery has proved that no member remains queued.
            failQueuedDependencyPlan(plan, e);
            String reason = safeMessage(e);
            throw new DependencyRejectedException("task.dependencyPlan.queueFailed",
                    "强关联任务组无法原子排队: " + reason, e, reason);
        }
        for (MigrationTask current : currentTasks) {
            current.setStatus(7);
            current.setFailureCode(null);
            current.setFailureArgs(null);
            current.setLastError(null);
            publishStatus(current, 7, null);
        }

        if (safeSubmit(() -> executeDependencyPlan(plan)) == SubmitStatus.REJECTED) {
            try {
                restoreDependencyQueue(currentTasks.get(0).getProjectId(), queued);
                releaseDependencyPlan(plan, planKey);
            } catch (RuntimeException restoreFailure) {
                failQueuedDependencyPlan(plan, restoreFailure);
                throw restoreFailure;
            }
            return 0;
        }
        for (QueuedTaskSnapshot snapshot : queued) {
            MigrationTask queuedTask = snapshot.task;
            rowCountPrefetchService.ensureTotalRowsAsync(queuedTask.getId());
        }
        log.info("强关联任务组已按拓扑顺序排队: tasks={}, relations={}, externalParents={}",
                queued.size(), plan.getPhysicalRelationCount(), plan.getExternalParentTables().size());
        return queued.size();
    }

    void executeDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan) {
        try (com.sqlmanager.service.etl.EtlAdmissionGuard.LegacyLease ignored = etlAdmission.enterLegacy()) {
            executeAdmittedDependencyPlan(plan);
        } catch (com.sqlmanager.service.etl.EtlFlowException denied) {
            failQueuedDependencyPlan(plan, denied);
        }
    }

    private void executeAdmittedDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan) {
        String planKey = dependencyPlanKey(plan);
        for (MigrationTask planned : plan.getOrderedTasks()) {
            RuntimeException lastFailure = null;
            boolean handled = false;
            for (int attempt = 1; attempt <= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS; attempt++) {
                try {
                    executeDependencyPlanMember(plan, planned);
                    handled = true;
                    break;
                } catch (RuntimeException e) {
                    lastFailure = e;
                    log.warn("强关联任务协调器管理库操作失败，将重试: taskId={}, attempt={}/{}, reason={}",
                            planned.getId(), attempt, DEPENDENCY_COORDINATOR_MAX_ATTEMPTS, safeMessage(e));
                }
            }
            if (!handled) {
                failQueuedDependencyPlan(plan, lastFailure);
                return;
            }
            dependencyRecoveryTaskOwners.remove(planned.getId(), planKey);
        }
        installDeferredForeignKeys(plan);
    }

    /**
     * A data-only child never rebuilds target structure, so its pre-existing target
     * constraint is the only thing preventing orphan rows. The target must already
     * carry an equivalent, enabled and trusted foreign key; otherwise the run is
     * rejected before any task changes state.
     */
    private void verifyDataOnlyTargetRelations(ProjectDependencyPlanner.DependencyPlan plan,
                                               List<MigrationTask> projectTasks,
                                               DataSource destination) {
        Map<Long, MigrationTask> tasksById = new LinkedHashMap<>();
        for (MigrationTask task : projectTasks) {
            if (task != null && task.getId() != null) {
                tasksById.put(task.getId(), task);
            }
        }
        List<ProjectDependencyPlanner.ForeignKeyRelation> dataOnlyRelations = new ArrayList<>();
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : plan.getForeignKeyRelations()) {
            if (relation == null) {
                continue;
            }
            MigrationTask child = tasksById.get(relation.getChildTaskId());
            if (child == null || migratesStructureSafely(child)) {
                continue;
            }
            dataOnlyRelations.add(relation);
        }
        if (dataOnlyRelations.isEmpty()) {
            return;
        }
        Set<String> unsafe;
        try (Connection connection = jdbcConnectionFactory.getConnection(destination)) {
            unsafe = targetForeignKeyInspector.findUnsafeEquivalentRelations(
                    connection, destination.getDbType(), dataOnlyRelations, projectTasks);
        } catch (Exception e) {
            String reason = safeMessage(e);
            throw new DependencyRejectedException(
                    "task.dependencyPlan.targetRelationInspectFailed",
                    "无法验证目标端外键等价性: " + reason, e, reason);
        }
        if (!unsafe.isEmpty()) {
            String details = unsafe.toString();
            throw new DependencyRejectedException(
                    "task.dependencyPlan.targetRelationMissing",
                    "纯数据迁移要求目标表已存在等价且启用的外键约束，已拒绝执行: " + details,
                    details);
        }
    }

    /**
     * Restores the source foreign keys that a structure migration intentionally
     * deferred. Every member of the group has finished loading by now, so the
     * constraints can be added and validated in one pass, including cyclic and
     * self-referencing relations that cannot be created in dependency order.
     */
    private void installDeferredForeignKeys(ProjectDependencyPlanner.DependencyPlan plan) {
        List<ProjectDependencyPlanner.ForeignKeyRelation> relations;
        try {
            relations = deferredInstallRelations(plan);
        } catch (RuntimeException e) {
            log.error("解析延迟外键关系失败: {}", safeMessage(e), e);
            return;
        }
        if (relations.isEmpty()) {
            return;
        }
        try {
            installResolvedDeferredForeignKeys(plan, relations);
        } catch (RuntimeException e) {
            // 数据已经装载完成，后置约束补建不能反向杀死协调器线程；失败必须持久化可见。
            log.error("延迟外键补建发生未预期错误: {}", safeMessage(e), e);
            try {
                recordDeferredConstraintFailure(relations, safeMessage(e));
            } catch (RuntimeException recordingFailure) {
                log.warn("记录延迟外键补建异常时再次失败: {}", safeMessage(recordingFailure));
            }
        }
    }

    private void installResolvedDeferredForeignKeys(
            ProjectDependencyPlanner.DependencyPlan plan,
            List<ProjectDependencyPlanner.ForeignKeyRelation> relations) {
        if (!allGroupMembersCompleted(plan)) {
            log.warn("强关联任务组未全部完成，跳过延迟外键补建: relations={}", relations.size());
            return;
        }
        MigrationTask anchor = plan.getOrderedTasks().get(0);
        MigrationProject project = projectMapper.selectById(anchor.getProjectId());
        if (project == null) {
            recordDeferredConstraintFailure(relations, "迁移项目不存在，无法补建外键约束");
            return;
        }
        DataSource destination = dataSourceMapper.selectById(project.getDestSourceId());
        if (destination == null) {
            recordDeferredConstraintFailure(relations, "目标数据源不存在，无法补建外键约束");
            return;
        }
        try (DestinationIdentityGuard.Lease ignored = DestinationIdentityGuard.acquire(destination)) {
            repairGuard.assertTaskSafe(anchor.getId());
            Set<Long> childIds = new LinkedHashSet<>();
            for (ProjectDependencyPlanner.ForeignKeyRelation relation : relations) childIds.add(relation.getChildTaskId());
            if (validationJobService.hasActiveJobs(childIds)) throw new IllegalStateException("校验占用目标表，延迟约束未安装");
            recordConstraintPhases(relations, "RUNNING", null);
            try (Connection connection = jdbcConnectionFactory.getConnection(destination)) {
                connection.setAutoCommit(true);
                TargetConstraintInstaller.InstallResult result = targetConstraintInstaller.install(
                        connection, destination.getDbType(), relations,
                        deferredConstraintEndpoints(plan, relations));
                log.info("强关联任务组延迟外键补建完成: created={}, alreadyPresent={}, duplicate={}",
                        result.getCreatedCount(), result.getAlreadyPresent().size(),
                        result.getDuplicateRelations().size());
            }
            recordConstraintPhases(relations, "SUCCEEDED", null);
            for (Long childId : childIds) {
                MigrationTask current = taskMapper.selectById(childId);
                if (current != null) clearDeferredConstraintWarning(childId, current.getExecutionGeneration());
            }
        } catch (Exception e) {
            String reason = safeMessage(e);
            log.error("强关联任务组延迟外键补建失败，目标结构可能缺少源端外键: {}", reason, e);
            recordDeferredConstraintFailure(relations, reason);
        }
    }

    private void recordConstraintPhases(List<ProjectDependencyPlanner.ForeignKeyRelation> relations,
                                        String status, String failureCode) {
        Set<Long> children = new LinkedHashSet<>();
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : relations) children.add(relation.getChildTaskId());
        for (Long childId : children) {
            MigrationTask current = taskMapper.selectById(childId);
            if (current != null) taskPhases.record(childId, current.getExecutionGeneration(), "CONSTRAINT", status, failureCode, null);
        }
    }

    private List<ProjectDependencyPlanner.ForeignKeyRelation> deferredInstallRelations(
            ProjectDependencyPlanner.DependencyPlan plan) {
        Set<Long> structureTaskIds = new LinkedHashSet<>();
        for (MigrationTask task : plan.getOrderedTasks()) {
            if (task != null && task.getId() != null && migratesStructureSafely(task)) {
                structureTaskIds.add(task.getId());
            }
        }
        List<ProjectDependencyPlanner.ForeignKeyRelation> result = new ArrayList<>();
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : plan.getForeignKeyRelations()) {
            if (relation == null || relation.getParentTaskId() == null) {
                continue;
            }
            if (structureTaskIds.contains(relation.getChildTaskId())) {
                result.add(relation);
            }
        }
        return result;
    }

    /**
     * Relation endpoints can include a parent that already completed in an earlier
     * run, so its destination table name is loaded from the management database
     * instead of assuming every parent is part of this group.
     */
    private Collection<MigrationTask> deferredConstraintEndpoints(
            ProjectDependencyPlanner.DependencyPlan plan,
            List<ProjectDependencyPlanner.ForeignKeyRelation> relations) {
        Map<Long, MigrationTask> endpoints = new LinkedHashMap<>();
        for (MigrationTask task : plan.getOrderedTasks()) {
            if (task != null && task.getId() != null) {
                endpoints.put(task.getId(), task);
            }
        }
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : relations) {
            Long[] taskIds = {relation.getChildTaskId(), relation.getParentTaskId()};
            for (Long taskId : taskIds) {
                if (taskId == null || endpoints.containsKey(taskId)) {
                    continue;
                }
                MigrationTask endpoint = taskMapper.selectById(taskId);
                if (endpoint != null) {
                    endpoints.put(taskId, endpoint);
                }
            }
        }
        return endpoints.values();
    }

    private boolean allGroupMembersCompleted(ProjectDependencyPlanner.DependencyPlan plan) {
        for (MigrationTask task : plan.getOrderedTasks()) {
            MigrationTask current = taskMapper.selectById(task.getId());
            if (current == null || current.getStatus() == null || current.getStatus() != 3) {
                return false;
            }
        }
        return true;
    }

    /**
     * The data is already in the target, so the task stays completed rather than
     * being reported as a failed migration. The missing constraint is recorded
     * durably on every affected child task and broadcast to the UI, because a
     * silently missing foreign key is exactly the failure mode being fixed.
     */
    private void recordDeferredConstraintFailure(
            List<ProjectDependencyPlanner.ForeignKeyRelation> relations, String reason) {
        String message = "延迟外键补建失败: " + reason;
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        Set<Long> childTaskIds = new LinkedHashSet<>();
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : relations) {
            if (relation.getChildTaskId() != null) {
                childTaskIds.add(relation.getChildTaskId());
            }
        }
        for (Long taskId : childTaskIds) {
            try {
                MigrationTask current = taskMapper.selectById(taskId);
                if (current != null) {
                    taskPhases.record(taskId, current.getExecutionGeneration(), "CONSTRAINT", "FAILED", "CONSTRAINT_INSTALL_FAILED", null);
                    recordDeferredConstraintWarning(taskId, current.getExecutionGeneration(), message);
                    publishStatus(current, current.getStatus() == null ? 3 : current.getStatus(),
                            current.getMigratedRows(), current.getTotalRows(), message);
                }
            } catch (RuntimeException e) {
                log.warn("记录延迟外键补建失败状态时出错: taskId={}, {}", taskId, safeMessage(e));
            }
        }
    }

    private static boolean migratesStructureSafely(MigrationTask task) {
        try {
            return MigrationMode.migratesStructure(task.getMigrateMode());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("任务 " + task.getId() + " 的" + e.getMessage(), e);
        }
    }

    private boolean claimDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan, String planKey) {
        List<Long> claimed = new ArrayList<>();
        for (MigrationTask task : plan.getOrderedTasks()) {
            if (task == null || task.getId() == null
                    || dependencyRecoveryTaskOwners.putIfAbsent(task.getId(), planKey) != null) {
                for (Long taskId : claimed) {
                    dependencyRecoveryTaskOwners.remove(taskId, planKey);
                }
                return false;
            }
            claimed.add(task.getId());
        }
        return !claimed.isEmpty();
    }

    private void releaseDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan, String planKey) {
        for (MigrationTask task : plan.getOrderedTasks()) {
            if (task != null && task.getId() != null) {
                dependencyRecoveryTaskOwners.remove(task.getId(), planKey);
            }
        }
    }

    private static String dependencyPlanKey(ProjectDependencyPlanner.DependencyPlan plan) {
        List<Long> taskIds = new ArrayList<>();
        Long projectId = null;
        for (MigrationTask task : plan.getOrderedTasks()) {
            if (task == null || task.getId() == null) {
                continue;
            }
            if (projectId == null) {
                projectId = task.getProjectId();
            }
            taskIds.add(task.getId());
        }
        Collections.sort(taskIds);
        return String.valueOf(projectId) + ":" + taskIds;
    }

    private void executeDependencyPlanMember(ProjectDependencyPlanner.DependencyPlan plan,
                                             MigrationTask planned) {
        MigrationTask current = taskMapper.selectById(planned.getId());
        if (current == null || current.getStatus() == null || current.getStatus() != 7) {
            return;
        }
        Set<Long> prerequisites = plan.getPrerequisites(current.getId());
        Set<Long> incomplete = incompletePrerequisites(prerequisites);
        if (!incomplete.isEmpty()) {
            markDependencyBlocked(current, incomplete);
            return;
        }
        executeMigration(current);
    }

    /**
     * A coordinator must never disappear while leaving its group permanently queued.
     * After bounded retries, every member still owned by this plan (status 7) becomes
     * an ordinary retryable failure. Completed, paused, cancelled, or already running
     * members win through the status predicate and are not overwritten.
     */
    private void failQueuedDependencyPlan(ProjectDependencyPlanner.DependencyPlan plan,
                                          RuntimeException failure) {
        registerQueueRecovery(dependencyPlanKey(plan), plan.getOrderedTasks(), failure,
                "强关联任务协调失败，未执行: ");
    }

    private void failQueuedTask(MigrationTask task, RuntimeException failure) {
        String key = "single:" + task.getProjectId() + ":" + task.getId();
        registerQueueRecovery(key, Collections.singletonList(task), failure,
                "迁移任务排队结果无法确认，未执行: ");
    }

    /**
     * Sweeps QUEUED(7) tasks that no in-memory owner claims. A task is only
     * recovered after two consecutive scans observe the same unowned row, which
     * removes the short window between the durable queue transition and the worker
     * registering its claim without depending on clock accuracy.
     */
    void sweepOrphanQueuedTasks() {
        if (!executionGate.isReady()) { return; }
        List<MigrationTask> queued = taskMapper.selectList(
                new LambdaQueryWrapper<MigrationTask>()
                        .eq(MigrationTask::getStatus, 7));
        if (queued == null || queued.isEmpty()) {
            unownedQueuedCandidates.clear();
            return;
        }
        Set<Long> unowned = new LinkedHashSet<>();
        List<MigrationTask> orphans = new ArrayList<>();
        for (MigrationTask task : queued) {
            if (task == null || task.getId() == null) {
                continue;
            }
            // 只信任查询条件不足以覆盖并发：识别前必须确认这一行确实仍在排队，
            // 否则会把已被 worker 认领、正在运行的任务误判为孤儿。
            if (task.getStatus() == null || task.getStatus() != 7) {
                continue;
            }
            if (isQueuedTaskOwned(task.getId())) {
                continue;
            }
            unowned.add(task.getId());
            if (unownedQueuedCandidates.contains(task.getId())) {
                orphans.add(task);
            }
        }
        unownedQueuedCandidates.retainAll(unowned);
        unownedQueuedCandidates.addAll(unowned);
        for (MigrationTask orphan : orphans) {
            unownedQueuedCandidates.remove(orphan.getId());
            log.warn("排队任务连续两个巡检周期无人认领，按可重试失败处置: taskId={}, projectId={}",
                    orphan.getId(), orphan.getProjectId());
            registerQueueRecovery("orphan:" + orphan.getProjectId() + ":" + orphan.getId(),
                    Collections.singletonList(orphan),
                    new IllegalStateException("排队任务失去执行归属，无人认领"),
                    "排队任务失去执行归属: ");
        }
    }

    private void sweepOrphanQueuedTasksSafely() {
        try {
            sweepOrphanQueuedTasks();
        } catch (RuntimeException e) {
            log.warn("排队任务孤儿巡检失败，将在下个周期重试: {}", safeMessage(e));
        }
    }

    /**
     * In-memory ownership is authoritative for the supported single-instance
     * deployment: a dependency-coordinator owner or a live worker protects the row.
     */
    boolean isQueuedTaskOwned(Long taskId) {
        return taskId != null
                && (hasLiveWorker(taskId) || dependencyRecoveryTaskOwners.containsKey(taskId));
    }

    private void registerQueueRecovery(String key, Collection<MigrationTask> tasks,
                                       RuntimeException failure, String messagePrefix) {
        String reason = safeMessage(failure);
        String message = messagePrefix + reason;
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        DependencyRecovery recovery = new DependencyRecovery(key, tasks, message);
        DependencyRecovery existing = pendingDependencyRecoveries.putIfAbsent(recovery.key, recovery);
        if (existing != null) {
            return;
        }
        for (Long taskId : new ArrayList<>(recovery.unresolvedTaskIds)) {
            String owner = dependencyRecoveryTaskOwners.putIfAbsent(taskId, recovery.key);
            if (owner != null && !owner.equals(recovery.key)) {
                recovery.unresolvedTaskIds.remove(taskId);
            }
        }
        attemptDependencyRecovery(recovery);
    }

    private void attemptDependencyRecovery(DependencyRecovery recovery) {
        if (!executionGate.isReady()) { return; }
        for (Long taskId : new ArrayList<>(recovery.unresolvedTaskIds)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            MigrationTask planned = recovery.tasksById.get(taskId);
            try {
                int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 7)
                        .set(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getEndTime, LocalDateTime.now())
                        .set(MigrationTask::getFailureCode, "executionFailed")
                        .set(MigrationTask::getFailureArgs, null)
                        .set(MigrationTask::getLastError, recovery.message));
                if (updated == 1) {
                    planned.setStatus(4);
                    planned.setFailureCode("executionFailed");
                    planned.setFailureArgs(null);
                    planned.setLastError(recovery.message);
                    publishStatus(planned, 4, recovery.message);
                    resolveDependencyRecoveryTask(recovery, taskId);
                    continue;
                }
                MigrationTask current = taskMapper.selectById(taskId);
                if (current == null || current.getStatus() == null || current.getStatus() != 7) {
                    resolveDependencyRecoveryTask(recovery, taskId);
                }
            } catch (RuntimeException cleanupFailure) {
                log.error("强关联任务协调失败后无法释放排队任务: taskId={}, reason={}",
                        taskId, safeMessage(cleanupFailure), cleanupFailure);
            }
        }
        if (recovery.unresolvedTaskIds.isEmpty()) {
            pendingDependencyRecoveries.remove(recovery.key, recovery);
            return;
        }
        scheduleDependencyRecovery(recovery);
    }

    private void resolveDependencyRecoveryTask(DependencyRecovery recovery, Long taskId) {
        recovery.unresolvedTaskIds.remove(taskId);
        // Keep the final task owner until the plan-level deduplication entry is
        // gone. Otherwise a new plan can claim all task ids in the narrow window,
        // fail, observe the stale recovery entry, and be left without either
        // recovery chain after this invocation removes that entry.
        if (recovery.unresolvedTaskIds.isEmpty()) {
            pendingDependencyRecoveries.remove(recovery.key, recovery);
        }
        dependencyRecoveryTaskOwners.remove(taskId, recovery.key);
    }

    private void scheduleDependencyRecovery(DependencyRecovery recovery) {
        ScheduledExecutorService scheduler = dependencyRecoveryExecutor;
        if (scheduler == null || scheduler.isShutdown()
                || pendingDependencyRecoveries.get(recovery.key) != recovery) {
            return;
        }
        try {
            scheduler.schedule(() -> {
                if (!Thread.currentThread().isInterrupted()
                        && pendingDependencyRecoveries.get(recovery.key) == recovery) {
                    attemptDependencyRecovery(recovery);
                }
            }, DEPENDENCY_RECOVERY_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            if (!scheduler.isShutdown()) {
                log.error("强关联任务恢复调度被拒绝: plan={}, reason={}",
                        recovery.key, safeMessage(e), e);
            }
        }
    }

    private Set<Long> incompletePrerequisites(Set<Long> prerequisiteIds) {
        Set<Long> incomplete = new LinkedHashSet<>();
        for (Long parentId : prerequisiteIds) {
            MigrationTask parent = taskMapper.selectById(parentId);
            if (parent == null || parent.getStatus() == null || parent.getStatus() != 3) {
                incomplete.add(parentId);
            }
        }
        return incomplete;
    }

    private void markDependencyBlocked(MigrationTask task, Set<Long> incompleteParentIds) {
        String failureArgs = joinIds(incompleteParentIds);
        String message = "父任务未完成，子任务未执行: " + failureArgs;
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                .eq(MigrationTask::getId, task.getId())
                .eq(MigrationTask::getStatus, 7)
                .set(MigrationTask::getStatus, 4)
                .set(MigrationTask::getEndTime, LocalDateTime.now())
                .set(MigrationTask::getFailureCode, "dependencyBlocked")
                .set(MigrationTask::getFailureArgs, failureArgs)
                .set(MigrationTask::getLastError, message));
        if (updated == 1) {
            task.setStatus(4);
            task.setFailureCode("dependencyBlocked");
            task.setFailureArgs(failureArgs);
            task.setLastError(message);
            publishStatus(task, 4, message);
        }
    }

    private void restoreDependencyQueue(Long projectId, List<QueuedTaskSnapshot> queued) {
        List<TaskSchedulingService.QueueRestoreState> restoreStates = new ArrayList<>();
        for (QueuedTaskSnapshot snapshot : queued) {
            restoreStates.add(new TaskSchedulingService.QueueRestoreState(
                    snapshot.task.getId(), snapshot.task.getProjectId(), snapshot.previousStatus,
                    snapshot.previousError, snapshot.previousFailureCode, snapshot.previousFailureArgs));
        }
        Set<Long> restoredTaskIds;
        try {
            restoredTaskIds = taskSchedulingService.restoreDependencyGroupQueued(projectId, restoreStates);
        } catch (RuntimeException e) {
            String reason = safeMessage(e);
            throw new DependencyRejectedException("task.dependencyPlan.restoreFailed",
                    "强关联任务组排队被拒绝，但无法原子恢复原状态: " + reason, e, reason);
        }
        for (QueuedTaskSnapshot snapshot : queued) {
            if (!restoredTaskIds.contains(snapshot.task.getId())) {
                continue;
            }
            snapshot.task.setStatus(snapshot.previousStatus);
            snapshot.task.setFailureCode(snapshot.previousFailureCode);
            snapshot.task.setFailureArgs(snapshot.previousFailureArgs);
            snapshot.task.setLastError(snapshot.previousError);
            publishStatus(snapshot.task, snapshot.previousStatus, snapshot.previousError);
        }
    }

    private String describeCycles(List<List<MigrationTask>> cycles) {
        List<String> groups = new ArrayList<>();
        for (List<MigrationTask> cycle : cycles) {
            List<String> tables = new ArrayList<>();
            for (MigrationTask task : cycle) {
                tables.add((task.getSrcSchema() == null || task.getSrcSchema().trim().isEmpty()
                        ? "" : task.getSrcSchema() + ".") + task.getSrcTable());
            }
            groups.add(tables.toString());
        }
        return String.join("; ", groups);
    }

    private boolean requiresManualReconciliation(MigrationTask task) {
        if (task == null) {
            return false;
        }
        return CheckpointManager.hasUnresolvedFailureCode(task.getFailureCode());
    }

    private String joinIds(Collection<Long> ids) {
        List<String> values = new ArrayList<>();
        for (Long id : ids) {
            values.add(String.valueOf(id));
        }
        return String.join(",", values);
    }

    private static Result<?> dependencyFailure(DependencyRejectedException error) {
        return Result.localizedFail(409, error.getMessage(), error.getMessageKey(), error.getMessageArgs());
    }

    private static Result<?> queueUnavailable() {
        return Result.localizedFail(429, "迁移执行队列已满或任务状态已变化，请稍后刷新并重试",
                "task.queueUnavailable");
    }

    private static Map<String, Object> dependencyWarning(Long projectId,
                                                          DependencyRejectedException error) {
        Map<String, Object> warning = new LinkedHashMap<>();
        warning.put("projectId", projectId);
        warning.put("message", error.getMessage());
        warning.put("messageKey", error.getMessageKey());
        warning.put("messageArgs", error.getMessageArgs());
        return warning;
    }

    private static String safeMessage(Throwable error) {
        return error == null || error.getMessage() == null || error.getMessage().trim().isEmpty()
                ? error == null ? "未知错误" : error.getClass().getSimpleName()
                : error.getMessage();
    }

    private static final class DependencyRejectedException extends RuntimeException {
        private final String messageKey;
        private final Object[] messageArgs;

        private DependencyRejectedException(String messageKey, String message, Object... messageArgs) {
            super(message);
            this.messageKey = messageKey;
            this.messageArgs = messageArgs == null ? new Object[0] : messageArgs.clone();
        }

        private DependencyRejectedException(String messageKey, String message, Throwable cause,
                                              Object... messageArgs) {
            super(message, cause);
            this.messageKey = messageKey;
            this.messageArgs = messageArgs == null ? new Object[0] : messageArgs.clone();
        }

        private String getMessageKey() {
            return messageKey;
        }

        private Object[] getMessageArgs() {
            return messageArgs.clone();
        }
    }

    private static final class QueuedTaskSnapshot {
        private final MigrationTask task;
        private final int previousStatus;
        private final String previousError;
        private final String previousFailureCode;
        private final String previousFailureArgs;

        private QueuedTaskSnapshot(MigrationTask task) {
            this.task = task;
            this.previousStatus = task.getStatus();
            this.previousError = task.getLastError();
            this.previousFailureCode = task.getFailureCode();
            this.previousFailureArgs = task.getFailureArgs();
        }
    }

    private static final class DependencyRecovery {
        private final String key;
        private final String message;
        private final Map<Long, MigrationTask> tasksById = new LinkedHashMap<>();
        private final Set<Long> unresolvedTaskIds = ConcurrentHashMap.newKeySet();

        private DependencyRecovery(String key, Collection<MigrationTask> tasks, String message) {
            this.key = key;
            this.message = message;
            for (MigrationTask task : tasks) {
                if (task == null || task.getId() == null) {
                    continue;
                }
                tasksById.put(task.getId(), task);
                unresolvedTaskIds.add(task.getId());
            }
        }
    }

    private static final class DependencySubmission {
        private final int submitted;
        private final int relationCount;
        private final boolean dependencyBarrier;
        private final Set<String> externalParents;

        private DependencySubmission(int submitted, int relationCount, boolean dependencyBarrier,
                                     Set<String> externalParents) {
            this.submitted = submitted;
            this.relationCount = relationCount;
            this.dependencyBarrier = dependencyBarrier;
            this.externalParents = externalParents;
        }

        private static DependencySubmission empty() {
            return new DependencySubmission(0, 0, false, Collections.emptySet());
        }
    }

    /** Raised when a pause, cancellation, deletion, or state race stops a worker. */
    private static final class TaskStoppedException extends RuntimeException {
        private TaskStoppedException(String message) {
            super(message);
        }
    }

    /** Carries an expected migration failure through the common durable cleanup path. */
    private static final class WorkerFailureException extends RuntimeException {
        private final String failureCode;
        private final String failureArgs;
        private final Long migratedRows;
        private final Long totalRows;
        private final boolean manualReconciliation;

        private WorkerFailureException(String message, String failureCode, String failureArgs,
                                       Long migratedRows, Long totalRows,
                                       boolean manualReconciliation) {
            super(message);
            this.failureCode = failureCode;
            this.failureArgs = failureArgs;
            this.migratedRows = migratedRows;
            this.totalRows = totalRows;
            this.manualReconciliation = manualReconciliation;
        }
    }

    /**
     * Checks durable task state at boundaries that can trigger external DDL or JDBC work.
     * The in-memory context makes a current JDBC operation interruptible; the durable
     * check also closes the narrow window before that context has been fully constructed.
     */
    private void assertTaskStillRunnable(Long taskId, MigrationContext context) {
        executionGate.assertOwnershipHeld();
        if (context != null && context.isCancelled()) {
            throw new TaskStoppedException("任务已被暂停或取消");
        }
        MigrationTask current = taskMapper.selectById(taskId);
        if (current == null || current.getStatus() == null || current.getStatus() != 2) {
            throw new TaskStoppedException("任务状态已变化，停止执行");
        }
        Long claimedGeneration = context == null ? null : context.getExecutionGeneration();
        if (claimedGeneration != null) {
            Long durableGeneration = current.getExecutionGeneration();
            long durableValue = durableGeneration == null ? 0L : durableGeneration;
            if (claimedGeneration != durableValue) {
                // pause→resume 会把状态重新置回 RUNNING(2)，仅比较状态无法识别
                // “新一代认领”。代次不一致说明本 worker 已失去认领，必须停止。
                throw new TaskStoppedException("任务已由新一代执行认领，停止失去认领的 worker");
            }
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
            interruptSourceJdbcQuietly(context);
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
        int targetStatus = (task.getStatus() == 2 || context != null
                || workerClaims.containsKey(task.getId())) ? 8 : 6;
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
        int failedWrites = 0;
        for (;;) {
            LocalDateTime endTime = LocalDateTime.now();
            try {
                int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 8)
                        .and(w -> w.isNull(MigrationTask::getFailureCode)
                                .or().notIn(MigrationTask::getFailureCode,
                                        CheckpointManager.COMMIT_PENDING_CODE,
                                        CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE))
                        .notInSql(MigrationTask::getId, PENDING_SHARD_TASK_IDS_SQL)
                        .set(MigrationTask::getStatus, 6)
                        .set(MigrationTask::getEndTime, endTime));
                if (updated == 0) {
                    MigrationTask current = awaitTaskStateForWorkerClaim(taskId);
                    if (current == null || !Integer.valueOf(8).equals(current.getStatus())) {
                        return;
                    }
                    if (isolateUncertainCancellation(taskId, current)) {
                        return;
                    }
                    failedWrites++;
                    if (failedWrites >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                        pauseWorkerClaimRecovery(taskId);
                    }
                    continue;
                }
                MigrationTask task = awaitTaskStateForWorkerClaim(taskId);
                if (task != null && Integer.valueOf(6).equals(task.getStatus())) {
                    task.setEndTime(endTime);
                    publishStatus(task, 6, null);
                }
                return;
            } catch (RuntimeException e) {
                failedWrites++;
                log.warn("任务取消收尾状态暂时无法确认，将保持 worker 所有权并重试: "
                                + "taskId={}, attempt={}, reason={}",
                        taskId, failedWrites, safeMessage(e));
                MigrationTask current = awaitTaskStateForWorkerClaim(taskId);
                if (current == null || !Integer.valueOf(8).equals(current.getStatus())) {
                    return;
                }
                if (failedWrites >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                    pauseWorkerClaimRecovery(taskId);
                }
            }
        }
    }

    /** Converts a protected CANCELLING row into a non-retryable reconciliation failure. */
    private boolean isolateUncertainCancellation(Long taskId, MigrationTask current) {
        LocalDateTime failedAt = LocalDateTime.now();
        String message = "取消时存在未确认的目标库提交，禁止自动重试，请人工核对目标表和断点";
        int isolated = 0;
        if (CheckpointManager.COMMIT_PENDING_CODE.equals(current.getFailureCode())
                || CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE.equals(current.getFailureCode())) {
            isolated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 8)
                    .in(MigrationTask::getFailureCode,
                            CheckpointManager.COMMIT_PENDING_CODE,
                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                    .set(MigrationTask::getStatus, 4)
                    .set(MigrationTask::getFailureCode,
                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                    .set(MigrationTask::getEndTime, failedAt)
                    .set(MigrationTask::getLastError, message));
        }
        if (isolated == 0) {
            isolated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                    .eq(MigrationTask::getId, taskId)
                    .eq(MigrationTask::getStatus, 8)
                    .inSql(MigrationTask::getId, PENDING_SHARD_TASK_IDS_SQL)
                    .set(MigrationTask::getStatus, 4)
                    .set(MigrationTask::getFailureCode,
                            CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE)
                    .set(MigrationTask::getEndTime, failedAt)
                    .set(MigrationTask::getLastError, message));
        }
        if (isolated != 1) {
            return false;
        }
        current.setStatus(4);
        current.setFailureCode(CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE);
        current.setEndTime(failedAt);
        current.setLastError(message);
        publishStatus(current, 4, message);
        return true;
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
        executionGate.assertReady();
        try {
            List<MigrationTask> pending = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .in(MigrationTask::getStatus, 1, 4, 5)
                    .orderByAsc(MigrationTask::getId));
            if (pending.isEmpty()) {
                log.info("启动自动执行：无待执行/失败/已暂停任务，跳过");
                return;
            }
            int submitted = 0;
            Map<Long, List<MigrationTask>> byProject = new LinkedHashMap<>();
            for (MigrationTask task : pending) {
                byProject.computeIfAbsent(task.getProjectId(), ignored -> new ArrayList<>()).add(task);
            }
            for (Map.Entry<Long, List<MigrationTask>> entry : byProject.entrySet()) {
                try {
                    submitted += submitDependencyAware(entry.getValue()).submitted;
                } catch (DependencyRejectedException e) {
                    log.error("启动自动执行跳过不安全的强关联任务组: projectId={}, reason={}",
                            entry.getKey(), e.getMessage());
                }
            }
            log.warn("启动自动执行：已提交 {} 个未完成任务；有物理外键时使用父完成屏障，无关联时保持小表优先", submitted);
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
    @GetMapping("/{taskId}/phases")
    @ApiOperation("查询当前执行代次的持久化阶段事实，旧任务未记录阶段返回 UNKNOWN")
    public Result<Map<String, Object>> phases(@PathVariable Long taskId) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) return Result.fail(404, "任务不存在");
        if (com.sqlmanager.common.security.ProjectViewPolicy.minimalView()) {
            Map<String, Object> minimal = new LinkedHashMap<>();
            minimal.put("taskId", taskId);
            minimal.put("executionGeneration", task.getExecutionGeneration());
            minimal.put("phases", minimalPhases(taskPhases.view(taskId, task.getExecutionGeneration())));
            return Result.success(minimal);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", taskId); data.put("executionGeneration", task.getExecutionGeneration());
        data.put("phases", taskPhases.view(taskId, task.getExecutionGeneration()));
        return Result.success(data);
    }

    private static List<Map<String, Object>> minimalPhases(List<Map<String, Object>> phases) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> phase : phases) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("phase", phase.get("phase"));
            summary.put("status", phase.get("status"));
            summary.put("updatedAt", phase.get("updatedAt"));
            result.add(summary);
        }
        return result;
    }

    @GetMapping("/{taskId}/diagnostics")
    @com.sqlmanager.config.RequireRoles({"ADMIN", "DBA"})
    @ApiOperation("只读导出绑定当前任务及代次的脱敏提交诊断包")
    public Result<Map<String, Object>> diagnostics(@PathVariable Long taskId) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) return Result.fail(404, "任务不存在");
        return Result.success(taskDiagnostics.snapshot(task));
    }

    @PostMapping("/{taskId}/constraints/retry")
    @com.sqlmanager.config.RequireRoles({"ADMIN", "DBA"})
    @ApiOperation("独立幂等补建约束，绑定已完成任务代次，不重跑数据")
    public Result<?> retryConstraints(@PathVariable Long taskId, @RequestBody Map<String, Object> params) {
        if (!executionGate.isReady()) return constraintFailure(503, "unavailable");
        Long expectedGeneration;
        try {
            Object value = params == null ? null : params.get("expectedExecutionGeneration");
            if (value == null || !value.toString().matches("[0-9]{1,19}")) return constraintFailure(400, "generationRequired");
            expectedGeneration = Long.valueOf(value.toString());
        } catch (NumberFormatException invalid) { return constraintFailure(400, "generationRequired"); }
        MigrationTask observed = taskMapper.selectById(taskId);
        if (observed == null) return Result.fail(404, "任务不存在");
        MigrationProject project = projectMapper.selectById(observed.getProjectId());
        if (project == null) return constraintFailure(409, "scopeChanged");
        DataSource destination = dataSourceMapper.selectById(project.getDestSourceId());
        DataSource source = dataSourceMapper.selectById(project.getSrcSourceId());
        if (destination == null || source == null) return constraintFailure(409, "scopeChanged");
        DestinationIdentityGuard.Lease targetLease = DestinationIdentityGuard.tryAcquire(destination);
        if (targetLease == null) return constraintFailure(409, "busy");
        try (DestinationIdentityGuard.Lease ignored = targetLease;
             com.sqlmanager.service.etl.EtlAdmissionGuard.LegacyLease legacy = etlAdmission.enterLegacy()) {
            repairGuard.assertTaskSafe(taskId);
            MigrationTask task = taskMapper.selectById(taskId);
            if (task == null || !expectedGeneration.equals(task.getExecutionGeneration())
                    || !project.getId().equals(task.getProjectId())) return constraintFailure(409, "scopeChanged");
            if (!Integer.valueOf(3).equals(task.getStatus()) || !migratesStructureSafely(task)) return constraintFailure(409, "completedStructureRequired");
            List<MigrationTask> projectTasks = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                    .eq(MigrationTask::getProjectId, project.getId()));
            DestinationTaskScope scope = loadDestinationScopeTasks(project, projectTasks, destination);
            if (scope.tasks == null || scope.tasks.isEmpty()) return constraintFailure(503, "unavailable");
            if (!findTargetWriteConflicts(scope.tasks, project.getId(), scope.defaultNamespaces).isEmpty()) return constraintFailure(409, "targetConflict");
            Set<Long> scopeIds = new LinkedHashSet<>();
            for (MigrationTask candidate : scope.tasks) {
                scopeIds.add(candidate.getId());
                if (hasLiveWorker(candidate.getId()) || dependencyRecoveryTaskOwners.containsKey(candidate.getId())
                        || isActiveTaskState(candidate.getStatus())) return constraintFailure(409, "busy");
                if (requiresManualReconciliation(candidate)) return constraintFailure(409, "protected");
            }
            checkpointManager.assertNoUnresolvedState(taskId);
            if (validationJobService.hasActiveJobs(scopeIds)) return constraintFailure(409, "busy");
            Long validations = validationReportMapper.selectCount(new LambdaQueryWrapper<com.sqlmanager.entity.ValidationReport>()
                    .in(com.sqlmanager.entity.ValidationReport::getTaskId, scopeIds).eq(com.sqlmanager.entity.ValidationReport::getResult, 0));
            if (validations == null) return constraintFailure(503, "unavailable");
            if (validations != 0L) return constraintFailure(409, "busy");
            ProjectDependencyPlanner.DependencyPlan plan;
            try (Connection connection = jdbcConnectionFactory.getConnection(source)) {
                plan = projectDependencyPlanner.inspectConstraints(connection, source.getDbType(), projectTasks, Collections.singleton(taskId));
            }
            if (!plan.getCyclicComponents().isEmpty() || !plan.getBlockedUnselectedParentTaskIds().isEmpty()
                    || !plan.getPartialParentTaskIds().isEmpty() || !plan.getExternalParentTables().isEmpty()) {
                return constraintFailure(409, "dependencyUnmet");
            }
            for (MigrationTask endpoint : deferredConstraintEndpoints(plan, plan.getForeignKeyRelations())) {
                if (!Integer.valueOf(3).equals(endpoint.getStatus()) || requiresManualReconciliation(endpoint)) return constraintFailure(409, "dependencyUnmet");
            }
            taskPhases.record(taskId, expectedGeneration, "CONSTRAINT", "RUNNING", null, null);
            try {
                TargetConstraintInstaller.InstallResult result;
                try (Connection target = jdbcConnectionFactory.getConnection(destination)) {
                    target.setAutoCommit(true);
                    result = targetConstraintInstaller.install(target, destination.getDbType(), plan.getForeignKeyRelations(),
                            deferredConstraintEndpoints(plan, plan.getForeignKeyRelations()));
                }
                taskPhases.record(taskId, expectedGeneration, "CONSTRAINT", "SUCCEEDED", null, null);
                clearDeferredConstraintWarning(taskId, expectedGeneration);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("taskId", taskId); data.put("executionGeneration", expectedGeneration);
                data.put("createdCount", result.getCreatedCount()); data.put("alreadyPresentCount", result.getAlreadyPresent().size());
                data.put("phases", taskPhases.view(taskId, expectedGeneration));
                return Result.success(data);
            } catch (Exception failed) {
                log.warn("约束独立重试安装或确认失败: taskId={}, generation={}", taskId, expectedGeneration, failed);
                taskPhases.record(taskId, expectedGeneration, "CONSTRAINT", "FAILED", "CONSTRAINT_INSTALL_FAILED", null);
                recordDeferredConstraintWarning(taskId, expectedGeneration, "约束补建失败，请检查目标端约束与数据完整性后重试");
                return constraintFailure(422, "installFailed");
            }
        } catch (com.sqlmanager.service.validation.ValidationRepairException protectedRepair) {
            throw protectedRepair;
        } catch (com.sqlmanager.service.etl.EtlFlowException occupied) {
            return constraintFailure(occupied.getStatus(), "protected");
        } catch (CheckpointReconciliationRequiredException protectedState) {
            return constraintFailure(409, "protected");
        } catch (Exception failure) {
            log.error("约束独立重试无法完成: taskId={}", taskId, failure);
            return constraintFailure(503, "unavailable");
        }
    }

    private static boolean isActiveTaskState(Integer state) {
        return state != null && (state == 2 || state == 5 || state == 7 || state == 8);
    }

    private static Result<?> constraintFailure(int code, String reason) {
        return Result.localizedFail(code, "约束操作未完成，请刷新阶段状态后检查保护原因或依赖", "task.constraintRetry." + reason);
    }

    private void clearDeferredConstraintWarning(Long taskId, Long generation) {
        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>().eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getExecutionGeneration, generation).eq(MigrationTask::getStatus, 3)
                .eq(MigrationTask::getFailureCode, "deferredConstraintFailed")
                .set(MigrationTask::getFailureCode, null).set(MigrationTask::getFailureArgs, null).set(MigrationTask::getLastError, null));
    }

    private void recordDeferredConstraintWarning(Long taskId, Long generation, String message) {
        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>().eq(MigrationTask::getId, taskId)
                .eq(MigrationTask::getExecutionGeneration, generation).eq(MigrationTask::getStatus, 3)
                .and(w -> w.isNull(MigrationTask::getFailureCode).or().eq(MigrationTask::getFailureCode, "deferredConstraintFailed"))
                .set(MigrationTask::getFailureCode, "deferredConstraintFailed").set(MigrationTask::getLastError, message));
    }

    @ApiOperation("获取任务实时进度（含速率/ETA/批次/断点）")
    @GetMapping("/{taskId}/progress")
    public Result<Map<String, Object>> progress(@PathVariable Long taskId) {
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }
        if (com.sqlmanager.common.security.ProjectViewPolicy.minimalView()) {
            Map<String, Object> minimal = new LinkedHashMap<>();
            minimal.put("taskId", taskId);
            minimal.put("hasCheckpoint", task.getLastPkValue() != null);
            minimal.put("migratedRows", task.getMigratedRows());
            minimal.put("totalRows", task.getTotalRows());
            minimal.put("isRunning", runningContexts.containsKey(taskId));
            return Result.success(minimal);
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

        if (com.sqlmanager.common.security.ProjectViewPolicy.minimalView()) {
            data.remove("lastPkValue");
            data.remove("checkpointTime");
            data.remove("lastError");
            data.remove("failureCode");
            data.remove("failureArgs");
            data.remove("errorRows");
            data.remove("currentBatch");
            data.remove("lastBatchSpeed");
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
        if (com.sqlmanager.common.security.ProjectViewPolicy.minimalView()) {
            Map<String, Object> minimal = new LinkedHashMap<>();
            minimal.put("taskId", taskId);
            minimal.put("hasCheckpoint", task.getLastPkValue() != null);
            minimal.put("migratedRows", task.getMigratedRows());
            minimal.put("totalRows", task.getTotalRows());
            minimal.put("isRunning", runningContexts.containsKey(taskId));
            return Result.success(minimal);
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
        if (com.sqlmanager.common.security.ProjectViewPolicy.minimalView()) {
            data.remove("lastPkValue");
            data.remove("checkpointTime");
        }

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
        executionGate.assertReady();
        MigrationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return Result.fail(404, "任务不存在");
        }

        switch (action) {
            case "start":
                if (task.getStatus() != 1 && task.getStatus() != 4 && task.getStatus() != 5) {
                    return Result.fail(400, "当前状态不允许启动");
                }
                if (requiresManualReconciliation(task)) {
                    return Result.localizedFail(409,
                            "目标库状态尚未核对，禁止启动；请先人工核对目标表和断点",
                            "task.commitReconciliation.startRequired");
                }
                try {
                    if (submitDependencyAware(Collections.singletonList(task)).submitted != 1) {
                        return queueUnavailable();
                    }
                } catch (DependencyRejectedException e) {
                    return dependencyFailure(e);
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
                if (hasLiveWorker(taskId)) {
                    return Result.fail(409, "暂停任务正在关闭数据库连接，请稍后再继续");
                }
                try {
                    if (submitDependencyAware(Collections.singletonList(task)).submitted != 1) {
                        return queueUnavailable();
                    }
                } catch (DependencyRejectedException e) {
                    return dependencyFailure(e);
                }
                break;

            case "cancel":
                if (!cancelTask(task)) {
                    return Result.fail(400, "当前状态不允许取消");
                }
                break;

            case "retry":
                if (requiresManualReconciliation(task)) {
                    return Result.localizedFail(409,
                            "目标库状态尚未核对，禁止重试；请先人工核对目标表和断点",
                            "task.commitReconciliation.retryRequired");
                }
                if (!checkpointManager.resetFailedTaskForRetry(taskId)) {
                    return Result.fail(400, "当前状态不允许重试");
                }
                task.setStatus(1); // 待执行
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
    void executeMigration(MigrationTask task) {
        if (task == null || task.getId() == null) {
            log.warn("忽略缺少任务 ID 的迁移执行请求");
            return;
        }
        Long taskId = task.getId();
        Object claim = new Object();
        if (workerClaims.putIfAbsent(taskId, claim) != null) {
            log.info("任务已有 worker 认领，跳过重复执行: taskId={}", taskId);
            return;
        }
        try (com.sqlmanager.service.etl.EtlAdmissionGuard.LegacyLease ignored = etlAdmission.enterLegacy()) {
            executeClaimedMigration(task);
        } catch (com.sqlmanager.service.etl.EtlFlowException denied) {
            failQueuedTask(task, denied);
        } finally {
            workerClaims.remove(taskId, claim);
            // Close the final cancellation race: before claim removal cancel writes
            // CANCELLING(8), while after removal it writes CANCELLED(6) directly.
            // This idempotent post-removal pass catches the former without leaving
            // a gap after the worker's inner cleanup pass.
            finishCancellationAfterCleanup(taskId);
        }
    }

    /**
     * Claims a queued task and reloads the durable row without releasing the
     * in-memory worker ownership during transient management-database failures.
     *
     * <p>An exception from the transactional update is not proof of rollback:
     * the database may already contain status=2 while only the commit
     * acknowledgement was lost. In that case this same worker is the only safe
     * owner and continues. If status is still 7 it retries the CAS; user states
     * such as PAUSED/CANCELLED always win.</p>
     */
    MigrationTask claimAndLoadQueuedTask(MigrationTask queuedTask) {
        executionGate.assertOwnershipHeld();
        if (queuedTask == null || queuedTask.getId() == null) {
            return null;
        }
        Long taskId = queuedTask.getId();
        int ambiguousAttempts = 0;
        boolean priorClaimOutcomeUnknown = false;
        for (;;) {
            boolean claimKnownSuccessful = false;
            boolean claimOutcomeUnknown = false;
            try {
                int updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                        .eq(MigrationTask::getId, taskId)
                        .eq(MigrationTask::getStatus, 7)
                        .and(w -> w.isNull(MigrationTask::getFailureCode)
                                .or().notIn(MigrationTask::getFailureCode,
                                        CheckpointManager.UNRESOLVED_FAILURE_CODES))
                        .notInSql(MigrationTask::getId,
                                "SELECT task_id FROM t_migration_shard_ckpt WHERE status = 3")
                        .set(MigrationTask::getStatus, 2)
                        .set(MigrationTask::getStartTime, LocalDateTime.now())
                        // 每次成功认领都推进执行代次。状态可能被 pause→resume 重新置回
                        // RUNNING(2)，只有代次能区分“同一次认领”与“新一代执行”。
                        .setSql("execution_generation = execution_generation + 1"));
                if (updated == 0) {
                    MigrationTask current = awaitTaskStateForWorkerClaim(taskId);
                    Integer currentStatus = current != null ? current.getStatus() : null;
                    // A previous update may commit after our first reconciliation
                    // read. Preserve that ambiguity across retry iterations: a
                    // subsequent CAS=0 followed by status=2 still belongs to this
                    // worker's earlier transition.
                    if (priorClaimOutcomeUnknown && Integer.valueOf(2).equals(currentStatus)) {
                        log.warn("已接管延迟提交的运行认领: taskId={}", taskId);
                        return current;
                    }
                    if (priorClaimOutcomeUnknown && Integer.valueOf(7).equals(currentStatus)) {
                        ambiguousAttempts++;
                        if (ambiguousAttempts >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                            pauseWorkerClaimRecovery(taskId);
                        }
                        continue;
                    }
                    log.info("任务已不处于本 worker 可认领的排队状态 (status={})，跳过执行: taskId={}",
                            currentStatus, taskId);
                    if (Integer.valueOf(8).equals(currentStatus)) {
                        finishCancellationAfterCleanup(taskId);
                    }
                    return null;
                }
                claimKnownSuccessful = true;
            } catch (RuntimeException e) {
                claimOutcomeUnknown = true;
                priorClaimOutcomeUnknown = true;
                ambiguousAttempts++;
                log.warn("任务运行状态认领结果无法确认，将核对持久状态: taskId={}, attempt={}, reason={}",
                        taskId, ambiguousAttempts, safeMessage(e));
            }

            MigrationTask current = awaitTaskStateForWorkerClaim(taskId);
            Integer status = current != null ? current.getStatus() : null;
            if (current == null || status == null) {
                log.warn("任务在运行状态认领期间被删除或状态缺失，停止执行: taskId={}", taskId);
                return null;
            }
            if (status == 2 && (claimKnownSuccessful || claimOutcomeUnknown)) {
                if (claimOutcomeUnknown) {
                    log.warn("已根据持久状态接管确认丢失的运行认领: taskId={}", taskId);
                }
                return current;
            }
            if (status == 7 && (claimKnownSuccessful || claimOutcomeUnknown)) {
                if (!claimOutcomeUnknown) {
                    ambiguousAttempts++;
                }
                if (ambiguousAttempts >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                    pauseWorkerClaimRecovery(taskId);
                }
                continue;
            }
            if (status == 8) {
                finishCancellationAfterCleanup(taskId);
            }
            log.info("任务在 worker 初始化前已被状态操作拦截: taskId={}, status={}",
                    taskId, status);
            return null;
        }
    }

    private MigrationTask awaitTaskStateForWorkerClaim(Long taskId) {
        int failedReads = 0;
        for (;;) {
            try {
                return taskMapper.selectById(taskId);
            } catch (RuntimeException e) {
                failedReads++;
                log.warn("任务运行认领后的持久状态暂时不可读，将保持 worker 所有权并重试: "
                                + "taskId={}, attempt={}, reason={}",
                        taskId, failedReads, safeMessage(e));
                if (failedReads >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                    pauseWorkerClaimRecovery(taskId);
                }
            }
        }
    }

    private void pauseWorkerClaimRecovery(Long taskId) {
        try {
            TimeUnit.MILLISECONDS.sleep(DEPENDENCY_RECOVERY_RETRY_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TaskStoppedException("任务运行认领恢复被系统关闭中断: taskId=" + taskId);
        }
    }

    private void executeClaimedMigration(MigrationTask task) {
        executionGate.assertOwnershipHeld();
        Long taskId = task.getId();
        String tableFullName = (task.getSrcSchema() != null ? task.getSrcSchema() + "." : "") + task.getSrcTable();
        log.info("开始异步执行迁移任务: taskId={}, 源表={}", taskId, tableFullName);

        // worker 线程真正开始执行时，将任务从"排队中(7)"原子转为"运行中(2)"。
        // 使用 CAS 式条件更新（WHERE status=7）而非先查后改，避免与排队期间的
        // 暂停/取消、启动孤儿恢复等并发操作互相覆盖状态；更新影响行数为 0 说明
        // 状态已被其他操作改变，直接跳过执行
        task = claimAndLoadQueuedTask(task);
        if (task == null) {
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
                .executionGeneration(task.getExecutionGeneration())
                .build();
        // Register the minimal context before opening connections. Pause/cancel can
        // therefore interrupt even the setup phases rather than waiting for data IO.
        MigrationContext existingContext = runningContexts.putIfAbsent(taskId, context);
        if (existingContext != null) {
            // Another registered context means status=2 still has an active owner.
            // Do not fail that worker or leave this duplicate initialization able
            // to remove its context.
            log.warn("任务已有运行上下文，停止重复 worker: taskId={}", taskId);
            return;
        }
        // v3.21：已从排队中(7)真正转为运行中(2)，广播实时事件
        publishStatus(task, 2, null);

        Connection srcConn = null;
        Connection destConn = null;
        boolean targetOutcomeUnknown = false;
        boolean connectionsClosed = false;

        try {
            taskPhases.beginMigration(task);
            assertTaskStillRunnable(taskId, context);
            checkpointManager.assertNoUnresolvedState(taskId);
            int migrateMode = MigrationMode.requireValid(task.getMigrateMode());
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
            if (migrateMode != 1) {
                try {
                    ValidationQueryScope.sourcePredicate(task, srcDs.getDbType());
                } catch (ValidationScopeException unsupported) {
                    throw new IllegalArgumentException("源端过滤范围不受支持，已拒绝数据迁移", unsupported);
                }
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
            if (MigrationMode.migratesData(migrateMode)) {
                // 预检后主键可能已变更。覆盖建表前先验证当前源表，续传位点仍由执行器校验。
                context.setSrcDbType(srcDs.getDbType());
                context.setPrimaryKeyColumns(pkColumns);
                BatchReader.requireStableDataCursor(context, null);
            }

            // ===== 阶段 4: 构建列映射关系（源列 → 目标列 + 类型转换） =====
            // 先确定本次是否真的会生成目标结构。纯数据迁移、跳过建表或复用已存在表时，
            // 仍需生成数据转换契约，但不能执行只服务于 CREATE TABLE 的索引/自增/容量校验。
            int createTableStrategy = project.getCreateTableStrategy() != null ? project.getCreateTableStrategy() : 1;
            int conflictStrategy = project.getConflictStrategy() != null ? project.getConflictStrategy() : 1;
            boolean structureMigration = migrateMode == 1 || migrateMode == 3;
            boolean tableExists = structureMigration
                    && targetTableExists(destConn, task.getDestSchema(), task.getDestTable(), destDs.getDbType());
            boolean destructiveReplacement = usesDestructiveReplacement(
                    createTableStrategy, conflictStrategy);
            if (structureMigration && destructiveReplacement) {
                Set<String> targetRelations = targetForeignKeyInspector.findTableRelations(
                        destConn, destDs.getDbType(), task.getDestSchema(), task.getDestTable());
                if (!targetRelations.isEmpty()) {
                    throw new IllegalStateException("目标表存在入向或出向外键，覆盖建表会破坏强关联，已拒绝执行: "
                            + targetRelations);
                }
            }
            boolean validateGeneratedStructure = shouldGenerateTargetStructure(
                    migrateMode, createTableStrategy, conflictStrategy, tableExists);
            boolean includeSecondaryIndexes = shouldPlanSecondaryIndexes(
                    migrateSecondaryIndexes, indexCreateTiming);
            TargetTablePlanner.Plan targetPlan = targetTablePlanner.plan(
                    srcDs.getDbType(), destDs.getDbType(), sourceTableMeta,
                    task.getDestSchema(), task.getDestTable(), validateGeneratedStructure,
                    includeSecondaryIndexes);
            java.util.List<MigrationContext.ColumnMapping> columnMappings = targetPlan.getColumnMappings();
            TableMeta targetTableMeta = targetPlan.getTargetTable();

            // ===== 阶段 5: 结构迁移（migrateMode=1 或 3） =====
            // 建表策略 createTableStrategy: 1=自动建表(默认，已存在时按旧 conflictStrategy 处理)
            //   2=覆盖建表(无条件 DROP+CREATE) 3=跳过建表 4=仅当不存在时建表；
            // 未设置时默认 1，行为与历史版本完全一致（向后兼容）
            boolean targetStructureCreated = false;
            boolean targetDataResetByDdl = false;
            if (structureMigration) {
                taskPhases.record(taskId, context.getExecutionGeneration(), "STRUCTURE", "RUNNING", null, null);
                try {
                    assertTaskStillRunnable(taskId, context);
                    DDLGenerator ddlGenerator = ddlGeneratorFactory.getGenerator(destDs.getDbType());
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
                            if (tableExists && conflictStrategy == 1) {
                                log.info("目标表 {}.{} 已存在且冲突策略=跳过，不执行建表、注释或索引 DDL",
                                        task.getDestSchema(), task.getDestTable());
                            } else {
                                ddl = ddlGenerator.handleConflict(targetTableMeta, conflictStrategy);
                            }
                            break;
                    }
                    if (ddl != null) {
                        assertTaskStillRunnable(taskId, context);
                        log.info("执行目标 DDL (建表策略={}): {}", createTableStrategy, ddl);
                        boolean transactionalDdl = usesTransactionalDdl(destDs.getDbType(), destConn);
                        boolean ddlExecuted = executeDdlScript(
                                destConn, ddl, transactionalDdl, taskId);
                        if (!ddlExecuted) {
                            throw new IllegalStateException("目标 DDL 不包含可执行语句，拒绝将结构任务标记为完成");
                        }
                        targetStructureCreated = true;
                        targetDataResetByDdl = createTableStrategy == 2
                                || (createTableStrategy == 1 && conflictStrategy == 2);
                        if (transactionalDdl) {
                            commitTargetOrThrow(destConn, taskId, "目标结构");
                        }
                    }
                    assertTaskStillRunnable(taskId, context);
                    // 覆盖建表（DROP+CREATE）后目标表数据已清空，历史断点位点随之失效：
                    // 必须同步清除，否则执行阶段会误判"断点与目标表数据不一致"而拒绝续传。
                    // 清除后任务从头迁移，与"重建表"语义一致（正常续传场景断点仍保留）
                    if (targetDataResetByDdl) {
                        try {
                            checkpointManager.clearCheckpoint(taskId);
                        } catch (RuntimeException checkpointFailure) {
                            throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                                    "目标表已重建但断点清理失败，禁止自动重试: taskId=" + taskId,
                                    checkpointFailure);
                        }
                        log.info("目标表覆盖重建已完成，同步清除断点位点: taskId={}", taskId);
                    }
                    // v3.17 索引迁移：BEFORE_DATA 时随结构迁移创建二级索引；结构-only(migrateMode=1)
                    // 时即使配置 AFTER_DATA 也须在此创建（无数据阶段可等待）。索引为独立 DDL 单元，
                    // 与建表解耦，便于按需选择创建时机；普通索引失败告警继续，唯一索引失败阻断。
                    if (shouldCreateIndexesBeforeData(migrateSecondaryIndexes, targetStructureCreated,
                            indexCreateTiming, migrateMode)) {
                        executeIndexDdl(destConn, ddlGenerator, targetTableMeta);
                    }
                    log.info("结构迁移完成: 目标表 {}.{}", task.getDestSchema(), task.getDestTable());
                    recordCommittedPhase(taskId, context.getExecutionGeneration(), "STRUCTURE",
                            targetStructureCreated ? "SUCCEEDED" : "SKIPPED");
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException("目标表 DDL 执行失败 [" + task.getDestTable() + "]: " + e.getMessage(), e);
                }
            } else {
                taskPhases.record(taskId, context.getExecutionGeneration(), "STRUCTURE", "SKIPPED", null, null);
                taskPhases.record(taskId, context.getExecutionGeneration(), "CONSTRAINT", "SKIPPED", null, null);
            }

            // 如果仅结构迁移（mode=1），直接完成
            if (migrateMode == 1) {
                assertTaskStillRunnable(taskId, context);
                LocalDateTime completedAt = LocalDateTime.now();
                if (!completeTaskDurably(taskId, 0L, 0L, completedAt)) {
                    log.info("仅结构迁移完成前任务状态已变化，保留当前状态: taskId={}", taskId);
                    return;
                }
                task.setStatus(3);
                task.setTotalRows(0L);
                task.setMigratedRows(0L);
                task.setEndTime(completedAt);
                log.info("仅结构迁移完成: taskId={}", taskId);
                publishStatus(task, 3, null);
                return;
            }

            // ===== 阶段 6: 构建迁移上下文并执行数据迁移 =====
            MigrationContext fullContext = MigrationContext.builder()
                    .taskId(taskId)
                    .projectId(task.getProjectId())
                    .executionGeneration(context.getExecutionGeneration())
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
                    .conflictStrategy(conflictStrategy)
                    .createTableStrategy(createTableStrategy)
                    .migrateMode(migrateMode)
                    // 预统计行数透传：执行器优先复用预统计值，避免对大表重复 COUNT(*)
                    .totalRows(task.getTotalRows() != null ? task.getTotalRows() : 0L)
                    .cancelled(context.isCancelled())
                    .build();

            if (!runningContexts.replace(taskId, context, fullContext)) {
                throw new TaskStoppedException("任务运行上下文已变化，停止失去认领的 worker");
            }
            context = fullContext;
            assertTaskStillRunnable(taskId, context);
            taskPhases.record(taskId, context.getExecutionGeneration(), "DATA", "RUNNING", null, null);
            migrationExecutor.execute(context);
            // The executor may replace either JDBC connection after a transport
            // failure. All post-processing must use, and finally close, the current
            // connections rather than the stale handles opened during setup.
            srcConn = context.getSourceConnection();
            destConn = context.getTargetConnection();

            // 重读任务最新状态：执行期间被暂停/取消的任务（executor 检测到 cancelled 提前退出，
            // 数据未迁移完属预期行为），保留其状态，不得覆盖为已完成或失败
            task = taskMapper.selectById(taskId);
            if (task != null && task.getStatus() != null
                    && (task.getStatus() == 5 || task.getStatus() == 6 || task.getStatus() == 8)) {
                log.info("任务执行期间已被暂停/取消，保留当前状态不标记完成或失败: taskId={}, status={}",
                        taskId, task.getStatus());
                taskPhases.interruptOpen(taskId, context.getExecutionGeneration(), "TASK_STOPPED");
                return;
            }

            // 完整性校验：非空表的已迁移行数必须达到总行数，否则判定为数据不完整，标记失败
            long totalRowCount = context.getTotalRows();
            long migratedRowCount = context.getMigratedRows();
            if (totalRowCount > 0 && migratedRowCount < totalRowCount) {
                log.warn("迁移数据不完整: taskId={}, 已迁移{}行 / 总行数{}行，标记为失败",
                        taskId, migratedRowCount, totalRowCount);
                String failureArgs = "migratedRows=" + migratedRowCount
                        + ",totalRows=" + totalRowCount;
                throw new WorkerFailureException(
                        "迁移数据不完整：已迁移 " + migratedRowCount
                                + " 行，源表总行数 " + totalRowCount + " 行",
                        "dataIncomplete", failureArgs, migratedRowCount, totalRowCount, false);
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
                        totalRowCount = migratedRowCount;
                        context.setTotalRows(migratedRowCount);
                    } else {
                        log.warn("目标表行数与迁移行数不一致: taskId={}, 目标表{}行, 已迁移{}行, 快照{}行，标记失败",
                                taskId, destRowCount, migratedRowCount, totalRowCount);
                        String failureArgs = "targetRows=" + destRowCount
                                + ",migratedRows=" + migratedRowCount;
                        throw new WorkerFailureException(
                                "目标表行数(" + destRowCount + ")与迁移行数("
                                        + migratedRowCount + ")不一致，疑似重复写入或写入异常",
                                CheckpointManager.TARGET_ROW_MISMATCH_CODE, failureArgs,
                                migratedRowCount, totalRowCount, true);
                    }
                } catch (WorkerFailureException e) {
                    throw e;
                } catch (Exception e) {
                    throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                            "数据已提交但目标表行数核对失败，禁止自动重试: taskId=" + taskId, e);
                }
            }

            // v3.17 索引迁移：AFTER_DATA 时在数据迁移完成后创建二级索引（先导数据、后建索引，
            // 避免大表数据装载期间逐行维护索引开销，显著提升装载速度）。失败仅记 WARN，
            // 数据已迁移完成，索引缺失可由运维人工补建（不阻断完成标记）。
            if (migrateSecondaryIndexes
                    && targetStructureCreated
                    && "AFTER_DATA".equalsIgnoreCase(indexCreateTiming) && migrateMode != 1) {
                assertTaskStillRunnable(taskId, context);
                DDLGenerator idxGen = ddlGeneratorFactory.getGenerator(destDs.getDbType());
                try {
                    executeIndexDdl(destConn, idxGen, context.getTargetTableMeta());
                } catch (com.sqlmanager.engine.migration.CommitOutcomeUnknownException e) {
                    throw e;
                } catch (SQLException e) {
                    // Every data batch is already committed. A blocking AFTER_DATA
                    // index failure must not enter the ordinary retry path, because
                    // that path may clear the checkpoint and duplicate target rows.
                    throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                            "数据已提交但目标索引收尾失败，禁止自动重试: taskId=" + taskId, e);
                }
            }

            // 更新任务状态为已完成：条件更新，仅允许仍处于"运行中"的任务转为已完成，
            // 防止与并发的暂停/取消操作互相覆盖
            assertTaskStillRunnable(taskId, context);
            recordCommittedPhase(taskId, context.getExecutionGeneration(), "DATA", "SUCCEEDED");
            LocalDateTime completedAt = LocalDateTime.now();
            if (!completeTaskDurably(
                    taskId, context.getMigratedRows(), context.getTotalRows(), completedAt)) {
                log.warn("任务状态已被并发修改（非运行中），放弃标记为已完成: taskId={}", taskId);
                return;
            }
            task.setStatus(3);
            task.setEndTime(completedAt);
            task.setMigratedRows(context.getMigratedRows());
            task.setTotalRows(context.getTotalRows());
            task.setFailureCode(null);
            task.setFailureArgs(null);
            task.setLastError(null);

            log.info("迁移任务完成: taskId={}, 迁移{}行", taskId, context.getMigratedRows());
            publishStatus(task, 3, context.getMigratedRows(), context.getTotalRows(), null);

        } catch (TaskStoppedException e) {
            log.info("任务按暂停/取消状态停止: taskId={}, 原因={}", taskId, e.getMessage());
            recordStoppedPhases(taskId, context.getExecutionGeneration(), "TASK_STOPPED", false);
        } catch (Exception e) {
            log.error("迁移任务失败: taskId={}, 源表={}", taskId, tableFullName, e);
            String errorMsg = e.getMessage();
            WorkerFailureException workerFailure = e instanceof WorkerFailureException
                    ? (WorkerFailureException) e : null;
            boolean mappingFailure = findPlanningException(e) != null;
            targetOutcomeUnknown = findCommitOutcomeUnknown(e) != null;
            boolean checkpointReconciliation = findCheckpointReconciliation(e) != null;
            boolean manualReconciliation = targetOutcomeUnknown || checkpointReconciliation
                    || (workerFailure != null && workerFailure.manualReconciliation);
            String failureCode = workerFailure != null
                    ? workerFailure.failureCode
                    : (targetOutcomeUnknown
                    ? CheckpointManager.COMMIT_OUTCOME_UNKNOWN_CODE
                    : (checkpointReconciliation
                    ? CheckpointManager.CHECKPOINT_RECONCILIATION_CODE
                    : (mappingFailure ? "typeMappingFailed" : "executionFailed")));
            recordStoppedPhases(taskId, context.getExecutionGeneration(), failureCode, manualReconciliation);
            if (errorMsg != null && errorMsg.length() > 500) {
                errorMsg = errorMsg.substring(0, 500) + "...";
            }
            // Close JDBC resources before publishing FAILED. This removes the
            // restart window in which a user could see status=4 while the previous
            // worker was still rolling back or blocked in Connection.close().
            closeTaskConnections(srcConn, destConn, context, taskId, targetOutcomeUnknown);
            connectionsClosed = true;
            persistWorkerFailureWithRecovery(taskId, failureCode, errorMsg,
                    manualReconciliation, targetOutcomeUnknown,
                    workerFailure != null ? workerFailure.failureArgs : null,
                    workerFailure != null ? workerFailure.migratedRows : null,
                    workerFailure != null ? workerFailure.totalRows : null);
        } finally {
            // 已知未提交的普通失败会显式回滚；提交结果未知时不得用 rollback
            // 假设服务器未提交，只关闭连接并等待人工核对。
            if (!connectionsClosed) {
                closeTaskConnections(srcConn, destConn, context, taskId, targetOutcomeUnknown);
            }
            // Do this last: project deletion treats CANCELLING(8) as active until
            // rollback and both JDBC connections have completed their cleanup.
            try {
                finishCancellationAfterCleanup(taskId);
            } finally {
                runningContexts.remove(taskId, context);
            }
        }
    }

    /** A phase acknowledgement can fail after target DDL/data committed. Preserve the replay barrier. */
    private void recordCommittedPhase(Long taskId, Long generation, String phase, String status)
            throws com.sqlmanager.engine.migration.CommitOutcomeUnknownException {
        try {
            taskPhases.record(taskId, generation, phase, status, null, null);
        } catch (RuntimeException failure) {
            throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                    "目标阶段已完成但阶段记录无法确认，禁止自动重试: taskId=" + taskId, failure);
        }
    }

    private void recordStoppedPhases(Long taskId, Long generation, String failureCode, boolean unknown) {
        try {
            taskPhases.failRunning(taskId, generation, failureCode, unknown);
        } catch (RuntimeException failure) {
            log.error("无法持久化任务阶段停止事实: taskId={}", taskId, failure);
        }
    }

    /**
     * Persists a worker failure before its lifecycle claim is released. Both the
     * state read and the conditional update can lose their acknowledgement, so
     * every uncertain outcome is reconciled against the durable row and retried.
     */
    private void persistWorkerFailureWithRecovery(Long taskId, String failureCode,
                                                  String errorMessage,
                                                  boolean manualReconciliation,
                                                  boolean preserveFailureArgs,
                                                  String explicitFailureArgs,
                                                  Long migratedRows,
                                                  Long totalRows) {
        int failedWrites = 0;
        for (;;) {
            MigrationTask current = awaitTaskStateForWorkerClaim(taskId);
            if (current == null || current.getStatus() == null) {
                return;
            }
            int status = current.getStatus();
            if (status == 4
                    && (!manualReconciliation || failureCode.equals(current.getFailureCode()))) {
                return;
            }
            boolean stoppedByUser = status == 5 || status == 6 || status == 8;
            if (stoppedByUser && !manualReconciliation) {
                log.info("任务异常发生时已被暂停/取消，保留当前状态: taskId={}, status={}",
                        taskId, status);
                return;
            }
            if (manualReconciliation) {
                if (status != 2 && status != 4 && status != 5 && status != 6 && status != 8) {
                    log.warn("任务状态已变化，无法写入人工核对失败状态: taskId={}, status={}",
                            taskId, status);
                    return;
                }
            } else if (status != 2) {
                log.info("任务状态已变化，普通失败不再覆盖: taskId={}, status={}", taskId, status);
                return;
            }

            String failureArgs = explicitFailureArgs != null
                    ? explicitFailureArgs
                    : (preserveFailureArgs ? current.getFailureArgs() : null);
            LocalDateTime failedAt = LocalDateTime.now();
            try {
                LambdaUpdateWrapper<MigrationTask> failureUpdate =
                        new LambdaUpdateWrapper<MigrationTask>()
                                .eq(MigrationTask::getId, taskId);
                if (manualReconciliation) {
                    failureUpdate.in(MigrationTask::getStatus, 2, 4, 5, 6, 8);
                } else {
                    failureUpdate.eq(MigrationTask::getStatus, 2);
                }
                int updated = taskMapper.update(null, failureUpdate
                        .set(MigrationTask::getStatus, 4)
                        .set(MigrationTask::getEndTime, failedAt)
                        .set(MigrationTask::getFailureCode, failureCode)
                        .set(MigrationTask::getFailureArgs, failureArgs)
                        .set(migratedRows != null, MigrationTask::getMigratedRows, migratedRows)
                        .set(totalRows != null, MigrationTask::getTotalRows, totalRows)
                        .set(MigrationTask::getLastError, errorMessage));
                if (updated == 0) {
                    continue;
                }
                current.setStatus(4);
                current.setEndTime(failedAt);
                current.setFailureCode(failureCode);
                current.setFailureArgs(failureArgs);
                if (migratedRows != null) {
                    current.setMigratedRows(migratedRows);
                }
                if (totalRows != null) {
                    current.setTotalRows(totalRows);
                }
                current.setLastError(errorMessage);
                publishStatus(current, 4, errorMessage);
                return;
            } catch (RuntimeException persistenceFailure) {
                failedWrites++;
                log.warn("迁移失败状态暂时无法确认，将保持 worker 所有权并重试: "
                                + "taskId={}, attempt={}, reason={}",
                        taskId, failedWrites, safeMessage(persistenceFailure));
                if (failedWrites >= DEPENDENCY_COORDINATOR_MAX_ATTEMPTS) {
                    pauseWorkerClaimRecovery(taskId);
                }
            }
        }
    }

    void closeTaskConnections(Connection initialSource, Connection initialTarget,
                              MigrationContext context, Long taskId) {
        closeTaskConnections(initialSource, initialTarget, context, taskId, false);
    }

    private boolean completeTaskDurably(Long taskId, long migratedRows, long totalRows,
                                        LocalDateTime completedAt)
            throws com.sqlmanager.engine.migration.CommitOutcomeUnknownException {
        try {
            return checkpointManager.completeTaskAndClearCheckpoint(
                    taskId, migratedRows, totalRows, completedAt);
        } catch (com.sqlmanager.engine.migration.CommitOutcomeUnknownException e) {
            throw e;
        } catch (RuntimeException e) {
            // The transaction proxy commits after the manager method returns. A
            // commit/rollback infrastructure failure is therefore observed here,
            // after target data or DDL may already be durable.
            throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                    "无法确认任务完成状态与断点清理事务，禁止自动重试: taskId=" + taskId, e);
        }
    }

    private void closeTaskConnections(Connection initialSource, Connection initialTarget,
                                      MigrationContext context, Long taskId,
                                      boolean skipTargetRollback) {
        Connection currentSource = context != null ? context.getSourceConnection() : null;
        Connection currentTarget = context != null ? context.getTargetConnection() : null;
        if (!skipTargetRollback) {
            rollbackTargetQuietly(currentTarget, taskId);
            if (initialTarget != currentTarget) {
                rollbackTargetQuietly(initialTarget, taskId);
            }
        } else {
            log.warn("目标库事务结果未知，关闭连接但跳过 rollback，等待人工核对: taskId={}", taskId);
        }
        closeConnectionQuietly(currentSource, "源");
        if (initialSource != currentSource) {
            closeConnectionQuietly(initialSource, "源");
        }
        closeConnectionQuietly(currentTarget, "目标");
        if (initialTarget != currentTarget) {
            closeConnectionQuietly(initialTarget, "目标");
        }
    }

    private void rollbackTargetQuietly(Connection connection, Long taskId) {
        try {
            if (connection != null && !connection.isClosed()) {
                connection.rollback();
            }
        } catch (Exception ex) {
            log.warn("关闭前回滚失败: taskId={}", taskId, ex);
        }
    }

    private void closeConnectionQuietly(Connection connection, String role) {
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (Exception ex) {
            log.warn("关闭{}连接失败", role, ex);
        }
    }

    private TargetTablePlanner.PlanningException findPlanningException(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof TargetTablePlanner.PlanningException) {
                return (TargetTablePlanner.PlanningException) current;
            }
            current = current.getCause();
        }
        return null;
    }

    private com.sqlmanager.engine.migration.CommitOutcomeUnknownException findCommitOutcomeUnknown(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof com.sqlmanager.engine.migration.CommitOutcomeUnknownException) {
                return (com.sqlmanager.engine.migration.CommitOutcomeUnknownException) current;
            }
            current = current.getCause();
        }
        return null;
    }

    private CheckpointReconciliationRequiredException findCheckpointReconciliation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof CheckpointReconciliationRequiredException) {
                return (CheckpointReconciliationRequiredException) current;
            }
            current = current.getCause();
        }
        return null;
    }

    /** Pause stops source reads while an admitted target batch confirms its commit and checkpoint.
     * The worker keeps its lifecycle claim until every session has finished, preventing concurrent resume. */
    private void interruptSourceJdbcQuietly(MigrationContext ctx) {
        migrationExecutor.interruptShardSourceConnections(ctx.getTaskId());
        try {
            if (ctx.getSourceConnection() != null && !ctx.getSourceConnection().isClosed()) ctx.getSourceConnection().close();
        } catch (Exception failure) {
            log.warn("暂停时关闭源连接失败（忽略）: taskId={}, {}", ctx.getTaskId(), failure.getMessage());
        }
    }

    /** Cancel interrupts both sides. Any unconfirmed target commit remains protected for reconciliation. */
    private void interruptJdbcQuietly(MigrationContext ctx) {
        // Parallel shards own private JDBC sessions which are intentionally not
        // published on MigrationContext. Close them first so a blocked shard cannot
        // outlive the user's cancellation request.
        migrationExecutor.interruptShardConnections(ctx.getTaskId());
        try {
            if (ctx.getSourceConnection() != null && !ctx.getSourceConnection().isClosed()) {
                ctx.getSourceConnection().close();
            }
        } catch (Exception e) {
            log.warn("取消时关闭源连接失败（忽略）: taskId={}, {}", ctx.getTaskId(), e.getMessage());
        }
        try {
            if (ctx.getTargetConnection() != null && !ctx.getTargetConnection().isClosed()) {
                ctx.getTargetConnection().close();
            }
        } catch (Exception e) {
            log.warn("取消时关闭目标连接失败（忽略）: taskId={}, {}", ctx.getTaskId(), e.getMessage());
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

    static boolean shouldGenerateTargetStructure(int migrateMode, int createTableStrategy,
                                                 int conflictStrategy, boolean tableExists) {
        return com.sqlmanager.service.MigrationDestinationPlanner.shouldGenerateStructure(
                migrateMode, createTableStrategy, conflictStrategy, tableExists);
    }

    static boolean usesDestructiveReplacement(int createTableStrategy,
                                              int conflictStrategy) {
        return createTableStrategy == 2
                || (createTableStrategy == 1 && conflictStrategy == 2);
    }

    static boolean shouldCreateIndexesBeforeData(boolean enabled, boolean structureCreated,
                                                 String timing, int migrateMode) {
        return enabled && structureCreated && !"NONE".equalsIgnoreCase(timing)
                && ("BEFORE_DATA".equalsIgnoreCase(timing) || migrateMode == 1);
    }

    static boolean shouldPlanSecondaryIndexes(boolean enabled, String timing) {
        return enabled && !"NONE".equalsIgnoreCase(timing);
    }

    /**
     * 检查目标表是否已存在（用于建表策略分支判断）。JDBC 的 schema/table 参数是搜索模式，
     * 必须转义下划线和百分号，并再次精确核对 ResultSet，防止 a_b 误命中 axb。
     * 目标名称只按当前 DDL 方言和驱动声明的存储规则折叠，不再探测历史大小写变体。
     */
    boolean targetTableExists(Connection conn, String schema, String table, String dbType) throws SQLException {
        if (table == null || table.trim().isEmpty()) {
            return false;
        }
        DatabaseMetaData meta = conn.getMetaData();
        boolean mysql = "MYSQL".equalsIgnoreCase(dbType);
        String requestedContainer = trimToNull(schema);
        if (requestedContainer == null) {
            requestedContainer = trimToNull(mysql ? conn.getCatalog() : conn.getSchema());
        }
        if (requestedContainer == null) {
            throw new SQLException("无法确定目标表的默认 " + (mysql ? "catalog" : "schema"));
        }

        String storedTable = storedMetadataIdentifier(meta, table, dbType);
        String storedContainer = storedMetadataIdentifier(meta, requestedContainer, dbType);
        String escape = meta.getSearchStringEscape();
        boolean hasEscape = escape != null && !escape.isEmpty();
        String tablePattern = hasEscape ? escapeMetadataPattern(storedTable, escape) : "%";
        String schemaPattern = mysql ? null
                : hasEscape ? escapeMetadataPattern(storedContainer, escape) : "%";
        String catalog = mysql ? storedContainer : null;

        try (ResultSet rs = meta.getTables(catalog, schemaPattern, tablePattern, new String[]{"TABLE"})) {
            while (rs.next()) {
                if (!storedTable.equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                String actualContainer = rs.getString(mysql ? "TABLE_CAT" : "TABLE_SCHEM");
                if ((actualContainer == null || actualContainer.isEmpty()) && mysql) {
                    actualContainer = rs.getString("TABLE_SCHEM");
                }
                if (storedContainer.equals(actualContainer)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static String escapeMetadataPattern(String value, String escape) {
        if (value == null || escape == null || escape.isEmpty()) {
            return value;
        }
        return value.replace(escape, escape + escape)
                .replace("_", escape + "_")
                .replace("%", escape + "%");
    }

    private static String storedMetadataIdentifier(DatabaseMetaData meta, String identifier,
                                                   String dbType) throws SQLException {
        if (identifier == null || identifier.isEmpty()) {
            return identifier;
        }
        if ("POSTGRESQL".equalsIgnoreCase(dbType) || "HIGHGO".equalsIgnoreCase(dbType)) {
            return com.sqlmanager.common.util.SqlDialectUtil.foldPgCase(identifier);
        }
        if (meta.storesLowerCaseQuotedIdentifiers()) {
            return identifier.toLowerCase(Locale.ROOT);
        }
        if (meta.storesUpperCaseQuotedIdentifiers()) {
            return identifier.toUpperCase(Locale.ROOT);
        }
        if (meta.storesMixedCaseQuotedIdentifiers()) {
            return identifier;
        }
        if (meta.storesLowerCaseIdentifiers()) {
            return identifier.toLowerCase(Locale.ROOT);
        }
        if (meta.storesUpperCaseIdentifiers()) {
            return identifier.toUpperCase(Locale.ROOT);
        }
        return identifier;
    }

    /**
     * v3.17：执行目标表二级索引迁移（生成并逐条执行 CREATE INDEX）。
     * 索引迁移与建表解耦为独立 DDL：generateCreateIndexes 仅产出非主键二级索引（主键已含于
     * CREATE TABLE）。普通索引失败时回滚到该索引的保存点并继续；唯一索引失败会阻断任务，
     * 防止迁移结果丢失唯一性约束。索引阶段结束后显式提交，确保事务型 DDL 不被 finally 回滚。
     */
    void executeIndexDdl(Connection conn, DDLGenerator generator, TableMeta tableMeta) throws SQLException {
        java.util.List<String> idxSqls = generator.generateCreateIndexes(tableMeta);
        if (idxSqls == null || idxSqls.isEmpty()) {
            log.info("目标表 {} 无二级索引需迁移", tableMeta != null ? tableMeta.getTableName() : null);
            return;
        }
        String dbType = generator.getDbType();
        boolean transactionalDdl = ("POSTGRESQL".equalsIgnoreCase(dbType)
                || "HIGHGO".equalsIgnoreCase(dbType)
                || "SQLSERVER".equalsIgnoreCase(dbType)) && !conn.getAutoCommit();
        for (String sql : idxSqls) {
            Savepoint savepoint = transactionalDdl ? conn.setSavepoint() : null;
            try (java.sql.Statement st = conn.createStatement()) {
                st.execute(sql);
                log.info("创建索引成功: 表={}, SQL={}", tableMeta.getTableName(), sql);
                releaseSavepointQuietly(conn, savepoint);
            } catch (SQLException e) {
                if (savepoint != null) {
                    try {
                        conn.rollback(savepoint);
                    } catch (SQLException rollbackFailure) {
                        e.addSuppressed(rollbackFailure);
                        throw e;
                    } finally {
                        releaseSavepointQuietly(conn, savepoint);
                    }
                }
                if (!transactionalDdl && isPotentialDdlOutcomeUnknown(e)) {
                    throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                            "目标索引 DDL 执行结果未知，禁止自动重试", e);
                }
                if (isUniqueIndexDdl(sql)) {
                    throw e;
                }
                log.warn("创建索引失败（继续）: 表={}, SQL={}, 原因={}",
                        tableMeta.getTableName(), sql, e.getMessage());
            }
        }
        if (transactionalDdl) {
            commitTargetOrThrow(conn, null, "目标索引");
        }
    }

    private boolean usesTransactionalDdl(String dbType, Connection connection) throws SQLException {
        return ("POSTGRESQL".equalsIgnoreCase(dbType)
                || "HIGHGO".equalsIgnoreCase(dbType)
                || "SQLSERVER".equalsIgnoreCase(dbType))
                && !connection.getAutoCommit();
    }

    private void commitTargetOrThrow(Connection connection, Long taskId, String phase)
            throws com.sqlmanager.engine.migration.CommitOutcomeUnknownException {
        executionGate.assertOwnershipHeld();
        try {
            connection.commit();
        } catch (SQLException e) {
            throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                    phase + "提交结果未知，禁止自动重试"
                            + (taskId == null ? "" : ": taskId=" + taskId), e);
        }
    }

    static boolean isUniqueIndexDdl(String sql) {
        return sql != null && sql.trim().toUpperCase(Locale.ROOT).startsWith("CREATE UNIQUE INDEX");
    }

    private void releaseSavepointQuietly(Connection conn, Savepoint savepoint) {
        if (savepoint == null) {
            return;
        }
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLException e) {
            log.debug("释放索引 DDL 保存点失败（忽略）: {}", e.getMessage());
        }
    }

    /** 执行 DDL 脚本，仅按 SQL 上下文之外的分号分割语句。 */
    boolean executeDdlScript(Connection conn, String ddl) throws java.sql.SQLException {
        return executeDdlScript(conn, ddl, false, null);
    }

    private boolean executeDdlScript(Connection conn, String ddl,
                                     boolean transactionalDdl, Long taskId)
            throws java.sql.SQLException {
        boolean executed = false;
        try (java.sql.Statement stmt = conn.createStatement()) {
            for (String sql : SqlStatementSplitter.split(ddl)) {
                try {
                    stmt.execute(sql);
                } catch (SQLException e) {
                    if (!transactionalDdl && isPotentialDdlOutcomeUnknown(e)) {
                        throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                                "目标结构 DDL 执行结果未知，禁止自动重试"
                                        + (taskId == null ? "" : ": taskId=" + taskId), e);
                    }
                    throw e;
                }
                executed = true;
            }
        } catch (com.sqlmanager.engine.migration.CommitOutcomeUnknownException e) {
            throw e;
        } catch (SQLException e) {
            // Statement.close can itself reveal a dropped connection after one or
            // more non-transactional DDL statements already returned successfully.
            if (!transactionalDdl && executed && isPotentialDdlOutcomeUnknown(e)) {
                throw new com.sqlmanager.engine.migration.CommitOutcomeUnknownException(
                        "目标结构 DDL 连接在执行后中断，结果未知，禁止自动重试"
                                + (taskId == null ? "" : ": taskId=" + taskId), e);
            }
            throw e;
        }
        return executed;
    }

    static boolean isPotentialDdlOutcomeUnknown(SQLException error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 12; depth++) {
            if (current instanceof java.sql.SQLTimeoutException
                    || current instanceof java.sql.SQLRecoverableException
                    || current instanceof java.sql.SQLTransientConnectionException
                    || current instanceof java.sql.SQLNonTransientConnectionException) {
                return true;
            }
            if (current instanceof SQLException) {
                String sqlState = ((SQLException) current).getSQLState();
                if (sqlState != null && (sqlState.startsWith("08")
                        || "HYT00".equalsIgnoreCase(sqlState)
                        || "HYT01".equalsIgnoreCase(sqlState))) {
                    return true;
                }
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(Locale.ROOT);
                if (normalized.contains("communications link failure")
                        || normalized.contains("connection reset")
                        || normalized.contains("broken pipe")
                        || normalized.contains("socket closed")
                        || normalized.contains("connection is closed")
                        || normalized.contains("连接已关闭")
                        || normalized.contains("连接被重置")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 批量任务操作（启动/暂停/取消）
     * 仅对符合状态条件的任务生效，不符合的自动跳过
     */
    @ApiOperation("批量任务操作（启动/暂停/取消）")
    @PostMapping("/batch-action")
    public Result<?> batchAction(@RequestBody Map<String, Object> params,
                                 @RequestAttribute("userId") Long userId,
                                 @RequestAttribute("role") String globalRole) {
        executionGate.assertReady();
        @SuppressWarnings("unchecked")
        List<Number> taskIdNums = (List<Number>) params.get("taskIds");
        String action = (String) params.get("action");
        if (taskIdNums == null || taskIdNums.isEmpty()) {
            return Result.fail(400, "请选择要操作的任务");
        }
        if (action == null || action.isEmpty()) {
            return Result.fail(400, "请指定操作类型");
        }
        List<Long> requestedTaskIds = new ArrayList<>();
        for (Number taskId : taskIdNums) requestedTaskIds.add(taskId.longValue());
        boolean ownerOnly = "cancel".equals(action);
        projectAccess.requireTaskBatch(requestedTaskIds, userId, globalRole, ownerOnly);

        int successCount = 0;
        int skipCount = 0;
        int eligibleStartCount = 0;
        int queuedCount = 0;
        int dependencyRelationCount = 0;
        boolean dependencyBarrier = false;
        Set<String> externalParents = new LinkedHashSet<>();
        List<Map<String, Object>> dependencyWarnings = new ArrayList<>();
        DependencyRejectedException firstDependencyRejection = null;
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
            eligibleStartCount = startTasks.size();

            Map<Long, List<MigrationTask>> byProject = new LinkedHashMap<>();
            for (MigrationTask task : startTasks) {
                byProject.computeIfAbsent(task.getProjectId(), ignored -> new ArrayList<>()).add(task);
            }
            for (Map.Entry<Long, List<MigrationTask>> entry : byProject.entrySet()) {
                try {
                    DependencySubmission submission = submitDependencyAware(entry.getValue());
                    successCount += submission.submitted;
                    skipCount += entry.getValue().size() - submission.submitted;
                    dependencyRelationCount += submission.relationCount;
                    dependencyBarrier |= submission.dependencyBarrier;
                    externalParents.addAll(submission.externalParents);
                } catch (DependencyRejectedException e) {
                    skipCount += entry.getValue().size();
                    if (firstDependencyRejection == null) {
                        firstDependencyRejection = e;
                    }
                    dependencyWarnings.add(dependencyWarning(entry.getKey(), e));
                }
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

        if (successCount == 0 && firstDependencyRejection != null) {
            return dependencyFailure(firstDependencyRejection);
        }
        if ("start".equals(action) && eligibleStartCount > 0 && successCount == 0) {
            return queueUnavailable();
        }

        Map<String, Object> data = new HashMap<>();
        data.put("successCount", successCount);
        data.put("skipCount", skipCount);
        data.put("queuedCount", queuedCount);
        data.put("dependencyRelationCount", dependencyRelationCount);
        data.put("dependencyBarrier", dependencyBarrier);
        data.put("externalParentTables", externalParents);
        if (!dependencyWarnings.isEmpty()) {
            data.put("dependencyWarnings", dependencyWarnings);
        }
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
    public Result<?> executeAll(@PathVariable Long projectId,
                                @RequestAttribute("userId") Long userId,
                                @RequestAttribute("role") String globalRole) {
        executionGate.assertReady();
        projectAccess.requireWrite(projectId, userId, globalRole);
        List<MigrationTask> pendingTasks = taskMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MigrationTask>()
                        .eq(MigrationTask::getProjectId, projectId)
                        .eq(MigrationTask::getStatus, 1));

        if (pendingTasks.isEmpty()) {
            return Result.fail(400, "没有待执行的任务");
        }

        DependencySubmission submission;
        try {
            submission = submitDependencyAware(pendingTasks);
        } catch (DependencyRejectedException e) {
            return dependencyFailure(e);
        }
        int started = submission.submitted;
        int rejected = pendingTasks.size() - started;
        if (started == 0) {
            return queueUnavailable();
        }

        Map<String, Object> data = new HashMap<>();
        data.put("startedCount", started);
        data.put("rejectedCount", rejected);
        data.put("dependencyRelationCount", submission.relationCount);
        data.put("dependencyBarrier", submission.dependencyBarrier);
        data.put("externalParentTables", submission.externalParents);
        if (rejected > 0) {
            data.put("message", "迁移执行队列已满，未提交的任务保持待执行状态，请稍后重试");
        }
        return Result.success(data);
    }

    @ApiOperation("发起数据校验")
    @PostMapping("/{taskId}/validate")
    public Result<?> validate(@PathVariable Long taskId, @RequestBody(required = false) Map<String, Object> params) {
        return validationJobService.submit(taskId, params);
    }
}
