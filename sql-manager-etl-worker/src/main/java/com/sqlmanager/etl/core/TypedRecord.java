package com.sqlmanager.etl.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable, schema-checked row. Nulls are preserved only for nullable fields.
 * Binary values are copied on ingress and on every accessor path, including values().
 * DECIMAL preserves the original BigDecimal, including its scale and trailing zeros:
 * a stored scale greater than the declared scale is rejected even for trailing zeros.
 * No rounding, stripping, floating-point conversion or timezone lookup occurs.
 */
public final class TypedRecord {
    private final RecordSchema schema;
    private final List<Object> values;

    public TypedRecord(RecordSchema schema, List<?> values) {
        if (schema == null || values == null) {
            throw new IllegalArgumentException("Schema and values are required");
        }
        List<?> input = new ArrayList<>(values);
        if (input.size() != schema.size()) {
            throw new IllegalArgumentException("Value count must equal schema field count");
        }
        List<Object> snapshot = new ArrayList<>(input.size());
        for (int i = 0; i < input.size(); i++) {
            Object value = input.get(i);
            validateValue(schema.field(i), value);
            snapshot.add(copyValue(value));
        }
        this.schema = schema;
        // List.copyOf rejects nulls, which are legitimate row values.
        this.values = Collections.unmodifiableList(snapshot);
    }

    private static void validateValue(FieldDefinition field, Object value) {
        if (value == null) {
            if (!field.nullable()) {
                throw new IllegalArgumentException("Non-null field has null value: " + field.name());
            }
            return;
        }
        // Exact type equality also rejects mutable BigDecimal subclasses.
        if (value.getClass() != field.type().javaType()) {
            throw new IllegalArgumentException("Wrong Java type for field: " + field.name());
        }
        if (field.type() == ValueType.DECIMAL) {
            BigDecimal decimal = (BigDecimal) value;
            // Use long arithmetic: BigDecimal permits scale == Integer.MIN_VALUE.
            // Do not materialize powers of ten or expand a scientific exponent.
            long integerDigits = decimal.signum() == 0 ? 0L
                    : Math.max(0L, (long) decimal.precision() - decimal.scale());
            if (decimal.scale() > field.scale() || integerDigits > field.precision() - field.scale()) {
                throw new IllegalArgumentException("DECIMAL precision or scale exceeded for field: " + field.name());
            }
        }
    }

    private static Object copyValue(Object value) {
        return value instanceof byte[] bytes ? bytes.clone() : value;
    }

    public RecordSchema schema() {
        return schema;
    }

    public int size() {
        return values.size();
    }

    public Object get(int index) {
        return copyValue(values.get(index));
    }

    public Object get(String name) {
        return get(schema.indexOf(name));
    }

    public List<Object> values() {
        List<Object> copy = new ArrayList<>(values.size());
        for (Object value : values) {
            copy.add(copyValue(value));
        }
        return Collections.unmodifiableList(copy);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof TypedRecord record) || !schema.equals(record.schema)) return false;
        for (int i = 0; i < values.size(); i++) {
            if (!Objects.deepEquals(values.get(i), record.values.get(i))) return false;
        }
        return true;
    }

    @Override
    public int hashCode() {
        int result = schema.hashCode();
        for (Object value : values) {
            result = 31 * result + (value instanceof byte[] bytes ? Arrays.hashCode(bytes) : Objects.hashCode(value));
        }
        return result;
    }
}
