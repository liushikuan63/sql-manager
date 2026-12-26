package com.sqlmanager.common.util;

import lombok.extern.slf4j.Slf4j;

import java.util.Locale;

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
@Slf4j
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

        switch (com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(dbType)) {
            case MYSQL:
                return quoteMySQL(identifier);
            case SQLSERVER:
                return quoteSQLServer(identifier);
            case ORACLE:
                return quoteStandard(identifier);
            case POSTGRESQL:
                // KingbaseES is registered in the PostgreSQL family but runs in Oracle-compatibility
                // mode by default: it folds unquoted identifiers to UPPER case, so the PG-style
                // lower-case folding below would create quoted lower-case objects that unquoted
                // SQL cannot resolve. Keep the supplied case for KINGBASE.
                if ("KINGBASE".equalsIgnoreCase(dbType)) {
                    return quoteStandard(identifier);
                }
                // v3.22：PG 内核（PG/瀚高及同族产品）额外做大小写折叠——纯大写标识符转小写
                return quotePostgreSQL(identifier);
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

    /**
     * v3.23：构建时间范围过滤条件（结构化、安全），迁移读取（BatchReader）与行数预统计共用，
     * 保证两处 COUNT/读批口径一致，避免窗口过滤场景进度分母虚高。
     *
     * 规则：
     * - 时间列名须为合法标识符（仅字母/数字/下划线/$，防注入），非法时告警并忽略窗口；
     * - start/end 转义单引号后按源库方言生成字面量（Oracle/达梦 TO_DATE、PG/瀚高 TIMESTAMP、
     *   其余引号字符串），不依赖会话 NLS/隐式转换；
     * - 返回 "(field >= ... AND field <= ...)"（闭区间）；无窗口或字段非法返回空串。
     */
    public static String buildTimeRangeCondition(String field, String start, String end, String dbType) {
        if (field == null || field.trim().isEmpty()) {
            return "";
        }
        String f = field.trim();
        if (!f.matches("[A-Za-z0-9_$]+")) {
            log.warn("时间字段名非合法标识符，忽略时间范围: {}", field);
            return "";
        }
        boolean hasStart = start != null && !start.trim().isEmpty();
        boolean hasEnd = end != null && !end.trim().isEmpty();
        if (!hasStart && !hasEnd) {
            return "";
        }
        com.sqlmanager.common.dialect.DatabaseDialectFamily family =
                com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(dbType);
        boolean isOracleFamily = family == com.sqlmanager.common.dialect.DatabaseDialectFamily.ORACLE;
        boolean isPgFamily = family == com.sqlmanager.common.dialect.DatabaseDialectFamily.POSTGRESQL;
        // 时间字段来自源表元数据，裸列名和目标端折叠都会把大写物理列指向同名小写列。
        if ("POSTGRESQL".equalsIgnoreCase(dbType) || "HIGHGO".equalsIgnoreCase(dbType)) {
            f = quoteStandard(f);
        }
        StringBuilder sb = new StringBuilder("(");
        if (hasStart) {
            sb.append(f).append(" >= ").append(timeRangeLiteral(start.trim(), isOracleFamily, isPgFamily));
        }
        if (hasStart && hasEnd) {
            sb.append(" AND ");
        }
        if (hasEnd) {
            sb.append(f).append(" <= ").append(timeRangeLiteral(end.trim(), isOracleFamily, isPgFamily));
        }
        sb.append(")");
        return sb.toString();
    }

    /** 时间值字面量：方言化 + 单引号转义（防注入），Oracle/PG 均按标准格式解析 */
    private static String timeRangeLiteral(String value, boolean isOracleFamily, boolean isPgFamily) {
        String escaped = value.replace("'", "''");
        if (isOracleFamily) {
            return "TO_DATE('" + escaped + "','YYYY-MM-DD HH24:MI:SS')";
        }
        if (isPgFamily) {
            return "TIMESTAMP '" + escaped + "'";
        }
        return "'" + escaped + "'";
    }

    // ==================== 各数据库引号实现 ====================

    /**
     * PostgreSQL/瀚高 引号 + 大小写折叠（v3.22）
     *
     * 背景：Oracle 数据字典以大写存储未加引号的标识符（如 USERS / USER_ID），
     * 而 PostgreSQL/瀚高（PG 内核）以小写存储，且双引号标识符大小写敏感。
     * 若将 Oracle 大写名原样加双引号建表，目标库会生成大小写敏感表，
     * 业务侧不带引号访问 users 将报 relation does not exist。
     * 业内工具均默认折叠：ora2pg 默认转小写，AWS SCT/DMS 官方建议强制小写。
     *
     * 折叠规则（与 ora2pg 语义一致）：
     * - 纯大写（不含小写字母）：视为 Oracle 未加引号的默认名 → 折叠小写；
     * - 含小写字母（混合/全小写）：视为 Oracle 中加引号有意创建的敏感名 → 原样保留。
     */
    private static String quotePostgreSQL(String identifier) {
        return quoteStandard(foldPgCase(identifier));
    }

    /**
     * PG 内核标识符名折叠：纯大写 → 小写，其余原样。
     * public 供目标表存在性检查等场景生成与 DDL/写入一致的候选名。
     */
    public static String foldPgCase(String identifier) {
        if (identifier == null || identifier.isEmpty() || !isAllUpperCase(identifier)) {
            return identifier;
        }
        return identifier.toLowerCase(Locale.ROOT);
    }

    /** 是否不含小写字母（纯大写或无字母均视为 true） */
    private static boolean isAllUpperCase(String identifier) {
        for (int i = 0; i < identifier.length(); i++) {
            if (Character.isLowerCase(identifier.charAt(i))) {
                return false;
            }
        }
        return true;
    }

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
     * 适用于 Oracle / 达梦（PG 内核请走 {@link #quotePostgreSQL}，含大小写折叠）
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
        switch (com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(dbType)) {
            case ORACLE:
                // Oracle/达梦使用 ROWNUM（兼容所有版本）
                // 注意：ROWNUM 需要在 WHERE 子句中使用，此处返回空字符串，由调用方处理
                return "";
            case SQLSERVER:
                // SQL Server 2012+ 支持 OFFSET-FETCH
                return " OFFSET 0 ROWS FETCH NEXT " + limit + " ROWS ONLY";
            default:
                // MySQL / PostgreSQL / HighGo 及同族产品使用标准 LIMIT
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
