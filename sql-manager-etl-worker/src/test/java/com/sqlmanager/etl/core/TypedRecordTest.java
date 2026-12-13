package com.sqlmanager.etl.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TypedRecordTest {
    private static FieldDefinition field(ValueType type, boolean nullable) {
        return type == ValueType.DECIMAL ? FieldDefinition.decimal("value", nullable, 65, 30)
                : new FieldDefinition("value", type, nullable);
    }

    private static TypedRecord row(FieldDefinition field, Object value) {
        return new TypedRecord(new RecordSchema(List.of(field)), Arrays.asList(value));
    }

    @Test
    void allTypesRoundTripWithoutCoercionOrTimezoneConversion() {
        BigDecimal amount = new BigDecimal("12345678901234567890123456789012345.123456789012345678901234567890");
        List<FieldDefinition> fields = List.of(
                new FieldDefinition("enabled", ValueType.BOOLEAN, false),
                new FieldDefinition("id", ValueType.INT64, false),
                FieldDefinition.decimal("amount", false, 65, 30),
                new FieldDefinition("名称", ValueType.STRING, false),
                new FieldDefinition("payload", ValueType.BINARY, false),
                new FieldDefinition("day", ValueType.DATE, false),
                new FieldDefinition("time", ValueType.TIME, false),
                new FieldDefinition("local", ValueType.LOCAL_DATETIME, false),
                new FieldDefinition("instant", ValueType.INSTANT, false));
        List<Object> values = List.of(true, Long.MAX_VALUE, amount, "中文，原样保留", new byte[]{0, -1, 127},
                LocalDate.of(2024, 2, 29), LocalTime.of(23, 59, 59, 999_999_999),
                LocalDateTime.parse("2024-02-29T23:59:59.123456789"),
                Instant.parse("2024-02-29T23:59:59.987654321Z"));
        TypedRecord record = new TypedRecord(new RecordSchema(fields), values);
        assertEquals(fields.size(), record.size());
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i) instanceof byte[] bytes) {
                assertArrayEquals(bytes, (byte[]) record.get(i));
            } else {
                assertSame(values.get(i), record.get(i));
                assertEquals(values.get(i), record.values().get(i));
            }
        }
        assertSame(amount, record.get("amount"));
        assertEquals(30, ((BigDecimal) record.get("amount")).scale());
        assertEquals("中文，原样保留", record.get("名称"));
        assertEquals(123_456_789, ((LocalDateTime) record.get("local")).getNano());
        assertEquals(987_654_321, ((Instant) record.get("instant")).getNano());
    }

    @ParameterizedTest
    @EnumSource(ValueType.class)
    void nullableNullIsPreservedOnEveryReadPath(ValueType type) {
        TypedRecord record = row(field(type, true), null);
        assertNull(record.get(0));
        assertNull(record.get("value"));
        assertNull(record.values().get(0));
        assertNull(record.values().iterator().next());
        assertNull(record.values().toArray()[0]);
        assertThrows(UnsupportedOperationException.class, () -> record.values().set(0, "changed"));
        assertThrows(UnsupportedOperationException.class, () -> record.values().add(null));
    }

    @ParameterizedTest
    @EnumSource(ValueType.class)
    void nonNullableNullIsRejected(ValueType type) {
        assertThrows(IllegalArgumentException.class, () -> row(field(type, false), null));
    }

    static Stream<Arguments> wrongTypes() {
        return Stream.of(
                Arguments.of(ValueType.BOOLEAN, "true"),
                Arguments.of(ValueType.INT64, Integer.valueOf(1)),
                Arguments.of(ValueType.INT64, Double.valueOf(1)),
                Arguments.of(ValueType.INT64, BigInteger.ONE),
                Arguments.of(ValueType.DECIMAL, Double.valueOf(1)),
                Arguments.of(ValueType.DECIMAL, Double.NaN),
                Arguments.of(ValueType.DECIMAL, Double.POSITIVE_INFINITY),
                Arguments.of(ValueType.DECIMAL, Float.NaN),
                Arguments.of(ValueType.DECIMAL, BigInteger.ONE),
                Arguments.of(ValueType.STRING, new StringBuilder("text")),
                Arguments.of(ValueType.BINARY, new Byte[]{1, 2}),
                Arguments.of(ValueType.BINARY, ByteBuffer.wrap(new byte[]{1, 2})),
                Arguments.of(ValueType.DATE, LocalDateTime.of(2024, 1, 1, 0, 0)),
                Arguments.of(ValueType.TIME, OffsetTime.parse("12:00:00Z")),
                Arguments.of(ValueType.LOCAL_DATETIME, Instant.EPOCH),
                Arguments.of(ValueType.INSTANT, LocalDateTime.of(2024, 1, 1, 0, 0)),
                Arguments.of(ValueType.DECIMAL, new BigDecimal("1") { }));
    }

    @ParameterizedTest
    @MethodSource("wrongTypes")
    void rejectsWrongRuntimeTypesIncludingMutableDecimalSubclass(ValueType type, Object value) {
        assertThrows(IllegalArgumentException.class, () -> row(field(type, true), value));
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE})
    void preservesFullSignedLongRange(long value) {
        assertEquals(value, row(field(ValueType.INT64, false), value).get(0));
    }

    @Test
    void rejectsWrongLengthMissingSchemaAndMissingValueList() {
        RecordSchema schema = new RecordSchema(List.of(field(ValueType.STRING, true)));
        assertThrows(IllegalArgumentException.class, () -> new TypedRecord(schema, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new TypedRecord(schema, List.of("a", "b")));
        assertThrows(IllegalArgumentException.class, () -> new TypedRecord(schema, null));
        assertThrows(IllegalArgumentException.class, () -> new TypedRecord(null, List.of()));
        TypedRecord record = new TypedRecord(schema, Arrays.asList((Object) null));
        assertSame(schema, record.schema());
        assertThrows(IllegalArgumentException.class, () -> record.get("unknown"));
        assertThrows(IndexOutOfBoundsException.class, () -> record.get(1));
    }

    @Test
    void snapshotsInputListEvenWhenItContainsNull() {
        RecordSchema schema = new RecordSchema(List.of(field(ValueType.STRING, true)));
        List<Object> values = new ArrayList<>(Arrays.asList((Object) null));
        TypedRecord record = new TypedRecord(schema, values);
        values.set(0, "changed");
        values.clear();
        assertEquals(1, record.size());
        assertNull(record.get(0));
    }

    @Test
    void binaryIsCopiedAtConstructionAndThroughEveryReadPath() {
        byte[] bytes = {1, 2, 3};
        List<Object> input = new ArrayList<>(List.of(bytes));
        TypedRecord record = new TypedRecord(new RecordSchema(List.of(field(ValueType.BINARY, false))), input);
        int originalHash = record.hashCode();
        bytes[0] = 99;
        input.set(0, new byte[]{88});
        List<byte[]> outputs = List.of((byte[]) record.get(0), (byte[]) record.get("value"),
                (byte[]) record.values().get(0), (byte[]) record.values().iterator().next(),
                (byte[]) record.values().toArray()[0], (byte[]) record.values().stream().findFirst().orElseThrow());
        for (byte[] output : outputs) {
            assertArrayEquals(new byte[]{1, 2, 3}, output);
            output[1] = 77;
            assertArrayEquals(new byte[]{1, 2, 3}, (byte[]) record.get(0));
        }
        assertNotSame(record.get(0), record.get(0));
        assertEquals(originalHash, record.hashCode());
        assertEquals(row(field(ValueType.BINARY, false), new byte[]{1, 2, 3}), record);
        assertNotEquals(row(field(ValueType.BINARY, false), new byte[]{1, 2, 4}), record);
    }

    @Test
    void preservesDecimalIdentityPrecisionScaleAndTrailingZeros() {
        BigDecimal decimal = new BigDecimal("123.4500");
        TypedRecord record = row(FieldDefinition.decimal("value", false, 20, 4), decimal);
        assertSame(decimal, record.get(0));
        assertSame(decimal, record.values().get(0));
        assertEquals(7, ((BigDecimal) record.get(0)).precision());
        assertEquals(4, ((BigDecimal) record.get(0)).scale());
        assertNotEquals(row(FieldDefinition.decimal("value", false, 20, 4), new BigDecimal("123.45")), record);
    }

    @Test
    void handlesLargeDecimalAndZeroWithoutExpandingExponentOrRounding() {
        FieldDefinition large = FieldDefinition.decimal("value", false, 1000, 500);
        BigDecimal max = new BigDecimal("9".repeat(500) + "." + "9".repeat(500));
        assertSame(max, row(large, max).get(0));
        assertEquals(BigDecimal.ZERO, row(FieldDefinition.decimal("value", false, 2, 2), BigDecimal.ZERO).get(0));
        assertEquals(new BigDecimal("0.00"), row(FieldDefinition.decimal("value", false, 2, 2), new BigDecimal("0.00")).get(0));
        BigDecimal scientific = new BigDecimal("1E+2");
        assertSame(scientific, row(FieldDefinition.decimal("value", false, 5, 2), scientific).get(0));
        BigDecimal tiny = new BigDecimal("1E-1000");
        assertSame(tiny, row(FieldDefinition.decimal("value", false, 1000, 1000), tiny).get(0));
        assertThrows(IllegalArgumentException.class, () -> row(large, new BigDecimal("1E+1000000000")));
        assertThrows(IllegalArgumentException.class, () -> row(large, new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> row(large, new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000", "-1000", "12.345", "1.2300", "0.001", "1E+3", "999.990"})
    void rejectsIntegerBudgetAndFractionalScaleOverflowWithoutSilentNormalization(String value) {
        assertThrows(IllegalArgumentException.class,
                () -> row(FieldDefinition.decimal("value", false, 5, 2), new BigDecimal(value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"999.99", "-999.99", "0", "0.00", "0.01", "1E+2"})
    void acceptsDecimalBoundaryValues(String value) {
        BigDecimal decimal = new BigDecimal(value);
        assertSame(decimal, row(FieldDefinition.decimal("value", false, 5, 2), decimal).get(0));
    }
}
