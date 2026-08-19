package com.sqlmanager.engine.ddl;

import com.sqlmanager.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DDL 生成器工厂
 * 
 * 与 MetadataExtractorFactory 同理，采用 Spring 自动注入 + Map 注册。
 * 根据目标数据库类型获取对应的 DDL 生成器。
 */
@Component
public class DDLGeneratorFactory {

    @Resource
    private List<DDLGenerator> generators;

    private final Map<String, DDLGenerator> generatorMap = new HashMap<>();

    @PostConstruct
    public void init() {
        for (DDLGenerator generator : generators) {
            generatorMap.put(generator.getDbType().toUpperCase(), generator);
        }
    }

    /**
     * 根据数据库类型获取对应的 DDL 生成器
     */
    public DDLGenerator getGenerator(String dbType) {
        DDLGenerator generator = generatorMap.get(dbType.toUpperCase());
        if (generator == null) {
            throw new BusinessException("不支持的目标数据库类型: " + dbType
                    + "，当前支持: " + generatorMap.keySet());
        }
        return generator;
    }

    public boolean isSupported(String dbType) {
        return generatorMap.containsKey(dbType.toUpperCase());
    }
}
