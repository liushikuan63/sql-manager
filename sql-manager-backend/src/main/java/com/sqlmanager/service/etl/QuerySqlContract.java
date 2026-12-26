package com.sqlmanager.service.etl;

import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.HexValue;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Concat;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesisFromItem;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectBody;
import net.sf.jsqlparser.statement.select.SelectExpressionItem;
import net.sf.jsqlparser.statement.select.SubJoin;
import net.sf.jsqlparser.statement.select.SubSelect;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Fail-closed v1 SQL subset: one SELECT/WITH, standard joins/CTEs, bounded scalar expressions. */
public final class QuerySqlContract {
    private QuerySqlContract() { }

    /**
     * Checks the same SQL subset as publication. Workbench drafts carry neither parameter
     * declarations nor a session namespace. Return whether the SQL needs the latter.
     */
    public static boolean workbenchQueryUsesDefaultNamespace(String sql) {
        Expressions expressions = new Expressions();
        Validated validated = validate(sql, expressions);
        if (!validated.parameterNames.isEmpty()) throw invalid();
        return expressions.usesDefaultNamespace;
    }

    static Validated validate(String sql) {
        return validate(sql, new Expressions());
    }

    private static Validated validate(String sql, Expressions expressions) {
        if (sql == null || sql.trim().isEmpty() || sql.length() > 16_384) throw invalid();
        // Reject dialect-specific escapes, executable comments, hints and multi-statement syntax
        // before parsing. The JDBC driver must see exactly the same tokens as the policy parser.
        if (sql.indexOf('\\') >= 0 || sql.indexOf('$') >= 0 || sql.indexOf(';') >= 0 || sql.indexOf('#') >= 0
                || sql.contains("/*") || sql.contains("--") || sql.contains("::") || sql.contains(":=")
                || sql.indexOf('[') >= 0 || sql.indexOf(']') >= 0 || sql.indexOf('@') >= 0) throw invalid();
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char token = sql.charAt(i);
            if (token == '(' && ++depth > 32) throw invalid();
            if (token == ')' && --depth < 0) throw invalid();
            if (Character.isISOControl(token) && token != '\r' && token != '\n' && token != '\t') throw invalid();
        }
        if (depth != 0) throw invalid();
        final Statements statements;
        try { statements = CCJSqlParserUtil.parseStatements(sql); }
        catch (Exception rejected) { throw invalid(); }
        if (statements == null || statements.getStatements() == null || statements.getStatements().size() != 1) throw invalid();
        Statement statement = statements.getStatements().get(0);
        if (!(statement instanceof Select)) throw invalid();
        Select select = (Select) statement;
        int[] nodes = {0};
        Set<String> ctes = validateWith(select.getWithItemsList(), expressions, nodes, 0, Collections.emptySet());
        validateBody(select.getSelectBody(), expressions, nodes, 0, ctes);
        List<String> lexicalNames = placeholders(sql);
        Map<String, Integer> lexical = counts(lexicalNames);
        Map<String, Integer> ast = counts(expressions.names);
        if (!lexical.equals(ast)) throw invalid();
        return new Validated(sql.trim(), rewrite(sql), lexicalNames, Collections.unmodifiableSet(lexical.keySet()));
    }

    private static Set<String> validateWith(List<WithItem> items, Expressions expressions, int[] nodes, int depth, Set<String> outerCtes) {
        if (items == null) return outerCtes;
        if (items.size() > 64) throw invalid();
        Set<String> visible = new HashSet<>(outerCtes);
        for (WithItem item : items) {
            visitNode(nodes, depth);
            if (item == null || item.isRecursive() || item.isUseValues() || item.getItemsList() != null
                    || item.getWithItemList() != null || item.getSubSelect() == null) throw invalid();
            SubSelect query = item.getSubSelect();
            if (query.getPivot() != null || query.getUnPivot() != null) throw invalid();
            Set<String> inner = validateWith(query.getWithItemsList(), expressions, nodes, depth + 1, visible);
            validateBody(query.getSelectBody(), expressions, nodes, depth + 1, inner);
            // Keep exact spelling: a quoted "X" CTE need not shadow an unquoted physical x.
            if (!unquoteIdentifier(item.getName()).isEmpty()) visible.add(item.getName());
        }
        return visible;
    }

    private static void validateBody(SelectBody body, Expressions expressions, int[] nodes, int depth, Set<String> visibleCtes) {
        visitNode(nodes, depth);
        if (!(body instanceof PlainSelect)) throw invalid();
        PlainSelect plain = (PlainSelect) body;
        if (plain.getIntoTables() != null && !plain.getIntoTables().isEmpty()) throw invalid();
        if (plain.isForUpdate() || plain.getForUpdateTable() != null || plain.getWait() != null || plain.isNoWait()
                || plain.getWithIsolation() != null || plain.getOracleHierarchical() != null || plain.isOracleSiblings()
                || plain.getOracleHint() != null || plain.getForXmlPath() != null || plain.getKsqlWindow() != null
                || plain.isEmitChanges() || plain.getOptimizeFor() != null || plain.getTop() != null
                || plain.getSkip() != null || plain.getFirst() != null || plain.getLimit() != null
                || plain.getOffset() != null || plain.getFetch() != null || plain.getMySqlHintStraightJoin()
                || plain.getMySqlSqlCacheFlag() != null || plain.getMySqlSqlCalcFoundRows()) throw invalid();
        if (plain.getFromItem() == null || plain.getSelectItems() == null || plain.getSelectItems().isEmpty()
                || plain.getSelectItems().size() > 256) throw invalid();
        validateFrom(plain.getFromItem(), expressions, nodes, depth + 1, visibleCtes);
        if (plain.getJoins() != null) {
            if (plain.getJoins().size() > 64) throw invalid();
            for (Join join : plain.getJoins()) {
                visitNode(nodes, depth + 1);
                if (join == null || join.isApply() || join.isStraight() || join.isSemi() || join.isNatural()
                        || join.isWindowJoin() || join.getJoinWindow() != null || join.getRightItem() == null) throw invalid();
                int types = (join.isInner() ? 1 : 0) + (join.isLeft() ? 1 : 0) + (join.isRight() ? 1 : 0)
                        + (join.isFull() ? 1 : 0) + (join.isCross() ? 1 : 0);
                if (types > 1) throw invalid();
                validateFrom(join.getRightItem(), expressions, nodes, depth + 1, visibleCtes);
                if (join.getOnExpressions() != null) {
                    for (Expression expression : join.getOnExpressions()) visit(expression, expressions, nodes, depth + 1);
                }
            }
        }
        for (Object selected : plain.getSelectItems()) {
            visitNode(nodes, depth + 1);
            if (selected instanceof SelectExpressionItem) {
                visit(((SelectExpressionItem) selected).getExpression(), expressions, nodes, depth + 1);
            } else if (!(selected instanceof AllColumns) && !(selected instanceof AllTableColumns)) throw invalid();
        }
        if (plain.getWhere() != null) visit(plain.getWhere(), expressions, nodes, depth + 1);
        if (plain.getHaving() != null) visit(plain.getHaving(), expressions, nodes, depth + 1);
        if (plain.getGroupBy() != null) {
            if (plain.getGroupBy().getGroupingSets() != null && !plain.getGroupBy().getGroupingSets().isEmpty()) throw invalid();
            if (plain.getGroupBy().getGroupByExpressions() != null) {
                for (Expression expression : plain.getGroupBy().getGroupByExpressions()) visit(expression, expressions, nodes, depth + 1);
            }
        }
        if (plain.getOrderByElements() != null) {
            for (OrderByElement order : plain.getOrderByElements()) visit(order.getExpression(), expressions, nodes, depth + 1);
        }
        if (plain.getDistinct() != null) {
            if (plain.getDistinct().isUseUnique()) throw invalid();
            if (plain.getDistinct().getOnSelectItems() != null) {
                for (Object selected : plain.getDistinct().getOnSelectItems()) {
                    if (!(selected instanceof SelectExpressionItem)) throw invalid();
                    visit(((SelectExpressionItem) selected).getExpression(), expressions, nodes, depth + 1);
                }
            }
        }
    }

    private static final Set<String> FORBIDDEN_SYSTEM_SCHEMAS = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "pg_catalog", "information_schema", "performance_schema", "mysql", "sys", "pg_toast", "pg_temp")));

    private static String unquoteIdentifier(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).replace("\"\"", "\"");
        } else if (s.length() >= 2 && s.startsWith("`") && s.endsWith("`")) {
            s = s.substring(1, s.length() - 1).replace("``", "`");
        }
        return s.toLowerCase(Locale.ROOT);
    }

    private static void validateFrom(FromItem item, Expressions expressions, int[] nodes, int depth, Set<String> visibleCtes) {
        visitNode(nodes, depth);
        if (item instanceof Table) {
            Table table = (Table) item;
            if (table.getPivot() != null || table.getUnPivot() != null || table.getIndexHint() != null
                    || table.getSqlServerHints() != null) throw invalid();
            if (table.getDatabase() != null && table.getDatabase().getDatabaseName() != null
                    && !table.getDatabase().getDatabaseName().trim().isEmpty()) {
                throw invalid();
            }
            String schema = unquoteIdentifier(table.getSchemaName());
            if (!schema.isEmpty() && (FORBIDDEN_SYSTEM_SCHEMAS.contains(schema) || schema.startsWith("pg_temp"))) {
                throw invalid();
            }
            String name = unquoteIdentifier(table.getName());
            if (schema.isEmpty() && !visibleCtes.contains(table.getName())) {
                expressions.usesDefaultNamespace = true;
                if (name.startsWith("pg_") && visibleCtes.stream().noneMatch(cte -> unquoteIdentifier(cte).equals(name))) {
                    throw invalid();
                }
            }
            return;
        }
        if (item instanceof SubSelect) {
            SubSelect sub = (SubSelect) item;
            if (sub.getPivot() != null || sub.getUnPivot() != null) throw invalid();
            Set<String> inner = validateWith(sub.getWithItemsList(), expressions, nodes, depth + 1, visibleCtes);
            validateBody(sub.getSelectBody(), expressions, nodes, depth + 1, inner);
            return;
        }
        if (item instanceof SubJoin) {
            SubJoin subJoin = (SubJoin) item;
            if (subJoin.getPivot() != null || subJoin.getUnPivot() != null || subJoin.getLeft() == null
                    || subJoin.getJoinList() == null || subJoin.getJoinList().isEmpty()) throw invalid();
            validateFrom(subJoin.getLeft(), expressions, nodes, depth + 1, visibleCtes);
            for (Join join : subJoin.getJoinList()) {
                if (join == null || join.isApply() || join.isStraight() || join.isSemi() || join.isNatural()
                        || join.isWindowJoin() || join.getJoinWindow() != null || join.getRightItem() == null) throw invalid();
                int types = (join.isInner() ? 1 : 0) + (join.isLeft() ? 1 : 0) + (join.isRight() ? 1 : 0)
                        + (join.isFull() ? 1 : 0) + (join.isCross() ? 1 : 0);
                if (types > 1) throw invalid();
                validateFrom(join.getRightItem(), expressions, nodes, depth + 1, visibleCtes);
                if (join.getOnExpressions() != null) {
                    for (Expression expression : join.getOnExpressions()) visit(expression, expressions, nodes, depth + 1);
                }
            }
            return;
        }
        if (item instanceof ParenthesisFromItem) {
            ParenthesisFromItem parenthesized = (ParenthesisFromItem) item;
            if (parenthesized.getPivot() != null || parenthesized.getUnPivot() != null || parenthesized.getFromItem() == null) throw invalid();
            validateFrom(parenthesized.getFromItem(), expressions, nodes, depth + 1, visibleCtes);
            return;
        }
        throw invalid();
    }

    private static void visit(Expression expression, Expressions visitor, int[] nodes, int depth) {
        visitNode(nodes, depth);
        if (expression == null) throw invalid();
        expression.accept(visitor);
    }

    private static void visitNode(int[] nodes, int depth) {
        if (++nodes[0] > 2048 || depth > 32) throw invalid();
    }

    private static List<String> placeholders(String sql) {
        List<String> names = new ArrayList<>();
        int state = 0; // normal, single quote, double quote, backtick, bracket, line comment, block comment
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (state == 1 || state == 2 || state == 3 || state == 4) {
                char end = state == 1 ? '\'' : state == 2 ? '"' : state == 3 ? '`' : ']';
                if (c == end && next == end) { i++; continue; }
                if (c == end) state = 0;
                else if (c == '\\' && state != 4 && i + 1 < sql.length()) i++;
                continue;
            }
            if (state == 5) { if (c == '\n' || c == '\r') state = 0; continue; }
            if (state == 6) { if (c == '*' && next == '/') { state = 0; i++; } continue; }
            if (c == '\'' ) { state = 1; continue; }
            if (c == '"') { state = 2; continue; }
            if (c == '`') { state = 3; continue; }
            if (c == '[') { state = 4; continue; }
            if (c == '-' && next == '-') { state = 5; i++; continue; }
            if (c == '/' && next == '*') { state = 6; i++; continue; }
            if (c == '#' ) { state = 5; continue; }
            if (c == '?') throw invalid();
            if (c == ':' && next != ':' && next != '=' && isNameStart(next)) {
                int end = i + 2;
                while (end < sql.length() && isNamePart(sql.charAt(end))) end++;
                names.add(sql.substring(i + 1, end));
                i = end - 1;
            }
        }
        if (state == 1 || state == 2 || state == 3 || state == 4 || state == 6) throw invalid();
        return names;
    }

    private static String rewrite(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int state = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (state == 1 || state == 2 || state == 3 || state == 4) {
                char end = state == 1 ? '\'' : state == 2 ? '"' : state == 3 ? '`' : ']';
                out.append(c);
                if (c == end && next == end) { out.append(next); i++; continue; }
                if (c == end) state = 0;
                else if (c == '\\' && state != 4 && i + 1 < sql.length()) out.append(sql.charAt(++i));
                continue;
            }
            if (state == 5) { out.append(c); if (c == '\n' || c == '\r') state = 0; continue; }
            if (state == 6) { out.append(c); if (c == '*' && next == '/') { out.append(next); i++; state = 0; } continue; }
            if (c == '\'') state = 1;
            else if (c == '"') state = 2;
            else if (c == '`') state = 3;
            else if (c == '[') state = 4;
            else if (c == '-' && next == '-') { state = 5; out.append(c).append(next); i++; continue; }
            else if (c == '/' && next == '*') { state = 6; out.append(c).append(next); i++; continue; }
            else if (c == '#') state = 5;
            if (c == ':' && next != ':' && next != '=' && isNameStart(next)) {
                int end = i + 2;
                while (end < sql.length() && isNamePart(sql.charAt(end))) end++;
                out.append('?');
                i = end - 1;
            } else out.append(c);
        }
        return out.toString().trim();
    }

    private static boolean isNameStart(char c) { return c == '_' || Character.isLetter(c); }
    private static boolean isNamePart(char c) { return c == '_' || Character.isLetterOrDigit(c); }

    private static Map<String, Integer> counts(List<String> values) {
        Map<String, Integer> result = new HashMap<>();
        for (String value : values) result.merge(value, 1, Integer::sum);
        return result;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("ETL_QUERY_SQL_REJECTED"); }

    static final class Validated {
        final String normalizedSql;
        final String jdbcSql;
        final List<String> parameterOrder;
        final Set<String> parameterNames;
        Validated(String normalizedSql, String jdbcSql, List<String> parameterOrder, Set<String> parameterNames) {
            this.normalizedSql = normalizedSql;
            this.jdbcSql = jdbcSql;
            this.parameterOrder = Collections.unmodifiableList(new ArrayList<String>(parameterOrder));
            this.parameterNames = Collections.unmodifiableSet(new HashSet<String>(parameterNames));
        }
    }

    private static final class Expressions extends ExpressionVisitorAdapter {
        private static final Set<String> FUNCTIONS = Collections.unmodifiableSet(new HashSet<String>(java.util.Arrays.asList(
                "abs", "avg", "coalesce", "count", "greatest", "least", "length", "lower", "max", "min",
                "nullif", "round", "sum", "trim", "upper")));

        final List<String> names = new ArrayList<>();
        boolean usesDefaultNamespace;
        private void reject() { throw invalid(); }
        @Override public void visit(JdbcNamedParameter value) {
            String name = value.getName();
            if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) reject();
            names.add(name);
        }
        @Override public void visit(JdbcParameter value) { reject(); }
        @Override public void visit(Function value) {
            String name = value.getName() == null ? "" : value.getName().toLowerCase(Locale.ROOT);
            if (!FUNCTIONS.contains(name) || value.getNamedParameters() != null || value.getAttribute() != null
                    || value.getKeep() != null || value.isIgnoreNulls() || value.isEscaped()) reject();
            super.visit(value);
        }
        @Override public void visit(NullValue value) { super.visit(value); }
        @Override public void visit(DoubleValue value) { super.visit(value); }
        @Override public void visit(LongValue value) { super.visit(value); }
        @Override public void visit(HexValue value) { super.visit(value); }
        @Override public void visit(DateValue value) { super.visit(value); }
        @Override public void visit(TimeValue value) { super.visit(value); }
        @Override public void visit(TimestampValue value) { super.visit(value); }
        @Override public void visit(StringValue value) { super.visit(value); }
        @Override public void visit(Column value) {
            if (value.getTable() == null && "current_schema".equalsIgnoreCase(value.getColumnName())) {
                usesDefaultNamespace = true;
            }
            super.visit(value);
        }
        @Override public void visit(Parenthesis value) { super.visit(value); }
        @Override public void visit(SignedExpression value) { super.visit(value); }
        @Override public void visit(Addition value) { super.visit(value); }
        @Override public void visit(Division value) { super.visit(value); }
        @Override public void visit(Multiplication value) { super.visit(value); }
        @Override public void visit(Subtraction value) { super.visit(value); }
        @Override public void visit(Modulo value) { super.visit(value); }
        @Override public void visit(Concat value) { super.visit(value); }
        @Override public void visit(AndExpression value) { super.visit(value); }
        @Override public void visit(OrExpression value) { super.visit(value); }
        @Override public void visit(Between value) { super.visit(value); }
        @Override public void visit(EqualsTo value) { super.visit(value); }
        @Override public void visit(GreaterThan value) { super.visit(value); }
        @Override public void visit(GreaterThanEquals value) { super.visit(value); }
        @Override public void visit(InExpression value) { super.visit(value); }
        @Override public void visit(IsNullExpression value) { super.visit(value); }
        @Override public void visit(LikeExpression value) { super.visit(value); }
        @Override public void visit(MinorThan value) { super.visit(value); }
        @Override public void visit(MinorThanEquals value) { super.visit(value); }
        @Override public void visit(NotEqualsTo value) { super.visit(value); }
        @Override public void visit(CaseExpression value) { super.visit(value); }
        @Override public void visit(WhenClause value) { super.visit(value); }
        @Override public void visit(net.sf.jsqlparser.expression.NotExpression value) { super.visit(value); }

        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.BitwiseRightShift value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.BitwiseLeftShift value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.IntegerDivision value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.conditional.XorExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.FullTextSearch value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.ExistsExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.AnyComparisonExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.Matches value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.BitwiseAnd value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.BitwiseOr value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.arithmetic.BitwiseXor value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.CastExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.TryCastExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.AnalyticExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.ExtractExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.IntervalExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.OracleHierarchicalExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.RegExpMatchOperator value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.JsonExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.JsonOperator value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.RegExpMySQLOperator value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.UserVariable value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.NumericBind value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.KeepExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.MySQLGroupConcat value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.ValueListExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.RowConstructor value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.RowGetExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.OracleHint value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.TimeKeyExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.DateTimeLiteralExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.NextValExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.CollateExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.SimilarToExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.ArrayExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.ArrayConstructor value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.VariableAssignment value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.XMLSerializeExpr value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.TimezoneExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.JsonAggregateFunction value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.JsonFunction value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.ConnectByRootOperator value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.OracleNamedFunctionParameter value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.IsDistinctExpression value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.operators.relational.GeometryDistance value) { reject(); }
        @Override public void visit(SubSelect value) { reject(); }
        @Override public void visit(AllColumns value) { reject(); }
        @Override public void visit(AllTableColumns value) { reject(); }
        @Override public void visit(net.sf.jsqlparser.expression.AllValue value) { reject(); }
    }
}
