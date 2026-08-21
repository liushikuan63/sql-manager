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

    /** 游标分批读取语句超时（秒，默认 600）：防止源库异常时查询无限阻塞；由 MigrationExecutor 注入配置 */
    private int queryTimeoutSeconds = 600;

    /** 行数统计语句超时（秒，默认 300）：COUNT(*) 在大表上可能耗时数分钟，给足宽限但封顶 */
    private int countTimeoutSeconds = 300;

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = Math.max(queryTimeoutSeconds, 1);
    }

    public void setCountTimeoutSeconds(int countTimeoutSeconds) {
        this.countTimeoutSeconds = Math.max(countTimeoutSeconds, 1);
    }

    /**
     * 为语句设置查询超时（阿里手册：数据库查询必须设置超时）；
     * 部分驱动不支持 setQueryTimeout，静默忽略不阻断主流程
     */
    private void applyQueryTimeout(Statement stmt, int seconds) {
        try {
            stmt.setQueryTimeout(seconds);
        } catch (Exception ignore) {
            log.debug("当前驱动不支持 setQueryTimeout，跳过: {}", ignore.getMessage());
        }
    }

    /**
     * 读取一批数据
     * 
     * @param conn           源数据库连接
     * @param context        迁移上下文
     * @param lastPkValue    上一批最后一条记录的主键值（null 表示从头开始；无主键时为已读偏移量）
     * @return 读取到的数据行列表（每行为 Object[]，按 columnMappings 顺序排列）
     * @throws SQLException 源库查询失败或游标超时
     */
    public BatchResult readBatch(Connection conn, MigrationContext context, Object lastPkValue) throws SQLException {
        boolean hasPk = context.getPrimaryKeyColumns() != null && !context.getPrimaryKeyColumns().isEmpty();
        String sql = buildReadSQL(context, lastPkValue);
        List<Object[]> rows = new ArrayList<>();
        Object newLastPk = null;

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            // 设置参数（仅主键游标模式需要绑定参数；无主键时 lastPkValue 存放偏移量，已内联到 SQL）
            if (hasPk && lastPkValue != null) {
                bindCursorParams(ps, lastPkValue, context);
            }
            applyQueryTimeout(ps, queryTimeoutSeconds);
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
     * 查询源表总行数（用于任务执行前/完整性校验时获取进度分母）
     *
     * @param conn    源数据库连接
     * @param context 迁移上下文（含表名、WHERE 过滤条件）
     * @return 源表行数（COUNT 查询失败时向上抛出，不返回伪值）
     * @throws SQLException 源库统计查询失败或超时
     */
    public long countTotalRows(Connection conn, MigrationContext context) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ");
        sql.append(quoteTable(context.getSrcSchema(), context.getSrcTable(), context.getSrcDbType()));

        if (context.getWhereCondition() != null && !context.getWhereCondition().isEmpty()) {
            sql.append(" WHERE ").append(context.getWhereCondition());
        }

        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql.toString())) {
            applyQueryTimeout(stmt, countTimeoutSeconds);
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        return 0;
    }

    /**
     * 构建分批读取 SQL（主键游标模式）
     *
     * 算法要点（参考 DataX RdbmsReader 分块策略）：
     * 1. 首次（lastPkValue=null）不带游标条件，后续批次附加 WHERE 游标条件；
     * 2. 单主键：pk > ?；复合主键：元组比较或 OR 级联展开（见下方分支注释）；
     * 3. ORDER BY 全部主键列，保证分页稳定、游标语义一致；
     * 4. Oracle/达梦必须子查询先 ORDER BY 再 ROWNUM 截行（ROWNUM 先于 ORDER BY 生效）。
     *
     * @param context     迁移上下文
     * @param lastPkValue 上一批位点（null 表示首批）
     * @return 可直接执行的分批查询 SQL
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

        // 主键游标条件：复合主键不能仅用第一列比较（会跳过同值行丢数据）。
        // Oracle/达梦不支持行构造器元组比较 (a,b) > (?,?)（ORA-01796），
        // 需展开为 OR 级联式：(pk1>?) OR (pk1=? AND pk2>?) OR ...
        // 参数绑定顺序与 pkCols 列序一致（每列参数按序重复出现）；
        // MySQL/PostgreSQL 等支持元组比较的库仍用简洁形式
        if (lastPkValue != null) {
            if (pkCols.size() == 1) {
                conditions.add(quoteIdentifier(pkCols.get(0), context.getSrcDbType()) + " > ?");
            } else if (isOracleFamily) {
                List<String> terms = new ArrayList<>();
                for (int i = 0; i < pkCols.size(); i++) {
                    List<String> parts = new ArrayList<>();
                    for (int j = 0; j < i; j++) {
                        parts.add(quoteIdentifier(pkCols.get(j), context.getSrcDbType()) + " = ?");
                    }
                    parts.add(quoteIdentifier(pkCols.get(i), context.getSrcDbType()) + " > ?");
                    terms.add("(" + String.join(" AND ", parts) + ")");
                }
                conditions.add("(" + String.join(" OR ", terms) + ")");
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
     *
     * 取舍说明：OFFSET 方案在超大偏移时性能线性劣化（DataX 对无主键表同样如此），
     * 但能保证不重复、不遗漏，是正确性优先的保守选择；
     * 对无主键大表建议用户在源库建好主键/索引后再迁移。
     *
     * @param context      迁移上下文
     * @param lastPkValue  已读偏移量（null/非数字视为 0）
     * @param isOracleFamily 是否为 Oracle/达梦方言（需 ROWNUM 双层包裹实现偏移）
     * @return 偏移分页 SQL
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
     * 绑定主键游标参数：单主键 1 个参数；复合主键按列顺序绑定多个参数。
     * Oracle/达梦分支下复合主键游标条件展开为 OR 级联式，
     * 参数占位符为 N*(N+1)/2 个，需按 (pk1) (pk1,pk2) ... 顺序重复展开绑定
     *
     * @param ps          已生成游标 SQL 的 PreparedStatement
     * @param lastPkValue 位点值（Object[] 或序列化字符串）
     * @param context     迁移上下文
     * @throws SQLException 参数绑定失败
     */
    private void bindCursorParams(PreparedStatement ps, Object lastPkValue, MigrationContext context) throws SQLException {
        Object[] values;
        if (lastPkValue instanceof Object[]) {
            values = (Object[]) lastPkValue;
        } else if (lastPkValue instanceof String) {
            // 断点恢复场景：复合主键序列化为 '|' 分隔字符串。
            // 必须按各主键列的 JDBC 类型还原，不能一概按“纯数字→Long”处理：
            // 日期型主键列还原为字符串会导致 Oracle 将 VARCHAR 与 DATE 比较触发
            // ORA-01861（文字与格式字符串不匹配），数字列还原为字符串则触发隐式转换失效索引
            String[] parts = ((String) lastPkValue).split("\\|", -1);
            values = new Object[parts.length];
            for (int i = 0; i < parts.length; i++) {
                values[i] = restoreTypedValue(parts[i], lookupPkJdbcType(context, i));
            }
        } else {
            values = new Object[] { lastPkValue };
        }

        // Oracle/达梦复合主键：与 buildReadSQL 的 OR 级联展开保持同序
        String srcDbType = context.getSrcDbType() != null ? context.getSrcDbType().toUpperCase() : "";
        boolean isOracleFamily = "ORACLE".equals(srcDbType) || "DAMENG".equals(srcDbType);
        int pkColCount = context.getPrimaryKeyColumns() != null ? context.getPrimaryKeyColumns().size() : 0;
        if (isOracleFamily && values.length > 1 && values.length == pkColCount) {
            int idx = 1;
            for (int i = 0; i < values.length; i++) {
                for (int j = 0; j <= i; j++) {
                    ps.setObject(idx++, values[j]);
                }
            }
            return;
        }

        for (int i = 0; i < values.length; i++) {
            ps.setObject(i + 1, values[i]);
        }
    }

    /**
     * 按源表元数据查询第 i 个主键列的 JDBC 类型码（用于断点字符串的类型感知还原）。
     * 找不到列定义时返回 Types.OTHER，由 restoreTypedValue 回退到字符串/数字启发式。
     *
     * @param context 迁移上下文（含源表元数据与主键列名列表）
     * @param index   主键列下标
     * @return JDBC 类型码（java.sql.Types）
     */
    private int lookupPkJdbcType(MigrationContext context, int index) {
        try {
            List<String> pkCols = context.getPrimaryKeyColumns();
            if (pkCols == null || index >= pkCols.size() || context.getSourceTableMeta() == null
                    || context.getSourceTableMeta().getColumns() == null) {
                return java.sql.Types.OTHER;
            }
            String target = pkCols.get(index);
            for (com.sqlmanager.engine.metadata.model.ColumnMeta col : context.getSourceTableMeta().getColumns()) {
                if (col.getColumnName() != null && col.getColumnName().equalsIgnoreCase(target)
                        && col.getJdbcType() != null) {
                    return col.getJdbcType();
                }
            }
        } catch (Exception e) {
            log.debug("主键列类型查找失败，回退启发式还原: {}", e.getMessage());
        }
        return java.sql.Types.OTHER;
    }

    /**
     * 类型感知的断点标量还原：
     * - 日期/时间类列：解析回 java.sql.Timestamp（兼容 Timestamp.toString 的 .0 毫秒格式）；
     * - 整数类列：还原为 Long；定点/浮点类列：还原为 BigDecimal；
     * - 布尔类列：还原为 Boolean；其他：保持字符串（由驱动/数据库决定，比错误转换安全）。
     * 解析失败一律回退原字符串，保证不因还原逻辑二次破坏位点。
     *
     * @param value    序列化片段（空串表示原值为 null）
     * @param jdbcType 该主键列的 JDBC 类型码
     * @return 还原后的 Java 对象
     */
    private Object restoreTypedValue(String value, int jdbcType) {
        if (value == null || value.isEmpty()) {
            return null; // 序列化时空值以空串存储，还原为 null 保持语义一致
        }
        switch (jdbcType) {
            case java.sql.Types.DATE:
            case java.sql.Types.TIME:
            case java.sql.Types.TIMESTAMP:
            case java.sql.Types.TIMESTAMP_WITH_TIMEZONE:
                return restoreTimestamp(value);
            case java.sql.Types.TINYINT:
            case java.sql.Types.SMALLINT:
            case java.sql.Types.INTEGER:
            case java.sql.Types.BIGINT:
                try {
                    return Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return value;
                }
            case java.sql.Types.NUMERIC:
            case java.sql.Types.DECIMAL:
            case java.sql.Types.FLOAT:
            case java.sql.Types.DOUBLE:
            case java.sql.Types.REAL:
                try {
                    return new java.math.BigDecimal(value);
                } catch (NumberFormatException e) {
                    return value;
                }
            case java.sql.Types.BOOLEAN:
            case java.sql.Types.BIT:
                return Boolean.parseBoolean(value);
            default:
                // 未知类型：沿用启发式（纯数字→Long，其余字符串），与历史行为兼容
                return restoreScalar(value);
        }
    }

    /**
     * 将日期型主键列的断点片段解析回 java.sql.Timestamp。
     * 兼容格式：Timestamp.toString 输出（yyyy-MM-dd HH:mm:ss[.f...]）、
     * 无毫秒格式、纯日期格式；全部失败时回退原字符串。
     *
     * @param value 日期字符串
     * @return java.sql.Timestamp 或原字符串（解析失败）
     */
    private Object restoreTimestamp(String value) {
        String v = value.trim();
        try {
            return java.sql.Timestamp.valueOf(v); // 标准格式 yyyy-MM-dd HH:mm:ss[.fffffffff]
        } catch (IllegalArgumentException ignore) {
            // 继续尝试变体格式
        }
        String[] patterns = {"yyyy-MM-dd HH:mm:ss.S", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd"};
        for (String pattern : patterns) {
            try {
                java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(pattern);
                return new java.sql.Timestamp(fmt.parse(v).getTime());
            } catch (Exception ignore) {
                // 尝试下一个格式
            }
        }
        return value;
    }

    /**
     * 还原序列化后的标量主键值：纯数字还原为 Long，其余保持字符串
     *
     * 取舍说明：断点持久化时数值列被 toString，若不还原为 Long，
     * Oracle 侧 NUMBER 列与 VARCHAR 绑定可能触发隐式转换导致索引失效甚至 ORA-01722；
     * 无法解析为数字的值（字符串主键）保持原样，保证字符串主键列类型匹配。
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
     *
     * @param lastPkValue 位点值（Number/数字字符串/其他）
     * @return 已读偏移量，无法解析时返回 0（从头读取，安全优先）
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
