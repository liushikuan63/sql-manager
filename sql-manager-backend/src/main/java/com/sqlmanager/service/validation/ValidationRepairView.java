package com.sqlmanager.service.validation;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** Public repair evidence contains the bounded typed changes and no connection configuration. */
@Data
public class ValidationRepairView {
    private String id;
    private Long reportId;
    private Long taskId;
    private Long executionGeneration;
    private String status;
    private String targetState;
    private String createTime;
    private String updateTime;
    private int sourceRows;
    private int targetRows;
    private int rowLimit;
    private int changeLimit;
    private List<ValidationRepairManifest.Column> columns;
    private List<ValidationRepairManifest.Change> changes;
    private Map<String, Object> result;
}
