package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcDecimalFixture;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.JdbcTable;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.StatefulChainSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end: a buffered budget breach surfaces as STATE_LIMIT_EXCEEDED, strictly before the
 * commit boundary, so the target is never reported COMMITTED or UNKNOWN.
 */
@Timeout(60)
class StateLimitExecutorTest {
    private static final JdbcBudgets BUDGETS = new JdbcBudgets(200, 10_000, 30, 65_536,
            JdbcBudgets.DEFAULT_BATCH_BYTES, 200);

    @Test void dedupBudgetBreachIsStateLimitExceededAndNeverCommits() throws Exception {
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(20, 4)) {
            fixture.seed(new BigDecimal("1.0000"), new BigDecimal("2.0000"), new BigDecimal("3.0000"));
            TransformChain chain = dedupChain(1);
            List<TypedRecord> delivered = new ArrayList<>();
            ExecutionResult result = execute(fixture, chain, delivered);
            assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
            assertEquals(FailureCode.STATE_LIMIT_EXCEEDED, result.code());
            // Pre-commit only: a budget breach can never be COMMITTED or UNKNOWN.
            assertTrue(result.targetState() == ExecutionResult.TargetState.NOT_STARTED
                            || result.targetState() == ExecutionResult.TargetState.ROLLED_BACK,
                    () -> "unexpected targetState " + result.targetState());
            assertEquals(0, result.committedRows());
            assertEquals(0, fixture.targetCommits());
            assertEquals(0, fixture.targetRows(), "no row may be committed after a budget breach");
            assertEquals(List.of(), delivered, "a breached buffer must not emit a partial prefix");
        }
    }

    @Test void dedupWithinBudgetCommitsEveryRetainedRow() throws Exception {
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(20, 4)) {
            fixture.seed(new BigDecimal("1.0000"), new BigDecimal("1.0000"), new BigDecimal("2.0000"));
            TransformChain chain = dedupChain(10);
            List<TypedRecord> delivered = new ArrayList<>();
            ExecutionResult result = execute(fixture, chain, delivered);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(FailureCode.NONE, result.code());
            assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
            assertEquals(2, result.batchedRows(), "one row per distinct key");
            assertEquals(2, fixture.values().size());
            // The destination column is NUMERIC(65,30), so compare numerically, not by scale.
            assertNumeric(List.of(new BigDecimal("1.0"), new BigDecimal("2.0")), fixture.values());
        }
    }

    @Test void sortedOutputIsCommittedInKeyOrder() throws Exception {
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(20, 4)) {
            fixture.seed(new BigDecimal("3.0000"), new BigDecimal("1.0000"), new BigDecimal("2.0000"));
            TransformChain chain = sortChain();
            List<TypedRecord> delivered = new ArrayList<>();
            ExecutionResult result = execute(fixture, chain, delivered);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            // Ordering is by `total`, so read the destination back in that same order.
            assertEquals(3, result.batchedRows());
            List<BigDecimal> ascending = new ArrayList<>(fixture.values());
            ascending.sort(BigDecimal::compareTo);
            assertNumeric(List.of(new BigDecimal("1.0"), new BigDecimal("2.0"), new BigDecimal("3.0")), ascending);
            List<BigDecimal> emitted = delivered.stream().map(row -> (BigDecimal) row.get("total")).toList();
            assertNumeric(List.of(new BigDecimal("1.0"), new BigDecimal("2.0"), new BigDecimal("3.0")), emitted);
        }
    }

    private static void assertNumeric(List<BigDecimal> expected, List<BigDecimal> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(0, expected.get(i).compareTo(actual.get(i)),
                    "expected " + expected.get(i) + " but was " + actual.get(i));
        }
    }

    private static ExecutionResult execute(JdbcDecimalFixture fixture, TransformChain chain,
                                           List<TypedRecord> delivered) throws Exception {
        JdbcTable frozen = fixture.sourceTable();
        RecordSource jdbc = new JdbcRecordSource(fixture.sourceConnection(), frozen,
                JdbcPredicate.parse("", frozen.recordSchema()), BUDGETS, fixture.hooks);
        ChainRecordSource transformed = new ChainRecordSource(jdbc, chain, fixture.hooks, System.nanoTime(), 30);
        RecordSource captured = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception {
                transformed.read(row -> { delivered.add(row); consumer.accept(row); });
            }
            public void close() throws Exception { transformed.close(); }
        };
        RecordJdbcPlan plan = new RecordJdbcPlan(chain.outputSchema(), fixture.targetTable(), List.of(
                new JdbcBatchPlan.Mapping("id", "id"), new JdbcBatchPlan.Mapping("total", "total")), BUDGETS);
        return new RecordJdbcExecutor().execute(captured, fixture.targetConnection(), plan, fixture.hooks);
    }

    /** DEDUP on `total` so the two equal amounts collapse into one retained row. */
    private static TransformChain dedupChain(int maxRows) throws Exception {
        ObjectNode mapConfig = mapConfig();
        ObjectNode dedupConfig = object();
        dedupConfig.putArray("keys").add("total");
        dedupConfig.put("keep", "FIRST");
        dedupConfig.put("maxRows", maxRows);
        return chain(mapConfig, dedupConfig);
    }

    private static TransformChain sortChain() throws Exception {
        ObjectNode mapConfig = mapConfig();
        ObjectNode sortConfig = object();
        sortConfig.putArray("keys").addObject().put("field", "total").put("direction", "ASC").put("nulls", "LAST");
        return chain(mapConfig, sortConfig);
    }

    private static ObjectNode mapConfig() {
        ObjectNode mapConfig = object();
        ArrayNode mappings = array();
        mappings.addObject().put("source", "id").put("target", "id");
        mappings.addObject().put("source", "amount").put("target", "total");
        mapConfig.set("mappings", mappings);
        return mapConfig;
    }

    private static TransformChain chain(ObjectNode mapConfig, ObjectNode buffered) throws Exception {
        // The fixture's DECIMAL columns are nullable, so the chain schema must match exactly.
        ArrayNode source = array(
                field("id", "INT64").put("nullable", false),
                field("amount", "DECIMAL").put("precision", 20).put("scale", 4).put("nullable", true));
        ArrayNode mapped = array(
                field("id", "INT64").put("nullable", false),
                field("total", "DECIMAL").put("precision", 20).put("scale", 4).put("nullable", true));
        String kind = buffered.has("keep") ? "DEDUP" : "SORT";
        return TransformChain.compileQuality(source, array(
                step("project", "MAP", mapConfig, source, mapped),
                step("buffered", kind, buffered, mapped, mapped)), BUDGET, true);
    }
}
