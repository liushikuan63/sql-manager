package com.sqlmanager.service;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.engine.typemapping.TypeMappingEngineImpl;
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
        assertTrue(varcharDdl.contains("`value` LONGTEXT"));
        assertTrue(!varcharDdl.contains("VARCHAR(100000)"));

        TableMeta oversizedChar = singleColumn("char(256)", Types.CHAR);
        oversizedChar.getColumns().get(0).setCharMaxLength(256);
        TargetTablePlanner.Plan charPlan = planner.plan(
                "POSTGRESQL", "MYSQL", oversizedChar, "app", "fixed_text");
        String charDdl = new MySQLDDLGenerator().generateCreateTable(charPlan.getTargetTable());
        assertTrue(charDdl.contains("`value` LONGTEXT"));
        assertTrue(!charDdl.contains("CHAR(256)"));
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
}
