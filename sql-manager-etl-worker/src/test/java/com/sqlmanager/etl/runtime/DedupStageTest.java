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

/** DEDUP FIRST: exact-key equivalence, first row wins, budget breaches are state limits. */
@Timeout(20)
class DedupStageTest {
    private static final ArrayNode TWO = array(field("k", "INT64"), field("v", "INT64"));

    private static TransformChain dedup(ArrayNode source, ObjectNode config) throws java.io.IOException {
        return chain(source, step("d", "DEDUP", config, source, source));
    }

    private static ObjectNode keys(String... names) {
        ArrayNode list = array();
        for (String name : names) list.add(name);
        return set(object(), "keys", list);
    }

    @Test void firstRowOfEachKeyWinsAndLaterDuplicatesAreDropped() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        List<TypedRecord> output = run(chain, List.of(
                row(TWO, 1L, 10L), row(TWO, 2L, 20L), row(TWO, 1L, 99L), row(TWO, 3L, 30L), row(TWO, 2L, 88L)));
        assertEquals(List.of(1L, 2L, 3L), values(output, "k"));
        assertEquals(List.of(10L, 20L, 30L), values(output, "v"), "The FIRST row's value must be retained");
    }

    @Test void compositeKeysDistinguishRowsThatShareOnlyOneField() throws Exception {
        ObjectNode config = keys("k", "v").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        List<TypedRecord> output = run(chain, List.of(
                row(TWO, 1L, 10L), row(TWO, 1L, 20L), row(TWO, 1L, 10L)));
        assertEquals(List.of(10L, 20L), values(output, "v"));
    }

    @Test void nullKeysFormASingleEquivalenceClassPerPosition() throws Exception {
        ArrayNode source = array(field("k", "INT64"), field("v", "INT64"));
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(source, config);
        List<TypedRecord> output = run(chain, List.of(
                row(source, null, 1L), row(source, null, 2L), row(source, 5L, 3L), row(source, 5L, 4L)));
        assertEquals(2, output.size());
        assertEquals(List.of(1L, 3L), values(output, "v"));
        assertNull(output.get(0).get("k"));
    }

    @Test void decimalKeysCompareNumericallyButTheFirstRowsScaleIsPreserved() throws Exception {
        ArrayNode source = array(field("d", "DECIMAL"), field("v", "INT64"));
        ObjectNode config = keys("d").put("keep", "FIRST");
        TransformChain chain = dedup(source, config);
        BigDecimal oneZero = new BigDecimal("1.0");
        BigDecimal oneZeroZero = new BigDecimal("1.00");
        List<TypedRecord> output = run(chain, List.of(
                row(source, oneZero, 1L), row(source, oneZeroZero, 2L)));
        assertEquals(1, output.size(), "1.0 and 1.00 are the same key");
        assertEquals(oneZero, output.get(0).get("d"), "The first row keeps its original scale");
        assertEquals(1L, output.get(0).get("v"));
    }

    @Test void duplicatesAreDetectedAcrossBatchesNotJustInsideOneBatch() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        TransformChain.Execution execution = chain.execution(null);
        List<TypedRecord> output = new ArrayList<>();
        for (long batch = 0; batch < 4; batch++) {
            execution.accept(row(TWO, 1L, batch), output::add);
            execution.accept(row(TWO, 2L, batch), output::add);
        }
        assertEquals(List.of(), output, "DEDUP emits only at finish");
        execution.finish(output::add);
        assertEquals(List.of(0L, 0L), values(output, "v"));
    }

    @Test void emptyInputProducesZeroRows() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        assertEquals(List.of(), run(chain, List.of()));
    }

    @Test void inputEqualsOutputPlusDropped() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        NodeMetrics metrics = new NodeMetrics();
        TransformChain.Execution execution = chain.execution(metrics);
        List<TypedRecord> output = new ArrayList<>();
        for (long value : new long[]{1, 1, 2, 3, 3, 3}) execution.accept(row(TWO, value, 0L), output::add);
        execution.finish(output::add);
        NodeMetrics.Snapshot snapshot = metrics.snapshots().getFirst();
        assertEquals("DEDUP", snapshot.kind());
        assertEquals(6, snapshot.input());
        assertEquals(3, snapshot.output());
        assertEquals(3, snapshot.dropped());
        assertEquals(0, snapshot.rejected());
        assertEquals(snapshot.input(), snapshot.output() + snapshot.dropped() + snapshot.rejected());
        assertEquals(3, output.size());
    }

    @Test void keepMustBeFirstAndIsRequired() {
        ArrayNode source = TWO;
        assertInvalid(() -> dedup(source, keys("k")));
        assertInvalid(() -> dedup(source, keys("k").put("keep", "LAST")));
        assertInvalid(() -> dedup(source, keys("k").put("keep", "first")));
        assertInvalid(() -> dedup(source, keys("k").putNull("keep")));
        assertDoesNotThrow(() -> dedup(source, keys("k").put("keep", "FIRST")));
    }

    @Test void keysMustExistBeUniqueAndBeBoundedToOneToEight() {
        assertInvalid(() -> dedup(TWO, set(object(), "keys", array()).put("keep", "FIRST")));
        assertInvalid(() -> dedup(TWO, keys("k", "k").put("keep", "FIRST")));
        assertInvalid(() -> dedup(TWO, keys("missing").put("keep", "FIRST")));
        assertInvalid(() -> dedup(TWO, keys("k").put("keep", "FIRST").put("unexpected", 1)));
        ArrayNode nine = array();
        for (int i = 0; i < 9; i++) nine.add("k");
        assertInvalid(() -> dedup(TWO, set(object(), "keys", nine).put("keep", "FIRST")));
        assertInvalid(() -> dedup(TWO, set(object(), "keys", array(object().put("field", "k"))).put("keep", "FIRST")));
    }

    @Test void maxRowsBreachIsAStateLimit() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST").put("maxRows", 2);
        TransformChain chain = dedup(TWO, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(TWO, 1L, 0L), ignored -> fail("buffered"));
        execution.accept(row(TWO, 2L, 0L), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(TWO, 3L, 0L), ignored -> fail("buffered")));
        assertThrows(IllegalStateException.class, () -> execution.finish(ignored -> fail("no output")));
    }

    @Test void maxBufferBytesBreachIsAStateLimit() throws Exception {
        ArrayNode source = array(field("k", "STRING"));
        ObjectNode config = keys("k").put("keep", "FIRST").put("maxBufferBytes", 1024);
        TransformChain chain = dedup(source, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(source, "x".repeat(1000)), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(source, "y".repeat(1000)), ignored -> fail("buffered")));
    }

    @Test void cancellationBeforeFlushEmitsNothing() throws Exception {
        ObjectNode config = keys("k").put("keep", "FIRST");
        TransformChain chain = dedup(TWO, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(TWO, 1L, 0L), ignored -> fail("buffered"));
        List<TypedRecord> output = new ArrayList<>();
        try {
            Thread.currentThread().interrupt();
            assertEquals(FailureCode.CANCELLED, cancelledCode(() -> execution.finish(output::add)));
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), output);
    }

    @Test void binaryKeysAreStillAnExactEquivalenceClass() throws Exception {
        // The contract does not exclude BINARY from DEDUP keys, so content equality must hold.
        ArrayNode source = array(field("blob", "BINARY"));
        ObjectNode config = keys("blob").put("keep", "FIRST");
        TransformChain chain = dedup(source, config);
        List<TypedRecord> output = run(chain, List.of(
                row(source, (Object) new byte[]{1, 2}), row(source, (Object) new byte[]{1, 2}),
                row(source, (Object) new byte[]{1, 3})));
        assertEquals(2, output.size());
        assertArrayEquals(new byte[]{1, 2}, (byte[]) output.get(0).get(0));
        assertArrayEquals(new byte[]{1, 3}, (byte[]) output.get(1).get(0));
    }
}
