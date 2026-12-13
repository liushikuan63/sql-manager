package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EXP-08B isolation proof: two independent management databases each hold a live data source
 * named "main" with different identity. The same logical definition publishes into both and
 * reads back a different immutable binding without leaking credentials.
 */
class EtlEnvironmentFlowStoreTest {
    private static final String FLOW = "10000000-0000-8000-8000-000000000001";


    private final ObjectMapper json = new ObjectMapper();

    @Test
    void twoIsolatedDeploymentsResolveSameNameToDifferentIdentitiesAndReadBackTheirBindings() throws Exception {
        Deployment dev = deployment("dev", "Development", "db-dev.internal", "orders-dev", "cipher-dev", true);
        Deployment prod = deployment("prod", "Production", "db-prod.internal", "orders-prod", "cipher-prod", false);

        assertNotEquals(dev.dataSource.getId(), prod.dataSource.getId());
        assertNotEquals(EtlJdbcCompiler.configurationHash(dev.dataSource), EtlJdbcCompiler.configurationHash(prod.dataSource));
        assertNotEquals(dev.sinkIdentity, prod.sinkIdentity);
        assertNotEquals(dev.serverIdentity, prod.serverIdentity);

        Map<String, Object> devVersion = publish(dev, 1L, "dev-publish", dev.environment);
        Map<String, Object> prodVersion = publish(prod, 1L, "prod-publish", prod.environment);
        dev.versionId = (String) devVersion.get("id");
        prod.versionId = (String) prodVersion.get("id");

        assertEquals("dev", devVersion.get("environmentCode"));
        assertEquals("prod", prodVersion.get("environmentCode"));
        assertBinding(devVersion, dev);
        assertBinding(prodVersion, prod);

        assertEquals(devVersion.get("bindingsHash"), dev.store.getVersion(dev.flow(), (String) devVersion.get("id")).get("bindingsHash"));
        assertEquals(prodVersion.get("bindingsHash"), prod.store.getVersion(prod.flow(), (String) prodVersion.get("id")).get("bindingsHash"));
        assertNotEquals(devVersion.get("bindingsHash"), prodVersion.get("bindingsHash"));

        for (Deployment deployment : Arrays.asList(dev, prod)) {
            Map<String, Object> stored = deployment.store.getVersion(deployment.flow(), (String) deployment.versionId);
            String encoded = deployment.jdbc.queryForObject("SELECT bindings_json FROM t_etl_flow_version WHERE id=?",
                    String.class, deployment.versionId);
            assertEquals(sha256(encoded), stored.get("bindingsHash"));
            assertFalse(encoded.contains(deployment.dataSource.getHost()));
            assertFalse(encoded.contains(deployment.dataSource.getUsername()));
            assertFalse(encoded.contains(deployment.dataSource.getPassword()));
        }

        Map<String, Object> page = dev.store.listVersions(dev.flow(), 1, 20);
        @SuppressWarnings("unchecked") List<Map<String, Object>> records = (List<Map<String, Object>>) page.get("records");
        assertEquals("dev", records.get(0).get("environmentCode"));
        assertTrue(records.get(0).containsKey("bindingsHash"));
        assertFalse(records.get(0).containsKey("binding"));
        assertFalse(records.get(0).containsKey("bindingsJson"));
    }

    @Test
    void missingAndAmbiguousReferencesFailBeforeAnyVersionIsCreated() throws Exception {
        Deployment deployment = deployment("dev", "Development", "db.internal", "orders", "cipher", false);
        when(deployment.mapper.selectActiveByName("main")).thenReturn(Collections.emptyList());
        assertCode("ETL_ENVIRONMENT_BINDING_MISSING", 422, () -> publish(deployment, 1L, "missing", deployment.environment));
        assertEquals(0, count(deployment, "t_etl_flow_version"));

        when(deployment.mapper.selectActiveByName("main"))
                .thenReturn(Arrays.asList(deployment.dataSource, deployment.dataSource));
        assertCode("ETL_ENVIRONMENT_BINDING_AMBIGUOUS", 409, () -> publish(deployment, 1L, "ambiguous", deployment.environment));
        assertEquals(0, count(deployment, "t_etl_flow_version"));

        when(deployment.mapper.selectActiveByName("main"))
                .thenReturn(Collections.singletonList(deployment.dataSource));
        Map<String, Object> version = publish(deployment, 1L, "ok", deployment.environment);
        assertNotNull(version.get("binding"));
    }

    @Test
    void legacyPublishKeepsHistoricalShapeAndOldSnapshotsStayImmutable() throws Exception {
        Deployment deployment = deployment("dev", "Development", "db-dev.internal", "orders-dev", "cipher", false);
        String flow = deployment.flow();

        ObjectNode first = snapshot(deployment, deployment.definition);
        Map<String, Object> v1 = deployment.store.publish(7L, flow, 1L, "v1", definition -> first.deepCopy());
        assertFalse(v1.containsKey("binding"));
        assertFalse(v1.containsKey("environmentCode"));
        assertFalse(v1.containsKey("bindingsHash"));
        String firstSnapshot = deployment.store.getVersion(flow, (String) v1.get("id")).get("snapshot").toString();
        String firstHash = (String) deployment.store.getVersion(flow, (String) v1.get("id")).get("snapshotHash");

        ObjectNode second = snapshot(deployment, deployment.definition);
        ((ObjectNode) second.path("plan").path("source")).put("connectionId", 99L).put("configurationHash", repeat('c', 64))
                .put("tableIdentity", repeat('d', 64)).put("serverIdentity", repeat('e', 64));
        deployment.store.updateDraft(7L, flow, 1L, "Flow", "", deployment.definition);
        Map<String, Object> v2 = deployment.store.publish(7L, flow, 2L, "v2", deployment.environment, definition -> second.deepCopy());

        assertEquals(firstSnapshot, deployment.store.getVersion(flow, (String) v1.get("id")).get("snapshot").toString());
        assertEquals(firstHash, deployment.store.getVersion(flow, (String) v1.get("id")).get("snapshotHash"));
        Map<String, Object> run = deployment.store.createRun(7L, flow, (String) v1.get("id"), "run-v1", () -> { });
        assertEquals(firstHash, run.get("snapshotHash"));
        assertEquals(v1.get("id"), run.get("versionId"));
        assertTrue(deployment.store.isTargetLocked(deployment.sinkIdentity));
        assertEquals("dev", v2.get("environmentCode"));
        assertNotNull(v2.get("binding"));
    }

    @Test
    void tamperedBindingFailsClosed() throws Exception {
        Deployment deployment = deployment("dev", "Development", "db.internal", "orders", "cipher", false);
        Map<String, Object> version = publish(deployment, 1L, "tamper", deployment.environment);
        deployment.jdbc.update("UPDATE t_etl_flow_version SET bindings_hash=? WHERE id=?", repeat('0', 64), version.get("id"));
        assertCode("ETL_ENVIRONMENT_BINDING_CORRUPT", 503,
                () -> deployment.store.getVersion(deployment.flow(), (String) version.get("id")));

        deployment.jdbc.update("UPDATE t_etl_flow_version SET bindings_json=NULL WHERE id=?", version.get("id"));
        assertCode("ETL_ENVIRONMENT_BINDING_CORRUPT", 503,
                () -> deployment.store.getVersion(deployment.flow(), (String) version.get("id")));
    }

    @Test
    void staleRevisionAndCompilerFailureLeaveNoVersion() throws Exception {
        Deployment deployment = deployment("dev", "Development", "db.internal", "orders", "cipher", false);
        assertCode("ETL_REVISION_CONFLICT", 409,
                () -> publish(deployment, 99L, "stale", deployment.environment));
        assertEquals(0, count(deployment, "t_etl_flow_version"));
        assertCode("ETL_ENVIRONMENT_BINDING_MISSING", 422,
                () -> deployment.store.publish(7L, deployment.flow(), 1L, "interrupted", deployment.environment,
                        definition -> { throw new EtlFlowException("ETL_ENVIRONMENT_BINDING_MISSING", 422); }));
        assertEquals(0, count(deployment, "t_etl_flow_version"));
    }

    private Map<String, Object> publish(Deployment deployment, long revision, String key, EtlEnvironment environment)
            throws Exception {
        deployment.definition = (ObjectNode) deployment.store.getFlow(deployment.flow()).get("definition");
        if (revision == 2L) {
            deployment.store.updateDraft(7L, deployment.flow(), 1L, "Flow", "", deployment.definition);
        }
        return deployment.store.publish(7L, deployment.flow(), revision, key, environment,
                definition -> snapshot(deployment, definition));
    }

    private void assertBinding(Map<String, Object> version, Deployment deployment) {
        JsonNode binding = (JsonNode) version.get("binding");
        assertNotNull(binding);
        assertEquals(1, binding.path("schemaVersion").asInt());
        assertEquals(deployment.environment.getCode(), binding.path("environment").path("code").asText());
        assertEquals(EtlEnvironment.RESOLUTION, binding.path("environment").path("resolution").asText());
        assertEquals(2, binding.path("entries").size());
        JsonNode sink = binding.path("entries").get(0);
        assertEquals("sink", sink.path("nodeId").asText());
        assertEquals("JDBC_SINK", sink.path("kind").asText());
        assertEquals("REF", sink.path("mode").asText());
        assertEquals("main", sink.path("ref").asText());
        assertEquals(deployment.dataSource.getId().longValue(), sink.path("connectionId").asLong());
        assertEquals(EtlJdbcCompiler.configurationHash(deployment.dataSource), sink.path("configurationHash").asText());
        assertEquals(deployment.sinkIdentity, sink.path("tableIdentity").asText());
        assertEquals(deployment.serverIdentity, sink.path("serverIdentity").asText());
        assertEquals(version.get("bindingsHash"), EtlEnvironmentBinding.hash((ObjectNode) binding));
    }

    private Deployment deployment(String code, String name, String host, String dbName, String cipher,
                                  boolean occupyFirstId) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:exp08b-" + code + "-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        if (occupyFirstId) {
            insertDataSource(jdbc, "occupied", host, dbName, cipher);
        }
        insertDataSource(jdbc, "main", host, dbName, cipher);
        DataSource dataSource = jdbc.queryForObject("SELECT * FROM t_data_source WHERE name='main'", (row, index) -> {
            DataSource value = new DataSource();
            value.setId(row.getLong("id"));
            value.setName(row.getString("name"));
            value.setDbType(row.getString("db_type"));
            value.setHost(row.getString("host"));
            value.setPort(row.getInt("port"));
            value.setDbName(row.getString("db_name"));
            value.setUsername(row.getString("username"));
            value.setPassword(row.getString(passwordColumn(jdbc)));
            value.setCharset(row.getString("charset"));
            value.setDeleted(row.getInt("deleted"));
            value.setUpdateTime(row.getTimestamp("update_time") == null ? null
                    : row.getTimestamp("update_time").toLocalDateTime());
            return value;
        });
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectActiveByName(anyString())).thenReturn(Collections.singletonList(dataSource));
        EtlFlowStore store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(ds), json);
        ObjectNode definition = definition();
        String flow = (String) store.create(7L, "create-" + code, "Flow", "", definition).get("id");
        EtlEnvironment environment = new EtlEnvironment(code, name);
        Deployment deployment = new Deployment(store, jdbc, mapper, dataSource, environment, definition, flow);
        return deployment;
    }

    private void insertDataSource(JdbcTemplate jdbc, String name, String host, String dbName, String cipher) {
        String passwordColumn = passwordColumn(jdbc);
        jdbc.update("INSERT INTO t_data_source (name,db_type,host,port,db_name,username,\"" + passwordColumn
                        + "\",charset,create_by,deleted) VALUES(?,?,?,?,?,?,?,?,?,0)",
                name, "POSTGRESQL", host, 5432, dbName, "reader", cipher, "utf8mb4", 1L);
    }

    private static String passwordColumn(JdbcTemplate jdbc) {
        List<String> columns = jdbc.queryForList("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='T_DATA_SOURCE'", String.class);
        for (String column : columns) {
            String lower = column.toLowerCase(java.util.Locale.ROOT);
            if (!Arrays.asList("id", "name", "db_type", "host", "port", "db_name", "username", "charset",
                    "create_by", "create_time", "update_time", "deleted").contains(lower)) {
                return column;
            }
        }
        throw new IllegalStateException("required data source column missing");
    }

    private ObjectNode definition() {
        ObjectNode definition = json.createObjectNode().put("protocolVersion", 1);
        definition.putArray("nodes")
                .addObject().put("id", "source").put("kind", "JDBC_SOURCE")
                .set("config", json.createObjectNode().put("dataSourceRef", "main").put("schema", "public").put("table", "orders"));
        definition.withArray("nodes").addObject().put("id", "map").put("kind", "MAP")
                .set("config", json.createObjectNode().putArray("mappings"));
        definition.withArray("nodes").addObject().put("id", "sink").put("kind", "JDBC_SINK")
                .set("config", json.createObjectNode().put("dataSourceRef", "main").put("schema", "public").put("table", "orders_copy"));
        definition.putArray("edges");
        return definition;
    }

    private ObjectNode snapshot(Deployment deployment, JsonNode definition) {
        DataSource resolved;
        try {
            resolved = EtlEnvironmentBinding.resolve(deployment.mapper, "main");
        } catch (EtlFlowException failure) {
            throw failure;
        }
        String configurationHash = EtlJdbcCompiler.configurationHash(resolved);
        ObjectNode snapshot = json.createObjectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", resolved, configurationHash, deployment.sourceIdentity, deployment.serverIdentity));
        plan.set("sink", table("sink", resolved, configurationHash, deployment.sinkIdentity, deployment.serverIdentity));
        plan.putArray("mappings");
        plan.putObject("budgets");
        snapshot.putArray("connections").addObject().put("id", resolved.getId())
                .put("configurationHash", configurationHash).put("credentialRef", "datasource:" + resolved.getId());
        snapshot.putArray("targetKeys").add(deployment.sinkIdentity);
        return snapshot;
    }

    private ObjectNode table(String nodeId, DataSource dataSource, String configurationHash, String tableIdentity, String serverIdentity) {
        ObjectNode table = json.createObjectNode().put("nodeId", nodeId).put("connectionId", dataSource.getId())
                .put("configurationHash", configurationHash).put("dialect", "POSTGRESQL")
                .put("catalog", dataSource.getDbName()).put("schema", "public")
                .put("table", "source".equals(nodeId) ? "orders" : "orders_copy")
                .put("tableIdentity", tableIdentity).put("serverIdentity", serverIdentity)
                .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        table.putArray("columns");
        return table;
    }

    private int count(Deployment deployment, String table) {
        return deployment.jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest) {
            hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        }
        return hex.toString();
    }

    private static String repeat(char value, int count) {
        char[] text = new char[count];
        Arrays.fill(text, value);
        return new String(text);
    }

    private static final class Deployment {
        final EtlFlowStore store;
        final JdbcTemplate jdbc;
        final DataSourceMapper mapper;
        final DataSource dataSource;
        final EtlEnvironment environment;
        final String sourceIdentity, sinkIdentity, serverIdentity;
        ObjectNode definition;
        final String flowId;
        String versionId;

        Deployment(EtlFlowStore store, JdbcTemplate jdbc, DataSourceMapper mapper, DataSource dataSource,
                   EtlEnvironment environment, ObjectNode definition, String flowId) {
            this.store = store;
            this.jdbc = jdbc;
            this.mapper = mapper;
            this.dataSource = dataSource;
            this.environment = environment;
            this.definition = definition;
            this.flowId = flowId;
            char base = environment.getCode().startsWith("prod") ? 'd' : 'a';
            this.sourceIdentity = repeat(base, 64);
            this.sinkIdentity = repeat((char) (base + 1), 64);
            this.serverIdentity = repeat((char) (base + 2), 64);
        }

        String flow() { return flowId; }
    }
}