package com.sqlmanager.config;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WsEventEndpointTest {

    @Test
    void rejectsConnectionAbovePerUserLimitAndReleasesSlotAfterClose() throws Exception {
        WsEventEndpoint endpoint = endpointWithLimits(3, 1);
        WebSocketSession first = session("first", 7L);
        WebSocketSession rejected = session("rejected", 7L);

        endpoint.afterConnectionEstablished(first);
        endpoint.afterConnectionEstablished(rejected);

        assertEquals(1, endpoint.onlineCount());
        ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
        verify(rejected).close(closeStatus.capture());
        assertEquals(CloseStatus.POLICY_VIOLATION.getCode(), closeStatus.getValue().getCode());

        endpoint.afterConnectionClosed(first, CloseStatus.NORMAL);
        WebSocketSession replacement = session("replacement", 7L);
        endpoint.afterConnectionEstablished(replacement);

        assertEquals(1, endpoint.onlineCount());
        verify(replacement, never()).close(any(CloseStatus.class));
    }

    @Test
    void rejectsConnectionAboveGlobalLimit() throws Exception {
        WsEventEndpoint endpoint = endpointWithLimits(1, 1);
        WebSocketSession first = session("first", 7L);
        WebSocketSession rejected = session("rejected", 8L);

        endpoint.afterConnectionEstablished(first);
        endpoint.afterConnectionEstablished(rejected);

        assertEquals(1, endpoint.onlineCount());
        verify(rejected).close(any(CloseStatus.class));
    }

    @Test
    void reaperClosesSessionWhenItsJwtExpires() throws Exception {
        WsEventEndpoint endpoint = endpointWithLimits(2, 1);
        WebSocketSession session = session("expired", 7L, System.currentTimeMillis() + 60_000L);

        endpoint.afterConnectionEstablished(session);
        endpoint.closeExpiredSessions(Long.MAX_VALUE);

        assertEquals(0, endpoint.onlineCount());
        ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
        verify(session).close(closeStatus.capture());
        assertEquals(CloseStatus.POLICY_VIOLATION.getCode(), closeStatus.getValue().getCode());
    }

    private WsEventEndpoint endpointWithLimits(int total, int perUser) {
        WsEventEndpoint endpoint = new WsEventEndpoint();
        ReflectionTestUtils.setField(endpoint, "maxSessions", total);
        ReflectionTestUtils.setField(endpoint, "maxSessionsPerUser", perUser);
        ReflectionTestUtils.setField(endpoint, "sessionReaperIntervalMillis", 1_000L);
        endpoint.validateSessionLimits();
        return endpoint;
    }

    private WebSocketSession session(String id, long userId) {
        return session(id, userId, Long.MAX_VALUE);
    }

    private WebSocketSession session(String id, long userId, long expiresAtMillis) {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(WsAuthHandshakeInterceptor.ATTR_USER_ID, userId);
        attributes.put(WsAuthHandshakeInterceptor.ATTR_USERNAME, "operator");
        attributes.put(WsAuthHandshakeInterceptor.ATTR_TOKEN_EXPIRES_AT, expiresAtMillis);
        when(session.getId()).thenReturn(id);
        when(session.getAttributes()).thenReturn(attributes);
        return session;
    }
}
