package com.sqlmanager.engine.metadata;

import com.sqlmanager.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 元数据采集器工厂（SPI 注册中心）
 *
 * 设计决策：
 * 采用 Spring 自动注入 + Map 注册的方式，替代 Java SPI 的 ServiceLoader 机制。
 * 优势：
 * 1. 与 Spring 容器深度集成，实现类可直接注入其他 Bean
 * 2. 启动时自动发现并注册所有 MetadataExtractor 实现
 * 3. 支持运行时动态注册（预留扩展）
 */
@Component
public class MetadataExtractorFactory {

    @Resource
    private List<MetadataExtractor> extractors;

    private final Map<String, MetadataExtractor> extractorMap = new HashMap<>();

    @PostConstruct
    public void init() {
        for (MetadataExtractor extractor : extractors) {
            extractorMap.put(extractor.getDbType().toUpperCase(), extractor);
        }
        // DBX-06: same-family products reuse the family extractor until a product-specific
        // override is added. The registry explicitly declares the family; no silent inheritance.
        // KINGBASE ships its own extractor (Oracle-compatibility mode uses SYS_CATALOG and
        // folds unquoted identifiers to upper case), so it is already present here and the
        // family alias below will not overwrite it.
        for (com.sqlmanager.common.dialect.DatabaseProduct product
                : com.sqlmanager.common.dialect.DatabaseProductRegistry.all()) {
            if (extractorMap.containsKey(product.getCode())) continue;
            String base;
            switch (product.getFamily()) {
                case MYSQL: base = "MYSQL"; break;
                case POSTGRESQL: base = "POSTGRESQL"; break;
                case ORACLE: base = "ORACLE"; break;
                case SQLSERVER: base = "SQLSERVER"; break;
                default: base = null;
            }
            if (base != null && extractorMap.containsKey(base)) {
                extractorMap.put(product.getCode(), extractorMap.get(base));
            }
        }
        // SPARK 复用 Hive 提取器：Spark Thrift Server 暴露的 Information Schema 与 HiveServer2
        // 一致（实测 3.5.3：getColumns/getPrimaryKeys 可用）。不用 ANSI 族默认，因为
        // ANSI 族里的 Trino/Cassandra 等各自有专用提取器。
        if (!extractorMap.containsKey("SPARK") && extractorMap.containsKey("HIVE")) {
            extractorMap.put("SPARK", extractorMap.get("HIVE"));
        }
    }

    /**
     * 根据数据库类型获取对应的元数据采集器
     *
     * @param dbType 数据库类型（如 "MYSQL"、"ORACLE"）
     * @return 对应的采集器实例
     * @throws BusinessException 不支持的数据库类型时抛出
     */
    public MetadataExtractor getExtractor(String dbType) {
        MetadataExtractor extractor = extractorMap.get(dbType.toUpperCase());
        if (extractor == null) {
            throw new BusinessException("不支持的数据库类型: " + dbType
                    + "，当前支持: " + extractorMap.keySet());
        }
        return extractor;
    }

    /**
     * 检查是否支持指定的数据库类型
     */
    public boolean isSupported(String dbType) {
        return extractorMap.containsKey(dbType.toUpperCase());
    }
}
