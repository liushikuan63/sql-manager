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
        // DBX-06: same-family products reuse the family DDL generator. Cross-family products
        // without a generator remain unsupported (never silently inherit).
        // KINGBASE keeps the POSTGRESQL-family generator, but its Oracle-compatibility mode
        // folds unquoted identifiers to upper case; see KingbaseDDLGenerator for the override.
        for (com.sqlmanager.common.dialect.DatabaseProduct product
                : com.sqlmanager.common.dialect.DatabaseProductRegistry.all()) {
            if (generatorMap.containsKey(product.getCode()) || !product.isTargetDdlSupported()) continue;
            String base;
            switch (product.getFamily()) {
                case MYSQL: base = "MYSQL"; break;
                case POSTGRESQL: base = "POSTGRESQL"; break;
                case SQLSERVER: base = "SQLSERVER"; break;
                default: base = null;
            }
            if (base != null && generatorMap.containsKey(base)) {
                generatorMap.put(product.getCode(), generatorMap.get(base));
            }
        }
        // SPARK 复用 Hive DDL 生成器：Spark Thrift Server 使用 Hive 兼容的 CREATE TABLE ...
        // STORED AS ORC 语法（实测 3.5.3 建表成功）。
        if (!generatorMap.containsKey("SPARK") && generatorMap.containsKey("HIVE")) {
            generatorMap.put("SPARK", generatorMap.get("HIVE"));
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
