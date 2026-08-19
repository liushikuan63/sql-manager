package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * PostgreSQL DDL 生成器
 * 
 * PostgreSQL DDL 特点：
 * - 双引号包裹标识符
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
public class PostgreSQLDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "POSTGRESQL";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder sb = new StringBuilder();

        sb.append("CREATE TABLE ").append(quoteIdentifier(tableMeta.getTableName())).append(" (\n");

        // 列定义
        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta col : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(col));
        }

        // 主键约束
        if (tableMeta.getPrimaryKey() != null && !tableMeta.getPrimaryKey().getColumnNames().isEmpty()) {
            String pkCols = tableMeta.getPrimaryKey().getColumnNames().stream()
                    .map(this::quoteIdentifier)
                    .collect(Collectors.joining(", "));
            columnDefs.add("PRIMARY KEY (" + pkCols + ")");
        }

        sb.append(String.join(",\n", columnDefs));
        sb.append("\n);");

        // 表注释（PG 使用独立的 COMMENT ON 语句）
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append("\nCOMMENT ON TABLE ").append(quoteIdentifier(tableMeta.getTableName()));
            sb.append(" IS '").append(escapeString(tableMeta.getComment())).append("';");
        }

        // 列注释
        for (ColumnMeta col : tableMeta.getColumns()) {
            if (col.getComment() != null && !col.getComment().isEmpty()) {
                sb.append("\nCOMMENT ON COLUMN ").append(quoteIdentifier(tableMeta.getTableName()));
                sb.append(".").append(quoteIdentifier(col.getColumnName()));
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
            sb.append(" ON ").append(quoteIdentifier(tableMeta.getTableName()));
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
            case 2: // 覆盖
                String dropSql = "DROP TABLE IF EXISTS " + quoteIdentifier(tableMeta.getTableName()) + " CASCADE;";
                return dropSql + "\n" + generateCreateTable(tableMeta);
            case 3: // 报错
                return generateCreateTable(tableMeta);
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null) return "";
        String clean = identifier.replace("\"", "");
        return "\"" + clean + "\"";
    }

    private String buildColumnDef(ColumnMeta col) {
        StringBuilder sb = new StringBuilder();
        sb.append(quoteIdentifier(col.getColumnName()));

        // 自增列使用 SERIAL/BIGSERIAL
        if (col.isAutoIncrement()) {
            String typeName = col.getOriginalTypeName() != null ? col.getOriginalTypeName().toUpperCase() : "";
            if ("BIGINT".equals(typeName) || "INT8".equals(typeName)) {
                sb.append(" BIGSERIAL");
            } else {
                sb.append(" SERIAL");
            }
        } else {
            sb.append(" ").append(col.getOriginalTypeName() != null ? col.getOriginalTypeName() : "VARCHAR(255)");
        }

        if (!col.isNullable()) {
            sb.append(" NOT NULL");
        }

        if (col.getDefaultValue() != null && !col.getDefaultValue().isEmpty()) {
            sb.append(" DEFAULT ").append(col.getDefaultValue());
        }

        return sb.toString();
    }

    private String escapeString(String value) {
        return value.replace("'", "''");
    }
}
