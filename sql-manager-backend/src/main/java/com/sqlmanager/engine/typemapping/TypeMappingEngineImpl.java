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

    private static final int DEFAULT_CUSTOM_PRIORITY = 400;
    private static final int SQL_SERVER_MAX_UNICODE_LENGTH = 4000;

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
        if (srcDbType == null || srcDbType.trim().isEmpty()
                || destDbType == null || destDbType.trim().isEmpty()) {
            return TypeMatchResult.fail("源数据库类型和目标数据库类型不能为空");
        }
        if (srcColumn == null) {
            return TypeMatchResult.fail("源列元数据不能为空");
        }

        String sourceDatabase = srcDbType.trim().toUpperCase(Locale.ROOT);
        String destinationDatabase = destDbType.trim().toUpperCase(Locale.ROOT);
        // Built-in rules use canonical driver-independent names. Persisted
        // custom rules also get a chance to match the original declaration so
        // upgrades do not silently invalidate rules such as int4 or tinyint(1).
        String srcTypeExpr = buildSrcTypeExpr(sourceDatabase, srcColumn);
        String customSrcTypeExpr = buildCustomSrcTypeExpr(srcColumn);

        // 获取规则列表
        String cacheKey = sourceDatabase + "->" + destinationDatabase;
        Map<String, List<TypeRule>> snapshot = ruleCache;
        List<TypeRule> rules = snapshot.get(cacheKey);

        // 按优先级从高到低遍历规则（规则表已在 addRule 时按 priority DESC 排序，
        // 三级优先级语义：同一源类型可命中多条规则，高优先级规则先匹配，
        // 例如 BIT(1) 同时命中 BIT(n) 与 BIT(1)，精确语义规则应使用更高优先级）
        if (rules != null) {
            for (TypeRule rule : rules) {
                String matchedSourceExpression = null;
                if (!Boolean.TRUE.equals(rule.getIsSystem())
                        && expressionParser.matches(rule.getSrcType(), customSrcTypeExpr)) {
                    matchedSourceExpression = customSrcTypeExpr;
                } else if (expressionParser.matches(rule.getSrcType(), srcTypeExpr)) {
                    matchedSourceExpression = srcTypeExpr;
                }
                if (matchedSourceExpression == null) {
                    continue;
                }
                // 命中规则，执行参数替换
                String destType = resolveDestType(rule, srcColumn, matchedSourceExpression);
                SqlTypeExpressionValidator.ValidationResult validation = SqlTypeExpressionValidator.validate(
                        destType, destinationDatabase, false);
                if (!validation.isValid()) {
                    log.warn("跳过不安全或未解析的目标类型规则: ruleId={}, destType={}, reason={}",
                            rule.getId(), destType, validation.getReason());
                    continue;
                }
                boolean paramTransfer = hasWildcardParam(rule.getDestType());

                log.debug("类型映射命中: {} [{}] → {} [rule={}, priority={}]",
                        matchedSourceExpression, sourceDatabase, validation.getNormalized(),
                        rule.getSrcType(), rule.getPriority());

                return TypeMatchResult.success(rule, validation.getNormalized(), paramTransfer);
            }
        }

        if (sourceDatabase.equals(destinationDatabase)) {
            if ("MYSQL".equals(sourceDatabase) && ("ENUM".equals(srcTypeExpr) || "SET".equals(srcTypeExpr))) {
                return TypeMatchResult.fail("同库 ENUM/SET 需要显式的安全目标类型映射");
            }
            SqlTypeExpressionValidator.ValidationResult identity = SqlTypeExpressionValidator.validate(
                    srcTypeExpr, destinationDatabase, false);
            if (identity.isValid()) {
                TypeRule identityRule = TypeRule.builder()
                        .srcDbType(sourceDatabase)
                        .destDbType(destinationDatabase)
                        .srcType(srcTypeExpr)
                        .destType(identity.getNormalized())
                        .priority(0)
                        .isSystem(true)
                        .build();
                return TypeMatchResult.success(identityRule, identity.getNormalized(), false);
            }
            return TypeMatchResult.fail("同库类型无法安全复用: " + identity.getReason());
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

    @Override
    public List<TypeRuleSnapshot> getRuleSnapshot() {
        Map<String, List<TypeRule>> snapshot = ruleCache;
        List<String> keys = new ArrayList<>(snapshot.keySet());
        Collections.sort(keys);

        List<TypeRuleSnapshot> result = new ArrayList<>();
        for (String key : keys) {
            for (TypeRule rule : snapshot.get(key)) {
                result.add(TypeRuleSnapshot.copyOf(rule));
            }
        }
        return Collections.unmodifiableList(result);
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
                        .priority(mapping.getPriority() != null
                                ? mapping.getPriority() : DEFAULT_CUSTOM_PRIORITY)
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
    private String buildSrcTypeExpr(String srcDbType, ColumnMeta column) {
        return SourceTypeNormalizer.normalize(srcDbType, column);
    }

    private String buildCustomSrcTypeExpr(ColumnMeta column) {
        String original = column.getOriginalTypeName();
        if (original == null || original.trim().isEmpty()) {
            return "UNKNOWN";
        }
        String expression = original.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (expression.contains("(")) {
            return expression;
        }

        Integer jdbcType = column.getJdbcType();
        Integer precision = column.getPrecision();
        Integer scale = column.getScale();
        if (jdbcType != null && (jdbcType == java.sql.Types.DECIMAL || jdbcType == java.sql.Types.NUMERIC)
                && precision != null && precision > 0) {
            return scale == null ? expression + "(" + precision + ")"
                    : expression + "(" + precision + "," + scale + ")";
        }
        if (jdbcType != null && (jdbcType == java.sql.Types.CHAR || jdbcType == java.sql.Types.VARCHAR
                || jdbcType == java.sql.Types.LONGVARCHAR || jdbcType == java.sql.Types.NCHAR
                || jdbcType == java.sql.Types.NVARCHAR || jdbcType == java.sql.Types.LONGNVARCHAR
                || jdbcType == java.sql.Types.BINARY || jdbcType == java.sql.Types.VARBINARY)
                && column.getCharMaxLength() != null && column.getCharMaxLength() > 0) {
            return expression + "(" + column.getCharMaxLength() + ")";
        }
        return expression;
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
    private String resolveDestType(TypeRule rule, ColumnMeta srcColumn, String srcTypeExpr) {
        String destTemplate = rule.getDestType().toUpperCase(Locale.ROOT);

        String mysqlFloat = resolveBuiltInMySqlFloat(rule, srcTypeExpr);
        if (mysqlFloat != null) {
            return mysqlFloat;
        }

        // Fixed declarations such as NVARCHAR(MAX), DECIMAL(38,0), and
        // INTERVAL DAY(2) TO SECOND(6) must be kept intact. Only templates
        // with n/p/s-style placeholders need expression parsing and rendering.
        if (!hasWildcardParam(destTemplate)) {
            return destTemplate;
        }

        // 解析目标模板
        TypeExpression destExpr = expressionParser.parse(destTemplate);

        // 获取源列的实际参数值
        TypeExpression normalizedSource = expressionParser.parse(srcTypeExpr);
        Integer actualParam1 = normalizedSource.getParam1() != null
                ? normalizedSource.getParam1() : getActualParam1(srcColumn);
        Integer actualParam2 = normalizedSource.getParam2() != null
                ? normalizedSource.getParam2() : getActualParam2(srcColumn);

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

        if (isBuiltInSqlServerUnicodeTemplate(rule, destExpr) && resolvedParam1 != null) {
            // Source VARCHAR/CHAR lengths are character counts. SQL Server's N-types use
            // UTF-16 code units, so a supplementary character can consume two units.
            long requiredCodeUnits = (long) resolvedParam1 * 2L;
            if (requiredCodeUnits > SQL_SERVER_MAX_UNICODE_LENGTH) {
                return "NVARCHAR(MAX)";
            }
            resolvedParam1 = (int) requiredCodeUnits;
            if ("NCHAR".equals(destExpr.getBaseType())) {
                // Expanding NCHAR changes fixed-width padding semantics. A source
                // CHAR(10) becoming NCHAR(20) appends ten new spaces. NVARCHAR
                // preserves the full UTF-16 capacity without inventing padding.
                return "NVARCHAR(" + resolvedParam1 + ")";
            }
        }

        String scaleAdjusted = resolveScaleExceedingPrecision(rule, destExpr, resolvedParam1, resolvedParam2);
        if (scaleAdjusted != null) {
            return scaleAdjusted;
        }
        return destExpr.renderWith(resolvedParam1, resolvedParam2);
    }

    /**
     * Oracle/达梦的 {@code NUMBER(p,s)} 允许小数位大于精度（如 NUMBER(4,5) 表示纯小数）。
     * MySQL、SQL Server 和达梦目标都要求 {@code scale<=precision}。与其让引擎跳过整条规则、
     * 由单参兜底把 (4,5) 降级为零小数造成静默截断，不如按 {@code p'=s} 生成等容量声明：
     * NUMBER(5,5) 与 NUMBER(4,5) 的可取值集合一致，且在所有严格目标上合法。
     */
    private String resolveScaleExceedingPrecision(TypeRule rule, TypeExpression destination,
                                                  Integer resolvedParam1, Integer resolvedParam2) {
        if (!Boolean.TRUE.equals(rule.getIsSystem())
                || resolvedParam1 == null || resolvedParam2 == null
                || resolvedParam2 <= resolvedParam1) {
            return null;
        }
        String baseType = destination.getBaseType();
        if (!"NUMBER".equals(baseType) && !"DECIMAL".equals(baseType) && !"NUMERIC".equals(baseType)) {
            return null;
        }
        switch (rule.getDestDbType().toUpperCase(Locale.ROOT)) {
            case "MYSQL":
            case "SQLSERVER":
            case "DAMENG":
                return baseType + "(" + resolvedParam2 + "," + resolvedParam2 + ")";
            default:
                return null;
        }
    }

    private String resolveBuiltInMySqlFloat(TypeRule rule, String sourceExpression) {
        if (!Boolean.TRUE.equals(rule.getIsSystem())
                || !"MYSQL".equalsIgnoreCase(rule.getSrcDbType())) {
            return null;
        }
        TypeExpression source = expressionParser.parse(sourceExpression);
        if (!"FLOAT".equals(source.getBaseType()) || source.getParam1() == null) {
            return null;
        }
        boolean doublePrecision = source.getParam1() >= 25;
        switch (rule.getDestDbType().toUpperCase(Locale.ROOT)) {
            case "POSTGRESQL":
            case "HIGHGO":
                return doublePrecision ? "DOUBLE PRECISION" : "REAL";
            case "SQLSERVER":
                return doublePrecision ? "FLOAT(53)" : "REAL";
            case "ORACLE":
                return doublePrecision ? "BINARY_DOUBLE" : "BINARY_FLOAT";
            case "DAMENG":
                // 达梦 DOUBLE 即 8 字节双精度，REAL 即 4 字节单精度
                return doublePrecision ? "DOUBLE" : "REAL";
            default:
                return null;
        }
    }

    private boolean isBuiltInSqlServerUnicodeTemplate(TypeRule rule, TypeExpression destination) {
        return Boolean.TRUE.equals(rule.getIsSystem())
                && "SQLSERVER".equalsIgnoreCase(rule.getDestDbType())
                && ("NVARCHAR".equals(destination.getBaseType())
                || "NCHAR".equals(destination.getBaseType()));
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
        if (column.getScale() != null && column.getScale() >= 0) {
            return column.getScale();
        }
        return null;
    }

    /**
     * 判断目标类型模板是否包含通配符参数
     */
    private boolean hasWildcardParam(String destType) {
        // A template can mix placeholders and fixed values, for example
        // DECIMAL(p,0) or DECIMAL(38,s). MAX and CHAR/BYTE stay fixed modifiers.
        return destType.toUpperCase(Locale.ROOT).matches(
                ".*\\([^)]*\\b(?:N|P|S|LEN|LENGTH)\\b[^)]*\\).*");
    }

    /**
     * 加载内置映射规则（种子数据）
     *
     * 第一期使用硬编码内置规则，阶段二改为从 t_type_mapping 表加载。
     * 规则来源于需求文档第 7 节的 6 条主流路径种子数据。
     *
     * 优先级设计（三级匹配策略，参考金仓 KDT）：
     * 1. 精确类型匹配优先（如 BIT(1) → BOOLEAN，priority=300）
     * 2. 带参数通配匹配次之（如 VARCHAR2(n) → VARCHAR(n)，priority=200）
     * 3. 基类型兜底最后（如 NUMBER → NUMERIC，priority=100）
     */
    private void loadBuiltinRules() {
        // ===== Oracle → MySQL =====
        addRule("ORACLE", "MYSQL", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("ORACLE", "MYSQL", "CLOB", "LONGTEXT", 100);
        addRule("ORACLE", "MYSQL", "NCLOB", "LONGTEXT", 100);
        // An unconstrained Oracle NUMBER has variable scale and exponent. MySQL
        // DECIMAL cannot represent that complete domain, so preserve its canonical
        // decimal text rather than silently forcing scale zero.
        addRule("ORACLE", "MYSQL", "NUMBER", "LONGTEXT", 100);
        addRule("ORACLE", "MYSQL", "NUMBER(p)", "DECIMAL(p,0)", 200);
        addRule("ORACLE", "MYSQL", "NUMBER(p,s)", "DECIMAL(p,s)", 300);
        addRule("ORACLE", "MYSQL", "DATE", "DATETIME", 300);
        addRule("ORACLE", "MYSQL", "TIMESTAMP", "DATETIME(6)", 200);
        addRule("ORACLE", "MYSQL", "TIMESTAMP WITH TIME ZONE", "VARCHAR(35)", 300);
        // TIMESTAMP WITH LOCAL TIME ZONE needs the source database/session time
        // zones to reconstruct a value. No cross-database rule is advertised
        // because DataConverter intentionally has no source Connection.
        addRule("ORACLE", "MYSQL", "BLOB", "LONGBLOB", 100);

        // ===== MySQL → PostgreSQL =====
        addRule("MYSQL", "POSTGRESQL", "TINYINT", "SMALLINT", 200);
        addRule("MYSQL", "POSTGRESQL", "TINYINT UNSIGNED", "SMALLINT", 300);
        addRule("MYSQL", "POSTGRESQL", "SMALLINT", "SMALLINT", 200);
        addRule("MYSQL", "POSTGRESQL", "SMALLINT UNSIGNED", "INTEGER", 300);
        addRule("MYSQL", "POSTGRESQL", "MEDIUMINT", "INTEGER", 200);
        addRule("MYSQL", "POSTGRESQL", "MEDIUMINT UNSIGNED", "INTEGER", 300);
        addRule("MYSQL", "POSTGRESQL", "INT", "INTEGER", 100);
        addRule("MYSQL", "POSTGRESQL", "INT UNSIGNED", "BIGINT", 300);
        addRule("MYSQL", "POSTGRESQL", "BIGINT", "BIGINT", 100);
        addRule("MYSQL", "POSTGRESQL", "BIGINT UNSIGNED", "NUMERIC(20,0)", 300);
        addRule("MYSQL", "POSTGRESQL", "FLOAT", "REAL", 200);
        addRule("MYSQL", "POSTGRESQL", "FLOAT(p)", "REAL", 210);
        addRule("MYSQL", "POSTGRESQL", "DOUBLE", "DOUBLE PRECISION", 200);
        addRule("MYSQL", "POSTGRESQL", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("MYSQL", "POSTGRESQL", "NUMERIC(p,s)", "NUMERIC(p,s)", 200);
        addRule("MYSQL", "POSTGRESQL", "DATETIME", "TIMESTAMP", 300);
        addRule("MYSQL", "POSTGRESQL", "DATETIME(p)", "TIMESTAMP(p)", 300);
        addRule("MYSQL", "POSTGRESQL", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("MYSQL", "POSTGRESQL", "TIMESTAMP(p)", "TIMESTAMP(p)", 200);
        addRule("MYSQL", "POSTGRESQL", "DATE", "DATE", 200);
        addRule("MYSQL", "POSTGRESQL", "TIME", "TIME", 200);
        addRule("MYSQL", "POSTGRESQL", "TIME(p)", "TIME(p)", 200);
        addRule("MYSQL", "POSTGRESQL", "YEAR", "SMALLINT", 200);
        addRule("MYSQL", "POSTGRESQL", "CHAR(n)", "CHAR(n)", 200);
        addRule("MYSQL", "POSTGRESQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("MYSQL", "POSTGRESQL", "TINYTEXT", "TEXT", 200);
        addRule("MYSQL", "POSTGRESQL", "TEXT", "TEXT", 200);
        addRule("MYSQL", "POSTGRESQL", "MEDIUMTEXT", "TEXT", 200);
        addRule("MYSQL", "POSTGRESQL", "LONGTEXT", "TEXT", 200);
        addRule("MYSQL", "POSTGRESQL", "TINYBLOB", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "BLOB", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "MEDIUMBLOB", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "LONGBLOB", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "BINARY(n)", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "VARBINARY(n)", "BYTEA", 200);
        addRule("MYSQL", "POSTGRESQL", "BIT(1)", "BOOLEAN", 300);
        addRule("MYSQL", "POSTGRESQL", "BIT(n)", "BIT(n)", 200);
        addRule("MYSQL", "POSTGRESQL", "JSON", "JSONB", 300);
        addRule("MYSQL", "POSTGRESQL", "ENUM", "VARCHAR(255)", 300);
        addRule("MYSQL", "POSTGRESQL", "SET", "TEXT", 300);

        // ===== Oracle → 达梦（DM8，Oracle 兼容方向）=====
        // 达梦 DATE 只保存年月日，而 Oracle DATE 含时分秒；官方迁移文档要求把 Oracle 的
        // date/datetime/timestamp 一律落到达梦 TIMESTAMP，否则时分秒会静默丢失。
        addRule("ORACLE", "DAMENG", "VARCHAR2(n)", "VARCHAR(n)", 200);
        addRule("ORACLE", "DAMENG", "NVARCHAR2(n)", "NVARCHAR2(n)", 200);
        addRule("ORACLE", "DAMENG", "CHAR(n)", "CHAR(n)", 200);
        addRule("ORACLE", "DAMENG", "NCHAR(n)", "NCHAR(n)", 200);
        addRule("ORACLE", "DAMENG", "NUMBER(p,s)", "NUMBER(p,s)", 300);
        addRule("ORACLE", "DAMENG", "NUMBER(p)", "NUMBER(p,0)", 200);
        addRule("ORACLE", "DAMENG", "NUMBER", "NUMBER", 100);
        addRule("ORACLE", "DAMENG", "DATE", "TIMESTAMP", 300);
        addRule("ORACLE", "DAMENG", "TIMESTAMP(p)", "TIMESTAMP(p)", 250);
        addRule("ORACLE", "DAMENG", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("ORACLE", "DAMENG", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 300);
        addRule("ORACLE", "DAMENG", "CLOB", "CLOB", 200);
        addRule("ORACLE", "DAMENG", "NCLOB", "CLOB", 200);
        addRule("ORACLE", "DAMENG", "BLOB", "BLOB", 200);
        // Oracle RAW 在官方迁移文档中明确可用达梦 VARBINARY 代替
        addRule("ORACLE", "DAMENG", "RAW(n)", "VARBINARY(n)", 200);
        addRule("ORACLE", "DAMENG", "LONG", "CLOB", 200);
        addRule("ORACLE", "DAMENG", "FLOAT", "DOUBLE", 200);
        addRule("ORACLE", "DAMENG", "BINARY_FLOAT", "REAL", 200);
        addRule("ORACLE", "DAMENG", "BINARY_DOUBLE", "DOUBLE", 200);
        addRule("ORACLE", "DAMENG", "ROWID", "VARCHAR(18)", 200);
        addRule("ORACLE", "DAMENG", "UROWID", "VARCHAR(3950)", 200);
        // 空间与 XML 类型在达梦侧没有经验证的等价类型（PostGIS 未启用、XMLTYPE 行为待验收），
        // 统一按文本保存结构化内容，避免自定义类型无法创建
        addRule("ORACLE", "DAMENG", "SDO_GEOMETRY", "TEXT", 200);
        addRule("ORACLE", "DAMENG", "XMLTYPE", "TEXT", 200);

        // ===== SQL Server → MySQL =====
        addRule("SQLSERVER", "MYSQL", "BIT", "TINYINT(1)", 300);

        // ===== Oracle → 瀚高 =====
        // 瀚高基于 PostgreSQL，不支持 Oracle 特有类型（VARCHAR2/NUMBER），需转换为 PG 兼容类型
        addRule("ORACLE", "HIGHGO", "VARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NVARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "CHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NCHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER(p,s)", "NUMERIC(p,s)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER(p)", "NUMERIC(p)", 300);
        addRule("ORACLE", "HIGHGO", "NUMBER", "NUMERIC", 200);
        addRule("ORACLE", "HIGHGO", "DATE", "TIMESTAMP", 300);
        addRule("ORACLE", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 300);
        addRule("ORACLE", "HIGHGO", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 300);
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

        // ===== Oracle → PostgreSQL（同瀚高）=====
        addRule("ORACLE", "POSTGRESQL", "VARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "POSTGRESQL", "NVARCHAR2(n)", "VARCHAR(n)", 300);
        addRule("ORACLE", "POSTGRESQL", "CHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "POSTGRESQL", "NCHAR(n)", "CHAR(n)", 300);
        addRule("ORACLE", "POSTGRESQL", "NUMBER(p,s)", "NUMERIC(p,s)", 300);
        addRule("ORACLE", "POSTGRESQL", "NUMBER(p)", "NUMERIC(p)", 300);
        addRule("ORACLE", "POSTGRESQL", "NUMBER", "NUMERIC", 200);
        addRule("ORACLE", "POSTGRESQL", "DATE", "TIMESTAMP", 300);
        addRule("ORACLE", "POSTGRESQL", "TIMESTAMP", "TIMESTAMP", 300);
        addRule("ORACLE", "POSTGRESQL", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 300);
        addRule("ORACLE", "POSTGRESQL", "CLOB", "TEXT", 300);
        addRule("ORACLE", "POSTGRESQL", "NCLOB", "TEXT", 300);
        addRule("ORACLE", "POSTGRESQL", "BLOB", "BYTEA", 300);
        addRule("ORACLE", "POSTGRESQL", "RAW(n)", "BYTEA", 200);
        addRule("ORACLE", "POSTGRESQL", "FLOAT", "DOUBLE PRECISION", 200);
        addRule("ORACLE", "POSTGRESQL", "BINARY_FLOAT", "REAL", 200);
        addRule("ORACLE", "POSTGRESQL", "BINARY_DOUBLE", "DOUBLE PRECISION", 200);
        addRule("ORACLE", "POSTGRESQL", "LONG", "TEXT", 200);
        addRule("ORACLE", "POSTGRESQL", "XMLTYPE", "XML", 200);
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
        addRule("MYSQL", "HIGHGO", "TINYINT", "SMALLINT", 200);
        addRule("MYSQL", "HIGHGO", "TINYINT UNSIGNED", "SMALLINT", 300);
        addRule("MYSQL", "HIGHGO", "SMALLINT", "SMALLINT", 200);
        addRule("MYSQL", "HIGHGO", "SMALLINT UNSIGNED", "INTEGER", 300);
        addRule("MYSQL", "HIGHGO", "MEDIUMINT", "INTEGER", 200);
        addRule("MYSQL", "HIGHGO", "MEDIUMINT UNSIGNED", "INTEGER", 300);
        addRule("MYSQL", "HIGHGO", "INT", "INTEGER", 100);
        addRule("MYSQL", "HIGHGO", "INT UNSIGNED", "BIGINT", 300);
        addRule("MYSQL", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("MYSQL", "HIGHGO", "BIGINT UNSIGNED", "NUMERIC(20,0)", 300);
        addRule("MYSQL", "HIGHGO", "FLOAT", "REAL", 200);
        addRule("MYSQL", "HIGHGO", "FLOAT(p)", "REAL", 210);
        addRule("MYSQL", "HIGHGO", "DOUBLE", "DOUBLE PRECISION", 200);
        addRule("MYSQL", "HIGHGO", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("MYSQL", "HIGHGO", "NUMERIC(p,s)", "NUMERIC(p,s)", 200);
        addRule("MYSQL", "HIGHGO", "DATETIME", "TIMESTAMP", 300);
        addRule("MYSQL", "HIGHGO", "DATETIME(p)", "TIMESTAMP(p)", 300);
        addRule("MYSQL", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("MYSQL", "HIGHGO", "TIMESTAMP(p)", "TIMESTAMP(p)", 200);
        addRule("MYSQL", "HIGHGO", "DATE", "DATE", 200);
        addRule("MYSQL", "HIGHGO", "TIME", "TIME", 200);
        addRule("MYSQL", "HIGHGO", "TIME(p)", "TIME(p)", 200);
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
        addRule("MYSQL", "HIGHGO", "SET", "TEXT", 300);
        addRule("MYSQL", "HIGHGO", "BINARY(n)", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "VARBINARY(n)", "BYTEA", 200);
        addRule("MYSQL", "HIGHGO", "BIT(1)", "BOOLEAN", 300);
        addRule("MYSQL", "HIGHGO", "BIT(n)", "BIT(n)", 200);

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
        addRule("POSTGRESQL", "MYSQL", "BYTEA", "LONGBLOB", 200);
        addRule("POSTGRESQL", "MYSQL", "TIMESTAMP", "DATETIME", 300);
        addRule("POSTGRESQL", "MYSQL", "TIMESTAMP WITH TIME ZONE", "VARCHAR(35)", 300);
        addRule("POSTGRESQL", "MYSQL", "DATE", "DATE", 200);
        addRule("POSTGRESQL", "MYSQL", "TIME", "TIME", 200);
        addRule("POSTGRESQL", "MYSQL", "TIME WITH TIME ZONE", "VARCHAR(25)", 300);
        addRule("POSTGRESQL", "MYSQL", "JSON", "JSON", 300);
        addRule("POSTGRESQL", "MYSQL", "JSONB", "JSON", 300);
        addRule("POSTGRESQL", "MYSQL", "UUID", "VARCHAR(36)", 300);
        addRule("POSTGRESQL", "MYSQL", "SERIAL", "INT", 300);
        addRule("POSTGRESQL", "MYSQL", "BIGSERIAL", "BIGINT", 300);
        addRule("POSTGRESQL", "MYSQL", "MONEY", "DECIMAL(19,4)", 300);

        // ===== PostgreSQL → HighGo（内核一致，类型完全兼容）=====
        addRule("POSTGRESQL", "HIGHGO", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("POSTGRESQL", "HIGHGO", "CHAR(n)", "CHAR(n)", 200);
        addRule("POSTGRESQL", "HIGHGO", "TEXT", "TEXT", 200);
        addRule("POSTGRESQL", "HIGHGO", "SMALLINT", "SMALLINT", 100);
        addRule("POSTGRESQL", "HIGHGO", "INTEGER", "INTEGER", 100);
        addRule("POSTGRESQL", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("POSTGRESQL", "HIGHGO", "BOOLEAN", "BOOLEAN", 100);
        addRule("POSTGRESQL", "HIGHGO", "BYTEA", "BYTEA", 100);
        addRule("POSTGRESQL", "HIGHGO", "NUMERIC(p,s)", "NUMERIC(p,s)", 100);
        addRule("POSTGRESQL", "HIGHGO", "TIMESTAMP", "TIMESTAMP", 100);
        addRule("POSTGRESQL", "HIGHGO", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 100);
        addRule("POSTGRESQL", "HIGHGO", "DATE", "DATE", 100);
        addRule("POSTGRESQL", "HIGHGO", "TIME", "TIME", 100);
        addRule("POSTGRESQL", "HIGHGO", "TIME WITH TIME ZONE", "TIME WITH TIME ZONE", 100);
        addRule("POSTGRESQL", "HIGHGO", "REAL", "REAL", 100);
        addRule("POSTGRESQL", "HIGHGO", "DOUBLE PRECISION", "DOUBLE PRECISION", 100);
        addRule("POSTGRESQL", "HIGHGO", "JSON", "JSON", 100);
        addRule("POSTGRESQL", "HIGHGO", "JSONB", "JSONB", 100);
        addRule("POSTGRESQL", "HIGHGO", "XML", "XML", 100);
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
        addRule("SQLSERVER", "POSTGRESQL", "DATETIMEOFFSET", "TIMESTAMP WITH TIME ZONE", 300);
        addRule("SQLSERVER", "POSTGRESQL", "DATE", "DATE", 200);
        addRule("SQLSERVER", "POSTGRESQL", "TIME", "TIME", 200);
        addRule("SQLSERVER", "POSTGRESQL", "SMALLDATETIME", "TIMESTAMP", 200);
        addRule("SQLSERVER", "POSTGRESQL", "UNIQUEIDENTIFIER", "UUID", 300);
        addRule("SQLSERVER", "POSTGRESQL", "IMAGE", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "VARBINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "VARBINARY(MAX)", "BYTEA", 300);
        addRule("SQLSERVER", "POSTGRESQL", "BINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "POSTGRESQL", "ROWVERSION", "BYTEA", 300);
        addRule("SQLSERVER", "POSTGRESQL", "VARCHAR(MAX)", "TEXT", 300);
        addRule("SQLSERVER", "POSTGRESQL", "NVARCHAR(MAX)", "TEXT", 300);
        addRule("SQLSERVER", "POSTGRESQL", "XML", "XML", 200);
        addRule("SQLSERVER", "POSTGRESQL", "GEOMETRY", "TEXT", 200);
        addRule("SQLSERVER", "POSTGRESQL", "GEOGRAPHY", "TEXT", 200);
        // SQL Server → HighGo（同 PostgreSQL）
        addRule("SQLSERVER", "HIGHGO", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "NVARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "VARCHAR(MAX)", "TEXT", 300);
        addRule("SQLSERVER", "HIGHGO", "NVARCHAR(MAX)", "TEXT", 300);
        addRule("SQLSERVER", "HIGHGO", "CHAR(n)", "CHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "NCHAR(n)", "CHAR(n)", 200);
        addRule("SQLSERVER", "HIGHGO", "INT", "INTEGER", 100);
        addRule("SQLSERVER", "HIGHGO", "BIGINT", "BIGINT", 100);
        addRule("SQLSERVER", "HIGHGO", "SMALLINT", "SMALLINT", 100);
        addRule("SQLSERVER", "HIGHGO", "TINYINT", "SMALLINT", 200);
        addRule("SQLSERVER", "HIGHGO", "BIT", "BOOLEAN", 300);
        addRule("SQLSERVER", "HIGHGO", "DECIMAL(p,s)", "NUMERIC(p,s)", 200);
        addRule("SQLSERVER", "HIGHGO", "FLOAT", "DOUBLE PRECISION", 200);
        addRule("SQLSERVER", "HIGHGO", "REAL", "REAL", 200);
        addRule("SQLSERVER", "HIGHGO", "MONEY", "NUMERIC(19,4)", 300);
        addRule("SQLSERVER", "HIGHGO", "SMALLMONEY", "NUMERIC(10,4)", 300);
        addRule("SQLSERVER", "HIGHGO", "DATETIME", "TIMESTAMP", 300);
        addRule("SQLSERVER", "HIGHGO", "DATETIME2", "TIMESTAMP", 200);
        addRule("SQLSERVER", "HIGHGO", "DATETIMEOFFSET", "TIMESTAMP WITH TIME ZONE", 300);
        addRule("SQLSERVER", "HIGHGO", "DATE", "DATE", 200);
        addRule("SQLSERVER", "HIGHGO", "TIME", "TIME", 200);
        addRule("SQLSERVER", "HIGHGO", "SMALLDATETIME", "TIMESTAMP", 200);
        addRule("SQLSERVER", "HIGHGO", "UNIQUEIDENTIFIER", "UUID", 300);
        addRule("SQLSERVER", "HIGHGO", "IMAGE", "BYTEA", 200);
        addRule("SQLSERVER", "HIGHGO", "VARBINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "HIGHGO", "VARBINARY(MAX)", "BYTEA", 300);
        addRule("SQLSERVER", "HIGHGO", "BINARY(n)", "BYTEA", 200);
        addRule("SQLSERVER", "HIGHGO", "ROWVERSION", "BYTEA", 300);
        addRule("SQLSERVER", "HIGHGO", "TEXT", "TEXT", 200);
        addRule("SQLSERVER", "HIGHGO", "NTEXT", "TEXT", 200);
        addRule("SQLSERVER", "HIGHGO", "XML", "XML", 200);
        addRule("SQLSERVER", "HIGHGO", "GEOMETRY", "TEXT", 200);
        addRule("SQLSERVER", "HIGHGO", "GEOGRAPHY", "TEXT", 200);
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
        addRule("SQLSERVER", "MYSQL", "DATETIME2", "DATETIME(6)", 200);
        addRule("SQLSERVER", "MYSQL", "DATETIMEOFFSET", "VARCHAR(35)", 300);
        addRule("SQLSERVER", "MYSQL", "DATE", "DATE", 200);
        addRule("SQLSERVER", "MYSQL", "TIME", "TIME(6)", 200);
        addRule("SQLSERVER", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("SQLSERVER", "MYSQL", "NTEXT", "LONGTEXT", 200);
        addRule("SQLSERVER", "MYSQL", "IMAGE", "LONGBLOB", 200);
        addRule("SQLSERVER", "MYSQL", "BINARY(n)", "VARBINARY(n)", 200);
        addRule("SQLSERVER", "MYSQL", "VARBINARY(n)", "LONGBLOB", 200);
        addRule("SQLSERVER", "MYSQL", "VARBINARY(MAX)", "LONGBLOB", 300);
        addRule("SQLSERVER", "MYSQL", "ROWVERSION", "BINARY(8)", 300);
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
        addRule("DAMENG", "MYSQL", "NUMBER(p,s)", "DECIMAL(p,s)", 300);
        addRule("DAMENG", "MYSQL", "NUMBER(p)", "DECIMAL(p,0)", 200);
        addRule("DAMENG", "MYSQL", "NUMBER", "LONGTEXT", 100);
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
        addRule("MYSQL", "ORACLE", "TINYINT", "NUMBER(3)", 200);
        addRule("MYSQL", "ORACLE", "SMALLINT", "NUMBER(5)", 200);
        addRule("MYSQL", "ORACLE", "MEDIUMINT", "NUMBER(7)", 200);
        addRule("MYSQL", "ORACLE", "INT", "NUMBER(10)", 200);
        addRule("MYSQL", "ORACLE", "BIGINT", "NUMBER(19)", 200);
        addRule("MYSQL", "ORACLE", "FLOAT", "FLOAT", 200);
        addRule("MYSQL", "ORACLE", "FLOAT(p)", "BINARY_FLOAT", 210);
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
        addRule("MYSQL", "ORACLE", "SET", "CLOB", 300);

        // ===== HighGo → MySQL =====
        addRule("HIGHGO", "MYSQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("HIGHGO", "MYSQL", "INTEGER", "INT", 100);
        addRule("HIGHGO", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("HIGHGO", "MYSQL", "BOOLEAN", "TINYINT(1)", 300);
        addRule("HIGHGO", "MYSQL", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("HIGHGO", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("HIGHGO", "MYSQL", "BYTEA", "LONGBLOB", 200);
        addRule("HIGHGO", "MYSQL", "TIMESTAMP", "DATETIME", 300);
        addRule("HIGHGO", "MYSQL", "TIMESTAMP WITH TIME ZONE", "VARCHAR(35)", 300);
        addRule("HIGHGO", "MYSQL", "DATE", "DATE", 200);
        addRule("HIGHGO", "MYSQL", "TIME", "TIME", 200);
        addRule("HIGHGO", "MYSQL", "TIME WITH TIME ZONE", "VARCHAR(25)", 300);
        addRule("HIGHGO", "MYSQL", "JSON", "JSON", 300);
        addRule("HIGHGO", "MYSQL", "JSONB", "JSON", 300);
        addRule("HIGHGO", "MYSQL", "UUID", "VARCHAR(36)", 300);
        addRule("HIGHGO", "MYSQL", "SERIAL", "INT", 300);
        addRule("HIGHGO", "MYSQL", "BIGSERIAL", "BIGINT", 300);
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
        addRule("POSTGRESQL", "SQLSERVER", "CHAR(n)", "NCHAR(n)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TEXT", "NVARCHAR(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "SMALLINT", "SMALLINT", 100);
        addRule("POSTGRESQL", "SQLSERVER", "INTEGER", "INT", 100);
        addRule("POSTGRESQL", "SQLSERVER", "BIGINT", "BIGINT", 100);
        addRule("POSTGRESQL", "SQLSERVER", "BOOLEAN", "BIT", 300);
        addRule("POSTGRESQL", "SQLSERVER", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TIMESTAMP", "DATETIME2(6)", 300);
        addRule("POSTGRESQL", "SQLSERVER", "TIMESTAMP WITH TIME ZONE", "DATETIMEOFFSET", 300);
        addRule("POSTGRESQL", "SQLSERVER", "DATE", "DATE", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TIME", "TIME", 200);
        addRule("POSTGRESQL", "SQLSERVER", "TIME WITH TIME ZONE", "VARCHAR(25)", 300);
        addRule("POSTGRESQL", "SQLSERVER", "BYTEA", "VARBINARY(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "UUID", "UNIQUEIDENTIFIER", 300);
        addRule("POSTGRESQL", "SQLSERVER", "JSON", "NVARCHAR(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "JSONB", "NVARCHAR(MAX)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "XML", "XML", 200);
        addRule("POSTGRESQL", "SQLSERVER", "MONEY", "MONEY", 200);
        addRule("POSTGRESQL", "SQLSERVER", "REAL", "REAL", 200);
        addRule("POSTGRESQL", "SQLSERVER", "DOUBLE PRECISION", "FLOAT(53)", 200);
        addRule("POSTGRESQL", "SQLSERVER", "SERIAL", "INT", 300);
        addRule("POSTGRESQL", "SQLSERVER", "BIGSERIAL", "BIGINT", 300);
        addRule("POSTGRESQL", "SQLSERVER", "BIT(n)", "VARBINARY(MAX)", 200);

        // Directions backed by an executable SQL Server, PostgreSQL, or Dameng DDL generator.
        addMySqlToSqlServerRules();
        addOracleToSqlServerRules();
        addHighGoToPostgreSqlRules();
        addPostgreSqlFamilyToSqlServerRules("HIGHGO");
        // DBX-01: KingbaseES reports PostgreSQL-kernel type names, so reuse the same directions.
        addKingbaseRules();
        addPostgreSqlFamilyToSqlServerRules("KINGBASE");
        addPostgreSqlFamilyToDamengRules("KINGBASE");
        addDamengToSqlServerRules();
        addMySqlToDamengRules();
        addPostgreSqlFamilyToDamengRules("POSTGRESQL");
        addPostgreSqlFamilyToDamengRules("HIGHGO");
        addSqlServerToDamengRules();
    }

    private void addMySqlToSqlServerRules() {
        addRule("MYSQL", "SQLSERVER", "TINYINT", "SMALLINT", 200);
        addRule("MYSQL", "SQLSERVER", "TINYINT UNSIGNED", "TINYINT", 300);
        addRule("MYSQL", "SQLSERVER", "SMALLINT", "SMALLINT", 200);
        addRule("MYSQL", "SQLSERVER", "SMALLINT UNSIGNED", "INT", 300);
        addRule("MYSQL", "SQLSERVER", "MEDIUMINT", "INT", 200);
        addRule("MYSQL", "SQLSERVER", "MEDIUMINT UNSIGNED", "INT", 300);
        addRule("MYSQL", "SQLSERVER", "INT", "INT", 100);
        addRule("MYSQL", "SQLSERVER", "INT UNSIGNED", "BIGINT", 300);
        addRule("MYSQL", "SQLSERVER", "BIGINT", "BIGINT", 100);
        addRule("MYSQL", "SQLSERVER", "BIGINT UNSIGNED", "DECIMAL(20,0)", 300);
        addRule("MYSQL", "SQLSERVER", "FLOAT", "REAL", 200);
        addRule("MYSQL", "SQLSERVER", "FLOAT(p)", "REAL", 210);
        addRule("MYSQL", "SQLSERVER", "DOUBLE", "FLOAT(53)", 200);
        addRule("MYSQL", "SQLSERVER", "DECIMAL(p,s)", "DECIMAL(p,s)", 200);
        addRule("MYSQL", "SQLSERVER", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("MYSQL", "SQLSERVER", "DATE", "DATE", 200);
        addRule("MYSQL", "SQLSERVER", "TIME", "TIME", 200);
        addRule("MYSQL", "SQLSERVER", "TIME(p)", "TIME(p)", 200);
        addRule("MYSQL", "SQLSERVER", "DATETIME", "DATETIME2(6)", 300);
        addRule("MYSQL", "SQLSERVER", "DATETIME(p)", "DATETIME2(p)", 300);
        addRule("MYSQL", "SQLSERVER", "TIMESTAMP", "DATETIME2(6)", 200);
        addRule("MYSQL", "SQLSERVER", "TIMESTAMP(p)", "DATETIME2(p)", 200);
        addRule("MYSQL", "SQLSERVER", "YEAR", "SMALLINT", 200);
        addRule("MYSQL", "SQLSERVER", "CHAR(n)", "NCHAR(n)", 200);
        addRule("MYSQL", "SQLSERVER", "VARCHAR(n)", "NVARCHAR(n)", 200);
        addRule("MYSQL", "SQLSERVER", "TINYTEXT", "NVARCHAR(255)", 200);
        addRule("MYSQL", "SQLSERVER", "TEXT", "NVARCHAR(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "MEDIUMTEXT", "NVARCHAR(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "LONGTEXT", "NVARCHAR(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "TINYBLOB", "VARBINARY(255)", 200);
        addRule("MYSQL", "SQLSERVER", "BLOB", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "MEDIUMBLOB", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "LONGBLOB", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "BINARY(n)", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "VARBINARY(n)", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "BIT(1)", "BIT", 300);
        addRule("MYSQL", "SQLSERVER", "BIT(n)", "VARBINARY(MAX)", 200);
        addRule("MYSQL", "SQLSERVER", "JSON", "NVARCHAR(MAX)", 300);
        addRule("MYSQL", "SQLSERVER", "ENUM", "NVARCHAR(255)", 300);
        addRule("MYSQL", "SQLSERVER", "SET", "NVARCHAR(MAX)", 300);
    }

    private void addOracleToSqlServerRules() {
        addRule("ORACLE", "SQLSERVER", "VARCHAR2(n)", "NVARCHAR(n)", 200);
        addRule("ORACLE", "SQLSERVER", "NVARCHAR2(n)", "NVARCHAR(n)", 200);
        addRule("ORACLE", "SQLSERVER", "CHAR(n)", "NCHAR(n)", 200);
        addRule("ORACLE", "SQLSERVER", "NCHAR(n)", "NCHAR(n)", 200);
        addRule("ORACLE", "SQLSERVER", "NUMBER(p,s)", "DECIMAL(p,s)", 300);
        addRule("ORACLE", "SQLSERVER", "NUMBER(p)", "DECIMAL(p,0)", 200);
        // Unconstrained Oracle NUMBER has no exact fixed-precision SQL Server peer.
        addRule("ORACLE", "SQLSERVER", "NUMBER", "NVARCHAR(MAX)", 100);
        addRule("ORACLE", "SQLSERVER", "DATE", "DATETIME2(0)", 300);
        addRule("ORACLE", "SQLSERVER", "TIMESTAMP", "DATETIME2(6)", 300);
        addRule("ORACLE", "SQLSERVER", "TIMESTAMP WITH TIME ZONE", "DATETIMEOFFSET", 300);
        addRule("ORACLE", "SQLSERVER", "CLOB", "NVARCHAR(MAX)", 300);
        addRule("ORACLE", "SQLSERVER", "NCLOB", "NVARCHAR(MAX)", 300);
        addRule("ORACLE", "SQLSERVER", "BLOB", "VARBINARY(MAX)", 300);
        addRule("ORACLE", "SQLSERVER", "RAW(n)", "VARBINARY(MAX)", 200);
        addRule("ORACLE", "SQLSERVER", "FLOAT", "FLOAT(53)", 200);
        addRule("ORACLE", "SQLSERVER", "BINARY_FLOAT", "REAL", 200);
        addRule("ORACLE", "SQLSERVER", "BINARY_DOUBLE", "FLOAT(53)", 200);
        addRule("ORACLE", "SQLSERVER", "LONG", "NVARCHAR(MAX)", 200);
        addRule("ORACLE", "SQLSERVER", "XMLTYPE", "XML", 200);
        addRule("ORACLE", "SQLSERVER", "UROWID", "NVARCHAR(3950)", 200);
        addRule("ORACLE", "SQLSERVER", "ROWID", "NVARCHAR(18)", 200);
        addRule("ORACLE", "SQLSERVER", "SDO_GEOMETRY", "NVARCHAR(MAX)", 200);
    }

    private void addHighGoToPostgreSqlRules() {
        addRule("HIGHGO", "POSTGRESQL", "VARCHAR(n)", "VARCHAR(n)", 100);
        addRule("HIGHGO", "POSTGRESQL", "CHAR(n)", "CHAR(n)", 100);
        addRule("HIGHGO", "POSTGRESQL", "TEXT", "TEXT", 100);
        addRule("HIGHGO", "POSTGRESQL", "SMALLINT", "SMALLINT", 100);
        addRule("HIGHGO", "POSTGRESQL", "INTEGER", "INTEGER", 100);
        addRule("HIGHGO", "POSTGRESQL", "BIGINT", "BIGINT", 100);
        addRule("HIGHGO", "POSTGRESQL", "BOOLEAN", "BOOLEAN", 100);
        addRule("HIGHGO", "POSTGRESQL", "NUMERIC(p,s)", "NUMERIC(p,s)", 100);
        addRule("HIGHGO", "POSTGRESQL", "REAL", "REAL", 100);
        addRule("HIGHGO", "POSTGRESQL", "DOUBLE PRECISION", "DOUBLE PRECISION", 100);
        addRule("HIGHGO", "POSTGRESQL", "BYTEA", "BYTEA", 100);
        addRule("HIGHGO", "POSTGRESQL", "TIMESTAMP", "TIMESTAMP", 100);
        addRule("HIGHGO", "POSTGRESQL", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 100);
        addRule("HIGHGO", "POSTGRESQL", "DATE", "DATE", 100);
        addRule("HIGHGO", "POSTGRESQL", "TIME", "TIME", 100);
        addRule("HIGHGO", "POSTGRESQL", "TIME WITH TIME ZONE", "TIME WITH TIME ZONE", 100);
        addRule("HIGHGO", "POSTGRESQL", "JSON", "JSON", 100);
        addRule("HIGHGO", "POSTGRESQL", "JSONB", "JSONB", 100);
        addRule("HIGHGO", "POSTGRESQL", "UUID", "UUID", 100);
        addRule("HIGHGO", "POSTGRESQL", "XML", "XML", 100);
        addRule("HIGHGO", "POSTGRESQL", "SERIAL", "SERIAL", 100);
        addRule("HIGHGO", "POSTGRESQL", "BIGSERIAL", "BIGSERIAL", 100);
        addRule("HIGHGO", "POSTGRESQL", "BIT(n)", "BIT(n)", 100);
    }

    /**
     * DBX-01: KingbaseES source rules. KingbaseES exposes PostgreSQL-kernel type names
     * (VARCHAR/NUMERIC/TIMESTAMP/BYTEA/JSONB/...), so identity mapping into the PostgreSQL
     * family plus the existing family directions is enough; the information_schema extractor
     * never reports Oracle-style NUMBER/VARCHAR2 names.
     */
    private void addKingbaseRules() {
        String[] passthroughTypes = {
                "VARCHAR(n)", "CHAR(n)", "TEXT", "SMALLINT", "INTEGER", "BIGINT", "BOOLEAN",
                "NUMERIC(p,s)", "REAL", "DOUBLE PRECISION", "BYTEA", "TIMESTAMP",
                "TIMESTAMP WITH TIME ZONE", "DATE", "TIME", "TIME WITH TIME ZONE",
                "JSON", "JSONB", "UUID", "XML", "SERIAL", "BIGSERIAL", "BIT(n)"
        };
        for (String type : passthroughTypes) {
            addRule("KINGBASE", "POSTGRESQL", type, type, 100);
            addRule("KINGBASE", "KINGBASE", type, type, 100);
        }
        addRule("KINGBASE", "MYSQL", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("KINGBASE", "MYSQL", "CHAR(n)", "CHAR(n)", 200);
        addRule("KINGBASE", "MYSQL", "TEXT", "LONGTEXT", 200);
        addRule("KINGBASE", "MYSQL", "SMALLINT", "SMALLINT", 100);
        addRule("KINGBASE", "MYSQL", "INTEGER", "INT", 100);
        addRule("KINGBASE", "MYSQL", "BIGINT", "BIGINT", 100);
        addRule("KINGBASE", "MYSQL", "BOOLEAN", "TINYINT(1)", 300);
        addRule("KINGBASE", "MYSQL", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("KINGBASE", "MYSQL", "REAL", "FLOAT", 200);
        addRule("KINGBASE", "MYSQL", "DOUBLE PRECISION", "DOUBLE", 200);
        addRule("KINGBASE", "MYSQL", "BYTEA", "LONGBLOB", 200);
        addRule("KINGBASE", "MYSQL", "TIMESTAMP", "DATETIME(6)", 200);
        addRule("KINGBASE", "MYSQL", "DATE", "DATE", 200);
        addRule("KINGBASE", "MYSQL", "TIME", "TIME", 200);
        addRule("KINGBASE", "MYSQL", "JSON", "JSON", 200);
        addRule("KINGBASE", "MYSQL", "JSONB", "JSON", 200);
        addRule("KINGBASE", "MYSQL", "UUID", "VARCHAR(36)", 300);
        addRule("KINGBASE", "MYSQL", "XML", "LONGTEXT", 200);
    }

    private void addPostgreSqlFamilyToSqlServerRules(String source) {
        addRule(source, "SQLSERVER", "VARCHAR(n)", "NVARCHAR(n)", 200);
        addRule(source, "SQLSERVER", "CHAR(n)", "NCHAR(n)", 200);
        addRule(source, "SQLSERVER", "TEXT", "NVARCHAR(MAX)", 200);
        addRule(source, "SQLSERVER", "SMALLINT", "SMALLINT", 100);
        addRule(source, "SQLSERVER", "INTEGER", "INT", 100);
        addRule(source, "SQLSERVER", "BIGINT", "BIGINT", 100);
        addRule(source, "SQLSERVER", "BOOLEAN", "BIT", 300);
        addRule(source, "SQLSERVER", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule(source, "SQLSERVER", "REAL", "REAL", 200);
        addRule(source, "SQLSERVER", "DOUBLE PRECISION", "FLOAT(53)", 200);
        addRule(source, "SQLSERVER", "BYTEA", "VARBINARY(MAX)", 200);
        addRule(source, "SQLSERVER", "TIMESTAMP", "DATETIME2(6)", 300);
        addRule(source, "SQLSERVER", "TIMESTAMP WITH TIME ZONE", "DATETIMEOFFSET", 300);
        addRule(source, "SQLSERVER", "DATE", "DATE", 200);
        addRule(source, "SQLSERVER", "TIME", "TIME", 200);
        addRule(source, "SQLSERVER", "TIME WITH TIME ZONE", "VARCHAR(25)", 300);
        addRule(source, "SQLSERVER", "UUID", "UNIQUEIDENTIFIER", 300);
        addRule(source, "SQLSERVER", "JSON", "NVARCHAR(MAX)", 200);
        addRule(source, "SQLSERVER", "JSONB", "NVARCHAR(MAX)", 200);
        addRule(source, "SQLSERVER", "XML", "XML", 200);
        addRule(source, "SQLSERVER", "MONEY", "MONEY", 200);
        addRule(source, "SQLSERVER", "SERIAL", "INT", 300);
        addRule(source, "SQLSERVER", "BIGSERIAL", "BIGINT", 300);
        addRule(source, "SQLSERVER", "BIT(n)", "VARBINARY(MAX)", 200);
    }

    private void addDamengToSqlServerRules() {
        addRule("DAMENG", "SQLSERVER", "VARCHAR2(n)", "NVARCHAR(n)", 200);
        addRule("DAMENG", "SQLSERVER", "VARCHAR(n)", "NVARCHAR(n)", 200);
        addRule("DAMENG", "SQLSERVER", "CHAR(n)", "NCHAR(n)", 200);
        addRule("DAMENG", "SQLSERVER", "NUMBER(p,s)", "DECIMAL(p,s)", 300);
        addRule("DAMENG", "SQLSERVER", "NUMBER(p)", "DECIMAL(p,0)", 200);
        addRule("DAMENG", "SQLSERVER", "NUMBER", "NVARCHAR(MAX)", 100);
        addRule("DAMENG", "SQLSERVER", "DECIMAL(p,s)", "DECIMAL(p,s)", 200);
        addRule("DAMENG", "SQLSERVER", "INT", "INT", 100);
        addRule("DAMENG", "SQLSERVER", "BIGINT", "BIGINT", 100);
        addRule("DAMENG", "SQLSERVER", "SMALLINT", "SMALLINT", 100);
        addRule("DAMENG", "SQLSERVER", "TINYINT", "SMALLINT", 200);
        addRule("DAMENG", "SQLSERVER", "BIT", "BIT", 300);
        addRule("DAMENG", "SQLSERVER", "FLOAT", "FLOAT(53)", 200);
        addRule("DAMENG", "SQLSERVER", "DOUBLE", "FLOAT(53)", 200);
        addRule("DAMENG", "SQLSERVER", "REAL", "REAL", 200);
        addRule("DAMENG", "SQLSERVER", "DATE", "DATETIME2(0)", 300);
        addRule("DAMENG", "SQLSERVER", "TIMESTAMP", "DATETIME2(6)", 300);
        addRule("DAMENG", "SQLSERVER", "TIMESTAMP WITH TIME ZONE", "DATETIMEOFFSET", 300);
        addRule("DAMENG", "SQLSERVER", "CLOB", "NVARCHAR(MAX)", 300);
        addRule("DAMENG", "SQLSERVER", "TEXT", "NVARCHAR(MAX)", 200);
        addRule("DAMENG", "SQLSERVER", "BLOB", "VARBINARY(MAX)", 300);
        addRule("DAMENG", "SQLSERVER", "IMAGE", "VARBINARY(MAX)", 200);
        addRule("DAMENG", "SQLSERVER", "BINARY", "VARBINARY(MAX)", 200);
        addRule("DAMENG", "SQLSERVER", "VARBINARY", "VARBINARY(MAX)", 200);
        addRule("DAMENG", "SQLSERVER", "XMLTYPE", "XML", 200);
    }

    /**
     * MySQL → 达梦（DM8）。
     *
     * <p>无符号整数按目标容量上调；MySQL BIT(n&gt;1) 经 Connector/J 读为 byte[]，
     * 按字节上界写入达梦 VARBINARY(n)（n 位不超过 n 字节）；TEXT/BLOB 家族归并到达梦
     * 同名大字段；DATETIME 落到 TIMESTAMP（达梦 DATE 不含时分秒）。</p>
     */
    private void addMySqlToDamengRules() {
        addRule("MYSQL", "DAMENG", "TINYINT", "TINYINT", 200);
        addRule("MYSQL", "DAMENG", "TINYINT UNSIGNED", "SMALLINT", 300);
        addRule("MYSQL", "DAMENG", "SMALLINT", "SMALLINT", 200);
        addRule("MYSQL", "DAMENG", "SMALLINT UNSIGNED", "INT", 300);
        addRule("MYSQL", "DAMENG", "MEDIUMINT", "INT", 200);
        addRule("MYSQL", "DAMENG", "MEDIUMINT UNSIGNED", "INT", 300);
        addRule("MYSQL", "DAMENG", "INT", "INT", 100);
        addRule("MYSQL", "DAMENG", "INT UNSIGNED", "BIGINT", 300);
        addRule("MYSQL", "DAMENG", "BIGINT", "BIGINT", 100);
        addRule("MYSQL", "DAMENG", "BIGINT UNSIGNED", "DECIMAL(20,0)", 300);
        addRule("MYSQL", "DAMENG", "FLOAT", "REAL", 200);
        addRule("MYSQL", "DAMENG", "FLOAT(p)", "REAL", 210);
        addRule("MYSQL", "DAMENG", "DOUBLE", "DOUBLE", 200);
        addRule("MYSQL", "DAMENG", "DECIMAL(p,s)", "DECIMAL(p,s)", 200);
        addRule("MYSQL", "DAMENG", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("MYSQL", "DAMENG", "DATETIME", "TIMESTAMP", 300);
        addRule("MYSQL", "DAMENG", "DATETIME(p)", "TIMESTAMP(p)", 300);
        addRule("MYSQL", "DAMENG", "TIMESTAMP", "TIMESTAMP", 200);
        addRule("MYSQL", "DAMENG", "TIMESTAMP(p)", "TIMESTAMP(p)", 200);
        addRule("MYSQL", "DAMENG", "DATE", "DATE", 200);
        addRule("MYSQL", "DAMENG", "TIME", "TIME", 200);
        addRule("MYSQL", "DAMENG", "TIME(p)", "TIME(p)", 200);
        addRule("MYSQL", "DAMENG", "YEAR", "SMALLINT", 200);
        addRule("MYSQL", "DAMENG", "CHAR(n)", "CHAR(n)", 200);
        addRule("MYSQL", "DAMENG", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("MYSQL", "DAMENG", "TINYTEXT", "TEXT", 200);
        addRule("MYSQL", "DAMENG", "TEXT", "TEXT", 200);
        addRule("MYSQL", "DAMENG", "MEDIUMTEXT", "TEXT", 200);
        addRule("MYSQL", "DAMENG", "LONGTEXT", "TEXT", 200);
        addRule("MYSQL", "DAMENG", "TINYBLOB", "BLOB", 200);
        addRule("MYSQL", "DAMENG", "BLOB", "BLOB", 200);
        addRule("MYSQL", "DAMENG", "MEDIUMBLOB", "BLOB", 200);
        addRule("MYSQL", "DAMENG", "LONGBLOB", "BLOB", 200);
        addRule("MYSQL", "DAMENG", "BINARY(n)", "BINARY(n)", 200);
        addRule("MYSQL", "DAMENG", "VARBINARY(n)", "VARBINARY(n)", 200);
        addRule("MYSQL", "DAMENG", "BIT(1)", "BIT", 300);
        addRule("MYSQL", "DAMENG", "BIT(n)", "VARBINARY(n)", 200);
        addRule("MYSQL", "DAMENG", "JSON", "TEXT", 300);
        addRule("MYSQL", "DAMENG", "ENUM", "VARCHAR(255)", 300);
        addRule("MYSQL", "DAMENG", "SET", "TEXT", 300);
    }

    /**
     * PostgreSQL/瀚高 → 达梦（DM8）。
     *
     * <p>达梦自带 BIT/BOOLEAN 与 CLOB/BLOB，因此布尔与二进制类型按原生语义落地，
     * 不像 Oracle 目标那样退化为 NUMBER(1)。时区时间类型使用达梦 TIMESTAMP WITH TIME ZONE；
     * PG 的 TIME WITH TIME ZONE 没有达梦等价类型，与其它目标方向一致按文本保存。</p>
     */
    private void addPostgreSqlFamilyToDamengRules(String source) {
        addRule(source, "DAMENG", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule(source, "DAMENG", "CHAR(n)", "CHAR(n)", 200);
        addRule(source, "DAMENG", "TEXT", "TEXT", 200);
        addRule(source, "DAMENG", "SMALLINT", "SMALLINT", 100);
        addRule(source, "DAMENG", "INTEGER", "INT", 100);
        addRule(source, "DAMENG", "BIGINT", "BIGINT", 100);
        addRule(source, "DAMENG", "BOOLEAN", "BOOLEAN", 300);
        addRule(source, "DAMENG", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule(source, "DAMENG", "REAL", "REAL", 200);
        addRule(source, "DAMENG", "DOUBLE PRECISION", "DOUBLE", 200);
        addRule(source, "DAMENG", "BYTEA", "BLOB", 200);
        addRule(source, "DAMENG", "TIMESTAMP", "TIMESTAMP", 300);
        addRule(source, "DAMENG", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", 300);
        addRule(source, "DAMENG", "DATE", "DATE", 200);
        addRule(source, "DAMENG", "TIME", "TIME", 200);
        addRule(source, "DAMENG", "TIME WITH TIME ZONE", "VARCHAR(25)", 300);
        addRule(source, "DAMENG", "UUID", "VARCHAR(36)", 300);
        addRule(source, "DAMENG", "JSON", "TEXT", 200);
        addRule(source, "DAMENG", "JSONB", "TEXT", 200);
        addRule(source, "DAMENG", "XML", "TEXT", 200);
        addRule(source, "DAMENG", "MONEY", "DECIMAL(19,4)", 200);
        addRule(source, "DAMENG", "SERIAL", "INT", 300);
        addRule(source, "DAMENG", "BIGSERIAL", "BIGINT", 300);
        addRule(source, "DAMENG", "BIT(n)", "VARBINARY(n)", 200);
    }

    /**
     * SQL Server → 达梦（DM8）。
     *
     * <p>SQL Server TIMESTAMP 语义是 8 字节行版本（规范化为 ROWVERSION），因此落到达梦
     * BINARY(8) 而不是时间类型；DATETIMEOFFSET 使用达梦 TIMESTAMP WITH TIME ZONE；
     * NVARCHAR/NCHAR 使用达梦 Unicode 类型 NVARCHAR2/NCHAR，避免 Unicode 数据被按字节截断。</p>
     */
    private void addSqlServerToDamengRules() {
        addRule("SQLSERVER", "DAMENG", "VARCHAR(n)", "VARCHAR(n)", 200);
        addRule("SQLSERVER", "DAMENG", "NVARCHAR(n)", "NVARCHAR2(n)", 200);
        addRule("SQLSERVER", "DAMENG", "CHAR(n)", "CHAR(n)", 200);
        addRule("SQLSERVER", "DAMENG", "NCHAR(n)", "NCHAR(n)", 200);
        addRule("SQLSERVER", "DAMENG", "TEXT", "TEXT", 200);
        addRule("SQLSERVER", "DAMENG", "NTEXT", "TEXT", 200);
        addRule("SQLSERVER", "DAMENG", "TINYINT", "TINYINT", 100);
        addRule("SQLSERVER", "DAMENG", "SMALLINT", "SMALLINT", 100);
        addRule("SQLSERVER", "DAMENG", "INT", "INT", 100);
        addRule("SQLSERVER", "DAMENG", "BIGINT", "BIGINT", 100);
        addRule("SQLSERVER", "DAMENG", "BIT", "BIT", 300);
        addRule("SQLSERVER", "DAMENG", "DECIMAL(p,s)", "DECIMAL(p,s)", 200);
        addRule("SQLSERVER", "DAMENG", "NUMERIC(p,s)", "DECIMAL(p,s)", 200);
        addRule("SQLSERVER", "DAMENG", "MONEY", "DECIMAL(19,4)", 300);
        addRule("SQLSERVER", "DAMENG", "SMALLMONEY", "DECIMAL(10,4)", 300);
        addRule("SQLSERVER", "DAMENG", "FLOAT", "DOUBLE", 200);
        addRule("SQLSERVER", "DAMENG", "REAL", "REAL", 200);
        addRule("SQLSERVER", "DAMENG", "DATETIME", "TIMESTAMP(3)", 300);
        addRule("SQLSERVER", "DAMENG", "DATETIME2", "TIMESTAMP(6)", 300);
        addRule("SQLSERVER", "DAMENG", "SMALLDATETIME", "TIMESTAMP", 300);
        addRule("SQLSERVER", "DAMENG", "DATETIMEOFFSET", "TIMESTAMP WITH TIME ZONE", 300);
        addRule("SQLSERVER", "DAMENG", "DATE", "DATE", 200);
        addRule("SQLSERVER", "DAMENG", "TIME", "TIME", 200);
        addRule("SQLSERVER", "DAMENG", "BINARY(n)", "BINARY(n)", 200);
        addRule("SQLSERVER", "DAMENG", "VARBINARY(n)", "VARBINARY(n)", 200);
        addRule("SQLSERVER", "DAMENG", "VARBINARY(MAX)", "BLOB", 300);
        addRule("SQLSERVER", "DAMENG", "IMAGE", "BLOB", 200);
        addRule("SQLSERVER", "DAMENG", "ROWVERSION", "BINARY(8)", 300);
        addRule("SQLSERVER", "DAMENG", "UNIQUEIDENTIFIER", "VARCHAR(36)", 300);
        addRule("SQLSERVER", "DAMENG", "XML", "TEXT", 200);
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
                    b.getPriority() != null ? b.getPriority() : DEFAULT_CUSTOM_PRIORITY,
                    a.getPriority() != null ? a.getPriority() : DEFAULT_CUSTOM_PRIORITY);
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
