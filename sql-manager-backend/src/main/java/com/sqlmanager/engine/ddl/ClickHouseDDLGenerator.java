package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ClickHouse DDL generator (DBX-03).
 *
 * <p>Verified constraints on ClickHouse 23.8:</p>
 * <ul>
 *   <li>Type names are <b>case-sensitive</b> ({@code Int32} works, {@code INT32} and
 *       {@code int32} both fail with {@code Unknown data type family}); the shared
 *       {@code SqlTypeExpressionValidator} upper-cases expressions, so ClickHouse types are
 *       canonicalized here instead of being passed through it.</li>
 *   <li>Nullability is expressed as {@code Nullable(T)}, not a column keyword.</li>
 *   <li>{@code ENGINE} and {@code ORDER BY} are mandatory; without them the table has no
 *       storage layout.</li>
 *   <li>There is no unique constraint and no multi-statement transaction, so a "primary key"
 *       is emitted only as a sorting key and never as a uniqueness guarantee.</li>
 * </ul>
 */
@Component
@Slf4j
public class ClickHouseDDLGenerator implements DDLGenerator {

    /** Canonical ClickHouse type names, keyed by upper-case base name. */
    private static final java.util.Map<String, String> CANONICAL_TYPES = createCanonicalTypes();
    private static final String NO_SORTING_KEY = "tuple()";
    private static final Set<String> TWO_ARGUMENT_TYPES = new HashSet<>(
            Arrays.asList("DECIMAL", "DECIMAL32", "DECIMAL64", "DECIMAL128", "DECIMAL256",
                    "DATETIME64"));

    @Override
    public String getDbType() {
        return "CLICKHOUSE";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        if (tableMeta.getColumns() == null || tableMeta.getColumns().isEmpty()) {
            throw new IllegalArgumentException("ClickHouse 建表至少需要一列: table="
                    + tableMeta.getTableName());
        }
        List<String> sortingKey = sortingKey(tableMeta);

        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");
        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(col));
        }
        sb.append(String.join(",\n", columnDefs));
        sb.append("\n) ENGINE = MergeTree\nORDER BY (")
                .append(sortingKey.stream()
                        .map(name -> NO_SORTING_KEY.equals(name) ? name : quoteIdentifier(name))
                        .collect(Collectors.joining(", ")))
                .append(")");
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("\nCOMMENT '").append(escapeString(tableMeta.getComment())).append("'");
        }
        sb.append(";");
        return sb.toString();
    }

    /**
     * ClickHouse data-skipping indexes are declared as {@code INDEX ... TYPE ... GRANULARITY}
     * inside the table definition and are not reported by the metadata layer; generating
     * standalone {@code CREATE INDEX} statements would fail.
     */
    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("ClickHouse 不迁移二级索引（数据跳过索引需在建表语句内声明）: table={}, indexes={}",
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
        return "`" + identifier.replace("`", "") + "`";
    }

    private String buildColumnDef(ColumnMeta col) {
        StringBuilder sb = new StringBuilder();
        sb.append(quoteIdentifier(col.getColumnName()));
        sb.append(" ").append(declaredType(col));
        if (col.getDefaultValue() != null && !col.getDefaultValue().trim().isEmpty()) {
            sb.append(" DEFAULT ").append(col.getDefaultValue().trim());
        }
        if (col.getComment() != null && !col.getComment().isEmpty()) {
            sb.append(" COMMENT '").append(escapeString(col.getComment())).append("'");
        }
        return sb.toString();
    }

    /**
     * Reproduces the declared ClickHouse type. The type name keeps its canonical casing and the
     * {@code Nullable(...)} wrapper comes from the column's nullability, so a NOT NULL source
     * column is not silently turned into a nullable one.
     */
    private String declaredType(ColumnMeta col) {
        String declared = col.getOriginalTypeName();
        String base;
        String arguments = "";
        boolean wasNullable = false;
        if (declared == null || declared.trim().isEmpty()) {
            base = "String";
        } else {
            String value = declared.trim();
            if (value.startsWith("Nullable(") && value.endsWith(")")) {
                wasNullable = true;
                value = value.substring("Nullable(".length(), value.length() - 1).trim();
            }
            if (value.startsWith("LowCardinality(") && value.endsWith(")")) {
                value = value.substring("LowCardinality(".length(), value.length() - 1).trim();
                if (value.startsWith("Nullable(") && value.endsWith(")")) {
                    wasNullable = true;
                    value = value.substring("Nullable(".length(), value.length() - 1).trim();
                }
            }
            int paren = value.indexOf('(');
            if (paren > 0) {
                arguments = value.substring(paren);
                base = value.substring(0, paren).trim();
            } else {
                base = value;
            }
            String canonical = CANONICAL_TYPES.get(base.toUpperCase(Locale.ROOT));
            if (canonical == null) {
                log.warn("跳过不安全的 ClickHouse 类型表达式，使用 String: column={}, type={}",
                        col.getColumnName(), declared);
                return col.isNullable() ? "Nullable(String)" : "String";
            }
            base = canonical;
        }
        String full = base + arguments;
        // Nullability comes from the metadata flag, but a type that already arrived as
        // Nullable(...) stays nullable to avoid tightening a column by accident.
        boolean nullable = col.isNullable() || wasNullable;
        return nullable ? "Nullable(" + full + ")" : full;
    }

    private List<String> sortingKey(TableMeta tableMeta) {
        List<String> key = new ArrayList<>();
        if (tableMeta.getPrimaryKey() != null && tableMeta.getPrimaryKey().getColumnNames() != null) {
            for (String name : tableMeta.getPrimaryKey().getColumnNames()) {
                if (name != null && !name.trim().isEmpty()) {
                    key.add(name);
                }
            }
        }
        if (key.isEmpty()) {
            // MergeTree requires an ORDER BY expression. tuple() is ClickHouse's explicit
            // "no sorting key" form and keeps the table without any key semantics, which is
            // more honest than promoting an arbitrary column to the sorting key.
            return java.util.Collections.singletonList(NO_SORTING_KEY);
        }
        return key;
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        String schema = tableMeta.getSchemaName();
        String table = quoteIdentifier(tableMeta.getTableName());
        if (schema != null && !schema.isEmpty()) {
            return quoteIdentifier(schema) + "." + table;
        }
        return table;
    }

    private String escapeString(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static java.util.Map<String, String> createCanonicalTypes() {
        java.util.Map<String, String> types = new java.util.HashMap<>();
        for (String name : Arrays.asList("Int8", "Int16", "Int32", "Int64", "Int128", "Int256",
                "UInt8", "UInt16", "UInt32", "UInt64", "UInt128", "UInt256",
                "Float32", "Float64", "String", "FixedString", "UUID", "Date", "Date32",
                "DateTime", "DateTime64", "Decimal", "Decimal32", "Decimal64", "Decimal128",
                "Decimal256", "Bool", "IPv4", "IPv6")) {
            types.put(name.toUpperCase(Locale.ROOT), name);
        }
        return java.util.Collections.unmodifiableMap(types);
    }
}
