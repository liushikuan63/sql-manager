package com.sqlmanager.config;

import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UrlPathHelper;

import javax.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Canonical public HTTP endpoint rules shared by MVC registration and both
 * authentication interceptors. Path checks are exact or segment-boundary
 * prefix matches; a substring such as {@code /orders/auth/login-copy} must
 * never become public.
 */
public final class PublicEndpointPaths {

    private static final UrlPathHelper PATH_HELPER = new UrlPathHelper();

    private static final Set<String> EXACT_PUBLIC_PATHS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("/", "/auth/login", "/health", "/health/ready",
                    "/doc.html", "/swagger-ui.html", "/swagger-ui")));

    private static final String[] PUBLIC_PREFIXES = {
            "/swagger-resources", "/swagger-ui", "/v2/api-docs", "/webjars", "/h2-console"
    };

    private static final String[] MVC_EXCLUSION_PATTERNS = {
            "/",
            "/auth/login",
            "/health",
            "/health/ready",
            "/doc.html",
            "/swagger-ui.html",
            "/swagger-resources/**",
            "/swagger-ui/**",
            "/v2/api-docs/**",
            "/webjars/**",
            "/h2-console/**"
    };

    private PublicEndpointPaths() {
    }

    public static boolean isPublic(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        return isPublicPath(lookupPath(request));
    }

    public static String lookupPath(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        Object mappedPath = request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        String path = mappedPath instanceof String
                ? (String) mappedPath
                : PATH_HELPER.getLookupPathForRequest(request);
        return normalize(path);
    }

    public static String[] mvcExclusionPatterns() {
        return Arrays.copyOf(MVC_EXCLUSION_PATTERNS, MVC_EXCLUSION_PATTERNS.length);
    }

    static boolean isPublicPath(String rawPath) {
        String path = normalize(rawPath);
        if (EXACT_PUBLIC_PATHS.contains(path)) {
            return true;
        }
        for (String prefix : PUBLIC_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "";
        }
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }
}
