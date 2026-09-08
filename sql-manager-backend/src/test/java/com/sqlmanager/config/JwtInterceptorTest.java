package com.sqlmanager.config;

import com.sqlmanager.common.util.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerMapping;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtInterceptorTest {

    private static final String SECRET = "jwt-interceptor-raw-utf8-key-2026!!";

    @Test
    void allowsExactPublicLoginButRejectsContainingPathWithoutCredentials() throws Exception {
        JwtInterceptor interceptor = new JwtInterceptor();

        MockHttpServletRequest publicRequest = request("POST", "/auth/login");
        assertTrue(interceptor.preHandle(publicRequest, new MockHttpServletResponse(), new Object()));

        MockHttpServletRequest protectedRequest = request("POST", "/orders/auth/login-copy");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(protectedRequest, response, new Object()));
        assertEquals(401, response.getStatus());
    }

    @Test
    void exposesVerifiedTokenExpirationForDownstreamTicketIssuance() throws Exception {
        JwtUtil jwtUtil = configuredJwtUtil();
        JwtInterceptor interceptor = new JwtInterceptor();
        ReflectionTestUtils.setField(interceptor, "jwtUtil", jwtUtil);
        String token = jwtUtil.generateToken(42L, "operator", "DBA");

        MockHttpServletRequest request = request("GET", "/projects");
        request.addHeader("Authorization", "Bearer " + token);

        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
        assertEquals(Long.valueOf(42L), request.getAttribute("userId"));
        assertEquals("operator", request.getAttribute("username"));
        assertEquals("DBA", request.getAttribute("role"));
        assertEquals(jwtUtil.parseToken(token).getExpiration().getTime(), request.getAttribute("tokenExpiresAt"));
    }

    private MockHttpServletRequest request(String method, String lookupPath) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/sql-manager/api" + lookupPath);
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, lookupPath);
        return request;
    }

    private JwtUtil configuredJwtUtil() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", SECRET);
        ReflectionTestUtils.setField(jwtUtil, "expiration", 60_000L);
        jwtUtil.validateConfiguration();
        return jwtUtil;
    }
}
