package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * StarRocks metadata extractor (DBX-03).
 *
 * <p>StarRocks serves {@code information_schema} over the MySQL protocol, but two catalogs the
 * MySQL extractor depends on are empty on a real cluster (verified on StarRocks 3.2.16):</p>
 * <ul>
 *   <li>{@code information_schema.KEY_COLUMN_USAGE} returns <b>0 rows</b> even for a
 *       {@code PRIMARY KEY} table, so the MySQL extractor reports "no primary key";</li>
 *   <li>{@code information_schema.STATISTICS} returns <b>0 rows</b>, so secondary indexes are
 *       invisible.</li>
 * </ul>
 *
 * <p>The key model is exposed through {@code COLUMNS.COLUMN_KEY = 'PRI'} instead. Reading the
 * primary key from that column keeps the migrated table on the primary-key model, which is what
 * makes StarRocks apply upserts; falling back to the duplicate-key model would silently turn a
 * primary-key table into an append-only table.</p>
 */
@Component
@Slf4j
public class StarRocksMetadataExtractor extends MySQLMetadataExtractor {

    @Override
    public String getDbType() {
        return "STARROCKS";
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, "
                + "NUMERIC_PRECISION, NUMERIC_SCALE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "COLUMN_COMMENT, COLUMN_KEY, EXTRA, ORDINAL_POSITION "
                + "FROM INFORMATION_SCHEMA.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("COLUMN_NAME");
                    String dataType = upper(rs.getString("DATA_TYPE"));
                    String columnType = upper(rs.getString("COLUMN_TYPE"));
                    String extra = rs.getString("EXTRA");
                    columns.add(ColumnMeta.builder()
                            .columnName(columnName)
                            .originalTypeName(columnType)
                            .jdbcType(mapType(dataType))
                            .bridgeType(mapBridge(dataType))
                            .charMaxLength(getIntOrNull(rs, "CHARACTER_MAXIMUM_LENGTH"))
                            .precision(getIntOrNull(rs, "NUMERIC_PRECISION"))
                            .scale(getIntOrNull(rs, "NUMERIC_SCALE"))
                            .nullable("YES".equals(rs.getString("IS_NULLABLE")))
                            .defaultValue(rs.getString("COLUMN_DEFAULT"))
                            .comment(rs.getString("COLUMN_COMMENT"))
                            .primaryKey("PRI".equalsIgnoreCase(rs.getString("COLUMN_KEY")))
                            .autoIncrement(extra != null && extra.toLowerCase().contains("auto_increment"))
                            .ordinalPosition(rs.getInt("ORDINAL_POSITION"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("StarRocks 列定义采集失败: {}.{}", schema, tableName, e);
        }
        return columns;
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        List<String> pkColumns = new ArrayList<>();
        for (ColumnMeta column : columns) {
            if (column.isPrimaryKey()) {
                pkColumns.add(column.getColumnName());
            }
        }
        TableMeta.PrimaryKeyMeta primaryKey = null;
        if (!pkColumns.isEmpty()) {
            primaryKey = TableMeta.PrimaryKeyMeta.builder()
                    .constraintName("PRIMARY")
                    .columnNames(pkColumns)
                    .build();
        }
        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .comment(readTableComment(conn, schema, tableName))
                .columns(columns)
                .primaryKey(primaryKey)
                // information_schema.STATISTICS is empty on StarRocks; indexes stay unknown
                // rather than being reported as "none exist".
                .indexes(new ArrayList<>())
                .build();
    }

    private String readTableComment(Connection conn, String schema, String tableName) {
        String sql = "SELECT TABLE_COMMENT FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("TABLE_COMMENT") : null;
            }
        } catch (SQLException e) {
            log.warn("StarRocks 表注释采集失败: {}.{}", schema, tableName, e);
            return null;
        }
    }

    private String upper(String value) {
        return value == null ? "" : value.toUpperCase();
    }

    private int mapType(String dataType) {
        switch (dataType) {
            case "TINYINT": return Types.TINYINT;
            case "SMALLINT": return Types.SMALLINT;
            case "INT": case "INTEGER": return Types.INTEGER;
            case "BIGINT": case "LARGEINT": return Types.BIGINT;
            case "FLOAT": return Types.FLOAT;
            case "DOUBLE": return Types.DOUBLE;
            case "DECIMAL": case "DECIMALV2": case "DECIMAL32": case "DECIMAL64": case "DECIMAL128":
                return Types.DECIMAL;
            case "CHAR": return Types.CHAR;
            case "VARCHAR": return Types.VARCHAR;
            case "STRING": case "TEXT": return Types.LONGVARCHAR;
            case "DATE": return Types.DATE;
            case "DATETIME": return Types.TIMESTAMP;
            case "BOOLEAN": return Types.BOOLEAN;
            case "JSON": case "JSONB": return Types.OTHER;
            default: return Types.OTHER;
        }
    }

    private String mapBridge(String dataType) {
        switch (dataType) {
            case "TINYINT": case "SMALLINT": case "INT": case "INTEGER": case "BIGINT": case "LARGEINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE": case "DECIMAL": case "DECIMALV2":
                return "DECIMAL";
            case "CHAR": case "VARCHAR":
                return "VARCHAR";
            case "STRING": case "TEXT":
                return "CLOB";
            case "DATE":
                return "DATE";
            case "DATETIME":
                return "TIMESTAMP";
            case "BOOLEAN":
                return "BOOLEAN";
            case "JSON": case "JSONB":
                return "JSON";
            default:
                return "OTHER";
        }
    }

    private Integer getIntOrNull(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        if (rs.wasNull()) {
            return null;
        }
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }
}
