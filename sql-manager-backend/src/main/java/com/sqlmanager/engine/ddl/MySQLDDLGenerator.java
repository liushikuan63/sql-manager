package com.sqlmanager.engine.ddl;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * MySQL DDL 生成器
 *
 * MySQL DDL 特点：
 * - 反引号包裹标识符
 * - AUTO_INCREMENT 自增
 * - 内联 COMMENT 语法
 * - ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
 * - 支持 IF NOT EXISTS
 *
 * 版本兼容策略（适配 MySQL 5.7 / 8.0 及 MariaDB 主流版本）：
 * - 排序规则固定使用 utf8mb4_general_ci（5.5.3+ 通用），
 *   刻意不使用 8.0 新增的 utf8mb4_0900_ai_ci（5.7 会报 unknown collation）
 * - utf8mb4 字符集最低要求 MySQL 5.5.3，5.7/8.0 均支持
 * - AUTO_INCREMENT / CREATE TABLE IF NOT EXISTS / 内联 COMMENT 为各版本通用语法
 * - 不生成 GENERATED ALWAYS AS IDENTITY（8.0.13+ 才支持），保证低版本兼容
 * - 若目标版本不支持某语法，执行层捕获异常后由冲突策略（跳过/覆盖/报错）兜底
 */
@Component
@Slf4j
public class MySQLDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "MYSQL";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder sb = new StringBuilder();

        sb.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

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
        sb.append("\n)");

        // 引擎和字符集
        sb.append(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci");

        // 表注释
        if (tableMeta.getComment() != null && !tableMeta.getComment().isEmpty()) {
            sb.append(" COMMENT='").append(escapeString(tableMeta.getComment())).append("'");
        }

        sb.append(";");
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
            case 1: // 跳过：使用 IF NOT EXISTS
                return generateCreateTable(tableMeta).replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS");
            case 2: // 覆盖：先 DROP 再 CREATE
                String dropSql = "DROP TABLE IF EXISTS " + qualifiedTableName(tableMeta) + ";";
                return dropSql + "\n" + generateCreateTable(tableMeta);
            case 3: // 报错：直接生成原始 DDL（由执行层抛异常）
                return generateCreateTable(tableMeta);
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null) return "";
        // 去除已有的引号，再添加反引号
        String clean = identifier.replace("`", "");
        return "`" + clean + "`";
    }

    /**
     * 构建单列定义
     */
    private String buildColumnDef(ColumnMeta col) {
        StringBuilder sb = new StringBuilder();
        sb.append(quoteIdentifier(col.getColumnName()));
        sb.append(" ").append(safeTypeName(col));

        // 自增
        if (col.isAutoIncrement()) {
            sb.append(" AUTO_INCREMENT");
        }

        // NOT NULL
        if (!col.isNullable()) {
            sb.append(" NOT NULL");
        }

        // 默认值
        if (!col.isAutoIncrement() && col.getDefaultValue() != null && !col.getDefaultValue().isEmpty()) {
            String defaultValue = SqlDefaultExpressionNormalizer.normalize(col.getDefaultValue(), getDbType());
            if (defaultValue != null) {
                sb.append(" DEFAULT ").append(defaultValue);
            } else {
                log.warn("跳过无法安全转换为 MySQL 默认值的表达式: column={}, default={}",
                        col.getColumnName(), col.getDefaultValue());
            }
        }

        // 注释
        if (col.getComment() != null && !col.getComment().isEmpty()) {
            sb.append(" COMMENT '").append(escapeString(col.getComment())).append("'");
        }

        return sb.toString();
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
        log.warn("跳过不安全的 MySQL 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                col.getColumnName(), col.getOriginalTypeName(), validation.getReason());
        return "VARCHAR(255)";
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        return SqlDialectUtil.quoteTableName(tableMeta.getSchemaName(), tableMeta.getTableName(), getDbType());
    }

    private String escapeString(String value) {
        return value.replace("'", "''");
    }
}
