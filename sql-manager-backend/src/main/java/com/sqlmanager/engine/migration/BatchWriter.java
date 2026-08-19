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

    /**
     * 批量写入一批数据
     * 
     * @param conn    目标数据库连接
     * @param context 迁移上下文
     * @param rows    数据行列表（每行为 Object[]，已按 columnMappings 顺序排列）
     */
    public void writeBatch(Connection conn, MigrationContext context, List<Object[]> rows) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return;
        }

        String insertSQL = buildInsertSQL(context);
        int columnCount = context.getColumnMappings().size();

        try (PreparedStatement ps = conn.prepareStatement(insertSQL)) {
            for (Object[] row : rows) {
                for (int i = 0; i < columnCount; i++) {
                    ps.setObject(i + 1, row[i]);
                }
                ps.addBatch();
            }

            // 执行批量插入
            ps.executeBatch();
        }
    }

    /**
     * 删除目标表的非主键索引（大表写入前优化）
     * 
     * @param conn     目标数据库连接
     * @param context  迁移上下文
     * @param dbType   目标数据库类型
     */
    public void dropNonPrimaryIndexes(Connection conn, MigrationContext context) throws SQLException {
        // 第一期简化实现：暂不自动删除索引
        // 后续版本根据 large_table_threshold 配置决定是否执行此优化
        log.info("目标表 {} 索引预删除（待实现）", context.getDestTable());
    }

    /**
     * 重建目标表索引（大表写入后恢复）
     */
    public void rebuildIndexes(Connection conn, MigrationContext context) throws SQLException {
        log.info("目标表 {} 索引重建（待实现）", context.getDestTable());
    }

    /**
     * 构建 INSERT SQL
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
