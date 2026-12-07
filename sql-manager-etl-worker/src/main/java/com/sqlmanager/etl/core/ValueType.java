package com.sqlmanager.etl.core;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/** Logical types with exact Java representations; no numeric or timezone coercion is performed. */
public enum ValueType {
    BOOLEAN(Boolean.class),
    INT64(Long.class),
    DECIMAL(BigDecimal.class),
    STRING(String.class),
    BINARY(byte[].class),
    DATE(LocalDate.class),
    TIME(LocalTime.class),
    LOCAL_DATETIME(LocalDateTime.class),
    INSTANT(Instant.class);

    private final Class<?> javaType;

    ValueType(Class<?> javaType) {
        this.javaType = javaType;
    }

    public Class<?> javaType() {
        return javaType;
    }
}
