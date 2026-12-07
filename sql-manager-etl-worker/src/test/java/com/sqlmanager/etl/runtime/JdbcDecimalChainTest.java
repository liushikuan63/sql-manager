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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real JDBC source -> MAP/TYPE_CAST -> real JDBC target, not a row-source mock or a JSON-number test. */
@Timeout(15)
class JdbcDecimalChainTest {
    private static final BigDecimal MAX = new BigDecimal("9".repeat(35) + "." + "9".repeat(30));
    private static final JdbcBudgets BUDGETS = new JdbcBudgets(2, 100, 10, 65_536, 8L * 1024 * 1024, 2);

    @Test void numeric65Scale30SurvivesJdbcMapCastAndJdbcBindingExactly() throws Exception {
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(65, 30)) {
            BigDecimal[] expected = {MAX, MAX.negate(), BigDecimal.ZERO.setScale(30), new BigDecimal("1.2300").setScale(30), null};
            fixture.seed(expected);
            List<TypedRecord> input = new ArrayList<>(), output = new ArrayList<>();
            TransformChain chain = chain(65, 30, 65, 30);
            ExecutionResult result = execute(fixture, chain, input, output);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
            assertEquals(FailureCode.NONE, result.code());
            assertEquals(expected.length, result.committedRows());
            assertEquals(expected.length, input.size());
            assertEquals(expected.length, output.size());
            assertEquals(Arrays.asList(expected), fixture.values(), "BigDecimal.equals must retain scale and trailing zeros");
            for (int i = 0; i < expected.length; i++) {
                assertEquals(expected[i], input.get(i).get("amount"));
                assertEquals(expected[i], output.get(i).get("total"));
                assertEquals(chain.outputSchema(), output.get(i).schema());
                if (expected[i] != null) {
                    BigDecimal actual = assertInstanceOf(BigDecimal.class, output.get(i).get("total"));
                    assertEquals(30, actual.scale());
                    if (i < 2) assertEquals(65, actual.precision());
                }
            }
            assertEquals(65, fixture.sourceTable().recordSchema().field(1).precision());
            assertEquals(30, fixture.sourceTable().recordSchema().field(1).scale());
            assertEquals(0, fixture.sourceCommits());
            assertEquals(1, fixture.sourceRollbacks());
            assertEquals(1, fixture.targetCommits());
            assertEquals(0, fixture.targetRollbacks());
            assertEquals(3, fixture.targetBatches());
            assertTrue(fixture.events.indexOf("source-closed") < fixture.events.indexOf("before"));
            assertTrue(fixture.events.contains("after"));
            assertFalse(fixture.events.contains("unknown"));
        }
    }

    @ParameterizedTest
    @CsvSource({"64,30,false", "64,30,true", "64,29,false", "64,29,true"})
    void narrowerCastRejectsIntegerOverflowOrNonzeroDiscardedFractionAfterAFullBatch(
            int precision, int scale, boolean negative) throws Exception {
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(65, 30)) {
            fixture.seed(BigDecimal.ONE.setScale(30), BigDecimal.TWO.setScale(30), negative ? MAX.negate() : MAX);
            assertRolledBack(fixture, execute(fixture, chain(65, 30, precision, scale), new ArrayList<>(), new ArrayList<>()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "100000000000000000000000000000000000.0000000000000000000000000000000",
            "-100000000000000000000000000000000000.0000000000000000000000000000000",
            "1.0000000000000000000000000000001",
            "-1.0000000000000000000000000000001"
    })
    void exact65Scale30BoundaryRejectsWiderJdbcValuesRatherThanRounding(String invalid) throws Exception {
        // A wider physical source retains the invalid digit; a (65,30) source could round it before the worker reads it.
        try (JdbcDecimalFixture fixture = new JdbcDecimalFixture(67, 31)) {
            fixture.seed(BigDecimal.ONE.setScale(31), BigDecimal.TWO.setScale(31), new BigDecimal(invalid));
            assertRolledBack(fixture, execute(fixture, chain(67, 31, 65, 30), new ArrayList<>(), new ArrayList<>()));
        }
    }

    private static void assertRolledBack(JdbcDecimalFixture fixture, ExecutionResult result) throws Exception {
        assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        // TransformChain sanitizes conversion/precision errors as IllegalArgumentException without exposing row values.
        assertEquals(FailureCode.INVALID_VALUE, result.code());
        assertEquals(0, result.committedRows());
        assertEquals(2, result.batchedRows(), "a previously executed full batch must also roll back");
        assertEquals(1, fixture.targetBatches());
        assertEquals(0, fixture.targetRows());
        assertEquals(0, fixture.sourceCommits());
        assertEquals(1, fixture.sourceRollbacks());
        assertEquals(0, fixture.targetCommits());
        assertEquals(1, fixture.targetRollbacks());
        assertTrue(fixture.events.contains("rolled"));
        assertFalse(fixture.events.contains("before"));
        assertFalse(fixture.events.contains("unknown"));
    }

    private static ExecutionResult execute(JdbcDecimalFixture fixture, TransformChain chain,
                                           List<TypedRecord> input, List<TypedRecord> output) throws Exception {
        JdbcTable frozen = fixture.sourceTable();
        RecordSource jdbc = new JdbcRecordSource(fixture.sourceConnection(), frozen,
                JdbcPredicate.parse("", frozen.recordSchema()), BUDGETS, fixture.hooks);
        RecordSource observed = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { jdbc.read(row -> { input.add(row); consumer.accept(row); }); }
            public void close() throws Exception { jdbc.close(); fixture.events.add("source-closed"); }
        };
        ChainRecordSource transformed = new ChainRecordSource(observed, chain, fixture.hooks, System.nanoTime(), 10);
        RecordSource captured = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { transformed.read(row -> { output.add(row); consumer.accept(row); }); }
            public void close() throws Exception { transformed.close(); }
        };
        RecordJdbcPlan plan = new RecordJdbcPlan(chain.outputSchema(), fixture.targetTable(), List.of(
                new JdbcBatchPlan.Mapping("id", "id"), new JdbcBatchPlan.Mapping("total", "total")), BUDGETS);
        return new RecordJdbcExecutor().execute(captured, fixture.targetConnection(), plan, fixture.hooks);
    }

    private static TransformChain chain(int sourcePrecision, int sourceScale, int outputPrecision, int outputScale) throws Exception {
        ArrayNode source = fields("amount", sourcePrecision, sourceScale);
        ArrayNode mapped = fields("total", sourcePrecision, sourceScale);
        ArrayNode output = fields("total", outputPrecision, outputScale);
        ObjectNode map = WorkerJson.JSON.createObjectNode().put("nodeId", "map").put("kind", "MAP");
        ArrayNode mappings = map.putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "id");
        mappings.addObject().put("source", "amount").put("target", "total");
        map.set("inputFields", source.deepCopy()); map.set("outputFields", mapped.deepCopy());
        ObjectNode cast = WorkerJson.JSON.createObjectNode().put("nodeId", "cast").put("kind", "TYPE_CAST");
        cast.putObject("config").putArray("fields").add(output.get(1).deepCopy());
        cast.set("inputFields", mapped.deepCopy()); cast.set("outputFields", output.deepCopy());
        return TransformChain.compile(source, WorkerJson.JSON.createArrayNode().add(map).add(cast), BUDGETS.maxValueBytes());
    }

    private static ArrayNode fields(String amountName, int precision, int scale) {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", amountName).put("type", "DECIMAL").put("nullable", true)
                .put("precision", precision).put("scale", scale);
        return fields;
    }
}
