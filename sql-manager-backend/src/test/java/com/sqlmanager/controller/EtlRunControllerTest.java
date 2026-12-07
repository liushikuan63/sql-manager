package com.sqlmanager.controller;

import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.service.etl.EtlArtifactAccessService;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlRunService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlRunControllerTest {
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String RUN = "30000000-0000-0000-0000-000000000001";
    private static final String CREATE = "{\"versionId\":\"" + VERSION + "\"}";
    private EtlRunService runs;
    private EtlArtifactAccessService artifacts;
    private RuntimeExecutionGate gate;
    private MockMvc http;

    @BeforeEach void setup() {
        runs = mock(EtlRunService.class);
        artifacts = mock(EtlArtifactAccessService.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        http = MockMvcBuilders.standaloneSetup(new EtlRunController(runs, artifacts, gate))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    @Test void explicitPublishedVersionIsAcceptedWithTheTrustedActor() throws Exception {
        when(runs.createRun(7L, FLOW, VERSION, "run-1")).thenReturn(run("QUEUED"));
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "run-1")
                .header("userId", "999").content(CREATE))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(RUN)).andExpect(jsonPath("$.data.status").value("QUEUED"));
        verify(runs).createRun(7L, FLOW, VERSION, "run-1");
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
        when(runs.createRun(anyLong(), anyString(), anyString(), anyString()))
                .thenThrow(new EtlFlowException("ETL_IDEMPOTENCY_CONFLICT", 409));
        http.perform(operator(post("/etl/runs/" + RUN + "/cancel")).content("{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_COMMIT_OUTCOME_UNRESOLVED"));
        http.perform(operator(post("/etl/flows/" + FLOW + "/runs")).header("Idempotency-Key", "one").content(CREATE))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ETL_IDEMPOTENCY_CONFLICT"));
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

    private static MockHttpServletRequestBuilder operator(MockHttpServletRequestBuilder request) {
        return request.requestAttr("role", "DBA").requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON);
    }
    private static Map<String, Object> run(String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", RUN); result.put("status", status); result.put("versionId", VERSION);
        return result;
    }
}
