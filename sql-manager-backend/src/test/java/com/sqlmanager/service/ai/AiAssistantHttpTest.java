package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.SecretCipher;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.controller.AiController;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real MVC, role interceptor, encrypted profile files, admission and audit; no provider or business I/O. */
class AiAssistantHttpTest {
    private final ObjectMapper json = new ObjectMapper();
    private final long session = System.currentTimeMillis() + 600000;
    private final AiContextService context = mock(AiContextService.class);
    private final AiProviderClient client = mock(AiProviderClient.class);
    private final ObjectNode facts = json.createObjectNode().put("restricted", false).put("context", "only-summary");
    private final ObjectNode input = json.createObjectNode().put("page", "SqlWorkbench").put("locale", "zh-CN")
            .put("task", "SQL").put("question", "synthetic order numbers").put("includeContext", false);
    private final ObjectNode policy = json.createObjectNode().put("enabled", true).put("version", 0).put("localOnly", true)
            .put("allowContext", true).put("maxTokens", 1024).put("timeoutSeconds", 30).put("dailyLimit", 4);
    private final ObjectNode profile = json.createObjectNode().put("providerId", "lab").put("model", "demo:1")
            .put("enabled", true).put("version", 0).put("maxTokens", 500).put("timeoutSeconds", 12).put("dailyLimit", 3);
    private MockMvc mvc;
    private JdbcTemplate jdbc;
    private OperationEventService events;
    @TempDir Path dir;

    @BeforeEach void init() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:assistant-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at) VALUES (1,0,?,0,CURRENT_TIMESTAMP)",
                OperationEventService.ZERO_HASH);
        DataSourceTransactionManager tx = new DataSourceTransactionManager(ds);
        events = new OperationEventService(jdbc, tx);
        AiUsageLedger ledger = new AiUsageLedger(jdbc, events, tx);
        SecretCipher cipher = new SecretCipher(Collections.singletonMap("local", Base64.getEncoder().encodeToString(new byte[32])), "local");
        AiSettings settings = new AiSettings(new AiCatalog("[" + AiAdmissionTest.PROVIDER + "]"),
                new AiModelStore(cipher, dir.resolve("private").toString()), ledger);
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        AiAssistant service = new AiAssistant(settings, context, new AiDraftService(), client, ledger, gate);
        mvc = MockMvcBuilders.standaloneSetup(new AiController(settings, service, gate, events))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        policy.putArray("providerIds").add("lab");
        facts.putArray("facts").addObject().put("label", "local").put("value", "local-only").put("source", "test");
        facts.putArray("warnings");
        when(context.resolve(anyLong(), anyString(), any())).thenAnswer(invocation -> facts.deepCopy());
        ObjectNode response = json.createObjectNode().put("text", "{\"answer\":\"Order IDs\",\"sql\":\"SELECT id FROM orders ORDER BY id LIMIT 10\"}");
        response.putObject("usage").put("known", false);
        when(client.complete(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(), anyInt(), anyInt()))
                .thenReturn(response);
    }

    private JsonNode call(MockHttpServletRequestBuilder r, JsonNode data, int expected, long actor, String role, long expiry) throws Exception {
        if (data != null) r.contentType(MediaType.APPLICATION_JSON).content(data.toString());
        byte[] bytes = mvc.perform(r.requestAttr("userId", actor).requestAttr("role", role).requestAttr("tokenExpiresAt", expiry))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray();
        String raw = new String(bytes, StandardCharsets.UTF_8);
        assertFalse(raw.contains("providerFingerprint") || raw.contains("example.invalid") || raw.contains("apiKey"));
        return json.readTree(bytes);
    }
    private JsonNode ok(MockHttpServletRequestBuilder r, JsonNode data) throws Exception {
        JsonNode result = call(r, data, 200, 7, "ADMIN", session);
        assertEquals(0, result.get("code").intValue());
        return result.get("data");
    }
    private void configure() throws Exception {
        assertEquals(1, ok(put("/ai/policy"), policy).get("version").asInt());
        assertEquals(1, ok(put("/ai/me/model"), profile).get("version").asInt());
    }
    private ObjectNode approval() throws Exception {
        JsonNode preview = ok(post("/ai/preview"), input);
        assertFalse(preview.get("content").asText().contains("local-only"));
        return input.deepCopy().put("approvalId", preview.get("approvalId").asText()).put("confirm", true);
    }
    private void error(String code, String path, JsonNode data, int http) throws Exception {
        assertEquals("ai.error.AI_" + code, call(post("/ai/" + path), data, http, 7, "ADMIN", session).path("messageKey").asText());
    }

    @Test void noImplicitDispatchOrSharedPersonalConfiguration() throws Exception {
        assertFalse(ok(get("/ai/capabilities"), null).path("enabled").asBoolean());
        error("DISABLED", "preview", input, 422);
        call(put("/ai/policy"), policy, 403, 7, "DBA", session);
        call(get("/ai/policy"), null, 403, 7, "VIEWER", session);
        configure();
        assertEquals(0, call(get("/ai/capabilities"), null, 200, 8, "VIEWER", session).at("/data/profile/version").intValue());
        call(put("/ai/me/model"), profile.deepCopy().put("userId", 8), 422, 7, "ADMIN", session);
        call(put("/ai/me/model"), profile.deepCopy().put("endpoint", "not-a-service"), 422, 7, "ADMIN", session);
        error("INVALID_REQUEST", "me/model/test", json.createObjectNode().put("version", 1).put("confirm", false), 422);
        approval();
        assertEquals(0, ok(get("/ai/capabilities"), null).at("/usage/requests").intValue());
        verifyNoInteractions(client);
    }

    @Test void contentAndIdentityBoundSingleUseIncludingFeedback() throws Exception {
        configure();
        ObjectNode request = approval();
        call(post("/ai/assist"), request, 409, 8, "ADMIN", session);
        call(post("/ai/assist"), request, 409, 7, "DBA", session);
        call(post("/ai/assist"), request, 409, 7, "ADMIN", session + 1);
        error("EXPIRED", "assist", request.deepCopy().put("question", "another question"), 409);
        error("EXPIRED", "assist", request, 409);
        verifyNoInteractions(client);
        request = approval();
        JsonNode result = ok(post("/ai/assist"), request);
        assertEquals("SQL", result.at("/proposal/type").textValue());
        assertTrue(result.at("/proposal/sql").asText().startsWith("SELECT id"));
        error("EXPIRED", "assist", request, 409);
        verify(client).complete(eq("OLLAMA"), eq("http://example.invalid/api/chat"), eq("demo:1"), eq(""), anyString(),
                argThat(s -> s.contains("synthetic order numbers") && !s.contains("only-summary") && !s.contains("local-only")), eq(true), eq(500), eq(12));
        ObjectNode feedback = json.createObjectNode().put("requestId", result.get("requestId").asText()).put("decision", "ACCEPT");
        assertEquals("ACCEPT", ok(post("/ai/feedback"), feedback).get("decision").asText());
        error("EXPIRED", "feedback", feedback, 409);
        JsonNode caps = ok(get("/ai/capabilities"), null);
        assertEquals(1, caps.at("/usage/requests").intValue());
        assertEquals(1, caps.at("/usage/unknown").intValue());
        assertEquals(7L, events.verify());
        for (String detail : jdbc.queryForList("SELECT detail_json FROM t_operation_event", String.class)) {
            assertFalse(detail.contains("synthetic") || detail.contains("SELECT") || detail.contains("only-summary") || detail.contains("local-only"));
        }
    }

    @Test void rotatedOrRevokedConfigurationStopsPendingCall() throws Exception {
        configure();
        ObjectNode a = approval();
        ok(put("/ai/me/model"), profile.deepCopy().put("version", 1));
        error("EXPIRED", "assist", a, 409);
        a = approval();
        ok(put("/ai/policy"), policy.deepCopy().put("version", 1).put("enabled", false));
        error("DISABLED", "assist", a, 422);
        assertFalse(ok(delete("/ai/me/model?version=2"), null).path("enabled").asBoolean());
        call(put("/ai/me/model"), profile, 422, 7, "ADMIN", session);
        verifyNoInteractions(client);
    }

    @Test void freshEvidenceRequiredEvenWithoutDisclosure() throws Exception {
        configure();
        ObjectNode a = approval();
        facts.putArray("warnings").add("changed");
        error("EXPIRED", "assist", a, 409);
        verifyNoInteractions(client);
        input.put("includeContext", true);
        JsonNode preview = ok(post("/ai/preview"), input);
        assertTrue(preview.get("content").asText().contains("only-summary"));
        JsonNode result = ok(post("/ai/assist"), input.deepCopy().put("confirm", true).put("approvalId", preview.get("approvalId").asText()));
        when(context.resolve(anyLong(), anyString(), any())).thenThrow(new IllegalArgumentException("AI_FORBIDDEN"));
        error("FORBIDDEN", "feedback", json.createObjectNode().put("requestId", result.get("requestId").asText()).put("decision", "ACCEPT"), 403);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_operation_event WHERE action='AI_DENIED'", Integer.class));
    }

    @Test void unresolvedCommitStaysLocalWithoutChargingBudget() throws Exception {
        configure();
        facts.put("restricted", true);
        input.put("page", "RunMonitor").put("task", "DIAGNOSE");
        JsonNode result = ok(post("/ai/assist"), approval());
        assertTrue(result.get("answer").asText().contains("请勿重跑"));
        assertFalse(result.has("proposal"));
        assertEquals(0, ok(get("/ai/capabilities"), null).at("/usage/requests").intValue());
        verifyNoInteractions(client);
    }

    @Test void rc11InvalidDraftCountsUpstreamUsageButNotSuccess() throws Exception {
        configure();
        ObjectNode malformed = json.createObjectNode().put("text", "{\"answer\":\"Order IDs\"}");
        malformed.putObject("usage").put("known", true).put("inputTokens", 8).put("outputTokens", 3);
        when(client.complete(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(), anyInt(), anyInt()))
                .thenReturn(malformed);
        error("INVALID_OUTPUT", "assist", approval(), 502);
        String raw = jdbc.queryForObject("SELECT detail_json FROM t_operation_event WHERE action='AI_RESULT'", String.class);
        assertEquals(11, ok(get("/ai/capabilities"), null).at("/usage/tokens").intValue());
        assertFalse(json.readTree(raw).get("ok").booleanValue());
        assertFalse(raw.contains("Order IDs"));
    }

    @Test void rc11DialectIsCheckedEvenWhenNotShared() throws Exception {
        configure();
        input.put("dialect", "POSTGRESQL");
        assertEquals("SQL", ok(post("/ai/assist"), approval()).at("/proposal/type").textValue());
        input.put("dialect", "SQLSERVER");
        error("INVALID_OUTPUT", "assist", approval(), 502);
        verify(client, times(2)).complete(anyString(), anyString(), anyString(), anyString(), anyString(),
                argThat(content -> !content.contains("SQLSERVER") && !content.contains("POSTGRESQL")), eq(true), anyInt(), anyInt());
    }

    @Test void rc11NoSampleCannotGenerateAnAssurance() throws Exception {
        configure();
        java.util.Map<String,Object> run = new java.util.HashMap<>();
        run.put("id", "example"); run.put("snapshotHash", "example"); run.put("executionGeneration", 1L);
        java.util.Map<String,Object> report = new java.util.HashMap<>(run);
        report.put("runId", "example"); report.put("status", "INCOMPLETE");
        java.util.Map<String,Object> detail = new java.util.HashMap<>();
        detail.put("coverageMode", "BOUNDED_SAMPLE"); detail.put("sampledRowsSource", 0); detail.put("sampledRowsTarget", 0);
        detail.put("inconclusiveReason", "STABLE_SHARED_KEY_REQUIRED"); report.put("detail", detail);
        AiContextEvidence summary = new AiContextEvidence(true);
        summary.report(run, report);
        when(context.resolve(anyLong(), anyString(), any())).thenReturn(summary.finish(null, true));
        input.put("task", "DIAGNOSE").put("page", "RunMonitor").put("locale", "en-US");
        JsonNode result = ok(post("/ai/assist"), approval());
        assertTrue(result.get("answer").asText().contains("No rows were sampled"));
        assertEquals(0, ok(get("/ai/capabilities"), null).at("/usage/requests").intValue());
        verifyNoInteractions(client);
    }

    @Test void noSecretsOrAccountErrorsPassThrough() throws Exception {
        configure();
        error("INPUT_BLOCKED", "preview", input.deepCopy().put("question", "api_key: synthetic"), 422);
        error("INVALID_REQUEST", "preview", input.deepCopy().put("rawLog", "synthetic"), 422);
        verifyNoInteractions(client);
        when(client.complete(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(), anyInt(), anyInt()))
                .thenThrow(new IllegalArgumentException("AI_AUTH"));
        error("AUTH", "assist", approval(), 502);
        assertEquals(1, ok(get("/ai/capabilities"), null).at("/usage/requests").intValue());
    }
}
