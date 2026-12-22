package com.sqlmanager.service.ai;

import com.sqlmanager.common.dialect.DatabaseDialectFamily;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import com.sqlmanager.service.workbench.SqlWorkbenchGuard;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectExpressionItem;
import net.sf.jsqlparser.statement.select.SelectItem;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static com.sqlmanager.service.ai.AiDraftService.invalid;

/** Narrower than manual workbench queries: a single plain SELECT with explicitly allowed expressions. */
final class AiDraftSql {
    private static final Pattern CHARACTERS = Pattern.compile("[a-zA-Z0-9_\\p{IsHan} \\r\\n\\t'`\"(),.*<>=!+/-]+");
    private static final Pattern FORBIDDEN = Pattern.compile("(?i)\\b(into|outfile|dumpfile|load|lock|for|update|delete|"
            + "insert|merge|create|alter|grant|revoke|call|exec|execute|copy|set|use|with|union|nextval|currval|"
            + "next|procedure|settings|format|returning|temporary|window|qualify|fetch|offset|top|hierarchy|script)\\b");
    private static final List<String> FUNCTIONS = Arrays.asList("COUNT", "SUM", "MIN", "MAX", "AVG", "ROUND",
            "COALESCE", "LOWER", "UPPER", "ABS", "LENGTH");
    private static final List<String> OPERATORS = Arrays.asList("=", "<>", "!=", "<", ">", "<=", ">=", "AND", "OR",
            "+", "-", "*", "/");

    private final DatabaseDialectFamily family;

    private AiDraftSql(DatabaseDialectFamily family) { this.family = family; }

    static String validate(String raw) {
        return validate(raw, null);
    }

    static String validate(String raw, String dialect) {
        if (!CHARACTERS.matcher(raw).matches() || FORBIDDEN.matcher(raw).find() || AiDraftService.sensitive(raw)
                || raw.contains("--") || raw.contains("/*") || raw.contains("//")) throw invalid();
        SqlWorkbenchGuard.GuardDecision decision = SqlWorkbenchGuard.validate(raw, false, null, null, false);
        if (!decision.readOnly || !"SELECT".equals(decision.statementType)) throw invalid();
        String sql = decision.normalizedSql;
        int depth = 0;
        int operators = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '(' && ++depth > 8 || c == ')' && --depth < 0) throw invalid();
            if ("+-*/=<>,".indexOf(c) >= 0 && ++operators > 128) throw invalid();
        }
        if (depth != 0) throw invalid();
        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(sql);
        } catch (Exception rejected) {
            throw invalid();
        }
        if (!(statement instanceof Select)) throw invalid();
        Select select = (Select) statement;
        if (select.getWithItemsList() != null || !(select.getSelectBody() instanceof PlainSelect)) throw invalid();
        PlainSelect query = (PlainSelect) select.getSelectBody();
        DatabaseDialectFamily family = dialect == null ? null : DatabaseProductRegistry.familyOf(dialect);
        new AiDraftSql(family).validateSelect(query);
        // Dialect is checked locally even when the user declined to share context with the model.
        if (dialect != null) {
            boolean mysql = family == DatabaseDialectFamily.MYSQL;
            if (query.getLimit() != null && !mysql && family != DatabaseDialectFamily.POSTGRESQL) throw invalid();
            if (mysql ? sql.indexOf('"') >= 0 : sql.indexOf('`') >= 0) throw invalid();
        }
        return sql;
    }

    private void validateSelect(PlainSelect s) {
        if (s.getIntoTables() != null || s.isForUpdate() || s.getForUpdateTable() != null || s.isNoWait()
                || s.getWait() != null || s.getWithIsolation() != null || s.getOracleHierarchical() != null
                || s.getOracleHint() != null || s.isOracleSiblings() || s.getForXmlPath() != null
                || s.getKsqlWindow() != null || s.isEmitChanges() || s.getOptimizeFor() != null || s.getTop() != null
                || s.getSkip() != null || s.getFirst() != null || s.getOffset() != null || s.getFetch() != null
                || s.getMySqlHintStraightJoin() || s.getMySqlSqlCacheFlag() != null || s.getMySqlSqlCalcFoundRows()
                || s.getDistinct() != null && (s.getDistinct().isUseUnique() || s.getDistinct().getOnSelectItems() != null)) {
            throw invalid();
        }
        if (s.getFromItem() != null) table(s.getFromItem());
        if (s.getJoins() != null) {
            if (s.getJoins().size() > 4) throw invalid();
            for (Join join : s.getJoins()) {
                if (join.isApply() || join.isNatural() || join.isSimple() || join.isStraight() || join.isSemi()
                        || join.isRight() || join.isFull() || join.isCross() || join.isWindowJoin()
                        || join.getOnExpressions() == null || join.getOnExpressions().size() != 1) throw invalid();
                table(join.getRightItem());
                expression(join.getOnExpressions().iterator().next(), 0);
            }
        }
        Set<String> labels = new HashSet<>();
        if (s.getSelectItems().isEmpty() || s.getSelectItems().size() > 64) throw invalid();
        for (SelectItem item : s.getSelectItems()) {
            if (item instanceof AllColumns && s.getSelectItems().size() == 1 && s.getFromItem() != null && s.getJoins() == null) continue;
            if (!(item instanceof SelectExpressionItem)) throw invalid();
            SelectExpressionItem column = (SelectExpressionItem) item;
            Expression expr = column.getExpression();
            expression(expr, 0);
            if (s.getFromItem() == null && !(expr instanceof LongValue)) throw invalid();
            String label = column.getAlias() != null ? identifier(column.getAlias().getName())
                    : expr instanceof Column ? identifier(((Column) expr).getColumnName()) : expr.toString();
            if (!labels.add(label.toUpperCase(Locale.ROOT))) throw invalid();
        }
        if (s.getWhere() != null) expression(s.getWhere(), 0);
        if (s.getHaving() != null) expression(s.getHaving(), 0);
        if (s.getGroupBy() != null) {
            if (s.getGroupBy().getGroupingSets() != null && !s.getGroupBy().getGroupingSets().isEmpty()) throw invalid();
            for (Expression group : s.getGroupBy().getGroupByExpressions()) expression(group, 0);
        }
        if (s.getOrderByElements() != null) {
            for (OrderByElement order : s.getOrderByElements()) expression(order.getExpression(), 0);
        }
        Limit limit = s.getLimit();
        if (limit != null) {
            if (limit.getOffset() != null || !(limit.getRowCount() instanceof LongValue)) throw invalid();
            long count = ((LongValue) limit.getRowCount()).getValue();
            if (count < 1 || count > SqlWorkbenchGuard.HARD_MAX_ROWS) throw invalid();
        }
    }

    private static void table(FromItem item) {
        if (!(item instanceof Table)) throw invalid();
        Table table = (Table) item;
        if (table.getPivot() != null || table.getUnPivot() != null || table.getIndexHint() != null
                || table.getSqlServerHints() != null || table.getDatabase() != null && table.getDatabase().getDatabaseName() != null) {
            throw invalid();
        }
        if (table.getSchemaName() != null) identifier(table.getSchemaName());
        identifier(table.getName());
        if (table.getAlias() != null) identifier(table.getAlias().getName());
    }

    private static String identifier(String name) {
        if (name.startsWith("\"") && name.endsWith("\"") || name.startsWith("`") && name.endsWith("`")) {
            name = name.substring(1, name.length() - 1);
        }
        return AiDraftService.name(name);
    }

    private void expression(Expression expr, int depth) {
        if (depth > 16) throw invalid();
        if (expr instanceof LongValue || expr instanceof DoubleValue || expr instanceof NullValue) return;
        if (expr instanceof Column) {
            Column column = (Column) expr;
            identifier(column.getColumnName());
            if (column.getTable() != null) table(column.getTable());
        } else if (expr instanceof StringValue) {
            StringValue value = (StringValue) expr;
            if (value.getPrefix() != null || !value.getValue().matches("[a-zA-Z0-9_\\p{IsHan} -]{0,128}")) throw invalid();
        } else if (expr instanceof Function) {
            Function fn = (Function) expr;
            String name = fn.getName().toUpperCase(Locale.ROOT);
            if (!FUNCTIONS.contains(name) || fn.getMultipartName().size() != 1 || fn.isEscaped() || fn.isIgnoreNulls()
                    || fn.getAttribute() != null || fn.getAttributeName() != null || fn.getKeep() != null
                    || fn.getNamedParameters() != null || fn.getOrderByElements() != null || fn.getParameters() == null) {
                throw invalid();
            }
            List<Expression> args = fn.getParameters().getExpressions();
            if (args.size() == 1 && args.get(0) instanceof AllColumns && "COUNT".equals(name) && !fn.isDistinct()) return;
            if (args.isEmpty() || args.size() > ("COALESCE".equals(name) ? 8 : ("ROUND".equals(name) ? 2 : 1))) throw invalid();
            if (family == DatabaseDialectFamily.SQLSERVER && ("LENGTH".equals(name)
                    || "ROUND".equals(name) && args.size() != 2
                    || "COALESCE".equals(name) && args.size() < 2)) throw invalid();
            for (Expression arg : args) expression(arg, depth + 1);
        } else if (expr instanceof Parenthesis) {
            expression(((Parenthesis) expr).getExpression(), depth + 1);
        } else if (expr instanceof SignedExpression) {
            expression(((SignedExpression) expr).getExpression(), depth + 1);
        } else if (expr instanceof IsNullExpression) {
            expression(((IsNullExpression) expr).getLeftExpression(), depth + 1);
        } else if (expr instanceof BinaryExpression) {
            BinaryExpression binary = (BinaryExpression) expr;
            if (!OPERATORS.contains(binary.getStringExpression().toUpperCase(Locale.ROOT))) throw invalid();
            expression(binary.getLeftExpression(), depth + 1);
            expression(binary.getRightExpression(), depth + 1);
        } else {
            throw invalid();
        }
    }
}
