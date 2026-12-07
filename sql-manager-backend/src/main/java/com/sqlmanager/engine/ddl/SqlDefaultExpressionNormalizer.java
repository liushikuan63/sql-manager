package com.sqlmanager.engine.ddl;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 目标端 DDL 默认值的最小安全子集。
 *
 * <p>默认值不能通过 JDBC 参数绑定，而源库元数据又属于外部输入。因此只保留跨方言可预测的
 * 数字、字符串、布尔值和当前时间表达式；其余表达式（序列、函数、运算和注释等）一律省略。
 * 这既避免拼接型注入，也避免把源端专有语法带到目标端。</p>
 */
public final class SqlDefaultExpressionNormalizer {

    private static final int MAX_DEFAULT_LENGTH = 4_096;
    private static final Pattern NUMERIC_LITERAL = Pattern.compile("[-+]?\\d+(?:\\.\\d+)?");
    private static final Pattern HEX_LITERAL = Pattern.compile("0[xX][0-9A-Fa-f]+");
    private static final Pattern CURRENT_TIMESTAMP = Pattern.compile(
            "(?:CURRENT_TIMESTAMP|LOCALTIMESTAMP)(?:\\(\\d+\\))?");

    private SqlDefaultExpressionNormalizer() {
    }

    /**
     * 将源端默认值归一化为目标库可安全直接写入 DDL 的表达式；无法安全转换时返回 {@code null}。
     */
    public static String normalize(String rawValue, String destinationDbType) {
        if (rawValue == null || rawValue.trim().isEmpty() || rawValue.length() > MAX_DEFAULT_LENGTH) {
            return null;
        }

        String value = unwrapOuterParentheses(rawValue.trim());
        if (value.isEmpty() || containsUnsafeSyntax(value)) {
            return null;
        }

        String target = destinationDbType == null ? "" : destinationDbType.toUpperCase(Locale.ROOT);
        String upper = value.toUpperCase(Locale.ROOT);
        if ("NULL".equals(upper)) {
            return "NULL";
        }
        if ("TRUE".equals(upper)) {
            return usesNumericBooleanLiterals(target) ? "1" : "TRUE";
        }
        if ("FALSE".equals(upper)) {
            return usesNumericBooleanLiterals(target) ? "0" : "FALSE";
        }

        if (isCurrentTimestamp(upper)) {
            return "SQLSERVER".equals(target) ? "SYSDATETIME()" : "CURRENT_TIMESTAMP";
        }
        if ("CURRENT_DATE".equals(upper)) {
            return "SQLSERVER".equals(target) ? "CONVERT(DATE, GETDATE())" : "CURRENT_DATE";
        }
        if ("CURRENT_TIME".equals(upper) || "CURRENT_TIME()".equals(upper)) {
            return "SQLSERVER".equals(target) ? "CONVERT(TIME, GETDATE())" : "CURRENT_TIME";
        }
        if ("GETDATE".equals(upper) || "GETDATE()".equals(upper)) {
            return "SQLSERVER".equals(target) ? "GETDATE()" : null;
        }
        if ("GETUTCDATE()".equals(upper) || "SYSDATETIME()".equals(upper)
                || "SYSUTCDATETIME()".equals(upper)) {
            return "SQLSERVER".equals(target) ? upper : null;
        }
        if (NUMERIC_LITERAL.matcher(value).matches()) {
            return value;
        }
        if (HEX_LITERAL.matcher(value).matches()) {
            return "MYSQL".equals(target) || "SQLSERVER".equals(target) ? value : null;
        }
        if (!isStringLiteral(value)) {
            return null;
        }

        // N'...' 是 SQL Server 的 Unicode 字面量前缀；其他目标库使用标准单引号字面量。
        return value.startsWith("N'") && !"SQLSERVER".equals(target) ? value.substring(1) : value;
    }

    private static boolean isCurrentTimestamp(String upperValue) {
        return "SYSDATE".equals(upperValue) || "SYSTIMESTAMP".equals(upperValue)
                || "NOW()".equals(upperValue) || CURRENT_TIMESTAMP.matcher(upperValue).matches();
    }

    /**
     * SQL Server 与达梦的布尔/位列不接受 {@code TRUE}/{@code FALSE} 作为列默认值
     * （达梦对 BIT 列会报“DEFAULT 约束表达式无效”），必须写 0/1。
     */
    private static boolean usesNumericBooleanLiterals(String target) {
        return "SQLSERVER".equals(target) || "DAMENG".equals(target);
    }

    private static boolean containsUnsafeSyntax(String value) {
        return value.indexOf(';') >= 0 || value.contains("--") || value.contains("/*") || value.contains("*/")
                || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }

    private static boolean isStringLiteral(String value) {
        int quoteIndex = value.startsWith("N'") ? 1 : 0;
        if (quoteIndex >= value.length() || value.charAt(quoteIndex) != '\''
                || value.length() < quoteIndex + 2 || value.charAt(value.length() - 1) != '\'') {
            return false;
        }
        for (int i = quoteIndex + 1; i < value.length() - 1; i++) {
            if (value.charAt(i) == '\'') {
                if (i + 1 >= value.length() - 1 || value.charAt(i + 1) != '\'') {
                    return false;
                }
                i++;
            }
        }
        return true;
    }

    private static String unwrapOuterParentheses(String value) {
        String result = value;
        while (isWrappedBySingleParenthesisPair(result)) {
            result = result.substring(1, result.length() - 1).trim();
        }
        return result;
    }

    private static boolean isWrappedBySingleParenthesisPair(String value) {
        if (value.length() < 2 || value.charAt(0) != '(' || value.charAt(value.length() - 1) != ')') {
            return false;
        }
        int depth = 0;
        boolean inLiteral = false;
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (current == '\'') {
                if (inLiteral && i + 1 < value.length() && value.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inLiteral = !inLiteral;
                continue;
            }
            if (inLiteral) {
                continue;
            }
            if (current == '(') {
                depth++;
            } else if (current == ')') {
                depth--;
                if (depth == 0 && i < value.length() - 1) {
                    return false;
                }
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0 && !inLiteral;
    }
}
