package com.sqlmanager.service;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds the target table model and row conversion contract from one source
 * metadata model. Both execution and DDL preview must use this planner so they
 * cannot drift into separate type-mapping implementations.
 */
@Service
public class TargetTablePlanner {

    @Resource
    private TypeMappingEngine typeMappingEngine;

    public Plan plan(String srcDbType, String destDbType, TableMeta sourceTable,
                     String destSchema, String destTable) {
        if (sourceTable == null || sourceTable.getColumns() == null || sourceTable.getColumns().isEmpty()) {
            throw new PlanningException("源表不存在或没有列定义", "mapping.sourceTable.notFound");
        }
        if (isBlank(destTable)) {
            throw new PlanningException("目标表名不能为空", "mapping.destinationTable.required");
        }

        List<ColumnMeta> targetColumns = new ArrayList<>();
        List<MigrationContext.ColumnMapping> columnMappings = new ArrayList<>();
        for (int index = 0; index < sourceTable.getColumns().size(); index++) {
            ColumnMeta sourceColumn = sourceTable.getColumns().get(index);
            if (sourceColumn == null || isBlank(sourceColumn.getColumnName())) {
                throw new PlanningException("源表包含缺少列名的元数据", "mapping.sourceColumn.invalid");
            }

            String destinationType = resolveDestinationType(srcDbType, destDbType, sourceColumn);
            SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                    destinationType, destDbType, false);
            if (!validation.isValid()) {
                throw new PlanningException("列 " + sourceColumn.getColumnName()
                        + " 的目标类型表达式不安全或无法解析: " + validation.getReason(),
                        "mapping.destinationType.invalid", sourceColumn.getColumnName());
            }
            destinationType = validation.getNormalized();
            validateIndexedType(sourceTable, sourceColumn, destinationType, destDbType);
            validateAutoIncrementType(sourceColumn, destinationType, destDbType);
            int destinationJdbcType = toJdbcType(destinationType);
            int ordinal = sourceColumn.getOrdinalPosition() != null
                    ? sourceColumn.getOrdinalPosition() : index + 1;

            columnMappings.add(MigrationContext.ColumnMapping.builder()
                    .srcColumnName(sourceColumn.getColumnName())
                    .srcJdbcType(sourceColumn.getJdbcType() != null ? sourceColumn.getJdbcType() : Types.OTHER)
                    .srcTypeName(sourceColumn.getOriginalTypeName())
                    .destColumnName(sourceColumn.getColumnName())
                    .destTypeName(destinationType)
                    .destJdbcType(destinationJdbcType)
                    .ordinalPosition(ordinal)
                    .build());

            targetColumns.add(ColumnMeta.builder()
                    .columnName(sourceColumn.getColumnName())
                    .originalTypeName(destinationType)
                    .jdbcType(destinationJdbcType)
                    .bridgeType(sourceColumn.getBridgeType())
                    .precision(sourceColumn.getPrecision())
                    .scale(sourceColumn.getScale())
                    .charMaxLength(sourceColumn.getCharMaxLength())
                    .nullable(sourceColumn.isNullable())
                    .defaultValue(sourceColumn.getDefaultValue())
                    .comment(sourceColumn.getComment())
                    .primaryKey(sourceColumn.isPrimaryKey())
                    .autoIncrement(sourceColumn.isAutoIncrement())
                    .charset(sourceColumn.getCharset())
                    .collation(sourceColumn.getCollation())
                    .ordinalPosition(ordinal)
                    .build());
        }

        TableMeta targetTable = TableMeta.builder()
                .schemaName(destSchema)
                .tableName(destTable)
                .comment(sourceTable.getComment())
                .columns(targetColumns)
                .primaryKey(sourceTable.getPrimaryKey())
                .indexes(sourceTable.getIndexes())
                .constraints(sourceTable.getConstraints())
                .estimatedRowCount(sourceTable.getEstimatedRowCount())
                .build();
        return new Plan(targetTable, columnMappings);
    }

    private String resolveDestinationType(String srcDbType, String destDbType, ColumnMeta sourceColumn) {
        TypeMatchResult result = typeMappingEngine.mapType(srcDbType, destDbType, sourceColumn);
        if (result != null && result.isSuccess() && !isBlank(result.getDestType())) {
            return result.getDestType();
        }

        String sourceType = sourceColumn.getOriginalTypeName() == null
                ? "" : sourceColumn.getOriginalTypeName().trim().toUpperCase(Locale.ROOT);
        if ("MYSQL".equals(normalizedDatabase(srcDbType))
                && "MYSQL".equals(normalizedDatabase(destDbType))
                && (sourceType.startsWith("ENUM(") || sourceType.equals("ENUM")
                || sourceType.startsWith("SET(") || sourceType.equals("SET"))) {
            throw unmappedType(srcDbType, destDbType, sourceColumn, result);
        }

        if (isCharacterJdbcType(sourceColumn.getJdbcType())) {
            switch (normalizedDatabase(destDbType)) {
                case "MYSQL":
                    return "LONGTEXT";
                case "POSTGRESQL":
                case "HIGHGO":
                    return "TEXT";
                case "SQLSERVER":
                    return "NVARCHAR(MAX)";
                default:
                    break;
            }
        }

        throw unmappedType(srcDbType, destDbType, sourceColumn, result);
    }

    private PlanningException unmappedType(String srcDbType, String destDbType,
                                            ColumnMeta sourceColumn, TypeMatchResult result) {
        String reason = result != null ? result.getFailReason() : "映射引擎没有返回结果";
        return new PlanningException("列 " + sourceColumn.getColumnName() + " 的源类型 "
                + sourceColumn.getOriginalTypeName() + " 无法安全映射 " + normalizedDatabase(srcDbType)
                + " -> " + normalizedDatabase(destDbType) + ": " + reason
                + "。请先添加经过验证的自定义类型映射",
                "mapping.type.unmapped", sourceColumn.getColumnName(), sourceColumn.getOriginalTypeName(),
                normalizedDatabase(srcDbType), normalizedDatabase(destDbType));
    }

    private boolean isCharacterJdbcType(Integer jdbcType) {
        return jdbcType != null && (jdbcType == Types.CHAR || jdbcType == Types.VARCHAR
                || jdbcType == Types.LONGVARCHAR || jdbcType == Types.NCHAR
                || jdbcType == Types.NVARCHAR || jdbcType == Types.LONGNVARCHAR
                || jdbcType == Types.CLOB || jdbcType == Types.NCLOB);
    }

    private void validateAutoIncrementType(ColumnMeta sourceColumn, String destinationType, String destDbType) {
        if (!sourceColumn.isAutoIncrement()) {
            return;
        }
        String database = normalizedDatabase(destDbType);
        String type = destinationType.toUpperCase(Locale.ROOT);
        boolean supported;
        switch (database) {
            case "MYSQL":
                supported = type.matches("(?:TINYINT|SMALLINT|MEDIUMINT|INT|INTEGER|BIGINT)(?: UNSIGNED)?");
                break;
            case "POSTGRESQL":
            case "HIGHGO":
                supported = type.matches("SMALLINT|INT|INTEGER|BIGINT|SERIAL|BIGSERIAL");
                break;
            case "SQLSERVER":
                supported = type.matches("TINYINT|SMALLINT|INT|INTEGER|BIGINT")
                        || type.matches("(?:DECIMAL|NUMERIC)\\([0-9]+,0\\)");
                break;
            default:
                return;
        }
        if (!supported) {
            throw new PlanningException("列 " + sourceColumn.getColumnName() + " 的自增语义无法由目标类型 "
                    + destinationType + " 在 " + database + " 中安全保持",
                    "mapping.identity.unsupported", sourceColumn.getColumnName(), destinationType, database);
        }
    }

    private void validateIndexedType(TableMeta sourceTable, ColumnMeta sourceColumn,
                                     String destinationType, String destDbType) {
        if (!isKeyOrIndexColumn(sourceTable, sourceColumn)) {
            return;
        }
        String database = normalizedDatabase(destDbType);
        String type = destinationType.toUpperCase(Locale.ROOT);
        boolean unsupported = false;
        if ("MYSQL".equals(database)) {
            unsupported = type.contains("TEXT") || type.contains("BLOB") || type.startsWith("JSON");
        } else if ("SQLSERVER".equals(database)) {
            unsupported = type.contains("(MAX)") || type.equals("TEXT") || type.equals("NTEXT")
                    || type.equals("IMAGE") || type.startsWith("XML");
        } else if ("POSTGRESQL".equals(database) || "HIGHGO".equals(database)) {
            unsupported = type.startsWith("JSON") || type.startsWith("XML");
        }
        if (unsupported) {
            throw new PlanningException("列 " + sourceColumn.getColumnName() + " 属于主键或索引，目标类型 "
                    + destinationType + " 在 " + database + " 中不能作为普通索引键",
                    "mapping.indexedType.unsupported", sourceColumn.getColumnName(), destinationType, database);
        }
    }

    private boolean isKeyOrIndexColumn(TableMeta table, ColumnMeta column) {
        String columnName = column.getColumnName();
        if (column.isPrimaryKey() || containsColumn(
                table.getPrimaryKey() == null ? null : table.getPrimaryKey().getColumnNames(), columnName)) {
            return true;
        }
        if (table.getIndexes() != null) {
            for (com.sqlmanager.engine.metadata.model.IndexMeta index : table.getIndexes()) {
                if (index != null && containsColumn(index.getColumnNames(), columnName)) {
                    return true;
                }
            }
        }
        if (table.getConstraints() != null) {
            for (TableMeta.ConstraintMeta constraint : table.getConstraints()) {
                if (constraint != null && containsColumn(constraint.getColumnNames(), columnName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean containsColumn(List<String> columnNames, String expected) {
        if (columnNames == null) {
            return false;
        }
        for (String columnName : columnNames) {
            if (columnName != null && columnName.equalsIgnoreCase(expected)) {
                return true;
            }
        }
        return false;
    }

    private int toJdbcType(String destinationType) {
        String type = destinationType.toUpperCase(Locale.ROOT);
        if (type.startsWith("BIGINT") || type.startsWith("BIGSERIAL")) {
            return Types.BIGINT;
        }
        if (type.startsWith("TINYINT")) {
            return Types.TINYINT;
        }
        if (type.startsWith("SMALLINT")) {
            return Types.SMALLINT;
        }
        if (type.startsWith("INT") || type.startsWith("INTEGER") || type.startsWith("SERIAL")) {
            return Types.INTEGER;
        }
        if (type.startsWith("DECIMAL") || type.startsWith("NUMERIC") || type.startsWith("NUMBER")
                || type.startsWith("MONEY") || type.startsWith("SMALLMONEY")) {
            return Types.DECIMAL;
        }
        if (type.startsWith("DOUBLE") || type.startsWith("FLOAT") || type.startsWith("REAL")) {
            return Types.DOUBLE;
        }
        if ("BOOLEAN".equals(type) || "BOOL".equals(type) || "BIT".equals(type)) {
            return Types.BOOLEAN;
        }
        if (type.startsWith("TIMESTAMP WITH TIME ZONE")
                || type.startsWith("TIMESTAMP WITH LOCAL TIME ZONE")
                || type.startsWith("DATETIMEOFFSET")) {
            return Types.TIMESTAMP_WITH_TIMEZONE;
        }
        if (type.startsWith("TIME WITH TIME ZONE")) {
            return Types.TIME_WITH_TIMEZONE;
        }
        if (type.startsWith("DATE") && !type.startsWith("DATETIME")) {
            return Types.DATE;
        }
        if (type.startsWith("TIME") && !type.startsWith("TIMESTAMP")) {
            return Types.TIME;
        }
        if (type.startsWith("TIMESTAMP") || type.startsWith("DATETIME")) {
            return Types.TIMESTAMP;
        }
        if (type.contains("BINARY") || type.contains("BLOB") || type.startsWith("BYTEA")
                || type.startsWith("RAW") || type.startsWith("BIT(")) {
            return Types.VARBINARY;
        }
        if (type.startsWith("XML")) {
            return Types.SQLXML;
        }
        if (type.contains("TEXT") || type.contains("CLOB") || type.startsWith("JSON")) {
            return Types.LONGVARCHAR;
        }
        if (type.contains("CHAR") || type.startsWith("UUID") || type.startsWith("UNIQUEIDENTIFIER")) {
            return Types.VARCHAR;
        }
        return Types.OTHER;
    }

    private String normalizedDatabase(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static final class PlanningException extends IllegalStateException {
        private final String messageKey;
        private final Object[] messageArgs;

        private PlanningException(String message, String messageKey, Object... messageArgs) {
            super(message);
            this.messageKey = messageKey;
            this.messageArgs = messageArgs == null ? new Object[0] : messageArgs.clone();
        }

        public String getMessageKey() {
            return messageKey;
        }

        public Object[] getMessageArgs() {
            return messageArgs.clone();
        }
    }

    public static final class Plan {
        private final TableMeta targetTable;
        private final List<MigrationContext.ColumnMapping> columnMappings;

        private Plan(TableMeta targetTable, List<MigrationContext.ColumnMapping> columnMappings) {
            this.targetTable = targetTable;
            this.columnMappings = columnMappings;
        }

        public TableMeta getTargetTable() {
            return targetTable;
        }

        public List<MigrationContext.ColumnMapping> getColumnMappings() {
            return columnMappings;
        }
    }
}
