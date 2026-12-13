package com.sqlmanager.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JwtUtil;
import io.jsonwebtoken.Claims;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * JWT 鉴权拦截器
 * - 放行登录接口、H2控制台、Swagger文档
 * - 其他接口校验 Authorization 头中的 Bearer Token
 */
@Slf4j
@Component
public class JwtInterceptor implements HandlerInterceptor {

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired(required = false)
    private I18nMessageService messages;

    @Autowired(required = false)
    private WebSocketTicketService webSocketTicketService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // OPTIONS 预检请求直接放行
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        if (PublicEndpointPaths.isPublic(request)) {
            return true;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            if (authenticateSseTicket(request)) {
                return true;
            }
            return reject(response, "auth.token.missing", "未登录或 Token 已过期");
        }

        String token = authHeader.substring(7);
        if (!jwtUtil.validateToken(token)) {
            return reject(response, "auth.token.invalid", "Token 无效或已过期");
        }

        try {
            Claims claims = jwtUtil.parseToken(token);
            Object rawUserId = claims.get("userId");
            if (!(rawUserId instanceof Number) || claims.getExpiration() == null) {
                return reject(response, "auth.token.invalid", "Token 无效或已过期");
            }
            request.setAttribute("userId", ((Number) rawUserId).longValue());
            request.setAttribute("username", claims.getSubject());
            request.setAttribute("role", claims.get("role", String.class));
            request.setAttribute("tokenExpiresAt", claims.getExpiration().getTime());
            return true;
        } catch (Exception e) {
            return reject(response, "auth.token.invalid", "Token 无效或已过期");
        }
    }

    private static final java.util.regex.Pattern SSE_RUN_LOGS_PATH =
            java.util.regex.Pattern.compile("^/observability/runs/[^/]+/logs/stream$");

    private boolean authenticateSseTicket(HttpServletRequest request) {
        if (webSocketTicketService == null || !"GET".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        String path = PublicEndpointPaths.lookupPath(request);
        if (!SSE_RUN_LOGS_PATH.matcher(path).matches()) {
            return false;
        }
        String ticketValue = request.getParameter("ticket");
        WebSocketTicketService.Ticket ticket = webSocketTicketService.consume(ticketValue);
        if (ticket == null) {
            return false;
        }
        request.setAttribute("userId", ticket.getUserId());
        request.setAttribute("username", ticket.getUsername());
        request.setAttribute("role", ticket.getRole());
        request.setAttribute("tokenExpiresAt", ticket.getSessionExpiresAtMillis());
        return true;
    }

    private boolean reject(HttpServletResponse response, String key, String fallback) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        String message = messages == null ? fallback : messages.get(key, fallback);
        response.getWriter().write(objectMapper.writeValueAsString(Result.localizedFail(401, message, key)));
        return false;
    }
}
