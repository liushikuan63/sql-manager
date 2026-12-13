package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Hive / Spark SQL metadata extractor (DBX-04).
 *
 * <p>HiveServer2 exposes standard JDBC metadata, but two differences were verified on
 * Apache Hive 4.0.0 and make the generic extractor unusable:</p>
 *
 * <ul>
 *   <li>{@code getColumns} labels its auto-increment column {@code IS_AUTO_INCREMENT} (with an
 *       underscore) while the JDBC spec and the generic extractor use
 *       {@code IS_AUTOINCREMENT}; asking for the spec name throws
 *       {@code Could not find IS_AUTOINCREMENT in [...]}.</li>
 *   <li>{@code STRING} and {@code BINARY} report {@code COLUMN_SIZE = 2147483647}, and temporal
 *       types report display sizes ({@code TIMESTAMP} 29/9), so the declared size must not be
 *       turned into a character length or precision.</li>
 * </ul>
 *
 * <p>Hive 4 supports <em>informational</em> constraints: a
 * {@code CONSTRAINT x PRIMARY KEY (id) DISABLE NOVALIDATE} clause is accepted and is reported by
 * {@code getPrimaryKeys}, but it is <b>not enforced</b> — a duplicate key insert succeeded on the
 * verified instance. The primary key is therefore reported as metadata (structure parity) and the
 * generator documents the limitation instead of implying uniqueness.</p>
 */
@Component
@Slf4j
public class HiveMetadataExtractor implements MetadataExtractor {

    @Override
    public String getDbType() {
        return "HIVE";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getTables(null, schema, "%", new String[]{"TABLE"})) {
                while (rs.next()) {
                    String tableName = rs.getString("TABLE_NAME");
                    if (tableName == null || tableName.trim().isEmpty()) {
                        continue;
                    }
                    tables.add(TableMeta.builder()
                            .schemaName(firstNonBlank(rs.getString("TABLE_SCHEM"), schema))
                            .tableName(tableName)
                            .comment(rs.getString("REMARKS"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("Hive 表列表采集失败: schema={}", schema, e);
        }
        tables.sort(Comparator.comparing(TableMeta::getTableName, Comparator.nullsLast(String::compareTo)));
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getColumns(null, schema, tableName, "%")) {
                while (rs.next()) {
                    String typeName = firstNonBlank(rs.getString("TYPE_NAME"), "STRING");
                    int jdbcType = rs.getInt("DATA_TYPE");
                    Integer columnSize = intOrNull(rs, "COLUMN_SIZE");
                    String declaredType = declaredType(typeName, columnSize, intOrNull(rs, "DECIMAL_DIGITS"));
                    columns.add(ColumnMeta.builder()
                            .columnName(rs.getString("COLUMN_NAME"))
                            .originalTypeName(declaredType)
                            .jdbcType(jdbcType)
                            .bridgeType(bridgeType(typeName))
                            .precision(decimalPrecision(typeName, columnSize))
                            .scale(decimalScale(typeName, intOrNull(rs, "DECIMAL_DIGITS")))
                            .charMaxLength(charLength(typeName, columnSize))
                            .nullable(!"NO".equalsIgnoreCase(rs.getString("IS_NULLABLE")))
                            .defaultValue(rs.getString("COLUMN_DEF"))
                            .comment(rs.getString("REMARKS"))
                            // Filled in by extractFullTable from getPrimaryKeys.
                            .primaryKey(false)
                            .autoIncrement(false)
                            .ordinalPosition(intOrNull(rs, "ORDINAL_POSITION"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("Hive 列定义采集失败: {}.{}", schema, tableName, e);
        }
        columns.sort(Comparator.comparing(ColumnMeta::getOrdinalPosition, Comparator.nullsLast(Integer::compareTo)));
        return columns;
    }

    /**
     * Hive has no secondary indexes in the relational sense (indexes were removed in Hive 3), and
     * {@code getIndexInfo} returns zero rows on 4.0.0. Reporting an empty list is explicit.
     */
    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        return new ArrayList<>();
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        TableMeta.PrimaryKeyMeta primaryKey = readPrimaryKey(conn, schema, tableName);
        if (primaryKey != null && primaryKey.getColumnNames() != null) {
            for (ColumnMeta column : columns) {
                if (primaryKey.getColumnNames().contains(column.getColumnName())) {
                    column.setPrimaryKey(true);
                }
            }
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

    private TableMeta.PrimaryKeyMeta readPrimaryKey(Connection conn, String schema, String tableName) {
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            List<String> columns = new ArrayList<>();
            String constraintName = null;
            try (ResultSet rs = metaData.getPrimaryKeys(null, schema, tableName)) {
                while (rs.next()) {
                    columns.add(rs.getString("COLUMN_NAME"));
                    if (constraintName == null) {
                        constraintName = rs.getString("PK_NAME");
                    }
                }
            }
            if (columns.isEmpty()) {
                return null;
            }
            return TableMeta.PrimaryKeyMeta.builder()
                    .constraintName(constraintName)
                    .columnNames(columns)
                    .build();
        } catch (SQLException e) {
            log.warn("Hive 主键采集失败: {}.{} - {}", schema, tableName, e.getMessage());
            return null;
        }
    }

    private String readTableComment(Connection conn, String schema, String tableName) {
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getTables(null, schema, tableName, null)) {
                while (rs.next()) {
                    if (tableName.equals(rs.getString("TABLE_NAME"))) {
                        return rs.getString("REMARKS");
                    }
                }
            }
        } catch (SQLException e) {
            log.warn("Hive 表注释采集失败: {}.{} - {}", schema, tableName, e.getMessage());
        }
        return null;
    }

    /**
     * Rebuilds the declared type from the metadata: Hive reports {@code DECIMAL} with size/scale in
     * separate fields and {@code VARCHAR}/{@code CHAR} with the length in {@code COLUMN_SIZE},
     * while {@code STRING}/{@code BINARY} report an unusable 2 GiB size.
     */
    private String declaredType(String typeName, Integer columnSize, Integer scale) {
        String upper = typeName.toUpperCase(Locale.ROOT);
        if ("DECIMAL".equals(upper) || "NUMERIC".equals(upper)) {
            if (columnSize != null) {
                return upper + "(" + columnSize + "," + (scale == null ? 0 : scale) + ")";
            }
            return "DECIMAL(10,0)";
        }
        if ("VARCHAR".equals(upper) || "CHAR".equals(upper)) {
            if (columnSize != null && columnSize > 0 && columnSize < Integer.MAX_VALUE) {
                return upper + "(" + columnSize + ")";
            }
            return "STRING";
        }
        return upper;
    }

    private Integer decimalPrecision(String typeName, Integer columnSize) {
        String upper = typeName.toUpperCase(Locale.ROOT);
        if (!"DECIMAL".equals(upper) && !"NUMERIC".equals(upper)) {
            return null;
        }
        return columnSize;
    }

    private Integer decimalScale(String typeName, Integer scale) {
        String upper = typeName.toUpperCase(Locale.ROOT);
        if (!"DECIMAL".equals(upper) && !"NUMERIC".equals(upper)) {
            return null;
        }
        return scale;
    }

    private Integer charLength(String typeName, Integer columnSize) {
        String upper = typeName.toUpperCase(Locale.ROOT);
        if (!"VARCHAR".equals(upper) && !"CHAR".equals(upper)) {
            return null;
        }
        if (columnSize == null || columnSize <= 0 || columnSize == Integer.MAX_VALUE) {
            return null;
        }
        return columnSize;
    }

    private String bridgeType(String typeName) {
        switch (typeName.toUpperCase(Locale.ROOT)) {
            case "TINYINT": case "SMALLINT": case "INT": case "INTEGER": case "BIGINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE": case "DECIMAL": case "NUMERIC":
                return "DECIMAL";
            case "STRING": case "VARCHAR": case "CHAR":
                return "VARCHAR";
            case "BOOLEAN":
                return "BOOLEAN";
            case "DATE":
                return "DATE";
            case "TIMESTAMP": case "TIMESTAMPLOCALTZ":
                return "TIMESTAMP";
            case "BINARY":
                return "BINARY";
            default:
                return "OTHER";
        }
    }

    private Integer intOrNull(ResultSet rs, String label) {
        try {
            int value = rs.getInt(label);
            return rs.wasNull() ? null : value;
        } catch (SQLException e) {
            return null;
        }
    }

    private String firstNonBlank(String first, String second) {
        if (first != null && !first.trim().isEmpty()) {
            return first;
        }
        return second;
    }
}
