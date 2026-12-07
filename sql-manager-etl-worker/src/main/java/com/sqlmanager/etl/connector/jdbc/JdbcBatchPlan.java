package com.sqlmanager.etl.connector.jdbc;

import java.util.HashSet;
import java.util.List;

/** Immutable, SQL-script-free execution input. Mappings define the output column order. */
public record JdbcBatchPlan(JdbcTable source, JdbcTable target, List<Mapping> mappings,
                            JdbcPredicate predicate, JdbcBudgets budgets) {
    public record Mapping(String source, String target) {
        public Mapping {
            if (source == null || source.isBlank() || target == null || target.isBlank()) {
                throw new IllegalArgumentException("INVALID_MAPPING");
            }
        }
    }

    public JdbcBatchPlan {
        if (source == null || target == null || mappings == null || mappings.isEmpty()
                || predicate == null || budgets == null || source.primaryKey().isEmpty()) {
            throw new IllegalArgumentException("INVALID_PLAN");
        }
        mappings = List.copyOf(mappings);
        HashSet<String> targets = new HashSet<>();
        for (Mapping mapping : mappings) {
            if (!targets.add(mapping.target()) || source.recordSchema().field(mapping.source()).type()
                    != target.recordSchema().field(mapping.target()).type()) {
                throw new IllegalArgumentException("INVALID_MAPPING");
            }
        }
        if (!predicate.schema().equals(source.recordSchema())) throw new IllegalArgumentException("INVALID_PREDICATE");
    }
}
