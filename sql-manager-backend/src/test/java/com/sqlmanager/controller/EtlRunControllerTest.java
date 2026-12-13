package com.sqlmanager.controller;

import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlArtifactAccessService;
import com.sqlmanager.service.etl.EtlCheckpointService;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlRunEvidenceService;
import com.sqlmanager.service.etl.EtlRunService;
import com.sqlmanager.service.etl.EtlRejectArtifactAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlRunControllerTest {
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String RUN = "30000000-0000-0000-0000-000000000001";
    private static final String NEW_RUN = "30000000-0000-0000-0000-000000000002";
    private static final String CREATE = "{\"versionId\":\"" + VERSION + "\"}";
    private EtlRunService runs;
    private EtlArtifactAccessService artifacts;
    private EtlRejectArtifactAccessService rejectArtifacts;
    private RuntimeExecutionGate gate;
    private MockMvc http;

    @BeforeEach void setup() {
        runs = mock(EtlRunService.class);
        artifacts = mock(EtlArtifactAccessService.class);
        rejectArtifacts = mock(EtlRejectArtifactAccessService.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        http = MockMvcBuilders.standaloneSetup(new EtlRunController(runs, artifacts, gate, rejectArtifacts))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    @Test void explicitPublishedVersionIsAcceptedWithTheTrustedActor() throws Exception {
        when(runs.createRun(eq(7L), eq(FLOW), eq(VERSION), eq("run-1"), isNull())).thenReturn(run("QUEUED"));
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "run-1")
                .header("userId", "999").content(CREATE))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(RUN)).andExpect(jsonPath("$.data.status").value("QUEUED"));
        verify(runs).createRun(7L, FLOW, VERSION, "run-1", null);
        verifyNoMoreInteractions(runs);
    }

    @Test void viewerCannotRunOrCancelAndNoTrustedActorCannotWrite() throws Exception {
        http.perform(post("/etl/flows/" + FLOW + "/runs").requestAttr("role", "VIEWER")
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "one").content(CREATE))
                .andExpect(status().isForbidden());
        http.perform(post("/etl/runs/" + RUN + "/cancel").requestAttr("role", "VIEWER")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        http.perform(post("/etl/flows/" + FLOW + "/runs").requestAttr("role", "ADMIN")
                .header("userId", "7").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "one").content(CREATE))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(runs);
    }

    @Test void exactlyOneValidIdempotencyKeyIsRequired() throws Exception {
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).content(CREATE)).andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one", "two").content(CREATE))
                .andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "bad key").content(CREATE))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(runs);
    }

    @Test void draftSnapshotActorAndForceFieldsCannotBeSmuggledIntoRunAdmission() throws Exception {
        for (String body : new String[]{"{}", "{\"versionId\":1}",
                CREATE.substring(0, CREATE.length() - 1) + ",\"force\":true}",
                CREATE.substring(0, CREATE.length() - 1) + ",\"snapshot\":{}}",
                CREATE.substring(0, CREATE.length() - 1) + ",\"actorId\":99}"}) {
            http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one").content(body))
                    .andExpect(status().isUnprocessableEntity());
        }
        verifyNoInteractions(runs);
    }

    @Test void malformedOrDuplicateJsonIsRejectedBeforeAdmission() throws Exception {
        for (String body : new String[]{"{", CREATE + " {}", "{\"versionId\":\"one\",\"versionId\":\"two\"}"}) {
            http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one").content(body))
                    .andExpect(status().isBadRequest());
        }
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one")
                .content(new byte[]{'{', (byte) 0xc3, (byte) 0x28, '}'})).andExpect(status().isBadRequest());
        verifyNoInteractions(runs);
    }

    @Test void cancelAcceptsOnlyAnEmptyBodyAndReturnsTheCurrentState() throws Exception {
        when(runs.cancel(RUN)).thenReturn(run("CANCEL_REQUESTED"));
        http.perform(operator(post("/etl/runs/" + RUN + "/cancel")).content("{\"force\":true}"))
                .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(runs);
        http.perform(operator(post("/etl/runs/" + RUN + "/cancel")).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCEL_REQUESTED"));
        verify(runs).cancel(RUN);
    }

    @Test void commitUncertaintyAndChangedIdempotencyBodyRemainRealConflicts() throws Exception {
        when(runs.cancel(RUN)).thenThrow(new EtlFlowException("ETL_COMMIT_OUTCOME_UNRESOLVED", 409));
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new EtlFlowException("ETL_IDEMPOTENCY_CONFLICT", 409));
        http.perform(operator(post("/etl/runs/" + RUN + "/cancel")).content("{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_COMMIT_OUTCOME_UNRESOLVED"));
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one").content(CREATE))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_IDEMPOTENCY_CONFLICT"));
    }

    @Test void supersedeReturnsPendingConflictDataAndMaterializedAccepted() throws Exception {
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("id", "link-1");
        pending.put("status", "PENDING");
        when(runs.supersede(7L, RUN, VERSION, null, "RECOVERY_RERUN", "supersede-1")).thenReturn(pending);
        http.perform(operator(post("/etl/runs/" + RUN + "/supersede")).header("Idempotency-Key", "supersede-1")
                        .content("{\"versionId\":\"" + VERSION + "\",\"relation\":\"RECOVERY_RERUN\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_TARGET_RESERVED_BY_UNKNOWN"))
                .andExpect(jsonPath("$.data.linkId").value("link-1"))
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        Map<String, Object> materialized = new LinkedHashMap<>();
        materialized.put("id", "link-1");
        materialized.put("newRunId", NEW_RUN);
        materialized.put("relation", "RECOVERY_RERUN");
        materialized.put("status", "MATERIALIZED");
        when(runs.supersede(7L, RUN, VERSION, null, "RECOVERY_RERUN", "supersede-2")).thenReturn(materialized);
        http.perform(operator(post("/etl/runs/" + RUN + "/supersede")).header("Idempotency-Key", "supersede-2")
                        .content("{\"versionId\":\"" + VERSION + "\",\"relation\":\"RECOVERY_RERUN\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.newRunId").value(NEW_RUN))
                .andExpect(jsonPath("$.data.status").value("MATERIALIZED"));
    }

    @Test void supersedeRejectsViewerInvalidBodyAndMissingKey() throws Exception {
        http.perform(post("/etl/runs/" + RUN + "/supersede").requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                        .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "one")
                        .content("{\"versionId\":\"" + VERSION + "\",\"relation\":\"RECOVERY_RERUN\"}"))
                .andExpect(status().isForbidden());
        http.perform(operator(post("/etl/runs/" + RUN + "/supersede")).content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/runs/" + RUN + "/supersede")).header("Idempotency-Key", "one")
                        .content("{\"versionId\":\"" + VERSION + "\",\"relation\":\"RECOVERY_RERUN\",\"unexpected\":true}"))

                .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(runs);
    }

    @Test void rerunRequiresAnOperatorAnIdempotencyKeyAndAnEmptyBody() throws Exception {
        when(runs.rerun(7L, RUN, "rerun-1")).thenReturn(rerun());
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "rerun-1").content("{}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(NEW_RUN))
                .andExpect(jsonPath("$.data.rerunOfRunId").value(RUN));
        // An absent body is the same empty request as {}.
        when(runs.rerun(7L, RUN, "rerun-2")).thenReturn(rerun());
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "rerun-2"))
                .andExpect(status().isAccepted());
        verify(runs).rerun(7L, RUN, "rerun-1");
        verify(runs).rerun(7L, RUN, "rerun-2");
        verifyNoMoreInteractions(runs);
    }

    @Test void rerunIsForbiddenForViewersAndRejectsUntrustedBodies() throws Exception {
        http.perform(post("/etl/runs/" + RUN + "/rerun").requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                        .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "one").content("{}"))
                .andExpect(status().isForbidden());
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "bad key").content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "one")
                        .content("{\"versionId\":\"" + VERSION + "\"}"))
                .andExpect(status().isUnprocessableEntity());
        http.perform(post("/etl/runs/" + RUN + "/rerun").requestAttr("role", "ADMIN")
                        .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "one").content("{}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(runs);
    }

    @Test void rerunErrorsKeepTheirDocumentedStatusesAndCodes() throws Exception {
        doThrow(new EtlFlowException("ETL_RUN_OUTCOME_UNRESOLVED", 409)).when(runs).rerun(7L, RUN, "one");
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "one").content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("ETL_RUN_OUTCOME_UNRESOLVED"));
        doThrow(new EtlFlowException("ETL_RUN_RERUN_CONFLICT", 409)).when(runs).rerun(7L, RUN, "two");
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "two").content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_RUN_RERUN_CONFLICT"));
        doThrow(new EtlFlowException("ETL_STORE_UNAVAILABLE", 503)).when(runs).rerun(7L, RUN, "three");
        http.perform(operator(post("/etl/runs/" + RUN + "/rerun")).header("Idempotency-Key", "three").content("{}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test void viewerCannotListOrDownloadRunArtifacts() throws Exception {
        http.perform(get("/etl/runs/" + RUN + "/artifacts").requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                .andExpect(status().isForbidden());
        http.perform(get("/etl/runs/" + RUN + "/artifacts/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download")
                .requestAttr("role", "VIEWER").requestAttr("userId", 7L)).andExpect(status().isForbidden());
        verifyNoInteractions(artifacts);
    }

    @Test void operatorCanListAndDownloadOnlyServiceAuthorizedArtifactBytes() throws Exception {
        String artifactId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        ObjectNode metadata = JsonNodeFactory.instance.objectNode();
        metadata.put("artifactId", artifactId).put("nodeId", "sink").put("format", "CSV")
                .put("sizeBytes", 7).put("sha256", artifactId).put("rowCount", 1);
        when(artifacts.list(RUN, 7L, "DBA")).thenReturn(Collections.singletonList(metadata));
        byte[] csv = "id\r\n1\r\n".getBytes(StandardCharsets.UTF_8);
        when(artifacts.open(RUN, artifactId, 7L, "DBA"))
                .thenReturn(new EtlArtifactAccessService.Download(metadata, new ByteArrayInputStream(csv)));

        http.perform(get("/etl/runs/" + RUN + "/artifacts").requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].artifactId").value(artifactId));
        http.perform(get("/etl/runs/" + RUN + "/artifacts/" + artifactId + "/download")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"" + artifactId + ".csv\""))
                .andExpect(content().bytes(csv));
        verify(artifacts).list(RUN, 7L, "DBA");
        verify(artifacts).open(RUN, artifactId, 7L, "DBA");
    }

    @Test void jsonDownloadKeepsRawNumericBytesAndServerSelectedMimeAndExtension() throws Exception {
        String artifactId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        for (String body : new String[]{"[]", "[{\"id\":9007199254740993,\"total\":1.2300,\"name\":\"中文\"}]"}) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ObjectNode metadata = JsonNodeFactory.instance.objectNode()
                    .put("artifactId", artifactId).put("nodeId", "sink").put("format", "JSON_ARRAY")
                    .put("sizeBytes", bytes.length).put("sha256", artifactId).put("rowCount", "[]".equals(body) ? 0 : 1);
            when(artifacts.open(RUN, artifactId, 7L, "DBA"))
                    .thenReturn(new EtlArtifactAccessService.Download(metadata, new ByteArrayInputStream(bytes)));

            http.perform(get("/etl/runs/" + RUN + "/artifacts/" + artifactId + "/download")
                            .requestAttr("role", "DBA").requestAttr("userId", 7L))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/json;charset=UTF-8"))
                    .andExpect(header().longValue("Content-Length", bytes.length))
                    .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + artifactId + ".json\""))
                    .andExpect(content().bytes(bytes));
        }
        verify(artifacts, times(2)).open(RUN, artifactId, 7L, "DBA");
    }

    @Test void readinessAndUnexpectedErrorsAreSanitized() throws Exception {
        doThrow(new IllegalStateException("private database details")).when(gate).assertReady();
        when(gate.isReady()).thenReturn(false);
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one").content(CREATE))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.message").value("ETL_RUNTIME_UNAVAILABLE"));
        verifyNoInteractions(runs);
    }

    @Test void ndjsonDownloadKeepsZeroBytesAndRawLinesWithTheFrozenMimeAndExtension() throws Exception {
        String artifactId = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
        for (String body : new String[]{"", "{\"id\":9223372036854775807,\"total\":1.2300,\"name\":\"中文\\n换行\"}\n"}) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ObjectNode metadata = JsonNodeFactory.instance.objectNode()
                    .put("artifactId", artifactId).put("nodeId", "sink").put("format", "NDJSON")
                    .put("sizeBytes", bytes.length).put("sha256", artifactId).put("rowCount", body.isEmpty() ? 0 : 1);
            when(artifacts.open(RUN, artifactId, 7L, "DBA"))
                    .thenReturn(new EtlArtifactAccessService.Download(metadata, new ByteArrayInputStream(bytes)));
            http.perform(get("/etl/runs/" + RUN + "/artifacts/" + artifactId + "/download")
                            .requestAttr("role", "DBA").requestAttr("userId", 7L))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/x-ndjson;charset=UTF-8"))
                    .andExpect(header().longValue("Content-Length", bytes.length))
                    .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + artifactId + ".ndjson\""))
                    .andExpect(content().bytes(bytes));
        }
        verify(artifacts, times(2)).open(RUN, artifactId, 7L, "DBA");
    }

    @Test void rejectObservationReturnsOnlyTheIndependentServiceValueOrNull() throws Exception {
        ObjectNode observation = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("status", "NOT_PUBLISHED");
        observation.putNull("artifact");
        when(rejectArtifacts.read(RUN, 7L, "DBA")).thenReturn(observation).thenReturn(null);
        http.perform(get("/etl/runs/" + RUN + "/reject-artifact").requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.schemaVersion").value(1))
                .andExpect(jsonPath("$.data.status").value("NOT_PUBLISHED"))
                .andExpect(jsonPath("$.data.artifact").value(org.hamcrest.Matchers.nullValue()));
        http.perform(get("/etl/runs/" + RUN + "/reject-artifact").requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        verify(rejectArtifacts, times(2)).read(RUN, 7L, "DBA");
        verifyNoInteractions(artifacts, runs);
    }

    @Test void rejectObservationPreservesExplicitNullDataFieldUnderProductionNonNullJackson() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper nonNullMapper = new com.fasterxml.jackson.databind.ObjectMapper()
                .setDefaultPropertyInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
        MockMvc prodHttp = MockMvcBuilders.standaloneSetup(new EtlRunController(runs, artifacts, gate, rejectArtifacts))
                .addInterceptors(new RoleAuthorizationInterceptor())
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(nonNullMapper))
                .build();
        ObjectNode observation = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("status", "NOT_PUBLISHED");
        observation.putNull("artifact");
        when(rejectArtifacts.read(RUN, 7L, "DBA")).thenReturn(null).thenReturn(observation);

        String absentBody = prodHttp.perform(get("/etl/runs/" + RUN + "/reject-artifact")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        com.fasterxml.jackson.databind.JsonNode absentJson = nonNullMapper.readTree(absentBody);
        assertEquals(0, absentJson.path("code").asInt());
        assertTrue(absentJson.has("data"), "Production NON_NULL Jackson must keep explicit data:null for historical/legacy absence");
        assertTrue(absentJson.get("data").isNull());

        String notPublishedBody = prodHttp.perform(get("/etl/runs/" + RUN + "/reject-artifact")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        com.fasterxml.jackson.databind.JsonNode notPublishedJson = nonNullMapper.readTree(notPublishedBody);
        assertTrue(notPublishedJson.path("data").has("artifact"));
        assertTrue(notPublishedJson.path("data").get("artifact").isNull());
    }

    @Test void rejectDownloadKeepsZeroAndTypedNdjsonBytesWithFixedServerMimeAndExtension() throws Exception {
        String artifactId = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
        for (String body : new String[]{"", "{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,"
                + "\"record\":{\"id\":9223372036854775807,\"amount\":1.2300,\"name\":\"中文\\n换行\"}}\n"}) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ObjectNode metadata = JsonNodeFactory.instance.objectNode().put("artifactId", artifactId)
                    .put("role", "REJECT").put("format", "NDJSON_ENVELOPE_V1").put("sizeBytes", bytes.length)
                    .put("rowCount", body.isEmpty() ? 0 : 1);
            when(rejectArtifacts.open(RUN, artifactId, 7L, "DBA"))
                    .thenReturn(new EtlRejectArtifactAccessService.Download(metadata, new ByteArrayInputStream(bytes)));
            http.perform(get("/etl/runs/" + RUN + "/reject-artifact/" + artifactId + "/download")
                            .requestAttr("role", "DBA").requestAttr("userId", 7L)
                            .header("role", "ADMIN").header("userId", "99")
                            .param("role", "PRIMARY").param("path", "/private/other").param("format", "CSV"))
                    .andExpect(status().isOk()).andExpect(content().contentType("application/x-ndjson;charset=UTF-8"))
                    .andExpect(header().longValue("Content-Length", bytes.length))
                    .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + artifactId + ".ndjson\""))
                    .andExpect(content().bytes(bytes));
        }
        verify(rejectArtifacts, times(2)).open(RUN, artifactId, 7L, "DBA");
        verifyNoInteractions(artifacts, runs);
    }

    @Test void rejectRoutesRequireTrustedActorAndRoleBeforeAccessService() throws Exception {
        String base = "/etl/runs/" + RUN + "/reject-artifact";
        for (String path : new String[]{base, base + "/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download"}) {
            http.perform(get(path).requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                    .andExpect(status().isForbidden());
            http.perform(get(path).requestAttr("role", "DBA").header("userId", "7"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_AUTH_REQUIRED"));
        }
        verifyNoInteractions(rejectArtifacts, artifacts, runs);
    }

    @Test void rejectErrorsKeepRealStatusesStableKeysAndNeverBecomeBlobSuccess() throws Exception {
        String artifactId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
        String[] codes = {"ETL_ARTIFACT_FORBIDDEN", "ETL_NOT_FOUND", "ETL_REJECT_ARTIFACT_UNAVAILABLE", "ETL_REJECT_ARTIFACT_CORRUPT"};
        int[] statuses = {403, 404, 409, 503};
        for (int index = 0; index < codes.length; index++) {
            doThrow(new EtlFlowException(codes[index], statuses[index]))
                    .when(rejectArtifacts).open(RUN, artifactId, 7L, "DBA");
            http.perform(get("/etl/runs/" + RUN + "/reject-artifact/" + artifactId + "/download")
                            .requestAttr("role", "DBA").requestAttr("userId", 7L))
                    .andExpect(status().is(statuses[index]))
                    .andExpect(jsonPath("$.code").value(statuses[index]))
                    .andExpect(jsonPath("$.messageKey").value("etl.error." + codes[index]))
                    .andExpect(header().doesNotExist("Content-Disposition"));
        }
        verifyNoInteractions(artifacts, runs);
    }

    @Test void rejectRoutesKeepTheExistingRuntimeReadinessGate() throws Exception {
        doThrow(new IllegalStateException("private readiness detail")).when(gate).assertReady();
        when(gate.isReady()).thenReturn(false);
        for (String path : new String[]{"/etl/runs/" + RUN + "/reject-artifact",
                "/etl/runs/" + RUN + "/reject-artifact/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/download"}) {
            http.perform(get(path).requestAttr("role", "DBA").requestAttr("userId", 7L))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_RUNTIME_UNAVAILABLE"));
        }
        verifyNoInteractions(rejectArtifacts, artifacts, runs);
    }

    @Test void rejectHttpSuccessClosesTheConsumedInputStream() throws Exception {
        assertRejectHttpStreamClosed("{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"id\":1}}\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test void rejectHttpZeroBytesStillClosesTheInputStream() throws Exception {
        assertRejectHttpStreamClosed(new byte[0]);
    }

    @Test void rejectHttpReadFailureClosesTheInputStreamBeforeErrorHandlingCompletes() throws Exception {
        String artifactId = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        CloseObservedRejectInput input = new CloseObservedRejectInput(new byte[]{1}, true);
        ObjectNode metadata = JsonNodeFactory.instance.objectNode().put("artifactId", artifactId)
                .put("role", "REJECT").put("format", "NDJSON_ENVELOPE_V1").put("sizeBytes", 1).put("rowCount", 1);
        when(rejectArtifacts.open(RUN, artifactId, 7L, "DBA"))
                .thenReturn(new EtlRejectArtifactAccessService.Download(metadata, input));
        MvcResult result = null;
        Exception propagated = null;
        try {
            result = http.perform(get("/etl/runs/" + RUN + "/reject-artifact/" + artifactId + "/download")
                    .requestAttr("role", "DBA").requestAttr("userId", 7L)).andReturn();
        } catch (Exception failure) {
            propagated = failure;
        }
        // MVC may handle the IOException or expose it through the test transport. Either way,
        // require the actual read failure and converter-owned close, not a synthetic handler call.
        assertTrue(input.readCalls > 0);
        assertEquals(1, input.closeCalls);
        Throwable observed = propagated != null ? propagated : result.getResolvedException();
        assertNotNull(observed);
        while (observed.getCause() != null && observed.getCause() != observed) observed = observed.getCause();
        assertSame(input.readFailure, observed);
        if (result != null) assertEquals(500, result.getResponse().getStatus());
        verify(rejectArtifacts).open(RUN, artifactId, 7L, "DBA");
        verifyNoInteractions(artifacts, runs);
    }

    private void assertRejectHttpStreamClosed(byte[] bytes) throws Exception {
        String artifactId = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        CloseObservedRejectInput input = new CloseObservedRejectInput(bytes, false);
        ObjectNode metadata = JsonNodeFactory.instance.objectNode().put("artifactId", artifactId)
                .put("role", "REJECT").put("format", "NDJSON_ENVELOPE_V1").put("sizeBytes", bytes.length)
                .put("rowCount", bytes.length == 0 ? 0 : 1);
        when(rejectArtifacts.open(RUN, artifactId, 7L, "DBA"))
                .thenReturn(new EtlRejectArtifactAccessService.Download(metadata, input));
        http.perform(get("/etl/runs/" + RUN + "/reject-artifact/" + artifactId + "/download")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(header().longValue("Content-Length", bytes.length))
                .andExpect(content().bytes(bytes));
        assertTrue(input.readCalls > 0);
        assertEquals(1, input.closeCalls);
        verify(rejectArtifacts).open(RUN, artifactId, 7L, "DBA");
        verifyNoInteractions(artifacts, runs);
    }

    /** Owned by MVC after Download is returned; tests never call close on this stream. */
    private static final class CloseObservedRejectInput extends InputStream {
        private final ByteArrayInputStream delegate;
        final IOException readFailure;
        int readCalls;
        int closeCalls;
        CloseObservedRejectInput(byte[] bytes, boolean failOnRead) {
            delegate = new ByteArrayInputStream(bytes);
            readFailure = failOnRead ? new IOException("test-only reject body read failure") : null;
        }
        @Override public int read() throws IOException {
            readCalls++;
            if (readFailure != null) throw readFailure;
            return delegate.read();
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            readCalls++;
            if (readFailure != null) throw readFailure;
            return delegate.read(bytes, offset, length);
        }
        @Override public void close() throws IOException {
            closeCalls++;
            delegate.close();
        }
    }

    @Test void reconcileEndpointRequiresOperatorKeyAndExactRequestFields() throws Exception {
        com.sqlmanager.service.etl.EtlFlowStore flowStore = mock(com.sqlmanager.service.etl.EtlFlowStore.class);
        EtlRunController controller = new EtlRunController(runs, artifacts, gate, rejectArtifacts);
        controller.setFlowStore(flowStore);
        http = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RoleAuthorizationInterceptor()).build();
        String body = "{\"evidenceId\":\"" + repeat('a',64) + "\",\"decision\":\"TARGET_COMMIT_CONFIRMED\",\"expectedGeneration\":2}";
        Map<String,Object> response = new LinkedHashMap<>(); response.put("id", "reconcile-1"); response.put("toStatus", "SUCCEEDED");
        when(flowStore.reconcileRun(7L, RUN, 2L, repeat('a',64), "TARGET_COMMIT_CONFIRMED", "reconcile-1")).thenReturn(response);
        http.perform(operator(post("/etl/runs/" + RUN + "/reconcile")).header("Idempotency-Key", "reconcile-1").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("reconcile-1"));
        http.perform(operator(post("/etl/runs/" + RUN + "/reconcile")).header("Idempotency-Key", "reconcile-2")
                .content(body.substring(0, body.length()-1) + ",\"force\":true}"))
                .andExpect(status().isUnprocessableEntity());
        http.perform(post("/etl/runs/" + RUN + "/reconcile").requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                .header("Idempotency-Key", "reconcile-3").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        verify(flowStore).reconcileRun(7L, RUN, 2L, repeat('a',64), "TARGET_COMMIT_CONFIRMED", "reconcile-1");
        verifyNoMoreInteractions(flowStore);
    }

    private static String repeat(char c, int count) { StringBuilder s=new StringBuilder(count); for(int i=0;i<count;i++) s.append(c); return s.toString(); }

    @Test void evidenceEndpointsRequireAnOperatorAndAnExplicitRecheck() throws Exception {
        EtlRunEvidenceService evidence = mock(EtlRunEvidenceService.class);
        ObjectNode view = JsonNodeFactory.instance.objectNode().put("runId", RUN);
        when(evidence.list(RUN)).thenReturn(view);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phase", "RECHECK");
        when(evidence.observe(eq(7L), anyString(), eq(RUN), eq("RECHECK"))).thenReturn(row);
        EtlRunController controller = new EtlRunController(runs, artifacts, gate, rejectArtifacts);
        controller.setEvidenceService(evidence);
        http = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RoleAuthorizationInterceptor()).build();

        http.perform(operator(get("/etl/runs/" + RUN + "/evidence")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.runId").value(RUN));
        http.perform(operator(post("/etl/runs/" + RUN + "/evidence/observe"))
                        .header("Idempotency-Key", "evidence-1").content("{\"phase\":\"RECHECK\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.data.phase").value("RECHECK"));
        http.perform(operator(post("/etl/runs/" + RUN + "/evidence/observe"))
                        .header("Idempotency-Key", "evidence-2").content("{\"phase\":\"BASELINE\"}"))
                .andExpect(status().isUnprocessableEntity());
        http.perform(get("/etl/runs/" + RUN + "/evidence")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                .andExpect(status().isForbidden());
        verify(evidence).list(RUN);
        verify(evidence).observe(eq(7L), eq("evidence-1"), eq(RUN), eq("RECHECK"));

        http = MockMvcBuilders.standaloneSetup(new EtlRunController(runs, artifacts, gate, rejectArtifacts))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        http.perform(operator(get("/etl/runs/" + RUN + "/evidence")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("ETL_EVIDENCE_UNAVAILABLE"));
    }

    @Test void checkpointEndpointsAreReadOnlyOperatorViews() throws Exception {
        EtlCheckpointService checkpoints = mock(EtlCheckpointService.class);
        ObjectNode view = JsonNodeFactory.instance.objectNode().put("stateVersion", 1).put("committedRunId", RUN);
        when(checkpoints.flowCheckpoint(FLOW, VERSION, "read")).thenReturn(view);
        when(checkpoints.runCheckpoint(RUN)).thenReturn(view);
        EtlRunController controller = new EtlRunController(runs, artifacts, gate, rejectArtifacts);
        controller.setCheckpointService(checkpoints);
        http = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RoleAuthorizationInterceptor()).build();

        http.perform(operator(get("/etl/flows/" + FLOW + "/versions/" + VERSION + "/sources/read/checkpoint")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.stateVersion").value(1));
        http.perform(operator(get("/etl/runs/" + RUN + "/checkpoint")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.committedRunId").value(RUN));
        http.perform(get("/etl/runs/" + RUN + "/checkpoint")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                .andExpect(status().isForbidden());
        verify(checkpoints).flowCheckpoint(FLOW, VERSION, "read");
        verify(checkpoints).runCheckpoint(RUN);

        http = MockMvcBuilders.standaloneSetup(new EtlRunController(runs, artifacts, gate, rejectArtifacts))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        http.perform(operator(get("/etl/runs/" + RUN + "/checkpoint")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("ETL_CHECKPOINT_UNAVAILABLE"));
        verifyNoMoreInteractions(runs);
    }

    private static MockHttpServletRequestBuilder operator(MockHttpServletRequestBuilder request) {
        return request.requestAttr("role", "DBA").requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON);
    }
    private static Map<String, Object> rerun() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", NEW_RUN);
        result.put("status", "QUEUED");
        result.put("versionId", VERSION);
        result.put("rerunOfRunId", RUN);
        return result;
    }

    private static Map<String, Object> run(String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", RUN); result.put("status", status); result.put("versionId", VERSION);
        return result;
    }
}
