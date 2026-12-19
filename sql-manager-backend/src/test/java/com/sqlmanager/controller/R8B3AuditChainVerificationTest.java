package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.audit.OperationEventService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R8B3AuditChainVerificationTest {

    @Test
    void verifyDelegatesToCanonicalOperationEventServiceAndDetectsDetailJsonTampering() {
        String db = "r8b3_" + UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + db + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_operation_event ("
                + "event_id VARCHAR(64) PRIMARY KEY, "
                + "sequence_no BIGINT NOT NULL UNIQUE, "
                + "actor_id BIGINT, "
                + "action VARCHAR(64) NOT NULL, "
                + "target_type VARCHAR(64) NOT NULL, "
                + "target_id VARCHAR(128) NOT NULL, "
                + "detail_json CLOB NOT NULL, "
                + "occurred_at TIMESTAMP(6) NOT NULL, "
                + "prev_hash VARCHAR(64) NOT NULL, "
                + "event_hash VARCHAR(64) NOT NULL, "
                + "algorithm_version INT NOT NULL DEFAULT 1)");
        jdbc.execute("CREATE TABLE t_operation_event_head ("
                + "id SMALLINT PRIMARY KEY, last_sequence BIGINT NOT NULL, last_hash VARCHAR(64) NOT NULL, "
                + "revision BIGINT NOT NULL, updated_at TIMESTAMP(6) NOT NULL)");
        jdbc.update("INSERT INTO t_operation_event_head (id, last_sequence, last_hash, revision, updated_at) "
                + "VALUES (1, 0, ?, 0, CURRENT_TIMESTAMP)",
                "0000000000000000000000000000000000000000000000000000000000000000");

        OperationEventService eventService = new OperationEventService(jdbc, new DataSourceTransactionManager(ds));
        eventService.appendDenied(1L, "USER_CREATE", "USER", "u1", Collections.<String, Object>singletonMap("role", "DBA"));
        eventService.appendDenied(1L, "USER_DISABLE", "USER", "u1", Collections.<String, Object>singletonMap("status", 0));

        AuditLogController controller = new AuditLogController();
        ReflectionTestUtils.setField(controller, "jdbcTemplate", jdbc);
        ReflectionTestUtils.setField(controller, "operationEventService", eventService);

        // 1. Intact chain verifies true with checkedCount=2
        Result<Map<String, Object>> ok = controller.verifyEventChain();
        assertEquals(0, ok.getCode());
        assertEquals(Boolean.TRUE, ok.getData().get("valid"));
        assertEquals(2, ((Number) ok.getData().get("checkedCount")).intValue());
        assertEquals("CANONICAL_SHA256", ok.getData().get("mode"));

        // 2. Tamper detail_json WITHOUT changing prev_hash/event_hash -> canonical SHA-256 MUST fail!
        jdbc.update("UPDATE t_operation_event SET detail_json = '{\"role\":\"ADMIN\"}' WHERE sequence_no = 1");
        Result<Map<String, Object>> tampered = controller.verifyEventChain();
        assertEquals(0, tampered.getCode());
        assertFalse(Boolean.TRUE.equals(tampered.getData().get("valid")));
        assertTrue(String.valueOf(tampered.getData().get("error")).contains("hash mismatch"));
    }
}
