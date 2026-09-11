package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DamengDDLGenerator;
import com.sqlmanager.engine.ddl.HighGoDDLGenerator;
import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.ddl.SQLServerDDLGenerator;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                Arguments.of("MYSQL", "HIGHGO", "set('a','b')", Types.VARCHAR, null, null, null, "TEXT"),
                Arguments.of("MYSQL", "ORACLE", "set('a','b')", Types.VARCHAR, null, null, null, "CLOB"),
                Arguments.of("MYSQL", "SQLSERVER", "varchar(12000)", Types.VARCHAR, null, null, 12000, "NVARCHAR(MAX)"),
                Arguments.of("MYSQL", "SQLSERVER", "bigint unsigned", Types.BIGINT, 20, 0, null, "DECIMAL(20,0)"),
                Arguments.of("MYSQL", "SQLSERVER", "longblob", Types.BLOB, null, null, null, "VARBINARY(MAX)"),

                Arguments.of("ORACLE", "MYSQL", "NUMBER", Types.DECIMAL, 10, 0, null, "DECIMAL(10,0)"),
                Arguments.of("ORACLE", "MYSQL", "NUMBER", Types.DECIMAL, 12, 4, null, "DECIMAL(12,4)"),
                Arguments.of("ORACLE", "MYSQL", "NUMBER", Types.DECIMAL, 0, -127, null, "LONGTEXT"),
                // 同族修正：严格目标（MySQL/SQL Server/达梦）把 NUMBER(4,5) 等容量映射为 DECIMAL(5,5)，
                // 而不是由单参兜底静默降级为 DECIMAL(4,0)
                Arguments.of("ORACLE", "MYSQL", "NUMBER", Types.DECIMAL, 4, 5, null, "DECIMAL(5,5)"),
                Arguments.of("ORACLE", "POSTGRESQL", "NUMBER", Types.DECIMAL, 12, 4, null, "NUMERIC(12,4)"),
                Arguments.of("ORACLE", "POSTGRESQL", "NUMBER", Types.DECIMAL, 38, -127, null, "NUMERIC"),
                Arguments.of("ORACLE", "POSTGRESQL", "NUMBER", Types.DECIMAL, 4, 5, null, "NUMERIC(4,5)"),
                Arguments.of("ORACLE", "POSTGRESQL", "DATE", Types.TIMESTAMP, null, null, null, "TIMESTAMP"),
                Arguments.of("ORACLE", "POSTGRESQL", "CLOB", Types.CLOB, null, null, null, "TEXT"),
                Arguments.of("ORACLE", "HIGHGO", "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("ORACLE", "SQLSERVER", "NUMBER", Types.DECIMAL, null, null, null, "NVARCHAR(MAX)"),
                Arguments.of("ORACLE", "SQLSERVER", "NUMBER", Types.DECIMAL, 10, null, null, "DECIMAL(10,0)"),
                Arguments.of("ORACLE", "SQLSERVER", "NUMBER", Types.DECIMAL, 4, 5, null, "DECIMAL(5,5)"),
                Arguments.of("ORACLE", "SQLSERVER", "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "DATETIMEOFFSET"),
                Arguments.of("ORACLE", "SQLSERVER", "BLOB", Types.BLOB, null, null, null, "VARBINARY(MAX)"),
                Arguments.of("ORACLE", "SQLSERVER", "BINARY_DOUBLE", Types.DOUBLE,
                        null, null, null, "FLOAT(53)"),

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
                Arguments.of("DAMENG", "MYSQL", "NUMBER", Types.DECIMAL, 12, 4, null, "DECIMAL(12,4)"),
                Arguments.of("DAMENG", "MYSQL", "NUMBER", Types.DECIMAL, null, null, null, "LONGTEXT"),
                Arguments.of("DAMENG", "POSTGRESQL", "VARCHAR2(64)", Types.VARCHAR, null, null, 64, "VARCHAR(64)"),
                Arguments.of("DAMENG", "HIGHGO", "BLOB", Types.BLOB, null, null, null, "BYTEA"),
                Arguments.of("DAMENG", "SQLSERVER", "NUMBER", Types.DECIMAL, 18, 2, null, "DECIMAL(18,2)"),
                Arguments.of("DAMENG", "SQLSERVER", "NUMBER", Types.DECIMAL, 10, null, null, "DECIMAL(10,0)"),
                Arguments.of("DAMENG", "SQLSERVER", "NUMBER", Types.DECIMAL, null, null, null, "NVARCHAR(MAX)"),
                Arguments.of("DAMENG", "SQLSERVER", "CLOB", Types.CLOB, null, null, null, "NVARCHAR(MAX)"),

                // ===== → 达梦（DM8 可执行目标）=====
                // Oracle DATE 含时分秒，达梦 DATE 只存年月日，必须落到 TIMESTAMP
                Arguments.of("ORACLE", "DAMENG", "DATE", Types.TIMESTAMP, null, null, null, "TIMESTAMP"),
                Arguments.of("ORACLE", "DAMENG", "VARCHAR2(64)", Types.VARCHAR, null, null, 64, "VARCHAR(64)"),
                Arguments.of("ORACLE", "DAMENG", "NUMBER", Types.DECIMAL, 12, 4, null, "NUMBER(12,4)"),
                Arguments.of("ORACLE", "DAMENG", "NUMBER", Types.DECIMAL, 10, 0, null, "NUMBER(10,0)"),
                Arguments.of("ORACLE", "DAMENG", "NUMBER", Types.DECIMAL, 38, -127, null, "NUMBER"),
                // Oracle NUMBER(4,5) 允许小数位大于精度；达梦要求 m>=n，按等容量 (5,5) 生成
                Arguments.of("ORACLE", "DAMENG", "NUMBER", Types.DECIMAL, 4, 5, null, "NUMBER(5,5)"),
                Arguments.of("ORACLE", "DAMENG", "RAW(16)", Types.VARBINARY, null, null, 16, "VARBINARY(16)"),
                Arguments.of("ORACLE", "DAMENG", "CLOB", Types.CLOB, null, null, null, "CLOB"),
                Arguments.of("ORACLE", "DAMENG", "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("MYSQL", "DAMENG", "bigint unsigned", Types.BIGINT, 20, 0, null, "DECIMAL(20,0)"),
                Arguments.of("MYSQL", "DAMENG", "datetime(6)", Types.TIMESTAMP, null, null, null, "TIMESTAMP(6)"),
                Arguments.of("MYSQL", "DAMENG", "longtext", Types.LONGVARCHAR, null, null, null, "TEXT"),
                Arguments.of("MYSQL", "DAMENG", "longblob", Types.BLOB, null, null, null, "BLOB"),
                Arguments.of("MYSQL", "DAMENG", "bit(1)", Types.BIT, null, null, null, "BIT"),
                Arguments.of("POSTGRESQL", "DAMENG", "boolean", Types.BOOLEAN, null, null, null, "BOOLEAN"),
                Arguments.of("POSTGRESQL", "DAMENG", "bytea", Types.BINARY, null, null, null, "BLOB"),
                Arguments.of("POSTGRESQL", "DAMENG", "uuid", Types.OTHER, null, null, null, "VARCHAR(36)"),
                Arguments.of("POSTGRESQL", "DAMENG", "jsonb", Types.OTHER, null, null, null, "TEXT"),
                Arguments.of("POSTGRESQL", "DAMENG", "timestamptz", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("HIGHGO", "DAMENG", "int4", Types.INTEGER, 10, 0, null, "INT"),
                Arguments.of("HIGHGO", "DAMENG", "numeric(18,2)", Types.NUMERIC, 18, 2, null, "DECIMAL(18,2)"),
                Arguments.of("SQLSERVER", "DAMENG", "nvarchar(64)", Types.NVARCHAR, null, null, 64, "NVARCHAR2(64)"),
                Arguments.of("SQLSERVER", "DAMENG", "uniqueidentifier", Types.OTHER, null, null, null, "VARCHAR(36)"),
                Arguments.of("SQLSERVER", "DAMENG", "money", Types.DECIMAL, 19, 4, null, "DECIMAL(19,4)"),
                Arguments.of("SQLSERVER", "DAMENG", "datetime2", Types.TIMESTAMP, null, null, null, "TIMESTAMP(6)"),
                Arguments.of("SQLSERVER", "DAMENG", "datetimeoffset", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, "TIMESTAMP WITH TIME ZONE"),
                Arguments.of("SQLSERVER", "DAMENG", "timestamp", Types.BINARY, 8, null, null, "BINARY(8)"),
                Arguments.of("SQLSERVER", "DAMENG", "xml", Types.SQLXML, null, null, null, "TEXT")
        );
    }

    @ParameterizedTest(name = "{0} -> DAMENG: FLOAT({1}) => {2}")
    @MethodSource("mySqlFloatPrecisionMappings")
    void resolvesMySqlFloatBinaryPrecisionForDameng(String ignored, int precision, String expected) {
        TypeMatchResult result = engine.mapType("MYSQL", "DAMENG",
                column("float(" + precision + ")", Types.FLOAT, precision, null, null, false));

        assertTrue(result.isSuccess(), result.getFailReason());
        assertEquals(expected, result.getDestType());
    }

    static Stream<Arguments> mySqlFloatPrecisionMappings() {
        return Stream.of(
                Arguments.of("single", 24, "REAL"),
                Arguments.of("double", 25, "DOUBLE"),
                Arguments.of("double53", 53, "DOUBLE")
        );
    }

    @ParameterizedTest(name = "{0} -> SQLSERVER: {1} => {5}")
    @MethodSource("sqlServerCharacterMappings")
    void preservesBoundedSqlServerCharacterLengths(String source, String originalType, int jdbcType,
                                                     Integer length, boolean fixedLength, String expected) {
        TypeMatchResult result = engine.mapType(source, "SQLSERVER",
                column(originalType, jdbcType, null, null, length, false));

        assertTrue(result.isSuccess(), result.getFailReason());
        assertEquals(expected, result.getDestType());
        assertEquals(fixedLength, result.getDestType().startsWith("NCHAR("));
    }

    static Stream<Arguments> sqlServerCharacterMappings() {
        return Stream.of(
                Arguments.of("MYSQL", "varchar(64)", Types.VARCHAR, 64, false, "NVARCHAR(128)"),
                Arguments.of("MYSQL", "varchar(2000)", Types.VARCHAR, 2000, false, "NVARCHAR(4000)"),
                Arguments.of("MYSQL", "varchar(2001)", Types.VARCHAR, 2001, false, "NVARCHAR(MAX)"),
                Arguments.of("POSTGRESQL", "varchar(64)", Types.VARCHAR, 64, false, "NVARCHAR(128)"),
                Arguments.of("POSTGRESQL", "char(64)", Types.CHAR, 64, false, "NVARCHAR(128)"),
                Arguments.of("POSTGRESQL", "char(2001)", Types.CHAR, 2001, false, "NVARCHAR(MAX)"),
                Arguments.of("HIGHGO", "character varying(64)", Types.VARCHAR, 64, false, "NVARCHAR(128)"),
                Arguments.of("ORACLE", "VARCHAR2(64)", Types.VARCHAR, 64, false, "NVARCHAR(128)"),
                Arguments.of("DAMENG", "VARCHAR(64)", Types.VARCHAR, 64, false, "NVARCHAR(128)")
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

    @ParameterizedTest
    @MethodSource("crossDatabaseTargets")
    void doesNotAdvertiseOracleLocalTimeZoneWithoutSourceSessionContext(String target) {
        TypeMatchResult result = engine.mapType("ORACLE", target,
                column("TIMESTAMP WITH LOCAL TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE,
                        null, null, null, false));

        assertFalse(result.isSuccess());
    }

    static Stream<String> crossDatabaseTargets() {
        return Stream.of("MYSQL", "POSTGRESQL", "HIGHGO", "SQLSERVER");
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
                "HIGHGO->SQLSERVER", "DAMENG->SQLSERVER",
                "MYSQL->DAMENG", "ORACLE->DAMENG", "POSTGRESQL->DAMENG",
                "HIGHGO->DAMENG", "SQLSERVER->DAMENG"));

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

    @Test
    @SuppressWarnings("unchecked")
    void everyDatabasePairHasAtLeastOneRuleGroup() {
        Map<String, List<TypeRule>> catalog = (Map<String, List<TypeRule>>)
                ReflectionTestUtils.getField(engine, "ruleCache");
        List<String> databases = Arrays.asList(
                "MYSQL", "ORACLE", "POSTGRESQL", "HIGHGO", "DAMENG", "SQLSERVER");

        for (String source : databases) {
            for (String target : databases) {
                if (source.equals(target)) {
                    continue;
                }
                String key = source + "->" + target;
                List<TypeRule> rules = catalog.get(key);
                assertTrue(rules != null && !rules.isEmpty(),
                        "缺少方向规则组: " + key);
            }
        }
    }

    @Test
    void everyExecutableTargetDatabaseHasItsOwnDdlGenerator() {
        Map<String, DDLGenerator> generators = new HashMap<>();
        for (DDLGenerator generator : Arrays.asList(
                new MySQLDDLGenerator(),
                new PostgreSQLDDLGenerator(),
                new HighGoDDLGenerator(),
                new SQLServerDDLGenerator(),
                new DamengDDLGenerator())) {
            generators.put(generator.getDbType(), generator);
        }

        for (String target : Arrays.asList("MYSQL", "POSTGRESQL", "HIGHGO", "SQLSERVER", "DAMENG")) {
            assertTrue(generators.containsKey(target), "缺少目标 DDL 生成器: " + target);
        }
        assertFalse(generators.containsKey("ORACLE"),
                "当前没有经过验收的 Oracle 目标 DDL 生成器，不应宣称可执行");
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
