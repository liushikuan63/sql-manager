package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.RecordSchema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Frozen generic-record input and JDBC target; no source table, key, connection or SQL is required. */
public record RecordJdbcPlan(RecordSchema sourceSchema, JdbcTable target,
                             List<JdbcBatchPlan.Mapping> mappings, JdbcBudgets budgets,
                             WriteMode writeMode) {
    /** EXP-13B: the only target write modes; INSERT remains the default for every older caller. */
    public enum WriteMode { INSERT, UPSERT, DELETE_MARKED }

    public RecordJdbcPlan(RecordSchema sourceSchema, JdbcTable target,
                          List<JdbcBatchPlan.Mapping> mappings, JdbcBudgets budgets) {
        this(sourceSchema, target, mappings, budgets, WriteMode.INSERT);
    }

    public RecordJdbcPlan {
        if (sourceSchema == null || sourceSchema.size() == 0 || sourceSchema.size() > 1024
                || target == null || mappings == null || mappings.isEmpty() || budgets == null
                || writeMode == null) {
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
        // UPSERT and DELETE_MARKED address a target row by its full primary key; a partial key
        // would silently overwrite or delete the wrong row.
        if (writeMode != WriteMode.INSERT && !targets.containsAll(target.primaryKey())) {
            throw new IllegalArgumentException("INVALID_MAPPING");
        }
        mappings = List.copyOf(snapshot);
    }

    /** Ascending index of each target primary key inside the mapped output list. */
    public int[] primaryKeyIndexes() {
        int[] indexes = new int[target.primaryKey().size()];
        for (int key = 0; key < indexes.length; key++) {
            String name = target.primaryKey().get(key);
            indexes[key] = -1;
            for (int index = 0; index < mappings.size(); index++) {
                if (mappings.get(index).target().equals(name)) { indexes[key] = index; break; }
            }
            if (indexes[key] < 0) throw new IllegalStateException("INVALID_MAPPING");
        }
        return indexes;
    }

    /** True when the mapped output covers every target primary key. */
    public boolean completePrimaryKey() {
        Set<String> mapped = new HashSet<>();
        for (JdbcBatchPlan.Mapping mapping : mappings) mapped.add(mapping.target());
        return mapped.containsAll(target.primaryKey());
    }
}
