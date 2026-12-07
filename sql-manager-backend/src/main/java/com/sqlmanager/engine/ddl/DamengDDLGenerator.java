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
 * 达梦（DM8）目标端 DDL 生成器。
 *
 * <h3>方言要点</h3>
 * <ul>
 *   <li>标识符使用双引号包裹（{@code "schema"."table"}），与 Oracle 方言一致，不做大小写折叠；
 *       因此 DDL、批量写入与目标表存在性检查使用完全相同的物理名称。</li>
 *   <li>自增列使用内联 {@code IDENTITY(1,1)}（达梦官方 Oracle/SQL Server 迁移文档示例写法），
 *       不使用 Oracle 的 SEQUENCE+TRIGGER 方案：内联身份列可由目标库自行维护后续取值。</li>
 *   <li>表/列注释使用独立的 {@code COMMENT ON} 语句，与 Oracle/PG 方言一致。</li>
 *   <li>达梦没有 MySQL 的 ENGINE/CHARSET 声明；字符集在实例/列级配置。</li>
 * </ul>
 *
 * <h3>版本与服务端前提（没有对应测试替代，必须在真实达梦上验收）</h3>
 * <ul>
 *   <li>{@code CREATE TABLE IF NOT EXISTS} 需要 DM 8.1.2.70 及以上；低版本会在执行阶段
 *       直接报语法错误并让任务失败关闭，不会静默改写目标结构。使用“覆盖建表/仅当不存在时建表”
 *       策略的部署应先确认版本，或改用“跳过建表”。</li>
 *   <li>VARCHAR 的声明长度上限可达 32767，但单行长度受页大小限制（8K 页约 3879 字节、
 *       16K 页约 7979、32K 页约 16179），超限时写入会报“记录超长”。宽字符行必须按实例页大小验收。</li>
 *   <li>VARCHAR/CHAR 的长度单位由实例参数 {@code LENGTH_IN_CHAR} 决定（0=字节，1=字符）。
 *       源库按字符计长而达梦按字节计长时，多字节数据会写满甚至溢出；需要字符语义时应开启
 *       {@code LENGTH_IN_CHAR=1}，或为关键列配置显式的 {@code VARCHAR(n CHAR)} 自定义规则。</li>
 * </ul>
 *
 * <p>生成器只负责“列、主键、受支持二级索引、注释”这一受支持子集；外键、{@code CHECK}
 * 与触发器不在生成范围内。</p>
 */
@Component
@Slf4j
public class DamengDDLGenerator implements DDLGenerator {

    private static final String IDENTITY_CLAUSE = " NOT NULL IDENTITY(1,1)";

    @Override
    public String getDbType() {
        return "DAMENG";
    }

    @Override
    public String generateCreateTable(TableMeta tableMeta) {
        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE ").append(qualifiedTableName(tableMeta)).append(" (\n");

        List<String> columnDefs = new ArrayList<>();
        for (ColumnMeta column : tableMeta.getColumns()) {
            columnDefs.add(buildColumnDef(column));
        }
        appendPrimaryKey(tableMeta, columnDefs);

        ddl.append(String.join(",\n", columnDefs));
        ddl.append("\n);");

        appendComments(tableMeta, ddl);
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
            List<String> columns = index.getColumnNames().stream()
                    .filter(column -> !isBlank(column))
                    .map(this::quoteIdentifier)
                    .collect(Collectors.toList());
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
        switch (strategy) {
            case 1: // 跳过：依赖 DM 8.1.2.70+ 的 IF NOT EXISTS；低版本在此失败关闭
                return generateCreateTable(tableMeta)
                        .replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS");
            case 2: // 覆盖：先幂等 DROP 再重建；不做级联删除，目标端未知依赖必须显式失败
                return "DROP TABLE IF EXISTS " + qualifiedTableName(tableMeta) + ";\n"
                        + generateCreateTable(tableMeta);
            case 3: // 报错：直接返回建表语句，由目标库在表已存在时报错
            default:
                return generateCreateTable(tableMeta);
        }
    }

    @Override
    public String quoteIdentifier(String identifier) {
        return SqlDialectUtil.quoteIdentifier(identifier, getDbType());
    }

    /**
     * 列定义：类型 → 身份列/非空 → 默认值。
     *
     * <p>身份列使用达梦官方示例的 {@code NOT NULL IDENTITY(1,1)} 顺序，并且不再生成
     * {@code DEFAULT}（自增列与默认值互斥）；非身份列的默认值只接受
     * {@link SqlDefaultExpressionNormalizer} 能安全移植的字面量或当前时间表达式。</p>
     */
    private String buildColumnDef(ColumnMeta column) {
        StringBuilder definition = new StringBuilder("  ")
                .append(quoteIdentifier(column.getColumnName()))
                .append(" ")
                .append(safeTypeName(column));

        if (column.isAutoIncrement()) {
            definition.append(IDENTITY_CLAUSE);
            return definition.toString();
        }
        if (!column.isNullable()) {
            definition.append(" NOT NULL");
        }
        if (!isBlank(column.getDefaultValue())) {
            String defaultValue = SqlDefaultExpressionNormalizer.normalize(
                    column.getDefaultValue(), getDbType());
            if (defaultValue != null) {
                definition.append(" DEFAULT ").append(defaultValue);
            } else {
                log.warn("跳过无法安全转换为达梦默认值的表达式: column={}, default={}",
                        column.getColumnName(), column.getDefaultValue());
            }
        }
        return definition.toString();
    }

    private void appendPrimaryKey(TableMeta tableMeta, List<String> columnDefs) {
        TableMeta.PrimaryKeyMeta primaryKey = tableMeta.getPrimaryKey();
        if (primaryKey == null || primaryKey.getColumnNames() == null
                || primaryKey.getColumnNames().isEmpty()) {
            return;
        }
        List<String> columns = primaryKey.getColumnNames().stream()
                .filter(column -> !isBlank(column))
                .map(this::quoteIdentifier)
                .collect(Collectors.toList());
        if (columns.isEmpty()) {
            return;
        }
        String prefix = isBlank(primaryKey.getConstraintName())
                ? "  PRIMARY KEY"
                : "  CONSTRAINT " + quoteIdentifier(primaryKey.getConstraintName()) + " PRIMARY KEY";
        columnDefs.add(prefix + " (" + String.join(", ", columns) + ")");
    }

    /** 表与列注释使用独立的 COMMENT ON 语句（与 Oracle/PG 一致），字符串单引号转义。 */
    private void appendComments(TableMeta tableMeta, StringBuilder ddl) {
        if (!isBlank(tableMeta.getComment())) {
            ddl.append("\nCOMMENT ON TABLE ").append(qualifiedTableName(tableMeta))
                    .append(" IS '").append(escapeString(tableMeta.getComment())).append("';");
        }
        for (ColumnMeta column : tableMeta.getColumns()) {
            if (isBlank(column.getComment())) {
                continue;
            }
            ddl.append("\nCOMMENT ON COLUMN ").append(qualifiedTableName(tableMeta))
                    .append(".").append(quoteIdentifier(column.getColumnName()))
                    .append(" IS '").append(escapeString(column.getComment())).append("';");
        }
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
        log.warn("跳过不安全的达梦类型表达式，使用 VARCHAR(255): column={}, type={}, reason={}",
                column.getColumnName(), column.getOriginalTypeName(), validation.getReason());
        return "VARCHAR(255)";
    }

    private String qualifiedTableName(TableMeta tableMeta) {
        return SqlDialectUtil.quoteTableName(
                tableMeta.getSchemaName(), tableMeta.getTableName(), getDbType());
    }

    private String escapeString(String value) {
        return value.replace("'", "''");
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
