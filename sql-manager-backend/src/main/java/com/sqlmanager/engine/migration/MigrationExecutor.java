package com.sqlmanager.engine.migration;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 核心迁移执行器
 *
 * 编排整个单表迁移流程，协调 BatchReader → DataConverter → BatchWriter → CheckpointManager。
 *
 * 执行流程（参考 SeaTunnel Source → Transform → Sink 管道模型）：
 *
 * 1. [结构迁移阶段] (migrateMode=1 或 3)
 *    - MetadataExtractor 采集源表结构
 *    - TypeMappingEngine 转换列类型
 *    - DDLGenerator 生成目标 DDL
 *    - 执行 DDL（根据冲突策略处理）
 *
 * 2. [数据迁移阶段] (migrateMode=2 或 3)
 *    a. 查询源表总行数 → 更新 totalRows
 *    b. 检查断点位点 → 如有则从 lastPk 恢复（支持服务重启后自动续传）
 *    c. 循环执行：
 *       i.   BatchReader.readBatch()     → 读取一批数据
 *       ii.  DataConverter.convertRow()  → 逐行类型转换
 *       iii. BatchWriter.writeBatch()    → 批量写入目标端
 *       iv.  CheckpointManager.save()    → 保存位点（内存 + DB 双写）
 *       v.   awaitNextBatch → 按任务下限和自适应间隔中的较大值等待，支持中途取消
 *       vi.  更新 migratedRows → 前端可实时查询进度
 *    d. 循环终止条件：本批行数 < batchSize 或 cancelled=true
 *
 * 3. [收尾阶段]
 *    - 清除断点位点
 *    - 更新任务状态为"已完成"
 *
 * 异常处理策略：
 * - 每批数据独立事务，一批失败不影响已成功的批次
 * - 失败时记录 last_error 和当前位点，支持断点续传
 * - error_tolerance=0 时（零容忍），任何错误都中止任务
 */
@Slf4j
@Component
public class MigrationExecutor {

    @Resource
    private com.sqlmanager.config.RuntimeExecutionGate executionGate;

    @Resource
    private CheckpointManager checkpointManager;

    /** v3.13：执行开始回写 total_rows 用（进度分母修复，详见 execute Step 1 处注释） */
    @Resource
    private MigrationTaskMapper taskMapper;

    /** v3.19：分片并行读时逐分片刷新断点用 */
    @Resource
    private com.sqlmanager.mapper.MigrationShardCkptMapper shardCkptMapper;

    /** Private shard connections are not stored on MigrationContext and must be
     * tracked separately so pause/cancel can interrupt blocked JDBC calls. */
    private final java.util.concurrent.ConcurrentMap<Long, ShardConnectionRegistry>
            activeShardConnections = new java.util.concurrent.ConcurrentHashMap<>();

    private final BatchReader batchReader = new BatchReader();
    private final BatchWriter batchWriter = new BatchWriter();
    private final DataConverter dataConverter = new DataConverter();

    /**
     * 游标分批读取语句超时（秒），可通过 application.yml 的 migration.read-query-timeout-seconds 覆盖。
     * v3.14 根因修复：默认 600→3600。ORA-01013（用户请求取消当前操作）正由该值过小触发——
     * 无索引主键或 Oracle/达梦 ROWID 游标的超大表单批查询可达数十分钟，600s 会被 Oracle JDBC 驱动
     * 主动 cancel 报错并判任务失败（日志异常栈顶：OraclePreparedStatement.executeQuery ->
     * BatchReader.readBatch）。调大至 3600s 作为防挂死兜底，覆盖单批最坏耗时，根治误 cancel。
     */
    @Value("${migration.read-query-timeout-seconds:7200}")
    private int readQueryTimeoutSeconds;

    /** v3.25：单批读超时(ORA-01013)的最大重试次数（默认 2）。瞬时源库高负载导致单批 SELECT 超时取消时，
     *  重试同一位点安全（超时批次未读取任何行、无数据写入副作用）；超过次数据仍失败则按原逻辑判任务失败 */
    @Value("${migration.read-timeout-retry-max:2}")
    private int readTimeoutRetryMax;

    /** v3.25：读批超时重试前的等待毫秒（默认 5000），给源库让出高负载窗口 */
    @Value("${migration.read-timeout-retry-delay-ms:5000}")
    private long readTimeoutRetryDelayMs;

    /** v3.29：源库连接中断(关闭的连接/ORA-03113/ORA-03114/Connection reset)最大重试次数（默认 2）。
     *  源库连接被回收/网络中断时（InsensitiveScrollableResultSet.next 抛“关闭的连接: next”），
     *  该批未读取任何行，用 srcConnSupplier 重开新连接后同一位点重试，安全无副作用 */
    @Value("${migration.read-conn-retry-max:2}")
    private int readConnRetryMax;

    /** v3.29：源库连接中断重试前等待毫秒（默认 5000），给源库侧让出重连窗口 */
    @Value("${migration.read-conn-retry-delay-ms:5000}")
    private long readConnRetryDelayMs;

    /** v3.30：ORA-01555 快照过旧最大重试次数（默认 2）。源表被高频 DML 导致一致性读 undo 不足时，
     *  该批未读取任何行，降低读批大小并重开新连接（新 SCN）同一位点重试，提高成功率 */
    @Value("${migration.read-snapshot-retry-max:2}")
    private int readSnapshotRetryMax;

    /** v3.30：ORA-01555 快照过旧重试前等待毫秒（默认 5000），给源库 undo 释放窗口 */
    @Value("${migration.read-snapshot-retry-delay-ms:5000}")
    private long readSnapshotRetryDelayMs;

    /** 批量写入语句超时（秒），可通过 application.yml 的 migration.write-query-timeout-seconds 覆盖 */
    @Value("${migration.write-query-timeout-seconds:600}")
    private int writeQueryTimeoutSeconds;

    /** v3.25：写批连接重置(I/O/SSL reset)最大重试次数（默认 2）。目标库高负载并发写批时连接可能被
     *  SSL/网络层重置（Connection reset），重试时重开目标连接重写同批（该批写失败未提交，无残留副作用） */
    @Value("${migration.write-io-retry-max:2}")
    private int writeIoRetryMax;

    /** v3.25：写批连接重置重试前等待毫秒（默认 3000） */
    @Value("${migration.write-io-retry-delay-ms:3000}")
    private long writeIoRetryDelayMs;

    /** v3.19 目标库 COPY 协议批量装载开关（默认 false）：仅 PG/HIGHGO 且非 LOB 表且开启时用 COPY 替代 addBatch，提升写入吞吐 */
    @Value("${migration.use-copy-load:false}")
    private boolean useCopyLoad;

    /** v3.19 单大表表内分片并行读分片数（0/1=关，默认 0）——仅数字单列主键且行数达阈值时生效 */
    @Value("${migration.table-shard-parallel:0}")
    private int tableShardParallel;

    /** v3.19 大表阈值（行，默认 5000000）：达到该行数才允许触发分片并行读 */
    @Value("${migration.large-table-threshold:5000000}")
    private long largeTableThreshold;

    /** 行数统计语句超时（秒），可通过 application.yml 的 migration.count-query-timeout-seconds 覆盖 */
    @Value("${migration.count-query-timeout-seconds:300}")
    private int countQueryTimeoutSeconds;

    /** v3.18：LOB 大字段表专用在途源读批并发上限（0=不限，默认 4）——独立信号量，不挤占普通表源库带宽 */
    @Value("${migration.source-max-concurrent-lob-readers:4}")
    private int sourceMaxConcurrentLobReaders;

    /** v3.18：普通表专用在途源读批并发上限（0=不限，默认 8）——独立信号量，调 LOB 参数不影响普通表 */
    @Value("${migration.source-max-concurrent-normal-readers:8}")
    private int sourceMaxConcurrentNormalReaders;

    /** v3.18：LOB 表专用源读速率（行/秒，0=不限速） */
    @Value("${migration.source-rows-per-second-lob:0}")
    private int sourceRowsPerSecondLob;

    /** v3.18：普通表专用源读速率（行/秒，0=不限速） */
    @Value("${migration.source-rows-per-second-normal:0}")
    private int sourceRowsPerSecondNormal;

    /** LOB 表并发信号量（sourceMaxConcurrentLobReaders>0 时初始化，v3.27 可动态调整） */
    private AdjustableSemaphore sourceReadSemaphoreLob;
    /** 普通表并发信号量（sourceMaxConcurrentNormalReaders>0 时初始化，v3.27 可动态调整） */
    private AdjustableSemaphore sourceReadSemaphoreNormal;

    /** LOB 表速率节流锁与下一次允许发起源读批的时间戳（纳秒） */
    private final Object sourceRateLockLob = new Object();
    private long sourceNextAllowedNanosLob = 0L;
    /** 普通表速率节流锁与下一次允许发起源读批的时间戳（纳秒） */
    private final Object sourceRateLockNormal = new Object();
    private long sourceNextAllowedNanosNormal = 0L;

    /** 速率节流等待期间轮询取消/暂停的间隔（纳秒，200ms） */
    private static final long SOURCE_RATE_POLL_NANOS = 200_000_000L;

    /** 周期性 INFO 进度日志的批次间隔（每 N 批输出一次摘要，避免逐批刷屏） */
    private static final int PROGRESS_LOG_BATCH_INTERVAL = 50;

    // ===== v3.27：自适应源库读并发（动态调整信号量许可数，避免 Oracle 被压垮）=====
    @Value("${migration.adaptive-concurrency-enabled:true}")
    private boolean adaptiveConcurrencyEnabled;
    @Value("${migration.adaptive-concurrency-min:1}")
    private int adaptiveConcurrencyMin;
    @Value("${migration.adaptive-concurrency-max:0}")
    private int adaptiveConcurrencyMax;
    @Value("${migration.adaptive-concurrency-slow-threshold-ms:5000}")
    private long adaptiveConcurrencySlowThresholdMs;
    @Value("${migration.adaptive-concurrency-adjust-interval-ms:30000}")
    private long adaptiveConcurrencyAdjustIntervalMs;
    @Value("${migration.adaptive-concurrency-slow-ratio:0.5}")
    private double adaptiveConcurrencySlowRatio;
    // v3.29：底部恢复保护——并发已降到最低仍持续满慢读时，强制恢复并发避免普通表任务永久饿死
    // （满慢读 + 已到最低 = 降并发无疗效，此时恢复让所有任务都能推进）
    // v3.29.1：调短触发时间（60s）并一次恢复到初始并发，避免 1↔3 反复震荡
    @Value("${migration.adaptive-concurrency-bottom-recover-min-ms:60000}")
    private long adaptiveConcurrencyBottomRecoverMinMs;
    // v3.31：时间列游标（大表提速）——true 且源表时间列有索引时，读批改用 (时间列,ROWID) 游标走索引范围扫描
    @Value("${migration.time-cursor-enabled:true}")
    private boolean timeCursorEnabled;
    // v3.31：源库读批并行提示（0=关；>0 时读批 SQL 加 /*+ PARALLEL(N) */，对全表扫描大表提速，需源库资源允许）
    @Value("${migration.parallel-hint:0}")
    private int parallelHint;

    // ===== v3.28：自适应写批大小（动态升降档，写批快的表自动加大，慢/超时自动降级）=====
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

    // ===== v3.28：自适应批次间隔（动态调整，读/写慢时加大间隔让库喘息，快时减少间隔提速）=====
    @Value("${migration.adaptive-interval-enabled:true}")
    private boolean adaptiveIntervalEnabled;
    @Value("${migration.adaptive-interval-min:0}")
    private long adaptiveIntervalMinMs;
    @Value("${migration.adaptive-interval-max:5000}")
    private long adaptiveIntervalMaxMs;
    @Value("${migration.adaptive-interval-increment:200}")
    private long adaptiveIntervalIncrementMs;
    @Value("${migration.adaptive-interval-slow-threshold-ms:3000}")
    private long adaptiveIntervalSlowThresholdMs;

    /** 普通表读并发自适应控制器（v3.27） */
    private AdaptiveConcurrencyTracker normalConcurrencyTracker;
    /** LOB 表读并发自适应控制器（v3.27） */
    private AdaptiveConcurrencyTracker lobConcurrencyTracker;

    /**
     * 初始化：将外部化超时配置注入到非 Spring 管理的 BatchReader/BatchWriter 实例。
     * 这些类保持无框架依赖以便单元测试，配置通过 setter 由容器装配。
     */
    @PostConstruct
    public void init() {
        batchReader.setQueryTimeoutSeconds(readQueryTimeoutSeconds);
        batchReader.setCountTimeoutSeconds(countQueryTimeoutSeconds);
        // v3.31：读批并行提示（全表扫描大表提速）
        batchReader.setParallelHint(parallelHint);
        batchWriter.setQueryTimeoutSeconds(writeQueryTimeoutSeconds);
        batchWriter.setCopyLoadEnabled(useCopyLoad);
        // v3.18 源库读限流分类型：LOB 表与普通表各用独立信号量（互不影响），0=不限则创建
        // v3.27：改用 AdjustableSemaphore 以支持自适应并发调整
        if (sourceMaxConcurrentLobReaders > 0) {
            sourceReadSemaphoreLob = new AdjustableSemaphore(sourceMaxConcurrentLobReaders);
        }
        if (sourceMaxConcurrentNormalReaders > 0) {
            sourceReadSemaphoreNormal = new AdjustableSemaphore(sourceMaxConcurrentNormalReaders);
        }
        // v3.28：adaptive-concurrency-max=0 时自动检测系统最大并发
        if (adaptiveConcurrencyMax <= 0) {
            int sysCores = Runtime.getRuntime().availableProcessors();
            int semMax = Math.max(
                    sourceMaxConcurrentNormalReaders > 0 ? sourceMaxConcurrentNormalReaders * 2 : 0,
                    sourceMaxConcurrentLobReaders > 0 ? sourceMaxConcurrentLobReaders * 2 : 0);
            adaptiveConcurrencyMax = Math.max(sysCores * 2, semMax);
            log.info("自适应并发自动检测: availableProcessors={}, max={}", sysCores, adaptiveConcurrencyMax);
        }
        // v3.27：初始化自适应并发跟踪器；v3.29：新增底部恢复保护（满慢读降到底后定时恢复并发避免任务饿死）
        if (adaptiveConcurrencyEnabled) {
            normalConcurrencyTracker = new AdaptiveConcurrencyTracker(
                    sourceReadSemaphoreNormal, sourceMaxConcurrentNormalReaders,
                    adaptiveConcurrencyMin, adaptiveConcurrencyMax,
                    adaptiveConcurrencySlowThresholdMs, adaptiveConcurrencyAdjustIntervalMs, adaptiveConcurrencySlowRatio, false,
                    adaptiveConcurrencyBottomRecoverMinMs);
            lobConcurrencyTracker = new AdaptiveConcurrencyTracker(
                    sourceReadSemaphoreLob, sourceMaxConcurrentLobReaders,
                    adaptiveConcurrencyMin, adaptiveConcurrencyMax,
                    adaptiveConcurrencySlowThresholdMs, adaptiveConcurrencyAdjustIntervalMs, adaptiveConcurrencySlowRatio, true,
                    adaptiveConcurrencyBottomRecoverMinMs);
        }
        log.info("迁移引擎超时配置: 读={}s, 写={}s, 统计={}s",
                readQueryTimeoutSeconds, writeQueryTimeoutSeconds, countQueryTimeoutSeconds);
        log.info("迁移引擎源库读限流(分类型): LOB表并发={}, 普通表并发={}, LOB速率={}行/s, 普通速率={}行/s",
                sourceMaxConcurrentLobReaders > 0 ? sourceMaxConcurrentLobReaders : "不限",
                sourceMaxConcurrentNormalReaders > 0 ? sourceMaxConcurrentNormalReaders : "不限",
                sourceRowsPerSecondLob > 0 ? sourceRowsPerSecondLob : "不限",
                sourceRowsPerSecondNormal > 0 ? sourceRowsPerSecondNormal : "不限");
        if (adaptiveConcurrencyEnabled) {
            log.info("迁移引擎自适应并发: 已启用, 范围[{},{}], 慢读阈值={}ms, 调整间隔={}ms, 慢读率阈值={}",
                    adaptiveConcurrencyMin, adaptiveConcurrencyMax,
                    adaptiveConcurrencySlowThresholdMs, adaptiveConcurrencyAdjustIntervalMs, adaptiveConcurrencySlowRatio);
        }
        // v3.28：自适应写批大小
        log.info("迁移引擎自适应写批大小: {}启用, 范围[{},{}], 快阈值={}ms, 慢阈值={}ms, 快连续={}, 慢连续={}",
                adaptiveWriteBatchEnabled ? "已" : "未",
                adaptiveWriteBatchMin, adaptiveWriteBatchMax,
                adaptiveWriteFastThresholdMs, adaptiveWriteSlowThresholdMs,
                adaptiveWriteFastThresholdCount, adaptiveWriteSlowThresholdCount);
        // v3.28：自适应批次间隔
        if (adaptiveIntervalEnabled) {
            adaptiveIntervalTracker = new AdaptiveBatchIntervalTracker(
                    adaptiveIntervalMinMs, adaptiveIntervalMaxMs,
                    adaptiveIntervalIncrementMs, adaptiveIntervalSlowThresholdMs);
        }
        log.info("迁移引擎自适应批次间隔: {}启用, 范围[{},{}], 增量={}ms, 慢阈值={}ms",
                adaptiveIntervalEnabled ? "已" : "未",
                adaptiveIntervalMinMs, adaptiveIntervalMaxMs,
                adaptiveIntervalIncrementMs, adaptiveIntervalSlowThresholdMs);
    }

    /**
     * v3.19 单大表表内分片并行读：对满足条件的数字单列主键大表，把主键区间均分成 N 段，
     * 每分片用独立连接/游标/断点并行抽取（源读瓶颈场景显著提速）。返回 true 表示已走分片路径完成（executor 不再走单线程循环）。
     * <p>触发条件：tableShardParallel>=2 且非 LOB 表 且 totalRows>=largeTableThreshold 且主键为数字单列（可安全均分）。
     */
    private boolean tryShardParallel(MigrationContext context, long totalRows,
                                     IdentityColumnSupport.Session identitySession) throws Exception {
        long taskId = context.getTaskId();
        java.util.List<com.sqlmanager.entity.MigrationShardCkpt> persisted =
                loadShardCheckpoints(taskId);
        int configuredShards = context.getTableShardParallel();
        String pkCol = findNumericPkColumn(context);
        if (pkCol == null) {
            if (!persisted.isEmpty()) {
                throw new IllegalStateException("任务 " + taskId
                        + " 已存在持久分片，但当前主键类型不能安全映射为 64 位整数；"
                        + "为避免按旧区间跳读或重复，拒绝降级为单线程恢复");
            }
            return false;
        }
        if (!persisted.isEmpty()) {
            if (context.isLobTable()) {
                throw new IllegalStateException("任务 " + taskId
                        + " 已存在持久分片，但当前表已被识别为 LOB 表；"
                        + "拒绝降级为单线程恢复");
            }
            if (identitySession.requiresSingleTargetConnection()) {
                throw new IllegalStateException("任务 " + taskId
                        + " 已存在持久分片，但当前目标表要求在单一连接内保持 IDENTITY_INSERT；"
                        + "拒绝降级为单线程恢复");
            }
            if (context.getSrcConnSupplier() == null || context.getDestConnSupplier() == null) {
                throw new IllegalStateException("任务 " + taskId
                        + " 已存在持久分片，但当前无法创建独立源/目标连接；"
                        + "拒绝降级为单线程恢复");
            }
        }
        if (context.isLobTable()) return false;
        // SQL Server IDENTITY_INSERT is scoped to one connection. Keep identity
        // tables on the primary target connection so every explicit value is
        // written under the same, auditable session state.
        if (identitySession.requiresSingleTargetConnection()) return false;
        if (context.getSrcConnSupplier() == null || context.getDestConnSupplier() == null) return false;
        long[][] bounds;
        int shards;
        if (persisted.isEmpty()) {
            if (context.getMigratedRows() > 0L) {
                log.info("任务已有单线程主断点，保持单线程游标续传，不切换为全范围分片: taskId={}, migratedRows={}",
                        taskId, context.getMigratedRows());
                return false;
            }
            if (configuredShards < 2 || totalRows < largeTableThreshold) return false;
            long[] range = batchReader.readPkMinMax(context.getSourceConnection(), context, pkCol);
            if (range == null) return false;
            bounds = calculateShardBounds(range[0], range[1], configuredShards);
            if (bounds == null) return false;
            initializeShardCheckpoints(taskId, bounds);
            shards = configuredShards;
            log.info("启用新的分片并行读: taskId={}, 源表={}, 分片数={}, 固定主键区间[{},{}]",
                    taskId, context.getSrcTable(), shards, bounds[0][0], bounds[shards - 1][1]);
        } else {
            if (configuredShards < 2 || persisted.size() != configuredShards) {
                throw new IllegalStateException("已存在 " + persisted.size()
                        + " 个持久分片，但当前配置为 " + configuredShards
                        + "；为避免区间重叠或缺口，恢复期间禁止修改分片数");
            }
            bounds = validatePersistedShardBounds(taskId, persisted);
            verifyPersistedShardDestinationState(context, persisted);
            shards = persisted.size();
            log.info("恢复固定分片边界: taskId={}, 源表={}, 分片数={}, 主键区间[{},{}]",
                    taskId, context.getSrcTable(), shards, bounds[0][0], bounds[shards - 1][1]);
        }

        ShardConnectionRegistry registry = new ShardConnectionRegistry();
        if (activeShardConnections.putIfAbsent(taskId, registry) != null) {
            throw new IllegalStateException("同一任务已有分片连接注册表，拒绝重复并行执行: taskId=" + taskId);
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(shards);
        java.util.concurrent.CompletionService<Long> completion =
                new java.util.concurrent.ExecutorCompletionService<>(pool);
        for (int i = 0; i < shards; i++) {
            final int shardNo = i;
            final int idx = i;
            completion.submit(() -> runShard(
                    context, pkCol, bounds[idx][0], bounds[idx][1], shardNo, taskId));
        }
        long totalMigrated = 0;
        Throwable firstErr = null;
        CommitOutcomeUnknownException commitUnknown = null;
        boolean interrupted = false;
        try {
            int completed = 0;
            while (completed < shards) {
                java.util.concurrent.Future<Long> future;
                try {
                    future = completion.take();
                } catch (InterruptedException e) {
                    interrupted = true;
                    context.setCancelled(true);
                    continue;
                }
                completed++;
                try {
                    boolean valueRead = false;
                    while (!valueRead) {
                        try {
                            totalMigrated += future.get();
                            valueRead = true;
                        } catch (InterruptedException e) {
                            interrupted = true;
                            context.setCancelled(true);
                        }
                    }
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (firstErr == null) {
                        firstErr = cause;
                    }
                    CommitOutcomeUnknownException candidate = findCommitOutcomeUnknown(cause);
                    if (candidate != null && commitUnknown == null) {
                        commitUnknown = candidate;
                    }
                    // Stop sibling shards from fetching another batch. We still wait
                    // for every callable below so no target write can outlive the task.
                    context.setCancelled(true);
                }
            }
        } finally {
            pool.shutdownNow();
            registry.interruptAndClose();
            activeShardConnections.remove(taskId, registry);
        }
        if (commitUnknown != null) {
            if (firstErr != null && firstErr != commitUnknown) {
                commitUnknown.addSuppressed(firstErr);
            }
            throw commitUnknown;
        }
        if (firstErr != null) {
            throw new RuntimeException("分片并行迁移失败: " + firstErr.getMessage(), firstErr);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedException("等待分片完成时线程被中断；所有分片均已停止");
        }
        // 汇总回写：所有分片完成
        context.setMigratedRows(totalMigrated);
        log.info("分片并行迁移完成: taskId={}, 共迁移{}行", taskId, totalMigrated);
        return true;
    }

    private java.util.List<com.sqlmanager.entity.MigrationShardCkpt> loadShardCheckpoints(long taskId) {
        java.util.List<com.sqlmanager.entity.MigrationShardCkpt> checkpoints = shardCkptMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                        .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId));
        if (checkpoints == null || checkpoints.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        checkpoints.sort(java.util.Comparator.comparing(
                com.sqlmanager.entity.MigrationShardCkpt::getShardNo,
                java.util.Comparator.nullsLast(Integer::compareTo)));
        boolean allUnstarted = true;
        for (com.sqlmanager.entity.MigrationShardCkpt checkpoint : checkpoints) {
            allUnstarted &= checkpoint.getStatus() != null && checkpoint.getStatus() == 0
                    && checkpoint.getLastPkValue() == null
                    && (checkpoint.getMigratedRows() == null || checkpoint.getMigratedRows() == 0L);
        }
        if (allUnstarted) {
            // A process may stop while the status=0 initialization marker set is
            // only partially inserted. No target write can start before activation,
            // so these exact task rows are safe to rebuild.
            shardCkptMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 0));
            return java.util.Collections.emptyList();
        }
        return checkpoints;
    }

    static long[][] calculateShardBounds(long min, long max, int shards) {
        if (shards < 2 || min > max) return null;
        java.math.BigInteger span = java.math.BigInteger.valueOf(max)
                .subtract(java.math.BigInteger.valueOf(min))
                .add(java.math.BigInteger.ONE);
        java.math.BigInteger shardCount = java.math.BigInteger.valueOf(shards);
        if (span.compareTo(shardCount) < 0) return null;
        java.math.BigInteger[] division = span.divideAndRemainder(shardCount);
        int remainder = division[1].intValueExact();
        java.math.BigInteger cursor = java.math.BigInteger.valueOf(min);
        long[][] bounds = new long[shards][2];
        for (int i = 0; i < shards; i++) {
            java.math.BigInteger size = division[0]
                    .add(i < remainder ? java.math.BigInteger.ONE : java.math.BigInteger.ZERO);
            java.math.BigInteger hi = cursor.add(size).subtract(java.math.BigInteger.ONE);
            bounds[i][0] = cursor.longValueExact();
            bounds[i][1] = hi.longValueExact();
            cursor = hi.add(java.math.BigInteger.ONE);
        }
        return bounds;
    }

    private void initializeShardCheckpoints(long taskId, long[][] bounds) {
        for (int shardNo = 0; shardNo < bounds.length; shardNo++) {
            com.sqlmanager.entity.MigrationShardCkpt checkpoint = new com.sqlmanager.entity.MigrationShardCkpt();
            checkpoint.setTaskId(taskId);
            checkpoint.setShardNo(shardNo);
            checkpoint.setLoKey(String.valueOf(bounds[shardNo][0]));
            checkpoint.setHiKey(String.valueOf(bounds[shardNo][1]));
            checkpoint.setMigratedRows(0L);
            checkpoint.setStatus(0);
            checkpoint.setUpdateTime(java.time.LocalDateTime.now());
            if (shardCkptMapper.insert(checkpoint) != 1) {
                throw new IllegalStateException("无法初始化分片断点: taskId=" + taskId + ", shard=" + shardNo);
            }
        }
        int activated = shardCkptMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                        .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                        .eq(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 0)
                        .set(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 1)
                        .set(com.sqlmanager.entity.MigrationShardCkpt::getUpdateTime,
                                java.time.LocalDateTime.now()));
        if (activated != bounds.length) {
            shardCkptMapper.delete(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId));
            throw new IllegalStateException("分片断点未能整组激活: taskId=" + taskId
                    + ", expected=" + bounds.length + ", actual=" + activated);
        }
    }

    private long[][] validatePersistedShardBounds(
            long taskId, java.util.List<com.sqlmanager.entity.MigrationShardCkpt> checkpoints)
            throws CommitOutcomeUnknownException {
        long[][] bounds = new long[checkpoints.size()][2];
        long previousHi = 0L;
        for (int i = 0; i < checkpoints.size(); i++) {
            com.sqlmanager.entity.MigrationShardCkpt checkpoint = checkpoints.get(i);
            if (checkpoint.getShardNo() == null || checkpoint.getShardNo() != i) {
                throw new IllegalStateException("持久分片编号不连续: taskId=" + taskId);
            }
            if (checkpoint.getStatus() != null && checkpoint.getStatus() == 3) {
                throw new CommitOutcomeUnknownException(
                        "检测到未核对的分片提交意图，禁止恢复: taskId=" + taskId + ", shard=" + i,
                        new IllegalStateException("分片状态为目标提交中"));
            }
            if (checkpoint.getStatus() == null
                    || (checkpoint.getStatus() != 1 && checkpoint.getStatus() != 2)) {
                throw new IllegalStateException("持久分片状态无效: taskId=" + taskId + ", shard=" + i);
            }
            try {
                bounds[i][0] = Long.parseLong(checkpoint.getLoKey());
                bounds[i][1] = Long.parseLong(checkpoint.getHiKey());
            } catch (RuntimeException e) {
                throw new IllegalStateException("持久分片边界无效: taskId=" + taskId + ", shard=" + i, e);
            }
            if (bounds[i][0] > bounds[i][1]
                    || (i > 0 && (previousHi == Long.MAX_VALUE || bounds[i][0] != previousHi + 1))) {
                throw new IllegalStateException("持久分片边界存在重叠或缺口: taskId=" + taskId + ", shard=" + i);
            }
            previousHi = bounds[i][1];
        }
        return bounds;
    }

    private void verifyPersistedShardDestinationState(
            MigrationContext context,
            java.util.List<com.sqlmanager.entity.MigrationShardCkpt> checkpoints) {
        long persistedMigrated = 0L;
        for (com.sqlmanager.entity.MigrationShardCkpt checkpoint : checkpoints) {
            long shardMigrated = checkpoint.getMigratedRows() == null
                    ? 0L : checkpoint.getMigratedRows();
            if (shardMigrated < 0L) {
                throw new IllegalStateException("持久分片累计行数无效: taskId="
                        + context.getTaskId() + ", shard=" + checkpoint.getShardNo());
            }
            if (shardMigrated > 0L
                    && (checkpoint.getLastPkValue() == null
                    || checkpoint.getLastPkValue().trim().isEmpty())) {
                throw new IllegalStateException("持久分片已有迁移行数但缺少游标: taskId="
                        + context.getTaskId() + ", shard=" + checkpoint.getShardNo());
            }
            try {
                persistedMigrated = Math.addExact(persistedMigrated, shardMigrated);
            } catch (ArithmeticException e) {
                throw new IllegalStateException("持久分片累计行数溢出: taskId="
                        + context.getTaskId(), e);
            }
        }
        if (persistedMigrated == 0L) {
            return;
        }
        long destRows = countDestRows(context);
        if (destRows < persistedMigrated) {
            throw new IllegalStateException("分片断点与目标表行数不一致（分片累计="
                    + persistedMigrated + "，目标=" + destRows + "），已保留全部分片游标并拒绝续传: taskId="
                    + context.getTaskId() + "；即使 ignore_dup=true 也必须先人工核对目标表和已提交区间");
        }
    }

    /**
     * v3.19 单分片迁移循环：独立连接 + 独立 BatchReader/BatchWriter/DataConverter + 分片级断点。
     * 复用主键游标区间读（readBatchShard），逐写批 flush + commit，并刷新 t_migration_shard_ckpt。
     * 返回该分片累计迁移行数。
     */
    private long runShard(MigrationContext template, String pkCol, long lo, long hi, int shardNo, long taskId) throws Exception {
        executionGate.assertOwnershipHeld();
        SourceConnectionHandle source = new SourceConnectionHandle(null, false);
        java.sql.Connection dest = null;
        try {
            source.connection = template.getSrcConnSupplier().get();
            if (source.connection == null) {
                throw new IllegalStateException("分片源连接工厂返回 null");
            }
            registerShardSourceConnection(taskId, source.connection);
            dest = template.getDestConnSupplier().get();
            if (dest == null) {
                throw new IllegalStateException("分片目标连接工厂返回 null");
            }
            registerShardConnection(taskId, dest);
            dest.setAutoCommit(false);
            BatchReader br = new BatchReader();
            BatchWriter bw = new BatchWriter();
            DataConverter dc = new DataConverter();
            br.setQueryTimeoutSeconds(readQueryTimeoutSeconds);
            br.setCountTimeoutSeconds(countQueryTimeoutSeconds);
            br.setParallelHint(parallelHint); // v3.31：分片读批同样支持并行提示
            bw.setQueryTimeoutSeconds(writeQueryTimeoutSeconds);
            bw.setCopyLoadEnabled(useCopyLoad);

            // 读取本分片断点（续传用）
            com.sqlmanager.entity.MigrationShardCkpt ckpt = shardCkptMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getShardNo, shardNo));
            Object lastPk = null;
            long migrated = 0;
            if (ckpt != null && ckpt.getLastPkValue() != null) {
                lastPk = ckpt.getLastPkValue();
                migrated = ckpt.getMigratedRows() != null ? ckpt.getMigratedRows() : 0L;
            }
            if (ckpt == null) {
                throw new IllegalStateException("分片断点不存在，拒绝无边界执行: taskId="
                        + taskId + ", shard=" + shardNo);
            }

            java.util.List<Object[]> pendingRows = new java.util.ArrayList<>();
            int batchNumber = 0;
            boolean sourceFullyRead = false;
            while (!template.isCancelled()) {
                batchNumber++;
                BatchReader.BatchResult r = readBatchWithRetry(
                        br, source, template, lastPk, true, lo, hi);
                if (r == null) break;
                java.util.List<Object[]> rows = r.getRows();
                boolean sourceExhausted = !r.isHasMore();
                if (rows.isEmpty()) {
                    sourceExhausted = true;
                } else {
                    for (int i = 0; i < rows.size(); i++) {
                        rows.set(i, dc.convertRow(rows.get(i), template));
                    }
                    lastPk = r.getLastPkValue();
                    if (pendingRows.isEmpty()) { /* flush start */ }
                    pendingRows.addAll(rows);
                }
                int flushThreshold = template.isLobTable() ? template.effectiveReadBatchSize() : template.effectiveWriteBatchSize();
                boolean shouldFlush = !pendingRows.isEmpty() && (pendingRows.size() >= flushThreshold || sourceExhausted);
                if (template.isCancelled()) {
                    break;
                }
                if (shouldFlush) {
                    int intentUpdated = shardCkptMapper.update(null,
                            new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getShardNo, shardNo)
                                    .in(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 1, 2)
                                    .set(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 3)
                                    .set(com.sqlmanager.entity.MigrationShardCkpt::getUpdateTime,
                                            java.time.LocalDateTime.now()));
                    if (intentUpdated != 1) {
                        throw new IllegalStateException("无法持久化分片提交意图，目标库尚未写入: taskId="
                                + taskId + ", shard=" + shardNo);
                    }
                    if (template.isCancelled()) {
                        resetShardCommitIntent(taskId, shardNo);
                        break;
                    }
                    try {
                        writeAndCommit(bw, dest, template, pendingRows,
                                "分片" + shardNo + "批次" + batchNumber);
                    } catch (CommitOutcomeUnknownException e) {
                        throw e;
                    } catch (java.sql.SQLException e) {
                        resetShardCommitIntent(taskId, shardNo);
                        throw new RuntimeException("分片批次写入失败: taskId=" + taskId + ", shard=" + shardNo
                                + ", batch=" + batchNumber + ", 错误: " + e.getMessage(), e);
                    }
                    migrated += pendingRows.size();
                    pendingRows.clear();
                    // 目标提交成功后，分片断点和提交意图必须作为同一次管理库更新落地。
                    try {
                        String serializedLastPk = lastPk != null ? lastPk.toString() : null;
                        com.sqlmanager.entity.MigrationShardCkpt u = new com.sqlmanager.entity.MigrationShardCkpt();
                        u.setLastPkValue(serializedLastPk);
                        u.setMigratedRows(migrated);
                        u.setStatus(1);
                        u.setUpdateTime(java.time.LocalDateTime.now());
                        int checkpointUpdated = shardCkptMapper.update(u,
                                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                                .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                                .eq(com.sqlmanager.entity.MigrationShardCkpt::getShardNo, shardNo)
                                .eq(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 3));
                        if (checkpointUpdated != 1) {
                            throw new IllegalStateException("分片提交意图已改变");
                        }
                    } catch (RuntimeException e) {
                        throw new CommitOutcomeUnknownException(
                                "目标分片批次已提交，但分片断点未能持久化，禁止自动重试: taskId="
                                        + taskId + ", shard=" + shardNo, e);
                    }
                }
                if (sourceExhausted && pendingRows.isEmpty()) {
                    sourceFullyRead = true;
                    break;
                }
                if (template.isCancelled()) break;
                // 各分片按自己的读批节奏等待，共享当前自适应值，不重复上报全局耗时。
                long adaptiveInterval = adaptiveIntervalEnabled && adaptiveIntervalTracker != null
                        ? adaptiveIntervalTracker.getCurrentIntervalMs() : 0L;
                if (!awaitNextBatch(template, adaptiveInterval)) break;
            }
            if (template.isCancelled()) {
                log.info("分片因任务停止或兄弟分片失败而退出，保留可续传断点: taskId={}, shard={}",
                        taskId, shardNo);
                return migrated;
            }
            if (!sourceFullyRead) {
                throw new IllegalStateException("分片未观察到源区间耗尽，拒绝标记完成: taskId="
                        + taskId + ", shard=" + shardNo + ", range=[" + lo + "," + hi + "]");
            }
            // 仅完整读完源区间后标记本分片完成。暂停、取消或兄弟分片失败
            // 必须保留 status=1，后续才可从 lastPkValue 安全续传。
            com.sqlmanager.entity.MigrationShardCkpt done = new com.sqlmanager.entity.MigrationShardCkpt();
            done.setStatus(2); done.setMigratedRows(migrated);
            done.setUpdateTime(java.time.LocalDateTime.now());
            shardCkptMapper.update(done, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                    .eq(com.sqlmanager.entity.MigrationShardCkpt::getShardNo, shardNo));
            return migrated;
        } finally {
            unregisterShardConnection(taskId, source.connection);
            unregisterShardConnection(taskId, dest);
            if (source.connection != null) try { source.connection.close(); } catch (Exception ignore) {}
            if (dest != null) try { dest.close(); } catch (Exception ignore) {}
        }
    }

    private void resetShardCommitIntent(long taskId, int shardNo)
            throws CommitOutcomeUnknownException {
        try {
            int updated = shardCkptMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskId)
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getShardNo, shardNo)
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 3)
                            .set(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 1)
                            .set(com.sqlmanager.entity.MigrationShardCkpt::getUpdateTime,
                                    java.time.LocalDateTime.now()));
            if (updated != 1) {
                throw new IllegalStateException("分片提交意图已改变");
            }
        } catch (RuntimeException e) {
            throw new CommitOutcomeUnknownException(
                    "已确认目标回滚，但无法清除分片提交意图，禁止自动重试: taskId="
                            + taskId + ", shard=" + shardNo, e);
        }
    }

    /**
     * v3.19 判断源表主键是否为「数字单列」：是则返回该列名（可按主键区间均分做分片），否则 null。
     */
    private String findNumericPkColumn(MigrationContext context) {
        if (context.getPrimaryKeyColumns() == null || context.getPrimaryKeyColumns().size() != 1) return null;
        String pk = context.getPrimaryKeyColumns().get(0);
        com.sqlmanager.engine.metadata.model.TableMeta meta = context.getSourceTableMeta();
        if (meta == null || meta.getColumns() == null) return null;
        com.sqlmanager.engine.metadata.model.ColumnMeta folded = null;
        for (com.sqlmanager.engine.metadata.model.ColumnMeta c : meta.getColumns()) {
            if (c != null && c.getColumnName() != null && pk.trim().equals(c.getColumnName().trim())) {
                return isShardSafeIntegerColumn(c) ? c.getColumnName() : null;
            }
            if (c != null && c.getColumnName() != null
                    && pk.trim().equalsIgnoreCase(c.getColumnName().trim())) {
                if (folded != null) {
                    throw new IllegalStateException("主键列 " + pk
                            + " 只能按大小写不敏感方式匹配多个物理列，禁止启用分片");
                }
                folded = c;
            }
        }
        return folded != null && isShardSafeIntegerColumn(folded) ? folded.getColumnName() : null;
    }

    private boolean isShardSafeIntegerColumn(com.sqlmanager.engine.metadata.model.ColumnMeta column) {
        Integer type = column.getJdbcType();
        String typeName = column.getOriginalTypeName() != null
                ? column.getOriginalTypeName().trim().toUpperCase(java.util.Locale.ROOT) : "";

        // Approximate numeric types cannot define stable inclusive integer bounds:
        // JDBC may round MIN/MAX and a later `pk > lastPk` can skip real values.
        if (type != null && (type == java.sql.Types.FLOAT
                || type == java.sql.Types.REAL || type == java.sql.Types.DOUBLE)) {
            return false;
        }
        if (hasBaseType(typeName, "FLOAT") || hasBaseType(typeName, "REAL")
                || hasBaseType(typeName, "DOUBLE")) {
            return false;
        }
        if (hasBaseType(typeName, "BIGINT") && typeName.contains("UNSIGNED")) {
            return false;
        }
        if (hasBaseType(typeName, "BIGINT")) {
            return true;
        }

        if (type != null && (type == java.sql.Types.TINYINT
                || type == java.sql.Types.SMALLINT || type == java.sql.Types.INTEGER)) {
            return true;
        }
        if (type != null && type == java.sql.Types.BIGINT) {
            return !typeName.contains("UNSIGNED");
        }

        boolean exactDecimal = type != null
                && (type == java.sql.Types.NUMERIC || type == java.sql.Types.DECIMAL);
        exactDecimal = exactDecimal || hasBaseType(typeName, "NUMBER")
                || hasBaseType(typeName, "NUMERIC") || hasBaseType(typeName, "DECIMAL");
        if (!exactDecimal) {
            return false;
        }
        Integer precision = column.getPrecision();
        Integer scale = column.getScale();
        if (precision == null || precision <= 0 || scale == null || scale > 0) {
            return false;
        }
        long integerDigits = (long) precision - (long) scale;
        return integerDigits > 0 && integerDigits <= 18;
    }

    private boolean hasBaseType(String typeName, String baseType) {
        if (!typeName.startsWith(baseType)) {
            return false;
        }
        return typeName.length() == baseType.length()
                || Character.isWhitespace(typeName.charAt(baseType.length()))
                || typeName.charAt(baseType.length()) == '(';
    }

    /**
     * v3.17 源库读限流闸门：在每次 readBatch 前获取读许可。
     * - 并发上限：Semaphore 限制同时在途的源库读批数，避免迁移并发打到源库排队/拖慢业务；
     *   采用 tryAcquire 轮询，期间可感知任务取消/暂停，避免等待许可导致取消/暂停滞后。
     * - 速率节流：全局平滑化读批节奏，使整体源读速率不超过 source-rows-per-second。
     * @return true=可继续下发读批；false=任务已取消/暂停，调用方应退出读批循环
     */
    private boolean acquireSourceReadGate(MigrationContext context) {
        // v3.18：按 LOB/普通表分别取独立信号量与速率（互不影响）
        boolean lob = context.isLobTable();
        AdjustableSemaphore sem = lob ? sourceReadSemaphoreLob : sourceReadSemaphoreNormal;
        int rate = lob ? sourceRowsPerSecondLob : sourceRowsPerSecondNormal;
        Object lock = lob ? sourceRateLockLob : sourceRateLockNormal;
        // 是否已获得并发许可：仅在真正获取后归还，避免中断时误多发许可
        boolean permitAcquired = false;
        try {
            // 1) 并发上限
            if (sem != null) {
                long waitStartMs = System.currentTimeMillis();
                while (!context.isCancelled()) {
                    if (sem.tryAcquire(500, TimeUnit.MILLISECONDS)) {
                        permitAcquired = true;
                        break;
                    }
                    // v3.29：等待许可期间若并发已锁死在最低（且等不到许可=有任务饿死），
                    // 触发底部恢复，给排队任务释放读许可；否则全部普通任务永远在信号量上排队
                    if (adaptiveConcurrencyEnabled && sem.getMaxPermits() <= adaptiveConcurrencyMin
                            && System.currentTimeMillis() - waitStartMs >= adaptiveConcurrencyBottomRecoverMinMs) {
                        AdaptiveConcurrencyTracker tracker = lob ? lobConcurrencyTracker : normalConcurrencyTracker;
                        if (tracker != null) {
                            tracker.forceBottomRecoverOnWait("等待读许可超过" + adaptiveConcurrencyBottomRecoverMinMs + "ms");
                            waitStartMs = System.currentTimeMillis(); // 恢复后重置计时，避免每500ms轮询反复触发
                        }
                    }
                }
            }
            if (context.isCancelled()) {
                if (permitAcquired) sem.release();
                return false;
            }
            // 2) 速率节流：按 LOB/普通表独立节奏预留槽位并有限等待
            if (rate > 0) {
                // 按本次请求行数预留时间，普通表和 LOB 表的批大小可独立变化。
                long interval = TimeUnit.SECONDS.toNanos(Math.max(1, context.effectiveReadBatchSize())) / rate;
                long waitNanos;
                synchronized (lock) {
                    long now = System.nanoTime();
                    long next = lob ? sourceNextAllowedNanosLob : sourceNextAllowedNanosNormal;
                    waitNanos = next - now;
                    long newNext = Math.max(now, next) + interval;
                    if (lob) { sourceNextAllowedNanosLob = newNext; } else { sourceNextAllowedNanosNormal = newNext; }
                }
                if (waitNanos > 0) {
                    long deadline = System.nanoTime() + waitNanos;
                    while (!context.isCancelled()) {
                        long rem = deadline - System.nanoTime();
                        if (rem <= 0) break;
                        TimeUnit.NANOSECONDS.sleep(Math.min(rem, SOURCE_RATE_POLL_NANOS));
                    }
                    if (context.isCancelled()) {
                        // 已取消：归还已获取的并发许可后退出
                        if (permitAcquired) sem.release();
                        return false;
                    }
                }
            }
            return true;
        } catch (InterruptedException ie) {
            // 线程被中断：恢复中断标志；仅当已获并发许可时归还，返回 false 退出读批循环
            Thread.currentThread().interrupt();
            if (permitAcquired) sem.release();
            return false;
        }
    }

    /** 释放源库读闸（按 LOB/普通表归还对应并发许可） */
    private void releaseSourceReadGate(MigrationContext context) {
        AdjustableSemaphore sem = context.isLobTable() ? sourceReadSemaphoreLob : sourceReadSemaphoreNormal;
        if (sem != null) {
            sem.release();
        }
    }

    /**
     * v3.31：探测源表时间列是否已有索引（决定是否启用时间列游标）并返回索引名。
     * 查询 dba_ind_columns：时间列作为任一有效索引的首列即视为可走范围扫描，返回该索引名；
     * 最终批次顺序仍由 SQL 的显式 ORDER BY 保证。失败/无索引返回 null（走 ROWID 路径）。
     * v3.31.1：修复 Oracle 11.2 语法兼容——原版 JOIN dba_indexes + DECODE 的写法在 11g
     * 解析报 ORA-00933（SQL 命令未正确结束），导致时间列索引探测全部失败、时间列游标
     * 从未启用（大表仍走 ROWID 全表扫描，单批 500~900s）。改为最简：仅查 dba_ind_columns，
     * 时间列作首列的任一索引即可（兼含 LOCAL/全局，均支持范围扫描）。
     * v3.31.3：恢复 STATUS='VALID' 校验（原 JOIN 写法在 11g 报 ORA-00933 后曾移除）——
     * 用 EXISTS 子查询方式判定索引可用（已实测 11g 兼容），避免探测到 UNUSABLE 索引后
     * 强制 INDEX 提示导致执行计划退化/报错。
     */
    private String probeTimeColumnIndexed(MigrationContext context) {
        String schema = context.getSrcSchema() != null ? context.getSrcSchema().toUpperCase() : "";
        String table = context.getSrcTable().toUpperCase();
        try {
            String col = context.getTimeField().toUpperCase();
            String sql = "SELECT ic.index_name FROM dba_ind_columns ic " +
                    "WHERE ic.table_owner = ? AND ic.table_name = ? AND ic.column_name = ? " +
                    "AND ic.column_position = 1 AND ROWNUM = 1 " +
                    "AND EXISTS (SELECT 1 FROM dba_indexes i " +
                    "WHERE i.owner = ic.index_owner AND i.index_name = ic.index_name " +
                    "AND i.status = 'VALID')";
            try (java.sql.PreparedStatement ps = context.getSourceConnection().prepareStatement(sql)) {
                ps.setString(1, schema);
                ps.setString(2, table);
                ps.setString(3, col);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getString(1);
                    }
                }
            }
            log.info("时间列无可用索引（VALID 状态）: taskId={}, timeField={}, 表={}.{}，时间游标不可用，回退 ROWID 扫描",
                    context.getTaskId(), context.getTimeField(), schema, table);
            return null;
        } catch (Exception e) {
            log.warn("时间列索引探测失败（区分：权限不足/方言不兼容/查询异常，回退 ROWID 游标）: taskId={}, 表={}.{}, 原因={}",
                    context.getTaskId(), schema, table, e.getMessage());
            return null;
        }
    }

    /**
     * v3.25：读批 ORA-01013 单批重试。瞬时源库高负载（大表并发 COUNT/读批挤压）导致单批 SELECT
     * 触发 setQueryTimeout 主动取消时，重试同一位点安全——超时批次未读取任何行、无数据写入副作用。
     * v3.29：源库连接中断（“关闭的连接: next”/ORA-03113/ORA-03114/Connection reset）同样单批重试——
     * 中断批次未读取任何行，用 srcConnSupplier 重开新连接后同一位点重试，避免长跑任务因源库
     * 空闲回收/网络抖动整任务失败。
     *
     * @param shardMode true=分片并行读（readBatchShard，lo/hi 必有值）；false=主键/ROWID 游标读（readBatch）
     * @return 读批结果；等待读许可时中断或取消返回 null，不视为源已耗尽
     */
    private BatchReader.BatchResult readBatchWithRetry(BatchReader br, SourceConnectionHandle source,
                                                       MigrationContext ctx,
                                                       Object lastPk, boolean shardMode, long lo, long hi)
            throws SQLException {
        int attempt = 0;
        int connRetryAttempt = 0;
        int snapshotRetryAttempt = 0;
        while (true) {
            if (!acquireSourceReadGate(ctx)) return null;
            try {
                // 每次尝试都受同一读闸限制，重试退避与重连期间不占许可。
                long started = System.nanoTime();
                try {
                    executionGate.assertOwnershipHeld();
                    return shardMode
                            ? br.readBatchShard(source.connection, ctx, lastPk, lo, hi)
                            : br.readBatch(source.connection, ctx, lastPk);
                } finally {
                    source.readElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    releaseSourceReadGate(ctx);
                }
            } catch (SQLException e) {
                boolean isTimeout = (e instanceof java.sql.SQLTimeoutException)
                        || (e.getMessage() != null && e.getMessage().contains("ORA-01013"));
                boolean isConnBroken = isSourceConnBrokenError(e);
                // v3.30：ORA-01555 快照过旧——源表被高频 DML，一致性读 undo 不足。
                // 该批未读取任何行，缩短读批大小后同一位点重试（小批 = 更短查询窗口 = 更少 undo 需求），
                // 重开新连接避开旧 SCN（新查询重新分配 SCN），显著提高成功率。
                boolean isSnapshotTooOld = e.getMessage() != null && e.getMessage().contains("ORA-01555");
                if (isTimeout) {
                    if (attempt >= readTimeoutRetryMax || ctx.isCancelled()) {
                        throw e;
                    }
                    attempt++;
                    // v3.27：ORA-01013 超时后自动降低读批大小到一半（保底到 minAdaptiveReadBatchSize），
                    // 使后续批次更小、更快完成，避免大表连续超时
                    // 分片共享上下文，不能在其他分片判定游标耗尽时变更读批大小。
                    if (!shardMode && ctx.isAdaptiveReadBatchEnabled()) {
                        int before = ctx.effectiveReadBatchSize();
                        if (before > ctx.getMinAdaptiveReadBatchSize()) {
                            int reduced = Math.max(ctx.getMinAdaptiveReadBatchSize(), before / 2);
                            ctx.setCurrentReadBatchSize(reduced);
                            log.warn("读批超时，自适应降低读批大小: {} → {}: taskId={}", before, reduced, ctx.getTaskId());
                        }
                    }
                    log.warn("读批超时(ORA-01013){}，重试 {}/{}: taskId={}, 批次已读取位点={}, shard={}",
                            e.getMessage(), attempt, readTimeoutRetryMax, ctx.getTaskId(), lastPk, shardMode ? lo + "-" + hi : "-");
                    sleepQuietly(readTimeoutRetryDelayMs);
                    continue;
                }
                if (isConnBroken) {
                    if (connRetryAttempt >= readConnRetryMax || ctx.isCancelled()) {
                        throw e;
                    }
                    connRetryAttempt++;
                    log.warn("源库连接中断{}，重试 {}/{}: taskId={}, 位点={}, shard={}",
                            e.getMessage(), connRetryAttempt, readConnRetryMax, ctx.getTaskId(), lastPk, shardMode ? lo + "-" + hi : "-");
                    sleepQuietly(readConnRetryDelayMs);
                    // 重开源连接：新连接回到同一游标位点重读（该批未读取任何行）
                    reopenSourceConnection(source, ctx);
                    continue;
                }
                if (isSnapshotTooOld) {
                    if (snapshotRetryAttempt >= readSnapshotRetryMax || ctx.isCancelled()) {
                        throw e;
                    }
                    snapshotRetryAttempt++;
                    // 降低读批大小到一半（保底到 1），缩短单批查询窗口、减少 undo 需求
                    if (!shardMode && ctx.isAdaptiveReadBatchEnabled()) {
                        int before = ctx.effectiveReadBatchSize();
                        int reduced = Math.max(ctx.getMinAdaptiveReadBatchSize(), before / 2);
                        if (reduced < before) {
                            ctx.setCurrentReadBatchSize(reduced);
                            log.warn("快照过旧(ORA-01555)，自适应降低读批大小: {} → {}: taskId={}", before, reduced, ctx.getTaskId());
                        }
                    }
                    log.warn("快照过旧(ORA-01555){}，重试 {}/{}: taskId={}, 位点={}, shard={}",
                            e.getMessage(), snapshotRetryAttempt, readSnapshotRetryMax, ctx.getTaskId(),
                            lastPk, shardMode ? lo + "-" + hi : "-");
                    sleepQuietly(readSnapshotRetryDelayMs);
                    // 重开新连接：新查询从新 SCN 开始一致性读，避开已失效的旧快照
                    reopenSourceConnection(source, ctx);
                    continue;
                }
                throw e;
            }
        }
    }

    /** 当前线程休眠工具（忽略中断） */
    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * v3.29：判断是否为源库连接中断类异常（可安全重开连接同一位点重试）。
     * 覆盖：Oracle “关闭的连接: next”（SQLRecoverableException，连接被源库/网络回收）、
     * ORA-03113 通信通道文件结束、ORA-03114 未连接、Io 异常: Connection reset、连接已关闭等。
     */
    private boolean isSourceConnBrokenError(Throwable t) {
        while (t != null) {
            if (t instanceof java.sql.SQLRecoverableException) return true;
            String m = t.getMessage();
            if (m != null) {
                String up = m.toLowerCase();
                if (up.contains("关闭的连接") || up.contains("connection closed")
                        || up.contains("connection is closed") || up.contains("record is not available")
                        || up.contains("ora-03113") || up.contains("ora-03114")
                        || (up.contains("io 异常") && up.contains("connection reset"))
                        || (up.contains("io exception") && up.contains("connection reset"))
                        || m.contains("IO Error: Connection reset")
                        || m.contains("Io 异常: Connection reset")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * v3.29：重开源库连接（源库连接中断重试用）。优先复用 srcConnSupplier（TaskController 注入的
     * DataSource 连接工厂）；无则记录后保持原连接（重试仍将失败，交由上层统一失败处理）。
     */
    void reopenSourceConnection(SourceConnectionHandle source, MigrationContext context) {
        java.util.function.Supplier<java.sql.Connection> supplier = context.getSrcConnSupplier();
        if (supplier == null) {
            log.warn("无源连接工厂，不能重开源连接（本次重试将复用原连接）: taskId={}", context.getTaskId());
            return;
        }
        java.sql.Connection previous = source.connection;
        java.sql.Connection fresh = null;
        try {
            fresh = supplier.get();
            if (fresh == null) {
                throw new IllegalStateException("源连接工厂返回 null");
            }
            if (!source.sharedContext) {
                registerShardSourceConnection(context.getTaskId(), fresh);
            }
            source.connection = fresh;
            if (source.sharedContext) {
                context.setSourceConnection(fresh);
            }
            if (previous != null && previous != fresh) {
                if (!source.sharedContext) {
                    unregisterShardConnection(context.getTaskId(), previous);
                }
                try { previous.close(); } catch (Exception ignore) { }
            }
            log.info("已重开{}源连接: taskId={}", source.sharedContext ? "主任务" : "分片", context.getTaskId());
        } catch (Exception e) {
            if (fresh != null && fresh != previous) {
                try { fresh.close(); } catch (Exception closeFailure) { e.addSuppressed(closeFailure); }
            }
            throw new IllegalStateException("重开源连接失败: " + e.getMessage(), e);
        }
    }

    static final class SourceConnectionHandle {
        Connection connection;
        final boolean sharedContext;
        long readElapsedMs;

        SourceConnectionHandle(Connection connection, boolean sharedContext) {
            this.connection = connection;
            this.sharedContext = sharedContext;
        }
    }

    /** Immediately closes every private source/target connection owned by a
     * parallel shard. Registration is race-safe with interruption: a connection
     * acquired after cancellation is closed by register() before it can be used. */
    public void interruptShardConnections(Long taskId) {
        if (taskId == null) {
            return;
        }
        ShardConnectionRegistry registry = activeShardConnections.get(taskId);
        if (registry != null) {
            registry.interruptAndClose();
        }
    }

    /** A pause interrupts reads while leaving each target session available for
     * the worker to confirm its in-flight batch and durable checkpoint. Closing
     * a target socket here would destroy rollback/commit acknowledgement. */
    public void interruptShardSourceConnections(Long taskId) {
        if (taskId == null) {
            return;
        }
        ShardConnectionRegistry registry = activeShardConnections.get(taskId);
        if (registry != null) {
            registry.interruptSources();
        }
    }

    void registerShardConnection(Long taskId, Connection connection) throws SQLException {
        registerShardConnection(taskId, connection, false);
    }

    void registerShardSourceConnection(Long taskId, Connection connection) throws SQLException {
        registerShardConnection(taskId, connection, true);
    }

    private void registerShardConnection(Long taskId, Connection connection, boolean source) throws SQLException {
        if (taskId == null || connection == null) {
            return;
        }
        ShardConnectionRegistry registry = activeShardConnections.computeIfAbsent(
                taskId, ignored -> new ShardConnectionRegistry());
        if (!registry.register(connection, source)) {
            throw new SQLException("任务已暂停或取消，分片连接已关闭", "57014");
        }
    }

    void unregisterShardConnection(Long taskId, Connection connection) {
        if (taskId == null || connection == null) {
            return;
        }
        ShardConnectionRegistry registry = activeShardConnections.get(taskId);
        if (registry != null) {
            registry.unregister(connection);
        }
    }

    private static final class ShardConnectionRegistry {
        private final java.util.concurrent.ConcurrentMap<Connection, Boolean> connections =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicBoolean interrupted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean sourcesInterrupted =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        boolean register(Connection connection, boolean source) {
            if (interrupted.get() || (source && sourcesInterrupted.get())) {
                closeQuietly(connection);
                return false;
            }
            connections.put(connection, source);
            if (interrupted.get() || (source && sourcesInterrupted.get())) {
                if (connections.remove(connection) != null) {
                    closeQuietly(connection);
                }
                return false;
            }
            return true;
        }

        void unregister(Connection connection) {
            connections.remove(connection);
        }

        void interruptAndClose() {
            interrupted.set(true);
            for (Connection connection : connections.keySet()) {
                if (connections.remove(connection) != null) {
                    closeQuietly(connection);
                }
            }
        }

        void interruptSources() {
            sourcesInterrupted.set(true);
            for (java.util.Map.Entry<Connection, Boolean> entry : connections.entrySet()) {
                if (entry.getValue() && connections.remove(entry.getKey(), true)) {
                    closeQuietly(entry.getKey());
                }
            }
        }

        private static void closeQuietly(Connection connection) {
            try {
                connection.close();
            } catch (Exception ignore) {
                // The worker cleanup path will make a second best-effort close.
            }
        }
    }

    /**
     * v3.25：写批连接重置(I/O/SSL Connection reset)单批重试。目标库高负载并发写批时
     * HighGo/PG SSL 连接可能被网络层重置（javax.net.ssl.SSLException: Connection reset /
     * An I/O error occurred while sending to the backend）。该批事务未提交（失败已回滚），
     * 重试时重开目标连接重写同批，安全无残留。
     *
     * @param rows 待写入行（同批）；重试成功后调用方继续原流程
     */
    void writeBatchWithRetry(MigrationContext context, List<Object[]> rows, String tag)
            throws SQLException {
        int attempt = 0;
        while (true) {
            if (context.isCancelled()) {
                throw new SQLException("任务已暂停或取消，目标批次未重试");
            }
            try {
                runWrite(context, rows, tag);
                return;
            } catch (SQLException e) {
                if (e instanceof CommitOutcomeUnknownException) {
                    throw e;
                }
                // 仅对 I/O/SSL 连接重置类异常重试（该批事务未提交已回滚，重试安全）；
                // 重复键/类型/约束等业务异常原样抛出，保持既有失败信息
                if (context.isCancelled() || !isConnectionResetError(e) || attempt >= writeIoRetryMax) {
                    throw e;
                }
                attempt++;
                log.warn("写批连接重置{}，重试 {}/{}: taskId={}, tag={}",
                        e.getMessage(), attempt, writeIoRetryMax, context.getTaskId(), tag);
                try {
                    Thread.sleep(writeIoRetryDelayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                if (context.isCancelled()) {
                    throw new SQLException("任务已暂停或取消，目标批次未重试", e);
                }
                // 旧目标连接已被网络层丢弃：重开一个目标连接重写同批
                try {
                    reopenTargetConnection(context);
                } catch (RuntimeException reopenFailure) {
                    throw new SQLException("目标批次已确认回滚，但重开连接失败: "
                            + reopenFailure.getMessage(), "08006", reopenFailure);
                }
            }
        }
    }

    /** v3.25：重开目标库连接（写批连接重置重试用）。优先复用 destConnSupplier；无则记录后继续原连接 */
    void reopenTargetConnection(MigrationContext context) {
        java.util.function.Supplier<java.sql.Connection> supplier = context.getDestConnSupplier();
        if (supplier == null) {
            log.warn("无目标连接工厂，不能重开连接（本次重试将复用原连接）: taskId={}", context.getTaskId());
            return;
        }
        java.sql.Connection previous = context.getTargetConnection();
        java.sql.Connection fresh = null;
        try {
            fresh = supplier.get();
            if (fresh == null) {
                throw new IllegalStateException("目标连接工厂返回 null");
            }
            // v3.26：重开的新连接默认 autoCommit=true，必须关闭自动提交，
            // 否则 runWrite 中 commit()/rollback() 会抛 "Cannot commit/rollback when autoCommit is enabled"
            fresh.setAutoCommit(false);
            IdentityColumnSupport.enableIdentityInsertIfNeeded(fresh, context);
            context.setTargetConnection(fresh);
            if (previous != null && previous != fresh) {
                try { previous.close(); } catch (Exception ignore) { }
            }
        } catch (Exception e) {
            if (fresh != null && fresh != previous) {
                try { fresh.close(); } catch (Exception closeFailure) { e.addSuppressed(closeFailure); }
            }
            throw new IllegalStateException("重开目标连接失败: " + e.getMessage(), e);
        }
    }

    /** 执行一次写批（含 commit）；仅写入阶段失败可回滚，commit 失败视为结果未知。 */
    private void runWrite(MigrationContext context, List<Object[]> rows, String tag) throws SQLException {
        writeAndCommit(batchWriter, context.getTargetConnection(), context, rows, tag);
    }

    void writeAndCommit(BatchWriter writer, Connection connection,
                               MigrationContext context, List<Object[]> rows,
                               String tag) throws SQLException {
        executionGate.assertOwnershipHeld();
        try {
            writer.writeBatch(connection, context, rows);
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackEx) {
                CommitOutcomeUnknownException unknown = new CommitOutcomeUnknownException(
                        "批次写入失败且回滚结果未知，禁止自动重试: taskId="
                                + context.getTaskId() + ", tag=" + tag,
                        rollbackEx);
                unknown.addSuppressed(e);
                throw unknown;
            }
            throw e;
        }
        try {
            executionGate.assertOwnershipHeld();
        } catch (RuntimeException ownershipLost) {
            // This check is not target fencing: an already in-flight write may have happened.
            // Refuse commit, allow cleanup, and leave durable commit intent for offline reconciliation.
            try { connection.rollback(); }
            catch (SQLException rollbackFailure) {
                throw new CommitOutcomeUnknownException("失去管理库所有权且目标回滚结果未知，禁止自动重试", rollbackFailure);
            }
            throw ownershipLost;
        }
        try {
            connection.commit();
        } catch (SQLException e) {
            throw new CommitOutcomeUnknownException(
                    "批次提交结果未知，禁止自动重试: taskId=" + context.getTaskId()
                            + ", tag=" + tag + ", 原因=" + e.getMessage(), e);
        }
    }
    /** 判断是否为 I/O/SSL 连接重置类异常（可安全重开连接重试） */
    /**
     * v3.27：自适应读批大小调整
     *
     * 根据实际读批耗时动态调整当前任务的读批大小：
     * - 连续 N 次快速（< fastThresholdMs）→ 升档（×1.5，上限 maxAdaptiveReadBatchSize）
     * - 连续 M 次慢速（> slowThresholdMs）→ 降档（÷2，下限 minAdaptiveReadBatchSize）
     *
     * 设计目的：读批快的表自动加大批大小（如到 20000），读批慢/超时的表自动降级
     * （最低到 1 行/批），避免大表连续 ORA-01013 超时导致任务反复失败。
     * 调整仅在读批非空且实际行数达到请求批大小时触发（排除源快读尽的场景）。
     *
     * @param ctx          迁移上下文
     * @param actualRows   本次实际读取行数
     * @param elapsedMs    本次读批耗时（毫秒）
     * @param batchSizeBefore 本次读批请求大小（调整前的值，用于日志对比）
     */
    private void adaptReadBatchSize(MigrationContext ctx, int actualRows, long elapsedMs, int batchSizeBefore) {
        int max = ctx.isLobTable() ? Math.min(ctx.getMaxAdaptiveReadBatchSize(), ctx.getLobReadBatchSize())
                : ctx.getMaxAdaptiveReadBatchSize();
        int min = ctx.getMinAdaptiveReadBatchSize();
        int current = ctx.effectiveReadBatchSize();
        if (actualRows < batchSizeBefore || current != batchSizeBefore) {
            // 尾批或重试已降档，不能用它判断下一批应该升档。
            ctx.setConsecutiveFastBatches(0);
            ctx.setConsecutiveSlowBatches(0);
            return;
        }

        if (elapsedMs < ctx.getAdaptiveFastThresholdMs()) {
            // 快速：连续 N 次快速 → 升档
            ctx.setConsecutiveFastBatches(ctx.getConsecutiveFastBatches() + 1);
            ctx.setConsecutiveSlowBatches(0);
            if (ctx.getConsecutiveFastBatches() >= ctx.getAdaptiveFastThresholdCount() && current < max) {
                int next = Math.min(max, Math.max(current + 1, (int) (current * 1.5)));
                ctx.setCurrentReadBatchSize(next);
                ctx.setConsecutiveFastBatches(0);
                log.info("自适应升档读批大小: {} → {} (耗时{}ms, 连续{}次快速): taskId={}",
                        current, next, elapsedMs, ctx.getAdaptiveFastThresholdCount(), ctx.getTaskId());
            }
        } else if (elapsedMs > ctx.getAdaptiveSlowThresholdMs()) {
            // 慢速：连续 M 次慢速 → 降档
            ctx.setConsecutiveSlowBatches(ctx.getConsecutiveSlowBatches() + 1);
            ctx.setConsecutiveFastBatches(0);
            if (ctx.getConsecutiveSlowBatches() >= ctx.getAdaptiveSlowThresholdCount() && current > min) {
                int next = Math.max(min, current / 2);
                ctx.setCurrentReadBatchSize(next);
                ctx.setConsecutiveSlowBatches(0);
                log.warn("自适应降档读批大小: {} → {} (耗时{}ms, 连续{}次慢速): taskId={}",
                        current, next, elapsedMs, ctx.getAdaptiveSlowThresholdCount(), ctx.getTaskId());
            }
        } else {
            // 中等耗时：重置计数器，不调整
            ctx.setConsecutiveFastBatches(0);
            ctx.setConsecutiveSlowBatches(0);
        }
    }

    /**
     * v3.28：自适应写批大小调整
     *
     * 根据实际写批耗时动态调整当前任务的写批大小：
     * - 连续 N 次快速（< adaptiveWriteFastThresholdMs）→ 升档（×1.5，上限 maxAdaptiveWriteBatchSize）
     * - 连续 M 次慢速（> adaptiveWriteSlowThresholdMs）→ 降档（÷2，下限 minAdaptiveWriteBatchSize）
     *
     * 设计目的：写批快的表自动加大聚合阈值（如到 50000），减少事务提交次数、提升写入吞吐；
     * 写批慢/超时的表自动降级（降低到 1000），避免单次大事务导致目标库负载过高或网络超时。
     * 调整仅在写批非空时触发。
     *
     * @param ctx            迁移上下文
     * @param writeBatchRows 本次写批实际行数
     * @param elapsedMs      本次写批耗时（毫秒，含 commit）
     */
    private void adaptWriteBatchSize(MigrationContext ctx, int writeBatchRows, long elapsedMs) {
        int max = ctx.getMaxAdaptiveWriteBatchSize();
        int min = ctx.getMinAdaptiveWriteBatchSize();
        int current = ctx.effectiveWriteBatchSize();
        if (writeBatchRows < current) {
            ctx.setConsecutiveWriteFastBatches(0);
            ctx.setConsecutiveWriteSlowBatches(0);
            return;
        }

        if (elapsedMs < ctx.getAdaptiveWriteFastThresholdMs()) {
            // 快速：连续 N 次快速 → 升档
            ctx.setConsecutiveWriteFastBatches(ctx.getConsecutiveWriteFastBatches() + 1);
            ctx.setConsecutiveWriteSlowBatches(0);
            if (ctx.getConsecutiveWriteFastBatches() >= ctx.getAdaptiveWriteFastThresholdCount() && current < max) {
                int next = Math.min(max, Math.max(current + 1, (int) (current * 1.5)));
                ctx.setCurrentWriteBatchSize(next);
                ctx.setConsecutiveWriteFastBatches(0);
                log.info("自适应升档写批大小: {} → {} (耗时{}ms, 连续{}次快速): taskId={}",
                        current, next, elapsedMs, ctx.getAdaptiveWriteFastThresholdCount(), ctx.getTaskId());
            }
        } else if (elapsedMs > ctx.getAdaptiveWriteSlowThresholdMs()) {
            // 慢速：连续 M 次慢速 → 降档
            ctx.setConsecutiveWriteSlowBatches(ctx.getConsecutiveWriteSlowBatches() + 1);
            ctx.setConsecutiveWriteFastBatches(0);
            if (ctx.getConsecutiveWriteSlowBatches() >= ctx.getAdaptiveWriteSlowThresholdCount() && current > min) {
                int next = Math.max(min, current / 2);
                ctx.setCurrentWriteBatchSize(next);
                ctx.setConsecutiveWriteSlowBatches(0);
                log.warn("自适应降档写批大小: {} → {} (耗时{}ms, 连续{}次慢速): taskId={}",
                        current, next, elapsedMs, ctx.getAdaptiveWriteSlowThresholdCount(), ctx.getTaskId());
            }
        } else {
            // 中等耗时：重置计数器，不调整
            ctx.setConsecutiveWriteFastBatches(0);
            ctx.setConsecutiveWriteSlowBatches(0);
        }
    }

    /**
     * v3.27：自适应并发跟踪器——跟踪读批耗时，动态调整信号量许可数。
     *
     * 当慢读比例超过阈值时自动降低并发许可数，减少源库压力；
     * 当慢读比例低于阈值时自动提升并发许可数，提升迁移速度。
     * 范围：[minPermits, maxPermits]。
     */
    static class AdaptiveConcurrencyTracker {
        private final AdjustableSemaphore semaphore;
        private final int minPermits;
        private final int maxPermits;
        private final long slowThresholdMs;
        private final long adjustIntervalMs;
        private final double slowRatioThreshold;
        private final boolean isLob;

        /** v3.29：底部恢复保护——并发降到最低后若长时间仍满慢读，则逐步恢复并发，避免任务饿死 */
        private final long bottomRecoverMinMs;
        /** v3.29：进入底部（并发=minPermits）的时间戳（毫秒），0=当前不在底部 */
        private volatile long bottomSinceMs = 0L;
        /** v3.29：本轮恢复的步长（每步 +2，封顶到初始配置并发），避免一次恢复过多打爆源库 */
        private volatile int recoverStep = 2;
        /** v3.29：最近一次底部恢复时间（毫秒）——恢复后给一段宽限期，避免下一窗口立刻又被降回底部震荡 */
        private volatile long lastRecoverTime = 0L;
        /** v3.29.1：恢复上限（=初始配置并发），一次恢复到该值避免反复震荡 */
        private final int recoverCeiling;

        /** v3.29.2：恢复模式——底部恢复已触发说明「降并发无疗效」（源库未过载，读慢是查询本身慢）。
         *  进入恢复模式后不再响应慢读降并发（否则反复 1↔初始 震荡），直至出现明显快读信号（慢读率<阈值）
         *  才退出恢复模式，重新允许常规自适应。 */
        private volatile boolean stuckRecoveryMode = false;

        /** 统计窗口内的读批计数 */
        private final AtomicInteger slowCount = new AtomicInteger(0);
        private final AtomicInteger totalCount = new AtomicInteger(0);
        private final java.util.concurrent.atomic.AtomicLong lastAdjustTime = new java.util.concurrent.atomic.AtomicLong(0L);

        AdaptiveConcurrencyTracker(AdjustableSemaphore semaphore, int initialPermits,
                                   int minPermits, int maxPermits, long slowThresholdMs,
                                   long adjustIntervalMs, double slowRatioThreshold, boolean isLob) {
            this(semaphore, initialPermits, minPermits, maxPermits, slowThresholdMs,
                    adjustIntervalMs, slowRatioThreshold, isLob, initialPermits);
        }

        AdaptiveConcurrencyTracker(AdjustableSemaphore semaphore, int initialPermits,
                                   int minPermits, int maxPermits, long slowThresholdMs,
                                   long adjustIntervalMs, double slowRatioThreshold, boolean isLob,
                                   long bottomRecoverMinMs) {
            this.semaphore = semaphore;
            this.minPermits = minPermits;
            this.maxPermits = maxPermits;
            this.slowThresholdMs = slowThresholdMs;
            this.adjustIntervalMs = adjustIntervalMs;
            this.slowRatioThreshold = slowRatioThreshold;
            this.isLob = isLob;
            this.initialPermits = initialPermits;
            this.recoverCeiling = Math.max(initialPermits, minPermits);
            this.bottomRecoverMinMs = bottomRecoverMinMs;
        }

        /** v3.29：初始许可数（底部恢复的上限：最多恢复到初始配置并发，不盲目冲高） */
        private final int initialPermits;

        /** 报告一次读批耗时，必要时触发并发调整 */
        void reportReadTime(long elapsedMs) {
            if (elapsedMs > slowThresholdMs) {
                slowCount.incrementAndGet();
            }
            totalCount.incrementAndGet();

            long now = System.currentTimeMillis();
            long last = lastAdjustTime.get();
            if (now - last >= adjustIntervalMs && lastAdjustTime.compareAndSet(last, now)) {
                doAdjust();
            }
        }

        /** v3.29 底部恢复保护：并发已到最低且长时间满慢读时调用，强制恢复并发（每步 +step，封顶 initialPermits） */
        private void tryBottomRecover(long now, double ratio, int total) {
            int current = semaphore.getMaxPermits();
            if (current > minPermits) {
                // 已离开底部，重置计时
                bottomSinceMs = 0L;
                return;
            }
            if (bottomSinceMs == 0L) {
                bottomSinceMs = now;
                return;
            }
            if (now - bottomSinceMs < bottomRecoverMinMs) {
                return; // 未到底部恢复时间窗，继续观察
            }
            // 已在底部持续 bottomRecoverMinMs：强制恢复并发（限制在初始配置并发内）
            doRecover(now, ratio, total, "持续满慢读");
        }

        /**
         * v3.29：等待读许可超时触发的底部恢复——任务在 acquireSourceReadGate 拿不到许可（饿死）时，
         * 说明信号量锁死在最低并发。每步 +2 恢复并发（封顶初始配置并发），并重置等待计时。
         */
        void forceBottomRecoverOnWait(String reason) {
            int current = semaphore.getMaxPermits();
            if (current > minPermits) {
                bottomSinceMs = 0L;
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastRecoverTime < bottomRecoverMinMs) {
                return; // 距上次恢复不足一个间隔，避免恢复后立刻又被等待者的轮询反复触发
            }
            int target = Math.min(recoverCeiling, current + Math.max(2, recoverCeiling - current));
            if (target > current) {
                semaphore.setMaxPermits(target);
                lastRecoverTime = now;
                stuckRecoveryMode = true; // v3.29.2：进入恢复模式，此后慢读不再触发降并发
                log.info("自适应底部恢复并发[{}]: {}→{} ({}): 降并发无疗效, 恢复并发避免任务饿死",
                        isLob ? "LOB" : "普通", current, target, reason);
                bottomSinceMs = 0L;
                recoverStep = 2;
            }
        }

        /** v3.29.1 统一的恢复动作：看门条件已满足后，一次性恢复到初始配置并发（recoverCeiling），并设置长缓解期 */
        private void doRecover(long now, double ratio, int totalHint, String reason) {
            int current = semaphore.getMaxPermits();
            if (current > minPermits) {
                bottomSinceMs = 0L;
                return;
            }
            if (now - lastRecoverTime < bottomRecoverMinMs) {
                return; // 距上次恢复不足一个间隔，避免恢复后立刻又被降回震荡
            }
            int target = Math.min(recoverCeiling, current + Math.max(2, recoverCeiling - current));
            if (target > current) {
                semaphore.setMaxPermits(target);
                lastRecoverTime = now;
                stuckRecoveryMode = true; // v3.29.2：进入恢复模式
                String ratioTxt = ratio >= 0 ? String.format("慢读率=%d%%, 窗口=%d批", (int) (ratio * 100), totalHint) : "读批无上报";
                log.info("自适应底部恢复并发[{}]: {}→{} ({}): 降并发无疗效, 恢复并发避免任务饿死",
                        isLob ? "LOB" : "普通", current, target, ratioTxt);
                bottomSinceMs = 0L;
                recoverStep = 2;
            }
        }

        private void doAdjust() {
            int slow = slowCount.getAndSet(0);
            int total = totalCount.getAndSet(0);
            if (total == 0) {
                return;
            }

            double ratio = (double) slow / total;
            int current = semaphore.getMaxPermits();
            long now = System.currentTimeMillis();

            if (ratio < slowRatioThreshold * 0.4 && current < maxPermits) {
                // 慢读比例远低于阈值 → 源库响应良好，退出恢复模式，正常升并发加速
                stuckRecoveryMode = false;
                int increased = Math.min(maxPermits, current + 2);
                semaphore.setMaxPermits(increased);
                bottomSinceMs = 0L;
                recoverStep = 2;
                log.info("自适应升并发[{}]: {}→{} (慢读率={}%, 窗口={}批): 源库响应良好, 提升并发加速",
                        isLob ? "LOB" : "普通", current, increased, (int) (ratio * 100), total);
            } else if (ratio > slowRatioThreshold && current > minPermits) {
                // 慢读比例过高
                // v3.29.2：恢复模式下不再降并发——已证明降并发无疗效（读慢是查询本身慢，非源库过载），
                // 保持初始并发让任务持续推进，避免 1↔初始 反复震荡
                if (stuckRecoveryMode) {
                    log.debug("自适应并发保持[{}]: 当前={} (恢复模式, 慢读率={}%, 窗口={}批): 已验证降并发无疗效, 保持初始并发",
                            isLob ? "LOB" : "普通", current, (int) (ratio * 100), total);
                    return;
                }
                // v3.29.1：底部恢复后的缓解期（等于 10 个调整窗口），暂不降回，让恢复的并发稳定推进，
                // 避免「底部恢复→立刻降回→再等底部时间窗」的反复震荡（震荡会让刚释放并发的读批反复被取消）
                long graceEnd = lastRecoverTime + adjustIntervalMs * 10L;
                if (now < graceEnd) {
                    log.info("自适应并发缓解期[{}]: 当前={}, 慢读率={}% (窗口={}批): 底部恢复后宽限, 暂不降并发",
                            isLob ? "LOB" : "普通", current, (int) (ratio * 100), total);
                    return;
                }
                int reduced = Math.max(minPermits, current / 2);
                semaphore.setMaxPermits(reduced);
                bottomSinceMs = 0L;
                recoverStep = 2;
                log.info("自适应降并发[{}]: {}→{} (慢读率={}%, 窗口={}批): 源库负载高, 降低并发缓解压力",
                        isLob ? "LOB" : "普通", current, reduced, (int) (ratio * 100), total);
            } else {
                // 慢读率介于中间：维持现状；若持续位于最低并发且满慢读，触发底部恢复（v3.29）
                if (ratio > slowRatioThreshold) {
                    tryBottomRecover(now, ratio, total);
                } else {
                    bottomSinceMs = 0L;
                }
                log.debug("自适应并发维持[{}]: 当前={}, 慢读率={}%, 窗口={}批",
                        isLob ? "LOB" : "普通", current, (int) (ratio * 100), total);
            }
        }
    }

    /**
     * v3.28：自适应批次间隔跟踪器——根据源/目标库读/写批耗时动态调整批次间隔。
     *
     * 当读批或写批耗时超过阈值时，逐步增加批次间隔，给源/目标库更多喘息时间；
     * 当读写均快速时，逐步减少间隔到最小值，提升迁移速度。
     * 范围：[adaptiveIntervalMinMs, adaptiveIntervalMaxMs]。
     */
    static class AdaptiveBatchIntervalTracker {
        private final long minIntervalMs;
        private final long maxIntervalMs;
        private final long incrementMs;
        private final long slowThresholdMs;
        /** 当前间隔（volatile，各任务线程共享） */
        private volatile long currentIntervalMs;

        AdaptiveBatchIntervalTracker(long minIntervalMs, long maxIntervalMs,
                                     long incrementMs, long slowThresholdMs) {
            this.minIntervalMs = minIntervalMs;
            this.maxIntervalMs = maxIntervalMs;
            this.incrementMs = incrementMs;
            this.slowThresholdMs = slowThresholdMs;
            this.currentIntervalMs = minIntervalMs;
        }

        /** 报告一次读批耗时，返回调整后的当前间隔 */
        long reportBatch(long readElapsedMs, long writeElapsedMs) {
            boolean slow = (readElapsedMs > slowThresholdMs || writeElapsedMs > slowThresholdMs);
            if (slow) {
                // 慢 → 增加间隔
                long next = Math.min(maxIntervalMs, currentIntervalMs + incrementMs);
                if (next != currentIntervalMs) {
                    log.debug("自适应间隔升档: {}→{}ms (读{}ms/写{}ms, 慢阈值{}ms)",
                            currentIntervalMs, next, readElapsedMs, writeElapsedMs, slowThresholdMs);
                    currentIntervalMs = next;
                }
            } else {
                // 快 → 减少间隔
                long next = Math.max(minIntervalMs, currentIntervalMs - incrementMs);
                if (next != currentIntervalMs) {
                    log.debug("自适应间隔降档: {}→{}ms (读{}ms/写{}ms, 均快)",
                            currentIntervalMs, next, readElapsedMs, writeElapsedMs);
                    currentIntervalMs = next;
                }
            }
            return currentIntervalMs;
        }

        long getCurrentIntervalMs() {
            return currentIntervalMs;
        }
    }

    /** 全局自适应批次间隔跟踪器（v3.28），所有任务共享，反映整体库负载 */
    private AdaptiveBatchIntervalTracker adaptiveIntervalTracker;

    /** 任务配置是两次读取之间的最小等待时间。长间隔也需及时响应暂停或取消。 */
    private boolean awaitNextBatch(MigrationContext context, long adaptiveInterval) {
        long effectiveInterval = Math.max(context.getBatchIntervalMs(), adaptiveInterval);
        if (effectiveInterval <= 0) return !context.isCancelled();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveInterval);
        try {
            while (!context.isCancelled()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return true;
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, SOURCE_RATE_POLL_NANOS));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.info("批次间隔被中断: taskId={}", context.getTaskId());
        }
        return false;
    }

    private boolean isConnectionResetError(Throwable t) {
        while (t != null) {
            if (t instanceof javax.net.ssl.SSLException) return true;
            String m = t.getMessage();
            if (m != null && (m.contains("I/O error") || m.contains("Connection reset")
                    || m.contains("Broken pipe") || m.contains("connection is closed")
                    || m.contains("Connection is closed") || m.contains("socket write error"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 执行数据迁移（仅数据阶段，不含结构迁移）
     *
     * @param context 迁移上下文（已包含连接、元数据、配置等信息）
     * @throws RuntimeException 迁移失败（包装后的可读错误信息，供任务失败原因展示）
     */
    public void execute(MigrationContext context) {
        executionGate.assertOwnershipHeld();
        Long taskId = context.getTaskId();
        String srcTable = (context.getSrcSchema() != null ? context.getSrcSchema() + "." : "") + context.getSrcTable();
        String destTable = (context.getDestSchema() != null ? context.getDestSchema() + "." : "") + context.getDestTable();
        log.info("开始执行迁移任务: taskId={}, {} → {}", taskId, srcTable, destTable);

        context.setStartTime(System.currentTimeMillis());

        // v3.31：时间列游标前置探测——任务配置了实际时间边界且源为 Oracle/达梦时，探测时间列是否有索引。
        // 有索引才启用时间列游标（走索引范围扫描，避免数亿行大表 ROWID 全表扫描）；探测结果缓存于 context。
        boolean timeBoundaryConfigured = BatchReader.hasTimeBoundary(context);
        // 每次执行先清除运行时探测结果，避免复用 context 时把旧模式带入本次恢复。
        context.setTimeCursorIndexed(false);
        context.setTimeCursorIndexName(null);

        IdentityColumnSupport.Session identitySession = null;
        Throwable migrationFailure = null;
        boolean migrationSuccessful = false;
        boolean commitOutcomeUnknown = false;
        try {
            BatchReader.sourcePredicate(context);
            // 数据执行器只接受已验证的稳定游标。该检查位于身份列会话、源表 COUNT 和任何目标写入之前：
            // Oracle/达梦可用 ROWID；其他源库无主键时失败关闭，结构-only 流程不会进入本方法。
            BatchReader.requireStableDataCursor(context, null);
            // 与 BatchReader.isTimeCursorEligible 保持一致：并行提示下按 ROWID 排序，断点也按 ROWID 校验。
            if (timeCursorEnabled && timeBoundaryConfigured && parallelHint <= 0) {
                boolean isOra = context.getSrcDbType() != null
                        && ("ORACLE".equalsIgnoreCase(context.getSrcDbType()) || "DAMENG".equalsIgnoreCase(context.getSrcDbType()));
                if (isOra && context.getTimeField() != null && !context.getTimeField().isEmpty()) {
                    String idxName = probeTimeColumnIndexed(context);
                    context.setTimeCursorIndexed(idxName != null);
                    context.setTimeCursorIndexName(idxName);
                    log.info("时间列游标探测: taskId={}, timeField={}, 有索引={}, 索引={}", taskId,
                            context.getTimeField(), context.isTimeCursorIndexed(), idxName);
                }
            }
            CheckpointManager.CheckpointInfo checkpoint = checkpointManager.loadCheckpoint(taskId);
            if (checkpoint != null) {
                // 旧版 Oracle/达梦无主键 OFFSET 数字位点不能安全转换为 ROWID 后续传。
                BatchReader.requireStableDataCursor(context, checkpoint.getLastPkValue());
            }
            identitySession = IdentityColumnSupport.open(context.getTargetConnection(), context);
            // Step 1: 行数统计 —— 优先复用预统计服务已回写的 total_rows，
            // 避免对大表重复执行昂贵的 COUNT(*)（阿里手册：避免重复全表扫描）。
            // 预统计与任务 WHERE 条件一致，仅在值缺失/为 0 时现场统计兜底
            long totalRows = context.getTotalRows();
            // v3.19：按时间范围迁移时，预统计的 total_rows 是全表 COUNT，与窗口不符，
            // 必须现场按窗口 COUNT（countTotalRows 已附加时间条件），避免分母虚高。
            boolean timeWindowed = timeBoundaryConfigured;
            // v3.16：标识 totalRows 是否为「权威统计值」（非 0 复用，或现场 COUNT 执行成功，含返回 0）。
            // 供下方空表快路径判定：仅权威的 0 才可认定源表为空并直接完成；COUNT 失败降级
            // （totalRows=0）时权威不成立，仍须进入读批循环兜底，避免把「统计超时的未知表」误判为空表跳过。
            boolean totalRowsAuthoritative = false;
            if (totalRows > 0 && !timeWindowed) {
                log.info("复用预统计源表行数: taskId={}, 源表={}, totalRows={}", taskId, srcTable, totalRows);
                totalRowsAuthoritative = true;
            } else {
                try {
                    totalRows = batchReader.countTotalRows(context.getSourceConnection(), context);
                    // COUNT 执行成功（含返回 0），视为权威值
                    totalRowsAuthoritative = true;
                } catch (SQLException e) {
                    // v3.13：现场统计失败（如超大表 COUNT 超过 count-query-timeout-seconds）
                    // 不再阻断任务，降级 totalRows=0 继续迁移：分母随每批已迁移行数推进
                    // （见 Step 3 后段），保证前端不出现「x / 0 行」；完成时由收尾逻辑
                    // 目标表 COUNT 核对回填真实值。此前统计失败直接判任务失败，导致
                    // COUNT 超时的超大表永远无法迁移完成
                    log.warn("源表行数统计失败（降级继续，total_rows 将随迁移进度推进）: taskId={}, 源表={}, 原因={}",
                            taskId, srcTable, e.getMessage());
                    totalRows = 0;
                    // 降级场景：totalRows=0 不代表真空表，totalRowsAuthoritative 保持 false
                }
                context.setTotalRows(totalRows);
                log.info("源表 {} 总行数（现场统计）: {}", srcTable, totalRows);

                // v3.13：现场统计成功后立即回写 DB total_rows（条件更新：仅当 DB 值为空/0 时）。
                // 根因：预统计服务对大表 COUNT 受 60s 超时限制（RowCountPrefetchService），大表
                // 常统计失败导致 total_rows 保持 0；而进度接口的分母直接读 DB total_rows（分子
                // 由每批断点双写实时更新），执行中显示「x / 0 行」。现场统计超时更宽松
                // （count-query-timeout-seconds，默认 300s），成功后立即回写即可修复分母；
                // 条件更新保证不覆盖预统计已回写的值（两者均为真实 COUNT，任取其一均可）
                if (totalRows > 0) {
                    try {
                        taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                .eq(MigrationTask::getId, taskId)
                                .and(w -> w.isNull(MigrationTask::getTotalRows).or().eq(MigrationTask::getTotalRows, 0))
                                .set(MigrationTask::getTotalRows, totalRows));
                    } catch (Exception e) {
                        log.warn("执行开始回写 total_rows 失败（不影响迁移，进度分母可能仍为 0）: taskId={}", taskId, e);
                    }
                }
            }

            // Step 2: 检查断点位点（断点续传，支持服务重启后从 DB 恢复）
            Object lastPkValue = null;
            long startMigratedRows = 0;

            if (checkpoint != null) {
                Object restoredPk = checkpoint.getLastPkValue();
                boolean compositePk = context.getPrimaryKeyColumns() != null
                        && context.getPrimaryKeyColumns().size() > 1;
                // 复合主键断点格式校验：新格式为 '|' 分隔的各列值；旧版本断点仅存第一列值，
                // 段数与主键列数不符，无法用于元组游标，清除后从头迁移避免绑定参数不匹配报错。
                // v3.18：源库 Oracle/达梦改用 ROWID 物理游标（断点为单值 rowid，无 '|'），
                // 故该格式校验仅对非 Oracle 库（使用 '|' 分隔复合主键元组游标）生效，避免误判 rowid 为不兼容断点。
                String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
                boolean oracleCursor = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);
                if (oracleCursor && restoredPk instanceof String
                        && ((String) restoredPk).startsWith("TS|")) {
                    throw new CheckpointReconciliationRequiredException(
                            "检测到旧毫秒级时间游标断点（" + restoredPk + "）。该格式已丢失源时间值的"
                                    + "微秒/纳秒精度，无法证明续传或从头重放不会重复写入；已保留原断点并禁止自动重试，"
                                    + "请人工核对目标表后重建目标表或从备份恢复 [taskId=" + taskId + "]");
                }
                // 时间游标与 ROWID 游标使用不同排序，断点不能相互转换后继续：当前启用时间游标时，
                // 旧纯 ROWID 或损坏的 TS/TS2 必须重置；当前走 ROWID 时，旧 TS/TS2 也必须重置。
                // 处理：从当前数据范围起点重读；目标表已有数据时依赖 ignore_dup，否则失败关闭。
                boolean hasTimeCursorPrefix = restoredPk instanceof String
                        && (((String) restoredPk).startsWith("TS|") || ((String) restoredPk).startsWith("TS2|"));
                boolean incompatibleTimeCkpt = requiresTimeCursorCheckpointReset(restoredPk, srcDbType,
                        context.isTimeCursorIndexed(), context.getTimeCursorIndexName(), timeBoundaryConfigured);
                boolean incompatibleTimeCursorCkpt = incompatibleTimeCkpt && hasTimeCursorPrefix;
                boolean staleRowidCkpt = incompatibleTimeCkpt && !hasTimeCursorPrefix;
                if (staleRowidCkpt || incompatibleTimeCursorCkpt) {
                    if (!context.isIgnoreDup()) {
                        long destRows = countDestRows(context);
                        if (destRows > 0) {
                            throw new RuntimeException("检测到" + (incompatibleTimeCursorCkpt
                                    ? "不兼容的时间游标断点（" : "旧 ROWID 断点（")
                                    + restoredPk + "）与当前迁移游标模式不兼容，且目标表已有 " + destRows
                                    + " 行数据、ignore_dup=false，无法安全从头重迁："
                                    + "请先清空目标表数据或将任务改为忽略重复键后重试 [taskId=" + taskId + "]");
                        }
                    }
                    log.warn("检测到{}断点({})与当前迁移游标模式不兼容，清除断点后从当前数据范围起点重新读取: taskId={}",
                            incompatibleTimeCursorCkpt ? "不兼容的时间游标" : "旧 ROWID", restoredPk, taskId);
                    checkpointManager.clearCheckpoint(taskId);
                } else if (!oracleCursor && compositePk && restoredPk instanceof String
                        && com.sqlmanager.engine.migration.CheckpointManager.splitPkValues((String) restoredPk).length
                        != context.getPrimaryKeyColumns().size()) {
                    // 旧断点无法用于新元组游标；若目标表已有数据，从头重迁必然主键冲突，
                    // 直接报明确错误而非静默失败
                    long destRows = countDestRows(context);
                    if (destRows > 0) {
                        throw new RuntimeException("检测到旧版本断点（" + restoredPk + "）与复合主键游标不兼容，"
                                + "且目标表已有 " + destRows + " 行数据，无法安全续传："
                                + "请先清空目标表数据或将项目冲突策略改为重建表后重试 [taskId=" + taskId + "]");
                    }
                    log.warn("检测到不兼容的旧断点（复合主键段数不匹配）且目标表为空: taskId={}, lastPk={}, 清除断点并从头迁移",
                            taskId, restoredPk);
                    checkpointManager.clearCheckpoint(taskId);
                } else {
                    lastPkValue = restoredPk;
                    startMigratedRows = checkpoint.getMigratedRows();
                    // 断点续传一致性校验：目标表实际行数不得少于断点记录的已迁移行数。
                    // 若断点产生后目标表被 DROP 重建/清空（如改用覆盖建表后续传），
                    // 直接续传会使累计行数虚高并通过完成校验，造成目标表缺数据的假完成。
                    // A target count below the durable source checkpoint proves that the target
                    // can no longer account for every processed source row. ignore_dup does not
                    // make it safe to preserve the old cursor: doing so would permanently skip
                    // any deleted prefix. Fail closed and require reconciliation in both modes.
                    long destRows = countDestRows(context);
                    if (destRows < startMigratedRows) {
                        long gap = startMigratedRows - destRows;
                        throw new RuntimeException("断点与目标表行数不一致（断点="
                                + startMigratedRows + "，目标=" + destRows + "，差=" + gap
                                + "行），保留原游标无法补回缺口，已拒绝续传: taskId=" + taskId
                                + "；即使 ignore_dup=true 也必须先人工核对目标表，随后重建或从备份恢复");
                    }
                    context.setMigratedRows(startMigratedRows);
                    log.info("检测到断点位点: taskId={}, lastPk={}, 已迁移{}行, 从位点继续",
                            taskId, lastPkValue, startMigratedRows);
                }
            }

            // v3.16 空表快速完成（根因修复）：源表行数为「权威的 0」（真空表，非统计失败降级）
            // 且无断点可续传（startMigratedRows==0）时，源表确认无数据，直接跳过整段分批读写循环，
            // 交由收尾标记完成(3)。原实现虽在空批时 sourceExhausted 立即置位能 break，但空表的
            // readBatch SELECT（含复合主键 ORDER BY + ROWNUM 子查询）在源库高并发下仍可能因驱动
            // 网络等待长时间阻塞，worker 被拖住 → 任务「一直运行中/占用进程不结束」且 migrated=0、
            // total=0。此处用已成功的 COUNT 提前判定空表，免去下发这条可能阻塞的读批。
            if (totalRowsAuthoritative && totalRows == 0 && startMigratedRows == 0) {
                log.info("源表为空（权威统计 totalRows=0）且无断点可续传，跳过读批直接完成: taskId={}, 源表={}",
                        taskId, srcTable);
                context.setMigratedRows(0);
                log.info("迁移任务完成（空表）: taskId={}, 共迁移0行", taskId);
                migrationSuccessful = true;
                return;
            }

            // Step 3: 分批读取 → 转换 → 写入
            int batchNumber = 0;
            long accumulatedRows = startMigratedRows;
            boolean sourceFullyRead = false;
            // v3.15：读/写批次分离——读小批(readBatchSize 默认 1000)薄扫源库，聚合到写批阈值
            // (batchSize 默认 10000)再一次性批量写，兼顾源库低压力与目标库高吞吐/低提交频率
            List<Object[]> pendingRows = new ArrayList<>();
            long flushStartMs = 0L;

            // v3.13：统计失败降级场景下，分母至少不低于断点已迁移行数（否则断点续传
            // 大表在统计再次超时前仍显示「x / 0 行」）；同时立即回写 DB 供进度接口读分母
            if (totalRows <= 0 && startMigratedRows > 0) {
                totalRows = startMigratedRows;
                context.setTotalRows(totalRows);
                final long startSnapshot = startMigratedRows;
                try {
                    taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, taskId)
                            .and(w -> w.isNull(MigrationTask::getTotalRows)
                                    .or().lt(MigrationTask::getTotalRows, startSnapshot))
                            .set(MigrationTask::getTotalRows, startSnapshot));
                } catch (Exception e) {
                    log.warn("断点分母保底回写失败（不影响迁移）: taskId={}", taskId, e);
                }
                log.info("统计未成功，total_rows 降级为断点已迁移行数: taskId={}, totalRows={}", taskId, totalRows);
            }

            // v3.19 分片并行读：满足条件（数字单列主键大表 + tableShardParallel>=2）时走分片路径，
            // 否则回落到下方单线程主键游标循环（行为不变）
            if (tryShardParallel(context, totalRows, identitySession)) {
                migrationSuccessful = true;
                return;
            }

            while (!context.isCancelled()) {
                batchNumber++;
                context.setCurrentBatchNumber(batchNumber);

                // 3a. 读取一小批数据（v3.15: 读批次 readBatchSize 默认 1000，薄扫源库避免 ORA-01013）
                int readBatchSizeBefore = context.effectiveReadBatchSize();
                SourceConnectionHandle source = new SourceConnectionHandle(context.getSourceConnection(), true);
                BatchReader.BatchResult batchResult = readBatchWithRetry(
                        batchReader, source, context, lastPkValue, false, 0, 0);
                if (batchResult == null) break;
                long readElapsedMs = source.readElapsedMs;

                List<Object[]> rows = batchResult.getRows();
                boolean sourceExhausted = !batchResult.isHasMore();

                // v3.27：自适应读批大小调整——根据实际读批耗时动态升降档
                if (context.isAdaptiveReadBatchEnabled() && !rows.isEmpty()) {
                    adaptReadBatchSize(context, rows.size(), readElapsedMs, readBatchSizeBefore);
                }
                // v3.27：自适应并发控制——报告读批耗时，触发信号量调整
                if (rows.isEmpty()) {
                    // 空批不算读批耗时（源已读尽，等待写批冲刷）
                } else if (adaptiveConcurrencyEnabled) {
                    AdaptiveConcurrencyTracker tracker = context.isLobTable() ? lobConcurrencyTracker : normalConcurrencyTracker;
                    if (tracker != null) {
                        tracker.reportReadTime(readElapsedMs);
                    }
                }

                if (rows.isEmpty()) {
                    // 读批为空：源无可读，交由下方写批冲刷 + 空批结束判定
                    sourceExhausted = true;
                } else {
                    // 3b. 逐行类型转换（v3.15：转换逻辑不变，仅写批粒度改为聚合）
                    try {
                        for (int i = 0; i < rows.size(); i++) {
                            rows.set(i, dataConverter.convertRow(rows.get(i), context));
                        }
                    } catch (Exception e) {
                        throw new RuntimeException("数据转换失败 [第" + batchNumber + "批, 源表" + srcTable + "]: " + e.getMessage(), e);
                    }
                    // 记录本读批末行主键作为写批游标（写批 flush 时随 checkpoint 持久化）
                    lastPkValue = batchResult.getLastPkValue();
                    if (pendingRows.isEmpty()) {
                        flushStartMs = System.currentTimeMillis();
                    }
                    pendingRows.addAll(rows);
                }
                if (sourceExhausted) {
                    sourceFullyRead = true;
                }

                // 3c. 聚合写批判定：读小批累积到写批阈值或源已读尽，一次性批量写（v3.15）
                // LOB locator 必须随本批立即写入，不能用升档后的下一批大小判断是否刷新。
                boolean shouldFlush = !pendingRows.isEmpty()
                        && (context.isLobTable() || pendingRows.size() >= context.effectiveWriteBatchSize() || sourceExhausted);
                // 调节写批和间隔时只统计目标写入、重试与提交，避免将聚合期间的主动限速当成慢写。
                long writeElapsedMs = 0L;
                if (shouldFlush) {
                    // 3c-1. 聚合批量写入目标端（单次写入 writeBatchSize 行，兼顾目标库吞吐与低提交频率）
                    int writeBatchRows = pendingRows.size();
                    long nextMigratedRows = accumulatedRows + writeBatchRows;
                    String batchTag = "批次" + batchNumber;
                    checkpointManager.markCommitPending(taskId, nextMigratedRows, batchTag);
                    try {
                        // v3.25：写批 I/O/SSL 连接重置自动重试（runWrite 内部完成 writeBatch + commit，
                        // 重置类异常重开目标连接重写同批；业务类异常原样抛出保持既有失败信息）
                        long writeStarted = System.nanoTime();
                        writeBatchWithRetry(context, pendingRows, batchTag);
                        writeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - writeStarted);
                    } catch (SQLException e) {
                        if (!(e instanceof CommitOutcomeUnknownException)) {
                            try {
                                checkpointManager.clearCommitPendingAfterKnownRollback(taskId);
                            } catch (CommitOutcomeUnknownException markerFailure) {
                                markerFailure.addSuppressed(e);
                                throw markerFailure;
                            }
                        }
                        String failureStage = e instanceof CommitOutcomeUnknownException
                                ? "批次提交结果未知" : "批次写入失败";
                        throw new RuntimeException(failureStage + ": taskId=" + taskId
                                + ", batch=" + batchNumber + ", 错误: " + e.getMessage(), e);
                    }

                    // 3d. 更新位点和进度（以聚合写批为粒度）
                    accumulatedRows = nextMigratedRows;
                    context.setMigratedRows(accumulatedRows);
                    checkpointManager.completeCommittedBatch(taskId, lastPkValue, accumulatedRows);

                    // v3.13：统计失败降级场景下，分母随每批已迁移行数推进（保证分母 >= 分子，
                    // 前端不出现「x / 0 行」）；回写 DB 条件更新（仅当 DB 值 < 累计行数时写），
                    // 与每批断点双写频率一致，开销可接受。统计成功场景 accumulated 不会超过
                    // totalRows（完整性校验已保障），此分支天然不触发
                    if (accumulatedRows > totalRows) {
                        totalRows = accumulatedRows;
                        context.setTotalRows(totalRows);
                        final long accumulatedSnapshot = accumulatedRows; // lambda 引用需 final 快照
                        try {
                            taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                                    .eq(MigrationTask::getId, taskId)
                                    .and(w -> w.isNull(MigrationTask::getTotalRows)
                                            .or().lt(MigrationTask::getTotalRows, accumulatedSnapshot))
                                    .set(MigrationTask::getTotalRows, accumulatedSnapshot));
                        } catch (Exception e) {
                            log.warn("进度分母推进回写失败（不影响迁移）: taskId={}", taskId, e);
                        }
                    }

                    // 前端速率和日志仍使用从首批进入缓冲到断点完成的实际耗时。
                    long batchElapsed = System.currentTimeMillis() - flushStartMs;
                    context.setLastBatchRows(writeBatchRows);
                    context.setLastBatchMs(Math.max(batchElapsed, 1));

                    // v3.28：自适应写批大小调整——根据实际写批耗时动态升降档
                    if (context.isAdaptiveWriteBatchEnabled() && !context.isLobTable()) {
                        adaptWriteBatchSize(context, writeBatchRows, writeElapsedMs);
                    }

                    log.debug("写入批次 {} 完成: 写入{}行, 累计{}/{}行 ({})",
                            batchNumber, writeBatchRows, accumulatedRows, totalRows,
                            String.format("%.1f%%", context.getProgressPercent()));

                    // 周期性 INFO 进度摘要（结构化日志：taskId/表/批次/累计行数/耗时/速率），
                    // 保证数小时长任务在日志中可追踪进度（阿里手册：关键路径记录耗时）
                    if (batchNumber % PROGRESS_LOG_BATCH_INTERVAL == 0) {
                        log.info("迁移进度: taskId={}, 表={}, 批次={}, 累计{}/{}行 ({}), 本批耗时{}ms, 平均速率{}行/s",
                                taskId, srcTable, batchNumber, accumulatedRows, totalRows,
                                String.format("%.2f%%", context.getProgressPercent()),
                                batchElapsed, String.format("%.0f", context.getSpeed()));
                    }

                    // 清空聚合缓冲，进入下一个读批
                    pendingRows.clear();
                }

                // v3.18 进度逐读批可见：migrated 展示为「已 flush + 已读未写」，避免大表/慢读表因
                // 写批聚合（batchSize 10000）期间可能长期显示 0。仅影响前端进度展示；
                // DB 断点仍按写批提交（checkpoint 用 accumulatedRows），恢复/一致性不受影响；
                // 源读尽时最后一次 flush 会把它覆盖为真实累计值（=total），完成校验不受干扰。
                context.setMigratedRows(accumulatedRows + pendingRows.size());

                // 3f. 仅在还要读取下一批（包括满批后的探空）时等待。
                if (sourceExhausted || context.isCancelled()) break;
                long adaptiveInterval = adaptiveIntervalEnabled && adaptiveIntervalTracker != null
                        ? adaptiveIntervalTracker.reportBatch(readElapsedMs, writeElapsedMs) : 0L;
                if (!awaitNextBatch(context, adaptiveInterval)) break;
            }

            // Step 4: 收尾
            if (context.isCancelled()) {
                log.info("迁移任务被取消: taskId={}, 已完成{}行, 位点已持久化", taskId, context.getMigratedRows());
            } else {
                // 行数统计可能失败并把 totalRows 随已提交行数向上推进，因此 totalRows==accumulatedRows
                // 不能证明源端已读尽。只有观察到 readBatch 返回 hasMore=false（或空批）才允许完成；
                // 读闸/批间休眠被线程中断但任务未进入取消态时必须失败关闭。
                if (!sourceFullyRead) {
                    throw new RuntimeException("迁移未观察到源游标耗尽，已拒绝标记为完成: taskId="
                            + taskId + ", 表=" + srcTable + ", 已提交 " + accumulatedRows
                            + " 行；线程中断或读取提前退出后请从持久断点继续");
                }
                // 完成前完整性校验：非空表的已迁移行数必须达到总行数，否则判定为失败
                // （覆盖 hasMore=false 提前退出、批次间隔被中断等异常路径）
                if (totalRows > 0 && accumulatedRows < totalRows) {
                    // v3.13：快照可能过期——total_rows 是执行开始的 COUNT 快照，活跃业务表
                    // 在迁移期间可能删除行（快照 262 → 实时 260）。游标正常结束（hasMore=false）
                    // 但 migrated < 快照时，重新 COUNT 实时行数核对：实时行数 == 已迁移行数说明
                    // 数据已全部迁移（源表删行导致快照偏差），更新 total_rows 后正常完成；
                    // 否则仍是真实的数据不完整（游标跳行/提前终止），拒绝标记为已完成
                    long liveRows;
                    try {
                        liveRows = batchReader.countTotalRows(context.getSourceConnection(), context);
                    } catch (SQLException ce) {
                        throw new RuntimeException("迁移数据不完整: taskId=" + taskId
                                + ", 表=" + srcTable + ", 已迁移 " + accumulatedRows
                                + " 行, 源表总行数 " + totalRows + " 行，且实时行数复核失败: " + ce.getMessage(), ce);
                    }
                    if (liveRows == accumulatedRows) {
                        log.info("源表迁移期间行数变化（快照 {} -> 实时 {}），与已迁移行数一致，更新 total_rows 后完成",
                                totalRows, liveRows);
                        totalRows = liveRows;
                        context.setTotalRows(totalRows);
                    } else {
                        throw new RuntimeException("迁移数据不完整: taskId=" + taskId
                                + ", 表=" + srcTable + ", 已迁移 " + accumulatedRows
                                + " 行, 源表总行数 " + totalRows + " 行（实时 " + liveRows + " 行），拒绝标记为已完成");
                    }
                }
                // 最终位点由控制器在身份列收尾、后置索引及完成状态均成功后统一清除。
                log.info("迁移任务完成: taskId={}, 共迁移{}行", taskId, context.getMigratedRows());
                migrationSuccessful = true;
            }

        } catch (Error e) {
            migrationFailure = e;
            throw e;
        } catch (RuntimeException e) {
            // 已经是包装过的异常，直接向上抛
            log.error("迁移任务执行失败: taskId={}", taskId, e);
            migrationFailure = e;
            commitOutcomeUnknown = containsCommitOutcomeUnknown(e);
            throw e;
        } catch (Exception e) {
            log.error("迁移任务执行失败: taskId={}", taskId, e);
            RuntimeException wrapped = new RuntimeException(
                    "迁移执行失败 [" + srcTable + " → " + destTable + "]: " + e.getMessage(), e);
            migrationFailure = wrapped;
            commitOutcomeUnknown = containsCommitOutcomeUnknown(e);
            throw wrapped;
        } finally {
            try {
                if (identitySession != null && !commitOutcomeUnknown) {
                    try {
                        identitySession.finish(context.getTargetConnection(), context,
                                migrationSuccessful);
                    } catch (SQLException e) {
                        if (migrationFailure != null && !containsCommitOutcomeUnknown(e)) {
                            migrationFailure.addSuppressed(e);
                        } else {
                            throw new RuntimeException("自增列会话收尾失败 [" + destTable + "]: " + e.getMessage(), e);
                        }
                    }
                }
            } finally {
                if (commitOutcomeUnknown) {
                    // An ambiguous commit must be followed by no SQL at all, including
                    // IDENTITY_INSERT/sequence maintenance. Dispose the session so the
                    // outer cleanup cannot roll back or accidentally replay it.
                    try {
                        context.getTargetConnection().close();
                    } catch (SQLException closeFailure) {
                        if (migrationFailure != null) {
                            migrationFailure.addSuppressed(closeFailure);
                        }
                    }
                }
            }
        }
    }

    private static boolean containsCommitOutcomeUnknown(Throwable error) {
        return findCommitOutcomeUnknown(error) != null;
    }

    private static CommitOutcomeUnknownException findCommitOutcomeUnknown(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof CommitOutcomeUnknownException) {
                return (CommitOutcomeUnknownException) current;
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * 查询目标表当前行数（用于不兼容断点/断点一致性场景下的安全校验）
     *
     * @param context 迁移上下文（目标连接、schema、表名）
     * @return 目标表行数
     * @throws IllegalStateException 表不存在、权限不足、超时或查询未返回结果时失败关闭；
     *                               调用方必须保留原断点，不能把未知状态当作空表
     */
    private long countDestRows(MigrationContext context) {
        String destTable = com.sqlmanager.common.util.SqlDialectUtil.quoteTableName(
                context.getDestSchema(), context.getDestTable(), context.getDestDbType());
        try (java.sql.Statement stmt = context.getTargetConnection().createStatement();
             java.sql.ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + destTable)) {
            if (rs.next()) {
                return rs.getLong(1);
            }
            throw new SQLException("COUNT 查询未返回结果");
        } catch (Exception e) {
            throw new IllegalStateException("无法确认目标表当前行数，已保留原断点并拒绝恢复: table="
                    + destTable + ", 原因=" + e.getMessage(), e);
        }
    }

    /**
     * 判断 Oracle/达梦任务的持久断点是否与当前时间范围模式兼容。
     * 仅在实际启用时间游标时接受有效 TS2。使用 ROWID 时即使有时间边界也只能续传 ROWID。
     * 模式切换后必须从头读取，不能把时间排序位点与 ROWID 排序位点相互转换后继续。
     */
    static boolean requiresTimeCursorCheckpointReset(Object checkpoint, String sourceDbType,
                                                     boolean timeCursorIndexed, String timeCursorIndexName,
                                                     boolean timeBoundaryConfigured) {
        if (!(checkpoint instanceof String)) {
            return false;
        }
        boolean oracleFamily = "ORACLE".equalsIgnoreCase(sourceDbType) || "DAMENG".equalsIgnoreCase(sourceDbType);
        if (!oracleFamily) {
            return false;
        }
        String value = (String) checkpoint;
        boolean timeCursorCheckpoint = value.startsWith("TS|") || value.startsWith("TS2|");
        boolean useTimeCursor = timeBoundaryConfigured && timeCursorIndexed && timeCursorIndexName != null;
        return useTimeCursor
                ? !BatchReader.isValidTimeCursorFormat(value)
                : timeCursorCheckpoint;
    }
}
