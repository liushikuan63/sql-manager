package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairService;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.util.Map;

@RestController
@RequestMapping("/validation")
@RequireRoles({"ADMIN", "DBA"})
public class ValidationRepairController {
    private final ValidationRepairService repairs;

    public ValidationRepairController(ValidationRepairService repairs) { this.repairs = repairs; }

    @PostMapping("/reports/{reportId}/repairs/preview")
    public Result<?> preview(@PathVariable Long reportId, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        if (body != null && !body.isEmpty()) throw new ValidationRepairException(400, "requestInvalid");
        return Result.success(repairs.preview(reportId, actor(request)));
    }

    @PostMapping("/repairs/{repairId}/apply")
    public Result<?> apply(@PathVariable String repairId, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        if (body == null || body.size() != 1 || !Boolean.TRUE.equals(body.get("confirmDedicatedTarget"))) throw new ValidationRepairException(400, "confirmationRequired");
        return Result.success(repairs.apply(repairId, actor(request), true));
    }

    @GetMapping("/repairs/{repairId}")
    public Result<?> detail(@PathVariable String repairId, HttpServletRequest request) {
        return Result.success(repairs.detail(repairId, actor(request)));
    }

    @GetMapping("/reports/{reportId}/repairs")
    public Result<?> history(@PathVariable Long reportId, HttpServletRequest request) {
        return Result.success(repairs.history(reportId, actor(request)));
    }

    private static Long actor(HttpServletRequest request) {
        Object value = request.getAttribute("userId");
        if (!(value instanceof Long) || (Long) value < 1) throw new ValidationRepairException(401, "authenticationRequired");
        return (Long) value;
    }
}
