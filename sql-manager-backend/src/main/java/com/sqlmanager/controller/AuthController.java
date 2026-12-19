package com.sqlmanager.controller;

import com.sqlmanager.common.security.LoginAttemptLimiter;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JwtUtil;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.WebSocketTicketService;
import com.sqlmanager.controller.dto.LoginRequest;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.validation.Valid;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import java.util.HashMap;
import java.util.Map;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 认证控制器 - 登录/登出
 */
@Slf4j
@RestController
@RequestMapping("/auth")
@Api(tags = "认证管理")
public class AuthController {

    private static final Set<String> VALID_ROLES = new HashSet<>(
            Arrays.asList("ADMIN", "DBA", "VIEWER"));
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    @Autowired
    private SysUserMapper userMapper;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private LoginAttemptLimiter loginAttemptLimiter;

    @Autowired
    private WebSocketTicketService webSocketTicketService;

    @Autowired(required = false)
    private I18nMessageService messages;

    @Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @ApiOperation("用户登录")
    @PostMapping("/login")
    public Result<Map<String, Object>> login(@Valid @RequestBody LoginRequest loginReq,
                                              HttpServletRequest request) {
        String username = loginReq.getUsername().trim();
        String password = loginReq.getPassword();
        if (!loginAttemptLimiter.tryAcquire(request == null ? null : request.getRemoteAddr(), username)) {
            return failure(429, "auth.login.rateLimited", "登录尝试过于频繁，请稍后再试");
        }

        SysUser user = userMapper.selectOne(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        boolean passwordMatches = verifyPassword(password, user == null ? DUMMY_PASSWORD_HASH : user.getPassword());
        if (user == null || !passwordMatches || !Integer.valueOf(1).equals(user.getStatus())
                || !VALID_ROLES.contains(user.getRole())) {
            if (user != null && !VALID_ROLES.contains(user.getRole())) {
                log.error("拒绝角色配置无效的账号登录: userId={}, username={}", user.getId(), user.getUsername());
            }
            return loginFailed();
        }

        int tokenVersion = readTokenVersion(user.getId());
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole(), tokenVersion);
        Map<String, Object> data = new HashMap<>();
        data.put("token", token);
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("realName", user.getRealName());
        data.put("role", user.getRole());
        return Result.localizedSuccess(data, text("result.success", "操作成功"), "result.success");
    }

    private boolean verifyPassword(String password, String storedHash) {
        if (storedHash == null || storedHash.trim().isEmpty()) {
            BCrypt.checkpw(password, DUMMY_PASSWORD_HASH);
            return false;
        }
        try {
            return BCrypt.checkpw(password, storedHash);
        } catch (RuntimeException e) {
            // Preserve the expensive BCrypt path even if an existing row is malformed.
            BCrypt.checkpw(password, DUMMY_PASSWORD_HASH);
            return false;
        }
    }

    private int readTokenVersion(Long userId) {
        if (jdbcTemplate == null || userId == null) {
            return 0;
        }
        try {
            Integer v = jdbcTemplate.queryForObject(
                    "SELECT token_version FROM t_sys_user WHERE id = ?", Integer.class, userId);
            return v == null ? 0 : v.intValue();
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Result<Map<String, Object>> loginFailed() {
        return failure(401, "auth.login.invalid", "用户名或密码错误");
    }

    @ApiOperation("获取当前用户信息")
    @GetMapping("/userinfo")
    public Result<Map<String, Object>> getUserInfo(@RequestAttribute("userId") Long userId,
                                                  @RequestAttribute("role") String tokenRole) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            return failure(404, "auth.user.notFound", "用户不存在");
        }
        // A still-valid token must not restore a disabled or malformed operating identity.
        if (!Integer.valueOf(1).equals(user.getStatus()) || !VALID_ROLES.contains(user.getRole())) {
            return failure(401, "auth.user.unavailable", "账号不可用，请重新登录");
        }
        if (tokenRole != null && !tokenRole.equals(user.getRole())) {
            return failure(401, "auth.user.changed", "账号角色已变化，请重新登录");
        }
        Map<String, Object> data = new HashMap<>();
        data.put("userId", user.getId());
        data.put("username", user.getUsername());
        data.put("realName", user.getRealName());
        data.put("role", user.getRole());
        return Result.success(data);
    }

    /** Internal compatibility entry for callers without an HTTP token context. */
    public Result<Map<String, Object>> getUserInfo(Long userId) {
        return getUserInfo(userId, null);
    }

    @ApiOperation("创建一次性 WebSocket 握手票据")
    @PostMapping("/ws-ticket")
    @RequireRoles({"ADMIN", "DBA", "VIEWER"})
    public Result<Map<String, String>> createWebSocketTicket(
            @RequestAttribute("userId") Long userId,
            @RequestAttribute("username") String username,
            @RequestAttribute("role") String role,
            @RequestAttribute("tokenExpiresAt") Long tokenExpiresAt,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        if (tokenExpiresAt == null) {
            return failure(401, "auth.expired", "登录已过期，请重新登录");
        }
        Map<String, String> data = new HashMap<>();
        try {
            data.put("ticket", webSocketTicketService.issue(userId, username, role, tokenExpiresAt));
        } catch (WebSocketTicketService.TicketCapacityExceededException e) {
            return failure(429, "auth.ws.capacity", "实时连接请求过多，请稍后重试");
        } catch (IllegalArgumentException e) {
            return failure(401, "auth.expired", "登录已过期，请重新登录");
        }
        return Result.localizedSuccess(data, text("result.success", "操作成功"), "result.success");
    }

    private <T> Result<T> failure(int code, String key, String fallback) {
        return Result.localizedFail(code, text(key, fallback), key);
    }

    private String text(String key, String fallback) {
        return messages == null ? fallback : messages.get(key, fallback);
    }
}
