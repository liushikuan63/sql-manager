package com.sqlmanager.config;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.alert.AlertCenterService;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProjectAclCollectionScopeTest {
    private static final AtomicInteger HANDLED = new AtomicInteger();
    private JdbcTemplate jdbc;
    private MockMvc mvc;
    private AlertCenterService alerts;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:acl-collections-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql"),
                new ClassPathResource("sql/migration/v9-h2.sql"),
                new ClassPathResource("sql/migration/v11-h2.sql"),
                new ClassPathResource("sql/migration/v12-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(1,'alpha',1,2,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,create_time,update_time,deleted)"
                + " VALUES(2,'beta',3,4,8,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        projectMember(5,1,"EDITOR");
        projectMember(9,2,"OWNER");
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_flow_project (flow_id VARCHAR(36) PRIMARY KEY, project_id BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_flow (id VARCHAR(36) PRIMARY KEY, name VARCHAR(128), description VARCHAR(256), revision BIGINT DEFAULT 1, definition_json CLOB DEFAULT '{}', definition_hash VARCHAR(64) DEFAULT '', create_by BIGINT DEFAULT 1, update_by BIGINT DEFAULT 1, create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_run (id VARCHAR(36) PRIMARY KEY, flow_id VARCHAR(36), status VARCHAR(32), create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO t_etl_flow(id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time) VALUES(?,?,'',1,'{}',?,5,5,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","33333333-3333-4333-8333-333333333333","flow-a",repeat('a',64));
        jdbc.update("INSERT INTO t_etl_flow(id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time) VALUES(?,?,'',1,'{}',?,9,9,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","77777777-7777-4777-8777-777777777777","flow-b",repeat('b',64));
        jdbc.update("INSERT INTO t_etl_flow_project(flow_id,project_id,revision,created_by,created_at) VALUES(?,1,1,5,CURRENT_TIMESTAMP)", "33333333-3333-4333-8333-333333333333");
        jdbc.update("INSERT INTO t_etl_flow_project(flow_id,project_id,revision,created_by,created_at) VALUES(?,2,1,9,CURRENT_TIMESTAMP)", "77777777-7777-4777-8777-777777777777");
        jdbc.update("INSERT INTO t_etl_run(id,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,execution_generation,create_by,create_time,update_time) VALUES(?,?,?,1,1,?,'SUCCEEDED',1,5,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","66666666-6666-4666-8666-666666666666","33333333-3333-4333-8333-333333333333","55555555-5555-4555-8555-555555555555",repeat('c',64));
        jdbc.update("INSERT INTO t_etl_run(id,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,execution_generation,create_by,create_time,update_time) VALUES(?,?,?,1,1,?,'FAILED',1,9,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","88888888-8888-4888-8888-888888888888","77777777-7777-4777-8777-777777777777","99999999-9999-4999-8999-999999999999",repeat('d',64));
        jdbc.update("INSERT INTO etl_alert_rule(id,name,scope_type,scope_id,event_type,channel_ids_json,cooldown_seconds,enabled,created_at,updated_at)"
                        + " VALUES('rule-a','rule A','FLOW',?,'RUN_FAILED','[]',0,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "33333333-3333-4333-8333-333333333333");
        jdbc.update("INSERT INTO etl_alert_rule(id,name,scope_type,scope_id,event_type,channel_ids_json,cooldown_seconds,enabled,created_at,updated_at)"
                        + " VALUES('rule-b','rule B','FLOW',?,'RUN_FAILED','[]',0,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "77777777-7777-4777-8777-777777777777");
        jdbc.update("INSERT INTO etl_alert_rule(id,name,scope_type,event_type,channel_ids_json,cooldown_seconds,enabled,created_at,updated_at)"
                        + " VALUES('rule-global','global','GLOBAL','RUN_FAILED','[]',0,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO etl_alert_delivery_log(id,rule_id,channel_id,run_id,event_type,status,delivered_at) VALUES('d-a','rule-a','ch-a',?,'RUN_FAILED','FAILED',CURRENT_TIMESTAMP)", "66666666-6666-4666-8666-666666666666");
        jdbc.update("INSERT INTO etl_alert_delivery_log(id,rule_id,channel_id,run_id,event_type,status,delivered_at) VALUES('d-b','rule-b','ch-b',?,'RUN_FAILED','FAILED',CURRENT_TIMESTAMP)", "88888888-8888-4888-8888-888888888888");
        jdbc.update("INSERT INTO t_schema_baseline(id,datasource_id,schema_name,ddl_executed,operator_id,created_at,snapshot_json) VALUES('baseline-a',1,'a','DDL A',5,CURRENT_TIMESTAMP,'{}')");
        jdbc.update("INSERT INTO t_schema_baseline(id,datasource_id,schema_name,ddl_executed,operator_id,created_at,snapshot_json) VALUES('baseline-b',3,'b','DDL B',9,CURRENT_TIMESTAMP,'{}')");
        alerts = new AlertCenterService(jdbc, new ObjectMapper());
        HANDLED.set(0);
        mvc = MockMvcBuilders.standaloneSetup(new ProbeController(alerts))
                .addFilters(new ProjectScopeRequestFilter())
                .addInterceptors(new ProjectAclInterceptor(new ProjectAccessService(jdbc), jdbc)).build();
    }

    @Test
    void viewerCannotReadUnscopedGlobalCollectionsButCanReadScopedRows() throws Exception {
        mvc.perform(get("/schema/baselines").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/alerts/rules").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/alerts/deliveries").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/alerts/channels").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/etl/flows").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/etl/runs").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/etl/schedules").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/etl/schedules/topology").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/observability/schedules/dag").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/observability/dashboard/trends").requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/schema/baselines").param("datasourceId","1")
                        .requestAttr("userId",5L).requestAttr("role","DBA"))
                .andExpect(status().isOk());
        assertEquals(1, HANDLED.get(), "only the scoped readable datasource request reaches service");
    }

    @Test
    void adminCanReadUnscopedEtlFlowCollection() throws Exception {
        mvc.perform(get("/etl/flows").requestAttr("userId",1L).requestAttr("role","ADMIN"))
                .andExpect(status().isOk());
        assertEquals(1,HANDLED.get());
    }

    @Test
    void alertRuleUpdateAndDeleteMustAuthorizeExistingScopeBeforeBodyScope() throws Exception {
        Map<String,Object> transferToForeignFlow = new HashMap<>();
        transferToForeignFlow.put("id","rule-a");
        transferToForeignFlow.put("name","mutated");
        transferToForeignFlow.put("scopeType","FLOW");
        transferToForeignFlow.put("scopeId","77777777-7777-4777-8777-777777777777");
        transferToForeignFlow.put("eventType","RUN_FAILED");
        transferToForeignFlow.put("channelIds",Collections.singletonList("ch-b"));
        mvc.perform(post("/alerts/rules").contentType("application/json").content(new ObjectMapper().writeValueAsBytes(transferToForeignFlow))
                        .requestAttr("userId",9L).requestAttr("role","DBA"))
                .andExpect(status().isNotFound());
        assertEquals("rule A", jdbc.queryForObject("SELECT name FROM etl_alert_rule WHERE id='rule-a'",String.class));
        mvc.perform(delete("/alerts/rules/rule-a").requestAttr("userId",9L).requestAttr("role","DBA"))
                .andExpect(status().isNotFound());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM etl_alert_rule WHERE id='rule-a'",Integer.class));
        mvc.perform(post("/alerts/rules").contentType("application/json")
                        .content("{\"name\":\"new-a\",\"scopeType\":\"FLOW\",\"scopeId\":\"33333333-3333-4333-8333-333333333333\",\"eventType\":\"RUN_FAILED\",\"channelIds\":[\"ch-a\"]}")
                        .requestAttr("userId",5L).requestAttr("role","DBA"))
                .andExpect(status().isOk());
    }

    @Test
    void projectAssetViewerIsNotRejectedByGenericEtlOperatorGate() throws Exception {
        String asset = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        jdbc.update("INSERT INTO t_etl_asset(id,scope_type,scope_id,name,kind,current_version_no,revision,lifecycle_state,created_by,created_at,updated_by,updated_at) VALUES(?,'PROJECT',1,'asset','FLOW',1,1,'PUBLISHED',5,CURRENT_TIMESTAMP,5,CURRENT_TIMESTAMP)",asset);
        mvc.perform(get("/etl/assets/"+asset).requestAttr("userId",5L).requestAttr("role","VIEWER"))
                .andExpect(status().isOk());
        assertEquals(1,HANDLED.get());
    }

    private void projectMember(long userId,long projectId,String role) {
        jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted) VALUES(?,?,?,1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",projectId,userId,role,userId,userId);
    }
    private static String repeat(char value,int count){StringBuilder out=new StringBuilder(count);for(int i=0;i<count;i++)out.append(value);return out.toString();}

    @org.springframework.context.annotation.Profile("acl-collections-probe")
    @RestController
    static final class ProbeController {
        private final AlertCenterService alerts;
        ProbeController(AlertCenterService alerts){this.alerts=alerts;}
        @GetMapping("/schema/baselines") Object baselines(@org.springframework.web.bind.annotation.RequestParam(required=false) Long datasourceId){HANDLED.incrementAndGet();return Result.success(java.util.Collections.singletonMap("rows",java.util.Collections.emptyList()));}
        @GetMapping("/alerts/rules") Object rules(){HANDLED.incrementAndGet();return Result.success(alerts.listRules());}
        @GetMapping("/alerts/deliveries") Object deliveries(){HANDLED.incrementAndGet();return Result.success(alerts.listDeliveries(50));}
        @GetMapping("/alerts/channels") Object channels(){HANDLED.incrementAndGet();return Result.success(java.util.Collections.emptyList());}
        @PostMapping("/alerts/rules") Object saveRule(@RequestBody Map<String,Object> body){HANDLED.incrementAndGet();return Result.success(alerts.saveRule(body));}
        @DeleteMapping("/alerts/rules/{id}") Object deleteRule(@PathVariable String id){HANDLED.incrementAndGet();alerts.deleteRule(id);return Result.success();}
        @GetMapping("/etl/flows") Object flows(){HANDLED.incrementAndGet();return Result.success(Collections.emptyList());}
        @GetMapping("/etl/runs") Object runs(){HANDLED.incrementAndGet();return Result.success(Collections.emptyList());}
        @GetMapping("/etl/schedules") Object schedules(){HANDLED.incrementAndGet();return Result.success(Collections.emptyList());}
        @GetMapping("/etl/schedules/topology") Object topology(){HANDLED.incrementAndGet();return Result.success(Collections.emptyList());}
        @GetMapping({"/observability/schedules/dag", "/observability/dashboard/trends"}) Object observability(){HANDLED.incrementAndGet();return Result.success(Collections.emptyMap());}
        @GetMapping("/etl/assets/{assetId}") Object asset(@PathVariable String assetId,@RequestAttribute("userId") Long user,@RequestAttribute("role") String role){HANDLED.incrementAndGet();return Result.success(Collections.emptyMap());}
    }
}
