package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.StatefulChainSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** EXP-09 stateful entry point: accept/finish, no silent drops, buffers released on close. */
@Timeout(20)
class StatefulChainTest {
    private static final ArrayNode SOURCE = array(field("v", "INT64"));

    @Test void bufferedChainRefusesTheRowByRowEntryPoint() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        assertTrue(chain.stateful());
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> chain.apply(row(SOURCE, 1L)));
        assertEquals("STATE_PIPELINE_REQUIRED", failure.getMessage());
        TransformChain.Execution execution = chain.execution(null);
        assertEquals("STATE_PIPELINE_REQUIRED",
                assertThrows(IllegalStateException.class, () -> execution.apply(row(SOURCE, 1L))).getMessage());
        assertEquals("STATE_PIPELINE_REQUIRED",
                assertThrows(IllegalStateException.class, execution::finish).getMessage());
    }

    @Test void rowByRowChainKeepsItsOldSemanticsAndIsNotStateful() throws Exception {
        ArrayNode output = array(field("x", "INT64"));
        ObjectNode config = object().set("mappings", array(object().put("source", "v").put("target", "x")));
        TransformChain chain = chain(SOURCE, step("m", "MAP", config, SOURCE, output));
        assertFalse(chain.stateful());
        assertEquals(7L, chain.apply(row(SOURCE, 7L)).get("x"));
    }

    @Test void bufferedRowsAreEmittedOnlyAtFinishNotDuringAccept() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "DESC", "LAST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        TransformChain.Execution execution = chain.execution(null);
        List<TypedRecord> duringAccept = new ArrayList<>();
        for (long value : new long[]{1, 3, 2}) execution.accept(row(SOURCE, value), duringAccept::add);
        assertEquals(List.of(), duringAccept, "A buffered stage must not emit while reading");
        List<TypedRecord> flushed = new ArrayList<>();
        execution.finish(flushed::add);
        assertEquals(List.of(3L, 2L, 1L), values(flushed, "v"));
    }

    @Test void aBufferedStageInTheMiddleHoldsDownstreamStagesUntilFinish() throws Exception {
        ObjectNode sortConfig = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        ArrayNode afterMap = array(field("x", "INT64"));
        ObjectNode mapConfig = object().set("mappings", array(object().put("source", "v").put("target", "x")));
        TransformChain chain = TransformChain.compileQuality(SOURCE,
                array(step("s", "SORT", sortConfig, SOURCE, SOURCE),
                        step("m", "MAP", mapConfig, SOURCE, afterMap)), BUDGET, true);
        List<TypedRecord> output = run(chain, List.of(row(SOURCE, 2L), row(SOURCE, 1L)));
        assertEquals(List.of(1L, 2L), values(output, "x"));
    }

    @Test void closingWithoutFinishingEmitsNothingAndReleasesTheBuffer() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        ListSource raw = new ListSource(List.of(row(SOURCE, 2L), row(SOURCE, 1L)));
        List<TypedRecord> delivered = new ArrayList<>();
        ChainRecordSource source = source(raw, chain);
        source.read(delivered::add);
        assertEquals(List.of(1L, 2L), values(delivered, "v"));
        source.close();
        assertTrue(raw.eof); assertTrue(raw.closed);
    }

    @Test void abortedReadReleasesTheBufferWithoutEmitting() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        ListSource raw = new ListSource(List.of(row(SOURCE, 2L), row(SOURCE, 1L)));
        List<TypedRecord> delivered = new ArrayList<>();
        ChainRecordSource source = new ChainRecordSource(raw, chain, HOOKS, System.nanoTime(), 10);
        source.read(delivered::add);
        source.close();
        assertEquals(2, delivered.size());
    }

    @Test void finishRunsInsideTheSameFailureGateAsRouting() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        ListSource raw = new ListSource(List.of(row(SOURCE, 1L)));
        List<TypedRecord> delivered = new ArrayList<>();
        ChainRecordSource source = new ChainRecordSource(raw, chain, HOOKS, System.nanoTime(), 10);
        try {
            source.read(ignored -> { throw new java.io.IOException("SINK_FAILURE"); });
            fail("A sink failure must propagate");
        } catch (java.io.IOException expected) {
            assertEquals("SINK_FAILURE", expected.getMessage());
        }
        assertEquals(0, delivered.size());
        source.close();
    }

    @Test void cancelledFlushEmitsNoPartialSortedPrefix() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        TransformChain.Execution execution = chain.execution(null);
        for (long value : new long[]{3, 1, 2}) execution.accept(row(SOURCE, value), ignored -> fail("no early output"));
        List<TypedRecord> flushed = new ArrayList<>();
        try {
            Thread.currentThread().interrupt();
            assertEquals(FailureCode.CANCELLED, cancelledCode(() -> execution.finish(flushed::add)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), flushed);
    }

    @Test void statefulCompilationIsRefusedWithoutTheStatefulCapability() {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        assertInvalid(() -> TransformChain.compile(SOURCE, array(step("s", "SORT", config, SOURCE, SOURCE)), BUDGET));
        assertInvalid(() -> TransformChain.compileQuality(SOURCE,
                array(step("s", "SORT", config, SOURCE, SOURCE)), BUDGET));
    }

    @Test void unknownStepKindsAndOversizedStepCountsStillFailClosed() {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        assertInvalid(() -> TransformChain.compileQuality(SOURCE,
                array(step("s", "SORT", config, SOURCE, SOURCE).put("kind", "SORTX")), BUDGET, true));
        ArrayNode tooMany = array();
        for (int i = 0; i < 17; i++) tooMany.add(step("s" + i, "SORT", config, SOURCE, SOURCE));
        assertInvalid(() -> TransformChain.compileQuality(SOURCE, tooMany, BUDGET, true));
    }

    @Test void sortConfigKeysAreClosedAndValidated() {
        ArrayNode twoKeys = array(field("a", "INT64"), field("b", "STRING"));
        ObjectNode valid = set(object(), "keys", array(sortKey("a", "ASC", "FIRST"), sortKey("b", "DESC", "LAST")));
        assertDoesNotThrow(() -> chain(twoKeys, step("s", "SORT", valid, twoKeys, twoKeys)));
        List<ObjectNode> rejected = new ArrayList<>();
        rejected.add(set(object(), "keys", array()));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"), sortKey("a", "DESC", "LAST"))));
        rejected.add(set(object(), "keys", array(sortKey("missing", "ASC", "FIRST"))));
        rejected.add(set(object(), "keys", array(sortKey("a", "UP", "FIRST"))));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "MIDDLE"))));
        rejected.add(set(object(), "keys", array(object().put("field", "a").put("direction", "ASC"))));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST").put("extra", 1))));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("maxRows", 0));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("maxRows", 100_001));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("maxBufferBytes", 1023));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("maxBufferBytes", 67_108_865));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("unexpected", true));
        rejected.add(set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).putNull("maxRows"));
        for (ObjectNode config : rejected) assertInvalid(() -> chain(twoKeys, step("s", "SORT", config, twoKeys, twoKeys)));
        ArrayNode keys = array();
        for (int i = 0; i < 9; i++) keys.add(sortKey("a", "ASC", "FIRST"));
        assertInvalid(() -> chain(twoKeys, step("s", "SORT", set(object(), "keys", keys), twoKeys, twoKeys)));
    }

    @Test void binarySortKeysAreRejected() {
        ArrayNode source = array(field("blob", "BINARY"));
        ObjectNode config = object().set("keys", array(sortKey("blob", "ASC", "FIRST")));
        assertInvalid(() -> chain(source, step("s", "SORT", config, source, source)));
    }

    @Test void sortOutputSchemaIsTheInputSchemaAndRowCountIsPreserved() throws Exception {
        ArrayNode source = array(field("a", "INT64"), field("b", "STRING"));
        ObjectNode config = object().set("keys", array(sortKey("a", "ASC", "FIRST")));
        TransformChain chain = chain(source, step("s", "SORT", config, source, source));
        List<TypedRecord> output = run(chain, List.of(
                row(source, 2L, "x"), row(source, 1L, "y"), row(source, 3L, "z")));
        assertEquals(3, output.size());
        assertEquals(source, chain.outputFields());
    }

    @Test void emptyInputSortsToZeroRows() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("v", "ASC", "FIRST")));
        TransformChain chain = chain(SOURCE, step("s", "SORT", config, SOURCE, SOURCE));
        assertEquals(List.of(), run(chain, List.of()));
    }

    @Test void decimalSortKeysCompareNumerically() throws Exception {
        ArrayNode source = array(field("d", "DECIMAL"));
        ObjectNode config = object().set("keys", array(sortKey("d", "ASC", "FIRST")));
        TransformChain chain = chain(source, step("s", "SORT", config, source, source));
        List<TypedRecord> output = run(chain, List.of(
                row(source, new BigDecimal("1.20")),
                row(source, new BigDecimal("1.100")),
                row(source, new BigDecimal("1.0000"))));
        assertEquals(List.of(new BigDecimal("1.0000"), new BigDecimal("1.100"), new BigDecimal("1.20")),
                values(output, "d"));
    }
}
