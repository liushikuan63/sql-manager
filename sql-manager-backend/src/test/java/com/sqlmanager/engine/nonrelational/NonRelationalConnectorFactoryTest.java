package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-05 §4.4 限制解除：非关系型连接器契约与工厂的可失败断言。
 *
 * <p>这些断言不依赖真实实例：验证注册、能力声明与 DDL 生成。
 * 真实实例证据见台账（MongoDB 7.0.50 / Elasticsearch 8.11.0 / Neo4j 5.26.35 /
 * InfluxDB 2.7.12 / HBase 2.1.3）。</p>
 */
class NonRelationalConnectorFactoryTest {

    private static final List<String> EXPECTED_TYPES = Arrays.asList(
            "MONGODB", "ELASTICSEARCH", "NEO4J", "INFLUXDB", "HBASE");

    private NonRelationalConnectorFactory factory() {
        NonRelationalConnectorFactory factory = new NonRelationalConnectorFactory();
        factory.init();
        return factory;
    }

    @Test
    void registersAllFiveNonRelationalConnectors() {
        NonRelationalConnectorFactory factory = factory();
        for (String type : EXPECTED_TYPES) {
            assertTrue(factory.isSupported(type), type);
            assertEquals(type, factory.getConnector(type).getDbType(), type);
        }
        assertEquals(EXPECTED_TYPES.size(), factory.supportedTypes().size());
    }

    @Test
    void unknownTypeIsRejected() {
        NonRelationalConnectorFactory factory = factory();
        assertFalse(factory.isSupported("MYSQL"));
        assertFalse(factory.isSupported(null));
        assertThrows(IllegalArgumentException.class, () -> factory.getConnector("MYSQL"));
    }

    @Test
    void everyConnectorDeclaresKeySpaceAndFingerprint() {
        NonRelationalConnectorFactory factory = factory();
        Map<String, Map<String, String>> all = factory.describeAll();
        assertEquals(EXPECTED_TYPES.size(), all.size());
        for (String type : EXPECTED_TYPES) {
            Map<String, String> caps = all.get(type);
            assertTrue(caps.containsKey("level"), type);
            assertTrue(caps.get("keySpace") != null && !caps.get("keySpace").isEmpty(), type);
            assertTrue(caps.get("fingerprint") != null && !caps.get("fingerprint").isEmpty(), type);
            assertTrue(caps.get("sampling") != null && !caps.get("sampling").isEmpty(), type);
            // §4.4 的核心要求：不得沿用"行数 + 单列主键集合"的关系型口径
            assertFalse(caps.get("fingerprint").contains("primary key set"), type);
        }
    }

    @Test
    void mongoDdlIsNativeCreateCollection() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx_probe")
                .tableName("dbx_probe_copy")
                .columns(Arrays.asList(
                        column("_id", "Int32", true),
                        column("name", "String", false)))
                .build();
        String ddl = new MongoConnector().generateDdl(table);
        assertTrue(ddl.startsWith("db.createCollection(\"dbx_probe_copy\")"), ddl);
    }

    @Test
    void elasticsearchDdlIsPutIndexWithMappings() {
        TableMeta table = TableMeta.builder()
                .schemaName("_all")
                .tableName("dbx_probe_copy")
                .columns(Arrays.asList(
                        column("name", "keyword", false),
                        column("amount", "double", false),
                        column("ts", "date", false)))
                .build();
        String ddl = new ElasticsearchConnector().generateDdl(table);
        assertTrue(ddl.startsWith("PUT /dbx_probe_copy"), ddl);
        assertTrue(ddl.contains("\"amount\": { \"type\": \"double\" }"), ddl);
    }

    @Test
    void neo4jDdlIsConstraintCypher() {
        TableMeta table = TableMeta.builder()
                .schemaName("neo4j")
                .tableName("dbx_probe_copy")
                .columns(Arrays.asList(
                        column("id", "INTEGER", true),
                        column("name", "STRING", false)))
                .build();
        String ddl = new Neo4jConnector().generateDdl(table);
        assertTrue(ddl.contains("CREATE CONSTRAINT"), ddl);
        assertTrue(ddl.contains("REQUIRE n.`id` IS UNIQUE"), ddl);
    }

    @Test
    void hbaseDdlIsShellCreate() {
        TableMeta table = TableMeta.builder()
                .schemaName("default")
                .tableName("dbx_probe_copy")
                .columns(Arrays.asList(column("info", "columnFamily", false)))
                .build();
        String ddl = new HBaseConnector().generateDdl(table);
        assertEquals("create 'dbx_probe_copy', {NAME => 'info', VERSIONS => 1}", ddl);
    }

    @Test
    void influxDdlMentionsImplicitMeasurementCreation() {
        TableMeta table = TableMeta.builder()
                .schemaName("dbx")
                .tableName("dbx_probe_copy")
                .columns(Arrays.asList(column("_time", "timestamp", true)))
                .build();
        String ddl = new InfluxDbConnector().generateDdl(table);
        assertTrue(ddl.contains("dbx_probe_copy"), ddl);
        assertTrue(ddl.contains("InfluxDB 2.x"), ddl);
    }

    @Test
    void registryAcceptsAllFiveWithVerifiedLevels() {
        for (String type : EXPECTED_TYPES) {
            assertTrue(com.sqlmanager.common.dialect.DatabaseProductRegistry.acceptsDataSource(type), type);
            com.sqlmanager.common.dialect.DatabaseProduct.Verification expected =
                    ("MONGODB".equals(type) || "ELASTICSEARCH".equals(type) || "NEO4J".equals(type))
                            ? com.sqlmanager.common.dialect.DatabaseProduct.Verification.L2
                            : com.sqlmanager.common.dialect.DatabaseProduct.Verification.L1;
            assertEquals(expected,
                    com.sqlmanager.common.dialect.DatabaseProductRegistry.require(type).getVerification(), type);
        }
    }

    @Test
    void dataSourceValidationDoesNotRequireJdbcDriverForNonRelational() {
        DataSource ds = new DataSource();
        ds.setName("mongo");
        ds.setDbType("MONGODB");
        ds.setHost("127.0.0.1");
        ds.setPort(27017);
        ds.setDbName("dbx_probe");
        ds.setUsername("dbx_user");
        ds.setPassword("dbx_secret");
        // 非关系型不要求 JDBC 驱动类可加载；校验只做字段形状检查，不得抛异常。
        com.sqlmanager.common.security.DataSourceInputValidator.validate(ds, true);
    }

    private static ColumnMeta column(String name, String type, boolean primaryKey) {
        return ColumnMeta.builder()
                .columnName(name)
                .originalTypeName(type)
                .primaryKey(primaryKey)
                .nullable(!primaryKey)
                .build();
    }
}
