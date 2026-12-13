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
 * Apache Doris metadata extractor (DBX-03).
 *
 * <p>Same two empty catalogs as StarRocks (verified on Doris 2.1.8):
 * {@code information_schema.KEY_COLUMN_USAGE} and {@code information_schema.STATISTICS} both
 * return 0 rows, even for a {@code UNIQUE KEY} table. The key model is only visible through
 * {@code COLUMNS.COLUMN_KEY}, which uses Doris' own markers:</p>
 *
 * <ul>
 *   <li>{@code UNI} — unique-key column (upsert by key, the closest thing to a primary key);</li>
 *   <li>{@code DUP} — duplicate-key column (append-only, duplicates allowed);</li>
 *   <li>{@code AGG} — aggregate-key column.</li>
 * </ul>
 *
 * <p>Only {@code UNI} may be reported as a primary key. Reporting {@code DUP}/{@code AGG} as a
 * primary key would make the planner believe the table is unique when it is not.</p>
 */
@Component
@Slf4j
public class DorisMetadataExtractor implements MetadataExtractor {

    @Override
    public String getDbType() {
        return "DORIS";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT TABLE_NAME, TABLE_COMMENT, TABLE_ROWS FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME";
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
            log.error("Doris 表列表采集失败: schema={}", schema, e);
        }
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, "
                + "NUMERIC_PRECISION, NUMERIC_SCALE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT, "
                + "COLUMN_KEY, EXTRA, ORDINAL_POSITION FROM INFORMATION_SCHEMA.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String dataType = upper(rs.getString("DATA_TYPE"));
                    String columnType = rs.getString("COLUMN_TYPE");
                    String extra = rs.getString("EXTRA");
                    columns.add(ColumnMeta.builder()
                            .columnName(rs.getString("COLUMN_NAME"))
                            .originalTypeName(columnType)
                            .jdbcType(mapType(dataType))
                            .bridgeType(mapBridge(dataType))
                            .charMaxLength(getIntOrNull(rs, "CHARACTER_MAXIMUM_LENGTH"))
                            .precision(getIntOrNull(rs, "NUMERIC_PRECISION"))
                            .scale(getIntOrNull(rs, "NUMERIC_SCALE"))
                            .nullable("YES".equals(rs.getString("IS_NULLABLE")))
                            .defaultValue(rs.getString("COLUMN_DEFAULT"))
                            .comment(rs.getString("COLUMN_COMMENT"))
                            .primaryKey("UNI".equalsIgnoreCase(rs.getString("COLUMN_KEY")))
                            .autoIncrement(extra != null && extra.toLowerCase().contains("auto_increment"))
                            .ordinalPosition(rs.getInt("ORDINAL_POSITION"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("Doris 列定义采集失败: {}.{}", schema, tableName, e);
        }
        return columns;
    }

    @Override
    public List<com.sqlmanager.engine.metadata.model.IndexMeta> extractIndexes(Connection conn,
                                                                              String schema,
                                                                              String tableName) {
        // information_schema.STATISTICS is empty on Doris; reporting an empty list is explicit.
        return new ArrayList<>();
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
                    .constraintName("UNIQUE KEY")
                    .columnNames(pkColumns)
                    .build();
        }
        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .comment(readTableComment(conn, schema, tableName))
                .columns(columns)
                .primaryKey(primaryKey)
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
            case "DECIMAL": case "DECIMALV2": case "DECIMALV3": return Types.DECIMAL;
            case "CHAR": return Types.CHAR;
            case "VARCHAR": case "STRING": case "TEXT": return Types.VARCHAR;
            case "DATE": return Types.DATE;
            case "DATETIME": return Types.TIMESTAMP;
            case "BOOLEAN": return Types.BOOLEAN;
            default: return Types.OTHER;
        }
    }

    private String mapBridge(String dataType) {
        switch (dataType) {
            case "TINYINT": case "SMALLINT": case "INT": case "INTEGER": case "BIGINT": case "LARGEINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE": case "DECIMAL": case "DECIMALV2": case "DECIMALV3":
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
