package com.sqlmanager.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import lombok.Data;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Versioned, credential-free migration input shared by preflight and checked creation. */
@Data
public class MigrationConfiguration {
    private int version = 1;
    /** Null for a new-project draft (ADMIN/DBA only); set to bind a preflight to an existing project. */
    private Long projectId;
    private Project project;
    private List<Task> tasks = new ArrayList<>();

    @Data
    public static class Project {
        private String name;
        private Long srcSourceId;
        private Long destSourceId;
        private String srcSchema;
        private String destSchema;
        private Integer createTableStrategy = 1;
        private Integer conflictStrategy = 1;
        private String description;

        public MigrationProject entity(Long userId) {
            MigrationProject project = new MigrationProject();
            project.setName(name); project.setSrcSourceId(srcSourceId); project.setDestSourceId(destSourceId);
            project.setSrcSchema(srcSchema); project.setDestSchema(destSchema);
            project.setCreateTableStrategy(createTableStrategy); project.setConflictStrategy(conflictStrategy);
            project.setDescription(description); project.setCreateBy(userId); project.setStatus(1);
            return project;
        }
    }

    @Data
    public static class Task {
        private String srcSchema;
        private String srcTable;
        private String destSchema;
        private String destTable;
        private Integer migrateMode = 3;
        private Integer batchSize = 10000;
        /** Zero and absent must serialize identically to v1 plans and persisted creation receipts. */
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        @JsonSetter(nulls = Nulls.FAIL)
        @JsonDeserialize(using = IntervalDeserializer.class)
        private int batchIntervalMs;
        private String whereCondition;
        private String timeField;
        private String timeStart;
        private String timeEnd;

        public MigrationTask entity(Long projectId) {
            MigrationTask task = new MigrationTask();
            task.setProjectId(projectId); task.setSrcSchema(srcSchema); task.setSrcTable(srcTable);
            task.setDestSchema(destSchema); task.setDestTable(destTable); task.setMigrateMode(migrateMode);
            task.setBatchSize(batchSize); task.setWhereCondition(whereCondition); task.setTimeField(timeField);
            task.setBatchIntervalMs(batchIntervalMs);
            task.setTimeStart(timeStart); task.setTimeEnd(timeEnd); task.setStatus(1);
            return task;
        }
    }

    // Jackson's default integer coercion truncates fractional values and accepts numeric strings.
    static class IntervalDeserializer extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Integer.class, "batchIntervalMs 必须为整数");
            }
            return parser.getIntValue();
        }
    }
}
