package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * StarRocks DDL generator (DBX-03).
 *
 * <p>StarRocks speaks the MySQL wire protocol but not the MySQL table syntax. Verified
 * differences on StarRocks 3.2.16:</p>
 * <ul>
 *   <li>{@code ENGINE=InnoDB} is rejected ({@code Unknown engine name: InnoDB}); the only
 *       supported value is {@code ENGINE=OLAP}.</li>
 *   <li>{@code COLLATE} / {@code DEFAULT CHARSET} are rejected at table level.</li>
 *   <li>A table-level {@code PRIMARY KEY (...)} constraint inside the column list is a syntax
 *       error; the data model is declared as a trailing {@code PRIMARY KEY} /
 *       {@code DUPLICATE KEY} clause.</li>
 *   <li>Key columns must be the <em>first</em> columns of the schema and in key order, so the
 *       column list is reordered when the source primary key is not leading.</li>
 *   <li>{@code DISTRIBUTED BY HASH(...) BUCKETS n} and {@code PROPERTIES("replication_num")}
 *       are mandatory for a single-BE cluster.</li>
 * </ul>
 *
 * <p>Capability boundary: StarRocks has no multi-statement transaction, no unique constraint
 * other than the primary-key model, and its secondary indexes are not exposed through
 * {@code information_schema.statistics}; index creation is therefore not generated.</p>
 */
@Component
@Slf4j
public class StarRocksDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "STARROCKS";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        List<String> keyColumns = keyColumns(tableMeta);
        List<ColumnMeta> ordered = orderColumnsByKey(tableMeta.getColumns(), keyColumns);

        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : ordered) {
            columnDefs.add(buildColumnDef(col));
        }
        sb.append(String.join(",\n", columnDefs));
        sb.append("\n) ENGINE=OLAP\n");

        String keyClause = tableMeta.getPrimaryKey() != null
                && tableMeta.getPrimaryKey().getColumnNames() != null
                && !tableMeta.getPrimaryKey().getColumnNames().isEmpty()
                ? "PRIMARY KEY" : "DUPLICATE KEY";
        sb.append(keyClause).append("(")
                .append(keyColumns.stream().map(this::quoteIdentifier).collect(Collectors.joining(", ")))
                .append(")\n");

        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("COMMENT '").append(escapeString(tableMeta.getComment())).append("'\n");
        }

        sb.append("DISTRIBUTED BY HASH(").append(quoteIdentifier(keyColumns.get(0)))
                .append(") BUCKETS 1\n");
        sb.append("PROPERTIES (\"replication_num\" = \"1\");");
        return sb.toString();
    }

    /**
     * StarRocks secondary indexes are prefix/bloom indexes managed as schema-change jobs and are
     * not reported by {@code information_schema.statistics}; generating {@code CREATE INDEX}
     * would create objects the metadata layer cannot read back. Index migration is declared
     * unsupported instead of being silently emulated.
     */
    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("StarRocks 不迁移二级索引（information_schema.statistics 不暴露 StarRocks 索引）: table={}, indexes={}",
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
        sb.append(" ").append(safeTypeName(col));
        sb.append(col.isNullable() ? " NULL" : " NOT NULL");
        if (col.getComment() != null && !col.getComment().isEmpty()) {
            sb.append(" COMMENT \"").append(escapeString(col.getComment())).append("\"");
        }
        return sb.toString();
    }

    /**
     * StarRocks rejects {@code INT(11)} display widths and MySQL-only types such as {@code YEAR};
     * the declared width is dropped for integer families and the type is validated against the
     * MySQL allowlist (StarRocks shares the MySQL type vocabulary for the types it supports).
     */
    private String safeTypeName(ColumnMeta col) {
        String declared = col.getOriginalTypeName();
        if (declared == null || declared.trim().isEmpty()) {
            return "VARCHAR(255)";
        }
        String candidate = stripIntegerDisplayWidth(declared.trim());
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                candidate, "MYSQL", false);
        if (validation.isValid()) {
            return validation.getNormalized();
        }
        log.warn("跳过不安全的 StarRocks 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                col.getColumnName(), declared, validation.getReason());
        return "VARCHAR(255)";
    }

    private String stripIntegerDisplayWidth(String declared) {
        String upper = declared.toUpperCase(java.util.Locale.ROOT);
        if (upper.startsWith("INT(") || upper.startsWith("INTEGER(") || upper.startsWith("BIGINT(")
                || upper.startsWith("SMALLINT(") || upper.startsWith("TINYINT(")) {
            int open = declared.indexOf('(');
            int close = declared.indexOf(')');
            if (open > 0 && close > open) {
                return declared.substring(0, open) + declared.substring(close + 1);
            }
        }
        return declared;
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
        if (!keys.isEmpty()) {
            return new ArrayList<>(keys);
        }
        // No primary key: StarRocks always needs at least one key column, so the first column
        // becomes the duplicate-key column. This is a storage layout choice, not a uniqueness
        // guarantee, and must not be reported as a migrated primary key.
        if (tableMeta.getColumns() == null || tableMeta.getColumns().isEmpty()) {
            throw new IllegalArgumentException("StarRocks 建表至少需要一列: table=" + tableMeta.getTableName());
        }
        keys.add(tableMeta.getColumns().get(0).getColumnName());
        return new ArrayList<>(keys);
    }

    private List<ColumnMeta> orderColumnsByKey(List<ColumnMeta> columns, List<String> keyColumns) {
        List<ColumnMeta> ordered = new ArrayList<>();
        for (String key : keyColumns) {
            for (ColumnMeta col : columns) {
                if (key.equalsIgnoreCase(col.getColumnName())) {
                    ordered.add(col);
                }
            }
        }
        for (ColumnMeta col : columns) {
            if (!ordered.contains(col)) {
                ordered.add(col);
            }
        }
        return ordered;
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
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("'", "''");
    }
}
