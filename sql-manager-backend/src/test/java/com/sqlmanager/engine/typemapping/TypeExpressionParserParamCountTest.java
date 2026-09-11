package com.sqlmanager.engine.typemapping;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则模板与实际源类型的参数个数必须一致（与 TypeExpressionParser#matches 的文档契约一致）。
 * 单参模板如果匹配双参源类型，会把 Oracle/达梦的 NUMBER(4,5) 静默改写为 NUMBER(4,0)。
 */
class TypeExpressionParserParamCountTest {

    private final TypeExpressionParser parser = new TypeExpressionParser();

    @Test
    void singleParameterTemplateMustNotMatchTwoParameterSourceType() {
        assertFalse(parser.matches("NUMBER(p)", "NUMBER(4,5)"),
                "单参模板不应匹配双参源类型");
        assertFalse(parser.matches("DECIMAL(p)", "DECIMAL(4,5)"));
    }

    @Test
    void exactParameterCountsStillMatch() {
        assertTrue(parser.matches("NUMBER(p)", "NUMBER(4)"));
        assertTrue(parser.matches("NUMBER(p,s)", "NUMBER(4,5)"));
        assertTrue(parser.matches("VARCHAR(n)", "VARCHAR(64)"));
        assertTrue(parser.matches("NUMBER", "NUMBER"));
        assertFalse(parser.matches("NUMBER", "NUMBER(4)"));
    }
}
