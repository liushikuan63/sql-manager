package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.RecordSchema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Frozen generic-record input and JDBC target; no source table, key, connection or SQL is required. */
public record RecordJdbcPlan(RecordSchema sourceSchema, JdbcTable target,
                             List<JdbcBatchPlan.Mapping> mappings, JdbcBudgets budgets) {
    public RecordJdbcPlan {
        if (sourceSchema == null || sourceSchema.size() == 0 || sourceSchema.size() > 1024
                || target == null || mappings == null || mappings.isEmpty() || budgets == null) {
            throw new IllegalArgumentException("INVALID_PLAN");
        }
        if (mappings.size() > target.columns().size()) throw new IllegalArgumentException("INVALID_MAPPING");
        List<JdbcBatchPlan.Mapping> snapshot = new ArrayList<>(mappings);
        HashSet<String> targets = new HashSet<>();
        RecordSchema targetSchema = target.recordSchema();
        for (JdbcBatchPlan.Mapping mapping : snapshot) {
            if (mapping == null || !targets.add(mapping.target())) throw new IllegalArgumentException("INVALID_MAPPING");
            try {
                if (sourceSchema.field(mapping.source()).type() != targetSchema.field(mapping.target()).type()) {
                    throw new IllegalArgumentException("INVALID_MAPPING");
                }
            } catch (IllegalArgumentException failure) {
                // Core schema diagnostics contain field names; this boundary exposes safe codes only.
                throw new IllegalArgumentException("INVALID_MAPPING");
            }
        }
        mappings = List.copyOf(snapshot);
    }
}
