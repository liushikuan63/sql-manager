package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.service.workbench.SqlWorkbenchService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;

/**
 * Interactive SQL Workbench REST Controller (P4-B1).
 */
@Slf4j
@RestController
@RequestMapping("/workbench")
@Api(tags = "SQL工作台")
@RequireRoles({"ADMIN", "DBA", "VIEWER"})
public class SqlWorkbenchController {

    private final SqlWorkbenchService workbenchService;

    public SqlWorkbenchController(SqlWorkbenchService workbenchService) {
        this.workbenchService = workbenchService;
    }

    @ApiOperation("执行 SQL 查询或受控写操作")
    @PostMapping("/execute")
    public Result<?> execute(@RequestBody SqlWorkbenchService.ExecuteRequest request,
                             HttpServletRequest httpRequest) {
        try {
            Long userId = currentUserId(httpRequest);
            return Result.success(workbenchService.execute(userId, httpRequest.getRemoteAddr(), request));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("导出只读查询结果（CSV / JSON）")
    @PostMapping("/export")
    public Result<?> export(@RequestBody SqlWorkbenchService.ExportRequest request,
                            HttpServletRequest httpRequest) {
        try {
            Long userId = currentUserId(httpRequest);
            return Result.success(workbenchService.export(userId, httpRequest.getRemoteAddr(), request));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("分页查询 SQL 执行历史")
    @GetMapping("/history")
    public Result<?> history(@RequestParam(required = false) Long datasourceId,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int pageSize,
                             HttpServletRequest httpRequest) {
        try {
            Long userId = currentUserId(httpRequest);
            return Result.success(workbenchService.listHistory(userId, datasourceId, page, pageSize,
                    httpRequest.getRemoteAddr()));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("查询保存的 SQL 脚本片段")
    @GetMapping("/snippets")
    public Result<?> listSnippets(@RequestParam(required = false) Long datasourceId,
                                  HttpServletRequest httpRequest) {
        Long userId = currentUserId(httpRequest);
        return Result.success(workbenchService.listSnippets(userId, datasourceId));
    }

    @ApiOperation("保存或更新 SQL 脚本片段")
    @PostMapping("/snippets")
    public Result<?> saveSnippet(@RequestBody SqlWorkbenchService.SnippetRequest request,
                                 HttpServletRequest httpRequest) {
        try {
            Long userId = currentUserId(httpRequest);
            return Result.success(workbenchService.saveSnippet(userId, request));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("删除 SQL 脚本片段")
    @DeleteMapping("/snippets/{id}")
    public Result<?> deleteSnippet(@PathVariable String id, HttpServletRequest httpRequest) {
        try {
            Long userId = currentUserId(httpRequest);
            boolean deleted = workbenchService.deleteSnippet(userId, id);
            return deleted ? Result.success("deleted") : Result.fail(404, "Snippet not found");
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("只读 SELECT 真实执行计划分析（EXPLAIN）")
    @PostMapping("/explain")
    public Result<?> explain(@RequestBody Map<String, Object> body, HttpServletRequest httpRequest) {
        String sql = body == null || body.get("sql") == null ? "" : String.valueOf(body.get("sql")).trim();
        if (sql.isEmpty()) {
            return Result.fail(400, "sql is required");
        }
        Long datasourceId = null;
        if (body.get("datasourceId") != null && !String.valueOf(body.get("datasourceId")).trim().isEmpty()) {
            try {
                datasourceId = Long.valueOf(String.valueOf(body.get("datasourceId")).trim());
            } catch (NumberFormatException ex) {
                return Result.fail(400, "Invalid datasourceId");
            }
        }
        String schemaName = body.get("schemaName") == null ? "" : String.valueOf(body.get("schemaName"));
        try {
            Long userId = httpRequest == null ? 0L : currentUserId(httpRequest);
            String remoteAddr = httpRequest == null ? "127.0.0.1" : httpRequest.getRemoteAddr();
            return Result.success(workbenchService.explain(userId, remoteAddr, datasourceId, schemaName, sql));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ApiOperation("一键将 SELECT 查询转换为 ETL JDBC_SOURCE 草稿")
    @PostMapping("/to-etl-draft")
    public Result<?> toEtlDraft(@RequestBody Map<String, Object> body) {
        try {
            Long datasourceId = body.get("datasourceId") == null ? null : Long.valueOf(String.valueOf(body.get("datasourceId")));
            String schemaName = body.get("schemaName") == null ? "" : String.valueOf(body.get("schemaName"));
            String sql = body.get("sql") == null ? "" : String.valueOf(body.get("sql"));
            return Result.success(workbenchService.convertToEtlDraft(datasourceId, schemaName, sql));
        } catch (Exception ex) {
            return failure(ex);
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<?> invalidRequest() {
        return failure(new IllegalArgumentException());
    }

    private static Result<?> failure(Exception ex) {
        SqlWorkbenchService.WorkbenchFailure known = ex instanceof SqlWorkbenchService.WorkbenchFailure
                ? (SqlWorkbenchService.WorkbenchFailure) ex : null;
        int code = known != null ? known.code : ex instanceof IllegalArgumentException ? 400 : 500;
        String id = known == null ? UUID.randomUUID().toString() : known.correlationId;
        String key = known != null ? known.messageKey : code == 400 ? "dfWorkbench.invalid" : "dfWorkbench.failed";
        log.warn("Workbench failure category={} correlationId={}", key, id);
        return Result.localizedFail(code, "Workbench request failed; correlationId=" + id, key, id);
    }

    private static Long currentUserId(HttpServletRequest request) {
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
