package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Closed predicate grammar, not a SQL sanitizer. No public raw SQL/token constructor exists.
 * comparison, IS [NOT] NULL, [NOT] IN, [NOT] BETWEEN, parentheses, AND, OR only.
 * All names resolve exactly against the supplied schema; every literal is a bind parameter.
 * Identifiers may use doubled double-quotes/backticks; strings use doubled single-quotes.
 */
public final class JdbcPredicate {
    private final RecordSchema schema;
    private final Expr expression;

    private JdbcPredicate(RecordSchema schema, Expr expression) { this.schema = schema; this.expression = expression; }

    public static JdbcPredicate parse(String text, RecordSchema schema) {
        if (schema == null || text == null || text.length() > 16_384) throw invalid();
        try {
            Parser parser = new Parser(text, schema);
            Expr expression = parser.token.kind == Kind.END ? new All() : parser.or(0);
            if (parser.token.kind != Kind.END) throw invalid();
            return new JdbcPredicate(schema, expression);
        } catch (RuntimeException e) {
            // Do not echo user text, column names, numeric values, or parser exception messages.
            throw invalid();
        }
    }

    public RecordSchema schema() { return schema; }

    Compiled compile(JdbcDialect dialect) {
        List<Parameter> parameters = new ArrayList<>();
        return new Compiled(expression.sql(dialect, parameters), List.copyOf(parameters));
    }

    /**
     * EXP-13A: append an append-only tuple bound. Identifiers resolve against the frozen schema and
     * every value stays a bind parameter; the row-value comparison is the only new grammar node.
     */
    public JdbcPredicate withTupleGreater(List<String> columns, List<String> typeTags, List<Object> values) {
        if (columns == null || typeTags == null || values == null || columns.isEmpty()
                || columns.size() != typeTags.size() || columns.size() != values.size()) throw invalid();
        List<FieldDefinition> selected = new ArrayList<>();
        for (String name : columns) {
            FieldDefinition found = null;
            for (FieldDefinition candidate : schema.fields()) {
                if (candidate.name().equals(name)) { found = candidate; break; }
            }
            if (found == null) throw invalid();
            selected.add(found);
        }
        return new JdbcPredicate(schema, new Logical(expression, "AND", new TupleGreater(selected, values, typeTags)));
    }

    record Parameter(FieldDefinition field, Object value) { }
    record Compiled(String sql, List<Parameter> parameters) { }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_PREDICATE"); }

    private interface Expr { String sql(JdbcDialect dialect, List<Parameter> parameters); }
    private record All() implements Expr {
        public String sql(JdbcDialect d, List<Parameter> p) { return "1=1"; }
    }
    private record Logical(Expr left, String operator, Expr right) implements Expr {
        public String sql(JdbcDialect d, List<Parameter> p) {
            return "(" + left.sql(d, p) + " " + operator + " " + right.sql(d, p) + ")";
        }
    }
    private record Test(FieldDefinition field, String operator, List<Object> values) implements Expr {
        public String sql(JdbcDialect d, List<Parameter> parameters) {
            String name = d.quoteIdentifier(field.name());
            for (Object value : values) parameters.add(new Parameter(field, value));
            return switch (operator) {
                case "IS NULL", "IS NOT NULL" -> name + " " + operator;
                case "IN", "NOT IN" -> name + " " + operator + " ("
                        + String.join(",", java.util.Collections.nCopies(values.size(), "?")) + ")";
                case "BETWEEN", "NOT BETWEEN" -> name + " " + operator + " ? AND ?";
                default -> name + " " + operator + " ?";
            };
        }
    }
    private record TupleGreater(List<FieldDefinition> fields, List<Object> values, List<String> typeTags) implements Expr {
        public String sql(JdbcDialect dialect, List<Parameter> parameters) {
            for (int index = 0; index < fields.size(); index++) {
                parameters.add(new Parameter(fields.get(index), values.get(index)));
            }
            return "(" + fields.stream().map(field -> dialect.quoteIdentifier(field.name()))
                    .collect(java.util.stream.Collectors.joining(",")) + ") > ("
                    + String.join(",", java.util.Collections.nCopies(values.size(), "?")) + ")";
        }
    }

    private enum Kind { WORD, IDENTIFIER, STRING, NUMBER, OPERATOR, LEFT, RIGHT, COMMA, END }
    private record Token(Kind kind, String value) { }

    private static final class Parser {
        private final String input;
        private final RecordSchema schema;
        private int position;
        private int tokenCount;
        private int parameterCount;
        private int expressionCount;
        private Token token;

        Parser(String input, RecordSchema schema) { this.input = input; this.schema = schema; next(); }
        private boolean keyword(String word) { return token.kind == Kind.WORD && token.value.equalsIgnoreCase(word); }
        private boolean take(String word) { if (!keyword(word)) return false; next(); return true; }
        private void require(String word) { if (!take(word)) throw invalid(); }
        private void require(Kind kind) { if (token.kind != kind) throw invalid(); next(); }

        Expr or(int depth) {
            Expr result = and(depth);
            while (take("OR")) result = new Logical(result, "OR", and(depth));
            return result;
        }
        Expr and(int depth) {
            Expr result = atom(depth);
            while (take("AND")) result = new Logical(result, "AND", atom(depth));
            return result;
        }
        Expr atom(int depth) {
            if (depth > 32 || ++expressionCount > 256) throw invalid();
            if (token.kind == Kind.LEFT) {
                next();
                Expr result = or(depth + 1);
                require(Kind.RIGHT);
                return result;
            }
            if (token.kind != Kind.WORD && token.kind != Kind.IDENTIFIER) throw invalid();
            FieldDefinition field = schema.field(token.value);
            next();
            if (take("IS")) {
                boolean not = take("NOT");
                require("NULL");
                return new Test(field, not ? "IS NOT NULL" : "IS NULL", List.of());
            }
            boolean not = take("NOT");
            if (take("IN")) {
                require(Kind.LEFT);
                List<Object> values = new ArrayList<>();
                values.add(value(field));
                while (token.kind == Kind.COMMA) { next(); values.add(value(field)); }
                require(Kind.RIGHT);
                return new Test(field, not ? "NOT IN" : "IN", List.copyOf(values));
            }
            if (take("BETWEEN")) {
                Object first = value(field);
                require("AND");
                return new Test(field, not ? "NOT BETWEEN" : "BETWEEN", List.of(first, value(field)));
            }
            if (not || token.kind != Kind.OPERATOR) throw invalid();
            String operator = token.value;
            next();
            return new Test(field, operator, List.of(value(field)));
        }

        private Object value(FieldDefinition field) {
            if (++parameterCount > 1000) throw invalid();
            Token literal = token;
            next();
            Object result = switch (field.type()) {
                case STRING -> { if (literal.kind != Kind.STRING) throw invalid(); yield literal.value; }
                case BOOLEAN -> {
                    if (literal.kind != Kind.WORD || !(literal.value.equalsIgnoreCase("TRUE")
                            || literal.value.equalsIgnoreCase("FALSE"))) throw invalid();
                    yield Boolean.valueOf(literal.value.toLowerCase(Locale.ROOT));
                }
                case INT64 -> { if (literal.kind != Kind.NUMBER) throw invalid(); yield new BigDecimal(literal.value).longValueExact(); }
                case DECIMAL -> { if (literal.kind != Kind.NUMBER) throw invalid(); yield new BigDecimal(literal.value); }
                case DATE -> { requireString(literal); yield LocalDate.parse(literal.value); }
                case TIME -> { requireString(literal); yield LocalTime.parse(literal.value); }
                case LOCAL_DATETIME -> { requireString(literal); yield LocalDateTime.parse(literal.value); }
                case INSTANT -> { requireString(literal); yield Instant.parse(literal.value); }
                case BINARY -> throw invalid();
            };
            new TypedRecord(new RecordSchema(List.of(field)), List.of(result));
            return result;
        }
        private static void requireString(Token token) { if (token.kind != Kind.STRING) throw invalid(); }

        private void next() {
            if (++tokenCount > 4096) throw invalid();
            while (position < input.length() && Character.isWhitespace(input.charAt(position))) position++;
            if (position == input.length()) { token = new Token(Kind.END, ""); return; }
            char c = input.charAt(position++);
            token = switch (c) {
                case '(' -> new Token(Kind.LEFT, "(");
                case ')' -> new Token(Kind.RIGHT, ")");
                case ',' -> new Token(Kind.COMMA, ",");
                case '\'', '"', '`' -> quoted(c);
                case '=', '<', '>', '!' -> operator(c);
                default -> {
                    int start = position - 1;
                    if (Character.isDigit(c) || c == '-' || c == '+') {
                        if ((c == '-' || c == '+') && (position == input.length()
                                || !Character.isDigit(input.charAt(position)))) throw invalid();
                        while (position < input.length() && Character.isDigit(input.charAt(position))) position++;
                        if (position < input.length() && input.charAt(position) == '.') {
                            position++;
                            int digits = position;
                            while (position < input.length() && Character.isDigit(input.charAt(position))) position++;
                            if (digits == position) throw invalid();
                        }
                        if (position - start > 1002) throw invalid();
                        yield new Token(Kind.NUMBER, input.substring(start, position));
                    }
                    if (!Character.isLetter(c) && c != '_') throw invalid();
                    while (position < input.length()) {
                        char v = input.charAt(position);
                        if (!Character.isLetterOrDigit(v) && v != '_') break;
                        position++;
                    }
                    yield new Token(Kind.WORD, input.substring(start, position));
                }
            };
        }
        private Token operator(char first) {
            String result = Character.toString(first);
            if (position < input.length()) {
                char second = input.charAt(position);
                if ((first == '<' && (second == '>' || second == '='))
                        || ((first == '>' || first == '!') && second == '=')) {
                    result += second; position++;
                }
            }
            if (result.equals("!")) throw invalid();
            return new Token(Kind.OPERATOR, result);
        }
        private Token quoted(char quote) {
            StringBuilder value = new StringBuilder();
            while (position < input.length()) {
                char c = input.charAt(position++);
                if (c == '\0') throw invalid();
                if (c == quote) {
                    if (position < input.length() && input.charAt(position) == quote) { position++; value.append(quote); }
                    else return new Token(quote == '\'' ? Kind.STRING : Kind.IDENTIFIER, value.toString());
                } else value.append(c);
            }
            throw invalid();
        }
    }
}
