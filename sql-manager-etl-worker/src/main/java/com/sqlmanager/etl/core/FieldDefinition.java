package com.sqlmanager.etl.core;

/**
 * Immutable field metadata. Names are preserved and compared exactly (case-sensitive).
 * DECIMAL requires explicit precision 1..1000 and scale 0..precision. The upper bound
 * supports common MySQL and PostgreSQL fixed-point declarations without unbounded metadata.
 * Non-DECIMAL fields must not declare precision or scale.
 */
public record FieldDefinition(String name, ValueType type, boolean nullable, Integer precision, Integer scale) {
    public static final int MAX_DECIMAL_PRECISION = 1000;

    public FieldDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Field name must not be null or blank");
        }
        if (type == null) {
            throw new IllegalArgumentException("Field type is required");
        }
        if (type == ValueType.DECIMAL) {
            if (precision == null || scale == null) {
                throw new IllegalArgumentException("DECIMAL requires explicit precision and scale");
            }
            if (precision < 1 || precision > MAX_DECIMAL_PRECISION || scale < 0 || scale > precision) {
                throw new IllegalArgumentException("DECIMAL requires 1 <= precision <= 1000 and 0 <= scale <= precision");
            }
        } else if (precision != null || scale != null) {
            throw new IllegalArgumentException("Only DECIMAL may declare precision or scale");
        }
    }

    public FieldDefinition(String name, ValueType type, boolean nullable) {
        this(name, type, nullable, null, null);
    }

    public static FieldDefinition decimal(String name, boolean nullable, int precision, int scale) {
        return new FieldDefinition(name, ValueType.DECIMAL, nullable, precision, scale);
    }
}
