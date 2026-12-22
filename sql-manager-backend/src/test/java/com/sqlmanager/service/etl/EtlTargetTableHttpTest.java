package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.controller.EtlFlowController;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP and management transactions are real. Count the DDL boundary without opening an external connection. */
class EtlTargetTableHttpTest extends EtlResultSummaryFixture {
    private MockMvc mvc;
    private String flow;
    private final AtomicInteger writes = new AtomicInteger();
    private final ObjectNode request = json.createObjectNode().put("expectedRevision", 1).put("nodeId", "target").put("environmentCode", "local");
    private final ObjectNode plan = json.createObjectNode().put("nodeId", "target").put("mode", "BEFORE_PUBLISH")
            .put("exists", false).put("created", false).put("planHash", TARGET);
    private String targetKey = TARGET;

    @BeforeEach void setUpTarget() {
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v8-h2.sql")).execute(dataSource);
        for (int actor = 7; actor <= 8; actor++) {
            jdbc.update("INSERT INTO t_sys_user(id,username,password,role,status,deleted) VALUES(?,?,?,'DBA',1,0)",
                    actor, "operator-" + actor, UUID.randomUUID().toString());
        }
        ObjectNode draft = json.createObjectNode().put("protocolVersion", 2);
        draft.putArray("nodes");
        draft.putArray("edges");
        flow = (String) store.create(7L, "flow-key", "HTTP target", "", draft).get("id");
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlJdbcCompiler compiler = mock(EtlJdbcCompiler.class);
        ArrayNode refs = json.createArrayNode();
        refs.addObject().put("id", 1L);
        when(compiler.tableReferences(any())).thenReturn(refs);
        when(compiler.previewTarget(any(), any(), eq("target"))).thenAnswer(invocation -> plan.deepCopy());
        when(compiler.createTarget(any(), any(), eq("target"), eq(TARGET), any())).thenAnswer(invocation -> {
            Consumer<String> check = invocation.getArgument(4);
            check.accept(targetKey);
            writes.incrementAndGet();
            return plan.deepCopy().put("created", true).put("exists", true);
        });
        EtlFlowController controller = new EtlFlowController(store, compiler, gate,
                new EtlEnvironmentProvider("local", "Local"), mock(DataSourceMapper.class));
        controller.setTargetTables(new EtlTargetTableService(store, compiler,
                new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate)), gate));
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    private JsonNode call(String endpoint, JsonNode input, String key, long actor, String role, int expected) throws Exception {
        MockHttpServletRequestBuilder builder = post("/etl/flows/" + flow + "/target-table/" + endpoint)
                .requestAttr("userId", actor).requestAttr("role", role).contentType(MediaType.APPLICATION_JSON).content(input.toString());
        if (key != null) builder.header("Idempotency-Key", key);
        return json.readTree(mvc.perform(builder).andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray());
    }
    private ObjectNode consent() throws Exception {
        String hash = call("preview", request, null, 7L, "DBA", 200).at("/data/planHash").textValue();
        assertTrue(hash.matches("[0-9a-f]{64}"));
        assertNotEquals(TARGET, hash);
        assertEquals(0, writes.get());
        return request.deepCopy().put("confirm", true).put("planHash", hash);
    }

    @Test void explicitConsentAndMatchingScopeRequired() throws Exception {
        ObjectNode yes = consent();
        call("preview", request, null, 7, "VIEWER", 403);
        call("create", yes, "k", 7, "VIEWER", 403);
        call("create", yes, null, 7, "DBA", 400);
        call("create", yes.deepCopy().put("confirm", false), "k", 7, "DBA", 422);
        call("create", yes.deepCopy().put("confirm", "true"), "k", 7, "DBA", 422);
        call("create", yes.deepCopy().put("ddl", "client supplied"), "k", 7, "DBA", 422);
        call("create", yes.deepCopy().put("expectedRevision", 2), "k", 7, "DBA", 409);
        call("create", yes.deepCopy().put("environmentCode", "other"), "k", 7, "DBA", 409);
        call("create", yes.deepCopy().put("planHash", TARGET), "k", 7, "DBA", 409);
        call("create", yes, "k", 8, "DBA", 409);
        plan.put("mode", "ON_RUN");
        call("create", yes, "k", 7, "DBA", 422);
        assertEquals(0, writes.get());
    }

    @Test void sameKeyReplaysOnceAndCannotChangeInput() throws Exception {
        ObjectNode yes = consent();
        JsonNode first = call("create", yes, "manual", 7, "DBA", 200);
        assertTrue(first.at("/data/created").booleanValue());
        plan.put("exists", true);
        assertEquals(first, call("create", yes, "manual", 7, "DBA", 200));
        call("create", yes.deepCopy().put("planHash", TARGET), "manual", 7, "DBA", 409);
        call("create", yes, "other", 7, "DBA", 409);
        assertEquals(1, writes.get());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_request WHERE operation=?", Integer.class, "TABLE:" + flow));
    }

    @Test void actualStartingLeaseIsDistinctFromWorkerWriteAuthority() throws Exception {
        String run = runIn("STARTING");
        String hash = (String) store.getRun(run).get("snapshotHash");
        store.checkTablePreparationLease(run, 2, hash);
        assertThrows(EtlFlowException.class, () -> store.checkExecutionLease(run, 2, hash));
        assertThrows(EtlFlowException.class, () -> store.checkTablePreparationLease(run, 1, hash));
        targetKey = jdbc.queryForObject("SELECT target_key FROM t_etl_target_lock WHERE run_id=?", String.class, run);
        ObjectNode yes = consent();
        assertEquals("etl.error.ETL_TARGET_BUSY", call("create", yes, "busy", 7, "DBA", 409).path("messageKey").textValue());
        store.transitionRun(run, 2, "STARTING", "CANCEL_REQUESTED", EtlFlowStore.OutcomeEvidence.NONE);
        assertThrows(EtlFlowException.class, () -> store.checkTablePreparationLease(run, 2, hash));
        assertEquals(0, writes.get());
    }

    @Test void lostAuthorityStopsConfirmationAndAutomaticPreparation() throws Exception {
        ObjectNode yes = consent();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_sys_user WHERE id=? AND role='DBA'", Integer.class, 7));
        assertEquals(1, jdbc.update("UPDATE t_sys_user SET role='VIEWER' WHERE id=? AND role='DBA'", 7));
        call("create", yes, "revoked", 7, "DBA", 403);
        ArrayNode refs = json.createArrayNode();
        refs.addObject().put("id", 1L);
        assertEquals(403, assertThrows(EtlFlowException.class, () -> store.authorizeTableConnections(flow, 7L, refs)).getStatus());
        assertEquals(0, writes.get());
    }
}
