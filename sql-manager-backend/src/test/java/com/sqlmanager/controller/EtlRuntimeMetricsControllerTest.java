package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.ManagementSchemaManager;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EtlRuntimeMetricsControllerTest {
    @Test
    void returnsReadOnlyRuntimeMetricsWithoutSecrets() {
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        when(gate.getStateDescription()).thenReturn("READY");
        MockEnvironment env = new MockEnvironment()
                .withProperty("sql-manager.etl.notify.channel", "WEBHOOK")
                .withProperty("sql-manager.etl.notify.webhook-url", "https://hooks.example.com/secret-path")
                .withProperty("sql-manager.etl.notify.webhook-secret", "super-secret-key");

        EtlRuntimeMetricsController controller = new EtlRuntimeMetricsController(null, gate, env, null);
        Result<Map<String, Object>> result = controller.metrics();

        assertEquals(0, result.getCode());
        Map<String, Object> data = result.getData();
        assertEquals(Boolean.TRUE, data.get("runtimeReady"));
        assertEquals("READY", data.get("gateState"));
        assertEquals(ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION, data.get("schemaVersion"));
        assertEquals("WEBHOOK", data.get("notifyChannel"));
        assertEquals(Boolean.TRUE, data.get("webhookConfigured"));
        assertFalse(data.toString().contains("secret-path"));
        assertFalse(data.toString().contains("super-secret-key"));
    }

    @Test
    void readsSchemaVersionFromManagementLedgerScope() {
        org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:metrics-" + java.util.UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, "
                + "schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES ('management', 9, 7, CURRENT_TIMESTAMP)");

        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        when(gate.getStateDescription()).thenReturn("READY");
        EtlRuntimeMetricsController controller = new EtlRuntimeMetricsController(
                null, gate, new MockEnvironment(), jdbc);

        Result<Map<String, Object>> result = controller.metrics();
        assertEquals(0, result.getCode());
        assertEquals(9, result.getData().get("schemaVersion"));
    }
}
