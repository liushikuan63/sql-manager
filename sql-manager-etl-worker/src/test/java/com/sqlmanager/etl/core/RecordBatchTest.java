package com.sqlmanager.etl.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class RecordBatchTest {
    private static RecordSchema schema(ValueType type) {
        return new RecordSchema(List.of(new FieldDefinition("value", type, true)));
    }

    private static TypedRecord row(RecordSchema schema, Object value) {
        return new TypedRecord(schema, Arrays.asList(value));
    }

    @Test
    void snapshotsRowListAndPreservesBinaryAndNullImmutably() {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("bytes", ValueType.BINARY, false),
                new FieldDefinition("nullable", ValueType.STRING, true)));
        byte[] source = {0, -1, 127};
        TypedRecord row = new TypedRecord(schema, Arrays.asList(source, null));
        List<TypedRecord> input = new ArrayList<>(List.of(row));
        RecordBatch batch = new RecordBatch(schema, input);
        long weight = batch.retainedWeightBytes();
        input.clear();
        source[0] = 99;
        ((byte[]) batch.row(0).get(0))[1] = 88;
        ((byte[]) batch.rows().getFirst().values().getFirst())[2] = 77;
        assertSame(schema, batch.schema());
        assertEquals(1, batch.rowCount());
        assertSame(row, batch.row(0));
        assertArrayEquals(new byte[]{0, -1, 127}, (byte[]) batch.row(0).get(0));
        assertNull(batch.rows().getFirst().get(1));
        assertEquals(weight, batch.retainedWeightBytes());
        assertThrows(UnsupportedOperationException.class, () -> batch.rows().clear());
        assertThrows(UnsupportedOperationException.class, () -> batch.rows().set(0, row));
        assertThrows(IndexOutOfBoundsException.class, () -> batch.row(1));
    }

    @Test
    void preservesEveryValueTypeDecimalScaleAndTemporalIdentity() {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("bool", ValueType.BOOLEAN, false),
                new FieldDefinition("long", ValueType.INT64, false),
                FieldDefinition.decimal("decimal", false, 1000, 500),
                new FieldDefinition("string", ValueType.STRING, false),
                new FieldDefinition("binary", ValueType.BINARY, false),
                new FieldDefinition("date", ValueType.DATE, false),
                new FieldDefinition("time", ValueType.TIME, false),
                new FieldDefinition("local", ValueType.LOCAL_DATETIME, false),
                new FieldDefinition("instant", ValueType.INSTANT, false)));
        BigDecimal decimal = new BigDecimal("123456789012345678901234567890.1234500");
        List<Object> values = List.of(true, Long.MIN_VALUE, decimal, "中文😀", new byte[]{1},
                LocalDate.of(2024, 2, 29), LocalTime.of(23, 59, 59, 123_456_789),
                LocalDateTime.parse("2024-02-29T23:59:59.987654321"),
                Instant.parse("2024-02-29T23:59:59.999999999Z"));
        RecordBatch batch = new RecordBatch(schema, List.of(new TypedRecord(schema, values)));
        for (int i = 0; i < values.size(); i++) {
            if (!(values.get(i) instanceof byte[])) assertSame(values.get(i), batch.row(0).get(i));
        }
        assertEquals(7, ((BigDecimal) batch.row(0).get(2)).scale());
    }

    @Test
    void acceptsEqualButDistinctSchemasAndRejectsAnyOrderedMetadataMismatch() {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("a", ValueType.STRING, true),
                FieldDefinition.decimal("b", false, 10, 2)));
        RecordSchema equal = new RecordSchema(new ArrayList<>(schema.fields()));
        TypedRecord good = new TypedRecord(equal, Arrays.asList(null, new BigDecimal("1.20")));
        assertSame(good, new RecordBatch(schema, List.of(good)).row(0));
        List<RecordSchema> mismatches = List.of(
                new RecordSchema(List.of(schema.field(1), schema.field(0))),
                new RecordSchema(List.of(new FieldDefinition("A", ValueType.STRING, true), schema.field(1))),
                new RecordSchema(List.of(new FieldDefinition("a", ValueType.STRING, false), schema.field(1))),
                new RecordSchema(List.of(schema.field(0), FieldDefinition.decimal("b", false, 11, 2))),
                new RecordSchema(List.of(schema.field(0), FieldDefinition.decimal("b", false, 10, 3))));
        for (RecordSchema mismatch : mismatches) {
            List<Object> values = mismatch.field(0).type() == ValueType.DECIMAL
                    ? Arrays.asList(new BigDecimal("1.20"), "safe")
                    : Arrays.asList("safe", new BigDecimal("1.20"));
            TypedRecord wrong = new TypedRecord(mismatch, values);
            assertThrows(IllegalArgumentException.class, () -> new RecordBatch(schema, List.of(good, wrong)));
        }
    }

    @Test
    void rejectsMissingInputsAndNullRowsWithoutValueDiagnostics() {
        RecordSchema schema = schema(ValueType.STRING);
        assertThrows(IllegalArgumentException.class, () -> new RecordBatch(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new RecordBatch(schema, null));
        assertThrows(IllegalArgumentException.class, () -> new RecordBatch(schema, Arrays.asList((TypedRecord) null)));
        String secret = "row-value-must-not-leak";
        TypedRecord wrong = row(schema(ValueType.BINARY), secret.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(schema, List.of(wrong)));
        assertFalse(error.toString().contains(secret));
        assertNull(error.getCause());
    }

    @Test
    void emptyBatchesAndEmptySchemasHavePositiveDocumentedWeight() {
        RecordSchema emptySchema = new RecordSchema(List.of());
        RecordBatch empty = new RecordBatch(emptySchema, List.of());
        assertEquals(0, empty.rowCount());
        assertEquals(64L, empty.retainedWeightBytes());
        assertEquals(128L, new RecordBatch(emptySchema,
                List.of(new TypedRecord(emptySchema, List.of()))).retainedWeightBytes());
        RecordSchema nullable = schema(ValueType.STRING);
        assertEquals(136L, new RecordBatch(nullable, List.of(row(nullable, null))).retainedWeightBytes());
    }

    @Test
    void rowLimitIsInclusiveAndCannotBeBypassedBySharedRows() {
        RecordSchema schema = new RecordSchema(List.of());
        TypedRecord row = new TypedRecord(schema, List.of());
        RecordBatch full = new RecordBatch(schema, Collections.nCopies(RecordBatch.MAX_ROWS, row));
        assertEquals(RecordBatch.MAX_ROWS, full.rowCount());
        assertEquals(64L + 64L * RecordBatch.MAX_ROWS, full.retainedWeightBytes());
        assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(schema, Collections.nCopies(RecordBatch.MAX_ROWS + 1, row)));
    }

    @Test
    void binarySingleValueWeightLimitIsInclusive() {
        RecordSchema schema = schema(ValueType.BINARY);
        int maxLength = Math.toIntExact(RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES - 24L);
        RecordBatch full = new RecordBatch(schema, List.of(row(schema, new byte[maxLength])));
        assertEquals(64L + 64L + 8L + RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES, full.retainedWeightBytes());
        assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(schema, List.of(row(schema, new byte[maxLength + 1]))));
    }

    @Test
    void stringSingleValueWeightUsesUtf16AndHasInclusiveLimit() {
        RecordSchema schema = schema(ValueType.STRING);
        int maxLength = Math.toIntExact((RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES - 48L) / 2L);
        String exact = "x".repeat(maxLength - 2) + "😀";
        assertEquals(maxLength, exact.length());
        RecordBatch full = new RecordBatch(schema, List.of(row(schema, exact)));
        assertEquals(136L + RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES, full.retainedWeightBytes());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(schema, List.of(row(schema, exact + "x"))));
        assertEquals("Batch single-value retained weight limit exceeded", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void batchBudgetChargesSharedValuesPerOccurrenceAndRejectsTheNextRow() {
        RecordSchema schema = schema(ValueType.STRING);
        TypedRecord row = row(schema, "x".repeat(8192));
        long perRow = new RecordBatch(schema, List.of(row)).retainedWeightBytes() - 64L;
        int fit = (int) ((RecordBatch.MAX_RETAINED_WEIGHT_BYTES - 64L) / perRow);
        RecordBatch batch = new RecordBatch(schema, Collections.nCopies(fit, row));
        assertEquals(64L + fit * perRow, batch.retainedWeightBytes());
        assertTrue(batch.retainedWeightBytes() <= RecordBatch.MAX_RETAINED_WEIGHT_BYTES);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(schema, Collections.nCopies(fit + 1, row)));
        assertEquals("Batch retained weight limit exceeded", error.getMessage());
    }

    @Test
    void exactBatchBudgetBoundaryIncludesEveryNullSlot() {
        // Empty string row weight is 120, NULL string row weight is 72.
        RecordSchema schema = schema(ValueType.STRING);
        // 8*1MiB + all row/batch overhead would exceed the batch budget.
        int valueSize = Math.toIntExact(RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES - 24L);
        RecordSchema binary = schema(ValueType.BINARY);
        TypedRecord large = row(binary, new byte[valueSize]);
        assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(binary, Collections.nCopies(8, large)));
        assertTrue(new RecordBatch(schema, List.of(row(schema, null))).retainedWeightBytes()
                < new RecordBatch(schema, List.of(row(schema, ""))).retainedWeightBytes());
        // An 8MiB exact boundary with eight distinct nullable binary slots in one row.
        List<FieldDefinition> fields = new ArrayList<>();
        for (int i = 0; i < 8; i++) fields.add(new FieldDefinition("b" + i, ValueType.BINARY, true));
        RecordSchema wide = new RecordSchema(fields);
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < 7; i++) values.add(new byte[valueSize]);
        // 64 batch + 64 row + 8*8 slots + 7*1MiB + (24+lastLength).
        int lastLength = (int) (RecordBatch.MAX_RETAINED_WEIGHT_BYTES - 192L
                - 7L * RecordBatch.MAX_VALUE_RETAINED_WEIGHT_BYTES - 24L);
        values.add(new byte[lastLength]);
        assertEquals(RecordBatch.MAX_RETAINED_WEIGHT_BYTES,
                new RecordBatch(wide, List.of(new TypedRecord(wide, values))).retainedWeightBytes());
        values.set(7, new byte[lastLength + 1]);
        assertThrows(IllegalArgumentException.class,
                () -> new RecordBatch(wide, List.of(new TypedRecord(wide, values))));
    }

    @Test
    void decimalWeightUsesUnscaledBitsNotExpandedExponent() {
        RecordSchema schema = new RecordSchema(List.of(FieldDefinition.decimal("d", false, 1000, 0)));
        BigDecimal extremeZero = new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE);
        BigDecimal scientific = new BigDecimal("1E+999");
        RecordBatch batch = new RecordBatch(schema, List.of(row(schema, extremeZero), row(schema, scientific)));
        assertSame(extremeZero, batch.row(0).get(0));
        assertEquals(Integer.MIN_VALUE, ((BigDecimal) batch.row(0).get(0)).scale());
        assertSame(scientific, batch.row(1).get(0));
        assertEquals(-999, ((BigDecimal) batch.row(1).get(0)).scale());
        assertEquals(64L + 2L * (64L + 8L + 100L), batch.retainedWeightBytes());
        BigDecimal maximumPrecision = new BigDecimal(BigInteger.TEN.pow(999).subtract(BigInteger.ONE));
        RecordBatch large = new RecordBatch(schema, List.of(row(schema, maximumPrecision)));
        assertEquals(136L + 96L + 4L * ((maximumPrecision.unscaledValue().bitLength() + 32L) / 32L),
                large.retainedWeightBytes());
        assertSame(maximumPrecision, large.row(0).get(0));
    }
}
