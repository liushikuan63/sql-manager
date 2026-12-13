package com.sqlmanager.etl.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

// Retained weight bounds admission, not JVM heap or transient defensive copies.
public final class RecordBatch {
    public static final int MAX_ROWS = 10_000;
    public static final long MAX_VALUE_RETAINED_WEIGHT_BYTES = 1_048_576L;
    public static final long MAX_RETAINED_WEIGHT_BYTES = 8_388_608L;

    private static final long BATCH_WEIGHT = 64L;
    private static final long ROW_WEIGHT = 64L;
    private static final long SLOT_WEIGHT = 8L;

    private final RecordSchema schema;
    private final List<TypedRecord> rows;
    private final long retainedWeightBytes;

    public RecordBatch(RecordSchema schema, List<TypedRecord> rows) {
        if (schema == null || rows == null) {
            throw new IllegalArgumentException("Batch schema and rows are required");
        }
        if (rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("Batch row limit exceeded");
        }
        List<TypedRecord> snapshot = new ArrayList<>();
        long weight = BATCH_WEIGHT;
        for (TypedRecord row : rows) {
            if (snapshot.size() == MAX_ROWS) {
                throw new IllegalArgumentException("Batch row limit exceeded");
            }
            if (row == null || !schema.equals(row.schema())) {
                throw new IllegalArgumentException("Batch row is missing or has a different schema");
            }
            weight = addWithinBatchLimit(weight, ROW_WEIGHT + SLOT_WEIGHT * schema.size());
            for (int i = 0; i < schema.size(); i++) {
                long valueWeight = valueWeight(schema.field(i).type(), row.get(i));
                if (valueWeight > MAX_VALUE_RETAINED_WEIGHT_BYTES) {
                    throw new IllegalArgumentException("Batch single-value retained weight limit exceeded");
                }
                weight = addWithinBatchLimit(weight, valueWeight);
            }
            // TypedRecord is final and immutable, including all binary accessor paths.
            snapshot.add(row);
        }
        this.schema = schema;
        this.rows = List.copyOf(snapshot);
        this.retainedWeightBytes = weight;
    }

    private static long addWithinBatchLimit(long current, long addition) {
        if (addition > MAX_RETAINED_WEIGHT_BYTES - current) {
            throw new IllegalArgumentException("Batch retained weight limit exceeded");
        }
        return current + addition;
    }

    private static long valueWeight(ValueType type, Object value) {
        if (value == null) return 0L;
        return switch (type) {
            case STRING -> 48L + 2L * ((String) value).length();
            case BINARY -> 24L + ((byte[]) value).length;
            case DECIMAL -> 96L + 4L * ((((BigDecimal) value).unscaledValue().bitLength() + 32L) / 32L);
            case BOOLEAN, INT64 -> 24L;
            case DATE, TIME, INSTANT -> 32L;
            case LOCAL_DATETIME -> 80L;
        };
    }

    public RecordSchema schema() {
        return schema;
    }

    public List<TypedRecord> rows() {
        return rows;
    }

    public TypedRecord row(int index) {
        return rows.get(index);
    }

    public int rowCount() {
        return rows.size();
    }

    public long retainedWeightBytes() {
        return retainedWeightBytes;
    }
}
