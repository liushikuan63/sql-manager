package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Real transactions and real H2 DDL; no worker process, no source connection, no production data. */
abstract class EtlParameterFixture {
    final ObjectMapper json = new ObjectMapper();
    JdbcDataSource dataSource;
    JdbcTemplate jdbc;
    EtlFlowStore store;

    @BeforeEach
    void initializeParameterFixture() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-parameter-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        store = newStore();
    }

    EtlFlowStore newStore() { return new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), json); }

    /** Creates, publishes and returns the published version id for one definition. */
    String publish(String definitionJson) {
        ObjectNode definition = (ObjectNode) read(definitionJson);
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Parameter flow", "", definition).get("id");
        return (String) store.publish(7L, flow, 1L, "publish", graph -> {
            ObjectNode frozen = json.createObjectNode().put("protocolVersion", graph.path("protocolVersion").asInt());
            frozen.set("definition", graph.deepCopy());
            frozen.putArray("connections");
            frozen.putArray("targetKeys").add(repeat('a', 32) + flow.replace("-", ""));
            return frozen;
        }).get("id");
    }

    String flowOf(String versionId) {
        return jdbc.queryForObject("SELECT flow_id FROM t_etl_flow_version WHERE id=?", String.class, versionId);
    }

    Map<String, Object> startRun(String versionId, String key, ObjectNode overrides) {
        ObjectNode definition = (ObjectNode) store.getVersion(flowOf(versionId), versionId).get("snapshot");
        ObjectNode resolved = EtlParameterContract.resolve(definition.get("definition"), overrides);
        EtlFlowStore.ResolvedParameters parameters = resolved == null ? null
                : new EtlFlowStore.ResolvedParameters(resolved, EtlParameterContract.hash(resolved));
        return store.createRun(7L, flowOf(versionId), versionId, key, parameters, () -> { });
    }

    JsonNode read(String text) {
        try {
            return json.readTree(text);
        } catch (Exception invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    static String repeat(char value, int length) {
        char[] text = new char[length];
        Arrays.fill(text, value);
        return new String(text);
    }

    static void assertCode(String code, int status, Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
    }

    static void assertContractCode(String code, Executable action) {
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class, action);
        assertEquals(code, failure.getCode());
    }

    Map<String, Object> parameters(String runId) { return newStore().runParameters(runId); }

    Map<String, Object> controls() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String table : Arrays.asList("t_etl_flow", "t_etl_flow_version", "t_etl_run", "t_etl_step_run", "t_etl_target_lock", "t_etl_request")) {
            result.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id"));
        }
        return result;
    }
}
