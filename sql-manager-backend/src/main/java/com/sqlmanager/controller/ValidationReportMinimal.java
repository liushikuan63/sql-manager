package com.sqlmanager.controller;

import com.sqlmanager.service.validation.ValidationReportView;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal validation report for VIEWER members (EXP-15A): no diff detail, scope, coverage,
 * diagnostic stack or error text — only the counters and the outcome.
 */
final class ValidationReportMinimal {

    private ValidationReportMinimal() {
    }

    static Map<String, Object> of(ValidationReportView view) {
        Map<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("reportId", view.getReportId());
        minimal.put("taskId", view.getTaskId());
        minimal.put("checkType", view.getCheckType());
        minimal.put("result", view.getResult());
        minimal.put("srcCount", view.getSrcCount());
        minimal.put("destCount", view.getDestCount());
        minimal.put("diffCount", view.getDiffCount());
        minimal.put("durationMs", view.getDurationMs());
        minimal.put("createTime", view.getCreateTime());
        minimal.put("status", view.getStatus());
        return minimal;
    }
}
