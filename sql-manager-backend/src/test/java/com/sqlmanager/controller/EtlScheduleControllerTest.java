package com.sqlmanager.controller;

import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlScheduleService;
import com.sqlmanager.service.etl.EtlScheduleStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlScheduleControllerTest {
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String SCHEDULE = "30000000-0000-0000-0000-000000000001";
    private static final String UPSTREAM = "30000000-0000-0000-0000-000000000002";
    private EtlScheduleStore store;
    private EtlScheduleService schedules;
    private RuntimeExecutionGate gate;
    private MockMvc http;

    @BeforeEach
    void setUp() {
        store = mock(EtlScheduleStore.class);
        schedules = mock(EtlScheduleService.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);
        http = MockMvcBuilders.standaloneSetup(new EtlScheduleController(store, schedules, gate))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
    }

    @Test
    void viewerCanReadButCannotWrite() throws Exception {
        when(store.list(1, 20, "")).thenReturn(page());
        http.perform(get("/etl/schedules").requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        http.perform(post("/etl/schedules").requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                        .contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().isForbidden());
        http.perform(post("/etl/schedules/" + SCHEDULE + "/enable").requestAttr("role", "VIEWER")
                        .requestAttr("userId", 7L))
                .andExpect(status().isForbidden());
        verify(store, times(1)).list(1, 20, "");
        verifyNoMoreInteractions(store);
    }

    @Test
    void operatorCreatesWithTrustedActorAndDefaults() throws Exception {
        when(store.create(eq(7L), eq("s"), eq(FLOW), eq(VERSION), eq("0 0 2 * * *"), eq("UTC"), isNull(),
                isNull(), eq(60L), eq(10), isNull(), eq(true), isNull())).thenReturn(schedule());
        http.perform(operator(post("/etl/schedules")).content(body()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(SCHEDULE))
                .andExpect(jsonPath("$.data.enabled").value(true));
        verify(store).create(7L, "s", FLOW, VERSION, "0 0 2 * * *", "UTC", null, null, 60L, 10, null, true, null);
    }

    @Test
    void noTrustedActorIsUnauthorized() throws Exception {
        http.perform(post("/etl/schedules").requestAttr("role", "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(store);
    }

    @Test
    void enableAndDisableUseTheSameScheduleIdentity() throws Exception {
        when(store.setEnabled(SCHEDULE, true)).thenReturn(schedule());
        when(store.setEnabled(SCHEDULE, false)).thenReturn(schedule());
        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/enable")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(SCHEDULE));
        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/disable")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(SCHEDULE));
        verify(store).setEnabled(SCHEDULE, true);
        verify(store).setEnabled(SCHEDULE, false);
    }

    @Test
    void t10ViewerReadsDependenciesButCannotReplaceBackfillOrRerun() throws Exception {
        when(store.dependencies(SCHEDULE)).thenReturn(dependencies());
        http.perform(get("/etl/schedules/" + SCHEDULE + "/dependencies")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scheduleId").value(SCHEDULE))
                .andExpect(jsonPath("$.data.upstream[0]").value(UPSTREAM))
                .andExpect(jsonPath("$.data.downstream.length()").value(0));
        http.perform(put("/etl/schedules/" + SCHEDULE + "/dependencies")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                        .contentType(MediaType.APPLICATION_JSON).content(upstreamBody()))
                .andExpect(status().isForbidden());
        http.perform(post("/etl/schedules/" + SCHEDULE + "/backfill")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                        .contentType(MediaType.APPLICATION_JSON).content(rangeBody()))
                .andExpect(status().isForbidden());
        verify(store, times(1)).dependencies(SCHEDULE);
        verifyNoMoreInteractions(store, schedules);
    }

    @Test
    void operatorReplacesTheWholeDependencySetAndBackfillsAnExplicitRange() throws Exception {
        when(store.replaceDependencies(eq(7L), eq(SCHEDULE), eq(Collections.singletonList(UPSTREAM))))
                .thenReturn(dependencies());
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies")).content(upstreamBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.upstream[0]").value(UPSTREAM));
        verify(store).replaceDependencies(7L, SCHEDULE, Collections.singletonList(UPSTREAM));

        when(store.replaceDependencies(7L, SCHEDULE, Collections.emptyList())).thenReturn(dependencies());
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies")).content("{}"))
                .andExpect(status().isOk());
        verify(store).replaceDependencies(7L, SCHEDULE, Collections.emptyList());

        when(schedules.backfill(7L, SCHEDULE, "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"))
                .thenReturn(backfillResult());
        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/backfill")).content(rangeBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.considered").value(1))
                .andExpect(jsonPath("$.data.created").value(1))
                .andExpect(jsonPath("$.data.existing").value(0));
        verify(schedules).backfill(7L, SCHEDULE, "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z");
    }

    @Test
    void slotDecisionsNeedAnOperatorAndTheExactImpactVersion() throws Exception {
        String url = "/etl/schedules/" + SCHEDULE + "/dependencies";
        String version = "0123456789012345678901234567890123456789012";
        String body = "{\"upstreamScheduleIds\":[],\"existingSlotAction\":\"RELEASE\",\"expectedVersion\":\"" + version + "\"}";
        http.perform(put(url).requestAttr("role", "VIEWER").requestAttr("userId", 7L)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        for (String invalid : Arrays.asList(body.replace("RELEASE", "FORCE"), body.replace(version, ""),
                body.replace("\"upstreamScheduleIds\":[],", ""), "{\"upstreamScheduleIds\":[],\"existingSlotAction\":\"CANCEL\"}")) {
            http.perform(operator(put(url)).content(invalid)).andExpect(status().isUnprocessableEntity());
        }
        verifyNoInteractions(store);
        Map<String, Object> view = dependencies();
        view.put("decision", Collections.singletonMap("released", 2));
        when(store.replaceDependencies(7L, SCHEDULE, Collections.emptyList(), "RELEASE", version))
                .thenReturn(view).thenThrow(new EtlFlowException("ETL_SCHEDULE_DEPENDENCY_STALE", 409));
        http.perform(operator(put(url)).content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision.released").value(2));
        http.perform(operator(put(url)).content(body)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_DEPENDENCY_STALE"));
    }

    @Test
    void dependencyAndBackfillBodiesAndErrorsStayTyped() throws Exception {
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies"))
                        .content("{\"upstreamScheduleIds\":[],\"force\":true}"))
                .andExpect(status().isUnprocessableEntity());
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies"))
                        .content("{\"upstreamScheduleIds\":\"not-an-array\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_INVALID"));
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies"))
                        .content("{\"upstreamScheduleIds\":[7]}"))
                .andExpect(status().isUnprocessableEntity());
        StringBuilder tooMany = new StringBuilder("{\"upstreamScheduleIds\":[");
        for (int index = 0; index < 33; index++) {
            if (index > 0) { tooMany.append(','); }
            tooMany.append('"').append(String.format("30000000-0000-0000-0000-%012d", index)).append('"');
        }
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies"))
                        .content(tooMany.append("]}").toString()))
                .andExpect(status().isUnprocessableEntity());

        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/backfill"))
                        .content("{\"from\":1,\"to\":\"2026-11-02T00:00:00Z\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_BACKFILL_INVALID"));
        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/backfill"))
                        .content("{\"to\":\"2026-11-02T00:00:00Z\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_BACKFILL_INVALID"));
        http.perform(post("/etl/schedules/" + SCHEDULE + "/backfill").requestAttr("role", "DBA")
                        .contentType(MediaType.APPLICATION_JSON).content(rangeBody()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(store, schedules);

        doThrow(new EtlFlowException("ETL_SCHEDULE_BACKFILL_INVALID", 422))
                .when(schedules).backfill(7L, SCHEDULE, "2026-11-01T00:00:00", "2026-11-02T00:00:00Z");
        http.perform(operator(post("/etl/schedules/" + SCHEDULE + "/backfill"))
                        .content("{\"from\":\"2026-11-01T00:00:00\",\"to\":\"2026-11-02T00:00:00Z\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_BACKFILL_INVALID"));

        doThrow(new EtlFlowException("ETL_SCHEDULE_DEPENDENCY_CYCLE", 422))
                .when(store).replaceDependencies(7L, SCHEDULE, Collections.emptyList());
        http.perform(operator(put("/etl/schedules/" + SCHEDULE + "/dependencies")).content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.messageKey").value("etl.error.ETL_SCHEDULE_DEPENDENCY_CYCLE"));
    }

    private static String upstreamBody() {
        return "{\"upstreamScheduleIds\":[\"" + UPSTREAM + "\"]}";
    }

    private static String rangeBody() {
        return "{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-11-02T00:00:00Z\"}";
    }

    private static Map<String, Object> dependencies() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scheduleId", SCHEDULE);
        result.put("upstream", Collections.singletonList(UPSTREAM));
        result.put("downstream", Collections.emptyList());
        return result;
    }

    private static Map<String, Object> backfillResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scheduleId", SCHEDULE);
        result.put("considered", 1);
        result.put("created", 1);
        result.put("existing", 0);
        result.put("skippedGap", 0);
        result.put("slots", Collections.emptyList());
        return result;
    }

    private static MockHttpServletRequestBuilder operator(MockHttpServletRequestBuilder request) {
        return request.requestAttr("role", "DBA").requestAttr("userId", 7L).contentType(MediaType.APPLICATION_JSON);
    }

    private static String body() {
        return "{\"name\":\"s\",\"flowId\":\"" + FLOW + "\",\"versionId\":\"" + VERSION
                + "\",\"cronExpr\":\"0 0 2 * * *\",\"timezone\":\"UTC\"}";
    }

    private static Map<String, Object> page() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("page", 1);
        result.put("pageSize", 20);
        result.put("total", 0);
        result.put("records", java.util.Collections.emptyList());
        return result;
    }

    private static Map<String, Object> schedule() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", SCHEDULE);
        result.put("enabled", true);
        return result;
    }
}
