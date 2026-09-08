package com.sqlmanager.config;

import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Enforces role authorization after JWT authentication.
 *
 * <p>Read-only endpoints are available to authenticated VIEWER users by default.
 * Any mutating endpoint requires DBA or ADMIN unless it explicitly declares a
 * narrower {@link RequireRoles} policy.
 */
@Component
public class RoleAuthorizationInterceptor implements HandlerInterceptor {

    private static final Set<String> WRITE_METHODS = new HashSet<>(
            Arrays.asList("POST", "PUT", "PATCH", "DELETE"));
    private static final Set<String> KNOWN_ROLES = new HashSet<>(
            Arrays.asList("ADMIN", "DBA", "VIEWER"));
    private static final Set<String> OPERATORS = new HashSet<>(
            Arrays.asList("ADMIN", "DBA"));

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod()) || PublicEndpointPaths.isPublic(request)
                || !(handler instanceof HandlerMethod)) {
            return true;
        }

        Object roleAttribute = request.getAttribute("role");
        String role = roleAttribute instanceof String ? (String) roleAttribute : null;
        if (!KNOWN_ROLES.contains(role)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":401,\"message\":\"未登录或Token缺少有效角色声明\",\"data\":null}");
            return false;
        }
        HandlerMethod handlerMethod = (HandlerMethod) handler;
        RequireRoles policy = handlerMethod.getMethodAnnotation(RequireRoles.class);
        if (policy == null) {
            policy = AnnotationUtils.findAnnotation(handlerMethod.getBeanType(), RequireRoles.class);
        }

        boolean allowed;
        if (policy != null) {
            allowed = Arrays.asList(policy.value()).contains(role);
        } else {
            allowed = !WRITE_METHODS.contains(request.getMethod()) || OPERATORS.contains(role);
        }
        if (allowed) {
            return true;
        }

        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":403,\"message\":\"当前角色无权执行此操作\",\"data\":null}");
        return false;
    }

}
