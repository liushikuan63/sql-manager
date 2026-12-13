package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * TDengine DDL generator (DBX-05).
 *
 * <p>Verified rejections on TDengine 3.3.0.0:</p>
 * <ul>
 *   <li>{@code First column must be timestamp} — a normal table whose first column is not
 *       {@code TIMESTAMP} is rejected, so the timestamp column is moved to the front.</li>
 *   <li>{@code NOT NULL} → {@code syntax error near "not null"}; nullability cannot be declared.</li>
 *   <li>{@code COMMENT} on columns or the table → syntax error; comments are dropped (documented
 *       loss, warned at generation time).</li>
 *   <li>{@code DECIMAL(12,2)} → syntax error; TDengine 3.3 has no DECIMAL, so decimal sources are
 *       mapped to {@code DOUBLE}.</li>
 *   <li>{@code TIMESTAMP(3)} → syntax error; precision is not declarable.</li>
 *   <li>Unsigned integers ({@code UTINYINT}/{@code UINT}/...) are not types.</li>
 * </ul>
 *
 * <p>Verified accepted: {@code TIMESTAMP}, {@code TINYINT}/{@code SMALLINT}/{@code INT}/
 * {@code BIGINT}, {@code FLOAT}/{@code DOUBLE}, {@code BOOL}, {@code BINARY(n)}/
 * {@code VARBINARY(n)}/{@code GEOMETRY(n)}, {@code NCHAR(n)}/{@code VARCHAR(n)},
 * {@code CREATE TABLE IF NOT EXISTS} and backtick identifiers.</p>
 */
@Component
@Slf4j
public class TDengineDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "TDENGINE";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        List<ColumnMeta> ordered = orderTimestampFirst(tableMeta.getColumns());
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (");
        List<String> definitions = new ArrayList<>();
        for (ColumnMeta column : ordered) {
            definitions.add(quoteIdentifier(column.getColumnName()) + " " + safeTypeName(column));
        }
        sb.append(String.join(", ", definitions)).append(")");
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            log.warn("TDengine 不支持表注释，已丢弃: table={}, comment={}",
                    tableMeta.getTableName(), tableMeta.getComment());
        }
        return sb.toString();
    }

    /**
     * TDengine indexes are partitioning/encoding constructs; relational secondary indexes are not
     * migrated.
     */
    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        if (tableMeta.getIndexes() != null && !tableMeta.getIndexes().isEmpty()) {
            log.warn("TDengine 不迁移二级索引: table={}, indexes={}",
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
        return "`" + identifier.replace("`", "``") + "`";
    }

    /**
     * TDengine requires the leading column to be {@code TIMESTAMP}. If the source has a timestamp
     * column it is moved to the front; otherwise a synthetic {@code ts} column is added so the
     * table is creatable, and the loss is logged.
     */
    private List<ColumnMeta> orderTimestampFirst(List<ColumnMeta> columns) {
        List<ColumnMeta> ordered = new ArrayList<>();
        ColumnMeta timestamp = null;
        for (ColumnMeta column : columns) {
            if (isTimestamp(column)) {
                timestamp = column;
                break;
            }
        }
        if (timestamp != null) {
            ordered.add(timestamp);
        }
        for (ColumnMeta column : columns) {
            if (column != timestamp) {
                ordered.add(column);
            }
        }
        if (timestamp == null) {
            log.warn("TDengine 要求首列为 TIMESTAMP，源表无时间列，已补充合成列 ts");
            ordered.add(0, ColumnMeta.builder()
                    .columnName("ts")
                    .originalTypeName("TIMESTAMP")
                    .nullable(true)
                    .ordinalPosition(0)
                    .build());
        }
        return ordered;
    }

    private boolean isTimestamp(ColumnMeta column) {
        String declared = column.getOriginalTypeName();
        if (declared == null) return false;
        String upper = declared.trim().toUpperCase(Locale.ROOT);
        return upper.startsWith("TIMESTAMP") || upper.startsWith("DATETIME")
                || upper.startsWith("TIMESTAMPTZ") || upper.startsWith("TIMESTAMPLOCALTZ");
    }

    private String safeTypeName(ColumnMeta column) {
        String declared = column.getOriginalTypeName();
        if (declared == null || declared.trim().isEmpty()) {
            return "VARCHAR(255)";
        }
        String upper = declared.trim().toUpperCase(Locale.ROOT);
        String base = upper;
        int paren = base.indexOf('(');
        if (paren > 0) {
            base = base.substring(0, paren).trim();
        }
        switch (base) {
            case "TINYINT": case "SMALLINT": case "INT": case "INTEGER": case "BIGINT":
                return base.equals("INTEGER") ? "INT" : base;
            case "MEDIUMINT": return "INT";
            case "FLOAT": case "REAL": return "FLOAT";
            case "DOUBLE": case "BINARY_DOUBLE": case "DECIMAL": case "NUMERIC": case "NUMBER":
            case "MONEY": case "DECIMALV2": case "DECIMALV3":
                // TDengine 3.3 rejects DECIMAL; DOUBLE preserves magnitude (not exact scale).
                return "DOUBLE";
            case "BOOLEAN": case "BOOL": case "BIT": return "BOOL";
            case "VARCHAR": case "NVARCHAR": case "NVARCHAR2": case "VARCHAR2":
            case "CHAR": case "NCHAR": case "STRING":
                return characterType(base, column);
            case "TEXT": case "TINYTEXT": case "MEDIUMTEXT": case "LONGTEXT":
            case "CLOB": case "NCLOB": case "JSON": case "JSONB": case "XML": case "UUID":
                return "VARCHAR(4096)";
            case "BINARY": case "VARBINARY": case "BLOB": case "TINYBLOB": case "MEDIUMBLOB":
            case "LONGBLOB": case "BYTEA": case "IMAGE": case "RAW": case "GEOMETRY":
                return binaryType(base, column);
            case "DATE": case "DATETIME": case "DATETIME2": case "SMALLDATETIME":
            case "TIMESTAMP": case "TIMESTAMPTZ": case "TIMESTAMPLOCALTZ":
                return "TIMESTAMP";
            case "TIME":
                return "VARCHAR(32)";
            case "YEAR":
                return "SMALLINT";
            default:
                log.warn("TDengine 未知源类型，降级为 VARCHAR(255): column={}, type={}",
                        column.getColumnName(), declared);
                return "VARCHAR(255)";
        }
    }

    private String characterType(String base, ColumnMeta column) {
        String target = "CHAR".equals(base) || "NCHAR".equals(base) ? "NCHAR" : "VARCHAR";
        Integer length = column.getCharMaxLength();
        if (length == null) {
            // The declared expression may already carry the length (VARCHAR(64)); keep it instead
            // of replacing it with the default.
            length = declaredLength(column.getOriginalTypeName());
        }
        if (length != null && length > 0) {
            return target + "(" + length + ")";
        }
        return target + "(255)";
    }

    private Integer declaredLength(String declaredType) {
        if (declaredType == null) return null;
        int open = declaredType.indexOf('(');
        int close = declaredType.lastIndexOf(')');
        if (open < 0 || close <= open) return null;
        try {
            return Integer.valueOf(declaredType.substring(open + 1, close).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String binaryType(String base, ColumnMeta column) {
        String target = "VARBINARY".equals(base) || "BLOB".equals(base) ? "VARBINARY" : "BINARY";
        Integer length = column.getPrecision();
        if (length == null) {
            length = declaredLength(column.getOriginalTypeName());
        }
        if (length != null && length > 0) {
            return target + "(" + length + ")";
        }
        return target + "(255)";
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        String db = tableMeta.getSchemaName();
        String table = quoteIdentifier(tableMeta.getTableName());
        if (db != null && !db.isEmpty()) {
            return quoteIdentifier(db) + "." + table;
        }
        return table;
    }
}
