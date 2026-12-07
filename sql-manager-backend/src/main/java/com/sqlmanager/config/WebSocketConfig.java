package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * WebSocket 配置（v3.21）
 *
 * 注册事件端点：完整对外地址 = context-path(/sql-manager) + mvc.servlet.path(/api) + /ws
 *            = /sql-manager/api/ws
 *
 * 说明：
 * - spring.mvc.servlet.path 会将 WebSocket 的 HTTP 握手请求一并纳入 DispatcherServlet
 *   前缀，前端/Nginx 连接地址须带 /api 段（与 REST 同 location，Nginx 已有 Upgrade 头可直接复用）；
 * - 来源白名单与 HTTP CORS 共用 APP_ALLOWED_ORIGINS，握手票据鉴权与来源校验缺一不可；
 * - 开发环境前端走 Vite 代理（vite.config.js server.proxy['/sql-manager'] ws:true）。
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    @Autowired
    private WsEventEndpoint wsEventEndpoint;

    @Autowired
    private WsAuthHandshakeInterceptor wsAuthHandshakeInterceptor;

    @Autowired
    private AllowedOrigins allowedOrigins;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(wsEventEndpoint, "/ws")
                .addInterceptors(wsAuthHandshakeInterceptor)
                .setAllowedOrigins(allowedOrigins.values());
    }
}
