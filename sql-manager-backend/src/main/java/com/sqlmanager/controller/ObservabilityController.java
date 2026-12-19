package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.service.observability.ObservabilityService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * P6 Observability REST API: SSE live logs, Prometheus metrics, trends, and cross-job DAG.
 */
@RestController
@RequestMapping("/observability")
public class ObservabilityController {

    private final ObservabilityService observabilityService;

    public ObservabilityController(ObservabilityService observabilityService) {
        this.observabilityService = observabilityService;
    }

    @GetMapping(value = "/runs/{runId}/logs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRunLogs(
            @PathVariable String runId,
            @org.springframework.web.bind.annotation.RequestParam(value = "afterSeq", required = false, defaultValue = "0") long afterSeq) {
        return observabilityService.subscribeRunLogs(runId, afterSeq);
    }

    @GetMapping("/runs/{runId}/logs")
    public Result<List<Map<String, Object>>> listRunLogs(
            @PathVariable String runId,
            @org.springframework.web.bind.annotation.RequestParam(value = "afterSeq", required = false, defaultValue = "0") long afterSeq) {
        return Result.success(observabilityService.getRunLogs(runId, afterSeq));
    }

    @PostMapping("/runs/{runId}/logs")
    @RequireRoles({"ADMIN", "DBA"})
    public Result<Map<String, Object>> publishRunLog(
            @PathVariable String runId,
            @RequestBody Map<String, Object> body) {
        String level = body.get("level") == null ? "INFO" : String.valueOf(body.get("level"));
        String nodeId = body.get("nodeId") == null ? "" : String.valueOf(body.get("nodeId"));
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message"));
        return Result.success(observabilityService.publishRunLog(runId, level, nodeId, message));
    }

    @GetMapping(value = "/metrics/prometheus", produces = "text/plain; version=0.0.4; charset=utf-8")
    public String prometheusMetrics() {
        return observabilityService.buildPrometheusMetrics();
    }

    @GetMapping("/dashboard/trends")
    public Result<Map<String, Object>> dashboardTrends() {
        return Result.success(observabilityService.getDashboardTrends());
    }

    @GetMapping("/trends/timeseries")
    public Result<Map<String, Object>> timeseriesTrends(
            @org.springframework.web.bind.annotation.RequestParam(value = "range", required = false, defaultValue = "24h") String range,
            @org.springframework.web.bind.annotation.RequestParam(value = "bucket", required = false, defaultValue = "1h") String bucket) {
        return Result.success(observabilityService.getTimeseriesTrends(range, bucket));
    }

    @GetMapping("/schedules/dag")
    public Result<Map<String, Object>> scheduleDag() {
        return Result.success(observabilityService.getScheduleDag());
    }
}
