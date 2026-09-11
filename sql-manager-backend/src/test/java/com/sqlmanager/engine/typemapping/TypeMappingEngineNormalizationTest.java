package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Types;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TypeMappingEngineNormalizationTest {

    @Test
    void normalizesDriverAliasesWithoutLeakingJdbcDisplayPrecision() {
        assertEquals("INTEGER", SourceTypeNormalizer.normalize("POSTGRESQL",
                column("int4", Types.INTEGER, 10, 0, null)));
        assertEquals("BIGINT", SourceTypeNormalizer.normalize("HIGHGO",
                column("int8", Types.BIGINT, 19, 0, null)));
        assertEquals("BOOLEAN", SourceTypeNormalizer.normalize("HIGHGO",
                column("bool", Types.BOOLEAN, null, null, null)));
        assertEquals("TIMESTAMP WITH TIME ZONE", SourceTypeNormalizer.normalize("HIGHGO",
                column("timestamptz", Types.TIMESTAMP, null, 6, null)));
    }

    @Test
    void keepsScaleZeroAndWidensOracleNegativeScale() {
        assertEquals("NUMBER(10,0)", SourceTypeNormalizer.normalize("ORACLE",
                column("NUMBER", Types.DECIMAL, 10, 0, null)));
        assertEquals("NUMBER(7,0)", SourceTypeNormalizer.normalize("ORACLE",
                column("NUMBER", Types.DECIMAL, 5, -2, null)));
        assertEquals("DECIMAL(12,0)", SourceTypeNormalizer.normalize("MYSQL",
                column("decimal(12,0)", Types.DECIMAL, 12, 0, null)));
    }

    @Test
    void keepsUnconstrainedOracleFamilyNumberUnbounded() {
        assertEquals("NUMBER", SourceTypeNormalizer.normalize("ORACLE",
                column("NUMBER", Types.NUMERIC, 0, -127, null)));
        assertEquals("NUMBER", SourceTypeNormalizer.normalize("ORACLE",
                column("NUMBER", Types.NUMERIC, 38, -127, null)));
        assertEquals("NUMBER", SourceTypeNormalizer.normalize("DAMENG",
                column("NUMBER", Types.NUMERIC, null, null, null)));
        assertEquals("NUMBER(38,10)", SourceTypeNormalizer.normalize("ORACLE",
                column("NUMBER(38,10)", Types.NUMERIC, 0, -127, null)));
    }

    @Test
    void normalizesMySqlQualifiersAndDoesNotGuessTinyIntBooleanSemantics() {
        assertEquals("INT UNSIGNED", SourceTypeNormalizer.normalize("MYSQL",
                column("int(11) unsigned zerofill", Types.INTEGER, 10, 0, null)));
        assertEquals("TINYINT", SourceTypeNormalizer.normalize("MYSQL",
                column("tinyint(1)", Types.TINYINT, 3, 0, null)));
        assertEquals("ENUM", SourceTypeNormalizer.normalize("MYSQL",
                column("enum('a','b,c')", Types.VARCHAR, null, null, 3)));
        assertEquals("FLOAT(23)", SourceTypeNormalizer.normalize("MYSQL",
                column("float(23)", Types.FLOAT, 7, null, null)));
        assertEquals("FLOAT(24)", SourceTypeNormalizer.normalize("MYSQL",
                column("float(24)", Types.FLOAT, 7, null, null)));
        assertEquals("FLOAT(25)", SourceTypeNormalizer.normalize("MYSQL",
                column("float(25)", Types.DOUBLE, 15, null, null)));
    }

    @Test
    void preservesSqlServerMaxAndSeparatesRowVersionFromTimestamp() {
        assertEquals("NVARCHAR(MAX)", SourceTypeNormalizer.normalize("SQLSERVER",
                column("nvarchar", Types.NVARCHAR, null, null, 1_073_741_823)));
        assertEquals("VARBINARY(MAX)", SourceTypeNormalizer.normalize("SQLSERVER",
                column("varbinary(max)", Types.VARBINARY, null, null, null)));
        assertEquals("ROWVERSION", SourceTypeNormalizer.normalize("SQLSERVER",
                column("timestamp", Types.BINARY, 8, null, null)));
    }

    @Test
    void mapsNormalizedMetadataAndKeepsFixedMaxDestinationDeclarations() {
        TypeMappingEngineImpl engine = newEngine();

        assertMapped(engine, "POSTGRESQL", "MYSQL",
                column("int4", Types.INTEGER, 10, 0, null), "INT");
        assertMapped(engine, "HIGHGO", "MYSQL",
                column("int4", Types.INTEGER, 10, 0, null), "INT");
        assertMapped(engine, "ORACLE", "MYSQL",
                column("NUMBER", Types.DECIMAL, 10, 0, null), "DECIMAL(10,0)");
        assertMapped(engine, "MYSQL", "HIGHGO",
                column("decimal(10,0)", Types.DECIMAL, 10, 0, null), "NUMERIC(10,0)");
        assertMapped(engine, "POSTGRESQL", "SQLSERVER",
                column("text", Types.LONGVARCHAR, null, null, null), "NVARCHAR(MAX)");
        assertMapped(engine, "POSTGRESQL", "SQLSERVER",
                column("bytea", Types.BINARY, 1_000_000, null, null), "VARBINARY(MAX)");
    }

    @Test
    void mapsMySqlFloatBinaryPrecisionAtTheDocumentedBoundary() {
        TypeMappingEngineImpl engine = newEngine();

        assertMapped(engine, "MYSQL", "POSTGRESQL",
                column("float(23)", Types.FLOAT, 7, null, null), "REAL");
        assertMapped(engine, "MYSQL", "POSTGRESQL",
                column("float(24)", Types.FLOAT, 7, null, null), "REAL");
        assertMapped(engine, "MYSQL", "POSTGRESQL",
                column("float(25)", Types.DOUBLE, 15, null, null), "DOUBLE PRECISION");
        assertMapped(engine, "MYSQL", "HIGHGO",
                column("float(53)", Types.DOUBLE, 15, null, null), "DOUBLE PRECISION");
        assertMapped(engine, "MYSQL", "SQLSERVER",
                column("float(24)", Types.FLOAT, 7, null, null), "REAL");
        assertMapped(engine, "MYSQL", "SQLSERVER",
                column("float(25)", Types.DOUBLE, 15, null, null), "FLOAT(53)");
        assertMapped(engine, "MYSQL", "ORACLE",
                column("float(23)", Types.FLOAT, 7, null, null), "BINARY_FLOAT");
        assertMapped(engine, "MYSQL", "ORACLE",
                column("float(24)", Types.FLOAT, 7, null, null), "BINARY_FLOAT");
        assertMapped(engine, "MYSQL", "ORACLE",
                column("float(25)", Types.DOUBLE, 15, null, null), "BINARY_DOUBLE");
    }

    @Test
    void keepsCanonicalTypesForSameDatabaseMigrations() {
        TypeMappingEngineImpl engine = newEngine();

        assertMapped(engine, "MYSQL", "MYSQL",
                column("varchar(64)", Types.VARCHAR, null, null, 64), "VARCHAR(64)");
        assertMapped(engine, "POSTGRESQL", "POSTGRESQL",
                column("int4", Types.INTEGER, 10, 0, null), "INTEGER");
        assertMapped(engine, "SQLSERVER", "SQLSERVER",
                column("nvarchar", Types.NVARCHAR, null, null, 1_073_741_823), "NVARCHAR(MAX)");
    }

    private TypeMappingEngineImpl newEngine() {
        TypeMappingMapper mapper = mock(TypeMappingMapper.class);
        when(mapper.selectList(isNull())).thenReturn(Collections.emptyList());
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mapper);
        engine.init();
        return engine;
    }

    private void assertMapped(TypeMappingEngineImpl engine, String source, String target,
                              ColumnMeta column, String expected) {
        TypeMatchResult result = engine.mapType(source, target, column);
        assertTrue(result.isSuccess(), result.getFailReason());
        assertEquals(expected, result.getDestType());
    }

    private ColumnMeta column(String type, int jdbcType, Integer precision, Integer scale, Integer length) {
        return ColumnMeta.builder()
                .columnName("value")
                .originalTypeName(type)
                .jdbcType(jdbcType)
                .precision(precision)
                .scale(scale)
                .charMaxLength(length)
                .build();
    }
}
