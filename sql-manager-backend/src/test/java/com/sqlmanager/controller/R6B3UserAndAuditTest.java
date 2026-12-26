package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import com.sqlmanager.service.audit.OperationEventService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class R6B3UserAndAuditTest {

    @Test
    void userControllerProtectsLastAdminAndNeverExposesPassword() {
        // The mocked mapper never registers the columns used by the last-admin locking query.
        if (TableInfoHelper.getTableInfo(SysUser.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "user-audit"),
                    SysUser.class);
        }
        SysUserMapper mapper = mock(SysUserMapper.class);
        UserController controller = new UserController(mapper);
        ReflectionTestUtils.setField(controller, "operationEventService", mock(OperationEventService.class));

        Map<String, Object> createReq = new LinkedHashMap<String, Object>();
        createReq.put("username", "dba_alice");
        createReq.put("password", "StrongPass!2026");
        createReq.put("role", "DBA");
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any())).thenAnswer(invocation -> {
            invocation.<SysUser>getArgument(0).setId(2L);
            return 1;
        });
        Result<Map<String, Object>> created = controller.create(createReq, 1L);
        assertEquals(0, created.getCode());
        assertEquals("dba_alice", created.getData().get("username"));
        assertNull(created.getData().get("password"));

        // Negative: cannot disable the last active ADMIN
        SysUser onlyAdmin = new SysUser();
        onlyAdmin.setId(1L);
        onlyAdmin.setUsername("admin");
        onlyAdmin.setRole("ADMIN");
        onlyAdmin.setStatus(1);
        when(mapper.selectById(1L)).thenReturn(onlyAdmin);
        when(mapper.selectList(any())).thenReturn(Collections.singletonList(onlyAdmin));

        org.springframework.mock.web.MockHttpServletRequest req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setAttribute("userId", 1L);
        Result<Map<String, Object>> disableRes = controller.updateStatus(
                1L, Collections.<String, Object>singletonMap("status", "DISABLED"), req);
        assertEquals(400, disableRes.getCode());
        assertEquals("LAST_ADMIN_PROTECTED", disableRes.getMessage());
    }

    @Test
    void auditEventChainVerificationDetectsTampering() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r6b3_audit_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE t_operation_event (sequence_no BIGINT PRIMARY KEY, event_id VARCHAR(64), prev_hash VARCHAR(128), event_hash VARCHAR(128))");
        jdbc.update("INSERT INTO t_operation_event (sequence_no, event_id, prev_hash, event_hash) VALUES (1, 'evt-1', '', 'hash-1')");
        jdbc.update("INSERT INTO t_operation_event (sequence_no, event_id, prev_hash, event_hash) VALUES (2, 'evt-2', 'hash-1', 'hash-2')");

        AuditLogController auditController = new AuditLogController();
        auditController.setJdbcTemplate(jdbc);

        Result<Map<String, Object>> ok = auditController.verifyEventChain();
        assertTrue((Boolean) ok.getData().get("valid"));
        assertEquals(2, ok.getData().get("checkedCount"));

        // Tamper row 2's prev_hash
        jdbc.update("UPDATE t_operation_event SET prev_hash = 'tampered-hash' WHERE sequence_no = 2");
        Result<Map<String, Object>> broken = auditController.verifyEventChain();
        assertFalse((Boolean) broken.getData().get("valid"));
        assertEquals("evt-2", broken.getData().get("brokenEventId"));
    }
}
