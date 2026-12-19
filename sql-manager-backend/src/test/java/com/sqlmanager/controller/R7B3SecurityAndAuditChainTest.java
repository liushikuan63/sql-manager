package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R7B3SecurityAndAuditChainTest {

    @Test
    void auditEventChainDetectsTamperingAndFailsClosed() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r7b3_audit_test;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_operation_event ("
                + "sequence_no BIGINT PRIMARY KEY, "
                + "event_id VARCHAR(64), "
                + "prev_hash VARCHAR(128), "
                + "event_hash VARCHAR(128))");
        jdbc.update("INSERT INTO t_operation_event (sequence_no, event_id, prev_hash, event_hash) VALUES (1, 'evt-1', '', 'hash-1')");
        jdbc.update("INSERT INTO t_operation_event (sequence_no, event_id, prev_hash, event_hash) VALUES (2, 'evt-2', 'hash-1', 'hash-2')");

        AuditLogController controller = new AuditLogController();
        java.lang.reflect.Field f = AuditLogController.class.getDeclaredField("jdbcTemplate");
        f.setAccessible(true);
        f.set(controller, jdbc);

        Result<Map<String, Object>> ok = controller.verifyEventChain();
        assertEquals(0, ok.getCode());
        assertTrue(Boolean.TRUE.equals(ok.getData().get("valid")));
        assertEquals(2, ok.getData().get("checkedCount"));

        // Tamper prev_hash on sequence_no = 2
        jdbc.update("UPDATE t_operation_event SET prev_hash = 'tampered' WHERE sequence_no = 2");
        Result<Map<String, Object>> broken = controller.verifyEventChain();
        assertEquals(0, broken.getCode());
        assertFalse(Boolean.TRUE.equals(broken.getData().get("valid")));
        assertEquals(2L, ((Number) broken.getData().get("brokenSequenceNo")).longValue());
    }
}
