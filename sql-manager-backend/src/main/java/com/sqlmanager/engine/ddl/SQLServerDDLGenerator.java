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

/**
 * SQL Server 目标端 DDL 生成器。
 *
 * <p>冲突处理仅使用 {@code OBJECT_ID}，不使用 SQL Server 2016 引入的
 * {@code DROP TABLE IF EXISTS}。生成的条件建表批次没有内部空格分号，兼容当前按分号拆分
 * DDL 脚本的执行器；不输出 {@code GO}，因为 JDBC Statement 不识别该客户端批处理命令。</p>
 */
@Slf4j
@Component
public class SQLServerDDLGenerator implements DDLGenerator {

    @Override
    public String getDbType() {
        return "SQLSERVER";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> definitions = new ArrayList<>();
        if (tableMeta.getColumns() != null) {
            for (ColumnMeta column : tableMeta.getColumns()) {
                definitions.add(buildColumnDefinition(column));
            }
        }
        appendPrimaryKey(tableMeta, definitions);

        ddl.append(String.join(",\n", definitions));
        ddl.append("\n);");
        return ddl.toString();
    }

    @Override
    public List<String> generateCreateIndexes(TableMeta tableMeta) {
        List<String> statements = new ArrayList<>();
        if (tableMeta.getIndexes() == null) {
            return statements;
        }
        for (IndexMeta index : tableMeta.getIndexes()) {
            if (index == null || isBlank(index.getIndexName())
                    || index.getColumnNames() == null || index.getColumnNames().isEmpty()) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            for (int i = 0; i < index.getColumnNames().size(); i++) {
                String columnName = index.getColumnNames().get(i);
                if (isBlank(columnName)) {
                    continue;
                }
                String sortOrder = index.getSortOrders() != null && i < index.getSortOrders().size()
                        ? index.getSortOrders().get(i) : null;
                String columnSql = quoteIdentifier(columnName);
                if ("DESC".equalsIgnoreCase(sortOrder)) {
                    columnSql += " DESC";
                } else if ("ASC".equalsIgnoreCase(sortOrder)) {
                    columnSql += " ASC";
                }
                columns.add(columnSql);
            }
            if (columns.isEmpty()) {
                continue;
            }
            statements.add("CREATE " + (index.isUnique() ? "UNIQUE " : "") + "INDEX "
                    + quoteIdentifier(index.getIndexName()) + " ON " + qualifiedTableName(tableMeta)
                    + " (" + String.join(", ", columns) + ");");
        }
        return statements;
    }

    @Override
    public String handleConflict(TableMeta tableMeta, int strategy) {
        String createTable = generateCreateTable(tableMeta);
        switch (strategy) {
            case 1:
                // 内部 CREATE TABLE 不带分号，防止 TaskController 的 split(";") 将 IF 批次拆坏。
                return "IF OBJECT_ID(" + objectIdLiteral(tableMeta) + ", N'U') IS NULL\nBEGIN\n"
                        + removeTrailingSemicolon(createTable) + "\nEND;";
            case 2:
                // SQL Server 2008+ 可执行；不依赖 2016+ 的 DROP TABLE IF EXISTS。
                return "IF OBJECT_ID(" + objectIdLiteral(tableMeta) + ", N'U') IS NOT NULL\nDROP TABLE "
                        + qualifiedTableName(tableMeta) + ";\n" + createTable;
            case 3:
            default:
                return createTable;
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        return SqlDialectUtil.quoteIdentifier(identifier, getDbType());
    }

    private String buildColumnDefinition(ColumnMeta column) {
        String typeName = safeTypeName(column);
        StringBuilder definition = new StringBuilder("  ")
                .append(quoteIdentifier(column.getColumnName()))
                .append(" ")
                .append(typeName);
        if (column.isAutoIncrement()) {
            definition.append(" IDENTITY(1,1)");
        }
        // SQL Server 不允许 IDENTITY 列同时定义 DEFAULT 约束。
        if (!column.isAutoIncrement() && !isBlank(column.getDefaultValue())) {
            String defaultValue = SqlDefaultExpressionNormalizer.normalize(column.getDefaultValue(), getDbType());
            if (defaultValue != null) {
                definition.append(" DEFAULT ").append(defaultValue);
            } else {
                log.warn("跳过无法安全转换为 SQL Server 默认值的表达式: column={}, default={}",
                        column.getColumnName(), column.getDefaultValue());
            }
        }
        if (!column.isNullable()) {
            definition.append(" NOT NULL");
        }
        return definition.toString();
    }

    private String safeTypeName(ColumnMeta column) {
        if (isBlank(column.getOriginalTypeName())) {
            return "VARCHAR(255)";
        }
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                column.getOriginalTypeName(), getDbType(), false);
        if (validation.isValid()) {
            return validation.getNormalized();
        }
        log.warn("跳过不安全的 SQL Server 类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                column.getColumnName(), column.getOriginalTypeName(), validation.getReason());
        return "VARCHAR(255)";
    }

    private void appendPrimaryKey(TableMeta tableMeta, List<String> definitions) {
        TableMeta.PrimaryKeyMeta primaryKey = tableMeta.getPrimaryKey();
        if (primaryKey == null || primaryKey.getColumnNames() == null || primaryKey.getColumnNames().isEmpty()) {
            return;
        }
        List<String> columns = new ArrayList<>();
        for (String columnName : primaryKey.getColumnNames()) {
            if (!isBlank(columnName)) {
                columns.add(quoteIdentifier(columnName));
            }
        }
        if (columns.isEmpty()) {
            return;
        }
        String prefix = isBlank(primaryKey.getConstraintName()) ? "  PRIMARY KEY" : "  CONSTRAINT "
                + quoteIdentifier(primaryKey.getConstraintName()) + " PRIMARY KEY";
        definitions.add(prefix + " (" + String.join(", ", columns) + ")");
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        return SqlDialectUtil.quoteTableName(tableMeta.getSchemaName(), tableMeta.getTableName(), getDbType());
    }

    private String objectIdLiteral(TableMeta tableMeta) {
        return "N'" + qualifiedTableName(tableMeta).replace("'", "''") + "'";
    }

    private String removeTrailingSemicolon(String sql) {
        String result = sql.trim();
        return result.endsWith(";") ? result.substring(0, result.length() - 1) : result;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
