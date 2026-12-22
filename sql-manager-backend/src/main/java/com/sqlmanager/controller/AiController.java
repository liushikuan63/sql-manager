package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.ai.AiAssistant;
import com.sqlmanager.service.ai.AiSettings;
import com.sqlmanager.service.audit.OperationEventService;
import com.sqlmanager.service.etl.EtlGraphContract;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

/** Authentication is performed by the standard interceptor. AI settings never accept a user id. */
@RestController
@RequestMapping("/ai")
@RequireRoles({"ADMIN", "DBA", "VIEWER"})
public class AiController {
    private final AiSettings settings;
    private final AiAssistant assistant;
    private final RuntimeExecutionGate gate;
    private final OperationEventService audit;

    public AiController(AiSettings settings, AiAssistant assistant, RuntimeExecutionGate gate, OperationEventService audit) {
        this.settings = settings;
        this.assistant = assistant;
        this.gate = gate;
        this.audit = audit;
    }

    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/capabilities")
    public Result<?> capabilities(HttpServletRequest r) { return Result.success(settings.capabilities(actor(r))); }

    @GetMapping("/policy")
    @RequireRoles("ADMIN")
    public Result<?> policy(HttpServletRequest r) {
        admin(r);
        return Result.success(settings.policy());
    }

    @PutMapping(value = "/policy", consumes = "application/json")
    @RequireRoles("ADMIN")
    public Result<?> policySave(HttpServletRequest r) {
        return Result.success(settings.changePolicy(admin(r), body(r)));
    }

    @PutMapping(value = "/me/model", consumes = "application/json")
    public Result<?> save(HttpServletRequest r) { return Result.success(settings.save(actor(r), body(r))); }

    @DeleteMapping("/me/model")
    public Result<?> revoke(HttpServletRequest r, @RequestParam("version") long version) {
        return Result.success(settings.revoke(actor(r), version));
    }

    @PostMapping(value = "/me/model/test", consumes = "application/json")
    public Result<?> test(HttpServletRequest r) { return Result.success(assistant.test(actor(r), body(r))); }

    @PostMapping(value = "/preview", consumes = "application/json")
    public Result<?> preview(HttpServletRequest r) {
        return Result.success(assistant.preview(actor(r), role(r), session(r), body(r)));
    }

    @PostMapping(value = "/assist", consumes = "application/json")
    public Result<?> assist(HttpServletRequest r) {
        return Result.success(assistant.assist(actor(r), role(r), session(r), body(r)));
    }

    @PostMapping(value = "/feedback", consumes = "application/json")
    public Result<?> feedback(HttpServletRequest r) {
        return Result.success(assistant.feedback(actor(r), role(r), session(r), body(r)));
    }

    private long actor(HttpServletRequest r) {
        gate.assertReady();
        Object id = r.getAttribute("userId");
        if (!(id instanceof Long) || (Long) id <= 0 || !Arrays.asList("ADMIN", "DBA", "VIEWER").contains(role(r))) {
            throw new IllegalArgumentException("AI_FORBIDDEN");
        }
        return (Long) id;
    }

    private long admin(HttpServletRequest r) {
        long user = actor(r);
        if (!"ADMIN".equals(role(r))) throw new IllegalArgumentException("AI_FORBIDDEN");
        return user;
    }

    private static String role(HttpServletRequest r) { return String.valueOf(r.getAttribute("role")); }

    private static String session(HttpServletRequest r) {
        Object expiry = r.getAttribute("tokenExpiresAt");
        if (!(expiry instanceof Long) || (Long) expiry <= System.currentTimeMillis()) throw new IllegalArgumentException("AI_EXPIRED");
        return expiry.toString();
    }

    private static ObjectNode body(HttpServletRequest r) {
        try { return EtlGraphContract.readObject(r.getInputStream(), 32768); }
        catch (IOException | RuntimeException bad) { throw new IllegalArgumentException("AI_INVALID_REQUEST"); }
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> error(Exception failure, HttpServletRequest request) {
        String raw = failure instanceof IllegalArgumentException ? failure.getMessage() : null;
        String code = raw != null && raw.matches("AI_(?:DISABLED|UNAVAILABLE|FORBIDDEN|CONFIG_REQUIRED|INVALID_REQUEST|CONFLICT|EXPIRED|INPUT_BLOCKED|BUDGET|UNSUPPORTED|AUTH|RATE_LIMIT|TIMEOUT|MODEL_UNAVAILABLE|INVALID_OUTPUT|PROVIDER_UNAVAILABLE|PROVIDER_INVALID)")
                ? raw : "AI_UNAVAILABLE";
        int status;
        switch (code) {
            case "AI_FORBIDDEN":
                try {
                    Object id = request.getAttribute("userId");
                    audit.appendDenied(id instanceof Long ? (Long) id : null, "AI_DENIED", "AI", "ACCESS", Collections.emptyMap());
                    status = 403;
                } catch (RuntimeException unavailable) { status = 503; code = "AI_UNAVAILABLE"; }
                break;
            case "AI_EXPIRED": case "AI_CONFLICT": status = 409; break;
            case "AI_BUDGET": case "AI_RATE_LIMIT": status = 429; break;
            case "AI_UNAVAILABLE": case "AI_PROVIDER_UNAVAILABLE": status = 503; break;
            case "AI_TIMEOUT": status = 504; break;
            case "AI_AUTH": case "AI_INVALID_OUTPUT": case "AI_MODEL_UNAVAILABLE": status = 502; break;
            default: status = 422;
        }
        return ResponseEntity.status(status).body(Result.localizedFail(status, code, "ai.error." + code));
    }
}
