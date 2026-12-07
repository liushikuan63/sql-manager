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

/**
 * MySQL 元数据采集器
 *
 * 通过 JDBC DatabaseMetaData 和 INFORMATION_SCHEMA 采集 MySQL 表结构。
 *
 * 采集内容：
 * - 表列表：INFORMATION_SCHEMA.TABLES
 * - 列定义：INFORMATION_SCHEMA.COLUMNS（含类型、精度、可空、默认值、注释、额外信息如 AUTO_INCREMENT）
 * - 主键：INFORMATION_SCHEMA.KEY_COLUMN_USAGE
 * - 索引：INFORMATION_SCHEMA.STATISTICS
 *
 * 注意事项：
 * - MySQL 的 schema 对应 database name
 * - ENUM/SET 类型需要从 COLUMN_TYPE 中提取枚举值列表
 * - UNSIGNED 属性需要从 COLUMN_TYPE 中识别
 *
 * 版本兼容策略（适配 MySQL 5.7 / 8.0）：
 * - INFORMATION_SCHEMA 及各查询列（CHARACTER_SET_NAME、COLLATION_NAME、EXTRA 等）
 *   自 MySQL 5.0 起可用，5.7/8.0 均兼容，无需版本分支
 * - 8.0 中 INFORMATION_SCHEMA 改为视图实现但列名保持一致，查询无需调整
 * - 不查询仅 8.0 新增的列（如 SRS_ID），避免 5.7 上报 unknown column
 */
@Slf4j
@Component
public class MySQLMetadataExtractor implements MetadataExtractor {

    @Override
    public String getDbType() {
        return "MYSQL";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT TABLE_NAME, TABLE_COMMENT, TABLE_ROWS " +
                "FROM INFORMATION_SCHEMA.TABLES " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' " +
                "ORDER BY TABLE_NAME";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString("TABLE_NAME"))
                            .comment(rs.getString("TABLE_COMMENT"))
                            .estimatedRowCount(rs.getLong("TABLE_ROWS"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("MySQL 表列表采集失败: schema={}", schema, e);
        }

        log.info("MySQL 采集到 {} 张表 (schema={})", tables.size(), schema);
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();

        // 获取主键列
        List<String> pkColumns = getPrimaryKeyColumns(conn, schema, tableName);

        String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, " +
                "NUMERIC_PRECISION, NUMERIC_SCALE, IS_NULLABLE, COLUMN_DEFAULT, " +
                "COLUMN_COMMENT, COLUMN_KEY, EXTRA, ORDINAL_POSITION, CHARACTER_SET_NAME, COLLATION_NAME " +
                "FROM INFORMATION_SCHEMA.COLUMNS " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? " +
                "ORDER BY ORDINAL_POSITION";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("COLUMN_NAME");
                    String dataType = rs.getString("DATA_TYPE").toUpperCase();
                    String columnType = rs.getString("COLUMN_TYPE").toUpperCase();
                    String extra = rs.getString("EXTRA");

                    ColumnMeta col = ColumnMeta.builder()
                            .columnName(columnName)
                            .originalTypeName(buildOriginalTypeName(dataType, columnType))
                            .jdbcType(mapMySQLTypeToJdbc(dataType))
                            .bridgeType(mapMySQLTypeToBridge(dataType))
                            .charMaxLength(getIntOrNull(rs, "CHARACTER_MAXIMUM_LENGTH"))
                            .precision(getIntOrNull(rs, "NUMERIC_PRECISION"))
                            .scale(getIntOrNull(rs, "NUMERIC_SCALE"))
                            .nullable("YES".equals(rs.getString("IS_NULLABLE")))
                            .defaultValue(rs.getString("COLUMN_DEFAULT"))
                            .comment(rs.getString("COLUMN_COMMENT"))
                            .primaryKey(pkColumns.contains(columnName))
                            .autoIncrement(extra != null && extra.contains("auto_increment"))
                            .charset(rs.getString("CHARACTER_SET_NAME"))
                            .collation(rs.getString("COLLATION_NAME"))
                            .ordinalPosition(rs.getInt("ORDINAL_POSITION"))
                            .build();

                    // 处理 ENUM 类型
                    if ("ENUM".equals(dataType) || "SET".equals(dataType)) {
                        col.setEnumValues(parseEnumValues(columnType));
                    }

                    columns.add(col);
                }
            }
        } catch (SQLException e) {
            log.error("MySQL 列定义采集失败: {}.{}", schema, tableName, e);
        }

        return columns;
    }

    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        List<IndexMeta> indexes = new ArrayList<>();
        String sql = "SELECT INDEX_NAME, NON_UNIQUE, COLUMN_NAME, SEQ_IN_INDEX " +
                "FROM INFORMATION_SCHEMA.STATISTICS " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND INDEX_NAME != 'PRIMARY' " +
                "ORDER BY INDEX_NAME, SEQ_IN_INDEX";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                String currentIndex = null;
                IndexMeta.IndexMetaBuilder builder = null;
                List<String> cols = new ArrayList<>();
                List<String> orders = new ArrayList<>();
                boolean unique = false;

                while (rs.next()) {
                    String indexName = rs.getString("INDEX_NAME");

                    if (!indexName.equals(currentIndex)) {
                        // 保存上一个索引
                        if (currentIndex != null) {
                            indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                        }
                        currentIndex = indexName;
                        cols = new ArrayList<>();
                        orders = new ArrayList<>();
                        unique = rs.getInt("NON_UNIQUE") == 0;
                        builder = IndexMeta.builder().indexName(indexName);
                    }

                    cols.add(rs.getString("COLUMN_NAME"));
                    orders.add("ASC"); // MySQL Statistics 默认 ASC
                }

                // 保存最后一个索引
                if (currentIndex != null) {
                    indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                }
            }
        } catch (SQLException e) {
            log.error("MySQL 索引采集失败: {}.{}", schema, tableName, e);
        }

        return indexes;
    }

    /**
     * 获取主键列列表
     */
    private List<String> getPrimaryKeyColumns(Connection conn, String schema, String tableName) {
        List<String> pkColumns = new ArrayList<>();
        String sql = "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND CONSTRAINT_NAME = 'PRIMARY' " +
                "ORDER BY ORDINAL_POSITION";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pkColumns.add(rs.getString("COLUMN_NAME"));
                }
            }
        } catch (SQLException e) {
            log.error("MySQL 主键采集失败: {}.{}", schema, tableName, e);
        }
        return pkColumns;
    }

    /**
     * 构建原始类型名
     * MySQL 的 COLUMN_TYPE 包含完整信息（如 "varchar(255) unsigned"）
     */
    private String buildOriginalTypeName(String dataType, String columnType) {
        // 对于 ENUM/SET，使用完整的 columnType
        if ("ENUM".equalsIgnoreCase(dataType) || "SET".equalsIgnoreCase(dataType)) {
            return columnType;
        }
        // 对于普通类型，使用 columnType（包含精度信息）
        return columnType;
    }

    /**
     * MySQL 类型 → JDBC 类型码映射
     */
    private int mapMySQLTypeToJdbc(String dataType) {
        switch (dataType.toUpperCase()) {
            case "TINYINT": return Types.TINYINT;
            case "SMALLINT": return Types.SMALLINT;
            case "MEDIUMINT": return Types.INTEGER;
            case "INT": case "INTEGER": return Types.INTEGER;
            case "BIGINT": return Types.BIGINT;
            case "FLOAT": return Types.FLOAT;
            case "DOUBLE": return Types.DOUBLE;
            case "DECIMAL": case "NUMERIC": return Types.DECIMAL;
            case "VARCHAR": return Types.VARCHAR;
            case "CHAR": return Types.CHAR;
            case "TEXT": case "TINYTEXT": case "MEDIUMTEXT": case "LONGTEXT": return Types.LONGVARCHAR;
            case "DATE": return Types.DATE;
            case "TIME": return Types.TIME;
            case "DATETIME": case "TIMESTAMP": return Types.TIMESTAMP;
            case "BLOB": case "TINYBLOB": case "MEDIUMBLOB": case "LONGBLOB": return Types.BLOB;
            case "BINARY": case "VARBINARY": return Types.BINARY;
            case "BIT": return Types.BIT;
            case "JSON": return Types.LONGVARCHAR;
            case "ENUM": case "SET": return Types.VARCHAR;
            default: return Types.OTHER;
        }
    }

    /**
     * MySQL 类型 → Bridge 中间类型映射
     */
    private String mapMySQLTypeToBridge(String dataType) {
        switch (dataType.toUpperCase()) {
            case "TINYINT": case "SMALLINT": case "MEDIUMINT":
            case "INT": case "INTEGER": case "BIGINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE": case "DECIMAL": case "NUMERIC":
                return "DECIMAL";
            case "VARCHAR": case "CHAR": case "ENUM": case "SET":
                return "VARCHAR";
            case "TEXT": case "TINYTEXT": case "MEDIUMTEXT": case "LONGTEXT":
                return "CLOB";
            case "DATE": return "DATE";
            case "TIME": return "TIME";
            case "DATETIME": case "TIMESTAMP": return "TIMESTAMP";
            case "BLOB": case "TINYBLOB": case "MEDIUMBLOB": case "LONGBLOB":
            case "BINARY": case "VARBINARY":
                return "BLOB";
            case "BIT": return "BOOLEAN";
            case "JSON": return "JSON";
            default: return "OTHER";
        }
    }

    /**
     * 解析 ENUM/SET 的值列表
     * 如 "enum('active','inactive')" → ["active", "inactive"]
     */
    private List<String> parseEnumValues(String columnType) {
        List<String> values = new ArrayList<>();
        int start = columnType.indexOf('(');
        int end = columnType.lastIndexOf(')');
        if (start >= 0 && end > start) {
            String content = columnType.substring(start + 1, end);
            for (String val : content.split(",")) {
                values.add(val.trim().replace("'", ""));
            }
        }
        return values;
    }

    /**
     * Reads a nullable integer metadata column.
     *
     * <p>MySQL reports {@code CHARACTER_MAXIMUM_LENGTH = 4294967295} for LONGTEXT/LONGBLOB.
     * That value overflows {@code int}, and Connector/J throws {@link java.sql.SQLDataException}
     * for a plain {@code getInt}. Reading the value as a long and clamping to
     * {@code Integer.MAX_VALUE} keeps the whole column list intact instead of silently
     * dropping every column of a table that has one large-text or large-binary field.</p>
     */
    private Integer getIntOrNull(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        if (rs.wasNull()) {
            return null;
        }
        if (val > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (val < Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return (int) val;
    }
}
