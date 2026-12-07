package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** New quality semantics are exercised through the same lifecycle gate used by real executors. */
class AssertionQualityExecutionTest {
    @Test
    void warnForwardsFalseAndUnknownWithoutDoubleCountingOrRetainingValues() throws Exception {
        Run run = run(quality("WARN"), null, -1L, 0L, 2L);
        assertEquals(Arrays.asList(null, -1L, 0L, 2L), run.output);
        NodeMetrics.Snapshot node = run.metrics.snapshots().getFirst();
        assertEquals(4, node.input()); assertEquals(4, node.output());
        assertEquals(0, node.dropped()); assertEquals(0, node.rejected());
        assertNull(node.firstError());
        assertEquals(2, run.metrics.events().size());
        assertEquals(0, run.metrics.events().getFirst().ruleIndex());
        assertEquals(0, run.metrics.events().getFirst().fieldIndex());
    }

    @Test
    void dropRemovesOnlyFalseAndUnknownAndDoesNotCallTheSink() throws Exception {
        Run run = run(quality("DROP"), -1L, null, 0L, 2L);
        assertEquals(List.of(0L, 2L), run.output);
        NodeMetrics.Snapshot node = run.metrics.snapshots().getFirst();
        assertEquals(4, node.input()); assertEquals(2, node.output());
        assertEquals(2, node.dropped()); assertEquals(0, node.rejected());
    }

    @Test
    void finalRatioUsesAllNodeInputsRatherThanRejectingTheFirstBadPrefix() throws Exception {
        Run run = run(quality("DROP").put("maxFailureRatioBps", 2500), -1L, 0L, 1L, 2L);
        assertEquals(List.of(0L, 1L, 2L), run.output);
    }

    @Test
    void ratioJustAboveTheBoundaryFailsAfterEofEvenWhenNoRowsReachTheSink() throws Exception {
        TransformChain plan = plan(quality("DROP").put("maxFailureRatioBps", 9999));
        assertThreshold(() -> execute(plan, new NodeMetrics(), -1L));
    }

    @Test
    void zeroThresholdIsEnforcedAndEmptyInputHasZeroFailures() throws Exception {
        ObjectNode policy = quality("WARN").put("maxFailures", 0).put("maxFailureRatioBps", 0);
        assertTrue(run(policy).output.isEmpty());
        assertEquals(List.of(0L), run(policy, 0L).output);
        assertThreshold(() -> run(policy, -1L));
    }

    @Test
    void absoluteAndRatioLimitsAreInclusiveAndBothMustPass() throws Exception {
        ObjectNode policy = quality("DROP").put("maxFailures", 1).put("maxFailureRatioBps", 5000);
        assertEquals(List.of(0L), run(policy, -1L, 0L).output);
        assertThreshold(() -> run(policy, -1L, -2L, 0L, 1L));
        assertThreshold(() -> run(policy, -1L));
    }

    @Test
    void reusingACompiledPlanNeverSharesFailuresAcrossRunsOrMetricsCollectors() throws Exception {
        TransformChain plan = plan(quality("DROP").put("maxFailures", 1));
        NodeMetrics first = new NodeMetrics(), second = new NodeMetrics();
        assertEquals(List.of(0L), execute(plan, first, -1L, 0L));
        assertEquals(List.of(1L), execute(plan, second, -2L, 1L));
        assertEquals(2, first.snapshots().getFirst().input());
        assertEquals(2, second.snapshots().getFirst().input());
    }

    @Test
    void warningEventsAreBoundedEvenWhenEveryRowViolatesTheRule() throws Exception {
        Long[] values = new Long[40]; Arrays.fill(values, -1L);
        Run run = run(quality("WARN"), values);
        assertEquals(40, run.output.size());
        assertEquals(8, run.metrics.events().size());
        assertTrue(run.metrics.eventsTruncated());
    }

    @Test
    void oldCompileEntryRejectsEveryQualityObjectIncludingExplicitNull() throws Exception {
        for (ObjectNode policy : List.of(quality("WARN"), quality("DROP"), quality("REJECT"))) {
            assertInvalid(() -> TransformChain.compile(fields(), steps(policy), 65_536));
        }
        ArrayNode steps = steps(quality("WARN"));
        ((ObjectNode) steps.get(0).get("config")).putNull("quality");
        assertInvalid(() -> TransformChain.compileQuality(fields(), steps, 65_536));
    }

    @Test
    void malformedQualityConfigurationFailsClosedWithSafeDiagnostics() {
        for (ObjectNode policy : List.of(quality("IGNORE"), quality("warn"), quality("WARN").put("script", "private"),
                quality("WARN").put("maxFailures", -1), quality("WARN").put("maxFailures", "0"),
                quality("WARN").put("maxFailures", 0.5), quality("WARN").putNull("maxFailures"),
                quality("DROP").put("maxFailureRatioBps", 10001), quality("DROP").put("maxFailureRatioBps", -1),
                quality("DROP").put("maxFailureRatioBps", 0.5), quality("DROP").putNull("maxFailureRatioBps"),
                WorkerJson.JSON.createObjectNode())) {
            assertInvalid(() -> plan(policy));
        }
    }

    @Test
    void absentPolicyRetainsStrictAssertionSemanticsIncludingUnknown() throws Exception {
        ArrayNode steps = steps(quality("WARN"));
        ((ObjectNode) steps.get(0).get("config")).remove("quality");
        TransformChain strict = TransformChain.compileQuality(fields(), steps, 65_536);
        for (Long value : new Long[]{null, -1L}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> execute(strict, new NodeMetrics(), value));
            assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage()); assertNull(failure.getCause());
        }
    }

    @Test
    void rejectRequiresAnAcceptedDestinationAndCannotSilentlyBecomeDrop() throws Exception {
        TransformChain plan = plan(quality("REJECT"));
        NodeMetrics metrics = new NodeMetrics();
        IOException failure = assertThrows(IOException.class, () -> execute(plan, metrics, -1L));
        assertEquals("QUALITY_REJECT_UNAVAILABLE", failure.getMessage());
        NodeMetrics.Snapshot node = metrics.snapshots().getFirst();
        assertEquals(1, node.input()); assertEquals(0, node.rejected()); assertEquals(0, node.dropped());
    }

    @Test
    void rejectCountsOnlyAfterTheDestinationAcceptsTheExactTypedRow() throws Exception {
        TransformChain plan = plan(quality("REJECT"));
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> rejected = new ArrayList<>();
        TransformChain.Execution execution = plan.execution(metrics, (node, rule, field, row) -> {
            assertEquals("guard", node); assertEquals(0, rule); assertEquals(0, field);
            assertEquals(0, metrics.snapshots().getFirst().rejected());
            rejected.add(row);
        });
        TypedRecord invalid = row(-1L);
        assertNull(execution.apply(invalid));
        assertSame(invalid, rejected.getFirst());
        assertEquals(0L, execution.apply(row(0L)).get(0));
        execution.finish();
        NodeMetrics.Snapshot node = metrics.snapshots().getFirst();
        assertEquals(2, node.input()); assertEquals(1, node.rejected());
        assertEquals(1, node.output()); assertEquals(0, node.dropped());
        assertNotNull(node.firstError());
    }

    @Test
    void rejectDestinationFailureRemainsARealFailureWithoutInventedRowOutcome() throws Exception {
        TransformChain plan = plan(quality("REJECT"));
        NodeMetrics metrics = new NodeMetrics();
        IOException destination = new IOException("REJECT_DESTINATION_FAILED");
        TransformChain.Execution execution = plan.execution(metrics, (node, rule, field, row) -> { throw destination; });
        assertSame(destination, assertThrows(IOException.class, () -> execution.apply(row(-1L))));
        assertEquals(1, metrics.snapshots().getFirst().input());
        assertEquals(0, metrics.snapshots().getFirst().rejected());
        assertThrows(IllegalStateException.class, execution::finish);
        assertThrows(IllegalStateException.class, () -> execution.apply(row(0L)));
    }

    @Test
    void eachAssertionUsesItsOwnInputAfterEarlierDropStages() throws Exception {
        ArrayNode steps = steps(quality("DROP"));
        ObjectNode second = steps(quality("DROP").put("maxFailureRatioBps", 0)).get(0).deepCopy();
        second.put("nodeId", "second");
        ((ObjectNode) second.at("/config/predicate")).put("op", "LE");
        steps.add(second);
        TransformChain plan = TransformChain.compileQuality(fields(), steps, 65_536);
        NodeMetrics metrics = new NodeMetrics();
        assertThreshold(() -> execute(plan, metrics, -1L, 0L, 1L));
        assertEquals(3, metrics.snapshots().get(0).input());
        assertEquals(2, metrics.snapshots().get(1).input());
        assertEquals(1, metrics.snapshots().get(1).dropped());
    }

    @Test
    void compiledPolicyIsFrozenAndCompletedStateCannotAcceptMoreRows() throws Exception {
        ArrayNode steps = steps(quality("DROP").put("maxFailures", 1));
        TransformChain plan = TransformChain.compileQuality(fields(), steps, 65_536);
        ((ObjectNode) steps.at("/0/config/quality")).put("action", "WARN").put("maxFailures", 0);
        NodeMetrics metrics = new NodeMetrics();
        TransformChain.Execution execution = plan.execution(metrics);
        assertNull(execution.apply(row(-1L))); execution.finish();
        List<NodeMetrics.Snapshot> frozen = metrics.snapshots();
        assertThrows(IllegalStateException.class, execution::finish);
        assertThrows(IllegalStateException.class, () -> execution.apply(row(0L)));
        assertEquals(frozen, metrics.snapshots());
    }

    @Test
    void ratioComparisonHasNoRoundingOrLongOverflowAtExtremeCounts() {
        AssertionQualityPolicy half = new AssertionQualityPolicy(AssertionQualityPolicy.Action.DROP, null, 5000);
        assertFalse(half.exceeded(Long.MAX_VALUE - 1, (Long.MAX_VALUE - 1) / 2));
        assertTrue(half.exceeded(Long.MAX_VALUE, Long.MAX_VALUE / 2 + 1));
        assertFalse(half.exceeded(Long.MAX_VALUE, Long.MAX_VALUE / 2));
        assertFalse(new AssertionQualityPolicy(AssertionQualityPolicy.Action.DROP, null, 10_000)
                .exceeded(Long.MAX_VALUE, Long.MAX_VALUE));
        assertTrue(new AssertionQualityPolicy(AssertionQualityPolicy.Action.WARN, 0L, null).exceeded(1, 1));
        assertFalse(half.exceeded(0, 0));
        assertThrows(IllegalArgumentException.class, () -> half.exceeded(1, 2));
        assertThrows(IllegalArgumentException.class, () -> half.exceeded(-1, 0));
    }

    private record Run(List<Long> output, NodeMetrics metrics) { }
    private static Run run(ObjectNode policy, Long... rows) throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        return new Run(execute(plan(policy), metrics, rows), metrics);
    }
    private static List<Long> execute(TransformChain plan, NodeMetrics metrics, Long... rows) throws Exception {
        List<Long> output = new ArrayList<>();
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception {
                for (Long value : rows) consumer.accept(row(value));
            }
            public void close() { }
        };
        try (ChainRecordSource source = new ChainRecordSource(raw, plan, new Hooks(), System.nanoTime(), 5, metrics)) {
            source.read(row -> output.add((Long) row.get(0)));
        }
        return output;
    }
    private static TypedRecord row(Long value) throws IOException {
        return new TypedRecord(RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(fields())), Arrays.asList(value));
    }
    private static TransformChain plan(ObjectNode policy) throws IOException {
        return TransformChain.compileQuality(fields(), steps(policy), 65_536);
    }
    private static ArrayNode fields() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "v").put("type", "INT64").put("nullable", true);
        return fields;
    }
    private static ArrayNode steps(ObjectNode policy) {
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "guard").put("kind", "ASSERT");
        ObjectNode config = step.putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", "v").put("value", 0);
        config.set("quality", policy.deepCopy());
        step.set("inputFields", fields()); step.set("outputFields", fields());
        return WorkerJson.JSON.createArrayNode().add(step);
    }
    private static ObjectNode quality(String action) { return WorkerJson.JSON.createObjectNode().put("action", action); }
    private static void assertThreshold(Action action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action::run);
        assertEquals("QUALITY_THRESHOLD_EXCEEDED", failure.getMessage()); assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }
    private static void assertInvalid(Action action) {
        IOException failure = assertThrows(IOException.class, action::run);
        assertEquals("TRANSFORM_INVALID", failure.getMessage()); assertNull(failure.getCause());
    }
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static final class Hooks implements ExecutionHooks {
        public void checkMayWrite() { }
        public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
        public void afterCommit() { }
        public void afterRollback() { }
        public void outcomeUnknown() { }
    }
}
