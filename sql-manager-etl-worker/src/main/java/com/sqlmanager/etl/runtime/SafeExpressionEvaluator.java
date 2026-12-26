package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.core.TypedRecord;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java, sandboxed recursive-descent expression parser and evaluator for ETL EXPRESSION operators.
 * Zero reflection, zero ScriptEngine, bounded AST depth (<= 16) and node count (<= 64).
 */
public final class SafeExpressionEvaluator {
    public static final int MAX_EXPRESSION_LENGTH = 1024;
    public static final int MAX_DEPTH = 16;
    public static final int MAX_NODES = 64;

    private final Node root;

    private SafeExpressionEvaluator(Node root) {
        this.root = root;
    }

    public static SafeExpressionEvaluator compile(String expression) {
        return compile(expression, MathContext.DECIMAL128);
    }

    static SafeExpressionEvaluator compile(String expression, MathContext repeatingDivision) {
        if (expression == null || expression.isBlank() || expression.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException("EXPRESSION_INVALID");
        }
        List<Token> tokens = tokenize(expression);
        Parser parser = new Parser(tokens, repeatingDivision);
        Node ast = parser.parseExpression(0);
        if (!parser.isAtEnd()) {
            throw new IllegalArgumentException("EXPRESSION_SYNTAX_ERROR");
        }
        return new SafeExpressionEvaluator(ast);
    }

    public Object evaluate(TypedRecord record) {
        return root.eval(record);
    }

    // ---------------------------------------------------------------- Tokenizer

    private enum TokenType {
        NUMBER, STRING, IDENT,
        TRUE, FALSE, NULL,
        PLUS, MINUS, STAR, SLASH, PERCENT,
        EQ, NEQ, GT, GTE, LT, LTE,
        AND, OR, NOT,
        QUESTION, COLON, LPAREN, RPAREN, COMMA,
        EOF
    }

    private record Token(TokenType type, String text) { }

    private static List<Token> tokenize(String s) {
        List<Token> tokens = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '\'' || c == '"') {
                char quote = c;
                StringBuilder sb = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < n) {
                    char ch = s.charAt(i++);
                    if (ch == '\\' && i < n) {
                        char next = s.charAt(i++);
                        switch (next) {
                            case 'n' -> sb.append('\n');
                            case 't' -> sb.append('\t');
                            case '\\' -> sb.append('\\');
                            case '\'' -> sb.append('\'');
                            case '"' -> sb.append('"');
                            default -> sb.append(next);
                        }
                    } else if (ch == quote) {
                        closed = true;
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (!closed) throw new IllegalArgumentException("EXPRESSION_UNTERMINATED_STRING");
                tokens.add(new Token(TokenType.STRING, sb.toString()));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                boolean dot = false;
                while (i < n) {
                    char ch = s.charAt(i);
                    if (Character.isDigit(ch)) { i++; }
                    else if (ch == '.' && !dot) { dot = true; i++; }
                    else break;
                }
                tokens.add(new Token(TokenType.NUMBER, s.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                String word = s.substring(start, i);
                String upper = word.toUpperCase(Locale.ROOT);
                switch (upper) {
                    case "TRUE" -> tokens.add(new Token(TokenType.TRUE, word));
                    case "FALSE" -> tokens.add(new Token(TokenType.FALSE, word));
                    case "NULL" -> tokens.add(new Token(TokenType.NULL, word));
                    case "AND" -> tokens.add(new Token(TokenType.AND, word));
                    case "OR" -> tokens.add(new Token(TokenType.OR, word));
                    case "NOT" -> tokens.add(new Token(TokenType.NOT, word));
                    default -> tokens.add(new Token(TokenType.IDENT, word));
                }
                continue;
            }
            char next = i + 1 < n ? s.charAt(i + 1) : '\0';
            if (c == '=' && next == '=') { tokens.add(new Token(TokenType.EQ, "==")); i += 2; continue; }
            if (c == '!' && next == '=') { tokens.add(new Token(TokenType.NEQ, "!=")); i += 2; continue; }
            if (c == '<' && next == '>') { tokens.add(new Token(TokenType.NEQ, "<>")); i += 2; continue; }
            if (c == '>' && next == '=') { tokens.add(new Token(TokenType.GTE, ">=")); i += 2; continue; }
            if (c == '<' && next == '=') { tokens.add(new Token(TokenType.LTE, "<=")); i += 2; continue; }
            if (c == '&' && next == '&') { tokens.add(new Token(TokenType.AND, "&&")); i += 2; continue; }
            if (c == '|' && next == '|') { tokens.add(new Token(TokenType.OR, "||")); i += 2; continue; }
            switch (c) {
                case '+' -> tokens.add(new Token(TokenType.PLUS, "+"));
                case '-' -> tokens.add(new Token(TokenType.MINUS, "-"));
                case '*' -> tokens.add(new Token(TokenType.STAR, "*"));
                case '/' -> tokens.add(new Token(TokenType.SLASH, "/"));
                case '%' -> tokens.add(new Token(TokenType.PERCENT, "%"));
                case '>' -> tokens.add(new Token(TokenType.GT, ">"));
                case '<' -> tokens.add(new Token(TokenType.LT, "<"));
                case '!' -> tokens.add(new Token(TokenType.NOT, "!"));
                case '?' -> tokens.add(new Token(TokenType.QUESTION, "?"));
                case ':' -> tokens.add(new Token(TokenType.COLON, ":"));
                case '(' -> tokens.add(new Token(TokenType.LPAREN, "("));
                case ')' -> tokens.add(new Token(TokenType.RPAREN, ")"));
                case ',' -> tokens.add(new Token(TokenType.COMMA, ","));
                default -> throw new IllegalArgumentException("EXPRESSION_ILLEGAL_CHAR");
            }
            i++;
        }
        tokens.add(new Token(TokenType.EOF, ""));
        return tokens;
    }

    // ---------------------------------------------------------------- Parser

    private static final class Parser {
        private final List<Token> tokens;
        private final MathContext repeatingDivision;
        private int pos;
        private int nodeCount;

        Parser(List<Token> tokens, MathContext repeatingDivision) {
            this.tokens = tokens;
            this.repeatingDivision = repeatingDivision;
        }

        boolean isAtEnd() { return peek().type == TokenType.EOF; }
        Token peek() { return tokens.get(pos); }
        Token advance() { return tokens.get(pos++); }
        boolean match(TokenType type) {
            if (peek().type == type) { pos++; return true; }
            return false;
        }
        void expect(TokenType type) {
            if (!match(type)) throw new IllegalArgumentException("EXPRESSION_EXPECTED_" + type);
        }
        private <T extends Node> T count(T node, int depth) {
            if (depth > MAX_DEPTH || ++nodeCount > MAX_NODES) {
                throw new IllegalArgumentException("EXPRESSION_COMPLEXITY_EXCEEDED");
            }
            return node;
        }

        Node parseExpression(int depth) { return parseTernary(depth); }

        private Node parseTernary(int depth) {
            Node cond = parseOr(depth);
            if (match(TokenType.QUESTION)) {
                Node thenBranch = parseExpression(depth + 1);
                expect(TokenType.COLON);
                Node elseBranch = parseExpression(depth + 1);
                return count(r -> toBool(cond.eval(r)) ? thenBranch.eval(r) : elseBranch.eval(r), depth);
            }
            return cond;
        }

        private Node parseOr(int depth) {
            Node left = parseAnd(depth);
            while (match(TokenType.OR)) {
                Node l = left;
                Node r = parseAnd(depth + 1);
                left = count(rec -> toBool(l.eval(rec)) || toBool(r.eval(rec)), depth);
            }
            return left;
        }

        private Node parseAnd(int depth) {
            Node left = parseEquality(depth);
            while (match(TokenType.AND)) {
                Node l = left;
                Node r = parseEquality(depth + 1);
                left = count(rec -> toBool(l.eval(rec)) && toBool(r.eval(rec)), depth);
            }
            return left;
        }

        private Node parseEquality(int depth) {
            Node left = parseComparison(depth);
            while (peek().type == TokenType.EQ || peek().type == TokenType.NEQ) {
                TokenType op = advance().type;
                Node l = left;
                Node r = parseComparison(depth + 1);
                left = count(rec -> {
                    boolean eq = valuesEqual(l.eval(rec), r.eval(rec));
                    return op == TokenType.EQ ? eq : !eq;
                }, depth);
            }
            return left;
        }

        private Node parseComparison(int depth) {
            Node left = parseAdditive(depth);
            while (peek().type == TokenType.GT || peek().type == TokenType.GTE
                    || peek().type == TokenType.LT || peek().type == TokenType.LTE) {
                TokenType op = advance().type;
                Node l = left;
                Node r = parseAdditive(depth + 1);
                left = count(rec -> {
                    int cmp = compareValues(l.eval(rec), r.eval(rec));
                    return switch (op) {
                        case GT -> cmp > 0;
                        case GTE -> cmp >= 0;
                        case LT -> cmp < 0;
                        case LTE -> cmp <= 0;
                        default -> false;
                    };
                }, depth);
            }
            return left;
        }

        private Node parseAdditive(int depth) {
            Node left = parseMultiplicative(depth);
            while (peek().type == TokenType.PLUS || peek().type == TokenType.MINUS) {
                TokenType op = advance().type;
                Node l = left;
                Node r = parseMultiplicative(depth + 1);
                left = count(rec -> {
                    Object lv = l.eval(rec);
                    Object rv = r.eval(rec);
                    if (op == TokenType.PLUS && (lv instanceof String || rv instanceof String)) {
                        return (lv == null ? "" : lv.toString()) + (rv == null ? "" : rv.toString());
                    }
                    if (lv == null || rv == null) return null;
                    BigDecimal ld = toDecimal(lv), rd = toDecimal(rv);
                    return op == TokenType.PLUS ? ld.add(rd) : ld.subtract(rd);
                }, depth);
            }
            return left;
        }

        private Node parseMultiplicative(int depth) {
            Node left = parseUnary(depth);
            MathContext divisionContext = repeatingDivision;
            while (peek().type == TokenType.STAR || peek().type == TokenType.SLASH || peek().type == TokenType.PERCENT) {
                TokenType op = advance().type;
                Node l = left;
                Node r = parseUnary(depth + 1);
                left = count(rec -> {
                    Object lv = l.eval(rec);
                    Object rv = r.eval(rec);
                    if (lv == null || rv == null) return null;
                    BigDecimal ld = toDecimal(lv), rd = toDecimal(rv);
                    return switch (op) {
                        case STAR -> ld.multiply(rd);
                        case SLASH -> {
                            if (rd.signum() == 0) throw new ArithmeticException("DIVISION_BY_ZERO");
                            // Keep terminating quotients exact even when they exceed the fallback precision.
                            try {
                                yield ld.divide(rd);
                            } catch (ArithmeticException repeating) {
                                yield ld.divide(rd, divisionContext);
                            }
                        }
                        case PERCENT -> {
                            if (rd.signum() == 0) throw new ArithmeticException("DIVISION_BY_ZERO");
                            yield ld.remainder(rd);
                        }
                        default -> null;
                    };
                }, depth);
            }
            return left;
        }

        private Node parseUnary(int depth) {
            if (match(TokenType.NOT)) {
                Node operand = parseUnary(depth + 1);
                return count(rec -> !toBool(operand.eval(rec)), depth);
            }
            if (match(TokenType.MINUS)) {
                Node operand = parseUnary(depth + 1);
                return count(rec -> {
                    Object v = operand.eval(rec);
                    return v == null ? null : toDecimal(v).negate();
                }, depth);
            }
            return parsePrimary(depth);
        }

        private Node parsePrimary(int depth) {
            Token t = peek();
            switch (t.type) {
                case NUMBER -> {
                    advance();
                    BigDecimal val = new BigDecimal(t.text);
                    return count(rec -> val, depth);
                }
                case STRING -> {
                    advance();
                    String val = t.text;
                    return count(rec -> val, depth);
                }
                case TRUE -> { advance(); return count(rec -> Boolean.TRUE, depth); }
                case FALSE -> { advance(); return count(rec -> Boolean.FALSE, depth); }
                case NULL -> { advance(); return count(rec -> null, depth); }
                case LPAREN -> {
                    advance();
                    Node inner = parseExpression(depth + 1);
                    expect(TokenType.RPAREN);
                    return inner;
                }
                case IDENT -> {
                    advance();
                    if (match(TokenType.LPAREN)) {
                        List<Node> args = new ArrayList<>();
                        if (peek().type != TokenType.RPAREN) {
                            do {
                                args.add(parseExpression(depth + 1));
                            } while (match(TokenType.COMMA));
                        }
                        expect(TokenType.RPAREN);
                        return count(compileFunction(t.text.toUpperCase(Locale.ROOT), args), depth);
                    }
                    String field = t.text;
                    return count(rec -> {
                        int idx = rec.schema().indexOf(field);
                        return idx >= 0 ? rec.get(idx) : null;
                    }, depth);
                }
                default -> throw new IllegalArgumentException("EXPRESSION_UNEXPECTED_TOKEN");
            }
        }
    }

    private static Node compileFunction(String fn, List<Node> args) {
        return switch (fn) {
            case "COALESCE" -> rec -> {
                for (Node a : args) {
                    Object v = a.eval(rec);
                    if (v != null) return v;
                }
                return null;
            };
            case "IF" -> {
                if (args.size() != 3) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> toBool(args.get(0).eval(rec)) ? args.get(1).eval(rec) : args.get(2).eval(rec);
            }
            case "LOWER" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : v.toString().toLowerCase(Locale.ROOT); };
            }
            case "UPPER" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : v.toString().toUpperCase(Locale.ROOT); };
            }
            case "TRIM" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : v.toString().trim(); };
            }
            case "LEN", "LENGTH" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? 0L : (long) v.toString().length(); };
            }
            case "CONCAT" -> rec -> {
                StringBuilder sb = new StringBuilder();
                for (Node a : args) {
                    Object v = a.eval(rec);
                    if (v != null) sb.append(v);
                }
                return sb.toString();
            };
            case "SUBSTR", "SUBSTRING" -> {
                if (args.size() < 2 || args.size() > 3) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> {
                    Object v = args.get(0).eval(rec);
                    if (v == null) return null;
                    String str = v.toString();
                    int start = Math.max(0, toDecimal(args.get(1).eval(rec)).intValueExact());
                    if (start >= str.length()) return "";
                    if (args.size() == 2) return str.substring(start);
                    int len = Math.max(0, toDecimal(args.get(2).eval(rec)).intValueExact());
                    return str.substring(start, start + Math.min(str.length() - start, len));
                };
            }
            case "ABS" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : toDecimal(v).abs(); };
            }
            case "ROUND" -> {
                if (args.size() < 1 || args.size() > 2) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> {
                    Object v = args.get(0).eval(rec);
                    if (v == null) return null;
                    int scale = args.size() == 2 ? toDecimal(args.get(1).eval(rec)).intValueExact() : 0;
                    return toDecimal(v).setScale(scale, RoundingMode.HALF_UP);
                };
            }
            case "FLOOR" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : toDecimal(v).setScale(0, RoundingMode.FLOOR); };
            }
            case "CEIL" -> {
                if (args.size() != 1) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> { Object v = args.get(0).eval(rec); return v == null ? null : toDecimal(v).setScale(0, RoundingMode.CEILING); };
            }
            case "MIN" -> {
                if (args.isEmpty()) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> {
                    BigDecimal min = null;
                    for (Node a : args) {
                        Object v = a.eval(rec);
                        if (v != null) {
                            BigDecimal d = toDecimal(v);
                            if (min == null || d.compareTo(min) < 0) min = d;
                        }
                    }
                    return min;
                };
            }
            case "MAX" -> {
                if (args.isEmpty()) throw new IllegalArgumentException("EXPRESSION_ARITY");
                yield rec -> {
                    BigDecimal max = null;
                    for (Node a : args) {
                        Object v = a.eval(rec);
                        if (v != null) {
                            BigDecimal d = toDecimal(v);
                            if (max == null || d.compareTo(max) > 0) max = d;
                        }
                    }
                    return max;
                };
            }
            default -> throw new IllegalArgumentException("EXPRESSION_FUNCTION_NOT_ALLOWED: " + fn);
        };
    }

    @FunctionalInterface
    private interface Node {
        Object eval(TypedRecord record);
    }

    private static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return toDecimal(n).signum() != 0;
        return !v.toString().isEmpty() && !"false".equalsIgnoreCase(v.toString());
    }

    private static BigDecimal toDecimal(Object v) {
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Long l) return BigDecimal.valueOf(l);
        if (v instanceof Integer i) return BigDecimal.valueOf(i);
        if (v instanceof Double d) return BigDecimal.valueOf(d);
        if (v instanceof Number n) return new BigDecimal(n.toString());
        return new BigDecimal(v.toString().trim());
    }

    private static boolean valuesEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number && b instanceof Number) {
            return toDecimal(a).compareTo(toDecimal(b)) == 0;
        }
        return Objects.equals(a.toString(), b.toString());
    }

    private static int compareValues(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (a instanceof Number && b instanceof Number) {
            return toDecimal(a).compareTo(toDecimal(b));
        }
        return a.toString().compareTo(b.toString());
    }
}
