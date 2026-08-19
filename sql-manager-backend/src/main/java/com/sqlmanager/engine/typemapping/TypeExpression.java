package com.sqlmanager.engine.typemapping;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 类型表达式解析结果
 * 
 * 将 "NUMBER(10,2)"、"VARCHAR(255)"、"TINYINT(1)" 等类型表达式
 * 解析为结构化的对象，便于规则匹配和 DDL 生成。
 * 
 * 设计参考：SQL 类型系统的 BNF 文法
 * type_expr := base_type ['(' param [',' param] ')']
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TypeExpression {

    /** 基础类型名（大写），如 NUMBER、VARCHAR、DATETIME */
    private String baseType;

    /** 第一个参数（精度/长度），如 VARCHAR(255) 中的 255，null 表示无参数 */
    private Integer param1;

    /** 第二个参数（小数位等），如 DECIMAL(10,2) 中的 2，null 表示无第二参数 */
    private Integer param2;

    /** 原始类型表达式字符串，如 "NUMBER(10,2)" */
    private String originalExpr;

    /**
     * 判断是否有参数
     */
    public boolean hasParams() {
        return param1 != null;
    }

    /**
     * 判断是否为无参类型
     */
    public boolean isNoParam() {
        return param1 == null;
    }

    /**
     * 重新渲染为 SQL 类型字符串
     * 如 baseType=VARCHAR, param1=255 → "VARCHAR(255)"
     */
    public String render() {
        if (param1 == null) {
            return baseType;
        }
        if (param2 != null) {
            return baseType + "(" + param1 + "," + param2 + ")";
        }
        return baseType + "(" + param1 + ")";
    }

    /**
     * 使用新的参数渲染（类型映射时替换精度/长度）
     */
    public String renderWith(Integer newParam1, Integer newParam2) {
        if (newParam1 == null) {
            return baseType;
        }
        if (newParam2 != null) {
            return baseType + "(" + newParam1 + "," + newParam2 + ")";
        }
        return baseType + "(" + newParam1 + ")";
    }
}
