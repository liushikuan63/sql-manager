package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.ValueType;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecordJdbcPlanTest {
    private static final RecordSchema SOURCE = new RecordSchema(List.of(
            new FieldDefinition("number", ValueType.INT64, false), new FieldDefinition("text", ValueType.STRING, true)));
    private static final JdbcTable TARGET = new JdbcTable(JdbcDialect.POSTGRESQL16, "public", "destination", List.of(
            new JdbcColumn(new FieldDefinition("id", ValueType.INT64, false), Types.BIGINT, "int8", 19, 0, false),
            new JdbcColumn(new FieldDefinition("v", ValueType.STRING, false), Types.VARCHAR, "varchar", 200, 0, false)), List.of());
    private static final List<JdbcBatchPlan.Mapping> MAP = List.of(
            new JdbcBatchPlan.Mapping("text", "v"), new JdbcBatchPlan.Mapping("number", "id"));

    @Test void acceptsGenericSchemaWithNoSourceTablePrimaryKeyOrConnectionAndFreezesOrder() {
        ArrayList<JdbcBatchPlan.Mapping> mutable = new ArrayList<>(MAP);
        RecordJdbcPlan plan = new RecordJdbcPlan(SOURCE, TARGET, mutable, JdbcBudgets.defaults());
        mutable.clear();
        assertSame(SOURCE, plan.sourceSchema());
        assertEquals(MAP, plan.mappings());
        assertTrue(plan.target().primaryKey().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> plan.mappings().clear());
        // Nullable -> NOT NULL is deliberately value-checked by the sink, not guessed by the plan.
        assertTrue(plan.sourceSchema().field("text").nullable());
        assertFalse(plan.target().recordSchema().field("v").nullable());
    }

    @Test void permitsSubsetProjectionAndOneSourceFieldMappedToDistinctTargets() {
        JdbcTable target = new JdbcTable(TARGET.dialect(), TARGET.schema(), TARGET.table(), List.of(
                TARGET.columns().getFirst(),
                new JdbcColumn(new FieldDefinition("other", ValueType.INT64, true), Types.BIGINT, "int8", 19, 0, false)), List.of());
        List<JdbcBatchPlan.Mapping> mappings = List.of(new JdbcBatchPlan.Mapping("number", "id"),
                new JdbcBatchPlan.Mapping("number", "other"));
        assertEquals(mappings, new RecordJdbcPlan(SOURCE, target, mappings, JdbcBudgets.defaults()).mappings());
    }

    @Test void rejectsMissingAndEmptyPlanComponents() {
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(null, TARGET, MAP, JdbcBudgets.defaults()));
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(new RecordSchema(List.of()), TARGET, MAP, JdbcBudgets.defaults()));
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(SOURCE, null, MAP, JdbcBudgets.defaults()));
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(SOURCE, TARGET, null, JdbcBudgets.defaults()));
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(SOURCE, TARGET, List.of(), JdbcBudgets.defaults()));
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(SOURCE, TARGET, MAP, null));
    }

    @Test void rejectsUnknownCaseMismatchedDuplicateNullAndTypeChangingMappingsWithSafeCodes() {
        for (List<JdbcBatchPlan.Mapping> bad : List.of(
                List.of(new JdbcBatchPlan.Mapping("private missing source", "id")),
                List.of(new JdbcBatchPlan.Mapping("number", "private missing target")),
                List.of(new JdbcBatchPlan.Mapping("Number", "id")),
                List.of(new JdbcBatchPlan.Mapping("number", "ID")),
                List.of(new JdbcBatchPlan.Mapping("number", "v")),
                List.of(new JdbcBatchPlan.Mapping("number", "id"), new JdbcBatchPlan.Mapping("number", "id")),
                List.of(new JdbcBatchPlan.Mapping("number", "id"), new JdbcBatchPlan.Mapping("text", "v"),
                        new JdbcBatchPlan.Mapping("number", "id")),
                Arrays.asList((JdbcBatchPlan.Mapping) null))) {
            assertPlanCode("INVALID_MAPPING", () -> new RecordJdbcPlan(SOURCE, TARGET, bad, JdbcBudgets.defaults()));
        }
    }

    @Test void rejectsUnboundedSourceFieldCount() {
        RecordSchema wide = new RecordSchema(java.util.stream.IntStream.range(0, 1025)
                .mapToObj(i -> new FieldDefinition("f" + i, ValueType.INT64, false)).toList());
        assertPlanCode("INVALID_PLAN", () -> new RecordJdbcPlan(wide, TARGET,
                List.of(new JdbcBatchPlan.Mapping("f0", "id")), JdbcBudgets.defaults()));
    }

    private static void assertPlanCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(IllegalArgumentException.class, action).getMessage());
    }
}
