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
}
