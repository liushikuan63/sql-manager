package com.sqlmanager.engine.typemapping;

import com.sqlmanager.engine.metadata.model.ColumnMeta;

import java.util.List;

/**
 * 类型映射引擎接口
 *
 * 核心职责：将源数据库的字段类型映射为目标数据库的字段类型。
 *
 * 设计参考：
 * - 腾讯云 DTS 类型映射规则引擎
 * - 金仓 KDT 三级优先级匹配机制
 * - AWS DMS 数据类型转换策略
 *
 * 匹配策略（按优先级从高到低）：
 * 1. priority=300 语义级：识别字段的业务语义进行映射
 *    如 Oracle NUMBER(1) → MySQL TINYINT(1)（布尔语义）
 *    如 Oracle DATE → MySQL DATETIME（Oracle DATE 含时分秒）
 * 2. priority=200 精确级：参数透传的精确映射
 *    如 VARCHAR2(n) → VARCHAR(n)，精度/长度从源透传到目标
 * 3. priority=100 兜底级：无参兜底映射
 *    如 NUMBER → DECIMAL(38,0)，不关心具体参数
 */
public interface TypeMappingEngine {

    /**
     * 将源字段类型映射为目标字段类型
     *
     * @param srcDbType  源数据库类型（如 "ORACLE"）
     * @param destDbType 目标数据库类型（如 "MYSQL"）
     * @param srcColumn  源列元数据（包含原始类型名、精度、长度等信息）
     * @return 映射结果（包含目标类型表达式和匹配元数据）
     */
    TypeMatchResult mapType(String srcDbType, String destDbType, ColumnMeta srcColumn);

    /**
     * 重新加载规则缓存
     * 当用户新增/修改/删除映射规则后调用
     */
    void reloadRules();

    /**
     * Returns the effective runtime catalog used by {@link #mapType}.
     *
     * <p>The list and every entry are immutable deep copies. Entries are
     * grouped by source/target pair in deterministic key order and retain the
     * exact priority order used by the engine inside each group.</p>
     */
    List<TypeRuleSnapshot> getRuleSnapshot();
}
