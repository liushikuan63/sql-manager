package com.sqlmanager.engine.migration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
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

    /** 游标分批读取语句超时（秒），可通过 application.yml 的 migration.read-query-timeout-seconds 覆盖 */
    @Value("${migration.read-query-timeout-seconds:600}")
    private int readQueryTimeoutSeconds;

    /** 批量写入语句超时（秒），可通过 application.yml 的 migration.write-query-timeout-seconds 覆盖 */
    @Value("${migration.write-query-timeout-seconds:600}")
    private int writeQueryTimeoutSeconds;

    /** 行数统计语句超时（秒），可通过 application.yml 的 migration.count-query-timeout-seconds 覆盖 */
    @Value("${migration.count-query-timeout-seconds:300}")
    private int countQueryTimeoutSeconds;

    /** 周期性 INFO 进度日志的批次间隔（每 N 批输出一次摘要，避免逐批刷屏） */
    private static final int PROGRESS_LOG_BATCH_INTERVAL = 50;

    /**
     * 初始化：将外部化超时配置注入到非 Spring 管理的 BatchReader/BatchWriter 实例。
     * 这些类保持无框架依赖以便单元测试，配置通过 setter 由容器装配。
     */
    @PostConstruct
    public void init() {
        batchReader.setQueryTimeoutSeconds(readQueryTimeoutSeconds);
        batchReader.setCountTimeoutSeconds(countQueryTimeoutSeconds);
        batchWriter.setQueryTimeoutSeconds(writeQueryTimeoutSeconds);
        log.info("迁移引擎超时配置: 读={}s, 写={}s, 统计={}s",
                readQueryTimeoutSeconds, writeQueryTimeoutSeconds, countQueryTimeoutSeconds);
    }

    /**
     * 执行数据迁移（仅数据阶段，不含结构迁移）
     *
     * @param context 迁移上下文（已包含连接、元数据、配置等信息）
     * @throws RuntimeException 迁移失败（包装后的可读错误信息，供任务失败原因展示）
     */
    public void execute(MigrationContext context) {
        Long taskId = context.getTaskId();
        String srcTable = (context.getSrcSchema() != null ? context.getSrcSchema() + "." : "") + context.getSrcTable();
        String destTable = (context.getDestSchema() != null ? context.getDestSchema() + "." : "") + context.getDestTable();
        log.info("开始执行迁移任务: taskId={}, {} → {}", taskId, srcTable, destTable);

        context.setStartTime(System.currentTimeMillis());

        try {
            // Step 1: 行数统计 —— 优先复用预统计服务已回写的 total_rows，
            // 避免对大表重复执行昂贵的 COUNT(*)（阿里手册：避免重复全表扫描）。
            // 预统计与任务 WHERE 条件一致，仅在值缺失/为 0 时现场统计兜底
            long totalRows = context.getTotalRows();
            if (totalRows > 0) {
                log.info("复用预统计源表行数: taskId={}, 源表={}, totalRows={}", taskId, srcTable, totalRows);
            } else {
                try {
                    totalRows = batchReader.countTotalRows(context.getSourceConnection(), context);
                } catch (SQLException e) {
                    throw new RuntimeException("源表行数统计失败 [" + srcTable + "]: " + e.getMessage(), e);
                }
                context.setTotalRows(totalRows);
                log.info("源表 {} 总行数（现场统计）: {}", srcTable, totalRows);
            }

            // Step 2: 检查断点位点（断点续传，支持服务重启后从 DB 恢复）
            Object lastPkValue = null;
            long startMigratedRows = 0;

            CheckpointManager.CheckpointInfo checkpoint = checkpointManager.loadCheckpoint(taskId);
            if (checkpoint != null) {
                Object restoredPk = checkpoint.getLastPkValue();
                boolean compositePk = context.getPrimaryKeyColumns() != null
                        && context.getPrimaryKeyColumns().size() > 1;
                // 复合主键断点格式校验：新格式为 '|' 分隔的各列值；旧版本断点仅存第一列值，
                // 段数与主键列数不符，无法用于元组游标，清除后从头迁移避免绑定参数不匹配报错
                boolean incompatibleCheckpoint = compositePk && restoredPk instanceof String
                        && ((String) restoredPk).split("\\|", -1).length != context.getPrimaryKeyColumns().size();
                if (incompatibleCheckpoint) {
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
                    // 直接续传会使累计行数虚高并通过完成校验，造成目标表缺数据的假完成
                    long destRows = countDestRows(context);
                    if (destRows >= 0 && destRows < startMigratedRows) {
                        throw new RuntimeException("断点与目标表数据不一致：断点记录已迁移 " + startMigratedRows
                                + " 行，但目标表仅有 " + destRows + " 行（目标表可能已被删除重建或清空），"
                                + "无法安全续传：请改用覆盖建表策略后重试，或清空目标表数据后清除任务断点再执行"
                                + " [taskId=" + taskId + "]");
                    }
                    context.setMigratedRows(startMigratedRows);
                    log.info("检测到断点位点: taskId={}, lastPk={}, 已迁移{}行, 从位点继续",
                            taskId, lastPkValue, startMigratedRows);
                }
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
                    // 空批只在"源表本身为空"或"已迁移行数已达总行数"时才是正常结束；
                    // 否则说明源表读取提前终止（如游标跳行/连接异常），必须判定为失败，
                    // 避免数据不完整却被标记为"已完成"
                    if (totalRows == 0 || accumulatedRows >= totalRows) {
                        log.info("无更多数据可读，迁移完成");
                        break;
                    }
                    throw new RuntimeException("源表读取提前终止，数据迁移不完整: taskId=" + taskId
                            + ", 表=" + srcTable + ", 已迁移 " + accumulatedRows
                            + " 行, 源表总行数 " + totalRows + " 行");
                }

                long batchStartMs = System.currentTimeMillis();

                // 3b. 逐行类型转换
                try {
                    for (int i = 0; i < rows.size(); i++) {
                        rows.set(i, dataConverter.convertRow(rows.get(i), context));
                    }
                } catch (Exception e) {
                    throw new RuntimeException("数据转换失败 [第" + batchNumber + "批, 源表" + srcTable + "]: " + e.getMessage(), e);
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

                // 周期性 INFO 进度摘要（结构化日志：taskId/表/批次/累计行数/耗时/速率），
                // 保证数小时长任务在日志中可追踪进度（阿里手册：关键路径记录耗时）
                if (batchNumber % PROGRESS_LOG_BATCH_INTERVAL == 0) {
                    log.info("迁移进度: taskId={}, 表={}, 批次={}, 累计{}/{}行 ({}), 本批耗时{}ms, 平均速率{}行/s",
                            taskId, srcTable, batchNumber, accumulatedRows, totalRows,
                            String.format("%.2f%%", context.getProgressPercent()),
                            batchElapsed, String.format("%.0f", context.getSpeed()));
                }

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
                // 完成前完整性校验：非空表的已迁移行数必须达到总行数，否则判定为失败
                // （覆盖 hasMore=false 提前退出、批次间隔被中断等异常路径）
                if (totalRows > 0 && accumulatedRows < totalRows) {
                    throw new RuntimeException("迁移数据不完整: taskId=" + taskId
                            + ", 表=" + srcTable + ", 已迁移 " + accumulatedRows
                            + " 行, 源表总行数 " + totalRows + " 行，拒绝标记为已完成");
                }
                // 迁移成功完成，清除位点
                checkpointManager.clearCheckpoint(taskId);
                log.info("迁移任务完成: taskId={}, 共迁移{}行", taskId, context.getMigratedRows());
            }

        } catch (RuntimeException e) {
            // 已经是包装过的异常，直接向上抛
            log.error("迁移任务执行失败: taskId={}", taskId, e);
            throw e;
        } catch (Exception e) {
            log.error("迁移任务执行失败: taskId={}", taskId, e);
            throw new RuntimeException("迁移执行失败 [" + srcTable + " → " + destTable + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 查询目标表当前行数（用于不兼容断点/断点一致性场景下的安全校验）
     *
     * @param context 迁移上下文（目标连接、schema、表名）
     * @return 目标表行数；表不存在或查询失败时返回 -1（由调用方按安全策略处理）
     */
    private long countDestRows(MigrationContext context) {
        String destTable = com.sqlmanager.common.util.SqlDialectUtil.quoteTableName(
                context.getDestSchema(), context.getDestTable(), context.getDestDbType());
        try (java.sql.Statement stmt = context.getTargetConnection().createStatement();
             java.sql.ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + destTable)) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        } catch (Exception e) {
            log.warn("目标表行数查询失败（表可能不存在）: {}", e.getMessage());
        }
        return -1;
    }
}
