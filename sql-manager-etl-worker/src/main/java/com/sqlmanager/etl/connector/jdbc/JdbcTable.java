package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.RecordSchema;
import java.util.HashSet;
import java.util.List;

/** Entire frozen base-table schema, in ordinal order. schema means database/catalog for MySQL. */
public record JdbcTable(JdbcDialect dialect, String schema, String table,
                        List<JdbcColumn> columns, List<String> primaryKey) {
    public JdbcTable {
        if (dialect == null || columns == null || columns.isEmpty() || columns.size() > 1024
                || primaryKey == null) throw new IllegalArgumentException("INVALID_TABLE");
        dialect.quoteIdentifier(schema);
        dialect.quoteIdentifier(table);
        columns = List.copyOf(columns);
        primaryKey = List.copyOf(primaryKey);
        new RecordSchema(columns.stream().filter(c -> c.field() != null).map(JdbcColumn::field).toList());
        if (new HashSet<>(primaryKey).size() != primaryKey.size()
                || columns.stream().map(JdbcColumn::name).distinct().count() != columns.size()) {
            throw new IllegalArgumentException("INVALID_PK");
        }
        for (JdbcColumn column : columns) dialect.quoteIdentifier(column.name());
        for (String key : primaryKey) {
            JdbcColumn column = columns.stream().filter(c -> c.name().equals(key)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("INVALID_PK"));
            if (column.nullable()) throw new IllegalArgumentException("INVALID_PK");
        }
    }

    public RecordSchema recordSchema() {
        return new RecordSchema(columns.stream().filter(c -> c.field() != null).map(JdbcColumn::field).toList());
    }

    String qualifiedName() { return dialect.quoteIdentifier(schema) + "." + dialect.quoteIdentifier(table); }
}
