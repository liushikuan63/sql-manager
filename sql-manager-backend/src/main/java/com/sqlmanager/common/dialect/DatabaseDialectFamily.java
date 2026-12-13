package com.sqlmanager.common.dialect;

/**
 * 方言族（DBX-06）。
 *
 * <p>产品代码只用于连接/文档标识，真正的 SQL 行为由方言族决定：同族产品复用引号、大小写折叠、
 * 分页与时间字面量规则，避免每新增一个数据库就复制一份 switch。跨族能力必须显式覆盖，不能静默继承。
 */
public enum DatabaseDialectFamily {
    MYSQL,
    POSTGRESQL,
    ORACLE,
    SQLSERVER,
    /** 未知或不兼容产品：只允许 ANSI 双引号，不继承任何产品方言。 */
    ANSI
}
