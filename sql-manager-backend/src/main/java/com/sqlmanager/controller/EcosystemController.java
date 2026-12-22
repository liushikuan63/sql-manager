package com.sqlmanager.controller;

import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.ecosystem.EcosystemService;
import com.sqlmanager.service.etl.EtlFlowException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * P7/R8 Ecosystem capabilities and isolated Patched Reject Replay controller.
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
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit,
            @RequestParam(value = "afterLine", required = false, defaultValue = "0") int afterLine,
            @RequestParam(value = "artifactId", required = false) String artifactId,
            HttpServletRequest request) {
        long actorId = requireActor(request);
        String role = requireRole(request);
        return Result.success(ecosystemService.listRejects(runId, limit, afterLine, artifactId, actorId, role));
    }

    @PostMapping("/runs/{runId}/rejects/replay")
    @RequireRoles({"ADMIN", "DBA"})
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> replayRejects(
            @PathVariable("runId") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        long actorId = requireActor(request);
        String role = requireRole(request);
        Map<String, Object> overrides = Collections.emptyMap();
        List<Map<String, Object>> patches = Collections.emptyList();
        if (body != null && ((body.containsKey("overrides") && !(body.get("overrides") instanceof Map))
                || (body.containsKey("patches") && !(body.get("patches") instanceof List))
                || (body.containsKey("artifactId") && !(body.get("artifactId") instanceof String)))) {
            throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
        }
        if (body != null && body.get("overrides") instanceof Map) {
            overrides = (Map<String, Object>) body.get("overrides");
        }
        if (body != null && body.get("patches") instanceof List) {
            patches = (List<Map<String, Object>>) body.get("patches");
        }
        return Result.success(ecosystemService.replayRejects(runId, overrides, patches, actorId, role,
                idempotencyKey, body == null ? null : (String) body.get("artifactId")));
    }

    @GetMapping("/runs/{runId}/rejects/receipts")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<Map<String, Object>> listReplayReceipts(
            @PathVariable("runId") String runId,
            HttpServletRequest request) {
        long actorId = requireActor(request);
        String role = requireRole(request);
        return Result.success(ecosystemService.listReplayReceipts(runId, actorId, role));
    }

    @PostMapping("/runs/{runId}/rejects/receipts/{replayId}/resolve")
    @RequireRoles({"ADMIN"})
    public Result<Map<String, Object>> resolveReplayReceipt(
            @PathVariable("runId") String runId,
            @PathVariable("replayId") String replayId,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        long actorId = requireActor(request);
        String role = requireRole(request);
        String targetState = body != null && body.get("targetState") != null ? String.valueOf(body.get("targetState")) : "";
        String reason = body != null && body.get("reason") != null ? String.valueOf(body.get("reason")) : "";
        return Result.success(ecosystemService.resolveReplayReceipt(runId, replayId, targetState, reason, actorId, role));
    }

    @ExceptionHandler(EtlFlowException.class)
    public ResponseEntity<Result<?>> handleEtlError(EtlFlowException ex) {
        if (ex.isReplayClaimBlocked()) {
            return ResponseEntity.status(ex.getStatus()).body(new Result<>(ex.getStatus(), ex.getCode(),
                    Collections.singletonMap("replayClaimed", false), "etl.error." + ex.getCode()));
        }
        return ResponseEntity.status(ex.getStatus())
                .body(Result.localizedFail(ex.getStatus(), ex.getCode(), "etl.error." + ex.getCode()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<?>> handleIllegalArgument(IllegalArgumentException ex) {
        return ResponseEntity.status(400)
                .body(Result.localizedFail(400, "ETL_INVALID_ARGUMENT", "etl.error.ETL_INVALID_ARGUMENT"));
    }

    private static long requireActor(HttpServletRequest request) {
        if (request == null) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        Object actor = request.getAttribute("userId");
        if (!(actor instanceof Number) || ((Number) actor).longValue() < 1L) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        return ((Number) actor).longValue();
    }

    private static String requireRole(HttpServletRequest request) {
        if (request == null) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        Object role = request.getAttribute("role");
        if (!(role instanceof String) || ((String) role).trim().isEmpty()) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        return ((String) role).trim();
    }
}
