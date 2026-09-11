package com.sqlmanager.engine.migration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.sql.Types;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DataConverterPrecisionTest {

    private final DataConverter converter = new DataConverter();
    private final BigDecimal preciseValue = new BigDecimal("123456789.123456789");

    @ParameterizedTest(name = "{0} / JDBC {1} uses double precision")
    @MethodSource("doublePrecisionTargets")
    void usesDoubleValueForDoublePrecisionTargets(String destType, int destJdbcType) {
        Object converted = converter.convert(preciseValue, Types.DOUBLE, destType, destJdbcType);

        assertEquals(Double.class, converted.getClass());
        assertEquals(Double.valueOf(preciseValue.doubleValue()), converted);
    }

    static Stream<Arguments> doublePrecisionTargets() {
        return Stream.of(
                Arguments.of("FLOAT(25)", Types.FLOAT),
                Arguments.of("FLOAT(53)", Types.FLOAT),
                Arguments.of("FLOAT", Types.DOUBLE),
                Arguments.of("DOUBLE PRECISION", Types.OTHER),
                Arguments.of("BINARY_DOUBLE", Types.OTHER),
                Arguments.of("REAL", Types.DOUBLE)
        );
    }

    @ParameterizedTest(name = "{0} / JDBC {1} uses single precision")
    @MethodSource("singlePrecisionTargets")
    void retainsFloatValueForSinglePrecisionTargets(String destType, int destJdbcType) {
        Object converted = converter.convert(preciseValue, Types.DOUBLE, destType, destJdbcType);

        assertEquals(Float.class, converted.getClass());
        assertEquals(Float.valueOf(preciseValue.floatValue()), converted);
    }

    static Stream<Arguments> singlePrecisionTargets() {
        return Stream.of(
                Arguments.of("FLOAT(24)", Types.FLOAT),
                Arguments.of("REAL", Types.REAL),
                Arguments.of("BINARY_FLOAT", Types.FLOAT)
        );
    }

    @ParameterizedTest(name = "unconstrained NUMBER text fallback {0}")
    @MethodSource("unconstrainedNumberTextTargets")
    void preservesUnconstrainedNumberAsCanonicalDecimalText(String destType, int destJdbcType) {
        BigDecimal source = new BigDecimal("1.2345678901234567890123456789012345678E+120");

        Object converted = converter.convert(source, Types.NUMERIC, destType, destJdbcType);

        assertEquals(source.toString(), converted);
        assertEquals(0, source.compareTo(new BigDecimal((String) converted)));
    }

    static Stream<Arguments> unconstrainedNumberTextTargets() {
        return Stream.of(
                Arguments.of("LONGTEXT", Types.LONGVARCHAR),
                Arguments.of("NVARCHAR(MAX)", Types.LONGNVARCHAR)
        );
    }

    @ParameterizedTest(name = "bounded decimal target {0}")
    @MethodSource("boundedDecimalTargets")
    void keepsBigDecimalForBoundedAndUnboundedNumericTargets(String destType, int destJdbcType) {
        BigDecimal source = new BigDecimal("12345678901234567890.123456789012345678");

        Object converted = converter.convert(source, Types.NUMERIC, destType, destJdbcType);

        assertSame(source, converted);
    }

    static Stream<Arguments> boundedDecimalTargets() {
        return Stream.of(
                Arguments.of("DECIMAL(38,18)", Types.DECIMAL),
                Arguments.of("NUMERIC", Types.NUMERIC),
                Arguments.of("NUMBER", Types.NUMERIC)
        );
    }

    @ParameterizedTest
    @MethodSource("unsafeNumericConversions")
    void rejectsNumericConversionsThatWouldChangeTheValue(Object source, String destType,
                                                           int destJdbcType) {
        assertThrows(IllegalArgumentException.class,
                () -> converter.convert(source, Types.NUMERIC, destType, destJdbcType));
    }

    static Stream<Arguments> unsafeNumericConversions() {
        return Stream.of(
                Arguments.of(new BigDecimal("2147483648"), "INT", Types.INTEGER),
                Arguments.of(new BigDecimal("1.5"), "BIGINT", Types.BIGINT),
                Arguments.of(new BigDecimal("123.456"), "DECIMAL(5,2)", Types.DECIMAL),
                Arguments.of(new BigDecimal("1234.56"), "DECIMAL(5,2)", Types.DECIMAL),
                Arguments.of("not-a-number", "NUMERIC(10,2)", Types.NUMERIC),
                Arguments.of("", "NUMERIC(10,2)", Types.NUMERIC)
        );
    }

    @ParameterizedTest
    @MethodSource("exactIntegerConversions")
    void convertsIntegersWithoutNarrowingOrWraparound(Object source, String destType,
                                                       int destJdbcType, Object expected) {
        assertEquals(expected, converter.convert(source, Types.NUMERIC, destType, destJdbcType));
    }

    static Stream<Arguments> exactIntegerConversions() {
        return Stream.of(
                Arguments.of(new BigDecimal("255"), "TINYINT", Types.TINYINT, (short) 255),
                Arguments.of(new BigDecimal("32767"), "SMALLINT", Types.SMALLINT, (short) 32767),
                Arguments.of(new BigDecimal("2147483647"), "INT", Types.INTEGER, 2147483647),
                Arguments.of(new BigDecimal("9223372036854775807"), "BIGINT", Types.BIGINT,
                        9223372036854775807L)
        );
    }

    @ParameterizedTest
    @MethodSource("mysqlBitValues")
    void convertsMySqlBitBytesToExactPostgreSqlBitStrings(byte[] source, String destType,
                                                           String expected) {
        assertEquals(expected, converter.convert(source, Types.BIT, destType, Types.BIT));
    }

    static Stream<Arguments> mysqlBitValues() {
        return Stream.of(
                Arguments.of(new byte[] {(byte) 0xAA}, "BIT(8)", "10101010"),
                Arguments.of(new byte[] {0x0A}, "BIT(8)", "00001010"),
                Arguments.of(new byte[] {0x01, 0x23}, "BIT(12)", "000100100011")
        );
    }

    @ParameterizedTest
    @MethodSource("unsafeBitConversions")
    void rejectsBitConversionsThatWouldTruncateOrInventLength(Object source, String destType) {
        assertThrows(IllegalArgumentException.class,
                () -> converter.convert(source, Types.BIT, destType, Types.BIT));
    }

    static Stream<Arguments> unsafeBitConversions() {
        return Stream.of(
                Arguments.of(new byte[] {0x1A}, "BIT(4)"),
                Arguments.of("101", "BIT(4)"),
                Arguments.of("10102", "BIT(5)"),
                Arguments.of(new byte[] {0x01}, "BIT VARYING(8)"),
                Arguments.of("10101", "VARBIT(4)")
        );
    }
}
