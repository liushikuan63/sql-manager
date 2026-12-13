package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Cassandra DDL (CQL) generator (DBX-05).
 *
 * <p>Verified rejections on Cassandra 4.1.12 through cassandra-jdbc-wrapper 4.14.0 — these are
 * parse errors, not warnings:</p>
 * <ul>
 *   <li>{@code varchar(64)} → {@code no viable alternative at input '('}</li>
 *   <li>{@code decimal(12,2)} → same syntax error; CQL decimal has no declared precision</li>
 *   <li>{@code text NOT NULL} → {@code no viable alternative at input 'NOT'}</li>
 * </ul>
 *
 * <p>Verified accepted: {@code CREATE TABLE [IF NOT EXISTS]}, single-column {@code PRIMARY KEY},
 * compound {@code PRIMARY KEY ((tenant), id)) WITH CLUSTERING ORDER BY (id ASC)},
 * {@code DROP TABLE IF EXISTS}, and upsert semantics (inserting the same primary key twice leaves
 * one row with the latest value).</p>
 *
 * <p>Partition/clustering split: the unified model only records an ordered primary-key list, so the
 * first key column becomes the partition key and the remaining ones become clustering columns. This
 * is a documented mapping decision, not a recovered Cassandra layout; the capability matrix states
 * that a source table's original partition layout cannot be reconstructed from a relational
 * source.</p>
 */
@Component
@Slf4j
public class CassandraDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "CASSANDRA";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        List<String> keyColumns = keyColumns(tableMeta);
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> definitions = new ArrayList<>();
        for (ColumnMeta column : tableMeta.getColumns()) {
            if (keyColumns.size() == 1 && keyColumns.get(0).equalsIgnoreCase(column.getColumnName())) {
                // Single-column primary key: the inline form is the only one CQL accepts.
                definitions.add(quoteIdentifier(column.getColumnName()) + " "
                        + safeTypeName(column) + " PRIMARY KEY");
            } else {
                definitions.add(quoteIdentifier(column.getColumnName()) + " " + safeTypeName(column));
            }
        }
        if (keyColumns.size() > 1) {
            String partitionKey = quoteIdentifier(keyColumns.get(0));
            String clustering = keyColumns.subList(1, keyColumns.size()).stream()
                    .map(this::quoteIdentifier)
                    .collect(Collectors.joining(", "));
            definitions.add("PRIMARY KEY ((" + partitionKey + "), " + clustering + ")");
        }
        sb.append(String.join(",\n", definitions));
        sb.append("\n)");

        if (keyColumns.size() > 1) {
            sb.append("\nWITH CLUSTERING ORDER BY (")
              .append(keyColumns.subList(1, keyColumns.size()).stream()
                      .map(column -> quoteIdentifier(column) + " ASC")
                      .collect(Collectors.joining(", ")))
              .append(")");
        }
        return sb.toString();
    }

    /**
     * Cassandra secondary indexes are created with {@code CREATE INDEX ON ...} and are not part of
     * the row identity; the unified model's index list is not migrated.
     */
    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("Cassandra 不迁移二级索引（CREATE INDEX 语义与关系型不同）: table={}, indexes={}",
                    tableMeta.getTableName(), tableMeta.getIndexes().size());
        }
        return new ArrayList<>();
    }

    @Override
    public String handleConflict(TableMeta tableMeta, int strategy) {
        switch (strategy) {
            case 1:
                return generateCreateTable(tableMeta)
                        .replaceFirst("CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ");
            case 2:
                return "DROP TABLE IF EXISTS " + qualifiedTableName(tableMeta) + ";\n"
                        + generateCreateTable(tableMeta);
            case 3:
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null) {
            return "";
        }
        // Unquoted CQL identifiers fold to lower case; quoting preserves the source case but then
        // every consumer must quote too. Lower-case names are emitted unquoted so that ordinary
        // relational names round-trip without surprise.
        String lower = identifier.toLowerCase(Locale.ROOT);
        if (lower.equals(identifier) && identifier.matches("[a-z][a-z0-9_]*")) {
            return identifier;
        }
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /**
     * CQL has no declared length or precision: {@code varchar(64)} and {@code decimal(12,2)} are
     * syntax errors. Parameterised relational types are therefore collapsed to their CQL
     * equivalent, and the declared precision is recorded as a documented loss rather than being
     * emitted.
     */
    private String safeTypeName(ColumnMeta column) {
        String declared = column.getOriginalTypeName();
        if (declared == null || declared.trim().isEmpty()) {
            return "text";
        }
        String base = baseName(declared);
        switch (base) {
            case "TINYINT": return "tinyint";
            case "SMALLINT": return "smallint";
            case "INT": case "INTEGER": case "MEDIUMINT": return "int";
            case "BIGINT": return "bigint";
            case "VARINT": case "NUMBER": case "NUMERIC": case "MONEY": return "varint";
            case "DECIMAL": return "decimal";
            case "FLOAT": case "REAL": return "float";
            case "DOUBLE": case "BINARY_DOUBLE": return "double";
            case "BOOLEAN": case "BOOL": case "BIT": return "boolean";
            case "CHAR": case "NCHAR": case "VARCHAR": case "NVARCHAR": case "VARCHAR2":
            case "NVARCHAR2": case "TEXT": case "TINYTEXT": case "MEDIUMTEXT": case "LONGTEXT":
            case "CLOB": case "NCLOB": case "STRING": case "JSON": case "JSONB": case "XML":
            case "INET": case "ENUM": case "SET_TEXT":
                return "text";
            case "ASCII": return "ascii";
            case "BLOB": case "TINYBLOB": case "MEDIUMBLOB": case "LONGBLOB": case "BYTEA":
            case "BINARY": case "VARBINARY": case "IMAGE": case "RAW":
                return "blob";
            case "DATE": return "date";
            case "TIME": return "time";
            case "DATETIME": case "DATETIME2": case "SMALLDATETIME": case "TIMESTAMP":
            case "TIMESTAMPTZ": case "TIMESTAMPLOCALTZ":
                return "timestamp";
            case "UUID": case "UNIQUEIDENTIFIER": return "uuid";
            case "TIMEUUID": return "timeuuid";
            case "LIST": case "SET": case "MAP": case "TUPLE": case "FROZEN": case "ARRAY":
                return declared.trim().toLowerCase(Locale.ROOT);
            default:
                log.warn("Cassandra 未知源类型，降级为 text: column={}, type={}",
                        column.getColumnName(), declared);
                return "text";
        }
    }

    private String baseName(String declared) {
        String value = declared.trim();
        int paren = value.indexOf('(');
        if (paren > 0) {
            value = value.substring(0, paren);
        }
        int angle = value.indexOf('<');
        if (angle > 0) {
            value = value.substring(0, angle);
        }
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private List<String> keyColumns(TableMeta tableMeta) {
        Set<String> keys = new LinkedHashSet<>();
        if (tableMeta.getPrimaryKey() != null && tableMeta.getPrimaryKey().getColumnNames() != null) {
            for (String name : tableMeta.getPrimaryKey().getColumnNames()) {
                if (name != null && !name.trim().isEmpty()) {
                    keys.add(name);
                }
            }
        }
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("Cassandra 建表必须有主键（partition key）: table="
                    + tableMeta.getTableName());
        }
        return new ArrayList<>(keys);
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        String keyspace = tableMeta.getSchemaName();
        String table = quoteIdentifier(tableMeta.getTableName());
        if (keyspace != null && !keyspace.isEmpty()) {
            return quoteIdentifier(keyspace) + "." + table;
        }
        return table;
    }
}
