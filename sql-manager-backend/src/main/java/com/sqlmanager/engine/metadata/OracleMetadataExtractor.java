package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Oracle 元数据采集器
 * 
 * 通过 Oracle 数据字典视图采集表结构：
 * - 表列表：ALL_TABLES + ALL_TAB_COMMENTS
 * - 列定义：ALL_TAB_COLUMNS（含 DATA_TYPE、DATA_LENGTH、DATA_PRECISION、DATA_SCALE 等）
 * - 主键：ALL_CONSTRAINTS + ALL_CONS_COLUMNS
 * - 索引：ALL_INDEXES + ALL_IND_COLUMNS
 * 
 * 版本兼容策略（支持 Oracle 11g / 12c / 19c 等）：
 * - 基础查询仅使用各版本通用的列（COLUMN_ID 自 9i 起可用）
 * - CHARACTER_SET_NAME 列仅 Oracle 12.1+ 存在，COLLATION_NAME 列仅 Oracle 12.2+ 存在，
 *   通过 DatabaseMetaData 运行时探测版本，满足则启用增强查询，否则降级为基础查询并输出 WARN 日志
 * - 若版本探测结果与实际不符（执行时报 ORA-00904），自动降级重试基础查询兜底
 * 
 * Oracle 特殊处理：
 * - Oracle 的 schema 对应 username
 * - NUMBER 类型：DATA_PRECISION 和 DATA_SCALE 决定具体含义
 *   - NUMBER(p,0) → 整数
 *   - NUMBER(p,s) → 小数
 *   - NUMBER（无参数） → 浮点数
 * - DATE 类型包含时分秒（不同于 MySQL 的 DATE）
 * - VARCHAR2 是 Oracle 推荐的字符串类型
 * - CLOB/BLOB 是大对象类型
 */
@Slf4j
@Component
public class OracleMetadataExtractor implements MetadataExtractor {

    /**
     * 列定义基础查询（所有版本通用列）
     * 注意：COLUMN_ID 自 Oracle 9i 起可用；CHAR_LENGTH 自 9i 起可用
     */
    private static final String BASE_COLUMN_SELECT =
            "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, " +
            "NULLABLE, DATA_DEFAULT, CHAR_LENGTH, COLUMN_ID";

    private static final String COLUMN_FROM_CLAUSE =
            " FROM ALL_TAB_COLUMNS WHERE OWNER = ? AND TABLE_NAME = ? ORDER BY COLUMN_ID";

    /**
     * 版本相关列（不得在基础查询中直接引用，需版本探测后按需拼接）：
     * - CHARACTER_SET_NAME：最低支持版本 Oracle 12.1
     * - COLLATION_NAME：最低支持版本 Oracle 12.2
     * 在 11g 及以下版本引用会报 ORA-00904（标识符无效）
     */
    private static final int MIN_MAJOR_FOR_CHARSET = 12;   // 12.1+
    private static final int MIN_MINOR_FOR_COLLATION = 2;  // 12.2+

    /** 已输出过降级 WARN 的连接集合（弱引用，连接关闭后可被 GC 回收，避免逐表重复告警） */
    private final Set<Connection> downgradeWarnedConns =
            Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public String getDbType() {
        return "ORACLE";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT t.TABLE_NAME, c.COMMENTS, t.NUM_ROWS " +
                "FROM ALL_TABLES t " +
                "LEFT JOIN ALL_TAB_COMMENTS c ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME " +
                "WHERE t.OWNER = ? " +
                "ORDER BY t.TABLE_NAME";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString("TABLE_NAME"))
                            .comment(rs.getString("COMMENTS"))
                            .estimatedRowCount(rs.getLong("NUM_ROWS"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("Oracle 表列表采集失败: schema={}", schema, e);
        }

        log.info("Oracle 采集到 {} 张表 (schema={})", tables.size(), schema);
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<String> pkColumns = getPrimaryKeyColumns(conn, schema, tableName);

        // 版本探测：决定是否可启用含字符集/排序规则列的增强查询
        int[] ver = getDbVersion(conn);
        boolean withCharset = ver[0] > MIN_MAJOR_FOR_CHARSET
                || ver[0] == MIN_MAJOR_FOR_CHARSET;
        boolean withCollation = ver[0] > MIN_MAJOR_FOR_CHARSET
                || (ver[0] == MIN_MAJOR_FOR_CHARSET && ver[1] >= MIN_MINOR_FOR_COLLATION);
        warnDowngradeOnce(conn, ver, withCharset, withCollation);

        String sql = BASE_COLUMN_SELECT
                + (withCharset ? ", CHARACTER_SET_NAME" : "")
                + (withCollation ? ", COLLATION_NAME" : "")
                + COLUMN_FROM_CLAUSE;

        try {
            return queryColumns(conn, schema, tableName, pkColumns, sql, withCharset, withCollation);
        } catch (SQLException e) {
            // 兜底：版本探测可能与实际不符（如驱动返回错误版本），遇到 ORA-00904 时降级为基础查询重试
            if (e.getErrorCode() == 904 && (withCharset || withCollation)) {
                log.warn("Oracle 列查询报标识符无效 (ORA-00904)，版本探测可能与实际不符，降级为基础列查询: {}.{} - {}",
                        schema, tableName, e.getMessage());
                try {
                    return queryColumns(conn, schema, tableName, pkColumns,
                            BASE_COLUMN_SELECT + COLUMN_FROM_CLAUSE, false, false);
                } catch (SQLException ex) {
                    log.error("Oracle 列定义采集失败: {}.{}", schema, tableName, ex);
                }
            } else {
                log.error("Oracle 列定义采集失败: {}.{}", schema, tableName, e);
            }
        }

        return new ArrayList<>();
    }

    /**
     * 执行列定义查询
     *
     * @param withCharset   SQL 中是否包含 CHARACTER_SET_NAME 列
     * @param withCollation SQL 中是否包含 COLLATION_NAME 列
     */
    private List<ColumnMeta> queryColumns(Connection conn, String schema, String tableName,
                                          List<String> pkColumns, String sql,
                                          boolean withCharset, boolean withCollation) throws SQLException {
        List<ColumnMeta> columns = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema.toUpperCase());
            ps.setString(2, tableName.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("COLUMN_NAME");
                    String dataType = rs.getString("DATA_TYPE").toUpperCase();

                    ColumnMeta.ColumnMetaBuilder builder = ColumnMeta.builder()
                            .columnName(columnName)
                            .originalTypeName(buildOriginalTypeName(dataType, rs))
                            .jdbcType(mapOracleTypeToJdbc(dataType))
                            .bridgeType(mapOracleTypeToBridge(dataType))
                            .precision(getIntOrNull(rs, "DATA_PRECISION"))
                            .scale(getIntOrNull(rs, "DATA_SCALE"))
                            .charMaxLength(getIntOrNull(rs, "CHAR_LENGTH"))
                            .nullable("Y".equals(rs.getString("NULLABLE")))
                            .defaultValue(trimOrNull(rs.getString("DATA_DEFAULT")))
                            .primaryKey(pkColumns.contains(columnName))
                            // 注：Oracle 12c 起支持 IDENTITY 自增列，11g 使用 SEQUENCE + TRIGGER，此处暂统一为 false
                            .autoIncrement(false)
                            .ordinalPosition(rs.getInt("COLUMN_ID"));

                    // 字符集/排序规则：仅当查询中包含对应列时读取（Oracle 12.1+ / 12.2+）
                    if (withCharset) {
                        builder.charset(rs.getString("CHARACTER_SET_NAME"));
                    }
                    if (withCollation) {
                        builder.collation(rs.getString("COLLATION_NAME"));
                    }

                    columns.add(builder.build());
                }
            }
        }
        return columns;
    }

    /**
     * 获取数据库版本 [major, minor]
     * 获取失败时保守返回 11.0（使用兼容性最广的基础查询）
     */
    private int[] getDbVersion(Connection conn) {
        try {
            DatabaseMetaData md = conn.getMetaData();
            return new int[]{md.getDatabaseMajorVersion(), md.getDatabaseMinorVersion()};
        } catch (Exception e) {
            log.warn("无法获取 Oracle 数据库版本，降级使用兼容 11g 的基础列查询: {}", e.getMessage());
            return new int[]{11, 0};
        }
    }

    /**
     * 同一连接的降级行为只输出一次 WARN（避免逐表重复告警刷屏）
     */
    private void warnDowngradeOnce(Connection conn, int[] ver, boolean withCharset, boolean withCollation) {
        if (withCharset && withCollation) {
            return;
        }
        synchronized (downgradeWarnedConns) {
            if (!downgradeWarnedConns.add(conn)) {
                return;
            }
        }
        if (!withCharset) {
            log.warn("Oracle 版本 {}.{} 不支持 CHARACTER_SET_NAME/COLLATION_NAME 列（最低要求 12.1/12.2），跳过字符集与排序规则采集",
                    ver[0], ver[1]);
        } else {
            log.warn("Oracle 版本 {}.{} 不支持 COLLATION_NAME 列（最低要求 12.2），跳过排序规则采集",
                    ver[0], ver[1]);
        }
    }

    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        List<IndexMeta> indexes = new ArrayList<>();

        String sql = "SELECT i.INDEX_NAME, i.UNIQUENESS, ic.COLUMN_NAME, ic.COLUMN_POSITION " +
                "FROM ALL_INDEXES i " +
                "JOIN ALL_IND_COLUMNS ic ON i.OWNER = ic.INDEX_OWNER AND i.INDEX_NAME = ic.INDEX_NAME " +
                "WHERE i.TABLE_OWNER = ? AND i.TABLE_NAME = ? " +
                "AND i.INDEX_NAME NOT IN (" +
                "  SELECT CONSTRAINT_NAME FROM ALL_CONSTRAINTS " +
                "  WHERE OWNER = ? AND TABLE_NAME = ? AND CONSTRAINT_TYPE = 'P'" +
                ") " +
                "ORDER BY i.INDEX_NAME, ic.COLUMN_POSITION";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema.toUpperCase());
            ps.setString(2, tableName.toUpperCase());
            ps.setString(3, schema.toUpperCase());
            ps.setString(4, tableName.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                String currentIndex = null;
                IndexMeta.IndexMetaBuilder builder = null;
                List<String> cols = new ArrayList<>();
                List<String> orders = new ArrayList<>();
                boolean unique = false;

                while (rs.next()) {
                    String indexName = rs.getString("INDEX_NAME");

                    if (!indexName.equals(currentIndex)) {
                        if (currentIndex != null) {
                            indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                        }
                        currentIndex = indexName;
                        cols = new ArrayList<>();
                        orders = new ArrayList<>();
                        unique = "UNIQUE".equals(rs.getString("UNIQUENESS"));
                        builder = IndexMeta.builder().indexName(indexName);
                    }

                    cols.add(rs.getString("COLUMN_NAME"));
                    orders.add("ASC");
                }

                if (currentIndex != null) {
                    indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                }
            }
        } catch (SQLException e) {
            log.error("Oracle 索引采集失败: {}.{}", schema, tableName, e);
        }

        return indexes;
    }

    private List<String> getPrimaryKeyColumns(Connection conn, String schema, String tableName) {
        List<String> pkColumns = new ArrayList<>();
        String sql = "SELECT cc.COLUMN_NAME " +
                "FROM ALL_CONSTRAINTS c " +
                "JOIN ALL_CONS_COLUMNS cc ON c.OWNER = cc.OWNER AND c.CONSTRAINT_NAME = cc.CONSTRAINT_NAME " +
                "WHERE c.OWNER = ? AND c.TABLE_NAME = ? AND c.CONSTRAINT_TYPE = 'P' " +
                "ORDER BY cc.POSITION";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema.toUpperCase());
            ps.setString(2, tableName.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pkColumns.add(rs.getString("COLUMN_NAME"));
                }
            }
        } catch (SQLException e) {
            log.error("Oracle 主键采集失败: {}.{}", schema, tableName, e);
        }
        return pkColumns;
    }

    /**
     * 构建 Oracle 原始类型名
     * Oracle 的 NUMBER 类型需要特殊处理：
     * - NUMBER(p,s) → "NUMBER(p,s)"
     * - NUMBER(p) → "NUMBER(p)"
     * - NUMBER → "NUMBER"
     */
    private String buildOriginalTypeName(String dataType, ResultSet rs) throws SQLException {
        Integer precision = getIntOrNull(rs, "DATA_PRECISION");
        Integer scale = getIntOrNull(rs, "DATA_SCALE");

        if ("NUMBER".equals(dataType)) {
            if (precision != null && scale != null && scale > 0) {
                return "NUMBER(" + precision + "," + scale + ")";
            }
            if (precision != null) {
                return "NUMBER(" + precision + ")";
            }
        }

        if ("VARCHAR2".equals(dataType) || "NVARCHAR2".equals(dataType) || "CHAR".equals(dataType)) {
            int charLength = rs.getInt("CHAR_LENGTH");
            if (charLength > 0) {
                return dataType + "(" + charLength + ")";
            }
        }

        return dataType;
    }

    private int mapOracleTypeToJdbc(String dataType) {
        switch (dataType.toUpperCase()) {
            case "NUMBER": return Types.DECIMAL;
            case "VARCHAR2": case "NVARCHAR2": return Types.VARCHAR;
            case "CHAR": case "NCHAR": return Types.CHAR;
            case "DATE": return Types.TIMESTAMP; // Oracle DATE 含时分秒
            case "TIMESTAMP": return Types.TIMESTAMP;
            case "CLOB": case "NCLOB": return Types.CLOB;
            case "BLOB": return Types.BLOB;
            case "RAW": return Types.BINARY;
            case "FLOAT": return Types.FLOAT;
            case "BINARY_FLOAT": return Types.FLOAT;
            case "BINARY_DOUBLE": return Types.DOUBLE;
            case "LONG": return Types.LONGVARCHAR;
            case "XMLTYPE": return Types.SQLXML;
            default: return Types.OTHER;
        }
    }

    private String mapOracleTypeToBridge(String dataType) {
        switch (dataType.toUpperCase()) {
            case "NUMBER": return "DECIMAL";
            case "VARCHAR2": case "NVARCHAR2": case "CHAR": case "NCHAR": return "VARCHAR";
            case "DATE": case "TIMESTAMP": return "TIMESTAMP";
            case "CLOB": case "NCLOB": case "LONG": return "CLOB";
            case "BLOB": case "RAW": return "BLOB";
            case "FLOAT": case "BINARY_FLOAT": case "BINARY_DOUBLE": return "DECIMAL";
            default: return "OTHER";
        }
    }

    private Integer getIntOrNull(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : val;
    }

    private String trimOrNull(String value) {
        return value != null ? value.trim() : null;
    }
}
