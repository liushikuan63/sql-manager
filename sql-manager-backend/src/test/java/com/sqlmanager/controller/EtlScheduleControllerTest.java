package com.sqlmanager.controller;

import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlScheduleService;
import com.sqlmanager.service.etl.EtlScheduleStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EtlScheduleControllerTest {
    private static final String FLOW = "10000000-0000-0000-0000-000000000001";
    private static final String VERSION = "20000000-0000-0000-0000-000000000001";
    private static final String SCHEDULE = "30000000-0000-0000-0000-000000000001";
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
                isNull(), eq(60L), eq(10), isNull(), eq(true))).thenReturn(schedule());
        http.perform(operator(post("/etl/schedules")).content(body()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(SCHEDULE))
                .andExpect(jsonPath("$.data.enabled").value(true));
        verify(store).create(7L, "s", FLOW, VERSION, "0 0 2 * * *", "UTC", null, null, 60L, 10, null, true);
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
