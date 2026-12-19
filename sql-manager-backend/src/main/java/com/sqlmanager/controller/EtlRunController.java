package com.sqlmanager.controller;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlArtifactAccessService;
import com.sqlmanager.service.etl.EtlArtifactFormat;
import com.sqlmanager.service.etl.EtlCheckpointService;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlParameterContract;
import com.sqlmanager.service.etl.EtlRunService;
import com.sqlmanager.service.etl.EtlRunEvidenceService;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlRejectArtifactAccessService;
import com.sqlmanager.config.RequireRoles;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import java.util.Map;
import java.util.LinkedHashMap;

@RestController
@RequestMapping("/etl")
@RequireRoles({"ADMIN", "DBA"})
public class EtlRunController {
    private final EtlRunService runs;
    private final EtlArtifactAccessService artifacts;
    private final RuntimeExecutionGate gate;
    private final EtlRejectArtifactAccessService rejectArtifacts;
    private EtlCheckpointService checkpoints;
    private EtlRunEvidenceService evidence;
    private EtlFlowStore store;
    private com.sqlmanager.service.etl.EtlReconcileService reconcileService;

    public EtlRunController(EtlRunService runs, EtlArtifactAccessService artifacts, RuntimeExecutionGate gate,
                            EtlRejectArtifactAccessService rejectArtifacts) {
        this.runs = runs;
        this.artifacts = artifacts;
        this.gate = gate;
        this.rejectArtifacts = rejectArtifacts;
    }

    @PostMapping(value = "/flows/{flowId}/runs", consumes = "application/json")
    public ResponseEntity<Result<?>> create(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "versionId", EtlParameterContract.FIELD);
        String versionId = EtlGraphContract.text(body, "versionId", 36, false);
        JsonNode overrides = body.has(EtlParameterContract.FIELD) ? body.get(EtlParameterContract.FIELD) : null;
        return ResponseEntity.status(202).body(Result.success(
                runs.createRun(actor, flowId, versionId, key(request), overrides)));
    }

    @GetMapping("/runs/{runId}/parameters")
    public Result<?> parameters(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return new ExplicitDataResult<>(runs.runParameters(runId));
    }

    @PostMapping(value = "/runs/{runId}/cancel", consumes = "application/json")
    public Result<?> cancel(@PathVariable String runId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        actor(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body);
        return Result.success(runs.cancel(runId));
    }

    @PostMapping(value = "/runs/{runId}/rerun", consumes = "application/json")
    public ResponseEntity<Result<?>> rerun(@PathVariable String runId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        String idempotencyKey = key(request);
        if (request.getContentLength() > 0) {
            // A rerun body carries no caller-controlled identity: version, snapshot and parameters
            // are the original run's frozen values, so only an empty JSON object is accepted.
            EtlGraphContract.fields(EtlGraphContract.readObject(request.getInputStream()));
        }
        return ResponseEntity.status(202).body(Result.success(runs.rerun(actor, runId, idempotencyKey)));
    }

    @PostMapping(value = "/runs/{runId}/supersede", consumes = "application/json")
    public ResponseEntity<Result<?>> supersede(@PathVariable String runId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actorId = actor(request);
        String idempotencyKey = key(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "versionId", "relation", EtlParameterContract.FIELD);
        String versionId = EtlGraphContract.text(body, "versionId", 36, false);
        String relation = EtlGraphContract.text(body, "relation", 32, false);
        JsonNode parameters = body.has(EtlParameterContract.FIELD) ? body.get(EtlParameterContract.FIELD) : null;
        Map<String, Object> result = runs.supersede(actorId, runId, versionId, parameters, relation, idempotencyKey);
        if ("PENDING".equals(result.get("status"))) {
            ObjectNode data = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("linkId", String.valueOf(result.get("id"))).put("status", "PENDING");
            return ResponseEntity.status(409).body(new Result<>(409, "原运行仍占用目标。", data,
                    "etl.error.ETL_TARGET_RESERVED_BY_UNKNOWN"));
        }
        return ResponseEntity.status(202).body(Result.success(result));
    }

    /** EXP-13C: read-only checkpoint of one source node; 404 when the node never committed. */
    @GetMapping("/flows/{flowId}/versions/{versionId}/sources/{nodeId}/checkpoint")
    public Result<?> flowCheckpoint(@PathVariable String flowId, @PathVariable String versionId,
                                    @PathVariable String nodeId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return new ExplicitDataResult<>(checkpoint().flowCheckpoint(flowId, versionId, nodeId));
    }

    /** EXP-13C: read-only checkpoint view of one run (loaded cursor + this run's committed cursor). */
    @GetMapping("/runs/{runId}/checkpoint")
    public Result<?> runCheckpoint(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return new ExplicitDataResult<>(checkpoint().runCheckpoint(runId));
    }

    /** Optional so tests and deployments that never read checkpoints keep the existing wiring. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCheckpointService(EtlCheckpointService value) { this.checkpoints = value; }

    private EtlCheckpointService checkpoint() {
        if (checkpoints == null) throw new EtlFlowException("ETL_CHECKPOINT_UNAVAILABLE", 503);
        return checkpoints;
    }

    /** EXP-16A: read-only target evidence of one run. */
    @GetMapping("/runs/{runId}/evidence")
    public Result<?> evidence(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return new ExplicitDataResult<>(evidenceService().list(runId));
    }

    /** EXP-16A: explicit RECHECK observation; the evidence row is the idempotency record. */
    @PostMapping(value = "/runs/{runId}/evidence/observe", consumes = "application/json")
    public ResponseEntity<Result<?>> observe(@PathVariable String runId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        actor(request);
        String key = key(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "phase");
        if (!"RECHECK".equals(EtlGraphContract.text(body, "phase", 16, false))) {
            throw new EtlFlowException("ETL_EVIDENCE_INVALID", 422);
        }
        return ResponseEntity.status(202).body(Result.success(evidenceService().observe(actor(request), key, runId, "RECHECK")));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvidenceService(EtlRunEvidenceService value) { this.evidence = value; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFlowStore(EtlFlowStore value) { this.store = value; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReconcileService(com.sqlmanager.service.etl.EtlReconcileService value) { this.reconcileService = value; }

    /** R8-B12: Durable post-run reconciliation report bound to runId. */
    @GetMapping("/runs/{runId}/reconciliation")
    public Result<?> getReconciliation(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        if (reconcileService == null) throw new EtlFlowException("ETL_RECONCILE_UNAVAILABLE", 503);
        return new ExplicitDataResult<>(reconcileService.getReport(runId));
    }

    /** R8-B12: Trigger post-run reconciliation on demand for a run. */
    @PostMapping("/runs/{runId}/reconciliation")
    public Result<?> triggerReconciliation(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        if (reconcileService == null) throw new EtlFlowException("ETL_RECONCILE_UNAVAILABLE", 503);
        return Result.success(reconcileService.reconcileRun(runId));
    }

    @PostMapping(value = "/runs/{runId}/reconcile", consumes = "application/json")
    public Result<?> reconcile(@PathVariable String runId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actorId = actor(request);
        String idempotencyKey = key(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "evidenceId", "decision", "expectedGeneration");
        String evidenceId = EtlGraphContract.text(body, "evidenceId", 64, false);
        String decision = EtlGraphContract.text(body, "decision", 32, false);
        long generation = EtlGraphContract.integer(body, "expectedGeneration", 1, Long.MAX_VALUE);
        if (store == null) throw new EtlFlowException("ETL_EVIDENCE_UNAVAILABLE", 503);
        return Result.success(store.reconcileRun(actorId, runId, generation, evidenceId, decision, idempotencyKey));
    }

    private EtlRunEvidenceService evidenceService() {
        if (evidence == null) throw new EtlFlowException("ETL_EVIDENCE_UNAVAILABLE", 503);
        return evidence;
    }

    @GetMapping("/runs/{runId}/artifacts")
    public Result<?> artifacts(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        return Result.success(artifacts.list(runId, actor(request), role(request)));
    }

    @GetMapping("/runs/{runId}/artifacts/{artifactId}/download")
    public ResponseEntity<InputStreamResource> download(@PathVariable String runId, @PathVariable String artifactId,
                                                        HttpServletRequest request) {
        gate.assertReady();
        EtlArtifactAccessService.Download download = artifacts.open(runId, artifactId, actor(request), role(request));
        ObjectNode metadata = download.getMetadata();
        EtlArtifactFormat format = EtlArtifactFormat.fromName(metadata.path("format").asText());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(format.contentType()))
                .contentLength(metadata.path("sizeBytes").longValue())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + metadata.path("artifactId").asText() + format.extension() + "\"")
                .body(new InputStreamResource(download.getContent()));
    }

    @GetMapping("/runs/{runId}/reject-artifact")
    public Result<?> rejectArtifact(@PathVariable String runId, HttpServletRequest request) {
        gate.assertReady();
        return new ExplicitDataResult<>(rejectArtifacts.read(runId, actor(request), role(request)));
    }

    /** Preserves explicit data:null under spring.jackson.default-property-inclusion=non_null. */
    private static final class ExplicitDataResult<T> extends Result<T> {
        ExplicitDataResult(T data) {
            super(0, "操作成功", data, "result.success");
        }

        @Override
        @JsonInclude(JsonInclude.Include.ALWAYS)
        public T getData() {
            return super.getData();
        }
    }

    @GetMapping("/runs/{runId}/reject-artifact/{artifactId}/download")
    public ResponseEntity<InputStreamResource> downloadRejectArtifact(@PathVariable String runId,
            @PathVariable String artifactId, HttpServletRequest request) {
        gate.assertReady();
        EtlRejectArtifactAccessService.Download download = rejectArtifacts.open(runId, artifactId, actor(request), role(request));
        ObjectNode metadata = download.getMetadata();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson;charset=UTF-8"))
                .contentLength(metadata.path("sizeBytes").longValue())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + metadata.path("artifactId").asText() + ".ndjson\"")
                .body(new InputStreamResource(download.getContent()));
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
