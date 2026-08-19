package com.sqlmanager.common.util;

/**
 * SQL 方言工具类 —— 统一标识符引用（Quoted Identifier）处理
 *
 * <h3>设计背景</h3>
 * 系统支持 6 种数据库（MYSQL / ORACLE / POSTGRESQL / HIGHGO / DAMENG / SQLSERVER），
 * 各数据库对 SQL 标识符（表名、列名、索引名等）的引用符号不同：
 * <ul>
 *   <li>MySQL：反引号 {@code `identifier`}</li>
 *   <li>Oracle：双引号 {@code "identifier"}</li>
 *   <li>PostgreSQL：双引号 {@code "identifier"}</li>
 *   <li>瀚高(HIGHGO)：双引号 {@code "identifier"}（兼容模式下也可不引用）</li>
 *   <li>达梦(DAMENG)：双引号 {@code "identifier"}</li>
 *   <li>SQL Server：方括号 {@code [identifier]}</li>
 * </ul>
 *
 * <h3>问题</h3>
 * 此前各模块（BatchReader / BatchWriter / 各 Validator）各自实现了不同的引用逻辑，
 * 部分仅做 MySQL vs 其他 的二元判断，遗漏了 SQL Server 的方括号语法。
 *
 * <h3>解决方案</h3>
 * 将所有标识符引用逻辑统一收归本工具类，各模块调用 {@link #quoteIdentifier(String, String)}
 * 即可，避免重复实现且逻辑不一致。
 *
 * @see <a href="https://learn.microsoft.com/en-us/sql/relational-databases/databases/database-identifiers">SQL Server Identifiers</a>
 * @see <a href="https://dev.mysql.com/doc/refman/8.0/en/identifiers.html">MySQL Identifiers</a>
 */
public final class SqlDialectUtil {

    private SqlDialectUtil() {
        // 工具类禁止实例化
    }

    /**
     * 对单个标识符（表名/列名/索引名等）添加数据库方言引号
     *
     * @param identifier 原始标识符名称（如 "users"、"user_name"）
     * @param dbType     数据库类型（MYSQL / ORACLE / POSTGRESQL / HIGHGO / DAMENG / SQLSERVER）
     * @return 带引号的标识符字符串
     */
    public static String quoteIdentifier(String identifier, String dbType) {
        if (identifier == null || identifier.isEmpty()) {
            return identifier;
        }

        // 统一转大写比较，兼容大小写输入
        String type = (dbType != null) ? dbType.toUpperCase() : "";

        switch (type) {
            case "MYSQL":
                return quoteMySQL(identifier);
            case "SQLSERVER":
                return quoteSQLServer(identifier);
            case "ORACLE":
            case "POSTGRESQL":
            case "HIGHGO":
            case "DAMENG":
                return quoteStandard(identifier);
            default:
                // 未知数据库类型，默认使用 ANSI SQL 标准双引号
                return quoteStandard(identifier);
        }
    }

    /**
     * 对 schema.table 形式的完整表名添加引号
     *
     * @param schema schema 名称（可为 null 或空）
     * @param table  表名
     * @param dbType 数据库类型
     * @return 带引号的完整表名，如 {@code `schema`.`table`} 或 {@code [schema].[table]}
     */
    public static String quoteTableName(String schema, String table, String dbType) {
        String quotedTable = quoteIdentifier(table, dbType);
        if (schema != null && !schema.isEmpty()) {
            return quoteIdentifier(schema, dbType) + "." + quotedTable;
        }
        return quotedTable;
    }

    // ==================== 各数据库引号实现 ====================

    /**
     * MySQL 引号：反引号 {@code `identifier`}
     * 如果标识符中已包含反引号，先去除再重新包裹（防止重复）
     */
    private static String quoteMySQL(String identifier) {
        String clean = identifier.replace("`", "");
        return "`" + clean + "`";
    }

    /**
     * SQL Server 引号：方括号 {@code [identifier]}
     * 如果标识符中已包含右方括号 ]，需转义为 ]]（SQL Server 规范）
     */
    private static String quoteSQLServer(String identifier) {
        String clean = identifier.replace("]", "]]");
        // 去除已有的方括号（避免重复包裹）
        if (clean.startsWith("[") && clean.endsWith("]")) {
            return clean;
        }
        return "[" + clean + "]";
    }

    /**
     * ANSI SQL 标准引号：双引号 {@code "identifier"}
     * 适用于 Oracle / PostgreSQL / 瀚高 / 达梦
     * 如果标识符中已包含双引号，先去除再重新包裹
     */
    private static String quoteStandard(String identifier) {
        String clean = identifier.replace("\"", "");
        return "\"" + clean + "\"";
    }

    /**
     * 生成数据库方言特定的 LIMIT 子句
     * 
     * @param dbType   数据库类型
     * @param limit    限制行数
     * @return LIMIT 子句字符串（如 "LIMIT 100" 或 "FETCH FIRST 100 ROWS ONLY"）
     */
    public static String buildLimitClause(String dbType, int limit) {
        if (limit <= 0) return "";
        String type = (dbType != null) ? dbType.toUpperCase() : "";
        switch (type) {
            case "ORACLE":
            case "DAMENG":
                // Oracle/达梦使用 ROWNUM（兼容所有版本）
                // 注意：ROWNUM 需要在 WHERE 子句中使用，此处返回空字符串，由调用方处理
                return "";
            case "SQLSERVER":
                // SQL Server 2012+ 支持 OFFSET-FETCH
                return " OFFSET 0 ROWS FETCH NEXT " + limit + " ROWS ONLY";
            default:
                // MySQL / PostgreSQL / HighGo 使用标准 LIMIT
                return " LIMIT " + limit;
        }
    }

    /**
     * 为 Oracle/达梦生成 ROWNUM 限制条件
     * 
     * @param limit 限制行数
     * @return ROWNUM 条件字符串（如 " AND ROWNUM <= 100"）
     */
    public static String buildRowNumClause(int limit) {
        if (limit <= 0) return "";
        return " AND ROWNUM <= " + limit;
    }
}
