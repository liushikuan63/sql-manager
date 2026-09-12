package com.sqlmanager.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PublicEndpointPathsTest {

    @Test
    void permitsOnlyExactEndpointsAndSegmentBoundedDocumentationPrefixes() {
        assertTrue(PublicEndpointPaths.isPublicPath("/auth/login"));
        assertTrue(PublicEndpointPaths.isPublicPath("/health/"));
        assertTrue(PublicEndpointPaths.isPublicPath("/health/ready"));
        assertTrue(PublicEndpointPaths.isPublicPath("/swagger-resources/configuration/ui"));
        assertTrue(PublicEndpointPaths.isPublicPath("/webjars/springfox-swagger-ui/swagger-ui.css"));

        assertFalse(PublicEndpointPaths.isPublicPath("/orders/auth/login-copy"));
        assertFalse(PublicEndpointPaths.isPublicPath("/healthcheck"));
        // 就绪探针只公开精确路径，不放开整个 /health 前缀
        assertFalse(PublicEndpointPaths.isPublicPath("/health/ready/extra"));
        assertFalse(PublicEndpointPaths.isPublicPath("/health/detail"));
        assertFalse(PublicEndpointPaths.isPublicPath("/swagger-resources-copy/index.html"));
        assertFalse(PublicEndpointPaths.isPublicPath("/private/doc.html"));
    }

    @Test
    void usesMvcLookupPathInsteadOfTheDeploymentPrefix() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/sql-manager/api/auth/login");
        request.setContextPath("/sql-manager");
        request.setServletPath("/api");
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, "/auth/login");

        assertTrue(PublicEndpointPaths.isPublic(request));

        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, "/auth/login-copy");
        assertFalse(PublicEndpointPaths.isPublic(request));
    }
}
