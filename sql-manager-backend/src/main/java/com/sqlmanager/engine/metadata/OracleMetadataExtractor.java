package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Oracle 元数据采集器
 * 
 * 通过 Oracle 数据字典视图采集表结构：
 * - 表列表：ALL_TABLES + ALL_TAB_COMMENTS
 * - 列定义：ALL_TAB_COLUMNS（含 DATA_TYPE、DATA_LENGTH、DATA_PRECISION、DATA_SCALE 等）
 * - 主键：ALL_CONSTRAINTS + ALL_CONS_COLUMNS
 * - 索引：ALL_INDEXES + ALL_IND_COLUMNS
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
        List<ColumnMeta> columns = new ArrayList<>();
        List<String> pkColumns = getPrimaryKeyColumns(conn, schema, tableName);

        String sql = "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, " +
                "NULLABLE, DATA_DEFAULT, CHAR_LENGTH, CHARACTER_SET_NAME, COLLATION_NAME, " +
                "COLUMN_ID " +
                "FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER = ? AND TABLE_NAME = ? " +
                "ORDER BY COLUMN_ID";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema.toUpperCase());
            ps.setString(2, tableName.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("COLUMN_NAME");
                    String dataType = rs.getString("DATA_TYPE").toUpperCase();

                    ColumnMeta col = ColumnMeta.builder()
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
                            .autoIncrement(false) // Oracle 使用 SEQUENCE + TRIGGER
                            .ordinalPosition(rs.getInt("COLUMN_ID"))
                            .build();

                    columns.add(col);
                }
            }
        } catch (SQLException e) {
            log.error("Oracle 列定义采集失败: {}.{}", schema, tableName, e);
        }

        return columns;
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
