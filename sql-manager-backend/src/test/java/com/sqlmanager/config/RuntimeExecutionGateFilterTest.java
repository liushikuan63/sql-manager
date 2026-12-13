package com.sqlmanager.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.servlet.FilterChain;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeExecutionGateFilterTest {
    @Test
    void closedGateRejectsAllRunCloneResetAndUnknownRoutesWithRealHttp503Shape() throws Exception {
        RuntimeExecutionGate gate = new RuntimeExecutionGate(5000);
        RuntimeExecutionGateFilter filter = new RuntimeExecutionGateFilter(gate, new ObjectMapper(), "/api");
        for (String path : new String[]{"/tasks/1/action", "/tasks/1/reset", "/projects/1/clone", "/tasks/execute-all", "/not-a-route", "/health/extra"}) {
            FilterChain chain = mock(FilterChain.class);
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request("/api" + path), response, chain);
            assertEquals(503, response.getStatus());
            assertEquals(503, new ObjectMapper().readTree(response.getContentAsByteArray()).get("code").asInt());
            verifyNoInteractions(chain);
        }
    }

    @Test
    void onlyExactHealthRoutesSurviveOwnershipLoss() throws Exception {
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        gate.failClosed("TEST_LOST_LOCK");
        RuntimeExecutionGateFilter filter = new RuntimeExecutionGateFilter(gate, new ObjectMapper(), "/api");
        for (String path : new String[]{"/api/health", "/api/health/ready"}) {
            FilterChain chain = mock(FilterChain.class);
            MockHttpServletRequest request = request(path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, chain);
            verify(chain).doFilter(request, response);
        }
    }

    @Test
    void readyGateLeavesUnknownRoutesToNormalRoutingInsteadOfPretendingTheyExist() throws Exception {
        RuntimeExecutionGateFilter filter = new RuntimeExecutionGateFilter(TestExecutionGate.ready(), new ObjectMapper(), "/api");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletRequest request = request("/api/not-a-route");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
    }

    private static MockHttpServletRequest request(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/control" + path);
        request.setContextPath("/control"); request.setServletPath("/api");
        return request;
    }
}
