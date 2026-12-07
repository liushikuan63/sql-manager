package com.sqlmanager.service;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMappingEngineImpl;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TargetTablePlannerTest {

    private TargetTablePlanner planner;

    @BeforeEach
    void setUp() {
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.emptyList());
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();

        planner = new TargetTablePlanner();
        ReflectionTestUtils.setField(planner, "typeMappingEngine", engine);
    }

    @Test
    void buildsTargetMetadataAndConversionContractFromTheSameMappings() {
        ColumnMeta id = ColumnMeta.builder()
                .columnName("id")
                .originalTypeName("int4")
                .jdbcType(Types.INTEGER)
                .bridgeType("INTEGER")
                .precision(10)
                .scale(0)
                .nullable(false)
                .primaryKey(true)
                .autoIncrement(true)
                .comment("identifier")
                .ordinalPosition(1)
                .build();
        ColumnMeta payload = ColumnMeta.builder()
                .columnName("payload")
                .originalTypeName("text")
                .jdbcType(Types.LONGVARCHAR)
                .bridgeType("CLOB")
                .nullable(true)
                .defaultValue("'empty'")
                .comment("body")
                .ordinalPosition(2)
                .build();
        TableMeta source = TableMeta.builder()
                .schemaName("public")
                .tableName("events")
                .comment("event stream")
                .columns(Arrays.asList(id, payload))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .constraintName("pk_events")
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        TargetTablePlanner.Plan plan = planner.plan(
                "POSTGRESQL", "MYSQL", source, "archive", "events_copy");

        TableMeta target = plan.getTargetTable();
        assertEquals("archive", target.getSchemaName());
        assertEquals("events_copy", target.getTableName());
        assertEquals("event stream", target.getComment());
        assertEquals("INT", target.getColumns().get(0).getOriginalTypeName());
        assertEquals(Types.INTEGER, target.getColumns().get(0).getJdbcType());
        assertTrue(target.getColumns().get(0).isAutoIncrement());
        assertEquals("identifier", target.getColumns().get(0).getComment());
        assertEquals("LONGTEXT", target.getColumns().get(1).getOriginalTypeName());
        assertEquals("body", target.getColumns().get(1).getComment());
        assertEquals("LONGTEXT", plan.getColumnMappings().get(1).getDestTypeName());
        assertEquals(Types.LONGVARCHAR, plan.getColumnMappings().get(1).getDestJdbcType());
    }

    @Test
    void usesCapacitySafeTextFallbackForUnmappedCharacterExtensions() {
        TableMeta source = singleColumn("citext", Types.VARCHAR);

        TargetTablePlanner.Plan plan = planner.plan(
                "POSTGRESQL", "SQLSERVER", source, "dbo", "labels");

        assertEquals("NVARCHAR(MAX)", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
    }

    @Test
    void rejectsUnmappedNonCharacterTypesInsteadOfPassingSourceDialectIntoTargetDdl() {
        TableMeta source = singleColumn("ltree", Types.OTHER);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> planner.plan("POSTGRESQL", "MYSQL", source, null, "paths"));

        assertTrue(error.getMessage().contains("请先添加经过验证的自定义类型映射"));
    }

    @Test
    void rejectsDialectUnknownTypeReturnedByMappingEngine() {
        TypeMappingEngine invalidEngine = mock(TypeMappingEngine.class);
        ColumnMeta sourceColumn = ColumnMeta.builder()
                .columnName("payload")
                .originalTypeName("varchar(32)")
                .jdbcType(Types.VARCHAR)
                .ordinalPosition(1)
                .build();
        TableMeta source = TableMeta.builder()
                .tableName("source")
                .columns(Collections.singletonList(sourceColumn))
                .build();
        when(invalidEngine.mapType("MYSQL", "MYSQL", sourceColumn)).thenReturn(
                TypeMatchResult.builder().success(true).destType("VARCHAR2(32)").build());
        TargetTablePlanner invalidPlanner = new TargetTablePlanner();
        ReflectionTestUtils.setField(invalidPlanner, "typeMappingEngine", invalidEngine);

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> invalidPlanner.plan("MYSQL", "MYSQL", source, "app", "target", false));

        assertEquals("mapping.destinationType.invalid", error.getMessageKey());
        assertTrue(error.getMessage().contains("not allowed for destination dialect MYSQL"));
    }

    @Test
    void rejectsAutoIncrementWhenTheMappedTargetTypeCannotPreserveItsSemantics() {
        TableMeta source = TableMeta.builder()
                .tableName("source")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id")
                        .originalTypeName("bigint unsigned")
                        .jdbcType(Types.BIGINT)
                        .autoIncrement(true)
                        .ordinalPosition(1)
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "POSTGRESQL", source, "public", "target"));

        assertEquals("mapping.identity.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("NUMERIC(20,0)"));
    }

    @Test
    void sameDatabasePlanningKeepsIndexedCharacterCapacityInsteadOfUsingLobFallback() {
        TableMeta source = TableMeta.builder()
                .tableName("accounts")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("username")
                        .originalTypeName("varchar(64)")
                        .jdbcType(Types.VARCHAR)
                        .charMaxLength(64)
                        .primaryKey(true)
                        .nullable(false)
                        .ordinalPosition(1)
                        .build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("username"))
                        .build())
                .build();

        TargetTablePlanner.Plan plan = planner.plan(
                "MYSQL", "MYSQL", source, "app", "accounts_copy");

        assertEquals("VARCHAR(64)", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
        String ddl = new MySQLDDLGenerator().generateCreateTable(plan.getTargetTable());
        assertTrue(ddl.contains("`username` VARCHAR(64) NOT NULL"));
        assertTrue(ddl.contains("PRIMARY KEY (`username`)"));
        assertTrue(!ddl.contains("LONGTEXT"));
    }

    @Test
    void sameDatabaseMySqlEnumRequiresAnExplicitSafeSubstitute() {
        TableMeta source = singleColumn("enum('draft','published')", Types.CHAR);

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "MYSQL", source, "app", "articles_copy"));

        assertEquals("mapping.type.unmapped", error.getMessageKey());
        assertTrue(error.getMessage().contains("ENUM/SET"));
    }

    @Test
    void rejectsUnboundedTargetTypesForPrimaryAndSecondaryIndexColumns() {
        TableMeta primaryKeyTable = TableMeta.builder()
                .tableName("documents")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("body")
                        .originalTypeName("text")
                        .jdbcType(Types.LONGVARCHAR)
                        .primaryKey(true)
                        .build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("body"))
                        .build())
                .build();
        TargetTablePlanner.PlanningException primaryError = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "MYSQL", primaryKeyTable, "app", "documents"));
        assertEquals("mapping.indexedType.unsupported", primaryError.getMessageKey());
        assertTrue(primaryError.getMessage().contains("LONGTEXT"));

        TableMeta indexedTable = TableMeta.builder()
                .tableName("labels")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("value")
                        .originalTypeName("citext")
                        .jdbcType(Types.VARCHAR)
                        .build()))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_labels_value")
                        .columnNames(Collections.singletonList("value"))
                        .build()))
                .build();
        TargetTablePlanner.PlanningException indexError = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "SQLSERVER", indexedTable, "dbo", "labels"));
        assertEquals("mapping.indexedType.unsupported", indexError.getMessageKey());
        assertTrue(indexError.getMessage().contains("NVARCHAR(MAX)"));
    }

    @Test
    void preservesTimezoneJdbcTypeInTheConversionContract() {
        TableMeta source = singleColumn("TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE);

        TargetTablePlanner.Plan plan = planner.plan(
                "ORACLE", "SQLSERVER", source, "dbo", "events");

        assertEquals("DATETIMEOFFSET", plan.getColumnMappings().get(0).getDestTypeName());
        assertEquals(Types.TIMESTAMP_WITH_TIMEZONE, plan.getColumnMappings().get(0).getDestJdbcType());
    }

    @Test
    void fallsBackToTextInsteadOfEmittingInvalidMySqlCharacterLengths() {
        TableMeta oversizedVarchar = singleColumn("varchar(100000)", Types.VARCHAR);
        oversizedVarchar.getColumns().get(0).setCharMaxLength(100000);

        TargetTablePlanner.Plan varcharPlan = planner.plan(
                "POSTGRESQL", "MYSQL", oversizedVarchar, "app", "large_text");
        String varcharDdl = new MySQLDDLGenerator().generateCreateTable(varcharPlan.getTargetTable());
        assertTrue(varcharDdl.contains("`value` MEDIUMTEXT"));
        assertTrue(!varcharDdl.contains("VARCHAR(100000)"));

        TableMeta oversizedChar = singleColumn("char(256)", Types.CHAR);
        oversizedChar.getColumns().get(0).setCharMaxLength(256);
        TargetTablePlanner.Plan charPlan = planner.plan(
                "POSTGRESQL", "MYSQL", oversizedChar, "app", "fixed_text");
        String charDdl = new MySQLDDLGenerator().generateCreateTable(charPlan.getTargetTable());
        assertTrue(charDdl.contains("`value` TEXT"));
        assertTrue(!charDdl.contains("CHAR(256)"));
    }

    @Test
    void downgradesLargestNonIndexedCharacterColumnUntilMySqlRowFits() {
        TableMeta source = TableMeta.builder()
                .tableName("wide_rows")
                .columns(Arrays.asList(
                        characterColumn("first_value", "varchar(10000)", 10000, 1),
                        characterColumn("second_value", "varchar(10000)", 10000, 2),
                        ColumnMeta.builder()
                                .columnName("counter")
                                .originalTypeName("bigint")
                                .jdbcType(Types.BIGINT)
                                .ordinalPosition(3)
                                .build()))
                .build();

        TargetTablePlanner.Plan plan = planner.plan(
                "POSTGRESQL", "MYSQL", source, "app", "wide_rows_copy");

        assertEquals("TEXT", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
        assertEquals("VARCHAR(10000)", plan.getTargetTable().getColumns().get(1).getOriginalTypeName());
        assertEquals("TEXT", plan.getColumnMappings().get(0).getDestTypeName());
        assertEquals(Types.LONGVARCHAR, plan.getColumnMappings().get(0).getDestJdbcType());
    }

    @Test
    void rejectsUtf8mb4IndexKeysThatCannotBePreservedWithoutPrefixIndexing() {
        ColumnMeta indexedValue = characterColumn("external_key", "varchar(769)", 769, 1);
        TableMeta source = TableMeta.builder()
                .tableName("indexed_rows")
                .columns(Collections.singletonList(indexedValue))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_external_key")
                        .columnNames(Collections.singletonList("external_key"))
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "MYSQL", source, "app", "indexed_rows_copy"));

        assertEquals("mapping.indexedType.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("3072"));
    }

    @Test
    void ignoresSecondaryIndexesThatWillNotBeCreatedButStillValidatesEnabledOnes() {
        ColumnMeta indexedValue = characterColumn("external_key", "varchar(100000)", 100000, 1);
        TableMeta source = TableMeta.builder()
                .tableName("indexed_rows")
                .columns(Collections.singletonList(indexedValue))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_external_key")
                        .columnNames(Collections.singletonList("external_key"))
                        .build()))
                .build();

        TargetTablePlanner.Plan withoutSecondaryIndexes = planner.plan(
                "POSTGRESQL", "MYSQL", source, "app", "indexed_rows_copy", true, false);
        assertEquals("MEDIUMTEXT",
                withoutSecondaryIndexes.getTargetTable().getColumns().get(0).getOriginalTypeName());

        TargetTablePlanner.PlanningException enabledError = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "MYSQL", source, "app",
                        "indexed_rows_copy", true, true));
        assertEquals("mapping.indexedType.unsupported", enabledError.getMessageKey());
    }

    @Test
    void keepsPrimaryAndUniqueConstraintValidationWhenSecondaryIndexesAreDisabled() {
        TableMeta primaryKeyTable = indexedCharacterTable("pk_value", 226,
                TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("pk_value"))
                        .build(), null, null);
        assertSqlServerIndexBudgetRejected(primaryKeyTable, false);

        TableMeta uniqueConstraintTable = indexedCharacterTable("unique_value", 226, null, null,
                Collections.singletonList(TableMeta.ConstraintMeta.builder()
                        .constraintType("UNIQUE")
                        .columnNames(Collections.singletonList("unique_value"))
                        .build()));
        assertSqlServerIndexBudgetRejected(uniqueConstraintTable, false);
    }

    @Test
    void honorsConfiguredMySqlIndexKeyBudget() {
        ColumnMeta indexedValue = characterColumn("external_key", "varchar(192)", 192, 1);
        TableMeta source = TableMeta.builder()
                .tableName("legacy_indexed_rows")
                .columns(Collections.singletonList(indexedValue))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_external_key")
                        .columnNames(Collections.singletonList("external_key"))
                        .build()))
                .build();

        TargetTablePlanner.Plan defaultPlan = planner.plan(
                "POSTGRESQL", "MYSQL", source, "app", "legacy_indexed_rows_copy");
        assertEquals("VARCHAR(192)", defaultPlan.getTargetTable().getColumns().get(0).getOriginalTypeName());

        ReflectionTestUtils.setField(planner, "mysqlMaxIndexKeyBytes", 767L);
        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "MYSQL", source, "app", "legacy_indexed_rows_copy"));

        assertEquals("mapping.indexedType.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("768"));
        assertTrue(error.getMessage().contains("767"));
    }

    @Test
    void rejectsSqlServerPrimaryUniqueAndCompositeIndexKeysOverCompatibilityBudget() {
        TableMeta primaryKeyTable = indexedCharacterTable("pk_value", 226,
                TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("pk_value"))
                        .build(), null, null);
        assertSqlServerIndexBudgetRejected(primaryKeyTable);

        TableMeta uniqueConstraintTable = indexedCharacterTable("unique_value", 226, null, null,
                Collections.singletonList(TableMeta.ConstraintMeta.builder()
                        .constraintType("UNIQUE")
                        .columnNames(Collections.singletonList("unique_value"))
                        .build()));
        assertSqlServerIndexBudgetRejected(uniqueConstraintTable);

        TableMeta compositeIndexTable = TableMeta.builder()
                .tableName("composite_index")
                .columns(Arrays.asList(
                        characterColumn("first_value", "varchar(120)", 120, 1),
                        characterColumn("second_value", "varchar(120)", 120, 2)))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_composite")
                        .columnNames(Arrays.asList("first_value", "second_value"))
                        .build()))
                .build();
        assertSqlServerIndexBudgetRejected(compositeIndexTable);
    }

    @Test
    void acceptsSqlServerUnicodePrimaryKeyAtCompatibilityBudgetBoundary() {
        TableMeta source = indexedCharacterTable("pk_value", 225,
                TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("pk_value"))
                        .build(), null, null);

        TargetTablePlanner.Plan plan = planner.plan(
                "MYSQL", "SQLSERVER", source, "dbo", "boundary_key");

        assertEquals("NVARCHAR(450)", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
    }

    @Test
    void distinguishesSingleAndDoublePrecisionJdbcTypes() {
        assertEquals(Types.REAL, planner.toJdbcType("REAL"));
        assertEquals(Types.REAL, planner.toJdbcType("FLOAT(24)"));
        assertEquals(Types.REAL, planner.toJdbcType("FLOAT(24)", "MYSQL"));
        assertEquals(Types.DOUBLE, planner.toJdbcType("FLOAT(25)", "MYSQL"));
        assertEquals(Types.REAL, planner.toJdbcType("FLOAT(23)", "MYSQL"));
        assertEquals(Types.REAL, planner.toJdbcType("BINARY_FLOAT"));
        assertEquals(Types.DOUBLE, planner.toJdbcType("FLOAT(53)"));
        assertEquals(Types.DOUBLE, planner.toJdbcType("DOUBLE PRECISION"));
        assertEquals(Types.DOUBLE, planner.toJdbcType("BINARY_DOUBLE"));
    }

    @Test
    void estimatesDialectSpecificBoundaryStorageWithoutUnderCounting() {
        Long timeBytes = ReflectionTestUtils.invokeMethod(
                planner, "estimateMySqlInlineBytes", "TIME(6)");
        Long float24Bytes = ReflectionTestUtils.invokeMethod(
                planner, "estimateMySqlInlineBytes", "FLOAT(24)");
        Long float25Bytes = ReflectionTestUtils.invokeMethod(
                planner, "estimateMySqlInlineBytes", "FLOAT(25)");
        Long offsetBytes = ReflectionTestUtils.invokeMethod(
                planner, "estimateSqlServerIndexBytes", "DATETIMEOFFSET(7)");
        assertEquals(6L, timeBytes.longValue());
        assertEquals(4L, float24Bytes.longValue());
        assertEquals(8L, float25Bytes.longValue());
        assertEquals(10L, offsetBytes.longValue());
    }

    @Test
    void rejectsSqlServerFixedRowsOverTheConservativeInlineBudget() {
        TableMeta source = TableMeta.builder()
                .tableName("wide_fixed_row")
                .columns(Arrays.asList(
                        characterColumn("first_value", "CHAR(4000)", 4000, 1),
                        characterColumn("second_value", "CHAR(4000)", 4000, 2)))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("SQLSERVER", "SQLSERVER", source, "dbo", "wide_fixed_row_copy"));

        assertEquals("mapping.destinationType.invalid", error.getMessageKey());
        assertTrue(error.getMessage().contains("固定行内类型"));
    }

    @Test
    void resolvesCaseSensitiveIndexColumnsByExactPhysicalIdentity() {
        TableMeta source = TableMeta.builder()
                .tableName("quoted_columns")
                .columns(Arrays.asList(
                        characterColumn("Code", "VARCHAR(10)", 10, 1),
                        characterColumn("code", "VARCHAR(300)", 300, 2)))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_lower_code")
                        .columnNames(Collections.singletonList("code"))
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "SQLSERVER", source, "dbo", "quoted_columns_copy"));

        assertEquals("mapping.indexedType.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("1200"), error.getMessage());
    }

    @Test
    void rejectsAmbiguousCaseFoldedIndexMetadata() {
        TableMeta source = TableMeta.builder()
                .tableName("quoted_columns")
                .columns(Arrays.asList(
                        characterColumn("Code", "VARCHAR(10)", 10, 1),
                        characterColumn("code", "VARCHAR(10)", 10, 2)))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("ix_ambiguous_code")
                        .columnNames(Collections.singletonList("CODE"))
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("POSTGRESQL", "SQLSERVER", source, "dbo", "quoted_columns_copy"));

        assertEquals("mapping.sourceColumn.invalid", error.getMessageKey());
        assertTrue(error.getMessage().contains("拒绝猜测"));
    }

    @Test
    void skipsGeneratedStructureCapacityChecksWhenReusingAnExistingTargetTable() {
        ColumnMeta indexedValue = characterColumn("external_key", "varchar(20000)", 20000, 1);
        TableMeta source = TableMeta.builder()
                .tableName("existing_rows")
                .columns(Collections.singletonList(indexedValue))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("external_key"))
                        .build())
                .build();

        TargetTablePlanner.Plan plan = planner.plan(
                "POSTGRESQL", "MYSQL", source, "app", "existing_rows", false);

        assertEquals("VARCHAR(20000)", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
        assertEquals("VARCHAR(20000)", plan.getColumnMappings().get(0).getDestTypeName());
    }

    @Test
    void rejectsRowsThatRemainTooWideAfterAllSafeTextFallbacks() {
        java.util.List<ColumnMeta> columns = new java.util.ArrayList<>();
        for (int index = 0; index < 260; index++) {
            columns.add(ColumnMeta.builder()
                    .columnName("fixed_" + index)
                    .originalTypeName("BINARY(255)")
                    .jdbcType(Types.BINARY)
                    .charMaxLength(255)
                    .ordinalPosition(index + 1)
                    .build());
        }
        TableMeta source = TableMeta.builder()
                .tableName("fixed_width_overflow")
                .columns(columns)
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "MYSQL", source, "app", "fixed_width_overflow_copy"));

        assertEquals("mapping.destinationType.invalid", error.getMessageKey());
        assertTrue(error.getMessage().contains("行内长度"));
    }

    private ColumnMeta characterColumn(String name, String type, int length, int ordinal) {
        return ColumnMeta.builder()
                .columnName(name)
                .originalTypeName(type)
                .jdbcType(Types.VARCHAR)
                .charMaxLength(length)
                .ordinalPosition(ordinal)
                .build();
    }

    private TableMeta indexedCharacterTable(String columnName, int length,
                                            TableMeta.PrimaryKeyMeta primaryKey,
                                            java.util.List<IndexMeta> indexes,
                                            java.util.List<TableMeta.ConstraintMeta> constraints) {
        return TableMeta.builder()
                .tableName("indexed_characters")
                .columns(Collections.singletonList(
                        characterColumn(columnName, "varchar(" + length + ")", length, 1)))
                .primaryKey(primaryKey)
                .indexes(indexes)
                .constraints(constraints)
                .build();
    }

    private void assertSqlServerIndexBudgetRejected(TableMeta source) {
        assertSqlServerIndexBudgetRejected(source, true);
    }

    private void assertSqlServerIndexBudgetRejected(TableMeta source,
                                                     boolean includeSecondaryIndexes) {
        TargetTablePlanner.PlanningException error = assertThrows(
                TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "SQLSERVER", source, "dbo", "oversized_key",
                        true, includeSecondaryIndexes));
        assertEquals("mapping.indexedType.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("900"));
    }

    private TableMeta singleColumn(String type, int jdbcType) {
        return TableMeta.builder()
                .tableName("source")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("value")
                        .originalTypeName(type)
                        .jdbcType(jdbcType)
                        .ordinalPosition(1)
                        .build()))
                .build();
    }

    // ==================== 达梦（DM8）目标端 ====================

    @Test
    void damengPlansOracleNumberScaleGreaterThanPrecisionWithoutZeroScaleTruncation() {
        ColumnMeta amount = ColumnMeta.builder()
                .columnName("rate")
                .originalTypeName("NUMBER")
                .jdbcType(Types.DECIMAL)
                .precision(4)
                .scale(5)
                .ordinalPosition(1)
                .build();
        TableMeta source = TableMeta.builder()
                .tableName("rates")
                .columns(Collections.singletonList(amount))
                .build();

        TargetTablePlanner.Plan plan = planner.plan("ORACLE", "DAMENG", source, "APP", "RATES");

        ColumnMeta target = plan.getTargetTable().getColumns().get(0);
        assertEquals("NUMBER(5,5)", target.getOriginalTypeName());
        assertEquals(Types.DECIMAL, target.getJdbcType());
        assertEquals("NUMBER(5,5)", plan.getColumnMappings().get(0).getDestTypeName());
    }

    @Test
    void damengAcceptsIntegerIdentityColumns() {
        TableMeta source = TableMeta.builder()
                .tableName("counters")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id")
                        .originalTypeName("bigint")
                        .jdbcType(Types.BIGINT)
                        .autoIncrement(true)
                        .primaryKey(true)
                        .nullable(false)
                        .ordinalPosition(1)
                        .build()))
                .primaryKey(TableMeta.PrimaryKeyMeta.builder()
                        .columnNames(Collections.singletonList("id"))
                        .build())
                .build();

        TargetTablePlanner.Plan plan = planner.plan("MYSQL", "DAMENG", source, "APP", "COUNTERS");

        assertTrue(plan.getTargetTable().getColumns().get(0).isAutoIncrement());
        assertEquals("BIGINT", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
    }

    @Test
    void damengRejectsIdentitySemanticsOnZeroScaleDecimal() {
        TableMeta source = TableMeta.builder()
                .tableName("counters")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("id")
                        .originalTypeName("decimal(19,0)")
                        .jdbcType(Types.DECIMAL)
                        .precision(19)
                        .scale(0)
                        .autoIncrement(true)
                        .ordinalPosition(1)
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "DAMENG", source, "APP", "COUNTERS"));

        assertEquals("mapping.identity.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("DAMENG"));
    }

    @Test
    void damengRejectsLargeObjectColumnsAsIndexKeys() {
        TableMeta source = TableMeta.builder()
                .tableName("documents")
                .columns(Collections.singletonList(ColumnMeta.builder()
                        .columnName("body")
                        .originalTypeName("longtext")
                        .jdbcType(Types.LONGVARCHAR)
                        .ordinalPosition(1)
                        .build()))
                .indexes(Collections.singletonList(IndexMeta.builder()
                        .indexName("IX_documents_body")
                        .columnNames(Collections.singletonList("body"))
                        .build()))
                .build();

        TargetTablePlanner.PlanningException error = assertThrows(TargetTablePlanner.PlanningException.class,
                () -> planner.plan("MYSQL", "DAMENG", source, "APP", "DOCUMENTS"));

        assertEquals("mapping.indexedType.unsupported", error.getMessageKey());
        assertTrue(error.getMessage().contains("TEXT"));
    }

    @Test
    void damengFallsBackToTextForUnmappedCharacterColumns() {
        TableMeta source = singleColumn("citext", Types.VARCHAR);

        TargetTablePlanner.Plan plan = planner.plan("POSTGRESQL", "DAMENG", source, "APP", "SOURCE");

        assertEquals("TEXT", plan.getTargetTable().getColumns().get(0).getOriginalTypeName());
    }

    @Test
    void damengMapsBinaryAndTemporalDeclarationsToJdbcTypes() {
        assertEquals(Types.VARBINARY, planner.toJdbcType("IMAGE", "DAMENG"));
        assertEquals(Types.VARBINARY, planner.toJdbcType("BLOB", "DAMENG"));
        assertEquals(Types.LONGVARCHAR, planner.toJdbcType("CLOB", "DAMENG"));
        assertEquals(Types.TIMESTAMP, planner.toJdbcType("TIMESTAMP(6)", "DAMENG"));
        assertEquals(Types.TIMESTAMP_WITH_TIMEZONE,
                planner.toJdbcType("TIMESTAMP WITH TIME ZONE", "DAMENG"));
        assertEquals(Types.DECIMAL, planner.toJdbcType("NUMBER(10,2)", "DAMENG"));
    }
}
