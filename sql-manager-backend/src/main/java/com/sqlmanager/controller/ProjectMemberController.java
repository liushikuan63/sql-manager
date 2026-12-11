package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.ProjectMemberService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

/**
 * Project membership API (EXP-15A).
 *
 * <p>Every write requires an {@code Idempotency-Key} header, a request-hash match on replay, and an
 * {@code expectedRevision} CAS. Responses carry the minimal member fields only.
 */
@RestController
@RequestMapping("/projects/{projectId}/members")
@Api(tags = "项目成员授权")
public class ProjectMemberController {

    private final ProjectMemberService members;

    public ProjectMemberController(ProjectMemberService members) {
        this.members = members;
    }

    @ApiOperation("查看项目成员（最小字段集）")
    @GetMapping
    public Result<?> list(@PathVariable Long projectId,
                          @RequestAttribute("userId") Long userId,
                          @RequestAttribute("role") String role) {
        return Result.success(members.list(projectId, userId, role));
    }

    @ApiOperation("新增项目成员，或按 expectedRevision 更新已有成员角色")
    @PostMapping
    public Result<?> add(@PathVariable Long projectId,
                         @RequestAttribute("userId") Long userId,
                         @RequestAttribute("role") String role,
                         @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                         @RequestBody MemberBody body) {
        return Result.success(members.upsert(projectId, userId, role, idempotencyKey,
                body.getUserId(), body.getRole(), body.getExpectedRevision()));
    }

    @ApiOperation("修改成员角色")
    @PutMapping("/{memberId}")
    public Result<?> update(@PathVariable Long projectId, @PathVariable Long memberId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                            @RequestBody MemberBody body) {
        return Result.success(members.changeRole(projectId, userId, role, idempotencyKey,
                memberId, body.getRole(), body.getExpectedRevision()));
    }

    @ApiOperation("移除项目成员（复用软删除行，最后一名 OWNER 不可移除）")
    @DeleteMapping("/{memberId}")
    public Result<?> remove(@PathVariable Long projectId, @PathVariable Long memberId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                            @RequestParam(value = "expectedRevision", required = false) Long expectedRevision) {
        return Result.success(members.remove(projectId, userId, role, idempotencyKey, memberId, expectedRevision));
    }

    @Data
    public static class MemberBody {
        private Long userId;
        private String role;
        private Long expectedRevision;
    }
}
