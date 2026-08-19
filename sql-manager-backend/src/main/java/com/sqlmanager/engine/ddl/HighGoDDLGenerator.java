package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 瀚高（HighGo）DDL 生成器
 * 
 * 瀚高数据库基于 PostgreSQL 内核，DDL 语法与 PostgreSQL 基本一致：
 * - 双引号包裹标识符
 * - SERIAL / BIGSERIAL 自增
 * - COMMENT ON TABLE / COMMENT ON COLUMN 独立语句
 * - 支持 IF NOT EXISTS
 * 
 * 版本兼容策略（适配瀚高 4.x/5.x 及 PostgreSQL 10~16 内核）：
 * - 自增列统一使用 SERIAL/BIGSERIAL（各版本通用），
 *   刻意不使用 GENERATED AS IDENTITY（PG 10+ / 部分瀚高定制内核不支持）
 * - 仅使用 information_schema/标准 DDL 语法，不依赖特定内核版本扩展
 * - 若个别定制内核对某语法不兼容，由执行层冲突策略（跳过/覆盖/报错）兜底
 */
@Component
public class HighGoDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "HIGHGO";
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

        // 表注释（瀚高使用独立的 COMMENT ON 语句）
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
