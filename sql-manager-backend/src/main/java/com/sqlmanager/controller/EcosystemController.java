package com.sqlmanager.controller;

import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.ecosystem.EcosystemService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.Map;

/**
 * P7 Ecosystem capabilities and Reject Replay controller.
 */
@RestController
@RequestMapping("/ecosystem")
public class EcosystemController {

    private final EcosystemService ecosystemService;

    public EcosystemController(EcosystemService ecosystemService) {
        this.ecosystemService = ecosystemService;
    }

    @GetMapping("/capabilities")
    public Result<Map<String, Object>> capabilities() {
        return Result.success(ecosystemService.getCapabilities());
    }

    @GetMapping("/runs/{runId}/rejects")
    public Result<Map<String, Object>> listRejects(
            @PathVariable("runId") String runId,
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
        return Result.success(ecosystemService.listRejects(runId, limit));
    }

    @PostMapping("/runs/{runId}/rejects/replay")
    @RequireRoles({"ADMIN", "DBA"})
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> replayRejects(
            @PathVariable("runId") String runId,
            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> overrides = Collections.emptyMap();
        if (body != null && body.get("overrides") instanceof Map) {
            overrides = (Map<String, Object>) body.get("overrides");
        }
        return Result.success(ecosystemService.replayRejects(runId, overrides));
    }
}
