package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * TDengine metadata extractor (DBX-05).
 *
 * <p>Verified on TDengine 3.3.0.0 over the REST JDBC driver ({@code taos-jdbcdriver} 3.4.0):</p>
 * <ul>
 *   <li>{@code DatabaseMetaData.getColumns} returns rows but reports every table in the instance
 *       ({@code getTables} returned 79 rows for a keyspace with two tables), so it cannot be
 *       filtered by database; the catalog is read from {@code information_schema.ins_columns}
 *       and {@code ins_tables}.</li>
 *   <li>{@code ins_columns.col_type} already carries the declared length for character types
 *       ({@code VARCHAR(64)}), while {@code col_length} is the byte width (66) and must not be
 *       used as a character length.</li>
 *   <li>The first column of a normal table <b>must</b> be {@code TIMESTAMP}; TDengine uses it as
 *       the time-series key. A table without one is rejected with
 *       {@code First column must be timestamp}.</li>
 *   <li>There is no primary-key constraint and no {@code NOT NULL}: a timestamp-first table with
 *       arbitrary columns is a valid table, and inserting the same timestamp twice keeps a single
 *       row (upsert).</li>
 * </ul>
 *
 * <p>Capability boundary: no transaction, no foreign key, no unique constraint beyond the
 * timestamp upsert, and no {@code COMMENT} clauses. Reported as L1 (structure) only.</p>
 *
 * <p>Timestamp fidelity (measured on 3.3.0.0 with {@code taos-jdbcdriver} 3.4.0): the REST driver
 * renders {@code TIMESTAMP} through {@link java.sql.ResultSet#getString} in the JVM default zone,
 * so a stored {@code 03:04:05Z} reads back as {@code 11:04:05} on a UTC+8 host, while
 * {@link java.sql.ResultSet#getTimestamp} returns the correct instant. Writing through
 * {@link java.sql.PreparedStatement#setTimestamp} applies the JVM offset to the stored epoch
 * (verified: writing epoch 1704164645000 stored 1704193445000), and the {@code timezone}
 * connection property / URL parameter is ignored by the REST driver. Timestamp values must
 * therefore be written as explicit {@code yyyy-MM-dd HH:mm:ss.SSS} literals in the server zone
 * and read through {@code getTimestamp}, never through {@code getString}.</p>
 */
@Component
@Slf4j
public class TDengineMetadataExtractor implements MetadataExtractor {

    /**
     * {@code ins_tables} real columns. Kept as an allowlist so a regression test can reject any
     * name the server does not expose: TDengine rejects the whole statement on an unknown column
     * and the extractor used to swallow that into an empty table list.
     */
    public static final java.util.Set<String> INS_TABLES_COLUMNS =
            java.util.Collections.unmodifiableSet(new java.util.HashSet<>(java.util.Arrays.asList(
                    "table_name", "db_name", "create_time", "columns", "stable_name", "uid",
                    "vgroup_id", "ttl", "table_comment", "type")));

    public static final String TABLE_LIST_SQL = "SELECT table_name, type, stable_name, table_comment "
            + "FROM information_schema.ins_tables WHERE db_name = ?";

    public static final String TABLE_COMMENT_SQL = "SELECT table_comment FROM information_schema.ins_tables "
            + "WHERE db_name = ? AND table_name = ?";

    public static final String COLUMN_LIST_SQL = "SELECT col_name, col_type, col_length "
            + "FROM information_schema.ins_columns WHERE db_name = ? AND table_name = ?";

    @Override
    public String getDbType() {
        return "TDENGINE";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        int childTables = 0;
        try (PreparedStatement ps = conn.prepareStatement(TABLE_LIST_SQL)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("type");
                    // Child tables of a supertable inherit the stable's columns and are unbounded in
                    // number; they are time-series partitions, not independently defined tables.
                    if (type != null && !"NORMAL_TABLE".equalsIgnoreCase(type.trim())) {
                        childTables++;
                        continue;
                    }
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString("table_name"))
                            .comment(normalizeComment(rs.getString("table_comment")))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("TDengine 表列表采集失败: db={}", schema, e);
        }
        if (childTables > 0) {
            log.info("TDengine 跳过 {} 张超级表子表（继承稳定列定义，属 L1 之外的时序分区）: db={}",
                    childTables, schema);
        }
        tables.sort(Comparator.comparing(TableMeta::getTableName, Comparator.nullsLast(String::compareTo)));
        return tables;
    }

    /** TDengine reports an absent table comment as the literal string "null". */
    private String normalizeComment(String comment) {
        if (comment == null) return null;
        String trimmed = comment.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) return null;
        return trimmed;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String sql = COLUMN_LIST_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                int ordinal = 0;
                while (rs.next()) {
                    String declaredType = rs.getString("col_type");
                    columns.add(ColumnMeta.builder()
                            .columnName(rs.getString("col_name"))
                            .originalTypeName(declaredType)
                            .jdbcType(mapType(declaredType))
                            .bridgeType(bridgeType(declaredType))
                            .charMaxLength(charLength(declaredType))
                            // TDengine rejects NOT NULL and has no default expressions.
                            .nullable(true)
                            .primaryKey(false)
                            .autoIncrement(false)
                            .ordinalPosition(++ordinal)
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("TDengine 列定义采集失败: {}.{}", schema, tableName, e);
        }
        return columns;
    }

    /**
     * TDengine indexes are tag/partition structures, not relational secondary indexes; none are
     * reported rather than inventing a mapping.
     */
    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        return new ArrayList<>();
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .comment(readTableComment(conn, schema, tableName))
                .columns(columns)
                // TDengine has no primary key; the leading timestamp is the storage key and is
                // reported through the column order, not as a uniqueness constraint.
                .primaryKey(null)
                .indexes(new ArrayList<>())
                .build();
    }

    private String readTableComment(Connection conn, String schema, String tableName) {
        try (PreparedStatement ps = conn.prepareStatement(TABLE_COMMENT_SQL)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return normalizeComment(rs.getString(1));
            }
        } catch (SQLException e) {
            log.warn("TDengine 表注释采集失败: {}.{}", schema, tableName, e);
        }
        return null;
    }

    private int mapType(String declaredType) {
        switch (baseType(declaredType)) {
            case "TINYINT": return Types.TINYINT;
            case "SMALLINT": return Types.SMALLINT;
            case "INT": return Types.INTEGER;
            case "BIGINT": return Types.BIGINT;
            case "FLOAT": return Types.FLOAT;
            case "DOUBLE": return Types.DOUBLE;
            case "BOOL": case "BOOLEAN": return Types.BOOLEAN;
            case "VARCHAR": case "NCHAR": return Types.VARCHAR;
            case "BINARY": case "VARBINARY": case "GEOMETRY": return Types.BINARY;
            case "TIMESTAMP": return Types.TIMESTAMP;
            case "JSON": return Types.OTHER;
            default: return Types.OTHER;
        }
    }

    private String bridgeType(String declaredType) {
        switch (baseType(declaredType)) {
            case "TINYINT": case "SMALLINT": case "INT": case "BIGINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE":
                return "DECIMAL";
            case "BOOL": case "BOOLEAN":
                return "BOOLEAN";
            case "VARCHAR": case "NCHAR":
                return "VARCHAR";
            case "BINARY": case "VARBINARY": case "GEOMETRY":
                return "BINARY";
            case "TIMESTAMP":
                return "TIMESTAMP";
            default:
                return "OTHER";
        }
    }

    private Integer charLength(String declaredType) {
        if (declaredType == null) return null;
        int open = declaredType.indexOf('(');
        int close = declaredType.lastIndexOf(')');
        if (open < 0 || close <= open) return null;
        try {
            return Integer.valueOf(declaredType.substring(open + 1, close).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String baseType(String declaredType) {
        if (declaredType == null) return "";
        String value = declaredType.trim();
        int paren = value.indexOf('(');
        if (paren > 0) value = value.substring(0, paren);
        return value.trim().toUpperCase(Locale.ROOT);
    }
}
