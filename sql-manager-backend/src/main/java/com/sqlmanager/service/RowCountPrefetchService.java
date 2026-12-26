package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.migration.BatchReader;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.engine.validation.ValidationScopeException;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 源表总行数预统计服务
 *
 * 背景：totalRows 原本只有 worker 真正开始执行迁移时才会统计，导致排队中/待执行
 * 任务的进度列缺少真实总量，无法显示实际进度。本服务在任务提交时（及启动恢复后）
 * 异步预统计源表行数并回写 total_rows，让任务未开始执行即可看到真实进度分母。
 *
 * 设计要点：
 * 1. COUNT(*) 对源库（尤其是 Oracle 大表）开销不小，严格控制并发度避免
 *    COUNT 风暴。v3.6 起并发度改为 application.yml 可配（migration.prefetch-pool-size，
 *    默认 4）：提升到 4 可加速 total_rows 回填（小表优先排序更准确、待执行任务
 *    更早展示真实进度分母）；单次 COUNT 限 60 秒 + 队列丢弃策略保证不失控，
 *    源库告警增多时可回退 2。
 * 2. 队列满时直接丢弃（DiscardPolicy）：预统计仅影响进度展示，
 *    worker 开始执行后仍会以实时统计值兜底，不丢失任何功能。
 * 3. 回写采用条件更新（仅当 total_rows 仍为空/0 时写入），避免覆盖 worker 的实时统计值。
 * 4. 统计失败静默降级（仅记 WARN），绝不影响迁移主流程。
 */
@Slf4j
@Service
public class RowCountPrefetchService {

    @Autowired
    private com.sqlmanager.config.RuntimeExecutionGate executionGate;

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private JdbcConnectionFactory jdbcConnectionFactory;

    /**
     * 预统计并发度（COUNT 线程数），application.yml migration.prefetch-pool-size 可配，默认 8。
     * v3.25：由 4 调高至 8——批量 500+ 任务集中启动时，4 并发 COUNT 回填过慢，
     * 排序前等待（sort-key-prefetch-timeout-ms）内仅能回填少数小表，其余任务退化为
     * 按任务 id 排序导致小表优先失效（大表先占 worker）。8 并发仍受源读限流约束，
     * 不至于 COUNT 风暴。
     */
    @Value("${migration.prefetch-pool-size:8}")
    private int prefetchPoolSize;

    /** 预统计线程池（@PostConstruct 中按配置创建，队列 2000 + 丢弃策略） */
    private ThreadPoolExecutor rowCountExecutor;

    @PostConstruct
    public void initRowCountExecutor() {
        rowCountExecutor = new ThreadPoolExecutor(
                prefetchPoolSize, prefetchPoolSize, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(2000),
                new ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "row-count-worker-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.DiscardPolicy()
        );
        log.info("预统计线程池已创建: 并发={}, 队列=2000, 拒绝策略=DiscardPolicy", prefetchPoolSize);
    }

    /**
     * 异步预统计指定任务的源表总行数
     *
     * 仅在 totalRows 尚未统计（null 或 0）且涉及数据迁移（migrateMode=2/3）时执行；
     * 重复调用安全（已有统计值时直接返回）。
     */
    public void ensureTotalRowsAsync(Long taskId) {
        executionGate.assertReady();
        try {
            rowCountExecutor.execute(() -> countAndStore(taskId));
        } catch (Exception e) {
            log.warn("提交预统计任务失败（不影响迁移）: taskId={}", taskId);
        }
    }

    /**
     * v3.11：集中提交排序前的批量同步预统计（有限等待）
     *
     * 背景：新建任务首次 execute-all/batch-action 时预统计尚未回填，若直接按
     * total_rows 排序，全部任务落入 null/0 兜底组退化为按任务 id 排序，
     * 小表优先（v3.5）语义失效。此方法在排序前批量提交 COUNT 并有限等待：
     * 小表 COUNT 秒级完成即可拿到真实行数参与排序；超时未完成的大表按 null/0
     * 兜底排后（与既有兜底策略一致），不影响迁移正确性。
     *
     * @param taskIds   待预统计的任务 id 列表
     * @param timeoutMs 最长等待时间（毫秒），超时未完成的任务按兜底规则处理
     */
    public void prefetchAndWait(List<Long> taskIds, long timeoutMs) {
        executionGate.assertReady();
        if (taskIds == null || taskIds.isEmpty()) {
            return;
        }
        long begin = System.currentTimeMillis();
        CountDownLatch latch = new CountDownLatch(taskIds.size());
        for (Long taskId : taskIds) {
            try {
                rowCountExecutor.execute(() -> {
                    try {
                        countAndStore(taskId);
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (Exception e) {
                // 池满丢弃：该任务按 null/0 兜底排后，与既有 DiscardPolicy 语义一致
                latch.countDown();
            }
        }
        try {
            boolean finished = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            log.info("排序前同步预统计: 提交 {} 个, {} 内完成={}, 耗时 {}ms",
                    taskIds.size(), timeoutMs + "ms", finished, System.currentTimeMillis() - begin);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("排序前预统计等待被中断，按现有 total_rows 继续排序");
        }
    }

    private void countAndStore(Long taskId) {
        executionGate.assertOwnershipHeld();
        MigrationTask t = taskMapper.selectById(taskId);
        if (t == null) return;
        if (t.getTotalRows() != null && t.getTotalRows() > 0) return; // 已有统计值
        Integer mode = t.getMigrateMode() != null ? t.getMigrateMode() : 3;
        if (mode == 1) return; // 仅结构迁移不涉及数据行数

        MigrationProject project = projectMapper.selectById(t.getProjectId());
        if (project == null) return;
        DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
        if (srcDs == null) return;

        String predicate;
        try {
            predicate = ValidationQueryScope.sourcePredicate(t, srcDs.getDbType());
        } catch (ValidationScopeException unsupported) {
            log.warn("预统计已跳过：源端过滤范围不受支持: taskId={}", taskId);
            return;
        }
        String fullTable = (t.getSrcSchema() != null ? t.getSrcSchema() + "." : "") + t.getSrcTable();
        try (Connection conn = jdbcConnectionFactory.getConnection(srcDs);
             Statement stmt = conn.createStatement()) {
            // 预统计仅服务于进度展示：限制单次 COUNT 最长 60 秒，避免 Oracle 超大表
            // 的分钟级统计占住仅有的 2 个统计线程、阻塞后续大量任务的预统计
            try {
                stmt.setQueryTimeout(60);
            } catch (Exception ignore) {
                // 部分驱动不支持查询超时，忽略
            }
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ");
            sql.append(BatchReader.quoteSourceTable(t.getSrcSchema(), t.getSrcTable(), srcDs.getDbType()));
            if (!predicate.isEmpty()) {
                sql.append(" WHERE ").append(predicate);
            }
            try (ResultSet rs = stmt.executeQuery(sql.toString())) {
                if (rs.next()) {
                    long count = rs.getLong(1);
                    taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, taskId)
                            .and(w -> w.isNull(MigrationTask::getTotalRows).or().eq(MigrationTask::getTotalRows, 0))
                            .set(MigrationTask::getTotalRows, count));
                    log.info("预统计源表行数完成: taskId={}, 源表={}, totalRows={}", taskId, fullTable, count);
                }
            }
        } catch (Exception e) {
            // 仅影响进度展示，不打断主流程；worker 执行时会重新统计
            log.warn("预统计源表行数失败（不影响迁移）: taskId={}, 源表={}, 原因={}", taskId, fullTable, e.getMessage());
        }
    }
}
