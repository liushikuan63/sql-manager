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
 * Oracle/达梦方言注意：ROWNUM 在 ORDER BY 之前生效，若直接在同一层
 * WHERE 中混用 ROWNUM 与 ORDER BY，会先截取任意子集再排序，导致主键游标
 * 跳行（丢数据），必须用子查询先排序再截行。
 * 
 * 无主键降级策略：
 * 当表没有主键时，退化为 OFFSET 偏移分页（Oracle/达梦用 ROWNUM 包裹），
 * 游标位点复用 lastPkValue 字段存放已读偏移量，保证不重复、不遗漏。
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
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        String sql = buildReadSQL(context, lastPkValue);
        List<Object[]> rows = new ArrayList<>();
        Object newLastPk = null;

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            // 设置参数（仅主键游标模式需要绑定参数；无主键时 lastPkValue 存放偏移量，已内联到 SQL）
            if (hasPk && lastPkValue != null) {
                bindCursorParams(ps, lastPkValue);
            }
            ps.setFetchSize(context.getBatchSize());

            try (ResultSet rs = ps.executeQuery()) {
                int columnCount = context.getColumnMappings().size();
                long offset = parseOffset(lastPkValue);

                while (rs.next()) {
                    Object[] row = new Object[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        row[i] = rs.getObject(i + 1);
                    }
                    rows.add(row);

                    if (hasPk) {
                        // 记录最后一行的主键值作为新的游标位点（复合主键记录全部主键列值）
                        List<String> pkCols = context.getPrimaryKeyColumns();
                        if (pkCols.size() == 1) {
                            newLastPk = rs.getObject(pkCols.get(0));
                        } else {
                            Object[] pkVals = new Object[pkCols.size()];
                            for (int p = 0; p < pkCols.size(); p++) {
                                pkVals[p] = rs.getObject(pkCols.get(p));
                            }
                            newLastPk = pkVals;
                        }
                    } else {
                        // 无主键降级：新游标 = 已读偏移量
                        newLastPk = offset + rows.size();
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
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        boolean isOracleFamily = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);

        // 无主键降级：OFFSET 偏移分页（游标位点复用 lastPkValue 存放已读行数）
        if (!hasPk) {
            return buildOffsetReadSQL(context, lastPkValue, isOracleFamily);
        }

        // 选择需要的列（按 columnMappings 顺序）
        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);
        List<String> pkCols = context.getPrimaryKeyColumns();

        // WHERE 条件
        List<String> conditions = new ArrayList<>();

        // 主键游标条件：复合主键使用元组比较 (pk1,pk2,...) > (?,?,...)，
        // 仅用第一列比较会跳过第一列值相同的行，导致丢数据
        if (lastPkValue != null) {
            if (pkCols.size() == 1) {
                conditions.add(quoteIdentifier(pkCols.get(0), context.getSrcDbType()) + " > ?");
            } else {
                List<String> colParts = new ArrayList<>();
                List<String> paramParts = new ArrayList<>();
                for (String pk : pkCols) {
                    colParts.add(quoteIdentifier(pk, context.getSrcDbType()));
                    paramParts.add("?");
                }
                conditions.add("(" + String.join(", ", colParts) + ") > ("
                        + String.join(", ", paramParts) + ")");
            }
        }

        // 用户自定义过滤条件
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            conditions.add("(" + context.getWhereCondition() + ")");
        }

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(columnList);
        inner.append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        if (!conditions.isEmpty()) {
            inner.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        // ORDER BY 全部主键列（保证分页的稳定性与游标语义一致）
        inner.append(" ORDER BY ");
        List<String> orderParts = new ArrayList<>();
        for (String pk : pkCols) {
            orderParts.add(quoteIdentifier(pk, context.getSrcDbType()));
        }
        inner.append(String.join(", ", orderParts));

        if (isOracleFamily && context.getBatchSize() > 0) {
            // Oracle/达梦：ROWNUM 在 ORDER BY 之前生效，必须先用子查询排序，
            // 再在外层用 ROWNUM 截行，否则截取的是任意子集，主键游标会跳行丢数据
            return "SELECT " + columnList + " FROM (" + inner + ") WHERE ROWNUM <= " + context.getBatchSize();
        }

        // MySQL / PostgreSQL 等：标准 LIMIT 子句
        return inner + SqlDialectUtil.buildLimitClause(context.getSrcDbType(), context.getBatchSize());
    }

    /**
     * 无主键表的降级读取：OFFSET 偏移分页，避免每批重复从头读取
     * （游标位点复用 lastPkValue 字段存放已读行数）
     */
    private String buildOffsetReadSQL(MigrationContext context, Object lastPkValue, boolean isOracleFamily) {
        long offset = parseOffset(lastPkValue);
        int limit = Math.max(context.getBatchSize(), 1);

        List<String> columns = new ArrayList<>();
        for (MigrationContext.ColumnMapping mapping : context.getColumnMappings()) {
            columns.add(quoteIdentifier(mapping.getSrcColumnName(), context.getSrcDbType()));
        }
        String columnList = String.join(", ", columns);

        StringBuilder inner = new StringBuilder("SELECT ");
        inner.append(columnList);
        inner.append(" FROM ").append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));
        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            inner.append(" WHERE ").append(context.getWhereCondition());
        }

        if (isOracleFamily) {
            // Oracle/达梦无 OFFSET 语法（12c 以下），用 ROWNUM 双层包裹实现偏移分页
            return "SELECT " + columnList + " FROM (SELECT oracle_pg_.*, ROWNUM rn__ FROM ("
                    + inner + ") oracle_pg_ WHERE ROWNUM <= " + (offset + limit) + ") WHERE rn__ > " + offset;
        }
        // MySQL / PostgreSQL 等标准偏移分页
        return inner + " LIMIT " + limit + " OFFSET " + offset;
    }

    /**
     * 绑定主键游标参数：单主键 1 个参数；复合主键按列顺序绑定多个参数
     */
    private void bindCursorParams(PreparedStatement ps, Object lastPkValue) throws SQLException {
        Object[] values;
        if (lastPkValue instanceof Object[]) {
            values = (Object[]) lastPkValue;
        } else if (lastPkValue instanceof String) {
            // 断点恢复场景：复合主键序列化为逗号分隔字符串，数字段还原为 Long 避免隐式转换问题
            String[] parts = ((String) lastPkValue).split("\\|", -1);
            values = new Object[parts.length];
            for (int i = 0; i < parts.length; i++) {
                values[i] = restoreScalar(parts[i]);
            }
        } else {
            values = new Object[] { lastPkValue };
        }
        for (int i = 0; i < values.length; i++) {
            ps.setObject(i + 1, values[i]);
        }
    }

    /**
     * 还原序列化后的标量主键值：纯数字还原为 Long，其余保持字符串
     */
    private Object restoreScalar(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /**
     * 解析无主键降级游标（已读偏移量）；兼容断点恢复场景下的字符串形式
     */
    private long parseOffset(Object lastPkValue) {
        if (lastPkValue instanceof Number) {
            return ((Number) lastPkValue).longValue();
        }
        if (lastPkValue instanceof String) {
            try {
                return Long.parseLong((String) lastPkValue);
            } catch (NumberFormatException ignored) {
                // 非数字位点无法恢复偏移，安全起见从头读取
                return 0L;
            }
        }
        return 0L;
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
