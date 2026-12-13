package com.sqlmanager.service.workbench;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * SQL Workbench safety guard (P4-B1).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Single-statement execution (rejects stacked multi-statements separated by ';').</li>
 *   <li>Read-only by default (only SELECT/WITH/SHOW/DESCRIBE/DESC/EXPLAIN/VALUES allowed unless allowWrite=true).</li>
 *   <li>Unconditional rejection of DROP and TRUNCATE in the ad-hoc workbench.</li>
 *   <li>Unconditional rejection of DELETE/UPDATE without a meaningful WHERE clause (or trivial 1=1/TRUE).</li>
 *   <li>Bounded maxRows (default 500, cap 5000; export cap 50000) and queryTimeoutSeconds (default 30, cap 120).</li>
 * </ul>
 */
public final class SqlWorkbenchGuard {

    public static final int DEFAULT_MAX_ROWS = 500;
    public static final int HARD_MAX_ROWS = 5000;
    public static final int EXPORT_MAX_ROWS = 50_000;
    public static final int DEFAULT_TIMEOUT_SECONDS = 30;
    public static final int HARD_TIMEOUT_SECONDS = 120;

    private static final Set<String> READ_ONLY_KEYWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "EXPLAIN", "VALUES"
    )));

    private static final Pattern TRIVIAL_WHERE = Pattern.compile(
            "(?i)\\bWHERE\\s+(?:(\\d+)\\s*=\\s*\\1|TRUE|1\\b|'([^']*)'\\s*=\\s*'\\2')(?:\\s+(?:OR|LIMIT)\\b|\\s*;?\\s*$)");

    private static final Pattern WRITE_VERBS = Pattern.compile(
            "(?i)\\b(INSERT|UPDATE|DELETE|MERGE|DROP|TRUNCATE|ALTER|CREATE|GRANT|REVOKE)\\b");

    private static final Pattern HAS_WHERE = Pattern.compile("(?i)\\bWHERE\\b");

    private SqlWorkbenchGuard() {}

    public static final class GuardDecision {
        public final String normalizedSql;
        public final String statementType;
        public final boolean readOnly;
        public final int maxRows;
        public final int timeoutSeconds;

        public GuardDecision(String normalizedSql, String statementType, boolean readOnly,
                             int maxRows, int timeoutSeconds) {
            this.normalizedSql = normalizedSql;
            this.statementType = statementType;
            this.readOnly = readOnly;
            this.maxRows = maxRows;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    public static GuardDecision validate(String rawSql, boolean allowWrite, Integer requestedMaxRows,
                                         Integer requestedTimeoutSeconds, boolean exportMode) {
        if (rawSql == null || rawSql.trim().isEmpty()) {
            throw new IllegalArgumentException("SQL statement must not be empty");
        }
        if (rawSql.contains("/*!")) {
            throw new IllegalArgumentException("MySQL conditional comments (/*! ... */) are forbidden in SQL Workbench");
        }
        String stripped = stripCommentsAndLiteralsForInspection(rawSql).trim();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("SQL statement must not contain only comments");
        }
        String trimmedRaw = rawSql.trim();
        while (trimmedRaw.endsWith(";")) {
            trimmedRaw = trimmedRaw.substring(0, trimmedRaw.length() - 1).trim();
        }
        if (trimmedRaw.isEmpty()) {
            throw new IllegalArgumentException("SQL statement must not be empty");
        }

        // Reject stacked multi-statements
        String strippedNoTrailingSemi = stripped;
        while (strippedNoTrailingSemi.endsWith(";")) {
            strippedNoTrailingSemi = strippedNoTrailingSemi.substring(0, strippedNoTrailingSemi.length() - 1).trim();
        }
        if (strippedNoTrailingSemi.indexOf(';') >= 0) {
            throw new IllegalArgumentException("Multi-statement SQL is not allowed in SQL Workbench");
        }

        String firstToken = extractFirstKeyword(strippedNoTrailingSemi);
        String upper = firstToken.toUpperCase(Locale.ROOT);
        boolean isReadOnly = READ_ONLY_KEYWORDS.contains(upper);
        String upperStripped = strippedNoTrailingSemi.toUpperCase(Locale.ROOT);
        if ("WITH".equals(upper) || "EXPLAIN".equals(upper)) {
            if (WRITE_VERBS.matcher(upperStripped).find()) {
                isReadOnly = false;
            }
        }

        if ("DROP".equals(upper) || "TRUNCATE".equals(upper) || upperStripped.matches("(?s).*\\b(DROP|TRUNCATE)\\b.*")) {
            throw new IllegalArgumentException("High-risk DDL (DROP/TRUNCATE) is blocked in SQL Workbench");
        }

        if (exportMode && !isReadOnly) {
            throw new IllegalArgumentException("Export only supports read-only queries (SELECT/WITH/SHOW/EXPLAIN)");
        }

        if (!isReadOnly && !allowWrite) {
            throw new IllegalArgumentException("Write statement (" + upper
                    + ") requires explicit allowWrite=true confirmation");
        }

        if ("DELETE".equals(upper) || "UPDATE".equals(upper)
                || ("WITH".equals(upper) && upperStripped.matches("(?s).*\\b(DELETE|UPDATE)\\b.*"))) {
            if (!HAS_WHERE.matcher(strippedNoTrailingSemi).find()) {
                throw new IllegalArgumentException(upper + " without WHERE clause is strictly forbidden");
            }
            if (TRIVIAL_WHERE.matcher(strippedNoTrailingSemi).find()) {
                throw new IllegalArgumentException(upper + " with tautological WHERE clause is strictly forbidden");
            }
        }

        int cap = exportMode ? EXPORT_MAX_ROWS : HARD_MAX_ROWS;
        int defRows = exportMode ? EXPORT_MAX_ROWS : DEFAULT_MAX_ROWS;
        int maxRows = requestedMaxRows == null || requestedMaxRows <= 0
                ? defRows
                : Math.min(requestedMaxRows, cap);
        int timeout = requestedTimeoutSeconds == null || requestedTimeoutSeconds <= 0
                ? DEFAULT_TIMEOUT_SECONDS
                : Math.min(requestedTimeoutSeconds, HARD_TIMEOUT_SECONDS);

        return new GuardDecision(trimmedRaw, upper, isReadOnly, maxRows, timeout);
    }

    private static String extractFirstKeyword(String sql) {
        int i = 0;
        while (i < sql.length() && (Character.isWhitespace(sql.charAt(i)) || sql.charAt(i) == '(')) {
            i++;
        }
        int start = i;
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            i++;
        }
        return start < i ? sql.substring(start, i) : "OTHER";
    }

    /**
     * Strips line comments (--), block comments, and replaces string literal bodies with spaces
     * so keyword/semicolon detection cannot be fooled by strings or comments.
     */
    static String stripCommentsAndLiteralsForInspection(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n') i++;
                out.append(' ');
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(n, i + 2);
                out.append(' ');
            } else if (c == '\'' || c == '"') {
                char quote = c;
                out.append(quote);
                i++;
                while (i < n) {
                    char q = sql.charAt(i);
                    if (q == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (q == quote) {
                        if (i + 1 < n && sql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(quote);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
