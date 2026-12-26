package com.sqlmanager.controller;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import com.sqlmanager.service.audit.OperationEventService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OperationEventService operationEventService;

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
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body,
                                               @RequestAttribute("userId") Long actorId) {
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
        if (userMapper.insert(user) != 1) {
            throw new IllegalStateException("User insert failed");
        }
        recordAudit(actorId, "USER_CREATE", user.getId().toString(), "role=" + role);
        return Result.success(toSafeView(user));
    }

    @ApiOperation("启用或禁用系统用户")
    @PutMapping("/{id}/status")
    @Transactional(isolation = Isolation.READ_COMMITTED)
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
            double value = ((Number) rawStatus).doubleValue();
            if (value != 0 && value != 1) {
                return Result.fail(400, "INVALID_STATUS");
            }
            nextStatus = (int) value;
        } else if ("ACTIVE".equalsIgnoreCase(String.valueOf(rawStatus)) || "1".equals(String.valueOf(rawStatus))) {
            nextStatus = 1;
        } else if ("DISABLED".equalsIgnoreCase(String.valueOf(rawStatus)) || "0".equals(String.valueOf(rawStatus))) {
            nextStatus = 0;
        } else {
            return Result.fail(400, "INVALID_STATUS");
        }

        if (nextStatus == 0 && "ADMIN".equals(user.getRole())) {
            // 按同一顺序锁住启用的管理员。并发停用必须在获得锁后确认仍有其他管理员。
            List<SysUser> activeAdmins = userMapper.selectList(new LambdaQueryWrapper<SysUser>()
                    .select(SysUser::getId)
                    .eq(SysUser::getRole, "ADMIN")
                    .eq(SysUser::getStatus, 1)
                    .orderByAsc(SysUser::getId)
                    .last("FOR UPDATE"));
            if (activeAdmins.stream().allMatch(admin -> id.equals(admin.getId()))) {
                return Result.fail(400, "LAST_ADMIN_PROTECTED");
            }
        }

        // 只写本次变更的字段，避免把并发重置前的密码从旧快照写回。
        SysUser update = new SysUser();
        update.setId(id);
        update.setStatus(nextStatus);
        update.setUpdateTime(LocalDateTime.now());
        if (userMapper.updateById(update) != 1) {
            return Result.fail(404, "USER_NOT_FOUND");
        }
        if (nextStatus == 0) {
            bumpTokenVersion(id);
        }
        user.setStatus(nextStatus);
        user.setUpdateTime(update.getUpdateTime());
        recordAudit(resolveActorId(request), "USER_STATUS_CHANGE", id.toString(), "status=" + nextStatus);
        return Result.success(toSafeView(user));
    }

    @ApiOperation("重置用户密码")
    @PutMapping("/{id}/password")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result<Map<String, Object>> resetPassword(@PathVariable("id") Long id,
                                                     @RequestBody Map<String, Object> body,
                                                     javax.servlet.http.HttpServletRequest request) {
        if (userMapper.selectById(id) == null) {
            return Result.fail(404, "USER_NOT_FOUND");
        }
        String newPassword = body == null || body.get("password") == null ? "" : String.valueOf(body.get("password"));
        if (newPassword.length() < 8 || newPassword.length() > 128) {
            return Result.fail(400, "PASSWORD_TOO_SHORT");
        }
        SysUser update = new SysUser();
        update.setId(id);
        update.setPassword(BCrypt.hashpw(newPassword, BCrypt.gensalt(10)));
        update.setUpdateTime(LocalDateTime.now());
        if (userMapper.updateById(update) != 1) {
            return Result.fail(404, "USER_NOT_FOUND");
        }
        bumpTokenVersion(id);
        SysUser user = userMapper.selectById(id);
        recordAudit(resolveActorId(request), "USER_CREDENTIAL_RESET", id.toString(), "credential_reset");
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
        // v12 之前没有此列。先检查当前表的元数据，避免缺列 SQL 使 PostgreSQL 事务中止。
        String[] columns = jdbcTemplate.queryForRowSet("SELECT * FROM t_sys_user WHERE 1=0")
                .getMetaData().getColumnNames();
        if (Arrays.stream(columns).noneMatch("token_version"::equalsIgnoreCase)) {
            return;
        }
        if (jdbcTemplate.update("UPDATE t_sys_user SET token_version = COALESCE(token_version, 0) + 1 WHERE id = ?", userId) != 1) {
            throw new IllegalStateException("User token version update failed");
        }
    }

    private void recordAudit(Long actorId, String eventType, String resourceId, String detail) {
        operationEventService.append(actorId, eventType, "USER", resourceId, Collections.singletonMap("detail", detail));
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
