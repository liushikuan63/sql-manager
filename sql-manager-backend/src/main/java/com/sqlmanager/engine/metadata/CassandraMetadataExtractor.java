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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Cassandra metadata extractor (DBX-05).
 *
 * <p>Cassandra is reached through the third-party {@code cassandra-jdbc-wrapper} (DataStax Java
 * driver underneath). Verified on Cassandra 4.1.12 with wrapper 4.14.0:</p>
 *
 * <ul>
 *   <li>{@code DatabaseMetaData.getColumns/getPrimaryKeys/getTables} return <b>empty</b> result
 *       sets, so the catalog must be read from {@code system_schema}.</li>
 *   <li>{@code system_schema.columns.kind} distinguishes {@code partition_key},
 *       {@code clustering}, {@code regular} and {@code static}; the primary key is
 *       partition keys (ordered by {@code position}) followed by clustering columns. There is no
 *       separate unique constraint and no foreign key.</li>
 *   <li>{@code position} is {@code -1} for regular columns, so it cannot be used as an ordinal
 *       for the whole table; partition/clustering positions are the only meaningful order.</li>
 *   <li>{@code varchar} is reported back as {@code text} — Cassandra treats them as the same
 *       type, so the declared type must not be "corrected".</li>
 * </ul>
 *
 * <p>Capability boundary: no JOIN, no cross-partition transaction, no secondary index migration,
 * and a row's identity is its primary key. Reported as L1 (structure) only.</p>
 */
@Component
@Slf4j
public class CassandraMetadataExtractor implements MetadataExtractor {

    @Override
    public String getDbType() {
        return "CASSANDRA";
    }

    @Override
    public List<TableMeta> extractTables(Connection conn, String schema) {
        List<TableMeta> tables = new ArrayList<>();
        String sql = "SELECT table_name FROM system_schema.tables WHERE keyspace_name = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(TableMeta.builder()
                            .schemaName(schema)
                            .tableName(rs.getString(1))
                            .build());
                }
            }
        } catch (SQLException e) {
            log.error("Cassandra 表列表采集失败: keyspace={}", schema, e);
        }
        tables.sort(Comparator.comparing(TableMeta::getTableName, Comparator.nullsLast(String::compareTo)));
        return tables;
    }

    @Override
    public List<ColumnMeta> extractColumns(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = new ArrayList<>();
        String sql = "SELECT column_name, kind, position, type, clustering_order "
                + "FROM system_schema.columns WHERE keyspace_name = ? AND table_name = ?";
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Row(rs.getString("column_name"), rs.getString("kind"),
                            rs.getInt("position"), rs.getString("type")));
                }
            }
        } catch (SQLException e) {
            log.error("Cassandra 列定义采集失败: {}.{}", schema, tableName, e);
            return columns;
        }
        // system_schema returns rows in no guaranteed order (observed alphabetical on 4.1.12), so
        // the physical order is rebuilt: partition keys by position, then clustering by position,
        // then regular columns alphabetically.
        rows.sort(Comparator
                .comparingInt((Row row) -> kindRank(row.kind))
                .thenComparingInt(row -> isKeyKind(row.kind) ? row.position : 0)
                .thenComparing(row -> row.name));
        int ordinal = 0;
        for (Row row : rows) {
            columns.add(ColumnMeta.builder()
                    .columnName(row.name)
                    .originalTypeName(row.type)
                    .jdbcType(mapType(row.type))
                    .bridgeType(bridgeType(row.type))
                    // Cassandra has no declared length/precision for most types; DECIMAL
                    // is arbitrary precision and must not be pinned to a default.
                    .nullable(true)
                    .primaryKey(isKeyKind(row.kind))
                    .autoIncrement(false)
                    .ordinalPosition(++ordinal)
                    .build());
        }
        return columns;
    }

    private int kindRank(String kind) {
        if (kind == null) return 2;
        switch (kind.toLowerCase(Locale.ROOT)) {
            case "partition_key": return 0;
            case "clustering": return 1;
            default: return 2;
        }
    }

    private static final class Row {
        private final String name;
        private final String kind;
        private final int position;
        private final String type;

        private Row(String name, String kind, int position, String type) {
            this.name = name;
            this.kind = kind;
            this.position = position;
            this.type = type;
        }
    }

    /**
     * Secondary indexes are declared separately ({@code system_schema.indexes}); they are not part
     * of the row identity and are not migrated, so the list is explicitly empty rather than
     * silently dropping discovered indexes.
     */
    @Override
    public List<IndexMeta> extractIndexes(Connection conn, String schema, String tableName) {
        return new ArrayList<>();
    }

    @Override
    public TableMeta extractFullTable(Connection conn, String schema, String tableName) {
        List<ColumnMeta> columns = extractColumns(conn, schema, tableName);
        TableMeta.PrimaryKeyMeta primaryKey = readPrimaryKey(conn, schema, tableName);
        return TableMeta.builder()
                .schemaName(schema)
                .tableName(tableName)
                .columns(columns)
                .primaryKey(primaryKey)
                .indexes(new ArrayList<>())
                .build();
    }

    /**
     * Primary key = partition keys ordered by position, then clustering columns ordered by
     * position. Cassandra's primary key is also the storage/sorting key, and a row is uniquely
     * identified by it.
     */
    private TableMeta.PrimaryKeyMeta readPrimaryKey(Connection conn, String schema, String tableName) {
        String sql = "SELECT column_name, kind, position FROM system_schema.columns "
                + "WHERE keyspace_name = ? AND table_name = ? AND kind IN ('partition_key','clustering') "
                // keyspace_name/table_name are the partition key of system_schema.columns, but
                // filtering on kind is a non-key filter and Cassandra rejects it without
                // ALLOW FILTERING (verified on 4.1.12).
                + "ALLOW FILTERING";
        List<KeyColumn> partition = new ArrayList<>();
        List<KeyColumn> clustering = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String kind = rs.getString("kind");
                    KeyColumn key = new KeyColumn(rs.getString("column_name"), rs.getInt("position"));
                    if ("partition_key".equalsIgnoreCase(kind)) {
                        partition.add(key);
                    } else {
                        clustering.add(key);
                    }
                }
            }
        } catch (SQLException e) {
            log.warn("Cassandra 主键采集失败: {}.{} - {}", schema, tableName, e.getMessage());
            return null;
        }
        if (partition.isEmpty() && clustering.isEmpty()) {
            return null;
        }
        partition.sort(Comparator.comparingInt(k -> k.position));
        clustering.sort(Comparator.comparingInt(k -> k.position));
        Set<String> ordered = new LinkedHashSet<>();
        for (KeyColumn key : partition) ordered.add(key.name);
        for (KeyColumn key : clustering) ordered.add(key.name);
        return TableMeta.PrimaryKeyMeta.builder()
                .constraintName("pk_" + tableName)
                .columnNames(new ArrayList<>(ordered))
                .build();
    }

    private boolean isKeyKind(String kind) {
        if (kind == null) return false;
        String value = kind.toLowerCase(Locale.ROOT);
        return "partition_key".equals(value) || "clustering".equals(value);
    }

    private int mapType(String declaredType) {
        String base = baseType(declaredType);
        switch (base) {
            case "TINYINT": return Types.TINYINT;
            case "SMALLINT": return Types.SMALLINT;
            case "INT": return Types.INTEGER;
            case "BIGINT": case "COUNTER": case "VARINT": return Types.BIGINT;
            case "FLOAT": return Types.FLOAT;
            case "DOUBLE": return Types.DOUBLE;
            case "DECIMAL": return Types.DECIMAL;
            case "BOOLEAN": return Types.BOOLEAN;
            case "TEXT": case "ASCII": case "VARCHAR": return Types.VARCHAR;
            case "BLOB": return Types.BINARY;
            case "DATE": return Types.DATE;
            case "TIME": return Types.TIME;
            case "TIMESTAMP": return Types.TIMESTAMP;
            case "UUID": case "TIMEUUID": return Types.OTHER;
            case "INET": return Types.VARCHAR;
            case "LIST": case "SET": case "MAP": case "TUPLE": case "UDT": return Types.ARRAY;
            default: return Types.OTHER;
        }
    }

    private String bridgeType(String declaredType) {
        switch (baseType(declaredType)) {
            case "TINYINT": case "SMALLINT": case "INT": case "BIGINT": case "COUNTER": case "VARINT":
                return "INTEGER";
            case "FLOAT": case "DOUBLE": case "DECIMAL":
                return "DECIMAL";
            case "TEXT": case "ASCII": case "VARCHAR": case "INET": case "UUID": case "TIMEUUID":
                return "VARCHAR";
            case "BLOB":
                return "BINARY";
            case "BOOLEAN":
                return "BOOLEAN";
            case "DATE":
                return "DATE";
            case "TIME":
                return "TIME";
            case "TIMESTAMP":
                return "TIMESTAMP";
            case "LIST": case "SET": case "MAP": case "TUPLE":
                return "ARRAY";
            default:
                return "OTHER";
        }
    }

    private String baseType(String declaredType) {
        if (declaredType == null) return "";
        String value = declaredType.trim();
        int paren = value.indexOf('(');
        if (paren > 0) {
            value = value.substring(0, paren);
        }
        // frozen<...> and map<...> wrappers.
        int angle = value.indexOf('<');
        if (angle > 0) {
            value = value.substring(0, angle);
        }
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private static final class KeyColumn {
        private final String name;
        private final int position;

        private KeyColumn(String name, int position) {
            this.name = name;
            this.position = position;
        }
    }
}
