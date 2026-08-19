package com.sqlmanager.engine.typemapping;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 类型映射规则模型
 * 
 * 对应数据库表 t_type_mapping 的一行记录。
 * 规则匹配采用三级优先级机制（参考腾讯云 DTS + 金仓 KDT）：
 * - priority=300：语义级匹配（如 NUMBER(1) → TINYINT(1)，识别布尔语义）
 * - priority=200：精确级匹配（如 VARCHAR2(n) → VARCHAR(n)，参数透传）
 * - priority=100：兜底级匹配（如 NUMBER → DECIMAL(38,0)，无参兜底）
 * 
 * 匹配时从高优先级到低优先级遍历，取第一个命中的规则。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TypeRule {

    /** 规则 ID */
    private Long id;

    /** 源数据库类型（MYSQL / ORACLE / POSTGRESQL 等） */
    private String srcDbType;

    /** 目标数据库类型 */
    private String destDbType;

    /**
     * 源类型表达式（规则模板）
     * 可以是具体类型 "VARCHAR2(100)" 或通配模板 "VARCHAR2(n)"
     */
    private String srcType;

    /**
     * 目标类型表达式
     * 可以是具体类型 "VARCHAR(100)" 或带参数的模板 "VARCHAR(n)"
     */
    private String destType;

    /**
     * 匹配优先级
     * 300=语义级（最高）/ 200=精确级 / 100=兜底级（最低）
     * 同优先级下，用户自定义规则优先于系统内置规则
     */
    private Integer priority;

    /** 是否为系统内置规则（系统内置不可删除） */
    private Boolean isSystem;
}
