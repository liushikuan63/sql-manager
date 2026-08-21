package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * JDBC 批量写入器
 * 
 * 性能优化策略（参考腾讯云 DTS + DataX Writer）：
 * 
 * 1. JDBC Batch Insert：
 *    - 使用 PreparedStatement.addBatch() + executeBatch()
 *    - 一次网络往返写入多条记录，大幅减少网络开销
 *    - MySQL 需要开启 rewriteBatchedStatements=true 才能真正批量
 * 
 * 2. 索引预删除策略（大表优化）：
 *    - 写入前 DROP 目标表的非主键索引 → 避免每行 INSERT 都触发索引维护
 *    - 写入完成后 REBUILD 索引
 *    - 参考：腾讯云 DTS 全量迁移的 "先删索引-批量写入-重建索引" 策略
 *    - 对于小表（行数 < large_table_threshold），跳过此优化
 * 
 * 3. 事务控制：
 *    - 每 batch 一次 commit（而非每行 commit）
 *    - 避免事务日志过度膨胀
 *    - 如果某批失败，整批回滚，不会部分写入
 * 
 * 4. 写入模式：
 *    - INSERT INTO（默认）
 *    - 可选：REPLACE INTO / INSERT IGNORE（处理目标端已有数据的情况）
 */
@Slf4j
public class BatchWriter {

    /** 批量写入语句超时（秒，默认 600）：防止目标库异常时写入无限阻塞；由 MigrationExecutor 注入配置 */
    private int queryTimeoutSeconds = 600;

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = Math.max(queryTimeoutSeconds, 1);
    }

    /**
     * 为语句设置查询超时（阿里手册：数据库操作必须设置超时）；
     * 部分驱动不支持 setQueryTimeout，静默忽略不阻断主流程
     */
    private void applyQueryTimeout(java.sql.Statement stmt) {
        try {
            stmt.setQueryTimeout(queryTimeoutSeconds);
        } catch (Exception ignore) {
            log.debug("当前驱动不支持 setQueryTimeout，跳过: {}", ignore.getMessage());
        }
    }

    /**
     * 批量写入一批数据
     * 
     * @param conn    目标数据库连接
     * @param context 迁移上下文
     * @param rows    数据行列表（每行为 Object[]，已按 columnMappings 顺序排列）
     * @throws SQLException 目标库写入失败（批量异常时附加首批失败行索引，便于定位脏数据）
     */
    public void writeBatch(Connection conn, MigrationContext context, List<Object[]> rows) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return;
        }

        String insertSQL = buildInsertSQL(context);
        int columnCount = context.getColumnMappings().size();

        try (PreparedStatement ps = conn.prepareStatement(insertSQL)) {
            applyQueryTimeout(ps);
            for (Object[] row : rows) {
                for (int i = 0; i < columnCount; i++) {
                    ps.setObject(i + 1, row[i]);
                }
                ps.addBatch();
            }

            // 执行批量插入：不逐行 commit（事务由 executor 控制，每批一个事务）
            ps.executeBatch();
        } catch (java.sql.BatchUpdateException bue) {
            // 批量更新异常：updateCounts 中第一个 EXECUTE_FAILED 的位置即失败行，
            // 附加行号与 SQLState 便于定位主键冲突/类型错误等脏数据
            int failedRow = -1;
            int[] counts = bue.getUpdateCounts();
            if (counts != null) {
                for (int i = 0; i < counts.length; i++) {
                    if (counts[i] == java.sql.Statement.EXECUTE_FAILED) {
                        failedRow = i;
                        break;
                    }
                }
            }
            log.error("批量写入失败: taskId={}, 表={}, 本批{}行, 首个失败行(0-based)={}, SQLState={}",
                    context.getTaskId(), context.getDestTable(), rows.size(), failedRow, bue.getSQLState());
            throw bue;
        }
    }

    /**
     * 删除目标表的非主键索引（大表写入前优化，当前为占位实现）
     * 
     * @param conn     目标数据库连接
     * @param context  迁移上下文
     * @param dbType   目标数据库类型
     * @throws SQLException 索引删除失败
     */
    public void dropNonPrimaryIndexes(Connection conn, MigrationContext context) throws SQLException {
        // 第一期简化实现：暂不自动删除索引
        // 后续版本根据 large_table_threshold 配置决定是否执行此优化
        log.info("目标表 {} 索引预删除（待实现）", context.getDestTable());
    }

    /**
     * 重建目标表索引（大表写入后恢复，当前为占位实现）
     *
     * @param conn    目标数据库连接
     * @param context 迁移上下文
     * @throws SQLException 索引重建失败
     */
    public void rebuildIndexes(Connection conn, MigrationContext context) throws SQLException {
        log.info("目标表 {} 索引重建（待实现）", context.getDestTable());
    }

    /**
     * 构建 INSERT SQL（列名按 columnMappings 顺序，占位符数量与映射列数一致）
     *
     * @param context 迁移上下文（目标表名、schema、列映射、目标方言）
     * @return INSERT INTO ... VALUES (?, ...) 语句
     */
    private String buildInsertSQL(MigrationContext context) {
        StringBuilder sql = new StringBuilder("INSERT INTO ");

        // 目标表名
        sql.append(quoteTable(context.getDestSchema(), context.getDestTable(), context.getDestDbType()));
        sql.append(" (");

        // 列名列表
        List<String> columns = new java.util.ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getDestColumnName(), context.getDestDbType()));
        }
        sql.append(String.join(", ", columns));

        // VALUES 占位符
        sql.append(") VALUES (");
        for (int i = 0; i < context.getColumnMappings().size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append("?");
        }
        sql.append(")");

        log.debug("生成写入SQL: {}", sql);
        return sql.toString();
    }

    private String quoteTable(String schema, String table, String dbType) {
        return SqlDialectUtil.quoteTableName(schema, table, dbType);
    }

    private String quoteIdentifier(String name, String dbType) {
        return SqlDialectUtil.quoteIdentifier(name, dbType);
    }
}
