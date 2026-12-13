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
import java.util.Locale;

/**
 * ClickHouse metadata extractor (DBX-03).
 *
 * <p>ClickHouse has no {@code information_schema.columns} with the MySQL shape and its JDBC
 * driver returns empty result sets for {@code DatabaseMetaData.getColumns/getPrimaryKeys} on
 * 0.4.6 (verified against 23.8.16.16). The catalog is {@code system.tables} /
 * {@code system.columns}:</p>
 *
 * <ul>
 *   <li>Declared types live in {@code system.columns.type} with <b>case-sensitive</b> names
 *       ({@code Int32}, {@code Decimal(12, 2)}); upper-casing them makes the DDL fail with
 *       {@code Unknown data type family}.</li>
 *   <li>{@code is_in_primary_key} exposes the ORDER BY key. ClickHouse has no uniqueness
 *       constraint: the sorting key allows duplicate values, so it must be reported as a
 *       <em>sorting key</em>, not as a primary key.</li>
 *   <li>{@code Nullable(T)} is part of the type name, not a column flag.</li>
 * </ul>
 */
@Component
@Slf4j
public class ClickHouseMetadataExtractor implements MetadataExtractor {

    @Override
    public String getDbType() {
        return "CLICKHOUSE";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT name, engine, comment, total_rows FROM system.tables "
                + "WHERE database = ? AND is_temporary = 0 ORDER BY name";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString("name"))
                            .comment(rs.getString("comment"))
                            .estimatedRowCount(rs.getLong("total_rows"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("ClickHouse 表列表采集失败: database={}", schema, e);
        }
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String sql = "SELECT name, type, position, default_kind, default_expression, comment, "
                + "is_in_primary_key FROM system.columns "
                + "WHERE database = ? AND table = ? ORDER BY position";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String declaredType = rs.getString("type");
                    boolean nullable = declaredType != null && declaredType.startsWith("Nullable(");
                    columns.add(ColumnMeta.builder()
                            .columnName(rs.getString("name"))
                            // Keep the declared case: ClickHouse type names are case-sensitive.
                            .originalTypeName(declaredType)
                            .jdbcType(mapType(declaredType))
                            .bridgeType(mapBridge(declaredType))
                            .charMaxLength(charLength(declaredType))
                            .precision(decimalPrecision(declaredType))
                            .scale(decimalScale(declaredType))
                            .nullable(nullable)
                            .defaultValue(defaultValue(rs.getString("default_kind"),
                                    rs.getString("default_expression")))
                            .comment(rs.getString("comment"))
                            // ClickHouse has no unique constraint; the ORDER BY key permits
                            // duplicates, so it must not be presented as a primary key.
                            .primaryKey(false)
                            .autoIncrement(false)
                            .ordinalPosition(rs.getInt("position"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("ClickHouse 列定义采集失败: {}.{}", schema, tableName, e);
        }
        return columns;
    }

    @Override
    public List<com.sqlmanager.engine.metadata.model.IndexMeta> extractIndexes(Connection conn,
                                                                               String schema,
                                                                               String tableName) {
        // Data-skipping indexes exist but are not part of the row-level migration contract;
        // reporting none is explicit rather than silently omitting a discovered index.
        return new ArrayList<>();
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .comment(readComment(conn, schema, tableName))
                .columns(columns)
                .primaryKey(null)
                .indexes(new ArrayList<>())
                .build();
    }

    /**
     * Reads the sorting key so the DDL generator can reproduce the same physical layout. It is
     * kept out of {@code primaryKey} because it is not a uniqueness constraint.
     */
    public List<String> readSortingKey(Connection conn, String schema, String tableName) {
        List<String> key = new ArrayList<>();
        String sql = "SELECT name FROM system.columns WHERE database = ? AND table = ? "
                + "AND is_in_primary_key = 1 ORDER BY position";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    key.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            log.warn("ClickHouse 排序键采集失败: {}.{}", schema, tableName, e);
        }
        return key;
    }

    public String readEngine(Connection conn, String schema, String tableName) {
        String sql = "SELECT engine FROM system.tables WHERE database = ? AND name = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            log.warn("ClickHouse 引擎采集失败: {}.{}", schema, tableName, e);
            return null;
        }
    }

    private String readComment(Connection conn, String schema, String tableName) {
        String sql = "SELECT comment FROM system.tables WHERE database = ? AND name = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    private String defaultValue(String defaultKind, String defaultExpression) {
        if (defaultKind == null || defaultKind.isEmpty() || defaultExpression == null
                || defaultExpression.isEmpty()) {
            return null;
        }
        // DEFAULT expressions are ClickHouse SQL fragments; keep them verbatim so the generator
        // does not invent a value, and let the normalizer reject unsafe forms.
        return defaultExpression;
    }

    private Integer charLength(String declaredType) {
        String inner = unwrap(declaredType);
        String upper = inner.toUpperCase(Locale.ROOT);
        if (upper.startsWith("FIXEDSTRING(")) {
            return intArgument(inner);
        }
        return null;
    }

    private Integer decimalPrecision(String declaredType) {
        String inner = unwrap(declaredType);
        if (!inner.toUpperCase(Locale.ROOT).startsWith("DECIMAL(")) {
            return null;
        }
        String[] parts = inner.substring(inner.indexOf('(') + 1, inner.lastIndexOf(')')).split(",");
        return parts.length > 0 ? parseIntOrNull(parts[0]) : null;
    }

    private Integer decimalScale(String declaredType) {
        String inner = unwrap(declaredType);
        if (!inner.toUpperCase(Locale.ROOT).startsWith("DECIMAL(")) {
            return null;
        }
        String[] parts = inner.substring(inner.indexOf('(') + 1, inner.lastIndexOf(')')).split(",");
        return parts.length > 1 ? parseIntOrNull(parts[1]) : null;
    }

    private String unwrap(String declaredType) {
        if (declaredType == null) {
            return "";
        }
        String value = declaredType.trim();
        if (value.startsWith("Nullable(") && value.endsWith(")")) {
            return value.substring("Nullable(".length(), value.length() - 1).trim();
        }
        if (value.startsWith("LowCardinality(") && value.endsWith(")")) {
            return value.substring("LowCardinality(".length(), value.length() - 1).trim();
        }
        return value;
    }

    private Integer intArgument(String value) {
        int open = value.indexOf('(');
        int close = value.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        return parseIntOrNull(value.substring(open + 1, close));
    }

    private Integer parseIntOrNull(String value) {
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int mapType(String declaredType) {
        String base = baseType(declaredType);
        switch (base) {
            case "INT8": case "UINT8": return Types.TINYINT;
            case "INT16": case "UINT16": return Types.SMALLINT;
            case "INT32": case "UINT32": return Types.INTEGER;
            case "INT64": case "UINT64": return Types.BIGINT;
            case "FLOAT32": return Types.FLOAT;
            case "FLOAT64": return Types.DOUBLE;
            case "DECIMAL": case "DECIMAL32": case "DECIMAL64": case "DECIMAL128":
            case "DECIMAL256": return Types.DECIMAL;
            case "STRING": case "FIXEDSTRING": return Types.VARCHAR;
            case "DATE": case "DATE32": return Types.DATE;
            case "DATETIME": case "DATETIME64": return Types.TIMESTAMP;
            case "BOOL": case "BOOLEAN": return Types.BOOLEAN;
            default: return Types.OTHER;
        }
    }

    private String mapBridge(String declaredType) {
        switch (baseType(declaredType)) {
            case "INT8": case "UINT8": case "INT16": case "UINT16": case "INT32": case "UINT32":
            case "INT64": case "UINT64":
                return "INTEGER";
            case "FLOAT32": case "FLOAT64": case "DECIMAL": case "DECIMAL32": case "DECIMAL64":
            case "DECIMAL128": case "DECIMAL256":
                return "DECIMAL";
            case "STRING": case "FIXEDSTRING":
                return "VARCHAR";
            case "DATE": case "DATE32":
                return "DATE";
            case "DATETIME": case "DATETIME64":
                return "TIMESTAMP";
            case "BOOL": case "BOOLEAN":
                return "BOOLEAN";
            default:
                return "OTHER";
        }
    }

    private String baseType(String declaredType) {
        String inner = unwrap(declaredType);
        int paren = inner.indexOf('(');
        String base = paren > 0 ? inner.substring(0, paren) : inner;
        return base.trim().toUpperCase(Locale.ROOT);
    }
}
