package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Apache Doris DDL generator (DBX-03).
 *
 * <p>Doris shares StarRocks' OLAP table syntax and the same rejections (verified on Doris
 * 2.1.8): {@code ENGINE=InnoDB} is unknown, table-level {@code COLLATE}/{@code DEFAULT CHARSET}
 * are syntax errors, an inline {@code PRIMARY KEY (...)} inside the column list is a syntax
 * error, and key columns must be an ordered prefix of the schema
 * ({@code Key columns should be a ordered prefix of the schema}).</p>
 *
 * <p>The difference that matters for migration is the key clause: Doris has no
 * {@code PRIMARY KEY} table model, it has {@code UNIQUE KEY} (merge-on-write, upsert by key)
 * and {@code DUPLICATE KEY} (append-only). A source primary key therefore becomes
 * {@code UNIQUE KEY}; a table without one stays on {@code DUPLICATE KEY} and carries no
 * uniqueness claim.</p>
 *
 * <p>Doris has no multi-statement transaction; secondary indexes are inverted indexes that are
 * not part of the row-level contract, so index migration is not generated.</p>
 */
@Component
@Slf4j
public class DorisDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "DORIS";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        List<String> keyColumns = keyColumns(tableMeta);
        List<ColumnMeta> ordered = orderColumnsByKey(tableMeta.getColumns(), keyColumns);
        boolean hasPrimaryKey = tableMeta.getPrimaryKey() != null
                && tableMeta.getPrimaryKey().getColumnNames() != null
                && !tableMeta.getPrimaryKey().getColumnNames().isEmpty();

        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");
        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : ordered) {
            columnDefs.add(buildColumnDef(col));
        }
        sb.append(String.join(",\n", columnDefs));
        sb.append("\n) ENGINE=OLAP\n");
        sb.append(hasPrimaryKey ? "UNIQUE KEY(" : "DUPLICATE KEY(")
                .append(keyColumns.stream().map(this::quoteIdentifier).collect(Collectors.joining(", ")))
                .append(")\n");
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("COMMENT '").append(escapeString(tableMeta.getComment())).append("'\n");
        }
        sb.append("DISTRIBUTED BY HASH(").append(quoteIdentifier(keyColumns.get(0)))
                .append(") BUCKETS 1\n");
        // Doris defaults replication_num to 3, which fails on a single-BE cluster.
        sb.append("PROPERTIES (\"replication_num\" = \"1\");");
        return sb.toString();
    }

    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("Doris 不迁移二级索引（倒排索引不是行级迁移契约的一部分）: table={}, indexes={}",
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
     * Doris rejects the MySQL display width ({@code INT(11)}) and MySQL-only types; the
     * declaration is validated against the MySQL allowlist after the width is dropped.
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
        log.warn("跳过不安全的 Doris 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                col.getColumnName(), declared, validation.getReason());
        return "VARCHAR(255)";
    }

    private String stripIntegerDisplayWidth(String declared) {
        String upper = declared.toUpperCase(Locale.ROOT);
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
        if (tableMeta.getColumns() == null || tableMeta.getColumns().isEmpty()) {
            throw new IllegalArgumentException("Doris 建表至少需要一列: table=" + tableMeta.getTableName());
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
