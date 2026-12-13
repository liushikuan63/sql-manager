package com.sqlmanager.engine.validation;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.entity.MigrationTask;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates the persisted migration filter before reusing it on the SOURCE only. */
public final class ValidationQueryScope {
    private ValidationQueryScope() { }

    public static String sourcePredicate(MigrationTask task, String dbType) {
        return sourcePredicate(task.getWhereCondition(), task.getTimeField(),
                task.getTimeStart(), task.getTimeEnd(), dbType);
    }

    public static String sourcePredicate(String whereCondition, String timeField,
                                         String timeStart, String timeEnd, String dbType) {
        String where = trim(whereCondition);
        String type = dbType == null ? "" : dbType.toUpperCase(Locale.ROOT);
        if (!where.isEmpty()) {
            // Legacy ROWID reads omit WHERE, whereas the time cursor applies it.
            // The persisted task cannot prove which range was actually migrated.
            if ("ORACLE".equals(type) || "DAMENG".equals(type)) unsupported();
            new PredicateParser(where).parse();
        }
        String start = trim(timeStart);
        String end = trim(timeEnd);
        String field = trim(timeField);
        if (!start.isEmpty() || !end.isEmpty()) {
            if (!field.matches("[A-Za-z0-9_$]+")) unsupported();
            DateTimeFormatter format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
                    .withResolverStyle(ResolverStyle.STRICT);
            try {
                LocalDateTime from = start.isEmpty() ? null : LocalDateTime.parse(start, format);
                LocalDateTime to = end.isEmpty() ? null : LocalDateTime.parse(end, format);
                if (from != null && to != null && from.isAfter(to)) unsupported();
            } catch (java.time.DateTimeException ex) { unsupported(); }
        }
        String time = SqlDialectUtil.buildTimeRangeCondition(field, start, end, type);
        if (where.isEmpty()) return time;
        return "(" + where + ")" + (time.isEmpty() ? "" : " AND " + time);
    }

    public static String where(String predicate) {
        return predicate == null || predicate.trim().isEmpty() ? "" : " WHERE (" + predicate + ")";
    }

    public static String and(String predicate) {
        return predicate == null || predicate.trim().isEmpty() ? "" : " AND (" + predicate + ")";
    }

    private static String trim(String value) { return value == null ? "" : value.trim(); }
    private static void unsupported() { throw new ValidationScopeException("validation.unsupportedScope"); }

    /** A deliberately small expression grammar: columns, fixed literals, comparisons, AND/OR and parentheses.
     * Functions, subqueries, comments, statement separators and vendor operators are unsupported.
     * This is an allow-list parser, not keyword stripping or a general SQL interpreter. */
    private static final class PredicateParser {
        private static final Pattern TOKEN = Pattern.compile(
                "\\G\\s*([A-Za-z_][A-Za-z0-9_$]*|'(?:''|[^'])*'|[-+]?\\d+(?:\\.\\d+)?|<=|>=|<>|!=|[=<>(),])");
        private final List<String> tokens = new ArrayList<>();
        private int position;
        private int depth;

        PredicateParser(String text) {
            if (text.length() > 4096) unsupported();
            Matcher matcher = TOKEN.matcher(text);
            int end = 0;
            while (matcher.find()) {
                tokens.add(matcher.group(1)); end = matcher.end();
                if (tokens.size() > 512) unsupported();
            }
            if (end != text.length()) unsupported();
        }

        void parse() { expression(); if (position != tokens.size()) unsupported(); }
        void expression() { conjunction(); while (take("OR")) conjunction(); }
        void conjunction() { term(); while (take("AND")) term(); }
        void term() {
            if (++depth > 16) unsupported();
            if (take("(")) { expression(); require(")"); }
            else {
                String column = next();
                if (!column.matches("[A-Za-z_][A-Za-z0-9_$]*")
                        || column.matches("(?i)SELECT|FROM|WHERE|AND|OR|NOT|NULL|TRUE|FALSE|CURRENT_TIMESTAMP|CURRENT_DATE|CURRENT_TIME"
                        + "|CURRENT_USER|SESSION_USER|SYSTEM_USER|LOCALTIME|LOCALTIMESTAMP|USER|CURRENT_SCHEMA|CURRENT_CATALOG|DEFAULT|ROWNUM|ROWID")) unsupported();
                if (take("IS")) { take("NOT"); require("NULL"); }
                else if (take("IN")) {
                    require("("); literal(); int count = 1;
                    while (take(",")) { if (++count > 100) unsupported(); literal(); }
                    require(")");
                } else if (take("BETWEEN")) { literal(); require("AND"); literal(); }
                else { if (!next().matches("=|<>|!=|<=|>=|<|>")) unsupported(); literal(); }
            }
            depth--;
        }
        void literal() {
            String token = next();
            if (!(token.startsWith("'") || token.matches("[-+]?\\d+(?:\\.\\d+)?")
                    || token.matches("(?i)NULL|TRUE|FALSE"))) unsupported();
        }
        boolean take(String token) {
            if (position < tokens.size() && token.equalsIgnoreCase(tokens.get(position))) { position++; return true; }
            return false;
        }
        void require(String token) { if (!take(token)) unsupported(); }
        String next() { if (position >= tokens.size()) unsupported(); return tokens.get(position++); }
    }
}
