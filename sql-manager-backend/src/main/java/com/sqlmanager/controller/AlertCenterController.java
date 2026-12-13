package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.service.alert.AlertCenterService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;

/**
 * P6 Alert Center REST API: channels, rules, test dispatch, and delivery logs.
 */
@RestController
@RequestMapping("/alerts")
public class AlertCenterController {

    private final AlertCenterService alertCenterService;

    public AlertCenterController(AlertCenterService alertCenterService) {
        this.alertCenterService = alertCenterService;
    }

    @GetMapping("/channels")
    public Result<List<Map<String, Object>>> listChannels() {
        return Result.success(alertCenterService.listChannels());
    }

    @PostMapping("/channels")
    @RequireRoles({"ADMIN", "OPERATOR"})
    public Result<Map<String, Object>> saveChannel(@RequestBody Map<String, Object> body,
                                                   HttpServletRequest request) {
        try {
            Object rawUser = request == null ? null : request.getAttribute("username");
            String actor = rawUser instanceof String && !((String) rawUser).trim().isEmpty()
                    ? ((String) rawUser).trim()
                    : "system";
            return Result.success(alertCenterService.saveChannel(body, actor));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @DeleteMapping("/channels/{id}")
    @RequireRoles({"ADMIN", "OPERATOR"})
    public Result<Void> deleteChannel(@PathVariable String id) {
        alertCenterService.deleteChannel(id);
        return Result.success(null);
    }

    @PostMapping("/channels/{id}/test")
    @RequireRoles({"ADMIN", "OPERATOR"})
    public Result<Map<String, Object>> testChannel(
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            String message = body != null && body.get("message") != null ? String.valueOf(body.get("message")) : null;
            return Result.success(alertCenterService.testChannel(id, message));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @GetMapping("/rules")
    public Result<List<Map<String, Object>>> listRules() {
        return Result.success(alertCenterService.listRules());
    }

    @PostMapping("/rules")
    @RequireRoles({"ADMIN", "OPERATOR"})
    public Result<Map<String, Object>> saveRule(@RequestBody Map<String, Object> body) {
        try {
            return Result.success(alertCenterService.saveRule(body));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @DeleteMapping("/rules/{id}")
    @RequireRoles({"ADMIN", "OPERATOR"})
    public Result<Void> deleteRule(@PathVariable String id) {
        alertCenterService.deleteRule(id);
        return Result.success(null);
    }

    @GetMapping("/deliveries")
    public Result<List<Map<String, Object>>> listDeliveries(
            @RequestParam(defaultValue = "50") int limit) {
        return Result.success(alertCenterService.listDeliveries(limit));
    }
}
