package com.sqlmanager.service;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.engine.typemapping.SqlTypeExpressionValidator;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the target table model and row conversion contract from one source
 * metadata model. Both execution and DDL preview must use this planner so they
 * cannot drift into separate type-mapping implementations.
 */
@Service
public class TargetTablePlanner {

    // Keep room below MySQL's 65,535-byte logical row limit for record headers,
    // the null bitmap, and storage-engine bookkeeping.
    private static final long MYSQL_SAFE_INLINE_ROW_BYTES = 65_000L;
    private static final long MYSQL_ROW_BASE_OVERHEAD_BYTES = 64L;
    private static final long MYSQL_LOB_REFERENCE_BYTES = 20L;
    private static final long DEFAULT_MYSQL_MAX_INDEX_KEY_BYTES = 3_072L;
    private static final long SQL_SERVER_SAFE_INDEX_KEY_BYTES = 900L;
    private static final long SQL_SERVER_SAFE_FIXED_ROW_BYTES = 8_000L;
    private static final int UTF8MB4_MAX_BYTES_PER_CHARACTER = 4;
    private static final Pattern MYSQL_CHARACTER_TYPE = Pattern.compile(
            "^(CHAR|NCHAR|VARCHAR|NVARCHAR)\\(([0-9]+)\\)$");
    private static final Pattern MYSQL_BINARY_TYPE = Pattern.compile(
            "^(BINARY|VARBINARY)\\(([0-9]+)\\)$");
    private static final Pattern PARAMETERIZED_TYPE = Pattern.compile(
            "^[A-Z ]+\\(([0-9]+)(?:,([0-9]+))?\\)$");

    @Resource
    private TypeMappingEngine typeMappingEngine;

    @Value("${migration.mysql-max-index-key-bytes:3072}")
    private long mysqlMaxIndexKeyBytes = DEFAULT_MYSQL_MAX_INDEX_KEY_BYTES;

    public Plan plan(String srcDbType, String destDbType, TableMeta sourceTable,
                     String destSchema, String destTable) {
        return plan(srcDbType, destDbType, sourceTable, destSchema, destTable, true, true);
    }

    /**
     * @param validateGeneratedStructure whether constraints that only apply to newly generated DDL
     *                                   should be enforced. Data-only migration into an existing
     *                                   target table can disable these checks.
     */
    public Plan plan(String srcDbType, String destDbType, TableMeta sourceTable,
                     String destSchema, String destTable, boolean validateGeneratedStructure) {
        return plan(srcDbType, destDbType, sourceTable, destSchema, destTable,
                validateGeneratedStructure, true);
    }

    /**
     * @param validateGeneratedStructure whether constraints that only apply to newly generated DDL
     *                                   should be enforced
     * @param includeSecondaryIndexes whether source secondary indexes will actually be generated;
     *                                primary keys and declared constraints remain structural
     */
    public Plan plan(String srcDbType, String destDbType, TableMeta sourceTable,
                     String destSchema, String destTable, boolean validateGeneratedStructure,
                     boolean includeSecondaryIndexes) {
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
            if (validateGeneratedStructure && "MYSQL".equals(normalizedDatabase(destDbType))) {
                destinationType = normalizeMySqlCharacterCapacity(
                        sourceTable, sourceColumn, destinationType, includeSecondaryIndexes);
            }
            SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                    destinationType, destDbType, false);
            if (!validation.isValid()) {
                throw new PlanningException("列 " + sourceColumn.getColumnName()
                        + " 的目标类型表达式不安全或无法解析: " + validation.getReason(),
                        "mapping.destinationType.invalid", sourceColumn.getColumnName());
            }
            destinationType = validation.getNormalized();
            if (validateGeneratedStructure) {
                validateIndexedType(sourceTable, sourceColumn, destinationType, destDbType,
                        includeSecondaryIndexes);
                validateAutoIncrementType(sourceColumn, destinationType, destDbType);
            }
            int destinationJdbcType = toJdbcType(destinationType, destDbType);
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

        if (validateGeneratedStructure) {
            String destinationDatabase = normalizedDatabase(destDbType);
            if ("MYSQL".equals(destinationDatabase)) {
                validateMySqlIndexCapacity(sourceTable, targetColumns, includeSecondaryIndexes);
                enforceMySqlInlineRowCapacity(
                        sourceTable, targetColumns, columnMappings, includeSecondaryIndexes);
            } else if ("SQLSERVER".equals(destinationDatabase)) {
                validateSqlServerIndexCapacity(sourceTable, targetColumns, includeSecondaryIndexes);
                validateSqlServerFixedRowCapacity(targetColumns);
            }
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

    private String normalizeMySqlCharacterCapacity(TableMeta sourceTable, ColumnMeta sourceColumn,
                                                    String destinationType,
                                                    boolean includeSecondaryIndexes) {
        MySqlCharacterType characterType = parseMySqlCharacterType(destinationType);
        if (characterType == null) {
            return destinationType;
        }
        long inlineBytes = characterType.inlineBytes();
        boolean fixedLengthLimitExceeded = characterType.fixedLength && characterType.length > 255;
        boolean rowLimitExceeded = MYSQL_ROW_BASE_OVERHEAD_BYTES + inlineBytes > MYSQL_SAFE_INLINE_ROW_BYTES;
        if (!fixedLengthLimitExceeded && !rowLimitExceeded) {
            return destinationType;
        }
        if (isKeyOrIndexColumn(sourceTable, sourceColumn, includeSecondaryIndexes)) {
            throw mysqlIndexedCapacityError(sourceColumn.getColumnName(), destinationType);
        }
        return mysqlTextTypeForBytes(characterType.maximumValueBytes());
    }

    private void validateMySqlIndexCapacity(TableMeta sourceTable, List<ColumnMeta> targetColumns,
                                            boolean includeSecondaryIndexes) {
        long maximumKeyBytes = effectiveMySqlMaxIndexKeyBytes();

        for (List<String> indexColumns : indexColumnGroups(sourceTable, includeSecondaryIndexes)) {
            long keyBytes = 0L;
            String firstColumn = null;
            String firstType = null;
            for (String columnName : indexColumns) {
                ColumnMeta targetColumn = findColumn(targetColumns, columnName);
                if (targetColumn == null) {
                    throw unresolvedColumnReference(columnName);
                }
                if (firstColumn == null) {
                    firstColumn = targetColumn.getColumnName();
                    firstType = targetColumn.getOriginalTypeName();
                }
                keyBytes = saturatedAdd(keyBytes, estimateMySqlIndexBytes(targetColumn.getOriginalTypeName()));
            }
            if (keyBytes > maximumKeyBytes) {
                throw new PlanningException("索引或唯一键 " + indexColumns + " 按 utf8mb4 最坏情况需要 "
                        + keyBytes + " 字节，超过当前配置的 MySQL InnoDB " + maximumKeyBytes
                        + " 字节索引键上限",
                        "mapping.indexedType.unsupported", firstColumn, firstType, "MYSQL");
            }
        }
    }

    private long effectiveMySqlMaxIndexKeyBytes() {
        return mysqlMaxIndexKeyBytes > 0L ? mysqlMaxIndexKeyBytes : DEFAULT_MYSQL_MAX_INDEX_KEY_BYTES;
    }

    private void validateSqlServerIndexCapacity(TableMeta sourceTable, List<ColumnMeta> targetColumns,
                                                boolean includeSecondaryIndexes) {
        for (List<String> indexColumns : indexColumnGroups(sourceTable, includeSecondaryIndexes)) {
            long keyBytes = 0L;
            String firstColumn = null;
            String firstType = null;
            for (String columnName : indexColumns) {
                ColumnMeta targetColumn = findColumn(targetColumns, columnName);
                if (targetColumn == null) {
                    throw unresolvedColumnReference(columnName);
                }
                if (firstColumn == null) {
                    firstColumn = targetColumn.getColumnName();
                    firstType = targetColumn.getOriginalTypeName();
                }
                keyBytes = saturatedAdd(keyBytes,
                        estimateSqlServerIndexBytes(targetColumn.getOriginalTypeName()));
            }
            if (keyBytes > SQL_SERVER_SAFE_INDEX_KEY_BYTES) {
                throw new PlanningException("索引或唯一键 " + indexColumns + " 最坏情况需要 "
                        + keyBytes + " 字节，超过 SQL Server 兼容预算 "
                        + SQL_SERVER_SAFE_INDEX_KEY_BYTES + " 字节",
                        "mapping.indexedType.unsupported", firstColumn, firstType, "SQLSERVER");
            }
        }
    }

    private void validateSqlServerFixedRowCapacity(List<ColumnMeta> targetColumns) {
        long fixedBytes = 16L + (targetColumns.size() + 7L) / 8L;
        for (ColumnMeta column : targetColumns) {
            fixedBytes = saturatedAdd(fixedBytes,
                    estimateSqlServerFixedRowBytes(column.getOriginalTypeName()));
        }
        if (fixedBytes > SQL_SERVER_SAFE_FIXED_ROW_BYTES) {
            throw new PlanningException("目标表按 SQL Server 固定行内类型估算至少需要 "
                    + fixedBytes + " 字节，超过保守的 " + SQL_SERVER_SAFE_FIXED_ROW_BYTES
                    + " 字节预算；请将固定宽度列改为可变长度或 LOB 类型",
                    "mapping.destinationType.invalid", fixedBytes, "SQLSERVER");
        }
    }

    private List<List<String>> indexColumnGroups(TableMeta sourceTable,
                                                 boolean includeSecondaryIndexes) {
        List<List<String>> groups = new ArrayList<>();
        if (sourceTable.getPrimaryKey() != null && sourceTable.getPrimaryKey().getColumnNames() != null) {
            groups.add(sourceTable.getPrimaryKey().getColumnNames());
        }
        if (includeSecondaryIndexes && sourceTable.getIndexes() != null) {
            for (com.sqlmanager.engine.metadata.model.IndexMeta index : sourceTable.getIndexes()) {
                if (index != null && index.getColumnNames() != null) {
                    groups.add(index.getColumnNames());
                }
            }
        }
        if (sourceTable.getConstraints() != null) {
            for (TableMeta.ConstraintMeta constraint : sourceTable.getConstraints()) {
                if (constraint != null && "UNIQUE".equalsIgnoreCase(constraint.getConstraintType())
                        && constraint.getColumnNames() != null) {
                    groups.add(constraint.getColumnNames());
                }
            }
        }
        return groups;
    }

    private long estimateSqlServerIndexBytes(String destinationType) {
        String type = destinationType == null ? "" : destinationType.trim().toUpperCase(Locale.ROOT);
        Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
        if (parameterized.matches()) {
            long length = parsePositiveLong(parameterized.group(1));
            if (type.startsWith("NCHAR(") || type.startsWith("NVARCHAR(")) {
                return multiplySaturated(length, 2L);
            }
            if (type.startsWith("CHAR(") || type.startsWith("VARCHAR(")
                    || type.startsWith("BINARY(") || type.startsWith("VARBINARY(")) {
                return length;
            }
            if (type.startsWith("DECIMAL(") || type.startsWith("NUMERIC(")) {
                if (length <= 9L) return 5L;
                if (length <= 19L) return 9L;
                if (length <= 28L) return 13L;
                return 17L;
            }
            if (type.startsWith("FLOAT(")) {
                return length <= 24L ? 4L : 8L;
            }
        }
        if (type.startsWith("TINYINT") || type.equals("BIT")) return 1L;
        if (type.startsWith("SMALLINT")) return 2L;
        if (type.startsWith("INT") || type.startsWith("REAL") || type.startsWith("SMALLMONEY")) return 4L;
        if (type.startsWith("DATETIMEOFFSET")) return 10L;
        if (type.startsWith("BIGINT") || type.startsWith("FLOAT") || type.startsWith("MONEY")
                || type.startsWith("DATETIME") || type.startsWith("TIMESTAMP")) return 8L;
        if (type.startsWith("UNIQUEIDENTIFIER")) return 16L;
        return 16L;
    }

    private long estimateSqlServerFixedRowBytes(String destinationType) {
        String type = destinationType == null ? "" : destinationType.trim().toUpperCase(Locale.ROOT);
        Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
        if (parameterized.matches()) {
            long length = parsePositiveLong(parameterized.group(1));
            if (type.startsWith("NCHAR(")) return multiplySaturated(length, 2L);
            if (type.startsWith("CHAR(") || type.startsWith("BINARY(")) return length;
            if (type.startsWith("DECIMAL(") || type.startsWith("NUMERIC(")) {
                if (length <= 9L) return 5L;
                if (length <= 19L) return 9L;
                if (length <= 28L) return 13L;
                return 17L;
            }
            if (type.startsWith("FLOAT(")) return length <= 24L ? 4L : 8L;
            if (type.startsWith("DATETIMEOFFSET(")) return 10L;
            if (type.startsWith("DATETIME2(")) return 8L;
            if (type.startsWith("TIME(")) return 5L;
        }
        if (type.equals("BIT") || type.startsWith("TINYINT")) return 1L;
        if (type.startsWith("SMALLINT")) return 2L;
        if (type.startsWith("INT") || type.startsWith("REAL") || type.startsWith("SMALLMONEY")) return 4L;
        if (type.startsWith("DATETIMEOFFSET")) return 10L;
        if (type.startsWith("BIGINT") || type.startsWith("FLOAT") || type.startsWith("MONEY")
                || type.startsWith("DATETIME2") || type.equals("DATETIME")
                || type.equals("TIMESTAMP") || type.equals("ROWVERSION")) return 8L;
        if (type.equals("SMALLDATETIME")) return 4L;
        if (type.equals("DATE")) return 3L;
        if (type.equals("TIME")) return 5L;
        if (type.startsWith("UNIQUEIDENTIFIER")) return 16L;
        // VARCHAR/NVARCHAR/VARBINARY and MAX/LOB declarations are variable-length
        // and therefore do not consume the fixed-width part of SQL Server's row.
        return 0L;
    }

    private void enforceMySqlInlineRowCapacity(TableMeta sourceTable, List<ColumnMeta> targetColumns,
                                               List<MigrationContext.ColumnMapping> columnMappings,
                                               boolean includeSecondaryIndexes) {
        long rowBytes = estimateMySqlRowBytes(targetColumns);
        if (rowBytes <= MYSQL_SAFE_INLINE_ROW_BYTES) {
            return;
        }

        List<MySqlTextFallbackCandidate> candidates = new ArrayList<>();
        for (int index = 0; index < targetColumns.size(); index++) {
            ColumnMeta column = targetColumns.get(index);
            MySqlCharacterType type = parseMySqlCharacterType(column.getOriginalTypeName());
            if (type == null || isKeyOrIndexColumn(
                    sourceTable, column, includeSecondaryIndexes)) {
                continue;
            }
            long savings = Math.max(0L, type.inlineBytes() - MYSQL_LOB_REFERENCE_BYTES);
            candidates.add(new MySqlTextFallbackCandidate(index, type, savings));
        }
        candidates.sort(Comparator.comparingLong(MySqlTextFallbackCandidate::getSavings).reversed());

        for (MySqlTextFallbackCandidate candidate : candidates) {
            if (rowBytes <= MYSQL_SAFE_INLINE_ROW_BYTES) {
                break;
            }
            String fallbackType = mysqlTextTypeForBytes(candidate.type.maximumValueBytes());
            ColumnMeta targetColumn = targetColumns.get(candidate.columnIndex);
            targetColumn.setOriginalTypeName(fallbackType);
            targetColumn.setJdbcType(Types.LONGVARCHAR);
            MigrationContext.ColumnMapping mapping = columnMappings.get(candidate.columnIndex);
            mapping.setDestTypeName(fallbackType);
            mapping.setDestJdbcType(Types.LONGVARCHAR);
            rowBytes = Math.max(0L, rowBytes - candidate.savings);
        }

        if (rowBytes > MYSQL_SAFE_INLINE_ROW_BYTES) {
            throw new PlanningException("目标表按 utf8mb4 最坏情况估算的行内长度为 " + rowBytes
                    + " 字节，超过 MySQL 可安全生成的 " + MYSQL_SAFE_INLINE_ROW_BYTES
                    + " 字节；剩余列无法在不破坏键或索引语义的情况下转为 TEXT",
                    "mapping.destinationType.invalid", sourceTable.getTableName());
        }
    }

    private long estimateMySqlRowBytes(List<ColumnMeta> columns) {
        long bytes = MYSQL_ROW_BASE_OVERHEAD_BYTES + (columns.size() + 7L) / 8L;
        for (ColumnMeta column : columns) {
            bytes = saturatedAdd(bytes, estimateMySqlInlineBytes(column.getOriginalTypeName()));
        }
        return bytes;
    }

    private long estimateMySqlInlineBytes(String destinationType) {
        MySqlCharacterType characterType = parseMySqlCharacterType(destinationType);
        if (characterType != null) {
            return characterType.inlineBytes();
        }
        String type = destinationType == null ? "" : destinationType.toUpperCase(Locale.ROOT);
        Matcher binary = MYSQL_BINARY_TYPE.matcher(type);
        if (binary.matches()) {
            long length = parsePositiveLong(binary.group(2));
            return saturatedAdd(length, "VARBINARY".equals(binary.group(1)) ? lengthPrefixBytes(length) : 0L);
        }
        if (type.contains("TEXT") || type.contains("BLOB") || type.startsWith("JSON")) {
            return MYSQL_LOB_REFERENCE_BYTES;
        }
        if (type.startsWith("TINYINT") || type.startsWith("BOOLEAN") || type.startsWith("BOOL")
                || type.startsWith("YEAR")) {
            return 1L;
        }
        if (type.startsWith("SMALLINT")) {
            return 2L;
        }
        if (type.startsWith("DATETIME") || type.startsWith("TIMESTAMP")) {
            return 8L;
        }
        if (type.startsWith("TIME(")) {
            Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
            long precision = parameterized.matches() ? parsePositiveLong(parameterized.group(1)) : 0L;
            return 3L + Math.min(3L, (precision + 1L) / 2L);
        }
        if (type.startsWith("MEDIUMINT") || "DATE".equals(type) || "TIME".equals(type)) {
            return 3L;
        }
        if (type.startsWith("FLOAT(")) {
            Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
            long precision = parameterized.matches() ? parsePositiveLong(parameterized.group(1)) : 0L;
            return precision >= 25L ? 8L : 4L;
        }
        if (type.startsWith("INT") || type.startsWith("INTEGER") || type.equals("FLOAT")) {
            return 4L;
        }
        if (type.startsWith("BIGINT") || type.startsWith("DOUBLE")) {
            return 8L;
        }
        if (type.startsWith("DECIMAL") || type.startsWith("NUMERIC")) {
            Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
            long precision = parameterized.matches() ? parsePositiveLong(parameterized.group(1)) : 65L;
            return saturatedAdd((precision + 1L) / 2L, 1L);
        }
        if (type.startsWith("BIT(")) {
            Matcher parameterized = PARAMETERIZED_TYPE.matcher(type);
            long bits = parameterized.matches() ? parsePositiveLong(parameterized.group(1)) : 64L;
            return (bits + 7L) / 8L;
        }
        return 16L;
    }

    private long estimateMySqlIndexBytes(String destinationType) {
        MySqlCharacterType characterType = parseMySqlCharacterType(destinationType);
        if (characterType != null) {
            return characterType.maximumValueBytes();
        }
        String type = destinationType == null ? "" : destinationType.toUpperCase(Locale.ROOT);
        Matcher binary = MYSQL_BINARY_TYPE.matcher(type);
        if (binary.matches()) {
            return parsePositiveLong(binary.group(2));
        }
        return estimateMySqlInlineBytes(destinationType);
    }

    private MySqlCharacterType parseMySqlCharacterType(String destinationType) {
        if (destinationType == null) {
            return null;
        }
        Matcher matcher = MYSQL_CHARACTER_TYPE.matcher(destinationType.trim().toUpperCase(Locale.ROOT));
        if (!matcher.matches()) {
            return null;
        }
        return new MySqlCharacterType(parsePositiveLong(matcher.group(2)),
                "CHAR".equals(matcher.group(1)) || "NCHAR".equals(matcher.group(1)));
    }

    private String mysqlTextTypeForBytes(long maximumValueBytes) {
        if (maximumValueBytes <= 65_535L) {
            return "TEXT";
        }
        if (maximumValueBytes <= 16_777_215L) {
            return "MEDIUMTEXT";
        }
        return "LONGTEXT";
    }

    private PlanningException mysqlIndexedCapacityError(String columnName, String destinationType) {
        return new PlanningException("列 " + columnName + " 属于主键、唯一键或索引，目标类型 "
                + destinationType + " 按 utf8mb4 容量需要降级为 TEXT，无法保留完整索引语义",
                "mapping.indexedType.unsupported", columnName, destinationType, "MYSQL");
    }

    private ColumnMeta findColumn(List<ColumnMeta> columns, String columnName) {
        if (columnName == null) {
            return null;
        }
        ColumnMeta foldedMatch = null;
        for (ColumnMeta column : columns) {
            if (column != null && sameIdentifier(columnName, column.getColumnName())) {
                return column;
            }
            if (column != null && column.getColumnName() != null
                    && columnName.trim().equalsIgnoreCase(column.getColumnName().trim())) {
                if (foldedMatch != null) {
                    throw ambiguousColumnReference(columnName);
                }
                foldedMatch = column;
            }
        }
        return foldedMatch;
    }

    private long parsePositiveLong(String value) {
        try {
            return Math.max(0L, Long.parseLong(value));
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private long lengthPrefixBytes(long maximumValueBytes) {
        return maximumValueBytes <= 255L ? 1L : 2L;
    }

    private long saturatedAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private long multiplySaturated(long value, long multiplier) {
        if (value > 0L && multiplier > 0L && value > Long.MAX_VALUE / multiplier) {
            return Long.MAX_VALUE;
        }
        return value * multiplier;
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
                    if (sourceColumn.getCharMaxLength() != null && sourceColumn.getCharMaxLength() > 0) {
                        return mysqlTextTypeForBytes(multiplySaturated(
                                sourceColumn.getCharMaxLength(), UTF8MB4_MAX_BYTES_PER_CHARACTER));
                    }
                    return "LONGTEXT";
                case "POSTGRESQL":
                case "HIGHGO":
                    return "TEXT";
                case "DAMENG":
                    // 达梦没有“无长度 VARCHAR”语义；未命中显式规则的长文本列按 TEXT（CLOB 等价）保存。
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
            case "DAMENG":
                // 达梦身份列（IDENTITY(1,1)）只附着在整数类型上；DECIMAL(p,0) 等零小数数值
                // 无法直接表达身份语义，拒绝而不是生成错误 DDL。
                supported = type.matches("TINYINT|SMALLINT|INT|INTEGER|BIGINT");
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
                                     String destinationType, String destDbType,
                                     boolean includeSecondaryIndexes) {
        if (!isKeyOrIndexColumn(sourceTable, sourceColumn, includeSecondaryIndexes)) {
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
        } else if ("DAMENG".equals(database)) {
            // 达梦不允许对大字段（CLOB/BLOB/TEXT/IMAGE/XMLTYPE）列建普通索引或排序。
            unsupported = type.contains("TEXT") || type.contains("CLOB") || type.contains("BLOB")
                    || type.equals("IMAGE") || type.startsWith("XML") || type.startsWith("LONG");
        }
        if (unsupported) {
            throw new PlanningException("列 " + sourceColumn.getColumnName() + " 属于主键或索引，目标类型 "
                    + destinationType + " 在 " + database + " 中不能作为普通索引键",
                    "mapping.indexedType.unsupported", sourceColumn.getColumnName(), destinationType, database);
        }
    }

    private boolean isKeyOrIndexColumn(TableMeta table, ColumnMeta column,
                                       boolean includeSecondaryIndexes) {
        String columnName = column.getColumnName();
        if (column.isPrimaryKey() || containsColumn(
                table.getPrimaryKey() == null ? null : table.getPrimaryKey().getColumnNames(), columnName)) {
            return true;
        }
        if (includeSecondaryIndexes && table.getIndexes() != null) {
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
        boolean foldedMatch = false;
        for (String columnName : columnNames) {
            if (sameIdentifier(columnName, expected)) {
                return true;
            }
            if (columnName != null && expected != null
                    && columnName.trim().equalsIgnoreCase(expected.trim())) {
                if (foldedMatch) {
                    throw ambiguousColumnReference(expected);
                }
                foldedMatch = true;
            }
        }
        return foldedMatch;
    }

    private boolean sameIdentifier(String left, String right) {
        return left != null && right != null && left.trim().equals(right.trim());
    }

    private PlanningException ambiguousColumnReference(String columnName) {
        return new PlanningException("列引用 " + columnName
                + " 只能通过大小写不敏感方式匹配到多个物理列，拒绝猜测目标列",
                "mapping.sourceColumn.invalid", columnName);
    }

    private PlanningException unresolvedColumnReference(String columnName) {
        return new PlanningException("主键、唯一键或索引引用了不存在的物理列 " + columnName,
                "mapping.sourceColumn.invalid", columnName);
    }

    int toJdbcType(String destinationType) {
        return toJdbcType(destinationType, null);
    }

    int toJdbcType(String destinationType, String destinationDatabase) {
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
        if (type.startsWith("DOUBLE") || type.startsWith("BINARY_DOUBLE")) {
            return Types.DOUBLE;
        }
        if (type.startsWith("REAL") || type.startsWith("BINARY_FLOAT")) {
            return Types.REAL;
        }
        if (type.startsWith("FLOAT")) {
            Matcher expression = PARAMETERIZED_TYPE.matcher(type);
            if (expression.matches()) {
                long precision = parsePositiveLong(expression.group(1));
                if ("MYSQL".equals(normalizedDatabase(destinationDatabase))) {
                    return precision <= 24L ? Types.REAL : Types.DOUBLE;
                }
                return precision <= 24L ? Types.REAL : Types.DOUBLE;
            }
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
                || type.startsWith("RAW") || type.startsWith("BIT(") || type.startsWith("IMAGE")) {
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

    private final class MySqlCharacterType {
        private final long length;
        private final boolean fixedLength;

        private MySqlCharacterType(long length, boolean fixedLength) {
            this.length = length;
            this.fixedLength = fixedLength;
        }

        private long maximumValueBytes() {
            if (length > Long.MAX_VALUE / UTF8MB4_MAX_BYTES_PER_CHARACTER) {
                return Long.MAX_VALUE;
            }
            return length * UTF8MB4_MAX_BYTES_PER_CHARACTER;
        }

        private long inlineBytes() {
            long valueBytes = maximumValueBytes();
            return fixedLength ? valueBytes : saturatedAdd(valueBytes, lengthPrefixBytes(valueBytes));
        }
    }

    private final class MySqlTextFallbackCandidate {
        private final int columnIndex;
        private final MySqlCharacterType type;
        private final long savings;

        private MySqlTextFallbackCandidate(int columnIndex, MySqlCharacterType type, long savings) {
            this.columnIndex = columnIndex;
            this.type = type;
            this.savings = savings;
        }

        private long getSavings() {
            return savings;
        }
    }
}
