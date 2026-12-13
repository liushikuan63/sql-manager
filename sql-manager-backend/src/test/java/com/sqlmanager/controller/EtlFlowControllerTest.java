package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlFlowStore.ReleaseSource;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlJdbcCompiler;
import com.sqlmanager.service.etl.EtlSubflowContract;
import com.sqlmanager.service.etl.EtlEnvironment;
import com.sqlmanager.service.etl.EtlEnvironmentBinding;
import com.sqlmanager.service.etl.EtlEnvironmentProvider;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlFlowControllerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String RELEASE = "40000000-0000-0000-0000-000000000001";
    private static final String CREATE = "{\"name\":\"Flow A\",\"description\":\"sample\","
            + "\"definition\":{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}}";
    private EtlFlowStore store;
    private EtlJdbcCompiler compiler;
    private RuntimeExecutionGate gate;
    private EtlEnvironmentProvider environments;
    private DataSourceMapper dataSources;
    private MockMvc http;

    @BeforeEach
    void setup() {
        store = mock(EtlFlowStore.class);
        compiler = mock(EtlJdbcCompiler.class);
        gate = mock(RuntimeExecutionGate.class);
        environments = mock(EtlEnvironmentProvider.class);
        dataSources = mock(DataSourceMapper.class);
        when(gate.isReady()).thenReturn(true);
        when(environments.current()).thenReturn(new EtlEnvironment("dev", "Development"));
        http = MockMvcBuilders.standaloneSetup(new EtlFlowController(store, compiler, gate, environments, dataSources))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    @Test
    void viewerReadsPagedFlowsButCannotWrite() throws Exception {
        when(store.listFlows(2, 10)).thenReturn(Collections.singletonMap("records", Collections.emptyList()));
        http.perform(get("/etl/flows?page=2&pageSize=10").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.records").isArray());
        http.perform(post("/etl/flows").requestAttr("role", "VIEWER")
                .contentType(MediaType.APPLICATION_JSON).content(CREATE))
                .andExpect(status().isForbidden());
        verify(store).listFlows(2, 10);
        verify(store, never()).create(anyLong(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(compiler);
    }

    @Test
    void unauthenticatedRequestsCannotReadOrCreate() throws Exception {
        http.perform(get("/etl/flows")).andExpect(status().isUnauthorized());
        http.perform(post("/etl/flows").requestAttr("role", "ADMIN")
                .header("Idempotency-Key", "create-1").header("userId", "999")
                .contentType(MediaType.APPLICATION_JSON).content(CREATE))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("ETL_AUTH_REQUIRED"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void createsWithTrustedActorAndExactDraftWithoutCompilingIncompleteGraph() throws Exception {
        when(store.create(eq(7L), eq("create-1"), eq("Flow A"), eq("sample"), any()))
                .thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1")
                .header("userId", "999").content(CREATE))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.id").value(FLOW));
        ArgumentCaptor<JsonNode> draft = ArgumentCaptor.forClass(JsonNode.class);
        verify(store).create(eq(7L), eq("create-1"), eq("Flow A"), eq("sample"), draft.capture());
        assertEquals(JSON.readTree(CREATE).path("definition"), draft.getValue());
        verifyNoInteractions(compiler);
    }

    @Test
    void acceptsProtocolTwoForCreateAndDraftUpdate() throws Exception {
        ObjectNode body = (ObjectNode) JSON.readTree(CREATE);
        ((ObjectNode) body.get("definition")).put("protocolVersion", 2);
        when(store.create(eq(7L), eq("chain-create"), eq("Flow A"), eq("sample"), any()))
                .thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "chain-create").content(body.toString()))
                .andExpect(status().isCreated());
        ArgumentCaptor<JsonNode> created = ArgumentCaptor.forClass(JsonNode.class);
        verify(store).create(eq(7L), eq("chain-create"), eq("Flow A"), eq("sample"), created.capture());
        assertEquals(2, created.getValue().path("protocolVersion").intValue());

        body.put("expectedRevision", 3);
        when(store.updateDraft(eq(7L), eq(FLOW), eq(3L), eq("Flow A"), eq("sample"), any()))
                .thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(put("/etl/flows/" + FLOW + "/draft")).content(body.toString()))
                .andExpect(status().isOk());
        ArgumentCaptor<JsonNode> updated = ArgumentCaptor.forClass(JsonNode.class);
        verify(store).updateDraft(eq(7L), eq(FLOW), eq(3L), eq("Flow A"), eq("sample"), updated.capture());
        assertEquals(2, updated.getValue().path("protocolVersion").intValue());
    }

    @Test
    void rejectsUnsupportedProtocolBeforePersistence() throws Exception {
        ObjectNode body = (ObjectNode) JSON.readTree(CREATE);
        ((ObjectNode) body.get("definition")).put("protocolVersion", 3);
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "unsupported").content(body.toString()))
                .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(store, compiler);
    }

    @Test
    void requiresSingleBoundedIdempotencyHeader() throws Exception {
        http.perform(operator(post("/etl/flows")).content(CREATE)).andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "one", "two").content(CREATE))
                .andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", " key ").content(CREATE))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(store, compiler);
    }

    @Test
    void rejectsDuplicateRootsMalformedJsonAndInvalidUtf8BeforePersistence() throws Exception {
        for (String invalid : new String[]{"{", "{} {}", "[]", "", "{\"name\":1,\"name\":2}"}) {
            http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1").content(invalid))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_JSON"));
        }
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1")
                .content(new byte[]{(byte) 0xc3, 0x28}))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_UTF8"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void oversizedBodyReturns413RatherThan500OrSuccess() throws Exception {
        byte[] excessive = new byte[EtlGraphContract.MAX_JSON_BYTES + 1];
        java.util.Arrays.fill(excessive, (byte) ' ');
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1").content(excessive))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.message").value("ETL_REQUEST_TOO_LARGE"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void rejectsUnknownFieldsAndClientAuthOrRuntimeState() throws Exception {
        for (String field : new String[]{"actorId", "snapshot", "status", "versionId"}) {
            ObjectNode body = (ObjectNode) JSON.readTree(CREATE);
            body.put(field, "client-controlled");
            http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1").content(body.toString()))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value("ETL_UNKNOWN_FIELD"));
        }
        verifyNoInteractions(store, compiler);
    }

    @Test
    void preservesDecimalPrecisionBeforeTheStoreReceivesTheDraft() throws Exception {
        String body = CREATE.replace("\"nodes\":[]", "\"nodes\":[{\"value\":12345678901234567890.123456789012345678900}]");
        when(store.create(anyLong(), anyString(), anyString(), anyString(), any())).thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-precise").content(body))
                .andExpect(status().isCreated());
        ArgumentCaptor<JsonNode> definition = ArgumentCaptor.forClass(JsonNode.class);
        verify(store).create(eq(7L), eq("create-precise"), eq("Flow A"), eq("sample"), definition.capture());
        assertEquals(new BigDecimal("12345678901234567890.123456789012345678900"),
                definition.getValue().path("nodes").get(0).path("value").decimalValue());
    }

    @Test
    void optimisticConflictDoesNotRecompileOrSilentlyOverwrite() throws Exception {
        when(store.updateDraft(anyLong(), eq(FLOW), eq(4L), anyString(), anyString(), any()))
                .thenThrow(new EtlFlowException("ETL_REVISION_CONFLICT", 409));
        ObjectNode body = (ObjectNode) JSON.readTree(CREATE);
        body.put("expectedRevision", 4);
        http.perform(operator(put("/etl/flows/" + FLOW + "/draft")).content(body.toString()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_REVISION_CONFLICT"));
        verifyNoInteractions(compiler);
    }

    @Test
    void validatesOnlyTheRequestedBoundRevision() throws Exception {
        JsonNode definition = JSON.readTree(CREATE).path("definition");
        when(store.getDraftForValidation(FLOW, 4L)).thenReturn(Collections.singletonMap("definition", definition));
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
        snapshot.putObject("plan").put("checked", true);
        when(compiler.compile(eq(definition), any(EtlSubflowContract.Resolver.class))).thenReturn(snapshot);
        http.perform(operator(post("/etl/flows/" + FLOW + "/validate")).content("{\"expectedRevision\":4}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.draftRevision").value(4))
                .andExpect(jsonPath("$.data.plan.checked").value(true));
        verify(store).getDraftForValidation(FLOW, 4L);
        // EXP-11C: validation resolves fixed-version SUBFLOW references through the store.
        verify(compiler).compile(eq(definition), any(EtlSubflowContract.Resolver.class));
    }

    @Test
    void publishCompilesTheLockedDefinitionWithoutOpeningAnotherDraftRead() throws Exception {
        JsonNode definition = JSON.readTree(CREATE).path("definition");
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1);
        when(compiler.compile(eq(definition), any(EtlSubflowContract.Resolver.class))).thenReturn(snapshot);
        when(store.publish(eq(7L), eq(FLOW), eq(4L), eq("publish-1"), any(EtlEnvironment.class), any())).thenAnswer(invocation -> {
            Function<JsonNode, JsonNode> factory = invocation.getArgument(5);
            assertEquals(snapshot, factory.apply(definition));
            return Collections.singletonMap("id", VERSION);
        });
        http.perform(operator(post("/etl/flows/" + FLOW + "/publish"))
                .header("Idempotency-Key", "publish-1").content("{\"expectedRevision\":4}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(VERSION));
        verify(compiler).compile(eq(definition), any(EtlSubflowContract.Resolver.class));
        verify(store, never()).getDraftForValidation(anyString(), anyLong());
    }

    @Test
    void publishReplayDoesNotTouchTheCompilerOrMetadata() throws Exception {
        when(store.publish(eq(7L), eq(FLOW), eq(4L), eq("publish-1"), any(EtlEnvironment.class), any()))
                .thenReturn(Collections.singletonMap("id", VERSION));
        http.perform(operator(post("/etl/flows/" + FLOW + "/publish"))
                .header("Idempotency-Key", "publish-1").content("{\"expectedRevision\":4}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(VERSION));
        verifyNoInteractions(compiler);
    }

    @Test
    void badPaginationAndLossyRevisionAreReal4xx() throws Exception {
        for (String query : new String[]{"page=0", "pageSize=101", "page=not-an-int", "page=2147483648"}) {
            http.perform(get("/etl/flows?" + query).requestAttr("role", "VIEWER"))
                    .andExpect(status().isBadRequest());
        }
        for (String revision : new String[]{"\"4\"", "4.1", "-1", "9223372036854775808"}) {
            http.perform(operator(post("/etl/flows/" + FLOW + "/validate"))
                    .content("{\"expectedRevision\":" + revision + "}"))
                    .andExpect(status().isUnprocessableEntity());
        }
        verifyNoInteractions(store, compiler);
    }

    @Test
    void ownershipFailureStopsBeforeAnyPersistence() throws Exception {
        doThrow(new IllegalStateException("private ownership diagnostic")).when(gate).assertReady();
        when(gate.isReady()).thenReturn(false);
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "create-1").content(CREATE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("ETL_RUNTIME_UNAVAILABLE"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void unexpectedFailuresNeverEchoRawDiagnostics() throws Exception {
        when(store.getFlow(FLOW)).thenThrow(new IllegalStateException("jdbc:private-url password=not-for-response"));
        http.perform(get("/etl/flows/" + FLOW).requestAttr("role", "VIEWER"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("ETL_INTERNAL_ERROR"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-url"))));
    }

    @Test
    void searchIsBoundedAndUsesLiteralQueryStoreContract() throws Exception {
        when(store.listFlows(1, 20, "100%_")).thenReturn(Collections.singletonMap("records", Collections.emptyList()));
        http.perform(get("/etl/flows").param("query", "100%_").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isArray());
        verify(store).listFlows(1, 20, "100%_");
        http.perform(get("/etl/flows").param("query", String.join("", Collections.nCopies(121, "x"))).requestAttr("role", "VIEWER"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void importRequiresVersionedEnvelopeAndExportsOnlyDefinitionFields() throws Exception {
        String envelope = CREATE.replace("{\"name\"", "{\"format\":\"SQL_MANAGER_ETL_FLOW\",\"formatVersion\":1,\"name\"");
        when(store.create(eq(7L), eq("import-key"), eq("Flow A"), eq("sample"), any())).thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows/import")).header("Idempotency-Key", "import-key").content(envelope))
                .andExpect(status().isCreated());
        http.perform(operator(post("/etl/flows/import")).header("Idempotency-Key", "invalid").content(envelope.replace("formatVersion\":1", "formatVersion\":2")))
                .andExpect(status().isUnprocessableEntity());
        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("name", "Flow A"); saved.put("description", "sample"); saved.put("definition", JSON.readTree(CREATE).get("definition"));
        saved.put("id", FLOW); saved.put("snapshot", Collections.singletonMap("credentialRef", "internal"));
        when(store.getFlow(FLOW)).thenReturn(saved);
        http.perform(get("/etl/flows/" + FLOW + "/export").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.formatVersion").value(1))
                .andExpect(jsonPath("$.data.definition.protocolVersion").value(1))
                .andExpect(jsonPath("$.data.id").doesNotExist()).andExpect(jsonPath("$.data.snapshot").doesNotExist());
    }

    @Test
    void cloneAndRestoreUseTrustedActorCasAndIdempotencyKey() throws Exception {
        when(store.cloneFlow(7L, FLOW, 3L, "Copy", "copy-key")).thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows/" + FLOW + "/clone")).header("Idempotency-Key", "copy-key")
                .content("{\"expectedRevision\":3,\"name\":\"Copy\"}"))
                .andExpect(status().isCreated());
        when(store.restoreVersion(7L, FLOW, VERSION, 3L, "restore-key")).thenReturn(Collections.singletonMap("revision", 4));
        http.perform(operator(post("/etl/flows/" + FLOW + "/versions/" + VERSION + "/restore")).header("Idempotency-Key", "restore-key")
                .content("{\"expectedRevision\":3}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(4));
        http.perform(post("/etl/flows/" + FLOW + "/clone").requestAttr("role", "VIEWER").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(compiler);
    }

    @Test
    void importHasItsOwnBoundedBudgetForExportRoundTrips() throws Exception {
        ObjectNode original = (ObjectNode) JSON.readTree(CREATE);
        ObjectNode config = original.with("definition").withArray("nodes").addObject().putObject("config");
        String chunk = String.join("", Collections.nCopies(4000, "x"));
        for (int i = 0; i < 65; i++) config.put("field" + i, chunk);
        int remaining = EtlGraphContract.MAX_JSON_BYTES - 1 - original.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        config.put("padding", String.join("", Collections.nCopies(remaining - 13, "x")));
        String create = original.toString();
        org.junit.jupiter.api.Assertions.assertTrue(create.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= EtlGraphContract.MAX_JSON_BYTES);
        original.put("format", "SQL_MANAGER_ETL_FLOW").put("formatVersion", 1);
        String imported = original.toString();
        org.junit.jupiter.api.Assertions.assertTrue(imported.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > EtlGraphContract.MAX_JSON_BYTES);
        when(store.create(eq(7L), anyString(), eq("Flow A"), eq("sample"), any())).thenReturn(Collections.singletonMap("id", FLOW));
        http.perform(operator(post("/etl/flows")).header("Idempotency-Key", "large-create").content(create))
                .andExpect(status().isCreated());
        http.perform(operator(post("/etl/flows/import")).header("Idempotency-Key", "large-import").content(imported))
                .andExpect(status().isCreated());
        byte[] excessive = new byte[EtlGraphContract.MAX_IMPORT_JSON_BYTES + 1];
        java.util.Arrays.fill(excessive, (byte) ' ');
        http.perform(operator(post("/etl/flows/import")).header("Idempotency-Key", "too-large").content(excessive))
                .andExpect(status().isPayloadTooLarge());
        http.perform(operator(post("/etl/flows/import")).header("Idempotency-Key", "duplicate").content(imported.replace("\"formatVersion\":1", "\"formatVersion\":1,\"formatVersion\":1")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void globalRunMetadataIsReadableByExistingRolesAndDefaultsToFirstPage() throws Exception {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", "30000000-0000-0000-0000-000000000001");
        run.put("flowId", FLOW);
        run.put("flowName", "Orders");
        run.put("status", "RUNNING");
        run.put("createBy", 8L);
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("page", 1);
        page.put("pageSize", 20);
        page.put("total", 1L);
        page.put("records", Collections.singletonList(run));
        when(store.listRuns(1, 20, "", "", "")).thenReturn(page);
        for (String role : new String[]{"ADMIN", "DBA", "VIEWER"}) {
            http.perform(get("/etl/runs").requestAttr("role", role).requestAttr("userId", 7L))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.total").value(1))
                    .andExpect(jsonPath("$.data.records[0].flowName").value("Orders"))
                    .andExpect(jsonPath("$.data.records[0].createBy").value(8));
        }
        verify(store, times(3)).listRuns(1, 20, "", "", "");
        verifyNoInteractions(compiler);
    }

    @Test
    void globalRunFiltersReachStoreWithoutChangingLiteralSearchAndPreserveEmptyPages() throws Exception {
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("page", 2);
        empty.put("pageSize", 10);
        empty.put("total", 0L);
        empty.put("records", Collections.emptyList());
        when(store.listRuns(2, 10, "FAILED", FLOW, " 100%_! ")).thenReturn(empty);
        http.perform(get("/etl/runs").requestAttr("role", "VIEWER")
                        .param("page", "2").param("pageSize", "10").param("status", "FAILED")
                        .param("flowId", FLOW).param("query", " 100%_! "))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.pageSize").value(10)).andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.records").isEmpty());
        verify(store).listRuns(2, 10, "FAILED", FLOW, " 100%_! ");
    }

    @Test
    void globalRunEndpointRejectsAnonymousAndBadPaginationBeforeCallingStore() throws Exception {
        http.perform(get("/etl/runs")).andExpect(status().isUnauthorized());
        for (String invalid : new String[]{"page=0", "page=1000001", "pageSize=0", "pageSize=101"}) {
            http.perform(get("/etl/runs?" + invalid).requestAttr("role", "VIEWER"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_PAGE"));
        }
        http.perform(get("/etl/runs?page=abc").requestAttr("role", "VIEWER"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_PARAMETER"));
        http.perform(get("/etl/runs").requestAttr("role", "VIEWER")
                        .param("query", String.join("", Collections.nCopies(121, "x"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_ARGUMENT"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void globalRunEndpointUsesStorePaginationLimitAndMapsFilterValidationErrors() throws Exception {
        when(store.listRuns(1000000, 100, "", "", ""))
                .thenReturn(Collections.singletonMap("records", Collections.emptyList()));
        http.perform(get("/etl/runs?page=1000000&pageSize=100").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        verify(store).listRuns(1000000, 100, "", "", "");
        when(store.listRuns(1, 20, "INVALID", "", "")).thenThrow(new EtlFlowException("ETL_INVALID_ARGUMENT", 400));
        http.perform(get("/etl/runs?status=INVALID").requestAttr("role", "VIEWER"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_ARGUMENT"));
        when(store.listRuns(1, 20, "", "not-a-uuid", "")).thenThrow(new EtlFlowException("ETL_INVALID_ARGUMENT", 400));
        http.perform(get("/etl/runs?flowId=not-a-uuid").requestAttr("role", "VIEWER"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("ETL_INVALID_ARGUMENT"));
    }

    @Test
    void globalRunEndpointStopsAtUnavailableRuntimeAndKeepsFlowScopedRoute() throws Exception {
        when(store.listRuns(FLOW, 2, 10)).thenReturn(Collections.singletonMap("records", Collections.emptyList()));
        http.perform(get("/etl/flows/" + FLOW + "/runs?page=2&pageSize=10").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk());
        verify(store).listRuns(FLOW, 2, 10);
        doThrow(new IllegalStateException("private runtime diagnostic")).when(gate).assertReady();
        when(gate.isReady()).thenReturn(false);
        http.perform(get("/etl/runs").requestAttr("role", "VIEWER"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.message").value("ETL_RUNTIME_UNAVAILABLE"));
        verifyNoMoreInteractions(store);
    }

    @Test
    void environmentIsReadableAndResolveReturnsOnlyCredentialFreeIdentity() throws Exception {
        http.perform(get("/etl/environment").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.code").value("dev"))
                .andExpect(jsonPath("$.data.name").value("Development"))
                .andExpect(jsonPath("$.data.resolution").value("DATA_SOURCE_NAME"));

        com.sqlmanager.entity.DataSource source = new com.sqlmanager.entity.DataSource();
        source.setId(5L); source.setName("main"); source.setDbType("POSTGRESQL");
        source.setHost("db.internal"); source.setPort(5432); source.setDbName("orders");
        source.setUsername("reader"); source.setPassword("cipher"); source.setCharset("utf8mb4");
        when(dataSources.selectActiveByName("main")).thenReturn(Collections.singletonList(source));
        http.perform(operator(post("/etl/environment/resolve")).content("{\"ref\":\"main\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.ref").value("main"))
                .andExpect(jsonPath("$.data.dataSource.id").value(5))
                .andExpect(jsonPath("$.data.dataSource.name").value("main"))
                .andExpect(jsonPath("$.data.configurationHash").isString())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("reader"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("cipher"))));

        when(dataSources.selectActiveByName("missing")).thenReturn(Collections.emptyList());
        http.perform(operator(post("/etl/environment/resolve")).content("{\"ref\":\"missing\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("ETL_ENVIRONMENT_BINDING_MISSING"));

        when(dataSources.selectActiveByName("ambiguous")).thenReturn(Arrays.asList(source, source));
        http.perform(operator(post("/etl/environment/resolve")).content("{\"ref\":\"ambiguous\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_ENVIRONMENT_BINDING_AMBIGUOUS"));
    }

    @Test
    void preflightReturnsEnvironmentAndBindingAndRejectsForeignEnvironmentCode() throws Exception {
        ObjectNode definition = (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}");
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
        snapshot.set("definition", definition.deepCopy());
        when(store.getDraftForValidation(FLOW, 4L)).thenReturn(Collections.singletonMap("definition", definition));
        when(compiler.compile(eq(definition), any(EtlSubflowContract.Resolver.class))).thenReturn(snapshot);
        http.perform(operator(post("/etl/flows/" + FLOW + "/validate"))
                        .content("{\"expectedRevision\":4,\"environmentCode\":\"dev\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.environment.code").value("dev"))
                .andExpect(jsonPath("$.data.environment.resolution").value("DATA_SOURCE_NAME"))
                .andExpect(jsonPath("$.data.binding.schemaVersion").value(1))
                .andExpect(jsonPath("$.data.binding.environment.code").value("dev"))
                .andExpect(jsonPath("$.data.binding.entries").isEmpty())
                .andExpect(jsonPath("$.data.bindingHash").isString());

        reset(store, compiler);
        http.perform(operator(post("/etl/flows/" + FLOW + "/validate"))
                        .content("{\"expectedRevision\":4,\"environmentCode\":\"prod\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_ENVIRONMENT_CODE_MISMATCH"));
        verifyNoInteractions(store, compiler);
    }

    @Test
    void versionPreflightShowsStoredBindingAndIdentityDriftWithoutWriting() throws Exception {
        ObjectNode definition = (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}");
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
        snapshot.set("definition", definition.deepCopy());
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("id", VERSION); stored.put("versionNo", 3L); stored.put("draftRevision", 4L);
        stored.put("snapshot", snapshot);
        ObjectNode storedBinding = EtlEnvironmentBinding.describe(definition, snapshot, new EtlEnvironment("prod", "Production"));
        stored.put("binding", storedBinding); stored.put("bindingsHash", String.join("", Collections.nCopies(64, "f")));
        when(store.getVersion(FLOW, VERSION)).thenReturn(stored);
        when(compiler.compile(eq(definition), any(EtlSubflowContract.Resolver.class))).thenReturn(snapshot);

        http.perform(operator(post("/etl/flows/" + FLOW + "/versions/" + VERSION + "/validate")).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matchesStoredBinding").value(false))
                .andExpect(jsonPath("$.data.environment.code").value("dev"))
                .andExpect(jsonPath("$.data.binding.environment.code").value("dev"))
                .andExpect(jsonPath("$.data.storedBinding.environment.code").value("prod"))
                .andExpect(jsonPath("$.data.valid").value(true));
        verify(store).getVersion(FLOW, VERSION);
        verify(store, never()).publish(anyLong(), anyString(), anyLong(), anyString(), any(), any());
        verify(store, never()).updateDraft(anyLong(), anyString(), anyLong(), anyString(), anyString(), any());
        verify(compiler).compile(eq(definition), any(EtlSubflowContract.Resolver.class));
    }

    @Test
    void environmentPostEndpointsAreOperatorOnly() throws Exception {
        for (String path : new String[]{"/etl/flows/" + FLOW + "/validate",
                "/etl/flows/" + FLOW + "/publish",
                "/etl/environment/resolve",
                "/etl/flows/" + FLOW + "/versions/" + VERSION + "/validate"}) {
            http.perform(post(path).requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        }
        verifyNoInteractions(store, compiler, dataSources);
    }

    @Test
    void promotionDiffIsReadOnlyAndReadableByViewer() throws Exception {
        ObjectNode definition = (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}");
        when(store.getFlow(FLOW)).thenReturn(Collections.singletonMap("id", FLOW));
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1);
        snapshot.set("definition", definition);
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("id", VERSION); version.put("versionNo", 3L);
        version.put("snapshotHash", String.join("", Collections.nCopies(64, "a")));
        version.put("snapshot", snapshot);
        when(store.latestVersion(FLOW)).thenReturn(version);
        when(store.definitionHash(any(JsonNode.class))).thenReturn(String.join("", Collections.nCopies(64, "b")));
        String body = "{\"source\":{\"format\":\"SQL_MANAGER_ETL_FLOW\",\"formatVersion\":1,\"name\":\"Flow A\","
                + "\"definition\":{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}},"
                + "\"targetFlowId\":\"" + FLOW + "\",\"limit\":200}";
        http.perform(post("/etl/flows/promotion/diff").requestAttr("role", "VIEWER").requestAttr("userId", 8L)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.identical").value(true))
                .andExpect(jsonPath("$.data.changes").isEmpty())
                .andExpect(jsonPath("$.data.target.versionId").value(VERSION))
                .andExpect(jsonPath("$.data.target.versionNo").value(3));
        verify(store).latestVersion(FLOW);
        verify(store, never()).release(anyLong(), anyString(), anyLong(), anyString(), any(), anyString());
        verify(store, never()).rollbackRelease(anyLong(), anyString(), anyString(), anyLong(), anyString());
        verify(store, never()).create(anyLong(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(compiler);

        when(store.getVersion(FLOW, VERSION)).thenReturn(version);
        String explicitTarget = body.replace("\"limit\":200",
                "\"targetVersionId\":\"" + VERSION + "\",\"limit\":200");
        http.perform(post("/etl/flows/promotion/diff").requestAttr("role", "VIEWER")
                        .contentType(MediaType.APPLICATION_JSON).content(explicitTarget))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.identical").value(true));
        verify(store).getVersion(FLOW, VERSION);
    }

    @Test
    void promotionDiffRejectsInvalidSourceAndTargetMismatch() throws Exception {
        String invalidSource = "{\"source\":{\"format\":\"WRONG\",\"formatVersion\":1,\"name\":\"Flow A\","
                + "\"definition\":{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}},"
                + "\"targetFlowId\":\"" + FLOW + "\"}";
        http.perform(operator(post("/etl/flows/promotion/diff")).content(invalidSource))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("ETL_PROMOTION_INVALID"));
        http.perform(operator(post("/etl/flows/promotion/diff"))
                        .content("{\"source\":{\"format\":\"SQL_MANAGER_ETL_FLOW\",\"formatVersion\":1,\"name\":\"F\","
                                + "\"definition\":{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}},\"targetFlowId\":\""
                                + FLOW + "\",\"limit\":0}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("ETL_PROMOTION_INVALID"));
        verifyNoInteractions(store);

        when(store.getFlow(FLOW)).thenReturn(Collections.singletonMap("id", FLOW));
        when(store.latestVersion(FLOW)).thenReturn(null);
        String valid = "{\"source\":{\"format\":\"SQL_MANAGER_ETL_FLOW\",\"formatVersion\":1,\"name\":\"Flow A\","
                + "\"definition\":{\"protocolVersion\":1,\"nodes\":[],\"edges\":[]}},"
                + "\"targetFlowId\":\"" + FLOW + "\"}";
        http.perform(operator(post("/etl/flows/promotion/diff")).content(valid))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_PROMOTION_TARGET_MISMATCH"));

        when(store.latestVersion(FLOW)).thenThrow(new EtlFlowException("ETL_NOT_FOUND", 404));
        http.perform(operator(post("/etl/flows/promotion/diff")).content(valid))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("ETL_NOT_FOUND"));

        reset(store);
        when(store.getFlow(FLOW)).thenReturn(Collections.singletonMap("id", FLOW));
        when(store.getVersion(FLOW, VERSION)).thenThrow(new EtlFlowException("ETL_NOT_FOUND", 404));
        String foreign = valid.replace("\"targetFlowId\":\"" + FLOW + "\"",
                "\"targetFlowId\":\"" + FLOW + "\",\"targetVersionId\":\"" + VERSION + "\"");
        http.perform(operator(post("/etl/flows/promotion/diff")).content(foreign))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_PROMOTION_TARGET_MISMATCH"));
    }

    @Test
    void releaseAndRollbackRoutesReturn201And200WithTrustedActorAndKey() throws Exception {
        Map<String, Object> release = new LinkedHashMap<>();
        release.put("id", RELEASE); release.put("releaseNo", 1L); release.put("action", "RELEASE");
        when(store.release(eq(7L), eq(FLOW), eq(3L), eq(VERSION), any(ReleaseSource.class), eq("release-key")))
                .thenReturn(release);
        String releaseBody = "{\"expectedRevision\":3,\"versionId\":\"" + VERSION + "\","
                + "\"source\":{\"kind\":\"GIT\",\"ref\":\"refs/tags/v1\",\"commit\":\"cccccccccccccccccccccccccccccccccccccccc\"}}";
        http.perform(operator(post("/etl/flows/" + FLOW + "/releases"))
                        .header("Idempotency-Key", "release-key").content(releaseBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.id").value(RELEASE))
                .andExpect(jsonPath("$.data.releaseNo").value(1));
        verify(store).release(eq(7L), eq(FLOW), eq(3L), eq(VERSION), any(ReleaseSource.class), eq("release-key"));

        Map<String, Object> rollback = new LinkedHashMap<>();
        rollback.put("id", "50000000-0000-0000-0000-000000000001"); rollback.put("action", "ROLLBACK");
        when(store.rollbackRelease(7L, FLOW, RELEASE, 3L, "rollback-key")).thenReturn(rollback);
        http.perform(operator(post("/etl/flows/" + FLOW + "/releases/" + RELEASE + "/rollback"))
                        .header("Idempotency-Key", "rollback-key").content("{\"expectedRevision\":3}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.action").value("ROLLBACK"));
        verify(store).rollbackRelease(7L, FLOW, RELEASE, 3L, "rollback-key");
    }

    @Test
    void releaseLedgerIsViewerReadableButWritesAreOperatorOnly() throws Exception {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("page", 1); page.put("pageSize", 20); page.put("total", 0L);
        page.put("records", Collections.emptyList()); page.put("currentReleaseId", null);
        when(store.listReleases(FLOW, 1, 20)).thenReturn(page);
        http.perform(get("/etl/flows/" + FLOW + "/releases").requestAttr("role", "VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.currentReleaseId").value(org.hamcrest.Matchers.nullValue()));
        verify(store).listReleases(FLOW, 1, 20);

        http.perform(post("/etl/flows/" + FLOW + "/releases").requestAttr("role", "VIEWER")
                        .header("Idempotency-Key", "viewer").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"versionId\":\"" + VERSION + "\"}"))
                .andExpect(status().isForbidden());
        http.perform(post("/etl/flows/" + FLOW + "/releases/" + RELEASE + "/rollback")
                        .requestAttr("role", "VIEWER").header("Idempotency-Key", "viewer")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":3}"))
                .andExpect(status().isForbidden());
        verify(store, never()).release(anyLong(), anyString(), anyLong(), anyString(), any(), anyString());
        verify(store, never()).rollbackRelease(anyLong(), anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void releaseAndRollbackRequireIdempotencyKeyAndBoundedPagination() throws Exception {
        String releaseBody = "{\"expectedRevision\":3,\"versionId\":\"" + VERSION + "\"}";
        http.perform(operator(post("/etl/flows/" + FLOW + "/releases")).content(releaseBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("ETL_IDEMPOTENCY_KEY_REQUIRED"));
        http.perform(operator(post("/etl/flows/" + FLOW + "/releases/" + RELEASE + "/rollback"))
                        .content("{\"expectedRevision\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("ETL_IDEMPOTENCY_KEY_REQUIRED"));
        for (String query : new String[]{"page=0", "pageSize=101"}) {
            http.perform(get("/etl/flows/" + FLOW + "/releases?" + query).requestAttr("role", "VIEWER"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("ETL_INVALID_PAGINATION"));
        }
        verify(store, never()).release(anyLong(), anyString(), anyLong(), anyString(), any(), anyString());
        verify(store, never()).rollbackRelease(anyLong(), anyString(), anyString(), anyLong(), anyString());
        verifyNoInteractions(compiler);
    }

    private static MockHttpServletRequestBuilder operator(MockHttpServletRequestBuilder request) {
        return request.requestAttr("role", "DBA").requestAttr("userId", 7L)
                .contentType(MediaType.APPLICATION_JSON);
    }
}
