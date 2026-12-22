package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers.matches;
import static com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers.pattern;

/**
 * 基于 JDBC {@link DatabaseMetaData} 的通用结构采集器。
 *
 * <p>该实现只使用 JDBC 标准元数据方法：{@code getTables}、{@code getColumns}、
 * {@code getPrimaryKeys} 与 {@code getIndexInfo}。它适合已有合规 JDBC 驱动、但尚无
 * 专有数据字典适配器的数据库。表注释、列注释、自增标记和索引列顺序依赖驱动是否返回
 * 标准字段；行数估算、分区、表达式索引、检查约束、外键及数据库特有类型属性不在本实现
 * 的保证范围内。</p>
 *
 * <p>MySQL、Oracle 与 HighGo 保留现有专用采集器，避免丢失各自数据字典提供的增强信息。</p>
 */
@Slf4j
public abstract class GenericJdbcMetadataExtractor implements MetadataExtractor {

    private static final String[] TABLE_TYPES = {"TABLE"};

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        try {
            String effectiveSchema = resolveSchema(conn, schema);
            DatabaseMetaData metaData = conn.getMetaData();
            String catalog = resolveCatalog(conn, effectiveSchema);
            String schemaPattern = pattern(effectiveSchema, metaData.getSearchStringEscape());
            try (ResultSet rs = metaData.getTables(catalog, schemaPattern, "%", TABLE_TYPES)) {
                while (rs.next()) {
                    if (!matches(rs, catalog, effectiveSchema, null)) continue;
                    String tableName = rs.getString("TABLE_NAME");
                    if (isBlank(tableName)) {
                        continue;
                    }
                    tables.add(TableMeta.builder()
                            .schemaName(firstNonBlank(rs.getString("TABLE_SCHEM"), effectiveSchema))
                            .tableName(tableName)
                            .comment(rs.getString("REMARKS"))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("{} JDBC 表列表采集失败: schema={}", getDbType(), schema, e);
        }
        tables.sort(Comparator.comparing(TableMeta::getTableName, Comparator.nullsLast(String::compareTo)));
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        try {
            String effectiveSchema = resolveSchema(conn, schema);
            return extractColumns(conn, effectiveSchema, tableName,
                    readPrimaryKey(conn, effectiveSchema, tableName));
        } catch (SQLException e) {
            log.error("{} JDBC 列定义采集失败: {}.{}", getDbType(), schema, tableName, e);
            return new ArrayList<>();
        }
    }

    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        try {
            String effectiveSchema = resolveSchema(conn, schema);
            return extractIndexes(conn, effectiveSchema, tableName,
                    readPrimaryKey(conn, effectiveSchema, tableName));
        } catch (SQLException e) {
            log.error("{} JDBC 索引采集失败: {}.{}", getDbType(), schema, tableName, e);
            return new ArrayList<>();
        }
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        try {
            String effectiveSchema = resolveSchema(conn, schema);
            TableMeta.PrimaryKeyMeta primaryKey = readPrimaryKey(conn, effectiveSchema, tableName);
            String comment = readTableRemark(conn, effectiveSchema, tableName);
            List<IndexMeta> indexes = extractIndexes(conn, effectiveSchema, tableName, primaryKey);
            return TableMeta.builder()
                    .schemaName(effectiveSchema)
                    .tableName(tableName)
                    .comment(comment)
                    .columns(extractColumns(conn, effectiveSchema, tableName, primaryKey))
                    .primaryKey(primaryKey)
                    .indexes(indexes)
                    .build();
        } catch (SQLException e) {
            log.error("{} JDBC 完整表元数据采集失败: {}.{}", getDbType(), schema, tableName, e);
            return TableMeta.builder()
                    .schemaName(schema)
                    .tableName(tableName)
                    .columns(Collections.emptyList())
                    .indexes(Collections.emptyList())
                    .build();
        }
    }

    /** 仅在驱动能可靠提供时间小数秒精度的方言中启用，避免误解其他方言的 TIMESTAMP。 */
    protected boolean hasTemporalScale(int jdbcType) {
        return false;
    }

    /**
     * JDBC catalog 参数。默认不限定 catalog，以兼容没有 catalog 概念的驱动；
     * SQL Server 等有 catalog 语义的实现可覆盖该方法。
     */
    protected String resolveCatalog(Connection conn, String schema) throws SQLException {
        return null;
    }

    /**
     * 使用调用方传入的 schema；未传入时尝试使用 JDBC 连接当前 schema。
     */
    protected String resolveSchema(Connection conn, String schema) throws SQLException {
        if (!isBlank(schema)) {
            return schema;
        }
        try {
            return conn.getSchema();
        } catch (java.sql.SQLFeatureNotSupportedException ignored) {
            return null;
        }
    }

    private List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName,
                                             TableMeta.PrimaryKeyMeta primaryKey) throws SQLException {
        List<ColumnMeta> columns = new ArrayList<>();
        Set<String> primaryKeyColumns = new HashSet<>();
        if (primaryKey != null && primaryKey.getColumnNames() != null) {
            primaryKeyColumns.addAll(primaryKey.getColumnNames());
        }

        DatabaseMetaData metaData = conn.getMetaData();
        String catalog = resolveCatalog(conn, schema);
        String escape = metaData.getSearchStringEscape();
        try (ResultSet rs = metaData.getColumns(catalog, pattern(schema, escape), pattern(tableName, escape), "%")) {
            while (rs.next()) {
                if (!matches(rs, catalog, schema, tableName)) continue;
                int jdbcType = rs.getInt("DATA_TYPE");
                String columnName = rs.getString("COLUMN_NAME");
                Integer columnSize = getIntOrNull(rs, "COLUMN_SIZE");
                boolean characterType = isCharacterType(jdbcType);
                boolean decimalType = isDecimalType(jdbcType);
                boolean binaryType = isBinaryType(jdbcType);
                String nullableValue = rs.getString("IS_NULLABLE");
                boolean nullable = nullableValue != null
                        ? !"NO".equalsIgnoreCase(nullableValue)
                        : rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;

                columns.add(ColumnMeta.builder()
                        .columnName(columnName)
                        .originalTypeName(firstNonBlank(rs.getString("TYPE_NAME"), "OTHER"))
                        .jdbcType(jdbcType)
                        .bridgeType(toBridgeType(jdbcType))
                        // JDBC COLUMN_SIZE for INTEGER and temporal types is a display
                        // size, not a declared SQL precision. Treating it as precision
                        // produces invalid expressions such as INT4(10) and
                        // TIMESTAMP(29,6) in the mapping engine.
                        .precision(decimalType || binaryType ? columnSize : null)
                        .scale(decimalType || hasTemporalScale(jdbcType) ? getIntOrNull(rs, "DECIMAL_DIGITS") : null)
                        .charMaxLength(characterType ? columnSize : null)
                        .nullable(nullable)
                        .defaultValue(rs.getString("COLUMN_DEF"))
                        .comment(rs.getString("REMARKS"))
                        .primaryKey(primaryKeyColumns.contains(columnName))
                        .autoIncrement("YES".equalsIgnoreCase(rs.getString("IS_AUTOINCREMENT")))
                        .ordinalPosition(getIntOrNull(rs, "ORDINAL_POSITION"))
                        .build());
            }
        }
        columns.sort(Comparator.comparing(ColumnMeta::getOrdinalPosition, Comparator.nullsLast(Integer::compareTo)));
        return columns;
    }

    private List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName,
                                            TableMeta.PrimaryKeyMeta primaryKey) {
        Map<String, IndexAccumulator> indexes = new LinkedHashMap<>();
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getIndexInfo(resolveCatalog(conn, schema), schema, tableName, false, false)) {
                while (rs.next()) {
                    int indexType = rs.getInt("TYPE");
                    String indexName = rs.getString("INDEX_NAME");
                    String columnName = rs.getString("COLUMN_NAME");
                    // tableIndexStatistic 不是实际索引；表达式索引在标准 JDBC 结果中没有列名，不能安全重建。
                    if (indexType == DatabaseMetaData.tableIndexStatistic || isBlank(indexName) || isBlank(columnName)) {
                        continue;
                    }
                    IndexAccumulator index = indexes.get(indexName);
                    if (index == null) {
                        index = new IndexAccumulator(indexName, !rs.getBoolean("NON_UNIQUE"), indexType);
                        indexes.put(indexName, index);
                    }
                    index.addColumn(columnName, rs.getString("ASC_OR_DESC"), getIntOrNull(rs, "ORDINAL_POSITION"));
                }
            }
        } catch (SQLException e) {
            log.warn("{} JDBC 索引采集降级为空: {}.{} - {}", getDbType(), schema, tableName, e.getMessage());
            return new ArrayList<>();
        }

        List<IndexMeta> result = new ArrayList<>();
        for (IndexAccumulator index : indexes.values()) {
            if (isPrimaryKeyIndex(index, primaryKey)) {
                continue;
            }
            result.add(index.toMeta());
        }
        result.sort(Comparator.comparing(IndexMeta::getIndexName, Comparator.nullsLast(String::compareTo)));
        return result;
    }

    private TableMeta.PrimaryKeyMeta readPrimaryKey(Connection conn, String schema, String tableName) {
        List<IndexedColumn> columns = new ArrayList<>();
        String constraintName = null;
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getPrimaryKeys(resolveCatalog(conn, schema), schema, tableName)) {
                while (rs.next()) {
                    String columnName = rs.getString("COLUMN_NAME");
                    if (isBlank(columnName)) {
                        continue;
                    }
                    if (constraintName == null) {
                        constraintName = rs.getString("PK_NAME");
                    }
                    columns.add(new IndexedColumn(columnName, getIntOrNull(rs, "KEY_SEQ"), null));
                }
            }
        } catch (SQLException e) {
            log.warn("{} JDBC 主键采集降级为空: {}.{} - {}", getDbType(), schema, tableName, e.getMessage());
            return null;
        }
        if (columns.isEmpty()) {
            return null;
        }
        Collections.sort(columns);
        List<String> columnNames = new ArrayList<>();
        for (IndexedColumn column : columns) {
            columnNames.add(column.columnName);
        }
        return TableMeta.PrimaryKeyMeta.builder()
                .constraintName(constraintName)
                .columnNames(columnNames)
                .build();
    }

    private String readTableRemark(Connection conn, String schema, String tableName) {
        try {
            DatabaseMetaData metaData = conn.getMetaData();
            String catalog = resolveCatalog(conn, schema);
            String escape = metaData.getSearchStringEscape();
            try (ResultSet rs = metaData.getTables(catalog, pattern(schema, escape), pattern(tableName, escape), TABLE_TYPES)) {
                while (rs.next()) {
                    if (matches(rs, catalog, schema, tableName)) {
                        return rs.getString("REMARKS");
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("{} JDBC 表备注采集降级为空: {}.{} - {}", getDbType(), schema, tableName, e.getMessage());
        }
        return null;
    }

    private boolean isPrimaryKeyIndex(IndexAccumulator index, TableMeta.PrimaryKeyMeta primaryKey) {
        if (primaryKey == null || primaryKey.getColumnNames() == null || primaryKey.getColumnNames().isEmpty()) {
            return false;
        }
        if (!isBlank(primaryKey.getConstraintName())
                && primaryKey.getConstraintName().equalsIgnoreCase(index.indexName)) {
            return true;
        }
        return index.unique && primaryKey.getColumnNames().equals(index.getColumnNames());
    }

    private boolean isCharacterType(int jdbcType) {
        return jdbcType == Types.CHAR || jdbcType == Types.VARCHAR || jdbcType == Types.LONGVARCHAR
                || jdbcType == Types.NCHAR || jdbcType == Types.NVARCHAR || jdbcType == Types.LONGNVARCHAR;
    }

    private boolean isDecimalType(int jdbcType) {
        return jdbcType == Types.NUMERIC || jdbcType == Types.DECIMAL;
    }

    private boolean isBinaryType(int jdbcType) {
        return jdbcType == Types.BINARY || jdbcType == Types.VARBINARY || jdbcType == Types.LONGVARBINARY;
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

    /**
     * Reads a nullable integer metadata column.
     *
     * <p>JDBC catalogs can report sizes larger than {@code Integer.MAX_VALUE}
     * (for example unbounded large-object columns); a plain {@code getInt} throws
     * and aborts the whole column extraction. Values outside the range are clamped
     * so one unusual declaration cannot drop every column of the table.</p>
     */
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

    private String firstNonBlank(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static final class IndexAccumulator {
        private final String indexName;
        private final boolean unique;
        private final int indexType;
        private final List<IndexedColumn> columns = new ArrayList<>();

        private IndexAccumulator(String indexName, boolean unique, int indexType) {
            this.indexName = indexName;
            this.unique = unique;
            this.indexType = indexType;
        }

        private void addColumn(String columnName, String sortOrder, Integer ordinalPosition) {
            columns.add(new IndexedColumn(columnName, ordinalPosition,
                    "D".equalsIgnoreCase(sortOrder) ? "DESC" : "ASC"));
        }

        private List<String> getColumnNames() {
            Collections.sort(columns);
            List<String> names = new ArrayList<>();
            for (IndexedColumn column : columns) {
                names.add(column.columnName);
            }
            return names;
        }

        private IndexMeta toMeta() {
            Collections.sort(columns);
            List<String> names = new ArrayList<>();
            List<String> sortOrders = new ArrayList<>();
            for (IndexedColumn column : columns) {
                names.add(column.columnName);
                sortOrders.add(column.sortOrder == null ? "ASC" : column.sortOrder);
            }
            return IndexMeta.builder()
                    .indexName(indexName)
                    .indexType(indexTypeName(indexType, unique))
                    .columnNames(names)
                    .sortOrders(sortOrders)
                    .unique(unique)
                    .build();
        }

        private String indexTypeName(int value, boolean unique) {
            if (unique) {
                return "UNIQUE";
            }
            if (value == DatabaseMetaData.tableIndexClustered) {
                return "CLUSTERED";
            }
            if (value == DatabaseMetaData.tableIndexHashed) {
                return "HASHED";
            }
            return "NORMAL";
        }
    }

    private static final class IndexedColumn implements Comparable<IndexedColumn> {
        private final String columnName;
        private final Integer ordinalPosition;
        private final String sortOrder;

        private IndexedColumn(String columnName, Integer ordinalPosition, String sortOrder) {
            this.columnName = columnName;
            this.ordinalPosition = ordinalPosition;
            this.sortOrder = sortOrder;
        }

        @Override
        public int compareTo(IndexedColumn other) {
            int thisPosition = ordinalPosition == null ? Integer.MAX_VALUE : ordinalPosition;
            int otherPosition = other.ordinalPosition == null ? Integer.MAX_VALUE : other.ordinalPosition;
            int positionComparison = Integer.compare(thisPosition, otherPosition);
            return positionComparison != 0 ? positionComparison : columnName.compareTo(other.columnName);
        }
    }
}
