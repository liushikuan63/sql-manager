package com.sqlmanager.etl.connector.jdbc;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Explicit production dialects supported by the ETL worker.
 * H2 is deliberately not a production dialect.
 */
public enum JdbcDialect {
    MYSQL8('`', '`'),
    POSTGRESQL16('"', '"'),
    ORACLE('"', '"'),
    SQLSERVER('[', ']'),
    CLICKHOUSE('`', '`'),
    DORIS('`', '`'),
    STARROCKS('`', '`'),
    DAMENG('"', '"'),
    KINGBASE('"', '"');

    private final char openQuote;
    private final char closeQuote;

    JdbcDialect(char openQuote, char closeQuote) {
        this.openQuote = openQuote;
        this.closeQuote = closeQuote;
    }

    public String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank() || identifier.indexOf('\0') >= 0
                || identifier.length() > 1024) {
            throw new IllegalArgumentException("INVALID_IDENTIFIER");
        }
        String close = Character.toString(closeQuote);
        return openQuote + identifier.replace(close, close + close) + close;
    }

    public boolean isMysqlFamily() {
        return this == MYSQL8 || this == DORIS || this == STARROCKS;
    }

    public boolean isPostgresFamily() {
        return this == POSTGRESQL16 || this == KINGBASE;
    }

    public boolean usesCatalogAsSchema() {
        return this == MYSQL8 || this == DORIS || this == STARROCKS || this == CLICKHOUSE;
    }

    /**
     * Maps protocol dialect names (e.g. from backend snapshot plan) to a worker {@link JdbcDialect}.
     */
    public static JdbcDialect fromProtocolName(String protocolDialect) {
        if (protocolDialect == null) return null;
        return switch (protocolDialect.toUpperCase(Locale.ROOT)) {
            case "MYSQL", "TIDB", "OCEANBASE", "GBASE8A" -> MYSQL8;
            case "POSTGRESQL", "OPENGAUSS", "ANTDB", "POLARDB_PG" -> POSTGRESQL16;
            case "KINGBASE" -> KINGBASE;
            case "ORACLE" -> ORACLE;
            case "SQLSERVER", "MSSQL" -> SQLSERVER;
            case "CLICKHOUSE" -> CLICKHOUSE;
            case "DORIS" -> DORIS;
            case "STARROCKS" -> STARROCKS;
            case "DAMENG", "DM" -> DAMENG;
            default -> null;
        };
    }

    /**
     * Generates a dialect-appropriate LIMIT/OFFSET clause for pagination/sampling.
     */
    public String limitOffsetClause(long limit, long offset) {
        if (limit < 0 || offset < 0) throw new IllegalArgumentException("INVALID_LIMIT_OFFSET");
        return switch (this) {
            case SQLSERVER, ORACLE -> "OFFSET " + offset + " ROWS FETCH NEXT " + limit + " ROWS ONLY";
            default -> "LIMIT " + limit + (offset > 0 ? " OFFSET " + offset : "");
        };
    }

    /**
     * Generates dialect-specific UPSERT SQL for the given qualified table, output columns, and primary keys.
     */
    public String upsertSql(String qualifiedTable, List<String> outputColumns, List<String> primaryKeys, String identity) {
        String quotedCols = outputColumns.stream().map(this::quoteIdentifier).collect(Collectors.joining(","));
        String placeholders = String.join(",", java.util.Collections.nCopies(outputColumns.size(), "?"));
        String insert = "INSERT INTO " + qualifiedTable + " (" + quotedCols + ")" + identity + " VALUES (" + placeholders + ")";
        List<String> updated = outputColumns.stream().filter(c -> !primaryKeys.contains(c)).toList();

        if (isPostgresFamily()) {
            String conflict = primaryKeys.stream().map(this::quoteIdentifier).collect(Collectors.joining(","));
            if (updated.isEmpty()) return insert + " ON CONFLICT (" + conflict + ") DO NOTHING";
            return insert + " ON CONFLICT (" + conflict + ") DO UPDATE SET " + updated.stream()
                    .map(c -> quoteIdentifier(c) + "=EXCLUDED." + quoteIdentifier(c))
                    .collect(Collectors.joining(","));
        }
        if (isMysqlFamily()) {
            if (updated.isEmpty()) {
                String key = quoteIdentifier(primaryKeys.get(0));
                return insert + " ON DUPLICATE KEY UPDATE " + key + "=" + key;
            }
            return insert + " ON DUPLICATE KEY UPDATE " + updated.stream()
                    .map(c -> quoteIdentifier(c) + "=VALUES(" + quoteIdentifier(c) + ")")
                    .collect(Collectors.joining(","));
        }
        if (this == CLICKHOUSE) {
            // ClickHouse ReplacingMergeTree uses append INSERT semantics
            return insert;
        }
        // ORACLE, DAMENG, SQLSERVER: ANSI MERGE INTO
        String srcSelect = outputColumns.stream()
                .map(c -> "? AS " + quoteIdentifier(c))
                .collect(Collectors.joining(","));
        String srcClause = (this == ORACLE || this == DAMENG)
                ? "(SELECT " + srcSelect + " FROM DUAL) s"
                : "(SELECT " + srcSelect + ") s";
        String joinCond = primaryKeys.stream()
                .map(k -> "t." + quoteIdentifier(k) + "=s." + quoteIdentifier(k))
                .collect(Collectors.joining(" AND "));
        StringBuilder merge = new StringBuilder();
        merge.append("MERGE INTO ").append(qualifiedTable).append(" t USING ").append(srcClause)
                .append(" ON (").append(joinCond).append(")");
        if (!updated.isEmpty()) {
            String setClause = updated.stream()
                    .map(c -> "t." + quoteIdentifier(c) + "=s." + quoteIdentifier(c))
                    .collect(Collectors.joining(","));
            merge.append(" WHEN MATCHED THEN UPDATE SET ").append(setClause);
        }
        String srcCols = outputColumns.stream().map(c -> "s." + quoteIdentifier(c)).collect(Collectors.joining(","));
        merge.append(" WHEN NOT MATCHED THEN INSERT (").append(quotedCols).append(") VALUES (").append(srcCols).append(")");
        if (this == SQLSERVER) merge.append(";");
        return merge.toString();
    }
}
