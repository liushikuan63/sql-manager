package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlPreviewCompiler;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;

/**
 * Unsaved ETL draft validation and read-only preview preflight compilation.
 * Never persists state, never executes sink writes, and always enforces the runtime gate.
 */
@RestController
@RequestMapping("/etl/drafts")
@RequireRoles({"ADMIN", "DBA"})
public class EtlDraftDiagnosticsController {
    private final EtlPreviewCompiler previewCompiler;
    private final RuntimeExecutionGate gate;

    public EtlDraftDiagnosticsController(EtlPreviewCompiler previewCompiler, RuntimeExecutionGate gate) {
        this.previewCompiler = previewCompiler;
        this.gate = gate;
    }

    @PostMapping(value = "/validate", consumes = "application/json")
    public Result<ObjectNode> validateDraft(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "definition");
        return Result.success(previewCompiler.validateDraftSummary(body.get("definition")));
    }

    @PostMapping(value = "/preview-compile", consumes = "application/json")
    public Result<ObjectNode> previewCompile(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "definition", "nodeId", "budgets");
        JsonNode definition = body.get("definition");
        if (definition == null || !definition.isObject()) {
            throw new EtlFlowException("ETL_INVALID_DEFINITION", 422);
        }
        String nodeId = EtlGraphContract.text(body, "nodeId", 128, false);
        JsonNode budgets = body.has("budgets") ? body.get("budgets") : null;
        ObjectNode summary = previewCompiler.compileSummary(definition, nodeId, budgets);
        return Result.success(summary);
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
}
