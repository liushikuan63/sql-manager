package com.sqlmanager.config;

import com.sqlmanager.common.util.JwtUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * WebSocket 握手鉴权拦截器（v3.21）
 *
 * 鉴权方式：与 REST 一致的 JWT Bearer Token，握手阶段从 query 参数中提取校验。
 * - 合法：将 userId/username/role 写入 session attributes，供 WsEventEndpoint 读取；
 * - 非法：返回 false 拒绝握手（HTTP 401），不建立连接。
 *
 * 安全设计：
 * - 不走 Cookie/自定义 Header（前端 fetch 可配 Header，但 WebSocket API 无法自定义 Header，
 *   浏览器原生 WebSocket 只能携带 URL 与子协议，故用 query 传 token——与 REST 的
 *   Authorization Header 属同一签发体系，有效期与密钥一致）；
 * - 连接建立后不校验（长连接期间 token 过期由心跳 PING 轮询闭环：前端重连时带新 token，
 *   后端对已过期的会话不做主动踢除，避免误杀正在执行的迁移进度推送）。
 */
@Slf4j
@Component
public class WsAuthHandshakeInterceptor implements HandshakeInterceptor {

    /** query 参数名：携带 JWT */
    public static final String TOKEN_PARAM = "token";

    /** session attribute：userId */
    public static final String ATTR_USER_ID = "wsUserId";

    /** session attribute：username */
    public static final String ATTR_USERNAME = "wsUsername";

    /** session attribute：role */
    public static final String ATTR_ROLE = "wsRole";

    @Autowired
    private JwtUtil jwtUtil;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String query = request.getURI().getQuery();
        String token = null;
        if (query != null) {
            for (String pair : query.split("&")) {
                int idx = pair.indexOf('=');
                if (idx > 0 && pair.substring(0, idx).equals(TOKEN_PARAM)) {
                    token = pair.substring(idx + 1);
                    break;
                }
            }
        }
        if (token == null || token.isEmpty() || !jwtUtil.validateToken(token)) {
            log.warn("WebSocket 握手拒绝：缺少或非法 JWT token");
            return false;
        }
        try {
            attributes.put(ATTR_USER_ID, jwtUtil.getUserIdFromToken(token));
            attributes.put(ATTR_USERNAME, jwtUtil.getUsernameFromToken(token));
            attributes.put(ATTR_ROLE, jwtUtil.getRoleFromToken(token));
            return true;
        } catch (Exception e) {
            log.warn("WebSocket 握手解析 token 失败: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 无需额外处理
    }
}
