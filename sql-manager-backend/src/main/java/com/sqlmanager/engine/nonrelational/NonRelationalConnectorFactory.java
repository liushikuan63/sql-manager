package com.sqlmanager.engine.nonrelational;

import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 非关系型连接器工厂（DBX-05 §4.4 限制解除）。
 *
 * <p>与 JDBC 的 MetadataExtractorFactory 并列：非关系型产品没有 java.sql.Connection，
 * 因此走独立契约，避免把文档/宽列/图/时序模型硬套进关系型接口。</p>
 */
@Component
public class NonRelationalConnectorFactory {

    private final Map<String, NonRelationalConnector> connectors = new LinkedHashMap<>();

    @PostConstruct
    public void init() {
        register(new MongoConnector(), new ElasticsearchConnector(), new Neo4jConnector(),
                new InfluxDbConnector(), new HBaseConnector());
    }

    private void register(NonRelationalConnector... implementations) {
        for (NonRelationalConnector connector : implementations) {
            connectors.put(connector.getDbType().toUpperCase(), connector);
        }
    }

    public boolean isSupported(String dbType) {
        return dbType != null && connectors.containsKey(dbType.toUpperCase());
    }

    public NonRelationalConnector getConnector(String dbType) {
        NonRelationalConnector connector = connectors.get(dbType == null ? null : dbType.toUpperCase());
        if (connector == null) {
            throw new IllegalArgumentException("不支持的非关系型数据库类型: " + dbType);
        }
        return connector;
    }

    public List<String> supportedTypes() {
        return new ArrayList<>(connectors.keySet());
    }

    /** 能力声明汇总（用于能力矩阵/接口返回）。 */
    public Map<String, Map<String, String>> describeAll() {
        Map<String, Map<String, String>> all = new LinkedHashMap<>();
        for (Map.Entry<String, NonRelationalConnector> entry : connectors.entrySet()) {
            Map<String, String> description = new LinkedHashMap<>(entry.getValue().describeCapabilities());
            description.put("level", entry.getValue().getSupportedLevel());
            all.put(entry.getKey(), description);
        }
        return all;
    }
}
