package com.sqlmanager.engine.migration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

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
 *       v.   Thread.sleep(batchIntervalMs) → 批次间隔，降低库压力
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
    private CheckpointManager checkpointManager;

    private final BatchReader batchReader = new BatchReader();
    private final BatchWriter batchWriter = new BatchWriter();
    private final DataConverter dataConverter = new DataConverter();

    /**
     * 执行数据迁移（仅数据阶段，不含结构迁移）
     *
     * @param context 迁移上下文（已包含连接、元数据、配置等信息）
     */
    public void execute(MigrationContext context) {
        Long taskId = context.getTaskId();
        log.info("开始执行迁移任务: taskId={}, {} → {}", taskId, context.getSrcTable(), context.getDestTable());

        context.setStartTime(System.currentTimeMillis());

        try {
            // Step 1: 查询源表总行数
            long totalRows = batchReader.countTotalRows(context.getSourceConnection(), context);
            context.setTotalRows(totalRows);
            log.info("源表 {} 总行数: {}", context.getSrcTable(), totalRows);

            // Step 2: 检查断点位点（断点续传，支持服务重启后从 DB 恢复）
            Object lastPkValue = null;
            long startMigratedRows = 0;

            CheckpointManager.CheckpointInfo checkpoint = checkpointManager.loadCheckpoint(taskId);
            if (checkpoint != null) {
                lastPkValue = checkpoint.getLastPkValue();
                startMigratedRows = checkpoint.getMigratedRows();
                context.setMigratedRows(startMigratedRows);
                log.info("检测到断点位点: taskId={}, lastPk={}, 已迁移{}行, 从位点继续",
                        taskId, lastPkValue, startMigratedRows);
            }

            // Step 3: 分批读取 → 转换 → 写入
            int batchNumber = 0;
            long accumulatedRows = startMigratedRows;

            while (!context.isCancelled()) {
                batchNumber++;
                context.setCurrentBatchNumber(batchNumber);

                // 3a. 读取一批数据
                BatchReader.BatchResult batchResult = batchReader.readBatch(
                        context.getSourceConnection(), context, lastPkValue);

                List<Object[]> rows = batchResult.getRows();
                if (rows.isEmpty()) {
                    log.info("无更多数据可读，迁移完成");
                    break;
                }

                long batchStartMs = System.currentTimeMillis();

                // 3b. 逐行类型转换
                for (int i = 0; i < rows.size(); i++) {
                    rows.set(i, dataConverter.convertRow(rows.get(i), context));
                }

                // 3c. 批量写入目标端
                try {
                    batchWriter.writeBatch(context.getTargetConnection(), context, rows);
                    // 提交事务（每 batch 一次 commit，避免事务日志膨胀）
                    context.getTargetConnection().commit();
                } catch (SQLException e) {
                    // 回滚本批事务
                    try {
                        context.getTargetConnection().rollback();
                    } catch (SQLException rollbackEx) {
                        log.error("回滚失败: taskId={}, batch={}", taskId, batchNumber, rollbackEx);
                    }
                    throw new RuntimeException("批次写入失败: taskId=" + taskId
                            + ", batch=" + batchNumber + ", 错误: " + e.getMessage(), e);
                }

                // 3d. 更新位点和进度
                lastPkValue = batchResult.getLastPkValue();
                accumulatedRows += rows.size();
                context.setMigratedRows(accumulatedRows);

                // 记录本批统计（供前端计算实时速率）
                long batchElapsed = System.currentTimeMillis() - batchStartMs;
                context.setLastBatchRows(rows.size());
                context.setLastBatchMs(Math.max(batchElapsed, 1));

                // 3e. 保存位点（内存 + DB 双写，保证断点续传）
                checkpointManager.saveCheckpoint(taskId, lastPkValue, accumulatedRows);

                log.debug("批次 {} 完成: 写入{}行, 累计{}/{}行 ({})",
                        batchNumber, rows.size(), accumulatedRows, totalRows,
                        String.format("%.1f%%", context.getProgressPercent()));

                // 3f. 批次间隔（降低对源/目标库的压力）
                if (context.getBatchIntervalMs() > 0 && batchResult.isHasMore()) {
                    try {
                        Thread.sleep(context.getBatchIntervalMs());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.info("批次间隔被中断: taskId={}", taskId);
                        break;
                    }
                }

                // 判断是否还有更多数据
                if (!batchResult.isHasMore()) {
                    break;
                }
            }

            // Step 4: 收尾
            if (context.isCancelled()) {
                log.info("迁移任务被取消: taskId={}, 已完成{}行, 位点已持久化", taskId, context.getMigratedRows());
            } else {
                // 迁移成功完成，清除位点
                checkpointManager.clearCheckpoint(taskId);
                log.info("迁移任务完成: taskId={}, 共迁移{}行", taskId, context.getMigratedRows());
            }

        } catch (Exception e) {
            log.error("迁移任务执行失败: taskId={}", taskId, e);
            throw new RuntimeException("迁移执行失败: " + e.getMessage(), e);
        }
    }
}
