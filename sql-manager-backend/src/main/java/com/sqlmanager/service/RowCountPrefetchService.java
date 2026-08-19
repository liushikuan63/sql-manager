package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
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
 * 1. COUNT(*) 对源库（尤其是 Oracle 大表）开销不小，严格控制为 2 个并发，
 *    避免一键执行数百张表时对源库形成 COUNT 风暴。
 * 2. 队列满时直接丢弃（DiscardPolicy）：预统计仅影响进度展示，
 *    worker 开始执行后仍会以实时统计值兜底，不丢失任何功能。
 * 3. 回写采用条件更新（仅当 total_rows 仍为空/0 时写入），避免覆盖 worker 的实时统计值。
 * 4. 统计失败静默降级（仅记 WARN），绝不影响迁移主流程。
 */
@Slf4j
@Service
public class RowCountPrefetchService {

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private DataSourceMapper dataSourceMapper;

    private final ThreadPoolExecutor rowCountExecutor = new ThreadPoolExecutor(
            2, 2, 60L, TimeUnit.SECONDS,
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

    /**
     * 异步预统计指定任务的源表总行数
     *
     * 仅在 totalRows 尚未统计（null 或 0）且涉及数据迁移（migrateMode=2/3）时执行；
     * 重复调用安全（已有统计值时直接返回）。
     */
    public void ensureTotalRowsAsync(Long taskId) {
        try {
            rowCountExecutor.execute(() -> countAndStore(taskId));
        } catch (Exception e) {
            log.warn("提交预统计任务失败（不影响迁移）: taskId={}", taskId);
        }
    }

    private void countAndStore(Long taskId) {
        MigrationTask t = taskMapper.selectById(taskId);
        if (t == null) return;
        if (t.getTotalRows() != null && t.getTotalRows() > 0) return; // 已有统计值
        Integer mode = t.getMigrateMode() != null ? t.getMigrateMode() : 3;
        if (mode == 1) return; // 仅结构迁移不涉及数据行数

        MigrationProject project = projectMapper.selectById(t.getProjectId());
        if (project == null) return;
        DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
        if (srcDs == null) return;

        String fullTable = (t.getSrcSchema() != null ? t.getSrcSchema() + "." : "") + t.getSrcTable();
        try (Connection conn = JdbcUtil.getConnection(srcDs);
             Statement stmt = conn.createStatement()) {
            // 预统计仅服务于进度展示：限制单次 COUNT 最长 60 秒，避免 Oracle 超大表
            // 的分钟级统计占住仅有的 2 个统计线程、阻塞后续大量任务的预统计
            try {
                stmt.setQueryTimeout(60);
            } catch (Exception ignore) {
                // 部分驱动不支持查询超时，忽略
            }
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ");
            sql.append(SqlDialectUtil.quoteTableName(t.getSrcSchema(), t.getSrcTable(), srcDs.getDbType()));
            if (t.getWhereCondition() != null && !t.getWhereCondition().isEmpty()) {
                sql.append(" WHERE ").append(t.getWhereCondition());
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
