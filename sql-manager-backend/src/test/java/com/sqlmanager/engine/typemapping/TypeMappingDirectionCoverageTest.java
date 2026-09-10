package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TypeMappingDirectionCoverageTest {

    private TypeMappingEngineImpl engine;

    @BeforeEach
    void setUp() {
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.emptyList());
        engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();
    }

    @ParameterizedTest(name = "{0} -> {1}: {2} => {7}")
    @MethodSource("supportedMappings")
    void mapsCoreTypesAcrossEveryExecutableTargetDirection(String source, String target,
                                                            String originalType, int jdbcType,
                                                            Integer precision, Integer scale,
                                                            Integer length, String expected) {
        TypeMatchResult result = engine.mapType(source, target,
                column(originalType, jdbcType, precision, scale, length, false));

        assertTrue(result.isSuccess(), result.getFailReason());
        assertEquals(expected, result.getDestType());
    }

    static Stream<Arguments> supportedMappings() {
        return Stream.of(
                Arguments.of("MYSQL", "POSTGRESQL", "tinyint(1)", Types.TINYINT, 3, 0, null, "SMALLINT"),
                Arguments.of("MYSQL", "POSTGRESQL", "int unsigned", Types.INTEGER, 10, 0, null, "BIGINT"),
                Arguments.of("MYSQL", "POSTGRESQL", "bigint unsigned", Types.BIGINT, 20, 0, null, "NUMERIC(20,0)"),
                Arguments.of("MYSQL", "POSTGRESQL", "decimal(18,0)", Types.DECIMAL, 18, 0, null, "NUMERIC(18,0)"),
                Arguments.of("MYSQL", "POSTGRESQL", "datetime(6)", Types.TIMESTAMP, null, null, null, "TIMESTAMP(6)"),
                Arguments.of("MYSQL", "HIGHGO", "smallint unsigned", Types.SMALLINT, 5, 0, null, "INTEGER"),
                Arguments.of("MYSQL", "HIGHGO", "bit(1)", Types.BIT, null, null, null, "BOOLEAN"),
                Arguments.of("MYSQL", "SQLSERVER", "varchar(12000)", Types.VARCHAR, null, null, 12000, "NVARCHAR(MAX)"),
                Arguments.of("MYSQL", "SQLSERVER", "bigint unsigned", Types.BIGINT, 20, 0, null, "DECIMAL(20,0)"),
                Arguments.of("MYSQL", "SQLSERVER", "longblob", Types.BLOB, null, null, null, "VARBINARY(MAX)"),

                Arguments.of("ORACLE", "MYSQL", "NUMBER", Types.DECIMAL, 10, 0, null, "DECIMAL(10,0)"),
                Arguments.of("ORACLE", "POSTGRESQL", "NUMBER", Types.DECIMAL, 12, 4, null, "NUMERIC(12,4)"),
                Arguments.of("ORACLE", "POSTGRESQL", "NUMBER", Types.DECIMAL, 4, 5, null, "NUMERIC(4,5)"),
                Arguments.of("ORACLE", "POSTGRESQL", "DATE", Types.TIMESTAMP, null, null, null, "TIMESTAMP"),
                Arguments.of("ORACLE", "POSTGRESQL", "CLOB", Types.CLOB, null, null, null, "TEXT"),
                Arguments.of("ORACLE", "HIGHGO", "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("ORACLE", "SQLSERVER", "NUMBER", Types.DECIMAL, null, null, null, "NVARCHAR(64)"),
                Arguments.of("ORACLE", "SQLSERVER", "NUMBER", Types.DECIMAL, 10, null, null, "DECIMAL(10,0)"),
                Arguments.of("ORACLE", "SQLSERVER", "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "DATETIMEOFFSET"),
                Arguments.of("ORACLE", "SQLSERVER", "BLOB", Types.BLOB, null, null, null, "VARBINARY(MAX)"),

                Arguments.of("POSTGRESQL", "MYSQL", "bytea", Types.BINARY, 1_000_000, null, null, "LONGBLOB"),
                Arguments.of("POSTGRESQL", "HIGHGO", "float8", Types.DOUBLE, null, null, null, "DOUBLE PRECISION"),
                Arguments.of("POSTGRESQL", "SQLSERVER", "timestamptz", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "DATETIMEOFFSET"),

                Arguments.of("SQLSERVER", "MYSQL", "timestamp", Types.BINARY, 8, null, null, "BINARY(8)"),
                Arguments.of("SQLSERVER", "POSTGRESQL", "nvarchar", Types.NVARCHAR, null, null,
                        1_073_741_823, "TEXT"),
                Arguments.of("SQLSERVER", "HIGHGO", "datetimeoffset", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),

                Arguments.of("HIGHGO", "MYSQL", "bytea", Types.BINARY, null, null, null, "LONGBLOB"),
                Arguments.of("HIGHGO", "POSTGRESQL", "int4", Types.INTEGER, 10, 0, null, "INTEGER"),
                Arguments.of("HIGHGO", "POSTGRESQL", "timestamptz", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("HIGHGO", "SQLSERVER", "uuid", Types.OTHER, null, null, null, "UNIQUEIDENTIFIER"),
                Arguments.of("HIGHGO", "SQLSERVER", "jsonb", Types.OTHER, null, null, null, "NVARCHAR(MAX)"),

                Arguments.of("DAMENG", "MYSQL", "NUMBER", Types.DECIMAL, 9, 0, null, "DECIMAL(9,0)"),
                Arguments.of("DAMENG", "POSTGRESQL", "VARCHAR2(64)", Types.VARCHAR, null, null, 64, "VARCHAR(64)"),
                Arguments.of("DAMENG", "HIGHGO", "BLOB", Types.BLOB, null, null, null, "BYTEA"),
                Arguments.of("DAMENG", "SQLSERVER", "NUMBER", Types.DECIMAL, 18, 2, null, "DECIMAL(18,2)"),
                Arguments.of("DAMENG", "SQLSERVER", "NUMBER", Types.DECIMAL, 10, null, null, "DECIMAL(10,0)"),
                Arguments.of("DAMENG", "SQLSERVER", "CLOB", Types.CLOB, null, null, null, "NVARCHAR(MAX)")
        );
    }

    @Test
    void serialMappingLeavesAutoIncrementQualifierToTheDdlGenerator() {
        ColumnMeta source = column("serial", Types.INTEGER, null, null, null, true);
        TypeMatchResult result = engine.mapType("POSTGRESQL", "MYSQL", source);
        assertEquals("INT", result.getDestType());

        ColumnMeta target = ColumnMeta.builder()
                .columnName("id")
                .originalTypeName(result.getDestType())
                .autoIncrement(true)
                .build();
        TableMeta table = TableMeta.builder()
                .tableName("sample")
                .columns(Collections.singletonList(target))
                .build();
        String ddl = new MySQLDDLGenerator().generateCreateTable(table);

        assertEquals(1, occurrences(ddl, "AUTO_INCREMENT"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void runtimeCatalogCoversEveryCrossDatabaseDirectionWithADdlGeneratorAndHasNoDuplicates() {
        Map<String, List<TypeRule>> catalog = (Map<String, List<TypeRule>>)
                ReflectionTestUtils.getField(engine, "ruleCache");
        Set<String> expectedDirections = new HashSet<>(Arrays.asList(
                "ORACLE->MYSQL", "POSTGRESQL->MYSQL", "SQLSERVER->MYSQL", "HIGHGO->MYSQL", "DAMENG->MYSQL",
                "MYSQL->POSTGRESQL", "ORACLE->POSTGRESQL", "SQLSERVER->POSTGRESQL",
                "HIGHGO->POSTGRESQL", "DAMENG->POSTGRESQL",
                "MYSQL->HIGHGO", "ORACLE->HIGHGO", "POSTGRESQL->HIGHGO",
                "SQLSERVER->HIGHGO", "DAMENG->HIGHGO",
                "MYSQL->SQLSERVER", "ORACLE->SQLSERVER", "POSTGRESQL->SQLSERVER",
                "HIGHGO->SQLSERVER", "DAMENG->SQLSERVER"));

        assertTrue(catalog.keySet().containsAll(expectedDirections));
        Set<String> signatures = new HashSet<>();
        for (Map.Entry<String, List<TypeRule>> entry : catalog.entrySet()) {
            for (TypeRule rule : entry.getValue()) {
                String signature = entry.getKey() + "|" + rule.getSrcType() + "|"
                        + rule.getDestType() + "|" + rule.getPriority() + "|" + rule.getIsSystem();
                assertTrue(signatures.add(signature), "重复类型规则: " + signature);
            }
        }
    }

    private ColumnMeta column(String type, int jdbcType, Integer precision, Integer scale,
                              Integer length, boolean autoIncrement) {
        return ColumnMeta.builder()
                .columnName("value")
                .originalTypeName(type)
                .jdbcType(jdbcType)
                .precision(precision)
                .scale(scale)
                .charMaxLength(length)
                .autoIncrement(autoIncrement)
                .build();
    }

    private int occurrences(String value, String token) {
        int count = 0;
        int index = 0;
        while ((index = value.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }
}
