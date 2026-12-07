package com.sqlmanager.service.validation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** Server-only typed payload. Display-oriented validation details never become executable input. */
@Data
public class ValidationRepairManifest {
    private int version = 1;
    private Long reportId;
    private Long taskId;
    private Long executionGeneration;
    private String configurationHash;
    private String sourceHash;
    private String targetHash;
    private String primaryKey;
    private List<Column> columns = new ArrayList<>();
    private List<Change> changes = new ArrayList<>();
    private int sourceRows;
    private int targetRows;

    @Data
    public static class Column {
        private String name;
        private int jdbcType;
        private int precision;
        private int scale;
        private Integer charMaxLength;
        private boolean nullable;
        private boolean primaryKey;
    }

    @Data
    public static class Cell {
        private String type;
        private String value;
    }

    @Data
    public static class Change {
        private String key;
        private String operation;
        private List<Cell> before;
        private List<Cell> after;
    }
}
