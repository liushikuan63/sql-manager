package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.SecretService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;

/**
 * Secret store API (EXP-15B v8). ADMIN-only. Every write requires an {@code Idempotency-Key}
 * header and a revision CAS; list/detail responses never carry plaintext, ciphertext, key ids or
 * digests. Secret values are encrypted with the active key and bound to scope + version by AAD.
 */
@RestController
@RequestMapping("/secrets")
@Api(tags = "密钥管理")
@RequireRoles("ADMIN")
public class SecretController {

    private final SecretService secrets;
    private final RuntimeExecutionGate gate;

    public SecretController(SecretService secrets) {
        this(secrets, null);
    }

    @Autowired
    public SecretController(SecretService secrets, RuntimeExecutionGate gate) {
        this.secrets = secrets;
        this.gate = gate;
    }

    private void assertReady() {
        if (gate != null) {
            gate.assertReady();
        }
    }

    @ApiOperation("创建密钥")
    @PostMapping
    public Result<?> create(@RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @Valid @RequestBody SecretCreateBody body) {
        assertReady();
        return Result.success(secrets.create(body.getScopeType(), body.getScopeId(), body.getName(),
                body.getValue(), userId, role, key));
    }

    @ApiOperation("按作用域列出密钥（不含密文）")
    @GetMapping
    public Result<?> list(@RequestParam String scopeType,
                          @RequestParam(required = false) Long scopeId,
                          @RequestAttribute("userId") Long userId,
                          @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(secrets.list(scopeType, scopeId, userId, role));
    }

    @ApiOperation("密钥详情（不含密文）")
    @GetMapping("/{secretId}")
    public Result<?> detail(@PathVariable String secretId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(secrets.detail(secretId, userId, role));
    }

    @ApiOperation("密钥版本列表（元数据）")
    @GetMapping("/{secretId}/versions")
    public Result<?> versions(@PathVariable String secretId,
                              @RequestAttribute("userId") Long userId,
                              @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(secrets.versions(secretId, userId, role));
    }

    @ApiOperation("轮换密钥（追加新版本并 CAS 当前指针）")
    @PostMapping("/{secretId}/versions")
    public Result<?> rotate(@PathVariable String secretId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @Valid @RequestBody SecretRotateBody body) {
        assertReady();
        return Result.success(secrets.rotate(secretId, body.getValue(), body.getExpectedRevision(),
                userId, role, key));
    }

    @ApiOperation("停用密钥")
    @PostMapping("/{secretId}/disable")
    public Result<?> disable(@PathVariable String secretId,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(secrets.changeLifecycle(secretId, SecretService.DISABLED,
                body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("恢复密钥为启用状态")
    @PostMapping("/{secretId}/restore")
    public Result<?> restore(@PathVariable String secretId,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(secrets.changeLifecycle(secretId, SecretService.ACTIVE,
                body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("软删除密钥（保留名称唯一性）")
    @DeleteMapping("/{secretId}")
    public Result<?> delete(@PathVariable String secretId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @RequestParam(value = "expectedRevision", required = false) Long expectedRevision) {
        assertReady();
        return Result.success(secrets.changeLifecycle(secretId, SecretService.DELETED,
                expectedRevision, userId, role, key));
    }

    @Data
    public static class SecretCreateBody {
        @NotBlank(message = "scopeType is required")
        private String scopeType;
        private Long scopeId;
        @NotBlank(message = "name is required")
        private String name;
        @NotBlank(message = "value is required")
        private String value;
    }

    @Data
    public static class SecretRotateBody {
        @NotBlank(message = "value is required")
        private String value;
        @NotNull(message = "expectedRevision is required")
        private Long expectedRevision;
    }

    @Data
    public static class RevisionBody {
        @NotNull(message = "expectedRevision is required")
        private Long expectedRevision;
    }
}
