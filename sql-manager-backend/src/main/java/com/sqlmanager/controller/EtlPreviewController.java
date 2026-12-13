package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlPreviewService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Enumeration;

@RestController
@RequestMapping("/etl/flows/{flowId}/previews")
@RequireRoles({"ADMIN", "DBA"})
public class EtlPreviewController {
    private final EtlPreviewService previews;
    private final RuntimeExecutionGate gate;

    public EtlPreviewController(EtlPreviewService previews, RuntimeExecutionGate gate) {
        this.previews = previews;
        this.gate = gate;
    }

    @PostMapping(consumes = "application/json")
    public ResponseEntity<Result<?>> create(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        role(request);
        String idempotencyKey = key(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "expectedRevision", "nodeId", "budgets");
        long expectedRevision = EtlGraphContract.integer(body, "expectedRevision", 1, Long.MAX_VALUE);
        String nodeId = EtlGraphContract.text(body, "nodeId", 128, false);
        JsonNode budgets = body.has("budgets") ? body.get("budgets") : null;
        ObjectNode created = previews.createPreview(actor, flowId, expectedRevision, nodeId, budgets, idempotencyKey);
        return ResponseEntity.status(202).body(Result.success(created));
    }

    @GetMapping("/{previewId}")
    public Result<?> get(@PathVariable String flowId, @PathVariable String previewId, HttpServletRequest request) {
        gate.assertReady();
        return Result.success(previews.getPreview(actor(request), role(request), flowId, previewId));
    }

    @PostMapping(value = "/{previewId}/cancel", consumes = "application/json")
    public Result<?> cancel(@PathVariable String flowId, @PathVariable String previewId,
                            HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        String role = role(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body);
        return Result.success(previews.cancelPreview(actor, role, flowId, previewId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> rejected(Exception error) {
        int status;
        String code;
        if (error instanceof EtlFlowException) {
            status = ((EtlFlowException) error).getStatus();
            code = ((EtlFlowException) error).getCode();
        } else if (error instanceof EtlGraphContract.ContractException) {
            code = ((EtlGraphContract.ContractException) error).getCode();
            status = "ETL_REQUEST_TOO_LARGE".equals(code) ? 413
                    : ("ETL_INVALID_JSON".equals(code) || "ETL_INVALID_UTF8".equals(code) ? 400 : 422);
        } else {
            status = gate.isReady() ? 500 : 503;
            code = status == 503 ? "ETL_RUNTIME_UNAVAILABLE" : "ETL_INTERNAL_ERROR";
        }
        return ResponseEntity.status(status).body(Result.localizedFail(status, code, "etl.error." + code));
    }

    private static long actor(HttpServletRequest request) {
        Object actor = request.getAttribute("userId");
        if (!(actor instanceof Long) || (Long) actor < 1L) throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        return (Long) actor;
    }

    private static String role(HttpServletRequest request) {
        Object role = request.getAttribute("role");
        if (!(role instanceof String) || !("ADMIN".equals(role) || "DBA".equals(role))) {
            throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        }
        return (String) role;
    }

    private static String key(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders("Idempotency-Key");
        String value = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements() || value == null || !value.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new EtlFlowException("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        }
        return value;
    }
}
