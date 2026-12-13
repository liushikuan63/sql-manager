package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 存活探针与就绪探针分工：/{@code health} 不依赖管理库，{@code /health/ready}
 * 才反映管理库是否可应答，并用 HTTP 200/503 供负载均衡摘流。
 */
class HealthControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void livenessStaysUpWithoutTouchingTheManagementDatabase() {
        HealthController controller = com.sqlmanager.config.TestExecutionGate.wire(new HealthController());

        Result<Map<String, Object>> result = controller.health();

        assertEquals(0, result.getCode());
        assertEquals("UP", result.getData().get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void readinessReportsUpWhenManagementDatabaseAnswers() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        HealthController controller = controllerWith(dataSource);

        ResponseEntity<Result<Map<String, Object>>> response = controller.ready();

        assertEquals(200, response.getStatusCodeValue());
        assertEquals("UP", response.getBody().getData().get("database"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void readinessReportsDownWhenManagementDatabaseFails() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("management database offline"));
        HealthController controller = controllerWith(dataSource);

        ResponseEntity<Result<Map<String, Object>>> response = controller.ready();

        assertEquals(503, response.getStatusCodeValue());
        assertEquals(503, response.getBody().getCode());
        // 失败响应不携带 data，避免公开端点回显内部连接信息
        assertEquals(null, response.getBody().getData());
    }

    @Test
    void connectivityAloneNeverMakesAnUnownedOrLostOwnerReady() {
        DataSource dataSource = mock(DataSource.class);
        HealthController controller = controllerWith(dataSource);
        com.sqlmanager.config.RuntimeExecutionGate gate = new com.sqlmanager.config.RuntimeExecutionGate(5000);
        ReflectionTestUtils.setField(controller, "executionGate", gate);
        assertEquals(503, controller.ready().getStatusCodeValue());
        org.mockito.Mockito.verifyNoInteractions(dataSource);
        gate = com.sqlmanager.config.TestExecutionGate.ready();
        gate.failClosed("TEST_LOST_LOCK");
        ReflectionTestUtils.setField(controller, "executionGate", gate);
        assertEquals(503, controller.ready().getStatusCodeValue());
        org.mockito.Mockito.verifyNoInteractions(dataSource);
        assertEquals("UP", controller.health().getData().get("status"));
    }

    private HealthController controllerWith(DataSource dataSource) {
        HealthController controller = com.sqlmanager.config.TestExecutionGate.wire(new HealthController());
        ReflectionTestUtils.setField(controller, "dataSource", dataSource);
        return controller;
    }
}
