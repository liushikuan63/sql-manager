package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * 健康检查端点（v3.18 新增，不改变既有 API 契约）。
 * <p>
 * 完整路径 = server.servlet.context-path + spring.mvc.servlet.path + /health
 * = 默认 /sql-manager/api/health。供部署探活（start 脚本 / Nginx / 容器探针）使用。
 */
@Slf4j
@RestController
@Api(tags = "健康检查")
public class HealthController {

    @ApiOperation("健康检查")
    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        Map<String, Object> data = new HashMap<>();
        data.put("status", "UP");
        data.put("time", java.time.LocalDateTime.now().toString());
        return Result.success(data);
    }
}
