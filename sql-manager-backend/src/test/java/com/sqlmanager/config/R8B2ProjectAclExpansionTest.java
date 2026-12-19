package com.sqlmanager.config;

import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.entity.ProjectMember;
import com.sqlmanager.service.ProjectAccessService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class R8B2ProjectAclExpansionTest {

    public void dummyHandler() {
    }

    @Test
    void etlFlowAndWorkbenchWithProjectIdEnforceProjectMembershipAndDenyNonMemberWith404() throws Exception {
        String db = "r8b2_" + UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + db + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        // Use real schema mapping table t_etl_flow_project (t_etl_flow itself has no project_id column)
        jdbc.execute("CREATE TABLE t_etl_flow (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128))");
        jdbc.execute("CREATE TABLE t_etl_flow_project (flow_id VARCHAR(64) PRIMARY KEY, project_id BIGINT NOT NULL)");
        jdbc.update("INSERT INTO t_etl_flow (id, name) VALUES ('flow-p10', 'Orders ETL')");
        jdbc.update("INSERT INTO t_etl_flow_project (flow_id, project_id) VALUES ('flow-p10', 10)");

        ProjectAccessService access = Mockito.mock(ProjectAccessService.class);
        ProjectMember editor = new ProjectMember();
        editor.setProjectId(10L);
        editor.setUserId(7L);
        editor.setRole("EDITOR");
        when(access.requireRead(10L, 7L, "DBA")).thenReturn(editor);
        when(access.requireWrite(10L, 7L, "DBA")).thenReturn(editor);
        when(access.requireRead(10L, 99L, "DBA")).thenThrow(ProjectAccessException.notFound());
        when(access.requireWrite(10L, 99L, "DBA")).thenThrow(ProjectAccessException.forbidden());

        ProjectAclInterceptor interceptor = new ProjectAclInterceptor(access, jdbc);
        HandlerMethod hm = new HandlerMethod(this, R8B2ProjectAclExpansionTest.class.getMethod("dummyHandler"));

        // 1. Non-member reading project-bound ETL flow -> 404 anti-enumeration
        MockHttpServletRequest nonMemberReq = new MockHttpServletRequest("GET", "/etl/flows/flow-p10");
        nonMemberReq.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/etl/flows/{flowId}");
        nonMemberReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Collections.singletonMap("flowId", "flow-p10"));
        nonMemberReq.setAttribute("userId", 99L);
        nonMemberReq.setAttribute("role", "DBA");
        MockHttpServletResponse nonMemberResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(nonMemberReq, nonMemberResp, hm));
        assertEquals(404, nonMemberResp.getStatus());

        // 2. Member reading project-bound ETL flow -> passes
        MockHttpServletRequest memberReq = new MockHttpServletRequest("GET", "/etl/flows/flow-p10");
        memberReq.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/etl/flows/{flowId}");
        memberReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Collections.singletonMap("flowId", "flow-p10"));
        memberReq.setAttribute("userId", 7L);
        memberReq.setAttribute("role", "DBA");
        MockHttpServletResponse memberResp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(memberReq, memberResp, hm));

        // 3. Non-member reading /workbench/explain?projectId=10 -> 404 anti-enumeration
        MockHttpServletRequest wbReq = new MockHttpServletRequest("POST", "/workbench/explain");
        wbReq.setParameter("projectId", "10");
        wbReq.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/workbench/explain");
        wbReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Collections.emptyMap());
        wbReq.setAttribute("userId", 99L);
        wbReq.setAttribute("role", "DBA");
        MockHttpServletResponse wbResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(wbReq, wbResp, hm));
        assertEquals(404, wbResp.getStatus());
    }
}
