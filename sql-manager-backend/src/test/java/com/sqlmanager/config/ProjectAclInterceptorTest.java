package com.sqlmanager.config;

import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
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
    private JdbcDataSource dataSource;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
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
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,"
                + "create_time,update_time,deleted) VALUES(2,'beta',3,4,8,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        member(4L, "OWNER");
        member(5L, "EDITOR");
        member(6L, "VIEWER");
        member(7L, "OWNER");
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_flow_project (flow_id VARCHAR(36) PRIMARY KEY, project_id BIGINT NOT NULL)");
        jdbc.update("INSERT INTO t_etl_flow(id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time)"
                        + " VALUES(?,?,?,1,?,?,4,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "33333333-3333-4333-8333-333333333333", "scope flow", "scope test", "{}", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        jdbc.update("INSERT INTO t_etl_flow_project(flow_id,project_id) VALUES(?,1)",
                "33333333-3333-4333-8333-333333333333");
        jdbc.update("INSERT INTO t_etl_flow(id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time)"
                        + " VALUES(?,?,?,1,?,?,4,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "77777777-7777-4777-8777-777777777777", "global flow", "scope test", "{}",
                "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc");
        jdbc.update("INSERT INTO t_etl_schedule(id,name,flow_id,version_id,version_no,cron_expr,timezone,"
                + "misfire_policy,misfire_grace_seconds,max_catchup_slots,overlap_policy,create_by,create_time,update_time) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "44444444-4444-4444-8444-444444444444", "scope schedule",
                "33333333-3333-4333-8333-333333333333", "55555555-5555-4555-8555-555555555555",
                1L, "0 0 * * * ?", "UTC", "SKIP", 60L, 3, "ALLOW", 4L);
        jdbc.update("INSERT INTO t_etl_run(id,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,"
                        + "execution_generation,create_by,create_time,update_time)"
                        + " VALUES(?,?,?,1,1,?,'QUEUED',1,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "66666666-6666-4666-8666-666666666666", "33333333-3333-4333-8333-333333333333",
                "55555555-5555-4555-8555-555555555555", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        HANDLED.set(0);

        mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilters(new ProjectScopeRequestFilter())
                .addInterceptors(new ProjectAclInterceptor(new ProjectAccessService(jdbc), jdbc))
                .build();
    }

    @Test
    void etlResourceMappingsFailClosedForMissingResourcesAndScheduleUsesActualRouteVariable() throws Exception {
        mvc.perform(get("/etl/flows/33333333-3333-4333-8333-333333333333")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(get("/etl/runs/66666666-6666-4666-8666-666666666666")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(get("/etl/schedules/44444444-4444-4444-8444-444444444444")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(3, HANDLED.get(), "mapped project resources are visible to their active member");

        mvc.perform(get("/etl/flows/missing-flow").requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/etl/runs/66666666-6666-4666-8666-666666666666")
                        .requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/etl/schedules/44444444-4444-4444-8444-444444444444")
                        .requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/etl/flows/77777777-7777-4777-8777-777777777777")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(get("/etl/flows/77777777-7777-4777-8777-777777777777")
                        .requestAttr("userId", 4L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        assertEquals(4, HANDLED.get(), "global ETL resources are operator-only");
    }

    @Test
    void readOnlyPostRoutesUseReadPermissionWhileMutationPostStillRequiresWrite() throws Exception {
        String flow = "33333333-3333-4333-8333-333333333333";
        mvc.perform(post("/etl/flows/" + flow + "/schema-diff").contentType("application/json").content("{}")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        mvc.perform(post("/etl/flows/promotion/diff").contentType("application/json")
                        .content("{\"targetFlowId\":\"" + flow + "\"}")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        mvc.perform(post("/workbench/explain").contentType("application/json").content("{\"projectId\":1}")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        assertEquals(3, HANDLED.get());

        mvc.perform(post("/etl/flows/" + flow + "/publish").contentType("application/json").content("{}")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden());
        assertEquals(3, HANDLED.get(), "read-only routes reach the handler; mutation remains blocked");
    }

    @Test
    void workbenchCannotIgnoreFlowOrScheduleBodyScope() throws Exception {
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"scopeType\":\"SCHEDULE\",\"scopeId\":\"44444444-4444-4444-8444-444444444444\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/workbench/explain").param("projectId", "2").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(2, HANDLED.get(), "authorized body resources resolve once; conflicting scopes stop before work");
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/workbench/explain").param("projectId", "2").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"scopeType\":\"SCHEDULE\",\"scopeId\":\"44444444-4444-4444-8444-444444444444\"}")
                        .requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(3, HANDLED.get(), "authorized resources reach workbench; denied/foreign resources do not");
    }

    @Test
    void projectScopeFromJsonBodyIsAuthorizedAndCannotBeOverriddenByQueryOrPath() throws Exception {
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"projectId\":1}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get());

        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"projectId\":999}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workbench/explain").param("projectId", "1")
                        .contentType("application/json").content("{\"projectId\":2}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(1, HANDLED.get(), "foreign and conflicting body scopes must be rejected before controller work");
    }

    @Test
    void invalidDuplicateAndConflictingProjectScopesFailClosed() throws Exception {
        mvc.perform(get("/workbench/explain").param("projectId", "1")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get());

        mvc.perform(get("/workbench/explain").param("projectId", "not-a-number")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/workbench/explain").param("projectId", "1", "1")
                        .requestAttr("userId", 6L).requestAttr("role", "VIEWER"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/projects/1").param("projectId", "2")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(1, HANDLED.get(), "invalid, duplicate and conflicting scope must be denied before the controller");
    }

    @Test
    void datasourceIdsInBodyMustMatchProjectAndPreviewCannotCombineForeignOrPartlyBoundSources() throws Exception {
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"projectId\":1,\"datasourceId\":3}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/projects/preview-ddl").contentType("application/json")
                        .content("{\"sourceId\":1,\"destSourceId\":4}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/projects/preview-ddl").contentType("application/json")
                        .content("{\"projectId\":2,\"sourceId\":1,\"destSourceId\":2}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/projects/preview-ddl").contentType("application/json")
                        .content("{\"sourceId\":1,\"destSourceId\":999}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(0, HANDLED.get(), "foreign and partly bound datasource pairs must be rejected before preview work");

        mvc.perform(post("/projects/preview-ddl").contentType("application/json")
                        .content("{\"sourceId\":900,\"destSourceId\":901}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get(), "operator-only drafts remain available for wholly unbound datasource pairs");
    }

    @Test
    void alertFlowAndScheduleScopesResolveUuidResourcesAndRejectUnknownOrForeignScope() throws Exception {
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"SCHEDULE\",\"scopeId\":\"44444444-4444-4444-8444-444444444444\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(2, HANDLED.get());

        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"missing-flow\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"SCHEDULE\",\"scopeId\":\"44444444-4444-4444-8444-444444444444\"}")
                        .requestAttr("userId", 99L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"UNKNOWN\",\"scopeId\":\"x\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"PROJECT\",\"scopeId\":\"1\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(2, HANDLED.get(), "unknown, PROJECT and non-member resource scopes must stop before alert work");

        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"FLOW\",\"scopeId\":\"77777777-7777-4777-8777-777777777777\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"scopeType\":\"GLOBAL\"}")
                        .requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isForbidden());
        assertEquals(2, HANDLED.get(), "only ADMIN may manage GLOBAL rules; project rule scopes remain authorized by membership");
    }

    @Test
    void invalidBodyProjectIdsFailClosedAndUnscopedRouteRemainsAvailable() throws Exception {
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"projectId\":\"not-a-number\"}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workbench/explain").contentType("application/json")
                        .content("{\"projectId\":0}")
                        .requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isNotFound());
        assertEquals(0, HANDLED.get());
        mvc.perform(get("/workbench/explain").requestAttr("userId", 4L).requestAttr("role", "DBA"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get(), "a route with no project or datasource scope is unaffected");
    }

    @Test
    void auditStoreFailureFailsClosedBeforeForbiddenMutation() throws Exception {
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64), schema_version INT)");
        jdbc.update("INSERT INTO t_management_schema_version(scope,schema_version) VALUES('management',8)");
        ProjectAclInterceptor interceptor = new ProjectAclInterceptor(new ProjectAccessService(jdbc), jdbc);
        ReflectionTestUtils.setField(interceptor, "operationEvents",
                new OperationEventService(jdbc, new DataSourceTransactionManager(dataSource)));
        mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilters(new ProjectScopeRequestFilter())
                .addInterceptors(interceptor)
                .build();

        mvc.perform(delete("/projects/1").requestAttr("userId", 5L).requestAttr("role", "DBA"))
                .andExpect(status().isServiceUnavailable());
        assertEquals(0, HANDLED.get(), "audit failure must stop the forbidden operation before controller execution");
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
    @org.springframework.context.annotation.Profile("acl-probe")
    static class ProbeController {

        @GetMapping("/etl/flows/{flowId}")
        Map<String, Object> etlFlow(@PathVariable String flowId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("flowId", flowId);
        }

        @PostMapping("/etl/flows/{flowId}/schema-diff")
        Map<String, Object> schemaDiff(@PathVariable String flowId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("flowId", flowId);
        }

        @PostMapping("/etl/flows/promotion/diff")
        Map<String, Object> promotionDiff(@org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("targetFlowId", body.get("targetFlowId"));
        }

        @PostMapping("/etl/flows/{flowId}/publish")
        Map<String, Object> publishFlow(@PathVariable String flowId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("flowId", flowId);
        }

        @GetMapping("/etl/runs/{runId}")
        Map<String, Object> etlRun(@PathVariable String runId) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("runId", runId);
        }

        @GetMapping("/etl/schedules/{id}")
        Map<String, Object> etlSchedule(@PathVariable String id) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("scheduleId", id);
        }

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

        @PostMapping("/projects/preview-ddl")
        Map<String, Object> previewDdl(@org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("preview", true);
        }

        @PostMapping("/alerts/rules")
        Map<String, Object> saveAlertRule(@org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("scopeType", body.get("scopeType"));
        }

        @GetMapping("/workbench/explain")
        Map<String, Object> scopedWorkbench() {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("scoped", true);
        }

        @PostMapping("/workbench/explain")
        Map<String, Object> scopedWorkbench(@org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
            HANDLED.incrementAndGet();
            return java.util.Collections.singletonMap("scope", body.get("projectId"));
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
