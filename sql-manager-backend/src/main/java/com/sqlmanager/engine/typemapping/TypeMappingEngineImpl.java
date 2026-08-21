package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 类型映射引擎实现
 * 
 * 核心算法：
 * 1. 启动时从数据库加载所有映射规则，按 (srcDbType, destDbType) 分组缓存
 * 2. 每组规则按 priority DESC 排序（高优先级在前）
 * 3. 匹配时遍历规则列表，使用 TypeExpressionParser 判断是否命中
 * 4. 命中后执行参数替换（如将模板 "VARCHAR(n)" 中的 n 替换为实际值 255）
 * 
 * 性能优化：
 * - 规则缓存在内存中（ConcurrentHashMap），避免每次映射都查库
 * - 规则变更时通过 reloadRules() 刷新缓存
 * 
 * 参考最佳实践：
 * - 金仓 KDT：三级优先级匹配 + 参数透传
 * - 腾讯云 DTS：规则表驱动 + 用户自定义规则覆盖系统内置
 */
@Slf4j
@Component
public class TypeMappingEngineImpl implements TypeMappingEngine {

    @Resource
    private TypeExpressionParser expressionParser;

    /**
     * 规则缓存：key = "SRC_DB_TYPE->DEST_DB_TYPE"，value = 按优先级降序排列的规则列表
     * 
     * 注意：第一期使用内存缓存 + 内置规则，
     * 阶段二接入数据库后改为从 t_type_mapping 表加载。
     */
    private final Map<String, List<TypeRule>> ruleCache = new ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        loadBuiltinRules();
        log.info("类型映射引擎初始化完成，已加载 {} 组内置规则", ruleCache.size());
    }

    /**
     * 核心映射方法
     * 
     * 匹配流程：
     * 1. 构造源类型的完整表达式（如 "NUMBER(10,2)"）
     * 2. 获取 (srcDbType, destDbType) 对应的规则列表
     * 3. 按优先级从高到低遍历，用 TypeExpressionParser.matches() 判断是否命中
     * 4. 命中后执行参数替换，生成最终的目标类型表达式
     */
    @Override
    public TypeMatchResult mapType(String srcDbType, String destDbType, ColumnMeta srcColumn) {
        // 构造源类型的完整表达式
        String srcTypeExpr = buildSrcTypeExpr(srcColumn);

        // 获取规则列表
        String cacheKey = srcDbType.toUpperCase() + "->" + destDbType.toUpperCase();
        List<TypeRule> rules = ruleCache.get(cacheKey);

        if (rules == null || rules.isEmpty()) {
            log.warn("未找到 {} → {} 的类型映射规则，使用原始类型", srcDbType, destDbType);
            return TypeMatchResult.fail("无可用映射规则: " + cacheKey);
        }

        // 按优先级从高到低遍历规则（规则表已在 addRule 时按 priority DESC 排序，
        // 三级优先级语义：同一源类型可命中多条规则，高优先级规则先匹配，
        // 例如 NUMBER(1) 同时命中 NUMBER(p,s)→DECIMAL 与 NUMBER(1)→TINYINT，后者优先）
        for (TypeRule rule : rules) {
            if (expressionParser.matches(rule.getSrcType(), srcTypeExpr)) {
                // 命中规则，执行参数替换
                String destType = resolveDestType(rule, srcColumn);
                boolean paramTransfer = hasWildcardParam(rule.getDestType());

                log.debug("类型映射命中: {} [{}] → {} [rule={}, priority={}]",
                        srcTypeExpr, srcDbType, destType, rule.getSrcType(), rule.getPriority());

                return TypeMatchResult.success(rule, destType, paramTransfer);
            }
        }

        // 所有规则均未命中：fail-safe 策略保留原始类型，由 DDL 生成阶段最终校验；
        // 不在此处抛异常，避免单个列的类型缺失阻断整表元数据采集
        log.warn("类型 {} 未命中任何规则 ({} → {})，保留原始类型", srcTypeExpr, srcDbType, destDbType);
        return TypeMatchResult.fail("未匹配到规则: " + srcTypeExpr);
    }

    @Override
    public void reloadRules() {
        ruleCache.clear();
        loadBuiltinRules();
        log.info("类型映射规则缓存已刷新，共 {} 组规则", ruleCache.size());
    }

    /**
     * 构造源类型的完整表达式
     * 根据 ColumnMeta 中的 originalTypeName + precision/scale/charMaxLength 构造
     */
    private String buildSrcTypeExpr(ColumnMeta column) {
        String baseType = column.getOriginalTypeName();
        if (baseType == null || baseType.isEmpty()) {
            return "UNKNOWN";
        }
        baseType = baseType.toUpperCase();

        // 如果原始类型名已经包含参数（如 "NUMBER(10,2)"），直接使用
        if (baseType.contains("(")) {
            return baseType;
        }

        // 否则根据 precision/scale/charMaxLength 拼接参数
        if (column.getPrecision() != null && column.getScale() != null && column.getScale() > 0) {
            return baseType + "(" + column.getPrecision() + "," + column.getScale() + ")";
        }
        if (column.getPrecision() != null && column.getPrecision() > 0) {
            return baseType + "(" + column.getPrecision() + ")";
        }
        if (column.getCharMaxLength() != null && column.getCharMaxLength() > 0) {
            return baseType + "(" + column.getCharMaxLength() + ")";
        }

        return baseType;
    }

    /**
     * 解析目标类型表达式（参数替换）
     * 
     * 将规则中的目标类型模板中的通配符参数替换为源列的实际参数值。
     * 例如：
     * - 规则目标 "VARCHAR(n)"，源列长度 255 → "VARCHAR(255)"
     * - 规则目标 "DECIMAL(p,s)"，源列精度 10/小数位 2 → "DECIMAL(10,2)"
     * - 规则目标 "TINYINT(1)"（固定参数） → "TINYINT(1)"（不替换）
     */
    private String resolveDestType(TypeRule rule, ColumnMeta srcColumn) {
        String destTemplate = rule.getDestType().toUpperCase();

        // 解析目标模板
        TypeExpression destExpr = expressionParser.parse(destTemplate);

        // 检查目标模板是否有参数（包括通配符字母参数如 N/P/S）
        boolean hasTemplateParams = destTemplate.contains("(");
        if (!hasTemplateParams) {
            return destTemplate;
        }

        // 获取源列的实际参数值
        Integer actualParam1 = getActualParam1(srcColumn);
        Integer actualParam2 = getActualParam2(srcColumn);

        // 如果目标模板的参数是通配符（n/p/s），替换为源列的实际值
        // 如果目标模板有固定数字参数，保持不变
        Integer resolvedParam1 = destExpr.getParam1() != null ? destExpr.getParam1() : actualParam1;
        Integer resolvedParam2 = destExpr.getParam2() != null ? destExpr.getParam2() : actualParam2;

        // 如果解析后仍然没有参数值，使用源列的实际值
        if (resolvedParam1 == null) {
            resolvedParam1 = actualParam1;
        }
        if (resolvedParam2 == null) {
            resolvedParam2 = actualParam2;
        }

        return destExpr.renderWith(resolvedParam1, resolvedParam2);
    }

    private Integer getActualParam1(ColumnMeta column) {
        if (column.getPrecision() != null && column.getPrecision() > 0) {
            return column.getPrecision();
        }
        if (column.getCharMaxLength() != null && column.getCharMaxLength() > 0) {
            return column.getCharMaxLength();
        }
        return null;
    }

    private Integer getActualParam2(ColumnMeta column) {
        if (column.getScale() != null && column.getScale() > 0) {
            return column.getScale();
        }
        return null;
    }

    /**
     * 判断目标类型模板是否包含通配符参数
     */
    private boolean hasWildcardParam(String destType) {
        TypeExpression expr = expressionParser.parse(destType);
        // 检查原始模板字符串中是否包含字母参数
        return destType.matches(".*\\([a-zA-Z]+.*\\).*");
    }

    /**
     * 加载内置映射规则（种子数据）
     * 
     * 第一期使用硬编码内置规则，阶段二改为从 t_type_mapping 表加载。
     * 规则来源于需求文档第 7 节的 6 条主流路径种子数据。
     *
     * 优先级设计（三级匹配策略，参考金仓 KDT）：
     * 1. 精确类型匹配优先（如 NUMBER(1) → BOOLEAN，priority=300）
     * 2. 带参数通配匹配次之（如 VARCHAR2(n) → VARCHAR(n)，priority=200）
     * 3. 基类型兜底最后（如 NUMBER → NUMERIC，priority=100）
     */
    private void loadBuiltinRules() {
        // ===== Oracle → MySQL =====
        addRule("ORACLE", "MYSQL", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("ORACLE", "MYSQL", "CLOB", "LONGTEXT", 100);
        addRule("ORACLE", "MYSQL", "NCLOB", "LONGTEXT", 100);
        addRule("ORACLE", "MYSQL", "NUMBER", "DECIMAL(38,0)", 100);
        addRule("ORACLE", "MYSQL", "NUMBER(p,s)", "DECIMAL(p,s)", 200);
        addRule("ORACLE", "MYSQL", "NUMBER(1)", "TINYINT(1)", 300);
        addRule("ORACLE", "MYSQL", "DATE", "DATETIME", 300);
        addRule("ORACLE", "MYSQL", "TIMESTAMP", "DATETIME(3)", 200);
        addRule("ORACLE", "MYSQL", "BLOB", "LONGBLOB", 100);

        // ===== MySQL → PostgreSQL =====
        addRule("MYSQL", "POSTGRESQL", "TINYINT(1)", "BOOLEAN", 300);
        addRule("MYSQL", "POSTGRESQL", "INT", "INTEGER", 100);
        addRule("MYSQL", "POSTGRESQL", "DATETIME", "TIMESTAMP", 300);
        addRule("MYSQL", "POSTGRESQL", "JSON", "JSONB", 300);
        addRule("MYSQL", "POSTGRESQL", "ENUM", "VARCHAR(255)", 300);

        // ===== Oracle → 达梦 =====
        addRule("ORACLE", "DAMENG", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("ORACLE", "DAMENG", "NUMBER(p,s)", "NUMBER(p,s)", 200);
        addRule("ORACLE", "DAMENG", "DATE", "DATE", 300);

        // ===== SQL Server → MySQL =====
        addRule("SQLSERVER", "MYSQL", "BIT", "TINYINT(1)", 300);
        addRule("SQLSERVER", "MYSQL", "UNIQUEIDENTIFIER", "VARCHAR(36)", 300);
        addRule("SQLSERVER", "MYSQL", "DATETIME2", "DATETIME(6)", 200);
        addRule("SQLSERVER", "MYSQL", "MONEY", "DECIMAL(19,4)", 300);

        // ===== Oracle → 瀚高 =====
        // 瀚高基于 PostgreSQL，不支持 Oracle 特有类型（VARCHAR2/NUMBER），需转换为 PG 兼容类型
        addRule("ORACLE", "HIGHGO", "VARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NVARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "CHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NCHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER(p,s)", "NUMERIC(p,s)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER(p)", "NUMERIC(p)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER", "NUMERIC", 200);
        addRule("ORACLE", "HIGHGO", "NUMBER(1)", "BOOLEAN", 300);
        addRule("ORACLE", "HIGHGO", "DATE", "TIMESTAMP", 300);
        addRule("ORACLE", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 300);
        addRule("ORACLE", "HIGHGO", "CLOB", "TEXT", 300);
        addRule("ORACLE", "HIGHGO", "NCLOB", "TEXT", 300);
        addRule("ORACLE", "HIGHGO", "BLOB", "BYTEA", 300);
        addRule("ORACLE", "HIGHGO", "RAW(n)", "BYTEA", 200);
        addRule("ORACLE", "HIGHGO", "FLOAT", "DOUBLE PRECISION", 200);
        addRule("ORACLE", "HIGHGO", "BINARY_FLOAT", "REAL", 200);
        addRule("ORACLE", "HIGHGO", "BINARY_DOUBLE", "DOUBLE PRECISION", 200);
        addRule("ORACLE", "HIGHGO", "LONG", "TEXT", 200);
        addRule("ORACLE", "HIGHGO", "XMLTYPE", "XML", 200);

        // ===== 瀚高/PostgreSQL → Oracle =====
        addRule("HIGHGO", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("HIGHGO", "ORACLE", "TEXT", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "INTEGER", "NUMBER(10)", 200);
        addRule("HIGHGO", "ORACLE", "BOOLEAN", "NUMBER(1)", 300);
        addRule("HIGHGO", "ORACLE", "BYTEA", "BLOB", 300);
        addRule("HIGHGO", "ORACLE", "UUID", "VARCHAR(36)", 300);
        addRule("HIGHGO", "ORACLE", "JSONB", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "SERIAL", "NUMBER(10)", 300);

        // ===== PostgreSQL → Oracle（同瀚高）=====
        addRule("POSTGRESQL", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("POSTGRESQL", "ORACLE", "TEXT", "CLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "INTEGER", "NUMBER(10)", 200);
        addRule("POSTGRESQL", "ORACLE", "BOOLEAN", "NUMBER(1)", 300);
        addRule("POSTGRESQL", "ORACLE", "BYTEA", "BLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "UUID", "VARCHAR(36)", 300);
        addRule("POSTGRESQL", "ORACLE", "JSONB", "CLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "SERIAL", "NUMBER(10)", 300);
    }

    private void addRule(String srcDbType, String destDbType, String srcType, String destType, int priority) {
        String key = srcDbType + "->" + destDbType;
        TypeRule rule = TypeRule.builder()
                .srcDbType(srcDbType)
                .destDbType(destDbType)
                .srcType(srcType)
                .destType(destType)
                .priority(priority)
                .isSystem(true)
                .build();

        ruleCache.computeIfAbsent(key, k -> new ArrayList<>()).add(rule);

        // 每次添加后按优先级降序排序（确保高优先级规则先匹配）
        ruleCache.get(key).sort((a, b) -> b.getPriority().compareTo(a.getPriority()));
    }
}
