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
 * 瀚高（HighGo）元数据采集器
 *
 * 瀚高数据库基于 PostgreSQL 内核，元数据采集使用 PostgreSQL 系统视图：
 * - 表列表：information_schema.tables + pg_catalog.obj_description
 * - 列定义：information_schema.columns
 * - 主键：information_schema.table_constraints + information_schema.key_column_usage
 * - 索引：pg_catalog.pg_index + pg_catalog.pg_class
 *
 * 版本兼容策略（适配 PostgreSQL 10/12/14/16 及瀚高各版本）：
 * - 优先使用 information_schema 标准视图（各版本通用）
 * - collation_name 列自 PostgreSQL 8.3 起可用；若个别定制内核不支持，
 *   执行失败时自动降级为不含该列的基础查询并输出 WARN 日志
 */
@Slf4j
@Component
public class HighGoMetadataExtractor implements MetadataExtractor {

    /**
     * 完整列查询（含 collation_name，自 PostgreSQL 8.3 / 瀚高各版本可用）
     */
    private static final String COLUMN_SQL_FULL =
            "SELECT column_name, data_type, character_maximum_length, " +
            "numeric_precision, numeric_scale, is_nullable, column_default, " +
            "ordinal_position, udt_name, collation_name " +
            "FROM information_schema.columns " +
            "WHERE table_schema = ? AND table_name = ? " +
            "ORDER BY ordinal_position";

    /** 基础列查询（不含 collation_name，用于个别不支持该列的定制内核降级） */
    private static final String COLUMN_SQL_BASIC =
            "SELECT column_name, data_type, character_maximum_length, " +
            "numeric_precision, numeric_scale, is_nullable, column_default, " +
            "ordinal_position, udt_name " +
            "FROM information_schema.columns " +
            "WHERE table_schema = ? AND table_name = ? " +
            "ORDER BY ordinal_position";

    @Override
    public String getDbType() {
        return "HIGHGO";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT t.table_name, " +
                "obj_description((quote_ident(t.table_schema) || '.' || quote_ident(t.table_name))::regclass::oid) AS table_comment, " +
                "pg_class.reltuples::bigint AS estimated_rows " +
                "FROM information_schema.tables t " +
                "LEFT JOIN pg_catalog.pg_class ON pg_class.relname = t.table_name " +
                "LEFT JOIN pg_catalog.pg_namespace ON pg_namespace.oid = pg_class.relnamespace AND pg_namespace.nspname = t.table_schema " +
                "WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE' " +
                "ORDER BY t.table_name";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString("table_name"))
                            .comment(rs.getString("table_comment"))
                            .estimatedRowCount(rs.getLong("estimated_rows"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("瀚高 表列表采集失败: schema={}", schema, e);
        }

        log.info("瀚高 采集到 {} 张表 (schema={})", tables.size(), schema);
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<String> pkColumns = getPrimaryKeyColumns(conn, schema, tableName);

        // 优先使用含 collation_name 的完整查询；失败时降级为基础查询
        try {
            return queryColumns(conn, schema, tableName, pkColumns, COLUMN_SQL_FULL, true);
        } catch (SQLException e) {
            log.warn("瀚高列查询失败（当前版本可能不支持 collation_name 列），降级为基础列查询: {}.{} - {}",
                    schema, tableName, e.getMessage());
            try {
                return queryColumns(conn, schema, tableName, pkColumns, COLUMN_SQL_BASIC, false);
            } catch (SQLException ex) {
                log.error("瀚高 列定义采集失败: {}.{}", schema, tableName, ex);
            }
        }

        return new ArrayList<>();
    }

    /**
     * 执行列定义查询
     *
     * @param withCollation SQL 中是否包含 collation_name 列
     */
    private List<ColumnMeta> queryColumns(Connection conn, String schema, String tableName,
                                          List<String> pkColumns, String sql,
                                          boolean withCollation) throws SQLException {
        List<ColumnMeta> columns = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String columnName = rs.getString("column_name");
                    String dataType = rs.getString("udt_name");

                    ColumnMeta.ColumnMetaBuilder builder = ColumnMeta.builder()
                            .columnName(columnName)
                            .originalTypeName(buildOriginalTypeName(dataType, rs))
                            .jdbcType(mapHighGoTypeToJdbc(dataType))
                            .bridgeType(mapHighGoTypeToBridge(dataType))
                            .precision(getIntOrNull(rs, "numeric_precision"))
                            .scale(getIntOrNull(rs, "numeric_scale"))
                            .charMaxLength(getIntOrNull(rs, "character_maximum_length"))
                            .nullable("YES".equals(rs.getString("is_nullable")))
                            .defaultValue(trimOrNull(rs.getString("column_default")))
                            .primaryKey(pkColumns.contains(columnName))
                            .autoIncrement(isAutoIncrement(rs.getString("column_default")))
                            .ordinalPosition(rs.getInt("ordinal_position"));

                    // 排序规则：仅当查询中包含 collation_name 列时读取
                    if (withCollation) {
                        builder.collation(rs.getString("collation_name"));
                    }

                    columns.add(builder.build());
                }
            }
        }
        return columns;
    }

    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        List<IndexMeta> indexes = new ArrayList<>();

        String sql = "SELECT i.indexname, ix.indisunique, a.attname AS column_name " +
                "FROM pg_catalog.pg_indexes i " +
                "JOIN pg_catalog.pg_class c ON c.relname = i.indexname " +
                "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace AND n.nspname = i.schemaname " +
                "JOIN pg_catalog.pg_index ix ON ix.indexrelid = c.oid " +
                "JOIN pg_catalog.pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = ANY(ix.indkey) " +
                "WHERE i.schemaname = ? AND i.tablename = ? " +
                "AND i.indexname NOT IN (" +
                "  SELECT conname FROM pg_catalog.pg_constraint " +
                "  WHERE conrelid = (quote_ident(?) || '.' || quote_ident(?))::regclass AND contype = 'p'" +
                ") " +
                "ORDER BY i.indexname, a.attnum";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            ps.setString(3, schema);
            ps.setString(4, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                String currentIndex = null;
                IndexMeta.IndexMetaBuilder builder = null;
                List<String> cols = new ArrayList<>();
                List<String> orders = new ArrayList<>();
                boolean unique = false;

                while (rs.next()) {
                    String indexName = rs.getString("indexname");

                    if (!indexName.equals(currentIndex)) {
                        if (currentIndex != null) {
                            indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                        }
                        currentIndex = indexName;
                        cols = new ArrayList<>();
                        orders = new ArrayList<>();
                        unique = rs.getBoolean("indisunique");
                        builder = IndexMeta.builder().indexName(indexName);
                    }

                    cols.add(rs.getString("column_name"));
                    orders.add("ASC");
                }

                if (currentIndex != null) {
                    indexes.add(builder.columnNames(cols).sortOrders(orders).unique(unique).build());
                }
            }
        } catch (SQLException e) {
            log.error("瀚高 索引采集失败: {}.{}", schema, tableName, e);
        }

        return indexes;
    }

    private List<String> getPrimaryKeyColumns(Connection conn, String schema, String tableName) {
        List<String> pkColumns = new ArrayList<>();
        String sql = "SELECT kcu.column_name " +
                "FROM information_schema.table_constraints tc " +
                "JOIN information_schema.key_column_usage kcu " +
                "  ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema " +
                "WHERE tc.table_schema = ? AND tc.table_name = ? AND tc.constraint_type = 'PRIMARY KEY' " +
                "ORDER BY kcu.ordinal_position";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pkColumns.add(rs.getString("column_name"));
                }
            }
        } catch (SQLException e) {
            log.error("瀚高 主键采集失败: {}.{}", schema, tableName, e);
        }
        return pkColumns;
    }

    private String buildOriginalTypeName(String udtName, ResultSet rs) throws SQLException {
        Integer charMaxLen = getIntOrNull(rs, "character_maximum_length");
        Integer precision = getIntOrNull(rs, "numeric_precision");
        Integer scale = getIntOrNull(rs, "numeric_scale");

        if (charMaxLen != null && charMaxLen > 0) {
            return udtName.toUpperCase() + "(" + charMaxLen + ")";
        }
        if (precision != null && scale != null
                && ("numeric".equalsIgnoreCase(udtName) || "decimal".equalsIgnoreCase(udtName))) {
            return udtName.toUpperCase() + "(" + precision + "," + scale + ")";
        }
        if (precision != null && ("numeric".equals(udtName) || "decimal".equals(udtName))) {
            return udtName.toUpperCase() + "(" + precision + ")";
        }
        return udtName.toUpperCase();
    }

    private int mapHighGoTypeToJdbc(String dataType) {
        switch (dataType) {
            case "int2": case "smallint": return Types.SMALLINT;
            case "int4": case "integer": case "serial": return Types.INTEGER;
            case "int8": case "bigint": case "bigserial": return Types.BIGINT;
            case "float4": case "real": return Types.REAL;
            case "float8": case "double precision": return Types.DOUBLE;
            case "numeric": case "decimal": return Types.DECIMAL;
            case "varchar": case "text": case "name": case "bpchar": return Types.VARCHAR;
            case "char": return Types.CHAR;
            case "date": return Types.DATE;
            case "time": case "timetz": return Types.TIME;
            case "timestamp": case "timestamptz": return Types.TIMESTAMP;
            case "bool": return Types.BOOLEAN;
            case "bytea": return Types.BINARY;
            case "json": case "jsonb": return Types.OTHER;
            case "uuid": return Types.OTHER;
            default: return Types.OTHER;
        }
    }

    private String mapHighGoTypeToBridge(String dataType) {
        switch (dataType) {
            case "int2": case "smallint": return "INTEGER";
            case "int4": case "integer": case "serial": return "INTEGER";
            case "int8": case "bigint": case "bigserial": return "LONG";
            case "float4": case "real": case "float8": case "double precision": return "DECIMAL";
            case "numeric": case "decimal": return "DECIMAL";
            case "varchar": case "text": case "name": case "bpchar": case "char": return "VARCHAR";
            case "date": return "DATE";
            case "time": case "timetz": return "TIME";
            case "timestamp": case "timestamptz": return "TIMESTAMP";
            case "bool": return "BOOLEAN";
            case "bytea": return "BLOB";
            case "json": case "jsonb": return "OTHER";
            case "uuid": return "OTHER";
            default: return "OTHER";
        }
    }

    private boolean isAutoIncrement(String columnDefault) {
        if (columnDefault == null) return false;
        String upper = columnDefault.toUpperCase();
        return upper.contains("NEXTVAL") || upper.contains("SERIAL");
    }

    /**
     * Reads a nullable integer metadata column.
     *
     * <p>PostgreSQL-family catalogs report very large or unbounded sizes that can
     * exceed the {@code int} range; a plain {@code getInt} throws and aborts the
     * whole column extraction. Values outside the range are clamped so one unusual
     * declaration cannot drop every column of the table.</p>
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

    private String trimOrNull(String value) {
        return value != null ? value.trim() : null;
    }
}
