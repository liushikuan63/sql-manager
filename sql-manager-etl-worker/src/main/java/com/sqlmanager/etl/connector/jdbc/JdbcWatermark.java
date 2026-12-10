package com.sqlmanager.etl.connector.jdbc;

import java.util.List;

/**
 * EXP-13A: the last committed cursor passed to the worker in START. Values stay typed as JSON
 * scalars; the predicate binds each one through the frozen schema.
 */
public record JdbcWatermark(List<String> columns, List<String> typeTags, List<Object> values) {
    public JdbcWatermark {
        if (columns == null || typeTags == null || values == null || columns.isEmpty()
                || columns.size() != typeTags.size() || columns.size() != values.size()
                || columns.size() > 8) {
            throw new IllegalArgumentException("invalid watermark");
        }
        columns = List.copyOf(columns);
        typeTags = List.copyOf(typeTags);
        values = List.copyOf(values);
    }
}
