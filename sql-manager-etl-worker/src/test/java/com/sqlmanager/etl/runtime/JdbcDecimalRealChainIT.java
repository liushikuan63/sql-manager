package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcDecimalRealFixture;
import com.sqlmanager.etl.connector.jdbc.JdbcDecimalRealFixture.Database;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcPredicate;
import com.sqlmanager.etl.connector.jdbc.JdbcRecordSource;
import com.sqlmanager.etl.connector.jdbc.JdbcTable;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in real-driver chain: PG -> PG (9), MySQL -> MySQL (7), PG -> MySQL (2).
 * Run explicitly with -Dtest=JdbcDecimalRealChainIT; the IT suffix is outside default Surefire discovery.
 * Every invocation requires its ETL_DECIMAL_{PG,MYSQL}_{URL,USER,PASSWORD} settings; none are skipped.
 * This exercises decimal/transaction semantics, not a durable parent ACK store or process-crash recovery.
 */
@Timeout(60)
class JdbcDecimalRealChainIT {
    private static final BigDecimal MAX = new BigDecimal("9".repeat(35) + "." + "9".repeat(30));
    private static final JdbcBudgets BUDGETS = new JdbcBudgets(2, 100, 30, 65_536, 8L * 1024 * 1024, 2);

    @ParameterizedTest(name = "{0} -> {0}: exact NUMERIC/DECIMAL(65,30), scale, trailing zeros and NULL")
    @EnumSource(Database.class)
    void numeric65Scale30SurvivesRealJdbcMapCastAndJdbcBindingExactly(Database database) throws Exception {
        try (JdbcDecimalRealFixture fixture = new JdbcDecimalRealFixture(database, database, 65, 30)) {
            BigDecimal[] expected = {MAX, MAX.negate(), BigDecimal.ZERO.setScale(30), new BigDecimal("1.2300").setScale(30), null};
            fixture.seed(expected);
            assertExactValues(expected, fixture.sourceValues());
            assertEquals(65, fixture.sourceTable().recordSchema().field("amount").precision());
            assertEquals(30, fixture.sourceTable().recordSchema().field("amount").scale());
            assertEquals(65, fixture.targetTable().recordSchema().field("total").precision());
            assertEquals(30, fixture.targetTable().recordSchema().field("total").scale());
            List<TypedRecord> input = new ArrayList<>(), output = new ArrayList<>();
            TransformChain chain = chain(65, 30, 65, 30);
            ExecutionResult result = execute(fixture, chain, input, output);
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
            assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
            assertEquals(FailureCode.NONE, result.code());
            assertEquals(expected.length, result.committedRows());
            assertEquals(expected.length, result.batchedRows());
            assertEquals(expected.length, fixture.targetRows());
            assertEquals(expected.length, input.size());
            assertEquals(expected.length, output.size());
            assertExactValues(expected, fixture.targetValues());
            for (int i = 0; i < expected.length; i++) {
                assertExactDecimal(expected[i], input.get(i).get("amount"));
                assertExactDecimal(expected[i], output.get(i).get("total"));
                assertEquals(chain.outputSchema(), output.get(i).schema());
                if (i < 2) assertEquals(65, ((BigDecimal) output.get(i).get("total")).precision());
            }
            assertEquals(0, fixture.sourceCommits());
            assertEquals(1, fixture.sourceRollbacks());
            assertEquals(1, fixture.targetCommits());
            assertEquals(0, fixture.targetRollbacks());
            assertEquals(3, fixture.targetBatches());
            assertTrue(fixture.events.indexOf("source-closed") >= 0);
            assertTrue(fixture.events.indexOf("source-closed") < fixture.events.indexOf("before"));
            assertTrue(fixture.events.indexOf("before") < fixture.events.indexOf("target-commit"));
            assertTrue(fixture.events.indexOf("target-commit") < fixture.events.indexOf("after"));
            assertFalse(fixture.events.contains("rolled"));
            assertFalse(fixture.events.contains("unknown"));
        }
    }

    @ParameterizedTest(name = "{0} -> {0}: cast(65,30) to ({1},{2}), negative={3}, rollback prior batch")
    @CsvSource({
            "POSTGRESQL,64,30,false", "POSTGRESQL,64,30,true",
            "POSTGRESQL,64,29,false", "POSTGRESQL,64,29,true",
            "MYSQL,64,30,false", "MYSQL,64,30,true",
            "MYSQL,64,29,false", "MYSQL,64,29,true"
    })
    void narrowerCastRejectsIntegerOverflowOrNonzeroDiscardedFractionAfterARealBatch(
            Database database, int precision, int scale, boolean negative) throws Exception {
        BigDecimal[] seed = {BigDecimal.ONE.setScale(30), BigDecimal.TWO.setScale(30), negative ? MAX.negate() : MAX};
        try (JdbcDecimalRealFixture fixture = new JdbcDecimalRealFixture(database, database, 65, 30)) {
            fixture.seed(seed);
            assertFailedAfterFullBatch(fixture, seed, 65, 30, precision, scale);
        }
    }

    @ParameterizedTest(name = "PG -> PG: (67,31) preserves out-of-range value {index} before exact (65,30) cast")
    @ValueSource(strings = {
            "100000000000000000000000000000000000.0000000000000000000000000000000",
            "-100000000000000000000000000000000000.0000000000000000000000000000000",
            "1.0000000000000000000000000000001",
            "-1.0000000000000000000000000000001"
    })
    void postgresWiderPhysicalSourceRetainsEveryRejectedDigitBeforeWorkerConversion(String invalid) throws Exception {
        BigDecimal[] seed = {BigDecimal.ONE.setScale(31), BigDecimal.TWO.setScale(31), new BigDecimal(invalid)};
        try (JdbcDecimalRealFixture fixture = new JdbcDecimalRealFixture(Database.POSTGRESQL, Database.POSTGRESQL, 67, 31)) {
            fixture.seed(seed);
            assertFailedAfterFullBatch(fixture, seed, 67, 31, 65, 30);
        }
    }

    @ParameterizedTest(name = "MySQL -> MySQL: (65,29) holds 36 integer digits, negative={0}")
    @ValueSource(booleans = {false, true})
    void mysqlNative65Scale29SourceRejectsPositiveAndNegativeIntegerOverflowWithoutInventingScale31(
            boolean negative) throws Exception {
        // MySQL cannot create DECIMAL(67,31). With scale 29, precision 65 can retain all 36 integer digits.
        BigDecimal overflow = new BigDecimal("1" + "0".repeat(35)).setScale(29);
        BigDecimal[] seed = {BigDecimal.ONE.setScale(29), BigDecimal.TWO.setScale(29), negative ? overflow.negate() : overflow};
        try (JdbcDecimalRealFixture fixture = new JdbcDecimalRealFixture(Database.MYSQL, Database.MYSQL, 65, 29)) {
            fixture.seed(seed);
            assertFailedAfterFullBatch(fixture, seed, 65, 29, 65, 30);
        }
    }

    @ParameterizedTest(name = "PG -> MySQL: source retains fractional digit 31, rollback real MySQL batch, case {index}")
    @ValueSource(strings = {"1.0000000000000000000000000000001", "-1.0000000000000000000000000000001"})
    void postgresScale31SourceProvesMysqlTargetBatchRollbackWithoutPretendingMysqlCanStoreThatSource(
            String invalid) throws Exception {
        BigDecimal[] seed = {BigDecimal.ONE.setScale(31), BigDecimal.TWO.setScale(31), new BigDecimal(invalid)};
        try (JdbcDecimalRealFixture fixture = new JdbcDecimalRealFixture(Database.POSTGRESQL, Database.MYSQL, 67, 31)) {
            assertEquals(JdbcDialect.POSTGRESQL16, fixture.sourceTable().dialect());
            assertEquals(JdbcDialect.MYSQL8, fixture.targetTable().dialect());
            fixture.seed(seed);
            assertFailedAfterFullBatch(fixture, seed, 67, 31, 65, 30);
        }
    }

    private static void assertFailedAfterFullBatch(JdbcDecimalRealFixture fixture, BigDecimal[] seed,
                                                   int sourcePrecision, int sourceScale,
                                                   int outputPrecision, int outputScale) throws Exception {
        // Verify the independent source observation BEFORE the worker runs: the database must not pre-round the bad digit.
        assertExactValues(seed, fixture.sourceValues());
        assertEquals(sourcePrecision, fixture.sourceTable().recordSchema().field("amount").precision());
        assertEquals(sourceScale, fixture.sourceTable().recordSchema().field("amount").scale());
        assertEquals(65, fixture.targetTable().recordSchema().field("total").precision());
        assertEquals(30, fixture.targetTable().recordSchema().field("total").scale());
        List<TypedRecord> input = new ArrayList<>(), output = new ArrayList<>();
        TransformChain chain = chain(sourcePrecision, sourceScale, outputPrecision, outputScale);
        ExecutionResult result = execute(fixture, chain, input, output);
        assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(FailureCode.INVALID_VALUE, result.code());
        assertEquals(0, result.committedRows());
        assertEquals(2, result.batchedRows(), "two earlier rows must have executed as a full batch, not merely been queued");
        assertEquals(1, fixture.targetBatches(), "counter advances only after the real driver's executeBatch returns");
        assertEquals(3, input.size(), "the third unrounded value must reach the actual JDBC source callback");
        assertEquals(2, output.size(), "TYPE_CAST must reject the third row before it can reach the sink");
        for (int i = 0; i < seed.length; i++) assertExactDecimal(seed[i], input.get(i).get("amount"));
        for (int i = 0; i < output.size(); i++) {
            assertExactDecimal(seed[i].setScale(outputScale), output.get(i).get("total"));
            assertEquals(chain.outputSchema(), output.get(i).schema());
        }
        assertEquals(0, fixture.sourceCommits());
        assertEquals(1, fixture.sourceRollbacks());
        assertEquals(0, fixture.targetCommits());
        assertEquals(1, fixture.targetRollbacks());
        assertEquals(0, fixture.targetRows(), "independent target observer must see no earlier batch after rollback");
        assertTrue(fixture.targetValues().isEmpty());
        assertExactValues(seed, fixture.sourceValues());
        assertTrue(fixture.events.contains("rolled"));
        assertFalse(fixture.events.contains("before"));
        assertFalse(fixture.events.contains("after"));
        assertFalse(fixture.events.contains("unknown"));
        assertTrue(fixture.events.indexOf("target-batch") < fixture.events.indexOf("source-closed"));
        assertTrue(fixture.events.indexOf("source-closed") < fixture.events.indexOf("target-rollback"));
    }

    private static void assertExactValues(BigDecimal[] expected, List<BigDecimal> actual) {
        assertEquals(Arrays.asList(expected), actual, "BigDecimal.equals must retain declared scale and trailing zeros");
        for (int i = 0; i < expected.length; i++) assertExactDecimal(expected[i], actual.get(i));
    }

    private static void assertExactDecimal(BigDecimal expected, Object actual) {
        if (expected == null) {
            assertNull(actual);
        } else {
            BigDecimal decimal = assertInstanceOf(BigDecimal.class, actual);
            assertEquals(expected, decimal);
            assertEquals(expected.precision(), decimal.precision());
            assertEquals(expected.scale(), decimal.scale());
            assertEquals(expected.toPlainString(), decimal.toPlainString(), "trailing zeros must not disappear");
        }
    }

    private static ExecutionResult execute(JdbcDecimalRealFixture fixture, TransformChain chain,
                                           List<TypedRecord> input, List<TypedRecord> output) throws Exception {
        JdbcTable frozen = fixture.sourceTable();
        RecordSource jdbc = new JdbcRecordSource(fixture.sourceConnection(), frozen,
                JdbcPredicate.parse("", frozen.recordSchema()), BUDGETS, fixture.hooks);
        RecordSource observed = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                jdbc.read(row -> { input.add(row); consumer.accept(row); });
            }
            @Override public void close() throws Exception { jdbc.close(); fixture.events.add("source-closed"); }
        };
        ChainRecordSource transformed = new ChainRecordSource(observed, chain, fixture.hooks, System.nanoTime(), 30);
        RecordSource captured = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception {
                transformed.read(row -> { output.add(row); consumer.accept(row); });
            }
            @Override public void close() throws Exception { transformed.close(); }
        };
        RecordJdbcPlan plan = new RecordJdbcPlan(chain.outputSchema(), fixture.targetTable(), List.of(
                new JdbcBatchPlan.Mapping("id", "id"), new JdbcBatchPlan.Mapping("total", "total")), BUDGETS);
        return new RecordJdbcExecutor().execute(captured, fixture.targetConnection(), plan, fixture.hooks);
    }

    private static TransformChain chain(int sourcePrecision, int sourceScale, int outputPrecision, int outputScale)
            throws Exception {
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
