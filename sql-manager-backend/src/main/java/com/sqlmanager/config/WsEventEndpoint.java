package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 事件端点（v3.21）
 *
 * 职责：
 * 1. 维护已认证客户端会话（鉴权由 WsAuthHandshakeInterceptor 在握手阶段完成）；
 * 2. 响应客户端心跳（文本 PING -> PONG），供前端保活与断线检测；
 * 3. 对外提供 publishEvent(...)：任务状态/进度变化时向所有在线客户端广播 JSON 事件，
 *    TaskController / TaskRecoveryService 在状态机流转点调用。
 *
 * 实现说明：
 * - 会话容器用 ConcurrentHashMap（并发注册/移除/广播）；
 * - sendMessage 按 session 加锁（StandardWebSocketSession 非线程安全）；
 * - 广播失败仅移除该会话并静默关闭，绝不影响迁移主流程（事件推送是尽力而为）；
 * - JSON 手动拼接（项目未在业务侧直接使用 ObjectMapper），lastError 等自由文本经 escapeJson 转义。
 *
 * 事件协议（type 取值）：
 * - CONNECTED：连接建立欢迎（携带在线数）；
 * - TASK_STATUS：任务状态变更（全量字段）；
 * - TASK_PROGRESS：运行中进度（节流发送）。
 */
@Slf4j
@Component
public class WsEventEndpoint extends TextWebSocketHandler {

    public static final String MSG_PING = "PING";
    public static final String MSG_PONG = "PONG";

    /** 事件类型：连接确认 */
    public static final String TYPE_CONNECTED = "CONNECTED";
    /** 事件类型：任务状态变更 */
    public static final String TYPE_TASK_STATUS = "TASK_STATUS";
    /** 事件类型：任务进度 */
    public static final String TYPE_TASK_PROGRESS = "TASK_PROGRESS";

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 在线会话：sessionId -> session */
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        sessions.put(session.getId(), session);
        Object user = session.getAttributes().get(WsAuthHandshakeInterceptor.ATTR_USERNAME);
        log.info("WebSocket 已连接：sessionId={}, user={}, 当前在线={}", session.getId(), user, sessions.size());
        safeSend(session, "{\"type\":\"" + TYPE_CONNECTED + "\",\"online\":" + sessions.size()
                + ",\"time\":\"" + LocalDateTime.now().format(TIME_FMT) + "\"}");
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        log.info("WebSocket 已断开：sessionId={}, closeStatus={}, 当前在线={}", session.getId(), status, sessions.size());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // 心跳：PING -> PONG；其余客户端上行消息忽略（当前为单向推送通道）
        if (MSG_PING.equals(message.getPayload())) {
            safeSend(session, MSG_PONG);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable error) {
        log.warn("WebSocket 传输错误：sessionId={}, {}", session.getId(), error.getMessage());
        sessions.remove(session.getId());
    }

    /**
     * 广播任务状态事件（状态机流转点调用）
     *
     * @param taskId       任务 ID
     * @param projectId    项目 ID
     * @param srcTable     源表名（展示用，可空）
     * @param status       目标状态：1待执行 2运行中 3已完成 4失败 5已暂停 6已取消 7排队中
     * @param migratedRows 已迁移行数（可空）
     * @param totalRows    总行数（可空）
     * @param lastError    最近错误（可空，失败事件携带）
     */
    public void publishTaskStatus(Long taskId, Long projectId, String srcTable, int status,
                                  Long migratedRows, Long totalRows, String lastError) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"type\":\"").append(TYPE_TASK_STATUS)
          .append("\",\"taskId\":").append(taskId)
          .append(",\"projectId\":").append(projectId == null ? 0L : projectId)
          .append(",\"srcTable\":\"").append(escapeJson(srcTable)).append("\"")
          .append(",\"status\":").append(status);
        if (migratedRows != null) {
            sb.append(",\"migratedRows\":").append(migratedRows);
        }
        if (totalRows != null) {
            sb.append(",\"totalRows\":").append(totalRows);
        }
        if (lastError != null && !lastError.isEmpty()) {
            sb.append(",\"lastError\":\"").append(escapeJson(truncate(lastError, 500))).append("\"");
        }
        sb.append(",\"time\":\"").append(LocalDateTime.now().format(TIME_FMT)).append("\"}");
        broadcast(sb.toString());
    }

    /**
     * 广播任务进度事件（运行中断点更新处节流调用）
     */
    public void publishTaskProgress(Long taskId, Long projectId, long migratedRows, long totalRows) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"type\":\"").append(TYPE_TASK_PROGRESS)
          .append("\",\"taskId\":").append(taskId)
          .append(",\"projectId\":").append(projectId == null ? 0L : projectId)
          .append(",\"migratedRows\":").append(migratedRows)
          .append(",\"totalRows\":").append(totalRows);
        if (totalRows > 0) {
            sb.append(",\"progress\":").append(Math.min(100, migratedRows * 100 / totalRows));
        }
        sb.append(",\"time\":\"").append(LocalDateTime.now().format(TIME_FMT)).append("\"}");
        broadcast(sb.toString());
    }

    /** 在线客户端数（供健康观测） */
    public int onlineCount() {
        return sessions.size();
    }

    /** 广播到所有在线会话：单会话失败不影响其余会话与调用方 */
    private void broadcast(String json) {
        if (sessions.isEmpty()) {
            return;
        }
        for (WebSocketSession session : sessions.values()) {
            safeSend(session, json);
        }
    }

    private void safeSend(WebSocketSession session, String payload) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(payload));
                }
            }
        } catch (IOException | IllegalStateException e) {
            log.warn("WebSocket 发送失败，移除会话 {}：{}", session.getId(), e.getMessage());
            sessions.remove(session.getId());
            try {
                session.close();
            } catch (IOException ignore) {
                // 忽略关闭异常
            }
        }
    }

    /** JSON 字符串转义（含控制字符），null 安全 */
    static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** 超长错误信息截断（避免单条事件过大撑爆消息帧） */
    static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...(截断)";
    }
}
