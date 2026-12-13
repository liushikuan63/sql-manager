package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * KingbaseES DDL 生成器（DBX-01）。
 *
 * <p>KingbaseES 的 DDL 语法与 PostgreSQL 基本一致（双引号标识符、{@code COMMENT ON}、
 * {@code SERIAL} 自增），差别在标识符大小写：默认 Oracle 兼容模式把未加引号的标识符折叠为
 * 大写，而 {@link PostgreSQLDDLGenerator} 会把纯大写标识符折叠成小写。若沿用该折叠，
 * Kingbase 上会创建出带引号的小写对象，业务侧不带引号访问时匹配不到，因此这里按原样引用。</p>
 *
 * <p>自增列使用 {@code SERIAL}/{@code BIGSERIAL}（KingbaseES V8 兼容），不使用
 * {@code GENERATED AS IDENTITY}，保证在较早的 V8 补丁版本上同样可执行。</p>
 */
@Component
@Slf4j
public class KingbaseDDLGenerator implements DDLGenerator {

    private static final java.util.Set<String> CHARACTER_TYPES = new java.util.HashSet<>(
            java.util.Arrays.asList("VARCHAR", "CHAR", "CHARACTER", "BPCHAR", "NVARCHAR",
                    "VARCHAR2", "NCHAR"));
    private static final java.util.Set<String> DECIMAL_TYPES = new java.util.HashSet<>(
            java.util.Arrays.asList("NUMERIC", "DECIMAL", "NUMBER"));

    @Override
    public String getDbType() {
        return "KINGBASE";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(col));
        }
        if (tableMeta.getPrimaryKey() != null
                && tableMeta.getPrimaryKey().getColumnNames() != null
                && !tableMeta.getPrimaryKey().getColumnNames().isEmpty()) {
            String pkColumns = tableMeta.getPrimaryKey().getColumnNames().stream()
                    .map(this::quoteIdentifier)
                    .collect(Collectors.joining(", "));
            columnDefs.add("PRIMARY KEY (" + pkColumns + ")");
        }
        sb.append(String.join(",\n", columnDefs));
        sb.append("\n);");

        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("\nCOMMENT ON TABLE ").append(qualifiedTableName(tableMeta))
                    .append(" IS '").append(escapeString(tableMeta.getComment())).append("';");
        }
        for (ColumnMeta col : tableMeta.getColumns()) {
            if (col.getComment() != null && !col.getComment().isEmpty()) {
                sb.append("\nCOMMENT ON COLUMN ").append(qualifiedTableName(tableMeta))
                        .append(".").append(quoteIdentifier(col.getColumnName()))
                        .append(" IS '").append(escapeString(col.getComment())).append("';");
            }
        }
        return sb.toString();
    }

    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        List<String> indexes = new ArrayList<>();
        if (tableMeta.getIndexes() == null) {
            return indexes;
        }
        for (IndexMeta idx : tableMeta.getIndexes()) {
            StringBuilder sb = new StringBuilder();
            sb.append(idx.isUnique() ? "CREATE UNIQUE INDEX " : "CREATE INDEX ");
            sb.append(quoteIdentifier(idx.getIndexName()));
            sb.append(" ON ").append(qualifiedTableName(tableMeta));
            sb.append(" (");
            sb.append(idx.getColumnNames().stream()
                    .map(this::quoteIdentifier)
                    .collect(Collectors.joining(", ")));
            sb.append(");");
            indexes.add(sb.toString());
        }
        return indexes;
    }

    @Override
    public String handleConflict(TableMeta tableMeta, int strategy) {
        switch (strategy) {
            case 1:
                return generateCreateTable(tableMeta)
                        .replaceFirst("CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ");
            case 2:
                // Never cascade: an unknown dependent object must stop replacement instead of
                // being deleted silently. Kingbase Oracle mode folds names to upper case, so the
                // quoted name is already the physical name; no legacy lower-case variant exists.
                return "DROP TABLE IF EXISTS " + qualifiedTableName(tableMeta) + ";\n"
                        + generateCreateTable(tableMeta);
            case 3:
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return identifier;
        }
        // Kingbase Oracle-compatibility mode folds unquoted identifiers to upper case. Quote the
        // name as supplied (no PostgreSQL-style lower-case folding) so reads and writes resolve
        // to the same object.
        return "\"" + identifier.replace("\"", "") + "\"";
    }

    private String buildColumnDef(ColumnMeta col) {
        StringBuilder sb = new StringBuilder();
        sb.append(quoteIdentifier(col.getColumnName()));

        if (col.isAutoIncrement()) {
            String typeName = col.getOriginalTypeName() != null
                    ? col.getOriginalTypeName().toUpperCase(Locale.ROOT) : "";
            if ("BIGINT".equals(typeName) || "INT8".equals(typeName)) {
                sb.append(" BIGSERIAL");
            } else {
                sb.append(" SERIAL");
            }
        } else {
            sb.append(" ").append(safeTypeName(col));
        }

        if (!col.isNullable()) {
            sb.append(" NOT NULL");
        }

        if (!col.isAutoIncrement() && col.getDefaultValue() != null
                && !col.getDefaultValue().isEmpty()) {
            String defaultValue = SqlDefaultExpressionNormalizer.normalize(
                    col.getDefaultValue(), getDbType());
            if (defaultValue != null) {
                sb.append(" DEFAULT ").append(defaultValue);
            } else {
                log.warn("跳过无法安全转换为 KingbaseES 默认值的表达式: column={}, default={}",
                        col.getColumnName(), col.getDefaultValue());
            }
        }
        return sb.toString();
    }

    private String escapeString(String value) {
        return value.replace("'", "''");
    }

    private String safeTypeName(ColumnMeta col) {
        if (col.getOriginalTypeName() == null || col.getOriginalTypeName().trim().isEmpty()) {
            return "VARCHAR(255)";
        }
        String candidate = withDeclaredParameters(col);
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                candidate, getDbType(), false);
        if (validation.isValid()) {
            return validation.getNormalized();
        }
        log.warn("跳过不安全的 KingbaseES 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                col.getColumnName(), col.getOriginalTypeName(), validation.getReason());
        return "VARCHAR(255)";
    }

    /**
     * KingbaseES reports base types through {@code udt_name} (NUMERIC, VARCHAR, ...) without the
     * declared parameters, so the length/precision must be reattached. Dropping them would turn
     * {@code NUMERIC(12,2)} into an unconstrained NUMERIC and silently change scale semantics.
     */
    private String withDeclaredParameters(ColumnMeta col) {
        String typeName = col.getOriginalTypeName().trim();
        if (typeName.indexOf('(') >= 0) {
            return typeName;
        }
        String upper = typeName.toUpperCase(Locale.ROOT);
        if (CHARACTER_TYPES.contains(upper) && col.getCharMaxLength() != null) {
            return typeName + "(" + col.getCharMaxLength() + ")";
        }
        if (DECIMAL_TYPES.contains(upper) && col.getPrecision() != null) {
            int scale = col.getScale() == null ? 0 : col.getScale();
            return typeName + "(" + col.getPrecision() + "," + scale + ")";
        }
        return typeName;
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        // Deliberately not SqlDialectUtil.quoteTableName: the KINGBASE product is registered in
        // the PostgreSQL family, and that helper folds pure-upper-case identifiers to lower case
        // (correct for PostgreSQL, wrong for KingbaseES Oracle-compatibility mode).
        String schema = tableMeta.getSchemaName();
        String table = quoteIdentifier(tableMeta.getTableName());
        if (schema != null && !schema.isEmpty()) {
            return quoteIdentifier(schema) + "." + table;
        }
        return table;
    }
}
