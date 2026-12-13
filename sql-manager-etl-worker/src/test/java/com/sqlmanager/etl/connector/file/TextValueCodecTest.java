package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class TextValueCodecTest {
    @ParameterizedTest
    @MethodSource("values")
    void allExactTypesRoundTrip(FieldDefinition field, Object value) {
        Object decoded = TextValueCodec.parse(field, TextValueCodec.format(field, value));
        if (value instanceof byte[] bytes) assertArrayEquals(bytes, (byte[]) decoded);
        else assertEquals(value, decoded);
        assertEquals(field.type().javaType(), decoded.getClass());
    }

    static Stream<Arguments> values() {
        return Stream.of(
                Arguments.of(field(ValueType.INT64), 9_007_199_254_740_993L),
                Arguments.of(field(ValueType.DECIMAL), new BigDecimal("123.4500")),
                Arguments.of(field(ValueType.STRING), "中文🙂,\"\r\n\\N"),
                Arguments.of(field(ValueType.BOOLEAN), true),
                Arguments.of(field(ValueType.BINARY), new byte[]{0, -1, -128, 13, 10}),
                Arguments.of(field(ValueType.DATE), LocalDate.of(2024, 2, 29)),
                Arguments.of(field(ValueType.TIME), LocalTime.of(12, 34, 56, 123456000)),
                Arguments.of(field(ValueType.LOCAL_DATETIME), LocalDateTime.parse("2024-02-29T12:34:56.123456")),
                Arguments.of(field(ValueType.INSTANT), Instant.parse("2024-02-29T12:34:56.123456Z")),
                Arguments.of(field(ValueType.INSTANT), Instant.MIN),
                Arguments.of(field(ValueType.INSTANT), Instant.MAX));
    }

    @Test
    void nullableIsTheOnlyWayToRepresentNull() {
        for (ValueType type : ValueType.values()) {
            FieldDefinition nullable = field(type);
            assertNull(TextValueCodec.parse(nullable, null));
            assertNull(TextValueCodec.format(nullable, null));
            FieldDefinition required = type == ValueType.DECIMAL
                    ? FieldDefinition.decimal("secret-column", false, 20, 4)
                    : new FieldDefinition("secret-column", type, false);
            safeFailure(() -> TextValueCodec.parse(required, null));
            safeFailure(() -> TextValueCodec.format(required, null));
        }
        assertEquals("", TextValueCodec.parse(field(ValueType.STRING), ""));
        assertEquals("\\N", TextValueCodec.parse(field(ValueType.STRING), "\\N"));
        assertArrayEquals(new byte[0], (byte[]) TextValueCodec.parse(field(ValueType.BINARY), ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "+1", "01", "-01", "-0", "1.0", "1e2", "１２", "1\n",
            "9223372036854775808", "-9223372036854775809"})
    void integersUseCanonicalSyntaxAndLongBoundaries(String text) {
        safeFailure(() -> TextValueCodec.parse(field(ValueType.INT64), text));
    }

    @Test
    void longExtremesRemainExact() {
        assertEquals(Long.MIN_VALUE, TextValueCodec.parse(field(ValueType.INT64), "-9223372036854775808"));
        assertEquals(Long.MAX_VALUE, TextValueCodec.parse(field(ValueType.INT64), "9223372036854775807"));
        assertEquals(0L, TextValueCodec.parse(field(ValueType.INT64), "0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRUE", "False", "1", "0", " true", "false ", "", "secret-value"})
    void booleansHaveOnlyTwoSpellings(String text) {
        safeFailure(() -> TextValueCodec.parse(field(ValueType.BOOLEAN), text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"YQ", "YQ=", "YR==", "YQ===", "YQ==\n", "_w==", "YWJ=", " secret "})
    void base64MustBeCanonicalStandardPaddedEncoding(String text) {
        safeFailure(() -> TextValueCodec.parse(field(ValueType.BINARY), text));
    }

    @Test
    void binaryIsNotTextOrNull() {
        assertEquals("AP+A", TextValueCodec.format(field(ValueType.BINARY), new byte[]{0, -1, -128}));
        assertEquals("", TextValueCodec.format(field(ValueType.BINARY), new byte[0]));
        safeFailure(() -> TextValueCodec.parse(field(ValueType.BINARY), "\\N"));
        safeFailure(() -> TextValueCodec.format(field(ValueType.INT64), 1));
        safeFailure(() -> TextValueCodec.format(field(ValueType.DECIMAL), 1.5d));
    }

    @Test
    void decimalSupportsPrecision1000AndRetainsScale() {
        FieldDefinition field = FieldDefinition.decimal("secret-column", false, 1000, 3);
        BigDecimal value = new BigDecimal("9".repeat(997) + ".120");
        assertEquals(value, TextValueCodec.parse(field, value.toString()));
        assertEquals(value.toString(), TextValueCodec.format(field, value));
        safeFailure(() -> TextValueCodec.parse(field, "9".repeat(998) + ".120"));
        safeFailure(() -> TextValueCodec.parse(field, "1.1200"));
        safeFailure(() -> TextValueCodec.format(field, new BigDecimal("1.1200")));
        assertEquals(new BigDecimal("1.2300"), TextValueCodec.parse(field(ValueType.DECIMAL), "12300e-4"));
        assertEquals(new BigDecimal("1E+3"), TextValueCodec.parse(field(ValueType.DECIMAL), "+1e3"));
    }

    @Test
    void decimalTokenLengthHasAnIndependentHardBoundary() {
        String atLimit = "0".repeat(TextValueCodec.MAX_NUMERIC_CHARS);
        assertEquals(BigDecimal.ZERO, TextValueCodec.parse(field(ValueType.DECIMAL), atLimit));
        safeFailure(() -> TextValueCodec.parse(field(ValueType.DECIMAL), atLimit + "0"));
    }

    @Test
    void extremeZeroAndLongExponentNeverExpandOrNormalize() {
        FieldDefinition field = field(ValueType.DECIMAL);
        BigDecimal zero = new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE);
        String text = TextValueCodec.format(field, zero);
        assertEquals("0E+2147483648", text);
        assertEquals(zero, TextValueCodec.parse(field, text));
        assertEquals(zero, TextValueCodec.parse(field, "0.0E+2147483649"));
        assertEquals(zero, TextValueCodec.parse(field, "0.000E+2147483651"));
        assertEquals(new BigDecimal("0E+1000000000"), TextValueCodec.parse(field, "0E+1000000000"));
        safeFailure(() -> TextValueCodec.parse(field, "0E+2147483649"));
        safeFailure(() -> TextValueCodec.parse(field, "0E-2147483648"));
        safeFailure(() -> TextValueCodec.parse(field, "1E+2147483648"));
        safeFailure(() -> TextValueCodec.parse(field, "0E+999999999999999999999999999999999"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-Infinity", "1e", ".", "+", "1..2", " 1", "1 ",
            "1_000", "1e+-2", "1e2x", "secret-row-value"})
    void decimalsRejectNonFiniteMalformedAndLeakingValues(String text) {
        safeFailure(() -> TextValueCodec.parse(field(ValueType.DECIMAL), text));
    }

    @ParameterizedTest
    @MethodSource("invalidTemporal")
    void temporalParsingIsIsoStrictAndZoneIndependent(ValueType type, String text) {
        safeFailure(() -> TextValueCodec.parse(field(type), text));
    }

    static Stream<Arguments> invalidTemporal() {
        return Stream.of(
                Arguments.of(ValueType.DATE, "2023-02-29"), Arguments.of(ValueType.DATE, "2024-02-30"),
                Arguments.of(ValueType.DATE, "2024-2-1"), Arguments.of(ValueType.TIME, "24:00:00"),
                Arguments.of(ValueType.TIME, "23:59:60"), Arguments.of(ValueType.TIME, "12:00:00Z"),
                Arguments.of(ValueType.LOCAL_DATETIME, "2024-01-01T00:00:00Z"),
                Arguments.of(ValueType.LOCAL_DATETIME, "2024-01-01T24:00:00"),
                Arguments.of(ValueType.LOCAL_DATETIME, "2024-01-01T00:00:00+08:00"),
                Arguments.of(ValueType.INSTANT, "2024-01-01T00:00:00"),
                Arguments.of(ValueType.INSTANT, "2024-01-01T24:00:00Z"),
                Arguments.of(ValueType.INSTANT, "2016-12-31T23:59:60Z"),
                Arguments.of(ValueType.INSTANT, "2024-02-30T00:00:00Z"),
                Arguments.of(ValueType.INSTANT, "2024-01-01T00:00:00.1234567890Z"));
    }

    @Test
    void temporalAndStringFormattingPreserveNanosAndRejectInvalidUtf16() {
        assertEquals("2024-01-01T00:00:00.123456Z", TextValueCodec.format(field(ValueType.INSTANT),
                Instant.parse("2024-01-01T00:00:00.123456Z")));
        safeFailure(() -> TextValueCodec.parse(field(ValueType.STRING), "secret\uD800"));
        safeFailure(() -> TextValueCodec.format(field(ValueType.STRING), "\uDC00secret"));
        safeFailure(() -> TextValueCodec.parse(null, "secret"));
        safeFailure(() -> TextValueCodec.format(null, "secret"));
    }

    private static FieldDefinition field(ValueType type) {
        return type == ValueType.DECIMAL ? FieldDefinition.decimal("secret-column", true, 20, 4)
                : new FieldDefinition("secret-column", type, true);
    }

    private static void safeFailure(org.junit.jupiter.api.function.Executable action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action);
        assertEquals("VALUE_INVALID", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }
}
