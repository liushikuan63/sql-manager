package com.sqlmanager.engine.ddl;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * PostgreSQL DDL 生成器
 *
 * PostgreSQL DDL 特点：
 * - 双引号包裹标识符
 * - v3.22：纯大写标识符折叠为小写（Oracle 大写名 → PG 小写名，摆脱
 *   双引号大小写敏感；混合大小写名原样保留），与 BatchWriter/校验器读写标识符一致
 * - SERIAL / BIGSERIAL 自增（或 GENERATED ALWAYS AS IDENTITY）
 * - COMMENT ON TABLE / COMMENT ON COLUMN 独立语句
 * - 无 ENGINE/CHARSET 声明（数据库级设置）
 * - 支持 IF NOT EXISTS
 *
 * 版本兼容策略（适配 PostgreSQL 10 / 12 / 14 / 16）：
 * - 自增列统一使用 SERIAL/BIGSERIAL（7.2+ 通用），
 *   刻意不使用 GENERATED { ALWAYS | BY DEFAULT } AS IDENTITY（10+ 才支持），
 *   保证在更老版本上同样可执行
 * - CREATE TABLE IF NOT EXISTS 最低要求 9.1，COMMENT ON 为各版本通用语法
 * - 不生成 INCLUDE/分区等新版本特性 DDL，避免低版本报语法错误
 */
@Component
@Slf4j
public class PostgreSQLDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "POSTGRESQL";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        return generateCreateTable(tableMeta, qualifiedTableName(tableMeta), this::quoteIdentifier);
    }

    /** 结构对比使用 JDBC 物理名称。迁移时用于 Oracle 大写名称的折叠会改变目标对象。 */
    public String generatePhysicalCreateTable(TableMeta source, String targetSchema) {
        String table = JdbcMetadataIdentifiers.quoteActualTable(targetSchema, source.getTableName(), "POSTGRESQL");
        return generateCreateTable(source, table, name -> JdbcMetadataIdentifiers.quoteActual(name, "POSTGRESQL"));
    }

    private String generateCreateTable(TableMeta tableMeta, String table, Function<String, String> quoteColumn) {
        StringBuilder sb = new StringBuilder();

        sb.append("CREATE TABLE ").append(table).append(" (\n");

        // 列定义
        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(col, quoteColumn.apply(col.getColumnName())));
        }

        // 主键约束
        if (tableMeta.getPrimaryKey() != null && !tableMeta.getPrimaryKey().getColumnNames().isEmpty()) {
            String pkCols = tableMeta.getPrimaryKey().getColumnNames().stream()
                    .map(quoteColumn)
                    .collect(Collectors.joining(", "));
            columnDefs.add("PRIMARY KEY (" + pkCols + ")");
        }

        sb.append(String.join(",\n", columnDefs));
        sb.append("\n);");

        // 表注释（PG 使用独立的 COMMENT ON 语句）
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("\nCOMMENT ON TABLE ").append(table);
            sb.append(" IS '").append(escapeString(tableMeta.getComment())).append("';");
        }

        // 列注释
        for (ColumnMeta col : tableMeta.getColumns()) {
            if (col.getComment() != null && !col.getComment().isEmpty()) {
                sb.append("\nCOMMENT ON COLUMN ").append(table);
                sb.append(".").append(quoteColumn.apply(col.getColumnName()));
                sb.append(" IS '").append(escapeString(col.getComment())).append("';");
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
            if (idx.isUnique()) {
                sb.append("CREATE UNIQUE INDEX ");
            } else {
                sb.append("CREATE INDEX ");
            }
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
            case 1: // 跳过
                return generateCreateTable(tableMeta).replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS");
            case 2: { // 覆盖
                // v3.22：目标名折叠小写后（如 "USERS" → "users"），覆盖建表需清理历史残留变体：
                // v3.9~v3.21 以双引号保留大写建表，旧表 "USERS" 会与新表 "users" 并存造成数据分裂，
                // 故追加大写变体 DROP（仅在实际发生折叠时存在该变体）。DROP 均幂等（IF EXISTS），
                // 不存在的变体静默跳过，不会误删其他表
                String name = tableMeta.getTableName();
                // Never cascade here. An unknown target-side FK, view, or other
                // dependency must stop replacement instead of being deleted silently.
                String dropSql = "DROP TABLE IF EXISTS " + qualifiedTableName(tableMeta) + ";\n";
                if (!name.equals(SqlDialectUtil.foldPgCase(name))) {
                    dropSql += "DROP TABLE IF EXISTS " + legacyUppercaseTableName(tableMeta) + ";\n";
                }
                return dropSql + generateCreateTable(tableMeta);
            }
            case 3: // 报错
                return generateCreateTable(tableMeta);
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        // v3.22：委托统一方言工具（PG 内核分支含纯大写→小写折叠），
        // 保证 DDL 标识符与 BatchWriter/校验器/修复器的目标端读写标识符完全一致
        return SqlDialectUtil.quoteIdentifier(identifier, getDbType());
    }

    private String buildColumnDef(ColumnMeta col, String quotedName) {
        StringBuilder sb = new StringBuilder();
        sb.append(quotedName);

        // 自增列使用 SERIAL/BIGSERIAL
        if (col.isAutoIncrement()) {
            String typeName = col.getOriginalTypeName() != null ? col.getOriginalTypeName().toUpperCase() : "";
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

        if (!col.isAutoIncrement() && col.getDefaultValue() != null && !col.getDefaultValue().isEmpty()) {
            String defaultValue = SqlDefaultExpressionNormalizer.normalize(col.getDefaultValue(), getDbType());
            if (defaultValue != null) {
                sb.append(" DEFAULT ").append(defaultValue);
            } else {
                log.warn("跳过无法安全转换为 PostgreSQL 默认值的表达式: column={}, default={}",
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
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                col.getOriginalTypeName(), getDbType(), false);
        if (validation.isValid()) {
            return validation.getNormalized();
        }
        log.warn("跳过不安全的 PostgreSQL 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                col.getColumnName(), col.getOriginalTypeName(), validation.getReason());
        return "VARCHAR(255)";
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        return SqlDialectUtil.quoteTableName(tableMeta.getSchemaName(), tableMeta.getTableName(), getDbType());
    }

    private String legacyUppercaseTableName(TableMeta tableMeta) {
        String schema = tableMeta.getSchemaName();
        String table = tableMeta.getTableName().toUpperCase().replace("\"", "");
        return (schema == null || schema.isEmpty() ? "" : quoteIdentifier(schema) + ".") + "\"" + table + "\"";
    }
}
