package com.sqlmanager.config;

import com.sqlmanager.service.ProjectAccessService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * EXP-15A: the ACL interceptor must refuse before the controller runs, distinguish roles, resolve
 * task/report paths to their project, and publish the effective role for the read model.
 */
class ProjectAclInterceptorTest {

    private static final AtomicInteger HANDLED = new AtomicInteger();

    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:acl-http-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,"
                + "create_time,update_time,deleted) VALUES(1,'alpha',1,2,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        jdbc.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status)"
                + " VALUES(11,1,'s','orders','d','orders',1)");
        jdbc.update("INSERT INTO t_validation_report(id,task_id,check_type,result,create_time)"
                + " VALUES(21,11,1,1,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_validation_repair(id,report_id,task_id,execution_generation,create_by,status,"
                + "target_state,manifest,create_time,update_time)"
                + " VALUES('11111111-1111-4111-8111-111111111111',21,11,1,7,'READY','TARGET','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        member(4L, "OWNER");
        member(5L, "EDITOR");
        member(6L, "VIEWER");
        member(7L, "OWNER");
        HANDLED.set(0);

        mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addInterceptors(new ProjectAclInterceptor(new ProjectAccessService(jdbc), jdbc))
                .build();
    }

    @Test
    void nonMemberAndMissingProjectShareTheSame404AndNeverReachTheController() throws Exception {
        mvc.perform(get("/projects/1").requestAttr("userId", 99L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageKey").value("project.notFound"));
        mvc.perform(get("/projects/777").requestAttr("userId", 4L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageKey").value("project.notFound"));
        assertEquals(0, HANDLED.get(), "denied requests must not reach the controller");
    }

    @Test
    void membersReadAndAdminsPass() throws Exception {
        mvc.perform(get("/projects/1").requestAttr("userId", 4L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveRole").value("OWNER"));
        mvc.perform(get("/projects/1").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveRole").value("VIEWER"));
        mvc.perform(get("/projects/1").requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveRole").value("ADMIN"));
        assertEquals(3, HANDLED.get());
    }

    @Test
    void globalViewerCannotWriteEvenAsProjectOwnerAndViewerMembersCannotWrite() throws Exception {
        mvc.perform(post("/projects/1/tasks").requestAttr("userId", 4L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/projects/1/tasks").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/projects/1/tasks").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get());
    }

    @Test
    void dbaWithoutMembershipIsRefusedAndOwnerMayDelete() throws Exception {
        mvc.perform(post("/projects/1/tasks").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/projects/1").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/projects/1").requestAttr("userId", 4L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        // An ADMIN may manage a project it is not a member of.
        mvc.perform(delete("/projects/1").requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(status().isOk());
        mvc.perform(get("/validation/reports/21/repairs").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/validation/reports/21/repairs").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
    }

    @Test
    void taskAndReportPathsResolveToTheirProject() throws Exception {
        mvc.perform(get("/tasks/11/progress").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveRole").value("VIEWER"));
        mvc.perform(get("/tasks/999/progress").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/validation/reports/21").requestAttr("userId", 99L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/validation/reports/21").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
    }

    @Test
    void membershipWritesRequireAnOwner() throws Exception {
        mvc.perform(post("/projects/1/members").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/projects/1/members").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/projects/1/members").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
    }

    @Test
    void revocationTakesEffectImmediately() throws Exception {
        mvc.perform(get("/projects/1").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        jdbc.update("UPDATE t_project_member SET deleted=1 WHERE project_id=1 AND user_id=6");
        mvc.perform(get("/projects/1").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
    }

    @Test
    void editorsMayOperateButOnlyOwnersMayCancel() throws Exception {
        mvc.perform(post("/tasks/11/start").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/tasks/11/cancel").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/tasks/11/cancel").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
    }

    @Test
    void repairRecordsAreScopedThroughTheirReportProject() throws Exception {
        jdbc.update("UPDATE t_validation_repair SET create_by=7 WHERE id='11111111-1111-4111-8111-111111111111'");
        mvc.perform(get("/validation/repairs/missing").requestAttr("userId", 99L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/validation/repairs/11111111-1111-4111-8111-111111111111").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/validation/repairs/11111111-1111-4111-8111-111111111111/apply").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/validation/repairs/11111111-1111-4111-8111-111111111111/apply").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/validation/repairs/11111111-1111-4111-8111-111111111111/apply").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(get("/validation/reports/21/repairs").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/validation/reports/21/repairs").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 2L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/validation/reports/21/repairs/preview").requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
    }

    private void member(long userId, String role) {
        jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,"
                        + "create_time,update_time,deleted) VALUES(1,?,?,1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                userId, role, userId, userId);
    }

    /** Mirrors the real mappings so the interceptor sees the same template patterns. */
    @RestController
    static class ProbeController {

        @GetMapping("/projects/{id}")
        Map<String, Object> detail(@PathVariable Long id, @RequestAttribute("projectAclRole") String role) {
            HANDLED.incrementAndGet();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", id);
            body.put("effectiveRole", role);
            return body;
        }

        @PostMapping("/projects/{projectId}/tasks")
        Map<String, Object> createTasks(@PathVariable Long projectId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("projectId", projectId);
        }

        @DeleteMapping("/projects/{id}")
        Map<String, Object> remove(@PathVariable Long id) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("deleted", id);
        }

        @GetMapping("/tasks/{taskId}/progress")
        Map<String, Object> progress(@PathVariable Long taskId, @RequestAttribute("projectAclRole") String role) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("effectiveRole", role);
        }

        @GetMapping("/validation/reports/{reportId}")
        Map<String, Object> report(@PathVariable Long reportId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("reportId", reportId);
        }

        @PostMapping("/projects/{projectId}/members")
        Map<String, Object> addMember(@PathVariable Long projectId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("memberOf", projectId);
        }

        @PostMapping("/tasks/{taskId}/{action}")
        Map<String, Object> taskAction(@PathVariable Long taskId, @PathVariable String action) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("action", action);
        }

        @GetMapping("/validation/repairs/{repairId}")
        Map<String, Object> repair(@PathVariable String repairId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("repairId", repairId);
        }

        @PostMapping("/validation/repairs/{repairId}/apply")
        Map<String, Object> applyRepair(@PathVariable String repairId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("applied", repairId);
        }

        @GetMapping("/validation/reports/{reportId}/repairs")
        Map<String, Object> repairHistory(@PathVariable Long reportId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("reportId", reportId);
        }

        @PostMapping("/validation/reports/{reportId}/repairs/preview")
        Map<String, Object> repairPreview(@PathVariable Long reportId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("reportId", reportId);
        }
    }
}
