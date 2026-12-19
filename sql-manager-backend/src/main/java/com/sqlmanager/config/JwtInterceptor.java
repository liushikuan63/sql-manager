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

    @Autowired(required = false)
    private com.sqlmanager.mapper.SysUserMapper userMapper;

    @Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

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
            long userId = ((Number) rawUserId).longValue();
            String tokenRole = claims.get("role", String.class);
            if (!verifyActiveIdentity(userId, tokenRole, claims.get("tokenVersion"))) {
                return reject(response, "auth.token.revoked", "账号已禁用或凭证已失效，请重新登录");
            }
            request.setAttribute("userId", userId);
            request.setAttribute("username", claims.getSubject());
            request.setAttribute("role", tokenRole);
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
        if (!verifyActiveUserStatusAndRole(ticket.getUserId(), ticket.getRole())) {
            return false;
        }
        request.setAttribute("userId", ticket.getUserId());
        request.setAttribute("username", ticket.getUsername());
        request.setAttribute("role", ticket.getRole());
        request.setAttribute("tokenExpiresAt", ticket.getSessionExpiresAtMillis());
        return true;
    }

    private boolean verifyActiveUserStatusAndRole(long userId, String tokenRole) {
        if (userMapper != null) {
            com.sqlmanager.entity.SysUser user = userMapper.selectById(userId);
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
                return false;
            }
            if (tokenRole != null && user.getRole() != null && !tokenRole.equals(user.getRole())) {
                return false;
            }
        }
        return true;
    }

    private boolean verifyActiveIdentity(long userId, String tokenRole, Object rawTokenVersion) {
        if (!verifyActiveUserStatusAndRole(userId, tokenRole)) {
            return false;
        }
        if (jdbcTemplate != null) {
            try {
                Integer dbVersion = jdbcTemplate.queryForObject(
                        "SELECT token_version FROM t_sys_user WHERE id = ?", Integer.class, userId);
                if (dbVersion != null) {
                    int claimVersion = rawTokenVersion instanceof Number ? ((Number) rawTokenVersion).intValue() : 0;
                    if (dbVersion.intValue() != claimVersion) {
                        return false;
                    }
                }
            } catch (org.springframework.dao.EmptyResultDataAccessException missing) {
                return false;
            } catch (org.springframework.jdbc.BadSqlGrammarException missingColumnInPreV12) {
                // Pre-v12 schemas may not have token_version yet; status/role check above still applies.
            } catch (Exception dbUnavailable) {
                // Fail-closed on unexpected DB errors rather than permitting potentially revoked tokens.
                return false;
            }
        }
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
