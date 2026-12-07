package com.sqlmanager.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Autowired(required = false)
    private I18nMessageService messages;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod()) || PublicEndpointPaths.isPublic(request)
                || !(handler instanceof HandlerMethod)) {
            return true;
        }

        Object roleAttribute = request.getAttribute("role");
        String role = roleAttribute instanceof String ? (String) roleAttribute : null;
        if (!KNOWN_ROLES.contains(role)) {
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "auth.token.roleMissing",
                    "未登录或 Token 缺少有效角色声明");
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

        return reject(response, HttpServletResponse.SC_FORBIDDEN, "auth.role.forbidden", "当前角色无权执行此操作");
    }

    private boolean reject(HttpServletResponse response, int status, String key, String fallback) throws Exception {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        String message = messages == null ? fallback : messages.get(key, fallback);
        response.getWriter().write(objectMapper.writeValueAsString(Result.localizedFail(status, message, key)));
        return false;
    }

}
