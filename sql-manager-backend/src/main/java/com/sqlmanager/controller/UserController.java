package com.sqlmanager.controller;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * R6-B3 (REQ-06): System user lifecycle management controller.
 */
@RestController
@RequestMapping("/users")
@Api(tags = "用户管理")
@RequireRoles("ADMIN")
public class UserController {

    private static final Set<String> VALID_ROLES = new HashSet<String>(Arrays.asList("ADMIN", "DBA", "VIEWER"));

    private final SysUserMapper userMapper;

    @Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private com.sqlmanager.service.audit.OperationEventService operationEventService;

    @Autowired
    public UserController(SysUserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @ApiOperation("查询系统用户列表")
    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        List<SysUser> users = userMapper.selectList(
                new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getId));
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(users.size());
        for (SysUser u : users) {
            out.add(toSafeView(u));
        }
        return Result.success(out);
    }

    @ApiOperation("创建系统用户")
    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        String username = body == null || body.get("username") == null ? "" : String.valueOf(body.get("username")).trim();
        String password = body == null || body.get("password") == null ? "" : String.valueOf(body.get("password"));
        String role = body == null || body.get("role") == null ? "VIEWER" : String.valueOf(body.get("role")).trim().toUpperCase(Locale.ROOT);
        String realName = body == null || body.get("realName") == null ? username : String.valueOf(body.get("realName")).trim();

        if (username.isEmpty() || username.length() > 64 || !username.matches("[A-Za-z0-9._-]+")) {
            return Result.fail(400, "INVALID_USERNAME");
        }
        if (password.length() < 8 || password.length() > 128) {
            return Result.fail(400, "PASSWORD_TOO_SHORT");
        }
        if (!VALID_ROLES.contains(role)) {
            return Result.fail(400, "INVALID_ROLE");
        }
        SysUser existing = userMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        if (existing != null) {
            return Result.fail(409, "USER_ALREADY_EXISTS");
        }

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPassword(BCrypt.hashpw(password, BCrypt.gensalt(10)));
        user.setRealName(realName.isEmpty() ? username : realName);
        user.setRole(role);
        user.setStatus(1);
        user.setCreateTime(LocalDateTime.now());
        user.setUpdateTime(LocalDateTime.now());
        userMapper.insert(user);
        return Result.success(toSafeView(user));
    }

    @ApiOperation("启用或禁用系统用户")
    @PutMapping("/{id}/status")
    public Result<Map<String, Object>> updateStatus(@PathVariable("id") Long id,
                                                    @RequestBody Map<String, Object> body,
                                                    javax.servlet.http.HttpServletRequest request) {
        SysUser user = userMapper.selectById(id);
        if (user == null) {
            return Result.fail(404, "USER_NOT_FOUND");
        }
        Object rawStatus = body == null ? null : body.get("status");
        Integer nextStatus;
        if (rawStatus instanceof Number) {
            nextStatus = ((Number) rawStatus).intValue() == 1 ? 1 : 0;
        } else if ("ACTIVE".equalsIgnoreCase(String.valueOf(rawStatus)) || "1".equals(String.valueOf(rawStatus))) {
            nextStatus = 1;
        } else if ("DISABLED".equalsIgnoreCase(String.valueOf(rawStatus)) || "0".equals(String.valueOf(rawStatus))) {
            nextStatus = 0;
        } else {
            return Result.fail(400, "INVALID_STATUS");
        }

        if (Integer.valueOf(0).equals(nextStatus) && "ADMIN".equals(user.getRole()) && Integer.valueOf(1).equals(user.getStatus())) {
            Long activeAdmins = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getRole, "ADMIN")
                    .eq(SysUser::getStatus, 1));
            if (activeAdmins == null || activeAdmins <= 1L) {
                return Result.fail(400, "LAST_ADMIN_PROTECTED");
            }
        }

        user.setStatus(nextStatus);
        user.setUpdateTime(LocalDateTime.now());
        userMapper.updateById(user);
        if (Integer.valueOf(0).equals(nextStatus)) {
            bumpTokenVersion(user.getId());
        }
        recordAudit(resolveActorId(request), "USER_STATUS_CHANGE", String.valueOf(user.getId()), "status=" + nextStatus);
        return Result.success(toSafeView(user));
    }

    @ApiOperation("重置用户密码")
    @PutMapping("/{id}/password")
    public Result<Map<String, Object>> resetPassword(@PathVariable("id") Long id,
                                                     @RequestBody Map<String, Object> body,
                                                     javax.servlet.http.HttpServletRequest request) {
        SysUser user = userMapper.selectById(id);
        if (user == null) {
            return Result.fail(404, "USER_NOT_FOUND");
        }
        String newPassword = body == null || body.get("password") == null ? "" : String.valueOf(body.get("password"));
        if (newPassword.length() < 8 || newPassword.length() > 128) {
            return Result.fail(400, "PASSWORD_TOO_SHORT");
        }
        user.setPassword(BCrypt.hashpw(newPassword, BCrypt.gensalt(10)));
        user.setUpdateTime(LocalDateTime.now());
        userMapper.updateById(user);
        bumpTokenVersion(user.getId());
        recordAudit(resolveActorId(request), "USER_CREDENTIAL_RESET", String.valueOf(user.getId()), "credential_reset");
        return Result.success(toSafeView(user));
    }

    private static Long resolveActorId(javax.servlet.http.HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object raw = request.getAttribute("userId");
        return raw instanceof Number ? ((Number) raw).longValue() : null;
    }

    private void bumpTokenVersion(Long userId) {
        if (jdbcTemplate == null || userId == null) {
            return;
        }
        try {
            jdbcTemplate.update("UPDATE t_sys_user SET token_version = COALESCE(token_version, 0) + 1 WHERE id = ?", userId);
        } catch (org.springframework.jdbc.BadSqlGrammarException missingPreV12Column) {
            // Pre-v12 schemas without token_version column still enforce status check.
        }
    }

    private void recordAudit(Long actorId, String eventType, String resourceId, String detail) {
        if (operationEventService == null) {
            return;
        }
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("detail", detail);
        operationEventService.appendDenied(actorId, eventType, "USER", resourceId, details);
    }

    private static Map<String, Object> toSafeView(SysUser u) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("realName", u.getRealName());
        m.put("role", u.getRole());
        m.put("status", Integer.valueOf(1).equals(u.getStatus()) ? "ACTIVE" : "DISABLED");
        m.put("statusCode", u.getStatus());
        m.put("createTime", u.getCreateTime());
        m.put("updateTime", u.getUpdateTime());
        return m;
    }
}
