package com.sqlmanager.service.validation;

import lombok.Data;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
public class ValidationEnvelope {
    private int version = 1;
    private String kind = "VALIDATION_JOB";
    private String status;
    private Map<String, Object> scope = new LinkedHashMap<>();
    private Map<String, Object> coverage = new LinkedHashMap<>();
    private List<Map<String, Object>> details = new ArrayList<>();
    private String errorKey;
    private String startedAt;
    private String finishedAt;
}
