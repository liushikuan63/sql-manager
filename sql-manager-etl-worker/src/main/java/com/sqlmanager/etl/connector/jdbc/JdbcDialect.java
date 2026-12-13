package com.sqlmanager.etl.connector.jdbc;

/** Explicit production dialects. H2 is deliberately not a production dialect. */
public enum JdbcDialect {
    MYSQL8('`'), POSTGRESQL16('"');

    private final char quote;

    JdbcDialect(char quote) { this.quote = quote; }

    public String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank() || identifier.indexOf('\0') >= 0
                || identifier.length() > 1024) {
            throw new IllegalArgumentException("INVALID_IDENTIFIER");
        }
        String q = Character.toString(quote);
        return q + identifier.replace(q, q + q) + q;
    }
}
