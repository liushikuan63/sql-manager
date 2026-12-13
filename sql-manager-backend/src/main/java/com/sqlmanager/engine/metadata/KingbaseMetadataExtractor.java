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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * KingbaseES 元数据采集器（DBX-01）。
 *
 * <p>KingbaseES V8 的默认数据库兼容模式是 Oracle：未加引号的标识符折叠为大写，系统目录是
 * {@code SYS_CATALOG.SYS_*} 而不是 {@code pg_catalog.pg_*}。驱动内置的
 * {@link java.sql.DatabaseMetaData} 查询仍按 PostgreSQL 系统目录拼 SQL，在该模式下会直接报
 * {@code 关系 "PG_CATALOG.PG_CLASS" 不存在}，因此不能复用
 * {@link GenericJdbcMetadataExtractor}。</p>
 *
 * <p>本实现只使用 KingbaseES 自带的信息模式视图，避免依赖可能随兼容模式变化的目录名：</p>
 * <ul>
 *   <li>表列表：{@code information_schema.tables}</li>
 *   <li>列定义：{@code information_schema.columns}（该模式把基础类型上报为
 *       {@code USER-DEFINED} + {@code udt_name}，需要按 {@code udt_name} 还原类型）</li>
 *   <li>主键：{@code information_schema.table_constraints} + {@code key_column_usage}</li>
 *   <li>索引：{@code sys_catalog.sys_index/sys_class/sys_attribute}，失败时降级为空</li>
 * </ul>
 */
@Slf4j
@Component
public class KingbaseMetadataExtractor implements MetadataExtractor {

    private static final String[] TABLE_TYPES = {"BASE TABLE"};

    @Override
    public String getDbType() {
        return "KINGBASE";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String effectiveSchema = resolveSchema(conn, schema);
        String sql = "SELECT t.table_name, c.reltuples::bigint AS estimated_rows "
                + "FROM information_schema.tables t "
                + "LEFT JOIN sys_catalog.sys_class c ON c.relname = t.table_name "
                + "LEFT JOIN sys_catalog.sys_namespace n ON n.oid = c.relnamespace "
                + "     AND n.nspname = t.table_schema "
                + "WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE' "
                + "ORDER BY t.table_name";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, effectiveSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tableName = rs.getString("table_name");
                    if (tableName == null || tableName.trim().isEmpty()) {
                        continue;
                    }
                    tables.add(TableMeta.builder()
                            .schemaName(effectiveSchema)
                            .tableName(tableName)
                            .estimatedRowCount(rs.getLong("estimated_rows"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("KingbaseES 表列表采集失败: schema={}", effectiveSchema, e);
            return new ArrayList<>();
        }
        tables.sort(Comparator.comparing(TableMeta::getTableName,
                Comparator.nullsLast(String::compareTo)));
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String effectiveSchema = resolveSchema(conn, schema);
        String effectiveTable = resolveTableName(conn, effectiveSchema, tableName);
        List<String> primaryKeyColumns = readPrimaryKeyColumns(conn, effectiveSchema, effectiveTable);
        String sql = "SELECT column_name, data_type, udt_name, character_maximum_length, "
                + "numeric_precision, numeric_scale, datetime_precision, is_nullable, "
                + "column_default, ordinal_position "
                + "FROM information_schema.columns "
                + "WHERE table_schema = ? AND table_name = ? "
                + "ORDER BY ordinal_position";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, effectiveSchema);
            ps.setString(2, effectiveTable);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("column_name");
                    String dataType = rs.getString("data_type");
                    String udtName = rs.getString("udt_name");
                    // 该兼容模式下 data_type 统一上报 USER-DEFINED，真实类型在 udt_name
                    String rawType = isUserDefined(dataType) ? udtName : dataType;
                    String typeName = normalizeTypeName(rawType);
                    int jdbcType = toJdbcType(typeName);
                    columns.add(ColumnMeta.builder()
                            .columnName(columnName)
                            .originalTypeName(typeName)
                            .jdbcType(jdbcType)
                            .bridgeType(toBridgeType(jdbcType))
                            .charMaxLength(isCharacterType(jdbcType)
                                    ? getIntOrNull(rs, "character_maximum_length") : null)
                            .precision(isDecimalType(jdbcType)
                                    ? getIntOrNull(rs, "numeric_precision") : null)
                            .scale(isDecimalType(jdbcType)
                                    ? getIntOrNull(rs, "numeric_scale") : null)
                            .nullable(!"NO".equalsIgnoreCase(rs.getString("is_nullable")))
                            .defaultValue(rs.getString("column_default"))
                            .primaryKey(containsIgnoreCase(primaryKeyColumns, columnName))
                            .ordinalPosition(getIntOrNull(rs, "ordinal_position"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("KingbaseES 列定义采集失败: {}.{}", effectiveSchema, effectiveTable, e);
            return new ArrayList<>();
        }
        columns.sort(Comparator.comparing(ColumnMeta::getOrdinalPosition,
                Comparator.nullsLast(Integer::compareTo)));
        return columns;
    }

    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        List<IndexMeta> indexes = new ArrayList<>();
        String effectiveSchema = resolveSchema(conn, schema);
        String effectiveTable = resolveTableName(conn, effectiveSchema, tableName);
        String sql = "SELECT c.relname AS index_name, i.indisunique AS is_unique, "
                + "a.attname AS column_name, a.attnum AS column_position, "
                + "i.indisprimary AS is_primary "
                + "FROM sys_catalog.sys_index i "
                + "JOIN sys_catalog.sys_class c ON c.oid = i.indexrelid "
                + "JOIN sys_catalog.sys_class t ON t.oid = i.indrelid "
                + "JOIN sys_catalog.sys_namespace n ON n.oid = t.relnamespace "
                + "JOIN sys_catalog.sys_attribute a ON a.attrelid = i.indrelid "
                + "     AND a.attnum = ANY(i.indkey) "
                + "WHERE n.nspname = ? AND t.relname = ? "
                + "ORDER BY c.relname, a.attnum";
        Map<String, IndexAccumulator> accumulator = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, effectiveSchema);
            ps.setString(2, effectiveTable);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getBoolean("is_primary")) {
                        continue;
                    }
                    String indexName = rs.getString("index_name");
                    String columnName = rs.getString("column_name");
                    if (isBlank(indexName) || isBlank(columnName)) {
                        continue;
                    }
                    IndexAccumulator item = accumulator.get(indexName);
                    if (item == null) {
                        item = new IndexAccumulator(indexName, rs.getBoolean("is_unique"));
                        accumulator.put(indexName, item);
                    }
                    item.columnNames.add(columnName);
                }
            }
        } catch (SQLException e) {
            log.warn("KingbaseES 索引采集降级为空: {}.{} - {}", effectiveSchema, effectiveTable,
                    e.getMessage());
            return new ArrayList<>();
        }
        for (IndexAccumulator item : accumulator.values()) {
            List<String> sortOrders = new ArrayList<>();
            for (int i = 0; i < item.columnNames.size(); i++) {
                sortOrders.add("ASC");
            }
            indexes.add(IndexMeta.builder()
                    .indexName(item.indexName)
                    .indexType(item.unique ? "UNIQUE" : "NORMAL")
                    .columnNames(item.columnNames)
                    .sortOrders(sortOrders)
                    .unique(item.unique)
                    .build());
        }
        indexes.sort(Comparator.comparing(IndexMeta::getIndexName,
                Comparator.nullsLast(String::compareTo)));
        return indexes;
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        String effectiveSchema = resolveSchema(conn, schema);
        String effectiveTable = resolveTableName(conn, effectiveSchema, tableName);
        List<ColumnMeta> columns = extractColumns(conn, effectiveSchema, effectiveTable);
        List<String> primaryKeyColumns = readPrimaryKeyColumns(conn, effectiveSchema, effectiveTable);
        TableMeta.PrimaryKeyMeta primaryKey = null;
        if (!primaryKeyColumns.isEmpty()) {
            primaryKey = TableMeta.PrimaryKeyMeta.builder()
                    .constraintName(readPrimaryKeyName(conn, effectiveSchema, effectiveTable))
                    .columnNames(primaryKeyColumns)
                    .build();
        }
        return TableMeta.builder()
                .schemaName(effectiveSchema)
                .tableName(effectiveTable)
                .columns(columns)
                .primaryKey(primaryKey)
                .indexes(extractIndexes(conn, effectiveSchema, effectiveTable))
                .build();
    }

    private String readPrimaryKeyName(Connection conn, String schema, String tableName) {
        String sql = "SELECT tc.constraint_name "
                + "FROM information_schema.table_constraints tc "
                + "WHERE tc.table_schema = ? AND tc.table_name = ? "
                + "AND tc.constraint_type = 'PRIMARY KEY'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("constraint_name");
                }
            }
        } catch (SQLException e) {
            log.debug("KingbaseES 主键名采集降级为空: {}.{} - {}", schema, tableName, e.getMessage());
        }
        return null;
    }

    private List<String> readPrimaryKeyColumns(Connection conn, String schema, String tableName) {
        List<String> columns = new ArrayList<>();
        String sql = "SELECT kcu.column_name "
                + "FROM information_schema.table_constraints tc "
                + "JOIN information_schema.key_column_usage kcu "
                + "  ON kcu.constraint_name = tc.constraint_name "
                + " AND kcu.table_schema = tc.table_schema "
                + " AND kcu.table_name = tc.table_name "
                + "WHERE tc.table_schema = ? AND tc.table_name = ? "
                + "AND tc.constraint_type = 'PRIMARY KEY' "
                + "ORDER BY kcu.ordinal_position";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String column = rs.getString("column_name");
                    if (!isBlank(column)) {
                        columns.add(column);
                    }
                }
            }
        } catch (SQLException e) {
            log.warn("KingbaseES 主键采集降级为空: {}.{} - {}", schema, tableName, e.getMessage());
        }
        return columns;
    }

    private String resolveSchema(Connection conn, String schema) {
        if (!isBlank(schema)) {
            return schema;
        }
        try {
            String current = conn.getSchema();
            if (!isBlank(current)) {
                return current;
            }
        } catch (SQLException ignored) {
            // 驱动不支持 getSchema 时退化为 public 的大写形式（Oracle 兼容模式）
        }
        return "PUBLIC";
    }

    /**
     * Oracle 兼容模式下未加引号的标识符折叠为大写，调用方传入的小写表名需要还原为实际名，
     * 否则 information_schema 查询返回空结果。
     */
    private String resolveTableName(Connection conn, String schema, String tableName) {
        if (isBlank(tableName)) {
            return tableName;
        }
        String sql = "SELECT table_name FROM information_schema.tables "
                + "WHERE table_schema = ? AND upper(table_name) = upper(?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("table_name");
                }
            }
        } catch (SQLException e) {
            log.debug("KingbaseES 表名解析降级为原值: {}.{} - {}", schema, tableName, e.getMessage());
        }
        return tableName;
    }

    private boolean isUserDefined(String dataType) {
        return dataType != null && "USER-DEFINED".equalsIgnoreCase(dataType.trim());
    }

    /** 把 udt_name（如 {@code varchar}、{@code numeric}、{@code bpchar}）还原为可读类型名。 */
    private String normalizeTypeName(String udtName) {
        if (udtName == null || udtName.trim().isEmpty()) {
            return "VARCHAR";
        }
        String name = udtName.trim().toUpperCase(Locale.ROOT);
        switch (name) {
            case "BPCHAR":
                return "CHAR";
            case "INT4":
                return "INTEGER";
            case "INT8":
                return "BIGINT";
            case "INT2":
                return "SMALLINT";
            case "FLOAT4":
                return "REAL";
            case "FLOAT8":
                return "DOUBLE PRECISION";
            case "BOOL":
                return "BOOLEAN";
            case "TIMESTAMPTZ":
                return "TIMESTAMP WITH TIME ZONE";
            case "TIMETZ":
                return "TIME WITH TIME ZONE";
            case "BYTEA":
                return "BYTEA";
            default:
                return name;
        }
    }

    private boolean isCharacterType(int jdbcType) {
        return jdbcType == Types.CHAR || jdbcType == Types.VARCHAR || jdbcType == Types.LONGVARCHAR
                || jdbcType == Types.NCHAR || jdbcType == Types.NVARCHAR
                || jdbcType == Types.LONGNVARCHAR;
    }

    private boolean isDecimalType(int jdbcType) {
        return jdbcType == Types.NUMERIC || jdbcType == Types.DECIMAL;
    }

    private int toJdbcType(String typeName) {
        String name = typeName.toUpperCase(Locale.ROOT);
        if (name.startsWith("VARCHAR") || name.startsWith("CHARACTER VARYING")
                || name.startsWith("NVARCHAR")) {
            return Types.VARCHAR;
        }
        switch (name) {
            case "CHAR":
            case "BPCHAR":
                return Types.CHAR;
            case "TEXT":
            case "CLOB":
                return Types.LONGVARCHAR;
            case "SMALLINT":
            case "INT2":
                return Types.SMALLINT;
            case "INTEGER":
            case "INT":
            case "INT4":
                return Types.INTEGER;
            case "BIGINT":
            case "INT8":
                return Types.BIGINT;
            case "NUMERIC":
            case "DECIMAL":
            case "NUMBER":
                return Types.NUMERIC;
            case "REAL":
            case "FLOAT4":
                return Types.REAL;
            case "DOUBLE PRECISION":
            case "FLOAT8":
                return Types.DOUBLE;
            case "BOOLEAN":
            case "BOOL":
                return Types.BOOLEAN;
            case "DATE":
                return Types.DATE;
            case "TIME":
            case "TIME WITHOUT TIME ZONE":
                return Types.TIME;
            case "TIME WITH TIME ZONE":
                return Types.TIME_WITH_TIMEZONE;
            case "TIMESTAMP":
            case "TIMESTAMP WITHOUT TIME ZONE":
                return Types.TIMESTAMP;
            case "TIMESTAMP WITH TIME ZONE":
                return Types.TIMESTAMP_WITH_TIMEZONE;
            case "BYTEA":
            case "BLOB":
            case "BINARY":
            case "VARBINARY":
                return Types.VARBINARY;
            default:
                return Types.OTHER;
        }
    }

    private String toBridgeType(int jdbcType) {
        switch (jdbcType) {
            case Types.BIT:
            case Types.BOOLEAN:
                return "BOOLEAN";
            case Types.TINYINT:
            case Types.SMALLINT:
            case Types.INTEGER:
                return "INTEGER";
            case Types.BIGINT:
                return "LONG";
            case Types.FLOAT:
            case Types.REAL:
            case Types.DOUBLE:
            case Types.NUMERIC:
            case Types.DECIMAL:
                return "DECIMAL";
            case Types.CHAR:
            case Types.VARCHAR:
            case Types.NCHAR:
            case Types.NVARCHAR:
                return "VARCHAR";
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
            case Types.CLOB:
            case Types.NCLOB:
                return "CLOB";
            case Types.DATE:
                return "DATE";
            case Types.TIME:
            case Types.TIME_WITH_TIMEZONE:
                return "TIME";
            case Types.TIMESTAMP:
            case Types.TIMESTAMP_WITH_TIMEZONE:
                return "TIMESTAMP";
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
            case Types.BLOB:
                return "BLOB";
            case Types.ARRAY:
                return "ARRAY";
            default:
                return "OTHER";
        }
    }

    private boolean containsIgnoreCase(List<String> values, String target) {
        if (values == null || target == null) {
            return false;
        }
        for (String value : values) {
            if (value != null && value.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private Integer getIntOrNull(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        if (rs.wasNull()) {
            return null;
        }
        if (value > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (value < Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return (int) value;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static final class IndexAccumulator {
        private final String indexName;
        private final boolean unique;
        private final List<String> columnNames = new ArrayList<>();

        private IndexAccumulator(String indexName, boolean unique) {
            this.indexName = indexName;
            this.unique = unique;
        }
    }
}
