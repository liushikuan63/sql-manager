package com.sqlmanager.controller;

import cn.hutool.crypto.digest.BCrypt;
import com.sqlmanager.common.exception.GlobalExceptionHandler;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.LoginAttemptLimiter;
import com.sqlmanager.common.util.JwtUtil;
import com.sqlmanager.config.WebSocketTicketService;
import com.sqlmanager.controller.dto.LoginRequest;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthControllerTest {

    @Test
    void rejectsUnknownDisabledAndWrongCredentialsWithTheSameResponse() {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        SysUser disabled = user("disabled", "correct-password", 0, "ADMIN");
        SysUser active = user("active", "correct-password", 1, "ADMIN");
        when(userMapper.selectOne(any())).thenReturn(null, disabled, active);
        AuthController controller = controller(userMapper, jwtUtil, new LoginAttemptLimiter(10, 60, 100));

        Result<?> unknown = controller.login(loginRequest("unknown", "wrong-password"), request("192.0.2.1"));
        Result<?> disabledResult = controller.login(loginRequest("disabled", "correct-password"), request("192.0.2.2"));
        Result<?> wrongPassword = controller.login(loginRequest("active", "wrong-password"), request("192.0.2.3"));

        assertLoginFailure(unknown);
        assertLoginFailure(disabledResult);
        assertLoginFailure(wrongPassword);
        verify(jwtUtil, never()).generateToken(any(), any(), any());
    }

    @Test
    void blocksRepeatedLoginBeforeASecondPasswordCheck() {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        when(userMapper.selectOne(any())).thenReturn(null);
        AuthController controller = controller(userMapper, jwtUtil, new LoginAttemptLimiter(1, 60, 100));

        Result<?> first = controller.login(loginRequest("operator", "wrong-password"), request("192.0.2.9"));
        Result<?> second = controller.login(loginRequest("operator", "wrong-password"), request("192.0.2.9"));

        assertLoginFailure(first);
        assertEquals(429, second.getCode());
        verify(userMapper).selectOne(any());
    }

    @Test
    void rejectsOversizedPayloadBeforeQueryingUsers() throws Exception {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        AuthController controller = controller(userMapper, mock(JwtUtil.class), new LoginAttemptLimiter(10, 60, 100));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        String longUsername = repeat('a', 65);

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + longUsername + "\",\"password\":\"secret\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        verifyNoInteractions(userMapper);
    }

    @Test
    void rejectsPasswordBeyondTheBcryptUtf8ByteLimitBeforeQueryingUsers() throws Exception {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        AuthController controller = controller(userMapper, mock(JwtUtil.class), new LoginAttemptLimiter(10, 60, 100));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"operator\",\"password\":\"" + repeat("\u5bc6", 25) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        verifyNoInteractions(userMapper);
    }

    @Test
    void issuesNoStoreWebSocketTicketBoundToJwtExpiry() {
        AuthController controller = controller(mock(SysUserMapper.class), mock(JwtUtil.class),
                new LoginAttemptLimiter(10, 60, 100));
        WebSocketTicketService tickets = mock(WebSocketTicketService.class);
        ReflectionTestUtils.setField(controller, "webSocketTicketService", tickets);
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(tickets.issue(42L, "operator", "DBA", 12_345L)).thenReturn("opaque-ticket");

        Result<java.util.Map<String, String>> result = controller.createWebSocketTicket(
                42L, "operator", "DBA", 12_345L, response);

        assertEquals(0, result.getCode());
        assertEquals("opaque-ticket", result.getData().get("ticket"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals("no-cache", response.getHeader("Pragma"));
        verify(tickets).issue(42L, "operator", "DBA", 12_345L);
    }

    @Test
    void rejectsTicketRequestWithoutVerifiedTokenExpiry() {
        AuthController controller = controller(mock(SysUserMapper.class), mock(JwtUtil.class),
                new LoginAttemptLimiter(10, 60, 100));
        WebSocketTicketService tickets = mock(WebSocketTicketService.class);
        ReflectionTestUtils.setField(controller, "webSocketTicketService", tickets);

        Result<java.util.Map<String, String>> result = controller.createWebSocketTicket(
                42L, "operator", "DBA", null, new MockHttpServletResponse());

        assertEquals(401, result.getCode());
        verifyNoInteractions(tickets);
    }

    @Test
    void usesContainerResolvedRemoteAddressForLoginRateLimiting() {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        LoginAttemptLimiter limiter = mock(LoginAttemptLimiter.class);
        when(limiter.tryAcquire("198.51.100.7", "operator")).thenReturn(false);
        AuthController controller = controller(userMapper, mock(JwtUtil.class), limiter);
        MockHttpServletRequest request = request("198.51.100.7");
        request.addHeader("X-Forwarded-For", "203.0.113.9");

        Result<?> result = controller.login(loginRequest("operator", "wrong-password"), request);

        assertEquals(429, result.getCode());
        verify(limiter).tryAcquire("198.51.100.7", "operator");
        verifyNoInteractions(userMapper);
    }

    private AuthController controller(SysUserMapper userMapper, JwtUtil jwtUtil, LoginAttemptLimiter limiter) {
        AuthController controller = new AuthController();
        ReflectionTestUtils.setField(controller, "userMapper", userMapper);
        ReflectionTestUtils.setField(controller, "jwtUtil", jwtUtil);
        ReflectionTestUtils.setField(controller, "loginAttemptLimiter", limiter);
        return controller;
    }

    private LoginRequest loginRequest(String username, String password) {
        LoginRequest request = new LoginRequest();
        request.setUsername(username);
        request.setPassword(password);
        return request;
    }

    private MockHttpServletRequest request(String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/login");
        request.setRemoteAddr(remoteAddress);
        return request;
    }

    private SysUser user(String username, String password, int status, String role) {
        SysUser user = new SysUser();
        user.setId(1L);
        user.setUsername(username);
        user.setPassword(BCrypt.hashpw(password, BCrypt.gensalt()));
        user.setStatus(status);
        user.setRole(role);
        return user;
    }

    private void assertLoginFailure(Result<?> result) {
        assertEquals(401, result.getCode());
        assertEquals("用户名或密码错误", result.getMessage());
    }

    private String repeat(char character, int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            builder.append(character);
        }
        return builder.toString();
    }

    private String repeat(String text, int count) {
        StringBuilder builder = new StringBuilder(text.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(text);
        }
        return builder.toString();
    }
}
