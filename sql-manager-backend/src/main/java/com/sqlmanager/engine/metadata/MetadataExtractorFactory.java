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
