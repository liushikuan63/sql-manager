package com.sqlmanager.service.validation;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Stable API view. Clients never need to inspect the storage envelope in diffDetail. */
@Data
public class ValidationReportView {
    private Long id;
    private Long reportId;
    private Long jobId;
    private Long taskId;
    private Integer checkType;
    private Integer result;
    private Long srcCount;
    private Long destCount;
    private Long diffCount;
    private Long durationMs;
    private LocalDateTime createTime;
    private String diffDetail;
    private String status;
    private String errorKey;
    private String startedAt;
    private String finishedAt;
    private boolean legacy;
    private Map<String, Object> scope;
    private Map<String, Object> coverage;
    private List<Map<String, Object>> details;
}
