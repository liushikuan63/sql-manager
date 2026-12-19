package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.ManagementSchemaManager;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlRunService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Read-only runtime observability endpoint exposing ETL worker pool capacity,
 * management schema version, runtime gate readiness, and notification channel mode.
 * Never exposes secrets, URLs, credentials, or host paths.
 */
@RestController
@RequestMapping("/etl/runtime")
@RequireRoles({"ADMIN", "DBA", "VIEWER"})
public class EtlRuntimeMetricsController {
    private final EtlRunService runService;
    private final RuntimeExecutionGate gate;
    private final Environment environment;
    private final JdbcTemplate jdbc;

    @Autowired
    public EtlRuntimeMetricsController(EtlRunService runService, RuntimeExecutionGate gate,
                                       Environment environment,
                                       @Autowired(required = false) JdbcTemplate jdbc) {
        this.runService = runService;
        this.gate = gate;
        this.environment = environment;
        this.jdbc = jdbc;
    }

    @GetMapping("/metrics")
    public Result<Map<String, Object>> metrics() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runtimeReady", gate.isReady());
        data.put("gateState", gate.getStateDescription());
        data.put("schemaVersion", readSchemaVersion());
        data.put("maxSupportedSchemaVersion", ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION);
        String channel = environment.getProperty("sql-manager.etl.notify.channel", "LOG").trim().toUpperCase(Locale.ROOT);
        data.put("notifyChannel", channel);
        data.put("webhookConfigured", "WEBHOOK".equals(channel)
                && !environment.getProperty("sql-manager.etl.notify.webhook-url", "").trim().isEmpty());
        data.put("worker", runService != null ? runService.runtimeSnapshot() : new LinkedHashMap<>());
        return Result.success(data);
    }

    private Integer readSchemaVersion() {
        if (jdbc == null) {
            return ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION;
        }
        try {
            return jdbc.queryForObject(
                    "SELECT schema_version FROM t_management_schema_version WHERE scope = 'management'",
                    Integer.class);
        } catch (Exception ignored) {
            return null;
        }
    }
}
