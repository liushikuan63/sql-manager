package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.EtlAssetService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;

/**
 * ETL definition asset API (EXP-15C v9). Every write requires an {@code Idempotency-Key} and a
 * revision CAS. Authorization is enforced inside the service against the asset's project; global
 * assets are ADMIN only. Responses never enumerate cross-project consumer identities.
 */
@RestController
@RequestMapping("/etl/assets")
@Api(tags = "ETL 定义资产")
@RequireRoles({"ADMIN", "DBA", "VIEWER"})
public class EtlAssetController {

    private final EtlAssetService assets;
    private final RuntimeExecutionGate gate;

    public EtlAssetController(EtlAssetService assets) {
        this(assets, null);
    }

    @Autowired
    public EtlAssetController(EtlAssetService assets, RuntimeExecutionGate gate) {
        this.assets = assets;
        this.gate = gate;
    }

    private void assertReady() {
        if (gate != null) {
            gate.assertReady();
        }
    }

    @ApiOperation("创建资产（DRAFT，版本 1）")
    @PostMapping
    public Result<?> create(@RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @Valid @RequestBody AssetCreateBody body) {
        assertReady();
        return Result.success(assets.createAsset(body.getScopeType(), body.getScopeId(), body.getName(),
                body.getKind(), body.getDefinitionJson(), userId, role, key));
    }

    @ApiOperation("按作用域列出资产")
    @GetMapping
    public Result<?> list(@RequestParam String scopeType,
                          @RequestParam(required = false) Long scopeId,
                          @RequestAttribute("userId") Long userId,
                          @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.listAssets(scopeType, scopeId, userId, role));
    }

    @ApiOperation("资产库数据字典与全局指标目录检索")
    @GetMapping("/catalog")
    public Result<?> catalog(@RequestParam(defaultValue = "GLOBAL") String scopeType,
                             @RequestParam(required = false) Long scopeId,
                             @RequestParam(required = false) String kind,
                             @RequestParam(required = false) String q,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role) {
        assertReady();
        List<java.util.Map<String, Object>> all = assets.listAssets(scopeType, scopeId, userId, role);
        String kindFilter = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        String query = q == null ? "" : q.trim().toLowerCase(java.util.Locale.ROOT);
        List<java.util.Map<String, Object>> filtered = new ArrayList<>();
        for (java.util.Map<String, Object> item : all) {
            String itemKind = String.valueOf(item.getOrDefault("kind", "")).toUpperCase(java.util.Locale.ROOT);
            String itemName = String.valueOf(item.getOrDefault("name", "")).toLowerCase(java.util.Locale.ROOT);
            if (!kindFilter.isEmpty() && !kindFilter.equals(itemKind)) {
                continue;
            }
            if (!query.isEmpty() && !itemName.contains(query)) {
                continue;
            }
            filtered.add(item);
        }
        java.util.Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("scopeType", scopeType);
        resp.put("kind", kindFilter.isEmpty() ? "ALL" : kindFilter);
        resp.put("total", filtered.size());
        resp.put("items", filtered);
        return Result.success(resp);
    }

    @ApiOperation("资产详情与版本元数据")
    @GetMapping("/{assetId}")
    public Result<?> detail(@PathVariable String assetId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.getAsset(assetId, userId, role));
    }

    @ApiOperation("资产版本元数据列表")
    @GetMapping("/{assetId}/versions")
    public Result<?> versions(@PathVariable String assetId,
                              @RequestAttribute("userId") Long userId,
                              @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.listAssetVersions(assetId, userId, role));
    }

    @ApiOperation("保存新的草稿版本（仅未归档）")
    @PostMapping("/{assetId}/draft")
    public Result<?> saveDraft(@PathVariable String assetId,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("role") String role,
                               @RequestHeader(value = "Idempotency-Key", required = false) String key,
                               @Valid @RequestBody DraftBody body) {
        assertReady();
        return Result.success(assets.saveDraft(assetId, body.getDefinitionJson(),
                body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("发布资产（LATEST 扇出上限 100）")
    @PostMapping("/{assetId}/publish")
    public Result<?> publish(@PathVariable String assetId,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(assets.publishAsset(assetId, body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("归档资产（存在活动引用时拒绝）")
    @PostMapping("/{assetId}/archive")
    public Result<?> archive(@PathVariable String assetId,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(assets.archiveAsset(assetId, body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("取消归档（回到 DRAFT，需重新发布）")
    @PostMapping("/{assetId}/unarchive")
    public Result<?> unarchive(@PathVariable String assetId,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("role") String role,
                               @RequestHeader(value = "Idempotency-Key", required = false) String key,
                               @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(assets.unarchiveAsset(assetId, body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("资产共享状态列表")
    @GetMapping("/{assetId}/shares")
    public Result<?> shares(@PathVariable String assetId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.listShares(assetId, userId, role));
    }

    @ApiOperation("授予项目只读共享")
    @PostMapping("/{assetId}/shares")
    public Result<?> grant(@PathVariable String assetId,
                           @RequestAttribute("userId") Long userId,
                           @RequestAttribute("role") String role,
                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                           @Valid @RequestBody ShareBody body) {
        assertReady();
        return Result.success(assets.grantShare(assetId, body.getTargetProjectId(), userId, role, key));
    }

    @ApiOperation("撤销项目共享")
    @DeleteMapping("/{assetId}/shares/{targetProjectId}")
    public Result<?> revoke(@PathVariable String assetId, @PathVariable Long targetProjectId,
                            @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        assertReady();
        return Result.success(assets.revokeShare(assetId, targetProjectId, userId, role, key));
    }

    @ApiOperation("当前消费者（按调用者可读项目过滤）")
    @GetMapping("/{assetId}/consumers")
    public Result<?> consumers(@PathVariable String assetId,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.listConsumers(assetId, userId, role));
    }

    @ApiOperation("绑定/转移流程所属项目（ADMIN，CAS）")
    @PostMapping("/flows/{flowId}/project")
    public Result<?> bindFlowProject(@PathVariable String flowId,
                                     @RequestAttribute("userId") Long userId,
                                     @RequestAttribute("role") String role,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                     @Valid @RequestBody FlowProjectBody body) {
        assertReady();
        return Result.success(assets.bindFlowProject(flowId, body.getProjectId(),
                body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("读取流程所属的资产目录作用域（含未发布的草稿）")
    @GetMapping("/flows/{flowId}/scope")
    public Result<?> flowScope(@PathVariable String flowId,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.flowScope(flowId, userId, role));
    }

    @ApiOperation("流程生命周期状态")
    @GetMapping("/flows/{flowId}/lifecycle")
    public Result<?> flowLifecycle(@PathVariable String flowId,
                                   @RequestAttribute("userId") Long userId,
                                   @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.flowLifecycle(flowId, userId, role));
    }

    @ApiOperation("归档流程（固定当前出向引用并 CAS 生命周期）")
    @PostMapping("/flows/{flowId}/archive")
    public Result<?> archiveFlow(@PathVariable String flowId,
                                 @RequestAttribute("userId") Long userId,
                                 @RequestAttribute("role") String role,
                                 @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                 @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(assets.archiveFlow(flowId, body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("取消归档流程（不会自动恢复 LATEST）")
    @PostMapping("/flows/{flowId}/unarchive")
    public Result<?> unarchiveFlow(@PathVariable String flowId,
                                   @RequestAttribute("userId") Long userId,
                                   @RequestAttribute("role") String role,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                   @Valid @RequestBody RevisionBody body) {
        assertReady();
        return Result.success(assets.unarchiveFlow(flowId, body.getExpectedRevision(), userId, role, key));
    }

    @ApiOperation("读取流程版本的完整引用集和当前 CAS 修订号")
    @GetMapping("/flows/{flowId}/versions/{flowVersionNo}/refs")
    public Result<?> getRefs(@PathVariable String flowId, @PathVariable Long flowVersionNo,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role) {
        assertReady();
        return Result.success(assets.getFlowRefs(flowId, flowVersionNo, userId, role));
    }

    @ApiOperation("替换流程版本的完整引用集（追加新修订并 CAS）")
    @PutMapping("/flows/{flowId}/versions/{flowVersionNo}/refs")
    public Result<?> setRefs(@PathVariable String flowId, @PathVariable Long flowVersionNo,
                             @RequestAttribute("userId") Long userId,
                             @RequestAttribute("role") String role,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @Valid @RequestBody RefsBody body) {
        assertReady();
        List<EtlAssetService.RefSpec> refs = new ArrayList<>();
        if (body.getRefs() != null) {
            for (RefItem item : body.getRefs()) {
                refs.add(new EtlAssetService.RefSpec(item.getRefSlot(), item.getAssetId(),
                        item.getMode(), item.getVersionNo()));
            }
        }
        return Result.success(assets.setFlowRefs(flowId, flowVersionNo, refs,
                body.getExpectedHeadRevision(), userId, role, key));
    }

    @Data
    public static class AssetCreateBody {
        @NotBlank(message = "scopeType is required")
        private String scopeType;
        private Long scopeId;
        @NotBlank(message = "name is required")
        private String name;
        @NotBlank(message = "kind is required")
        private String kind;
        @NotBlank(message = "definitionJson is required")
        private String definitionJson;
    }

    @Data
    public static class DraftBody {
        @NotBlank(message = "definitionJson is required")
        private String definitionJson;
        @NotNull(message = "expectedRevision is required")
        private Long expectedRevision;
    }

    @Data
    public static class RevisionBody {
        @NotNull(message = "expectedRevision is required")
        private Long expectedRevision;
    }

    @Data
    public static class ShareBody {
        @NotNull(message = "targetProjectId is required")
        private Long targetProjectId;
    }

    @Data
    public static class FlowProjectBody {
        @NotNull(message = "projectId is required")
        private Long projectId;
        @NotNull(message = "expectedRevision is required")
        private Long expectedRevision;
    }

    @Data
    public static class RefsBody {
        @Valid
        private List<RefItem> refs;
        private Long expectedHeadRevision;
    }

    @Data
    public static class RefItem {
        @NotBlank(message = "refSlot is required")
        private String refSlot;
        @NotBlank(message = "assetId is required")
        private String assetId;
        @NotBlank(message = "mode is required")
        private String mode;
        private Long versionNo;
    }
}
