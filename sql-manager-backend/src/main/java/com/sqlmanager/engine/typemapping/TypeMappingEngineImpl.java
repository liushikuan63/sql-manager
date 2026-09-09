package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.TypeMapping;
import com.sqlmanager.mapper.TypeMappingMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.*;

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
 * - 规则缓存在内存中的不可变快照，避免每次映射都查库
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

    @Resource
    private TypeMappingMapper typeMappingMapper;

    /**
     * 规则缓存：key = "SRC_DB_TYPE->DEST_DB_TYPE"，value = 按优先级降序排列的规则列表
     *
     * 内置规则是运行时系统目录；持久化层只加载用户规则，
     * 因而历史种子脚本的展示数据不会意外覆盖经过验证的系统映射。
     */
    private volatile Map<String, List<TypeRule>> ruleCache = Collections.emptyMap();

    /**
     * Temporary cache used only while synchronized reloadRules() is rebuilding
     * a snapshot. Readers always use ruleCache and therefore never observe an
     * empty or partially sorted cache.
     */
    private Map<String, List<TypeRule>> rebuildingRuleCache;

    @PostConstruct
    public void init() {
        reloadRules();
        log.info("类型映射引擎初始化完成，已加载 {} 组规则", ruleCache.size());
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
        Map<String, List<TypeRule>> snapshot = ruleCache;
        List<TypeRule> rules = snapshot.get(cacheKey);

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
                SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                        destType, destDbType, false);
                if (!validation.isValid()) {
                    log.warn("跳过不安全或未解析的目标类型规则: ruleId={}, destType={}, reason={}",
                            rule.getId(), destType, validation.getReason());
                    continue;
                }
                boolean paramTransfer = hasWildcardParam(rule.getDestType());

                log.debug("类型映射命中: {} [{}] → {} [rule={}, priority={}]",
                        srcTypeExpr, srcDbType, validation.getNormalized(), rule.getSrcType(), rule.getPriority());

                return TypeMatchResult.success(rule, validation.getNormalized(), paramTransfer);
            }
        }

        // 所有规则均未命中：fail-safe 策略保留原始类型，由 DDL 生成阶段最终校验；
        // 不在此处抛异常，避免单个列的类型缺失阻断整表元数据采集
        log.warn("类型 {} 未命中任何规则 ({} → {})，保留原始类型", srcTypeExpr, srcDbType, destDbType);
        return TypeMatchResult.fail("未匹配到规则: " + srcTypeExpr);
    }

    @Override
    public synchronized void reloadRules() {
        Map<String, List<TypeRule>> rebuilt = new HashMap<>();
        rebuildingRuleCache = rebuilt;
        try {
            loadBuiltinRules();
            loadPersistentRules();
            ruleCache = freezeRuleCache(rebuilt);
            log.info("类型映射规则缓存已刷新，共 {} 组规则", ruleCache.size());
        } finally {
            rebuildingRuleCache = null;
        }
    }

    /**
     * 读取用户保存的规则。系统规则仍以经过版本控制的内置目录为准，避免历史种子中
     * 不完整或过时的系统展示项改变任务执行语义。数据库不可用或尚未初始化时保留内置
     * 规则，确保引擎不会因管理规则加载失败而把源类型直接透传到目标库。
     */
    private void loadPersistentRules() {
        if (typeMappingMapper == null) {
            return;
        }
        try {
            List<TypeMapping> mappings = typeMappingMapper.selectList(null);
            if (mappings == null) {
                return;
            }
            int loaded = 0;
            for (TypeMapping mapping : mappings) {
                if (Integer.valueOf(1).equals(mapping.getIsSystem())) {
                    continue;
                }
                if (mapping.getSrcDbType() == null || mapping.getDestDbType() == null
                        || mapping.getSrcType() == null || mapping.getDestType() == null) {
                    log.warn("跳过不完整的持久类型映射: id={}", mapping.getId());
                    continue;
                }
                SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                        mapping.getDestType(), mapping.getDestDbType(), true);
                if (!validation.isValid()) {
                    log.warn("跳过不安全的持久类型映射: id={}, reason={}", mapping.getId(), validation.getReason());
                    continue;
                }
                addRule(TypeRule.builder()
                        .id(mapping.getId())
                        .srcDbType(mapping.getSrcDbType())
                        .destDbType(mapping.getDestDbType())
                        .srcType(mapping.getSrcType())
                        .destType(validation.getNormalized())
                        .priority(mapping.getPriority() != null ? mapping.getPriority() : 100)
                        .isSystem(mapping.getIsSystem() != null && mapping.getIsSystem() == 1)
                        .build());
                loaded++;
            }
            log.info("已加载 {} 条持久类型映射规则", loaded);
        } catch (Exception e) {
            log.warn("加载持久类型映射规则失败，继续使用内置规则: {}", e.getMessage());
        }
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
        String destTemplate = rule.getDestType().toUpperCase(Locale.ROOT);

        // Fixed declarations such as NVARCHAR(MAX), DECIMAL(38,0), and
        // INTERVAL DAY(2) TO SECOND(6) must be kept intact. Only templates
        // with n/p/s-style placeholders need expression parsing and rendering.
        if (!hasWildcardParam(destTemplate)) {
            return destTemplate;
        }

        // 解析目标模板
        TypeExpression destExpr = expressionParser.parse(destTemplate);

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
        // v3.8：UROWID/ROWID 映射——Oracle 内部逻辑行标识（IOT 溢出段/表函数临时表列），
        // PG/瀚高无等价类型，按文本保留（UROWID 最长 3950 字节、ROWID 最长 18 字符）；
        // 常规业务表极少使用该类型（多为 Oracle 内部对象，已被 v3.8 采集过滤排除），此规则为防御性映射
        addRule("ORACLE", "HIGHGO", "UROWID", "VARCHAR(3950)", 200);
        addRule("ORACLE", "HIGHGO", "ROWID", "VARCHAR(18)", 200);
        // v3.10：SDO_GEOMETRY 映射——Oracle Spatial 空间类型，PG/瀚高无内置等价类型（PostGIS 未启用），
        // 降级为 TEXT：DataConverter 将 Struct 的 attributes 数组文本序列化写入，保证空间数据不丢；
        // 若目标库启用 PostGIS 可后续升级为 GEOMETRY 精确映射
        addRule("ORACLE", "HIGHGO", "SDO_GEOMETRY", "TEXT", 200);

        // ===== 瀚高/PostgreSQL → Oracle =====
        addRule("HIGHGO", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("HIGHGO", "ORACLE", "TEXT", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "INTEGER", "NUMBER(10)", 200);
        addRule("HIGHGO", "ORACLE", "BOOLEAN", "NUMBER(1)", 300);
        addRule("HIGHGO", "ORACLE", "BYTEA", "BLOB", 300);
        addRule("HIGHGO", "ORACLE", "UUID", "VARCHAR(36)", 300);
        addRule("HIGHGO", "ORACLE", "JSONB", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "SERIAL", "NUMBER(10)", 300);

        // ===== Oracle → PostgreSQL（同瀚高，v3.8 补充 UROWID/ROWID）=====
        addRule("ORACLE", "POSTGRESQL", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("ORACLE", "POSTGRESQL", "NUMBER", "NUMERIC", 100);
        addRule("ORACLE", "POSTGRESQL", "UROWID", "VARCHAR(3950)", 200);
        addRule("ORACLE", "POSTGRESQL", "ROWID", "VARCHAR(18)", 200);
        addRule("ORACLE", "POSTGRESQL", "SDO_GEOMETRY", "TEXT", 200);

        // ===== Oracle → MySQL（v3.8 补充 UROWID/ROWID）=====
        addRule("ORACLE", "MYSQL", "UROWID", "VARCHAR(3950)", 200);
        addRule("ORACLE", "MYSQL", "ROWID", "VARCHAR(18)", 200);
        addRule("ORACLE", "MYSQL", "SDO_GEOMETRY", "LONGTEXT", 200);

        // ===== PostgreSQL → Oracle（同瀚高）=====
        addRule("POSTGRESQL", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("POSTGRESQL", "ORACLE", "TEXT", "CLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "INTEGER", "NUMBER(10)", 200);
        addRule("POSTGRESQL", "ORACLE", "BOOLEAN", "NUMBER(1)", 300);
        addRule("POSTGRESQL", "ORACLE", "BYTEA", "BLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "UUID", "VARCHAR(36)", 300);
        addRule("POSTGRESQL", "ORACLE", "JSONB", "CLOB", 300);
        addRule("POSTGRESQL", "ORACLE", "SERIAL", "NUMBER(10)", 300);

        // ===== MySQL → HighGo (PostgreSQL 内核，同 PG 规则) =====
        addRule("MYSQL", "HIGHGO", "TINYINT(1)", "BOOLEAN", 300);
        addRule("MYSQL", "HIGHGO", "TINYINT", "SMALLINT", 200);
        addRule("MYSQL", "HIGHGO", "SMALLINT", "SMALLINT", 200);
        addRule("MYSQL", "HIGHGO", "MEDIUMINT", "INTEGER", 200);
        addRule("MYSQL", "HIGHGO", "INT", "INTEGER", 100);
        addRule("MYSQL", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("MYSQL", "HIGHGO", "FLOAT", "REAL", 200);
        addRule("MYSQL", "HIGHGO", "DOUBLE", "DOUBLE PRECISION", 200);
        addRule("MYSQL", "HIGHGO", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("MYSQL", "HIGHGO", "DATETIME", "TIMESTAMP", 300);
        addRule("MYSQL", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("MYSQL", "HIGHGO", "DATE", "DATE", 200);
        addRule("MYSQL", "HIGHGO", "TIME", "TIME", 200);
        addRule("MYSQL", "HIGHGO", "YEAR", "SMALLINT", 200);
        addRule("MYSQL", "HIGHGO", "CHAR(n)", "CHAR(n)", 200);
        addRule("MYSQL", "HIGHGO", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("MYSQL", "HIGHGO", "TINYTEXT", "TEXT", 200);
        addRule("MYSQL", "HIGHGO", "TEXT", "TEXT", 200);
        addRule("MYSQL", "HIGHGO", "MEDIUMTEXT", "TEXT", 200);
        addRule("MYSQL", "HIGHGO", "LONGTEXT", "TEXT", 200);
        addRule("MYSQL", "HIGHGO", "TINYBLOB", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "BLOB", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "MEDIUMBLOB", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "LONGBLOB", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "JSON", "JSONB", 300);
        addRule("MYSQL", "HIGHGO", "ENUM", "VARCHAR(255)", 300);
        addRule("MYSQL", "HIGHGO", "SET", "VARCHAR(255)", 300);
        addRule("MYSQL", "HIGHGO", "BINARY(n)", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "VARBINARY(n)", "BYTEA", 200);

        // ===== PostgreSQL → MySQL =====
        addRule("POSTGRESQL", "MYSQL", "INTEGER", "INT", 100);
        addRule("POSTGRESQL", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("POSTGRESQL", "MYSQL", "SMALLINT", "SMALLINT", 100);
        addRule("POSTGRESQL", "MYSQL", "BOOLEAN", "TINYINT(1)", 300);
        addRule("POSTGRESQL", "MYSQL", "REAL", "FLOAT", 200);
        addRule("POSTGRESQL", "MYSQL", "DOUBLE PRECISION", "DOUBLE", 200);
        addRule("POSTGRESQL", "MYSQL", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("POSTGRESQL", "MYSQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("POSTGRESQL", "MYSQL", "CHAR(n)", "CHAR(n)", 200);
        addRule("POSTGRESQL", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("POSTGRESQL", "MYSQL", "BYTEA", "BLOB", 200);
        addRule("POSTGRESQL", "MYSQL", "TIMESTAMP", "DATETIME", 300);
        addRule("POSTGRESQL", "MYSQL", "DATE", "DATE", 200);
        addRule("POSTGRESQL", "MYSQL", "TIME", "TIME", 200);
        addRule("POSTGRESQL", "MYSQL", "JSONB", "JSON", 300);
        addRule("POSTGRESQL", "MYSQL", "UUID", "VARCHAR(36)", 300);
        addRule("POSTGRESQL", "MYSQL", "SERIAL", "INT AUTO_INCREMENT", 300);
        addRule("POSTGRESQL", "MYSQL", "BIGSERIAL", "BIGINT AUTO_INCREMENT", 300);
        addRule("POSTGRESQL", "MYSQL", "MONEY", "DECIMAL(19,4)", 300);

        // ===== PostgreSQL → HighGo（内核一致，类型完全兼容）=====
        addRule("POSTGRESQL", "HIGHGO", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("POSTGRESQL", "HIGHGO", "TEXT", "TEXT", 200);
        addRule("POSTGRESQL", "HIGHGO", "INTEGER", "INTEGER", 100);
        addRule("POSTGRESQL", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("POSTGRESQL", "HIGHGO", "BOOLEAN", "BOOLEAN", 100);
        addRule("POSTGRESQL", "HIGHGO", "BYTEA", "BYTEA", 100);
        addRule("POSTGRESQL", "HIGHGO", "NUMERIC(p,s)", "NUMERIC(p,s)", 100);
        addRule("POSTGRESQL", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 100);
        addRule("POSTGRESQL", "HIGHGO", "JSONB", "JSONB", 100);
        addRule("POSTGRESQL", "HIGHGO", "UUID", "UUID", 100);
        addRule("POSTGRESQL", "HIGHGO", "SERIAL", "SERIAL", 100);
        addRule("POSTGRESQL", "HIGHGO", "BIGSERIAL", "BIGSERIAL", 100);

        // ===== SQL Server → PostgreSQL/HighGo =====
        addRule("SQLSERVER", "POSTGRESQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "POSTGRESQL", "NVARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "POSTGRESQL", "CHAR(n)", "CHAR(n)", 200);
        addRule("SQLSERVER", "POSTGRESQL", "NCHAR(n)", "CHAR(n)", 200);
        addRule("SQLSERVER", "POSTGRESQL", "TEXT", "TEXT", 200);
        addRule("SQLSERVER", "POSTGRESQL", "NTEXT", "TEXT", 200);
        addRule("SQLSERVER", "POSTGRESQL", "INT", "INTEGER", 100);
        addRule("SQLSERVER", "POSTGRESQL", "BIGINT", "BIGINT", 100);
        addRule("SQLSERVER", "POSTGRESQL", "SMALLINT", "SMALLINT", 100);
        addRule("SQLSERVER", "POSTGRESQL", "TINYINT", "SMALLINT", 200);
        addRule("SQLSERVER", "POSTGRESQL", "BIT", "BOOLEAN", 300);
        addRule("SQLSERVER", "POSTGRESQL", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("SQLSERVER", "POSTGRESQL", "FLOAT", "DOUBLE PRECISION", 200);
        addRule("SQLSERVER", "POSTGRESQL", "REAL", "REAL", 200);
        addRule("SQLSERVER", "POSTGRESQL", "MONEY", "NUMERIC(19,4)", 300);
        addRule("SQLSERVER", "POSTGRESQL", "SMALLMONEY", "NUMERIC(10,4)", 300);
        addRule("SQLSERVER", "POSTGRESQL", "DATETIME", "TIMESTAMP", 300);
        addRule("SQLSERVER", "POSTGRESQL", "DATETIME2", "TIMESTAMP", 200);
        addRule("SQLSERVER", "POSTGRESQL", "DATE", "DATE", 200);
        addRule("SQLSERVER", "POSTGRESQL", "TIME", "TIME", 200);
        addRule("SQLSERVER", "POSTGRESQL", "SMALLDATETIME", "TIMESTAMP", 200);
        addRule("SQLSERVER", "POSTGRESQL", "UNIQUEIDENTIFIER", "UUID", 300);
        addRule("SQLSERVER", "POSTGRESQL", "IMAGE", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "VARBINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "BINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "XML", "XML", 200);
        addRule("SQLSERVER", "POSTGRESQL", "GEOMETRY", "TEXT", 200);
        addRule("SQLSERVER", "POSTGRESQL", "GEOGRAPHY", "TEXT", 200);
        // SQL Server → HighGo（同 PostgreSQL）
        addRule("SQLSERVER", "HIGHGO", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "NVARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "INT", "INTEGER", 100);
        addRule("SQLSERVER", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("SQLSERVER", "HIGHGO", "BIT", "BOOLEAN", 300);
        addRule("SQLSERVER", "HIGHGO", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("SQLSERVER", "HIGHGO", "DATETIME", "TIMESTAMP", 300);
        addRule("SQLSERVER", "HIGHGO", "UNIQUEIDENTIFIER", "UUID", 300);
        addRule("SQLSERVER", "HIGHGO", "IMAGE", "BYTEA", 200);
        addRule("SQLSERVER", "HIGHGO", "TEXT", "TEXT", 200);
        // SQL Server → Oracle
        addRule("SQLSERVER", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("SQLSERVER", "ORACLE", "NVARCHAR(n)", "NVARCHAR2(n)", 200);
        addRule("SQLSERVER", "ORACLE", "INT", "NUMBER(10)", 200);
        addRule("SQLSERVER", "ORACLE", "BIGINT", "NUMBER(19)", 200);
        addRule("SQLSERVER", "ORACLE", "BIT", "NUMBER(1)", 300);
        addRule("SQLSERVER", "ORACLE", "DECIMAL(p,s)", "NUMBER(p,s)", 200);
        addRule("SQLSERVER", "ORACLE", "FLOAT", "FLOAT", 200);
        addRule("SQLSERVER", "ORACLE", "DATETIME", "DATE", 300);
        addRule("SQLSERVER", "ORACLE", "DATETIME2", "TIMESTAMP", 200);
        addRule("SQLSERVER", "ORACLE", "TEXT", "CLOB", 200);
        addRule("SQLSERVER", "ORACLE", "IMAGE", "BLOB", 200);
        addRule("SQLSERVER", "ORACLE", "UNIQUEIDENTIFIER", "VARCHAR(36)", 300);
        addRule("SQLSERVER", "ORACLE", "MONEY", "NUMBER(19,4)", 300);
        addRule("SQLSERVER", "ORACLE", "XML", "XMLTYPE", 200);
        // SQL Server → MySQL
        addRule("SQLSERVER", "MYSQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "MYSQL", "NVARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "MYSQL", "INT", "INT", 100);
        addRule("SQLSERVER", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("SQLSERVER", "MYSQL", "DECIMAL(p,s)", "DECIMAL(p,s)", 200);
        addRule("SQLSERVER", "MYSQL", "DATETIME", "DATETIME", 200);
        addRule("SQLSERVER", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("SQLSERVER", "MYSQL", "IMAGE", "LONGBLOB", 200);
        addRule("SQLSERVER", "MYSQL", "UNIQUEIDENTIFIER", "VARCHAR(36)", 300);
        addRule("SQLSERVER", "MYSQL", "MONEY", "DECIMAL(19,4)", 300);
        addRule("SQLSERVER", "MYSQL", "XML", "LONGTEXT", 200);

        // ===== 达梦 → PostgreSQL/HighGo =====
        addRule("DAMENG", "POSTGRESQL", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("DAMENG", "POSTGRESQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("DAMENG", "POSTGRESQL", "CHAR(n)", "CHAR(n)", 200);
        addRule("DAMENG", "POSTGRESQL", "NUMBER(p,s)", "NUMERIC(p,s)", 200);
        addRule("DAMENG", "POSTGRESQL", "NUMBER(p)", "NUMERIC(p)", 200);
        addRule("DAMENG", "POSTGRESQL", "NUMBER", "NUMERIC", 100);
        addRule("DAMENG", "POSTGRESQL", "NUMBER(1)", "BOOLEAN", 300);
        addRule("DAMENG", "POSTGRESQL", "DATE", "TIMESTAMP", 300);
        addRule("DAMENG", "POSTGRESQL", "TIMESTAMP", "TIMESTAMP", 300);
        addRule("DAMENG", "POSTGRESQL", "CLOB", "TEXT", 300);
        addRule("DAMENG", "POSTGRESQL", "BLOB", "BYTEA", 300);
        addRule("DAMENG", "POSTGRESQL", "TEXT", "TEXT", 200);
        addRule("DAMENG", "POSTGRESQL", "IMAGE", "BYTEA", 200);
        addRule("DAMENG", "POSTGRESQL", "BINARY", "BYTEA", 200);
        addRule("DAMENG", "POSTGRESQL", "VARBINARY", "BYTEA", 200);
        addRule("DAMENG", "POSTGRESQL", "BIT", "BOOLEAN", 300);
        addRule("DAMENG", "POSTGRESQL", "INT", "INTEGER", 100);
        addRule("DAMENG", "POSTGRESQL", "BIGINT", "BIGINT", 100);
        addRule("DAMENG", "POSTGRESQL", "SMALLINT", "SMALLINT", 100);
        addRule("DAMENG", "POSTGRESQL", "TINYINT", "SMALLINT", 200);
        addRule("DAMENG", "POSTGRESQL", "FLOAT", "DOUBLE PRECISION", 200);
        addRule("DAMENG", "POSTGRESQL", "DOUBLE", "DOUBLE PRECISION", 200);
        addRule("DAMENG", "POSTGRESQL", "REAL", "REAL", 200);
        addRule("DAMENG", "POSTGRESQL", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("DAMENG", "POSTGRESQL", "XMLTYPE", "XML", 200);
        // 达梦 → HighGo（同 PostgreSQL）
        addRule("DAMENG", "HIGHGO", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("DAMENG", "HIGHGO", "NUMBER(p,s)", "NUMERIC(p,s)", 200);
        addRule("DAMENG", "HIGHGO", "NUMBER", "NUMERIC", 100);
        addRule("DAMENG", "HIGHGO", "DATE", "TIMESTAMP", 300);
        addRule("DAMENG", "HIGHGO", "CLOB", "TEXT", 300);
        addRule("DAMENG", "HIGHGO", "BLOB", "BYTEA", 300);
        addRule("DAMENG", "HIGHGO", "INT", "INTEGER", 100);
        addRule("DAMENG", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("DAMENG", "HIGHGO", "BIT", "BOOLEAN", 300);
        // 达梦 → MySQL
        addRule("DAMENG", "MYSQL", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("DAMENG", "MYSQL", "NUMBER(p,s)", "DECIMAL(p,s)", 200);
        addRule("DAMENG", "MYSQL", "NUMBER", "DECIMAL(38,0)", 100);
        addRule("DAMENG", "MYSQL", "NUMBER(1)", "TINYINT(1)", 300);
        addRule("DAMENG", "MYSQL", "DATE", "DATETIME", 300);
        addRule("DAMENG", "MYSQL", "TIMESTAMP", "DATETIME(3)", 200);
        addRule("DAMENG", "MYSQL", "CLOB", "LONGTEXT", 100);
        addRule("DAMENG", "MYSQL", "BLOB", "LONGBLOB", 100);
        addRule("DAMENG", "MYSQL", "INT", "INT", 100);
        addRule("DAMENG", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("DAMENG", "MYSQL", "BIT", "TINYINT(1)", 300);
        // 达梦 → Oracle（内核相近，直接映射）
        addRule("DAMENG", "ORACLE", "VARCHAR2(n)", "VARCHAR2(n)", 200);
        addRule("DAMENG", "ORACLE", "NUMBER(p,s)", "NUMBER(p,s)", 200);
        addRule("DAMENG", "ORACLE", "NUMBER", "NUMBER", 100);
        addRule("DAMENG", "ORACLE", "DATE", "DATE", 200);
        addRule("DAMENG", "ORACLE", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("DAMENG", "ORACLE", "CLOB", "CLOB", 100);
        addRule("DAMENG", "ORACLE", "BLOB", "BLOB", 100);
        addRule("DAMENG", "ORACLE", "INT", "NUMBER(10)", 200);
        addRule("DAMENG", "ORACLE", "BIGINT", "NUMBER(19)", 200);
        addRule("DAMENG", "ORACLE", "BIT", "NUMBER(1)", 300);
        addRule("DAMENG", "ORACLE", "TEXT", "CLOB", 200);
        addRule("DAMENG", "ORACLE", "IMAGE", "BLOB", 200);

        // ===== MySQL → Oracle =====
        addRule("MYSQL", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("MYSQL", "ORACLE", "TINYINT(1)", "NUMBER(1)", 300);
        addRule("MYSQL", "ORACLE", "TINYINT", "NUMBER(3)", 200);
        addRule("MYSQL", "ORACLE", "SMALLINT", "NUMBER(5)", 200);
        addRule("MYSQL", "ORACLE", "MEDIUMINT", "NUMBER(7)", 200);
        addRule("MYSQL", "ORACLE", "INT", "NUMBER(10)", 200);
        addRule("MYSQL", "ORACLE", "BIGINT", "NUMBER(19)", 200);
        addRule("MYSQL", "ORACLE", "FLOAT", "FLOAT", 200);
        addRule("MYSQL", "ORACLE", "DOUBLE", "FLOAT", 200);
        addRule("MYSQL", "ORACLE", "DECIMAL(p,s)", "NUMBER(p,s)", 200);
        addRule("MYSQL", "ORACLE", "DATETIME", "DATE", 300);
        addRule("MYSQL", "ORACLE", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("MYSQL", "ORACLE", "DATE", "DATE", 200);
        addRule("MYSQL", "ORACLE", "TIME", "INTERVAL DAY(2) TO SECOND(6)", 200);
        addRule("MYSQL", "ORACLE", "YEAR", "NUMBER(4)", 200);
        addRule("MYSQL", "ORACLE", "CHAR(n)", "CHAR(n)", 200);
        addRule("MYSQL", "ORACLE", "TINYTEXT", "CLOB", 200);
        addRule("MYSQL", "ORACLE", "TEXT", "CLOB", 200);
        addRule("MYSQL", "ORACLE", "MEDIUMTEXT", "CLOB", 200);
        addRule("MYSQL", "ORACLE", "LONGTEXT", "CLOB", 200);
        addRule("MYSQL", "ORACLE", "TINYBLOB", "BLOB", 200);
        addRule("MYSQL", "ORACLE", "BLOB", "BLOB", 200);
        addRule("MYSQL", "ORACLE", "MEDIUMBLOB", "BLOB", 200);
        addRule("MYSQL", "ORACLE", "LONGBLOB", "BLOB", 200);
        addRule("MYSQL", "ORACLE", "JSON", "CLOB", 200);
        addRule("MYSQL", "ORACLE", "ENUM", "VARCHAR(255)", 300);
        addRule("MYSQL", "ORACLE", "SET", "VARCHAR(255)", 300);

        // ===== HighGo → MySQL =====
        addRule("HIGHGO", "MYSQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("HIGHGO", "MYSQL", "INTEGER", "INT", 100);
        addRule("HIGHGO", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("HIGHGO", "MYSQL", "BOOLEAN", "TINYINT(1)", 300);
        addRule("HIGHGO", "MYSQL", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("HIGHGO", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("HIGHGO", "MYSQL", "BYTEA", "BLOB", 200);
        addRule("HIGHGO", "MYSQL", "TIMESTAMP", "DATETIME", 300);
        addRule("HIGHGO", "MYSQL", "DATE", "DATE", 200);
        addRule("HIGHGO", "MYSQL", "JSONB", "JSON", 300);
        addRule("HIGHGO", "MYSQL", "UUID", "VARCHAR(36)", 300);
        addRule("HIGHGO", "MYSQL", "SERIAL", "INT AUTO_INCREMENT", 300);
        addRule("HIGHGO", "MYSQL", "BIGSERIAL", "BIGINT AUTO_INCREMENT", 300);
        // HighGo → Oracle
        addRule("HIGHGO", "ORACLE", "VARCHAR(n)", "VARCHAR2(n)", 200);
        addRule("HIGHGO", "ORACLE", "INTEGER", "NUMBER(10)", 200);
        addRule("HIGHGO", "ORACLE", "BIGINT", "NUMBER(19)", 200);
        addRule("HIGHGO", "ORACLE", "BOOLEAN", "NUMBER(1)", 300);
        addRule("HIGHGO", "ORACLE", "NUMERIC(p,s)", "NUMBER(p,s)", 200);
        addRule("HIGHGO", "ORACLE", "TEXT", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "BYTEA", "BLOB", 300);
        addRule("HIGHGO", "ORACLE", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("HIGHGO", "ORACLE", "DATE", "DATE", 200);
        addRule("HIGHGO", "ORACLE", "JSONB", "CLOB", 300);
        addRule("HIGHGO", "ORACLE", "UUID", "VARCHAR(36)", 300);
        addRule("HIGHGO", "ORACLE", "SERIAL", "NUMBER(10)", 300);
        addRule("HIGHGO", "ORACLE", "BIGSERIAL", "NUMBER(19)", 300);

        // ===== PostgreSQL → SQL Server =====
        addRule("POSTGRESQL", "SQLSERVER", "VARCHAR(n)", "NVARCHAR(n)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TEXT", "NVARCHAR(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "INTEGER", "INT", 100);
        addRule("POSTGRESQL", "SQLSERVER", "BIGINT", "BIGINT", 100);
        addRule("POSTGRESQL", "SQLSERVER", "BOOLEAN", "BIT", 300);
        addRule("POSTGRESQL", "SQLSERVER", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TIMESTAMP", "DATETIME2", 300);
        addRule("POSTGRESQL", "SQLSERVER", "DATE", "DATE", 200);
        addRule("POSTGRESQL", "SQLSERVER", "BYTEA", "VARBINARY(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "UUID", "UNIQUEIDENTIFIER", 300);
        addRule("POSTGRESQL", "SQLSERVER", "JSONB", "NVARCHAR(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "XML", "XML", 200);
        addRule("POSTGRESQL", "SQLSERVER", "MONEY", "MONEY", 200);
        addRule("POSTGRESQL", "SQLSERVER", "REAL", "REAL", 200);
        addRule("POSTGRESQL", "SQLSERVER", "DOUBLE PRECISION", "FLOAT(53)", 200);
    }

    private void addRule(String srcDbType, String destDbType, String srcType, String destType, int priority) {
        addRule(TypeRule.builder()
                .srcDbType(srcDbType)
                .destDbType(destDbType)
                .srcType(srcType)
                .destType(destType)
                .priority(priority)
                .isSystem(true)
                .build());
    }

    private void addRule(TypeRule rule) {
        SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                rule.getDestType(), rule.getDestDbType(), true);
        if (!validation.isValid()) {
            log.error("跳过不安全的内置或持久类型规则: source={} target={} destType={} reason={}",
                    rule.getSrcDbType(), rule.getDestDbType(), rule.getDestType(), validation.getReason());
            return;
        }
        rule.setDestType(validation.getNormalized());
        String key = rule.getSrcDbType().toUpperCase() + "->" + rule.getDestDbType().toUpperCase();

        Map<String, List<TypeRule>> target = rebuildingRuleCache;
        if (target == null) {
            throw new IllegalStateException("类型映射规则只能在刷新快照时加载");
        }
        target.computeIfAbsent(key, k -> new ArrayList<>()).add(rule);

        // 高优先级优先；同优先级时用户规则优先于系统规则；用户规则再按较新的 id 优先。
        target.get(key).sort((a, b) -> {
            int priorityCompare = Integer.compare(
                    b.getPriority() != null ? b.getPriority() : 100,
                    a.getPriority() != null ? a.getPriority() : 100);
            if (priorityCompare != 0) {
                return priorityCompare;
            }
            int systemCompare = Boolean.compare(Boolean.TRUE.equals(a.getIsSystem()), Boolean.TRUE.equals(b.getIsSystem()));
            if (systemCompare != 0) {
                return systemCompare;
            }
            long aId = a.getId() != null ? a.getId() : Long.MIN_VALUE;
            long bId = b.getId() != null ? b.getId() : Long.MIN_VALUE;
            return Long.compare(bId, aId);
        });
    }

    private Map<String, List<TypeRule>> freezeRuleCache(Map<String, List<TypeRule>> mutableCache) {
        Map<String, List<TypeRule>> frozen = new HashMap<>();
        for (Map.Entry<String, List<TypeRule>> entry : mutableCache.entrySet()) {
            frozen.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
        }
        return Collections.unmodifiableMap(frozen);
    }
}
