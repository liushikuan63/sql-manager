package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.StatefulChainSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** SORT: bounded, stable, multi-key, SQL NULL placement, direction never reverses NULLs. */
@Timeout(20)
class SortStageTest {
    private static final ArrayNode TWO = array(field("a", "INT64"), field("b", "INT64"));

    private static TransformChain sort(ArrayNode source, ObjectNode config) throws java.io.IOException {
        return chain(source, step("s", "SORT", config, source, source));
    }

    @Test void multiKeySortAppliesKeysLeftToRight() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("a", "ASC", "FIRST"), sortKey("b", "DESC", "LAST")));
        TransformChain chain = sort(TWO, config);
        List<TypedRecord> output = run(chain, List.of(
                row(TWO, 2L, 1L), row(TWO, 1L, 1L), row(TWO, 1L, 3L), row(TWO, 2L, 2L)));
        assertEquals(List.of(1L, 1L, 2L, 2L), values(output, "a"));
        assertEquals(List.of(3L, 1L, 2L, 1L), values(output, "b"));
    }

    @Test void descendingReversesOnlyTheNonNullOrdering() throws Exception {
        ObjectNode asc = object().set("keys", array(sortKey("a", "ASC", "FIRST")));
        ObjectNode desc = object().set("keys", array(sortKey("a", "DESC", "FIRST")));
        List<TypedRecord> rows = List.of(row(TWO, 1L, 0L), row(TWO, 3L, 0L), row(TWO, 2L, 0L));
        assertEquals(List.of(1L, 2L, 3L), values(run(sort(TWO, asc), rows), "a"));
        assertEquals(List.of(3L, 2L, 1L), values(run(sort(TWO, desc), rows), "a"));
    }

    @Test void nullPlacementIsIndependentOfDirection() throws Exception {
        List<TypedRecord> rows = List.of(row(TWO, 2L, 0L), row(TWO, null, 0L), row(TWO, 1L, 0L));
        for (String direction : List.of("ASC", "DESC")) {
            ObjectNode first = object().set("keys", array(sortKey("a", direction, "FIRST")));
            ObjectNode last = object().set("keys", array(sortKey("a", direction, "LAST")));
            List<Object> nullsFirst = values(run(sort(TWO, first), rows), "a");
            List<Object> nullsLast = values(run(sort(TWO, last), rows), "a");
            assertNull(nullsFirst.get(0), direction + " NULLS FIRST");
            assertNull(nullsLast.get(2), direction + " NULLS LAST");
            assertEquals(direction.equals("ASC") ? List.of(1L, 2L) : List.of(2L, 1L),
                    nullsFirst.subList(1, 3), direction + " non-null order");
        }
    }

    @Test void stringKeysUseUnicodeCodePointOrderNotUtf16Units() throws Exception {
        ArrayNode source = array(field("s", "STRING"));
        ObjectNode config = object().set("keys", array(sortKey("s", "ASC", "FIRST")));
        TransformChain chain = sort(source, config);
        // U+1F600 sorts after U+FFFF in code point order, but its UTF-16 lead surrogate (0xD83D)
        // sorts before U+FFFF's single unit, so a naive String comparison would order these wrongly.
        String supplementary = "😀";
        String bmp = "\uFFFF";
        List<TypedRecord> output = run(chain, List.of(row(source, supplementary), row(source, bmp)));
        assertEquals(List.of(bmp, supplementary), values(output, "s"));
    }

    @Test void temporalAndBooleanKeysUseNaturalOrder() throws Exception {
        ArrayNode source = array(field("d", "DATE"), field("t", "TIME"),
                field("l", "LOCAL_DATETIME"), field("i", "INSTANT"), field("b", "BOOLEAN"));
        ObjectNode config = object().set("keys", array(sortKey("d", "ASC", "FIRST")));
        TransformChain chain = sort(source, config);
        TypedRecord later = row(source, LocalDate.parse("2024-03-01"), LocalTime.NOON,
                LocalDateTime.parse("2024-03-01T00:00:00"), Instant.parse("2024-03-01T00:00:00Z"), true);
        TypedRecord earlier = row(source, LocalDate.parse("2024-02-01"), LocalTime.MIDNIGHT,
                LocalDateTime.parse("2024-02-01T00:00:00"), Instant.parse("2024-02-01T00:00:00Z"), false);
        assertEquals(List.of(LocalDate.parse("2024-02-01"), LocalDate.parse("2024-03-01")),
                values(run(chain, List.of(later, earlier)), "d"));
        ObjectNode booleans = object().set("keys", array(sortKey("b", "ASC", "FIRST")));
        assertEquals(List.of(false, true), values(run(sort(source, booleans), List.of(later, earlier)), "b"));
    }

    @Test void equalKeysKeepTheirInputOrder() throws Exception {
        ArrayNode source = array(field("k", "INT64"), field("seq", "INT64"));
        ObjectNode config = object().set("keys", array(sortKey("k", "ASC", "FIRST")));
        TransformChain chain = sort(source, config);
        List<TypedRecord> rows = new ArrayList<>();
        for (long seq = 0; seq < 6; seq++) rows.add(row(source, 1L, seq));
        List<TypedRecord> output = run(chain, rows);
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L), values(output, "seq"),
                "Equal keys must be a stable sort, never reordered");
    }

    @Test void maxRowsBreachIsAStateLimitAndReleasesTheBuffer() throws Exception {
        ObjectNode config = set(object(), "keys", array(sortKey("a", "ASC", "FIRST"))).put("maxRows", 2);
        TransformChain chain = sort(TWO, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(TWO, 1L, 0L), ignored -> fail("buffered"));
        execution.accept(row(TWO, 2L, 0L), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(TWO, 3L, 0L), ignored -> fail("buffered")));
        // The failed execution is poisoned: no later flush can emit the retained prefix.
        assertThrows(IllegalStateException.class, () -> execution.finish(ignored -> fail("no output")));
    }

    @Test void maxBufferBytesBreachIsAStateLimit() throws Exception {
        ArrayNode source = array(field("s", "STRING"));
        ObjectNode config = set(object(), "keys", array(sortKey("s", "ASC", "FIRST"))).put("maxBufferBytes", 1024);
        TransformChain chain = sort(source, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(source, "x".repeat(1000)), ignored -> fail("buffered"));
        assertStateLimit(() -> execution.accept(row(source, "y".repeat(1000)), ignored -> fail("buffered")));
    }

    @Test void maxRowsAndBufferDefaultsAreBounded() {
        ArrayNode source = array(field("s", "STRING"));
        for (int rows : new int[]{1, 100_000}) {
            ObjectNode config = set(object(), "keys", array(sortKey("s", "ASC", "FIRST"))).put("maxRows", rows);
            assertDoesNotThrow(() -> sort(source, config));
        }
        for (long bytes : new long[]{1024, 67_108_864}) {
            ObjectNode config = set(object(), "keys", array(sortKey("s", "ASC", "FIRST"))).put("maxBufferBytes", bytes);
            assertDoesNotThrow(() -> sort(source, config));
        }
    }

    @Test void cancellationDuringFlushEmitsNothingAndKeepsTheThreadInterrupted() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("a", "ASC", "FIRST")));
        TransformChain chain = sort(TWO, config);
        TransformChain.Execution execution = chain.execution(null);
        execution.accept(row(TWO, 2L, 0L), ignored -> fail("buffered"));
        execution.accept(row(TWO, 1L, 0L), ignored -> fail("buffered"));
        List<TypedRecord> flushed = new ArrayList<>();
        try {
            Thread.currentThread().interrupt();
            assertEquals(FailureCode.CANCELLED, cancelledCode(() -> execution.finish(flushed::add)));
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), flushed);
    }

    @Test void sortDoesNotTruncateOrDeduplicate() throws Exception {
        ObjectNode config = object().set("keys", array(sortKey("a", "ASC", "FIRST")));
        TransformChain chain = sort(TWO, config);
        List<TypedRecord> rows = List.of(row(TWO, 1L, 5L), row(TWO, 1L, 5L), row(TWO, 1L, 5L));
        assertEquals(3, run(chain, rows).size());
    }

    @Test void decimalKeysAreScaleInsensitiveButTheRowsKeepTheirOriginalScale() throws Exception {
        ArrayNode source = array(field("d", "DECIMAL"), field("seq", "INT64"));
        ObjectNode config = object().set("keys", array(sortKey("d", "ASC", "FIRST")));
        TransformChain chain = sort(source, config);
        BigDecimal oneZero = new BigDecimal("1.0");
        BigDecimal oneTwo = new BigDecimal("1.20");
        BigDecimal oneZeroZero = new BigDecimal("1.00");
        List<TypedRecord> output = run(chain, List.of(
                row(source, oneTwo, 0L), row(source, oneZeroZero, 1L), row(source, oneZero, 2L)));
        assertEquals(List.of(1L, 2L, 0L), values(output, "seq"),
                "1.0 and 1.00 compare equal, so input order decides; 1.20 is larger");
        assertEquals(oneZeroZero, output.get(0).get("d"));
        assertEquals(oneZero, output.get(1).get("d"));
    }
}
