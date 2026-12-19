package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.service.schema.SchemaGovernanceService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

/**
 * Schema Governance REST Controller (P4-B2):
 * - POST /schema/diff
 * - GET  /schema/dictionary
 * - GET  /schema/er-graph
 */
@Slf4j
@RestController
@RequestMapping("/schema")
@Api(tags = "Schema 治理与对比")
@RequireRoles({"ADMIN", "DBA", "VIEWER"})
public class SchemaGovernanceController {

    private final SchemaGovernanceService schemaService;

    public SchemaGovernanceController(SchemaGovernanceService schemaService) {
        this.schemaService = schemaService;
    }

    @ApiOperation("跨库/跨 Schema 结构对比与增量 DDL 生成")
    @PostMapping("/diff")
    public Result<?> diff(@RequestBody SchemaGovernanceService.SchemaDiffRequest request) {
        try {
            return Result.success(schemaService.diffSchemas(request));
        } catch (IllegalArgumentException ex) {
            return Result.fail(400, ex.getMessage());
        } catch (Exception ex) {
            log.warn("Schema diff failed: {}", ex.getMessage());
            return Result.fail(500, "Schema diff failed: " + ex.getMessage());
        }
    }

    @ApiOperation("生成数据字典（JSON / Markdown）")
    @GetMapping("/dictionary")
    public Result<?> dictionary(@RequestParam Long datasourceId,
                                @RequestParam(required = false) String schemaName,
                                @RequestParam(defaultValue = "JSON") String format) {
        try {
            return Result.success(schemaService.generateDictionary(datasourceId, schemaName, format));
        } catch (IllegalArgumentException ex) {
            return Result.fail(400, ex.getMessage());
        } catch (Exception ex) {
            log.warn("Data dictionary generation failed: {}", ex.getMessage());
            return Result.fail(500, "Data dictionary failed: " + ex.getMessage());
        }
    }

    @ApiOperation("提取 ER 关系图节点与外键连线")
    @GetMapping("/er-graph")
    public Result<?> erGraph(@RequestParam Long datasourceId,
                             @RequestParam(required = false) String schemaName) {
        try {
            return Result.success(schemaService.extractErGraph(datasourceId, schemaName));
        } catch (IllegalArgumentException ex) {
            return Result.fail(400, ex.getMessage());
        } catch (Exception ex) {
            log.warn("ER graph extraction failed: {}", ex.getMessage());
            return Result.fail(500, "ER graph failed: " + ex.getMessage());
        }
    }

    @ApiOperation("受控 DDL 预检（识别 DROP/TRUNCATE 等高危操作并签发一次性确认令牌）")
    @PostMapping("/ddl/dry-run")
    public Result<?> dryRunDdl(@RequestBody java.util.Map<String, Object> body) {
        java.util.List<String> statements = extractStatements(body);
        if (statements.isEmpty()) {
            return Result.fail(400, "statements is required");
        }
        Long datasourceId = extractLong(body, "datasourceId");
        String schemaName = body != null && body.get("schemaName") != null ? String.valueOf(body.get("schemaName")) : "";
        try {
            return Result.success(schemaService.dryRunDdl(datasourceId, schemaName, statements));
        } catch (IllegalArgumentException ex) {
            return Result.fail(400, ex.getMessage());
        }
    }

    @ApiOperation("受控 DDL 基线应用（真执库 + 预执行基线留档 + 高危 DDL 一次性令牌二次确认）")
    @PostMapping("/ddl/apply")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<?> applyDdl(@RequestBody java.util.Map<String, Object> body,
                              javax.servlet.http.HttpServletRequest httpRequest) {
        java.util.List<String> statements = extractStatements(body);
        if (statements.isEmpty()) {
            return Result.fail(400, "statements is required");
        }
        Long datasourceId = extractLong(body, "datasourceId");
        String schemaName = body != null && body.get("schemaName") != null ? String.valueOf(body.get("schemaName")) : "";
        boolean confirmed = body != null && Boolean.TRUE.equals(body.get("confirmDestructive"));
        String confirmToken = body != null && body.get("confirmToken") != null ? String.valueOf(body.get("confirmToken")) : null;
        Long operatorId = currentUserId(httpRequest);
        try {
            return Result.success(schemaService.applyDdl(
                    datasourceId, schemaName, statements, confirmed, confirmToken, operatorId));
        } catch (IllegalArgumentException ex) {
            return Result.fail(400, ex.getMessage());
        } catch (Exception ex) {
            log.warn("Schema DDL apply failed: {}", ex.getMessage());
            return Result.fail(500, ex.getMessage());
        }
    }

    @ApiOperation("查询 Schema 变更基线历史（t_schema_baseline）")
    @GetMapping("/baselines")
    public Result<?> listBaselines(@RequestParam(required = false) Long datasourceId,
                                   @RequestParam(required = false) String schemaName,
                                   HttpServletRequest request) {
        try {
            Object actor = request == null ? null : request.getAttribute("userId");
            Object role = request == null ? null : request.getAttribute("role");
            return Result.success(schemaService.listBaselines(datasourceId, schemaName,
                    actor instanceof Number ? ((Number) actor).longValue() : null,
                    role instanceof String ? (String) role : null));
        } catch (Exception ex) {
            log.warn("List schema baselines failed: {}", ex.getMessage());
            return Result.fail(500, "List baselines failed: " + ex.getMessage());
        }
    }

    /** Package helper retained for controller unit tests that exercise the service without HTTP identity. */
    Result<?> listBaselines(Long datasourceId, String schemaName) {
        try {
            return Result.success(schemaService.listBaselines(datasourceId, schemaName));
        } catch (Exception ex) {
            return Result.fail(500, "List baselines failed: " + ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<String> extractStatements(java.util.Map<String, Object> body) {
        if (body == null || !(body.get("statements") instanceof java.util.List)) {
            return java.util.Collections.emptyList();
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Object item : (java.util.List<?>) body.get("statements")) {
            if (item != null && !String.valueOf(item).trim().isEmpty()) {
                out.add(String.valueOf(item).trim());
            }
        }
        return out;
    }

    private static Long extractLong(java.util.Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return null;
        }
        Object v = body.get(key);
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        String text = String.valueOf(v).trim();
        return text.isEmpty() ? null : Long.valueOf(text);
    }

    private static Long currentUserId(javax.servlet.http.HttpServletRequest request) {
        if (request == null) {
            return 0L;
        }
        Object attr = request.getAttribute("userId");
        if (attr instanceof Number) {
            return ((Number) attr).longValue();
        }
        if (attr != null) {
            try {
                return Long.parseLong(String.valueOf(attr));
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return 0L;
    }
}
