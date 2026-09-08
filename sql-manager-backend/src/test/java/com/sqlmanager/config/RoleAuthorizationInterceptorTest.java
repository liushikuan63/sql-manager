package com.sqlmanager.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoleAuthorizationInterceptorTest {

    private final RoleAuthorizationInterceptor interceptor = new RoleAuthorizationInterceptor();
    private final Endpoint endpoint = new Endpoint();

    @Test
    void allowsViewerToReadButNotMutate() throws Exception {
        MockHttpServletRequest readRequest = request("GET", "VIEWER");
        MockHttpServletRequest writeRequest = request("POST", "VIEWER");

        assertTrue(interceptor.preHandle(readRequest, new MockHttpServletResponse(), handler("read")));
        assertFalse(interceptor.preHandle(writeRequest, new MockHttpServletResponse(), handler("write")));
    }

    @Test
    void allowsOperatorsToMutateAndHonorsNarrowerAnnotations() throws Exception {
        assertTrue(interceptor.preHandle(request("POST", "DBA"), new MockHttpServletResponse(), handler("write")));
        assertFalse(interceptor.preHandle(request("GET", "DBA"), new MockHttpServletResponse(), handler("adminOnly")));
        assertTrue(interceptor.preHandle(request("GET", "ADMIN"), new MockHttpServletResponse(), handler("adminOnly")));
    }

    @Test
    void permitsExplicitlyPublicEndpointAfterJwtWhitelist() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health");
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), handler("read")));
    }

    @Test
    void rejectsMissingEmptyAndUnknownRolesOnProtectedEndpoints() throws Exception {
        assertUnauthorized(new MockHttpServletRequest("GET", "/api/test"));
        assertUnauthorized(request("GET", ""));
        assertUnauthorized(request("GET", "GUEST"));
    }

    @Test
    void rejectsPathsThatOnlyContainAPublicEndpointName() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/sql-manager/api/private/auth/login-copy");
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, "/private/auth/login-copy");

        assertUnauthorized(request);
    }

    @Test
    void permitsCorsPreflightWithoutARole() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/projects");

        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), handler("write")));
    }

    private void assertUnauthorized(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, handler("read")));
        assertEquals(401, response.getStatus());
    }

    private MockHttpServletRequest request(String method, String role) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/test");
        request.setAttribute("role", role);
        return request;
    }

    private HandlerMethod handler(String methodName) throws Exception {
        return new HandlerMethod(endpoint, Endpoint.class.getMethod(methodName));
    }

    static class Endpoint {
        public void read() {
        }

        public void write() {
        }

        @RequireRoles("ADMIN")
        public void adminOnly() {
        }
    }
}
