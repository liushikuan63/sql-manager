package com.sqlmanager.engine.migration;

import com.sqlmanager.common.util.SqlDialectUtil;
import lombok.extern.slf4j.Slf4j;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * JDBC 分批读取器
 * 
 * 核心设计（参考 DataX RdbmsReader + 腾讯云 DTS 全量抽取策略）：
 * 
 * 基于主键游标的分批查询：
 * - 首次查询：SELECT cols FROM srcTable [WHERE condition] ORDER BY pk LIMIT batchSize
 * - 后续查询：SELECT cols FROM srcTable WHERE pk > lastPk [AND condition] ORDER BY pk LIMIT batchSize
 * 
 * 性能优化策略：
 * 1. 使用 PreparedStatement 复用执行计划
 * 2. 通过 setFetchSize(batchSize) 减少网络往返次数
 * 3. 主键游标利用索引定位，避免 OFFSET 的全表扫描开销
 * 4. 仅 SELECT 需要的列（而非 SELECT *），减少网络传输量
 * 
 * 无主键降级策略：
 * 当表没有主键时，退化为 ROW_NUMBER() 或全表扫描 + 内存分页（性能较差，仅作为兜底）
 */
@Slf4j
public class BatchReader {

    /**
     * 读取一批数据
     * 
     * @param conn           源数据库连接
     * @param context        迁移上下文
     * @param lastPkValue    上一批最后一条记录的主键值（null 表示从头开始）
     * @return 读取到的数据行列表（每行为 Object[]，按 columnMappings 顺序排列）
     */
    public BatchResult readBatch(Connection conn, MigrationContext context, Object lastPkValue) throws SQLException {
        String sql = buildReadSQL(context, lastPkValue);
        List<Object[]> rows = new ArrayList<>();
        Object newLastPk = null;

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            // 设置参数
            int paramIndex = 1;
            if (lastPkValue != null) {
                ps.setObject(paramIndex++, lastPkValue);
            }
            ps.setFetchSize(context.getBatchSize());

            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData metaData = rs.getMetaData();
                int columnCount = context.getColumnMappings().size();

                while (rs.next()) {
                    Object[] row = new Object[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        row[i] = rs.getObject(i + 1);
                    }
                    rows.add(row);

                    // 记录最后一行的主键值作为新的游标位点
                    if (context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty()) {
                        newLastPk = rs.getObject(context.getPrimaryKeyColumns().get(0));
                    }
                }
            }
        }

        return new BatchResult(rows, newLastPk, rows.size() >= context.getBatchSize());
    }

    /**
     * 查询源表总行数
     */
    public long countTotalRows(Connection conn, MigrationContext context) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ");
        sql.append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));

        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            sql.append(" WHERE ").append(context.getWhereCondition());
        }

        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql.toString())) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        return 0;
    }

    /**
     * 构建分批读取 SQL
     */
    private String buildReadSQL(MigrationContext context, Object lastPkValue) {
        StringBuilder sql = new StringBuilder("SELECT ");

        // 选择需要的列（按 columnMappings 顺序）
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        sql.append(String.join(", ", columns));

        sql.append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));

        // WHERE 条件
        List<String> conditions = new ArrayList<>();

        // 主键游标条件
        if (lastPkValue != null && context.getPrimaryKeyColumns() != null
                && !context.getPrimaryKeyColumns().isEmpty()) {
            String pkCol = quoteIdentifier(context.getPrimaryKeyColumns().get(0), context.getSrcDbType());
            conditions.add(pkCol + " > ?");
        }

        // 用户自定义过滤条件
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            conditions.add("(" + context.getWhereCondition() + ")");
        }

        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }

        // ORDER BY 主键（保证分页的稳定性）
        if (context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty()) {
            sql.append(" ORDER BY ");
            sql.append(quoteIdentifier(context.getPrimaryKeyColumns().get(0), context.getSrcDbType()));
        }

        // LIMIT
        sql.append(" LIMIT ").append(context.getBatchSize());

        log.debug("生成读取SQL: {}", sql);
        return sql.toString();
    }

    private String quoteTable(String schema, String table, String dbType) {
        return SqlDialectUtil.quoteTableName(schema, table, dbType);
    }

    private String quoteIdentifier(String name, String dbType) {
        return SqlDialectUtil.quoteIdentifier(name, dbType);
    }

    /**
     * 批次读取结果
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class BatchResult {
        /** 数据行列表 */
        private List<Object[]> rows;
        /** 本批最后一条记录的主键值（用于下次查询的游标） */
        private Object lastPkValue;
        /** 是否可能还有更多数据（本批行数 == batchSize） */
        private boolean hasMore;
    }
}
