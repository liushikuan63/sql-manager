package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Hive DDL generator (DBX-04).
 *
 * <p>Verified differences on Apache Hive 4.0.0 (HiveServer2 JDBC):</p>
 * <ul>
 *   <li>MySQL/PostgreSQL table clauses ({@code ENGINE=}, {@code COLLATE}, {@code DEFAULT CHARSET})
 *       are not part of the Hive grammar; a table must declare its storage format, so
 *       {@code STORED AS ORC} is always emitted (ACID tables require ORC).</li>
 *   <li>{@code TEXT} / {@code BLOB} / {@code DATETIME} are rejected
 *       ({@code cannot recognize input near 'TEXT'}, {@code DATETIME type isn't supported yet});
 *       they are mapped to {@code STRING} / {@code BINARY} / {@code TIMESTAMP}.</li>
 *   <li>Column comments are inline {@code COMMENT '...'}; the table comment follows the column
 *       list as {@code COMMENT '...'} before {@code STORED AS}.</li>
 *   <li>{@code NOT NULL} is accepted and enforced, and survives read-back.</li>
 *   <li>Hive 4 accepts informational constraints:
 *       {@code CONSTRAINT <name> PRIMARY KEY (<cols>) DISABLE NOVALIDATE}. They are stored and
 *       reported by {@code getPrimaryKeys} but <b>not enforced</b> — a duplicate-key insert
 *       succeeded on the verified instance. The clause is emitted for structure parity and the
 *       capability matrix states that uniqueness is not guaranteed.</li>
 * </ul>
 *
 * <p>Capability boundary: no secondary indexes, no multi-statement transaction
 * ({@code supportsTransactions=false}), DDL is auto-committed.</p>
 */
@Component
@Slf4j
public class HiveDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "HIVE";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(col));
        }
        if (tableMeta.getPrimaryKey() != null && tableMeta.getPrimaryKey().getColumnNames() != null
                && !tableMeta.getPrimaryKey().getColumnNames().isEmpty()) {
            String constraint = tableMeta.getPrimaryKey().getConstraintName();
            String name = constraint == null || constraint.trim().isEmpty()
                    ? "pk_" + safeName(tableMeta.getTableName())
                    : constraint.trim();
            columnDefs.add("CONSTRAINT " + quoteIdentifier(name) + " PRIMARY KEY ("
                    + tableMeta.getPrimaryKey().getColumnNames().stream()
                        .map(this::quoteIdentifier).collect(Collectors.joining(", "))
                    + ") DISABLE NOVALIDATE");
        }
        sb.append(String.join(",\n", columnDefs));
        sb.append("\n)");

        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("\nCOMMENT '").append(escapeString(tableMeta.getComment())).append("'");
        }
        sb.append("\nSTORED AS ORC");
        return sb.toString();
    }

    /**
     * Hive 3 removed the index feature and {@code getIndexInfo} returns zero rows on 4.0.0;
     * generating {@code CREATE INDEX} would produce statements the engine rejects. Index
     * migration is declared unsupported instead of being silently emulated.
     */
    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("Hive 不迁移二级索引（Hive 3+ 已移除索引特性）: table={}, indexes={}",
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
        // Hive escapes a backtick by doubling it, not by dropping it.
        return "`" + identifier.replace("`", "``") + "`";
    }

    private String buildColumnDef(ColumnMeta col) {
        StringBuilder sb = new StringBuilder();
        sb.append(quoteIdentifier(col.getColumnName()));
        sb.append(" ").append(safeTypeName(col));
        if (!col.isNullable()) {
            // Verified on 4.0.0: NOT NULL is accepted, enforced and preserved in SHOW CREATE TABLE.
            sb.append(" NOT NULL");
        }
        if (col.getComment() != null && !col.getComment().isEmpty()) {
            sb.append(" COMMENT '").append(escapeString(col.getComment())).append("'");
        }
        return sb.toString();
    }

    /**
     * Validates the declared type against the Hive allowlist. Types that Hive rejects outright
     * (TEXT, BLOB, DATETIME, JSON, ...) are mapped to the closest Hive-native type rather than
     * being sent to the server to fail.
     */
    private String safeTypeName(ColumnMeta col) {
        String declared = col.getOriginalTypeName();
        if (declared == null || declared.trim().isEmpty()) {
            return "STRING";
        }
        String candidate = declared.trim().toUpperCase(Locale.ROOT);
        String mapped = mapUnsupported(stripIntegerDisplayWidth(candidate), col);
        SqlTypeExpressionValidator.ValidationResult validation =
                SqlTypeExpressionValidator.validate(mapped, "HIVE", false);
        if (validation.isValid()) {
            return validation.getNormalized();
        }
        log.warn("跳过不安全的 Hive 类型表达式，使用 STRING: column={}, type={}, reason={}",
                col.getColumnName(), declared, validation.getReason());
        return "STRING";
    }

    private String mapUnsupported(String upper, ColumnMeta col) {
        String withoutWidth = stripIntegerDisplayWidth(upper);
        switch (withoutWidth) {
            case "TEXT": case "TINYTEXT": case "MEDIUMTEXT": case "LONGTEXT":
            case "CLOB": case "NCLOB": case "NTEXT": case "LONG":
            case "JSON": case "JSONB": case "XML": case "UUID": case "ENUM": case "SET":
                return "STRING";
            case "BLOB": case "TINYBLOB": case "MEDIUMBLOB": case "LONGBLOB":
            case "BYTEA": case "IMAGE": case "VARBINARY": case "RAW":
                return "BINARY";
            case "DATETIME": case "DATETIME2": case "SMALLDATETIME": case "TIMESTAMPTZ":
                return "TIMESTAMP";
            case "TIME": case "YEAR":
                return "STRING";
            case "NUMBER": case "NUMERIC":
                return decimalOrDefault(col);
            case "INTEGER": case "MEDIUMINT":
                return "INT";
            case "BOOL":
                return "BOOLEAN";
            case "VARCHAR2": case "NVARCHAR": case "NVARCHAR2": case "NCHAR": case "NATIONAL":
                return charLength(col, "VARCHAR");
            case "STRING":
                return "STRING";
            case "DOUBLE PRECISION":
                return "DOUBLE";
            default:
                return withoutWidth;
        }
    }

    /**
     * Hive rejects MySQL integer display widths ({@code INT(11)} is a parse error); only the base
     * name is valid.
     */
    private String stripIntegerDisplayWidth(String declared) {
        String upper = declared.toUpperCase(Locale.ROOT);
        for (String base : new String[]{"TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT"}) {
            if (upper.startsWith(base + "(")) {
                int open = declared.indexOf('(');
                int close = declared.indexOf(')');
                if (open > 0 && close > open) {
                    return declared.substring(0, open) + declared.substring(close + 1);
                }
            }
        }
        return declared;
    }

    private String decimalOrDefault(ColumnMeta col) {
        if (col.getPrecision() != null) {
            int scale = col.getScale() == null ? 0 : col.getScale();
            return "DECIMAL(" + col.getPrecision() + "," + scale + ")";
        }
        return "DECIMAL(10,0)";
    }

    private String charLength(ColumnMeta col, String base) {
        if (col.getCharMaxLength() != null && col.getCharMaxLength() > 0) {
            return base + "(" + col.getCharMaxLength() + ")";
        }
        return "STRING";
    }

    private String safeName(String tableName) {        if (tableName == null || tableName.trim().isEmpty()) {
            return "hive_table";
        }
        return tableName.trim();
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
        return value.replace("\\", "\\\\").replace("'", "''");
    }
}
