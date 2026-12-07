package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * WebSocket 握手鉴权拦截器（v3.21）
 *
 * 鉴权方式：前端先经 REST JWT 鉴权换取一次性短期票据，再将票据放到握手 query 参数。
 * - 合法：将 userId/username/role/JWT 到期时间写入 session attributes，供 WsEventEndpoint 读取；
 * - 非法：返回 false 拒绝握手（HTTP 401），不建立连接。
 *
 * 安全设计：
 * - 浏览器原生 WebSocket 无法携带 Authorization 头；URL 中只出现随机一次性票据，
 *   不是可重放的 JWT，即使被代理日志记录也会在成功握手后立即失效；
 * - 已建立连接不会超过签发票据所对应 JWT 的到期时间；端点定期关闭过期会话，
 *   使失效凭据不能继续接收任务事件。
 */
@Slf4j
@Component
public class WsAuthHandshakeInterceptor implements HandshakeInterceptor {

    /** query 参数名：携带一次性握手票据 */
    public static final String TICKET_PARAM = "ticket";

    /** session attribute：userId */
    public static final String ATTR_USER_ID = "wsUserId";

    /** session attribute：username */
    public static final String ATTR_USERNAME = "wsUsername";

    /** session attribute：role */
    public static final String ATTR_ROLE = "wsRole";

    /** session attribute：JWT 到期时间戳（毫秒） */
    public static final String ATTR_TOKEN_EXPIRES_AT = "wsTokenExpiresAt";

    @Autowired
    private WebSocketTicketService webSocketTicketService;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String query = request.getURI().getQuery();
        String ticketValue = null;
        if (query != null) {
            for (String pair : query.split("&")) {
                int idx = pair.indexOf('=');
                if (idx > 0 && pair.substring(0, idx).equals(TICKET_PARAM)) {
                    ticketValue = pair.substring(idx + 1);
                    break;
                }
            }
        }
        WebSocketTicketService.Ticket ticket = webSocketTicketService.consume(ticketValue);
        if (ticket == null) {
            log.warn("WebSocket 握手拒绝：缺少、过期或已使用的握手票据");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(ATTR_USER_ID, ticket.getUserId());
        attributes.put(ATTR_USERNAME, ticket.getUsername());
        attributes.put(ATTR_ROLE, ticket.getRole());
        attributes.put(ATTR_TOKEN_EXPIRES_AT, ticket.getSessionExpiresAtMillis());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 无需额外处理
    }
}
