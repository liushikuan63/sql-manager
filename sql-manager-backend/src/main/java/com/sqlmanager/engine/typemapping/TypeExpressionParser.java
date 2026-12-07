package com.sqlmanager.engine.typemapping;

import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 类型表达式解析器
 *
 * 负责将 SQL 类型字符串解析为结构化的 TypeExpression 对象。
 * 支持的模式：
 * - 无参类型：VARCHAR → {baseType: "VARCHAR", param1: null, param2: null}
 * - 单参类型：VARCHAR(255) → {baseType: "VARCHAR", param1: 255, param2: null}
 * - 双参类型：NUMBER(10,2) → {baseType: "NUMBER", param1: 10, param2: 2}
 * - 带空格：VARCHAR( 255 ) → 自动去除空格
 *
 * 模式匹配规则（用于规则表匹配）：
 * - "NUMBER" 匹配 "NUMBER"（无参精确匹配）
 * - "NUMBER(p,s)" 匹配 "NUMBER(10,2)"（参数通配匹配，p/s 代表任意整数）
 * - "VARCHAR2(n)" 匹配 "VARCHAR2(100)"（n 代表任意单参数）
 */
@Component
public class TypeExpressionParser {

    /** 匹配带参数的类型表达式，如 NUMBER(10,2)、VARCHAR(255)、VARCHAR(N) */
    private static final Pattern PARAM_PATTERN = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*([a-zA-Z0-9_]+)\\s*(?:,\\s*([a-zA-Z0-9_]+)\\s*)?\\)$"
    );

    /** 匹配规则模板，如 NUMBER(p,s)、VARCHAR2(n) */
    private static final Pattern TEMPLATE_PATTERN = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*([a-zA-Z_]+)\\s*(?:,\\s*([a-zA-Z_]+)\\s*)?\\)$"
    );

    /**
     * 解析具体的类型表达式
     *
     * @param typeExpr 类型表达式，如 "NUMBER(10,2)"
     * @return 解析结果
     */
    public TypeExpression parse(String typeExpr) {
        if (typeExpr == null || typeExpr.trim().isEmpty()) {
            return TypeExpression.builder().baseType("UNKNOWN").originalExpr(typeExpr).build();
        }

        String trimmed = typeExpr.trim().toUpperCase();

        // 尝试匹配带参数的类型
        Matcher matcher = PARAM_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            String baseType = matcher.group(1);
            String rawParam1 = matcher.group(2);
            String rawParam2 = matcher.group(3);

            // 尝试将参数解析为整数，失败则保留为 null（表示通配符模板参数）
            Integer param1 = tryParseInt(rawParam1);
            Integer param2 = rawParam2 != null ? tryParseInt(rawParam2) : null;

            return TypeExpression.builder()
                    .baseType(baseType)
                    .param1(param1)
                    .param2(param2)
                    .originalExpr(trimmed)
                    .build();
        }

        // 无参类型
        return TypeExpression.builder()
                .baseType(trimmed)
                .originalExpr(trimmed)
                .build();
    }

    /**
     * 判断规则模板是否匹配实际的类型表达式
     *
     * 匹配逻辑：
     * 1. 基础类型名必须完全相同（忽略大小写）
     * 2. 参数个数必须一致
     * 3. 模板中的字母参数（n/p/s）匹配任意整数
     *
     * @param pattern 规则模板，如 "NUMBER(p,s)" 或 "VARCHAR2(n)"
     * @param actual  实际类型，如 "NUMBER(10,2)" 或 "VARCHAR2(100)"
     * @return 是否匹配
     */
    public boolean matches(String pattern, String actual) {
        if (pattern == null || actual == null) {
            return false;
        }

        String patternUpper = pattern.trim().toUpperCase();
        String actualUpper = actual.trim().toUpperCase();

        // 完全相同（无参类型精确匹配）
        if (patternUpper.equals(actualUpper)) {
            return true;
        }

        // 解析模板
        Matcher templateMatcher = TEMPLATE_PATTERN.matcher(patternUpper);
        if (!templateMatcher.matches()) {
            // 模板不是合法格式，尝试直接比较
            return patternUpper.equals(actualUpper);
        }

        String templateBase = templateMatcher.group(1);

        // 解析实际类型
        TypeExpression actualExpr = parse(actualUpper);

        // 基础类型必须相同
        if (!templateBase.equals(actualExpr.getBaseType())) {
            return false;
        }

        // 检查参数个数
        String templateParam1 = templateMatcher.group(2);
        String templateParam2 = templateMatcher.group(3);

        if (templateParam2 != null) {
            // 模板有两个参数，实际类型也必须有两个参数
            return actualExpr.getParam1() != null && actualExpr.getParam2() != null;
        } else if (templateParam1 != null) {
            // 模板有一个参数，实际类型必须恰好只有一个参数。
            // 若允许匹配双参实际类型，单参模板（如 NUMBER(p)）会把 NUMBER(4,5) 静默改写为
            // NUMBER(4,0)，在目标库要求 scale<=precision 时造成小数位丢失。
            return actualExpr.getParam1() != null && actualExpr.getParam2() == null;
        } else {
            // 模板无参数
            return actualExpr.isNoParam();
        }
    }

    /**
     * 判断是否为通配符参数名（n, p, s 等）
     */
    public boolean isWildcardParam(String param) {
        if (param == null) return false;
        String lower = param.toLowerCase();
        return "n".equals(lower) || "p".equals(lower) || "s".equals(lower)
                || "len".equals(lower) || "length".equals(lower);
    }

    /**
     * 尝试将字符串解析为整数，失败返回 null
     */
    private static Integer tryParseInt(String value) {
        if (value == null) return null;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null; // 字母参数（如 N/P/S）返回 null
        }
    }
}
