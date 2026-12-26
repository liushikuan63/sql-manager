package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlScheduleService;
import com.sqlmanager.service.etl.EtlScheduleStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Durable ETL schedule definition, dependency, backfill and enable/disable API. */
@RestController
@RequestMapping("/etl/schedules")
public class EtlScheduleController {
    private final EtlScheduleStore store;
    private final EtlScheduleService schedules;
    private final RuntimeExecutionGate gate;

    public EtlScheduleController(EtlScheduleStore store, EtlScheduleService schedules, RuntimeExecutionGate gate) {
        this.store = store;
        this.schedules = schedules;
        this.gate = gate;
    }

    @GetMapping
    public Result<?> list(@RequestParam(defaultValue = "1") int page,
                          @RequestParam(defaultValue = "20") int pageSize,
                          @RequestParam(defaultValue = "") String query) {
        gate.assertReady();
        if (query != null && query.length() > 120) { throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400); }
        return Result.success(store.list(page, pageSize, query));
    }

    @GetMapping("/topology")
    public Result<?> topology() {
        gate.assertReady();
        return Result.success(store.topology());
    }

    @GetMapping("/{id}")
    public Result<?> get(@PathVariable String id) {
        gate.assertReady();
        return Result.success(store.get(id));
    }

    @PostMapping(consumes = "application/json")
    @RequireRoles({"ADMIN", "DBA"})
    public ResponseEntity<Result<?>> create(HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "name", "flowId", "versionId", "cronExpr", "timezone", "parameters",
                "misfirePolicy", "misfireGraceSeconds", "maxCatchupSlots", "overlapPolicy", "enabled", "retryPolicy");
        String name = EtlGraphContract.text(body, "name", 120, false);
        String flowId = EtlGraphContract.text(body, "flowId", 36, false);
        String versionId = EtlGraphContract.text(body, "versionId", 36, false);
        String cronExpr = EtlGraphContract.text(body, "cronExpr", 128, false);
        String timezone = EtlGraphContract.text(body, "timezone", 64, false);
        JsonNode parameters = body.has("parameters") ? body.get("parameters") : null;
        String misfirePolicy = body.has("misfirePolicy")
                ? EtlGraphContract.text(body, "misfirePolicy", 16, false) : null;
        long misfireGraceSeconds = body.has("misfireGraceSeconds")
                ? EtlGraphContract.integer(body, "misfireGraceSeconds", 0, 86400) : 60L;
        int maxCatchupSlots = body.has("maxCatchupSlots")
                ? (int) EtlGraphContract.integer(body, "maxCatchupSlots", 1, 100) : 10;
        String overlapPolicy = body.has("overlapPolicy")
                ? EtlGraphContract.text(body, "overlapPolicy", 16, false) : null;
        boolean enabled = !body.has("enabled") || enabled(body);
        Map<String, Object> created = store.create(actor, name, flowId, versionId, cronExpr, timezone, parameters,
                misfirePolicy, misfireGraceSeconds, maxCatchupSlots, overlapPolicy, enabled, body.get("retryPolicy"));
        return ResponseEntity.status(201).body(Result.success(created));
    }

    @PostMapping("/{id}/enable")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<?> enable(@PathVariable String id, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return Result.success(store.setEnabled(id, true));
    }

    @PostMapping("/{id}/disable")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<?> disable(@PathVariable String id, HttpServletRequest request) {
        gate.assertReady();
        actor(request);
        return Result.success(store.setEnabled(id, false));
    }

    @GetMapping("/{id}/dependencies")
    public Result<?> dependencies(@PathVariable String id) {
        gate.assertReady();
        return Result.success(store.dependencies(id));
    }

    @PutMapping("/{id}/dependencies")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<?> replaceDependencies(@PathVariable String id, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "upstreamScheduleIds", "existingSlotAction", "expectedVersion");
        if (!body.has("existingSlotAction") && !body.has("expectedVersion")) {
            return Result.success(store.replaceDependencies(actor, id, upstream(body)));
        }
        if (!body.path("upstreamScheduleIds").isArray() || !body.path("expectedVersion").isTextual()
                || !body.path("expectedVersion").asText().matches("[A-Za-z0-9_-]{43}")) {
            throw new EtlFlowException("ETL_SCHEDULE_INVALID", 422);
        }
        String action = body.has("existingSlotAction")
                ? EtlGraphContract.text(body, "existingSlotAction", 8, false) : "PAUSE";
        if (!"PAUSE".equals(action) && !"CANCEL".equals(action) && !"RELEASE".equals(action)) {
            throw new EtlFlowException("ETL_SCHEDULE_INVALID", 422);
        }
        return Result.success(store.replaceDependencies(actor, id, upstream(body), action,
                body.get("expectedVersion").textValue()));
    }

    @PostMapping("/{id}/backfill")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<?> backfill(@PathVariable String id, HttpServletRequest request) throws IOException {
        gate.assertReady();
        long actor = actor(request);
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream());
        EtlGraphContract.fields(body, "from", "to", "dryRun");
        boolean dryRun = false;
        if (body.has("dryRun")) {
            if (!body.get("dryRun").isBoolean()) {
                throw new EtlFlowException("ETL_SCHEDULE_BACKFILL_INVALID", 422);
            }
            dryRun = body.get("dryRun").booleanValue();
        }
        String from = range(body, "from");
        String to = range(body, "to");
        return Result.success(dryRun
                ? schedules.backfill(actor, id, from, to, true)
                : schedules.backfill(actor, id, from, to));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> rejected(Exception error) {
        int status;
        String code;
        if (error instanceof EtlFlowException) {
            status = ((EtlFlowException) error).getStatus();
            code = ((EtlFlowException) error).getCode();
        } else if (error instanceof EtlGraphContract.ContractException) {
            String contractCode = ((EtlGraphContract.ContractException) error).getCode();
            if ("ETL_REQUEST_TOO_LARGE".equals(contractCode)) { status = 413; code = contractCode; }
            else if ("ETL_INVALID_JSON".equals(contractCode) || "ETL_INVALID_UTF8".equals(contractCode)) {
                status = 400; code = contractCode;
            } else { status = 422; code = "ETL_SCHEDULE_INVALID"; }
        } else {
            status = gate.isReady() ? 500 : 503;
            code = status == 503 ? "ETL_RUNTIME_UNAVAILABLE" : "ETL_INTERNAL_ERROR";
        }
        return ResponseEntity.status(status).body(Result.localizedFail(status, code, "etl.error." + code));
    }

    private static long actor(HttpServletRequest request) {
        Object actor = request.getAttribute("userId");
        if (!(actor instanceof Long) || (Long) actor < 1L) { throw new EtlFlowException("ETL_AUTH_REQUIRED", 401); }
        return (Long) actor;
    }

    /** null or an absent array is the empty set; the store still enforces UUID, dedupe and the cap. */
    private static List<String> upstream(ObjectNode body) {
        JsonNode value = body.get("upstreamScheduleIds");
        if (value == null || value.isNull()) { return Collections.emptyList(); }
        if (!value.isArray() || value.size() > 32) { throw new EtlFlowException("ETL_SCHEDULE_INVALID", 422); }
        List<String> ids = new ArrayList<>();
        for (JsonNode element : value) {
            if (!element.isTextual()) { throw new EtlFlowException("ETL_SCHEDULE_INVALID", 422); }
            ids.add(element.textValue());
        }
        return ids;
    }

    /** A missing or non-textual range endpoint is a backfill format error, not a generic contract error. */
    private static String range(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.textValue().length() > 64) {
            throw new EtlFlowException("ETL_SCHEDULE_BACKFILL_INVALID", 422);
        }
        return value.textValue();
    }

    private static boolean enabled(ObjectNode body) {
        JsonNode value = body.get("enabled");
        if (value == null || !value.isBoolean()) { throw new EtlFlowException("ETL_SCHEDULE_INVALID", 422); }
        return value.booleanValue();
    }
}
