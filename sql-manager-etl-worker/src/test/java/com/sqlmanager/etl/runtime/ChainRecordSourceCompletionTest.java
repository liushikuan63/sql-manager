package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChainRecordSourceCompletionTest {
    private static final TypedRecord ROW = new TypedRecord(
            new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false))), List.of(0L));
    private static final ExecutionHooks HOOKS = new ExecutionHooks() {
        public void checkMayWrite() { }
        public CommitDecision beforeCommit() { throw new AssertionError("Source cannot commit"); }
        public void afterCommit() { throw new AssertionError(); }
        public void afterRollback() { throw new AssertionError(); }
        public void outcomeUnknown() { throw new AssertionError(); }
    };

    @Test void completionRunsOnceAfterNormalEofIncludingEmptyInputAndBeforeClose() throws Exception {
        for (boolean empty : List.of(false, true)) {
            List<String> events = new ArrayList<>();
            RecordSource raw = new RecordSource() {
                public void read(RowConsumer consumer) throws Exception {
                    if (!empty) consumer.accept(ROW);
                    events.add("eof");
                }
                public void close() { events.add("close"); }
            };
            ChainRecordSource source = ChainRecordSource.route(raw,
                    (row, sink) -> sink.accept(row), finish -> events.add("finish"), HOOKS, System.nanoTime(), 10);
            source.read(row -> events.add("row"));
            source.close(); source.close();
            assertEquals(empty ? List.of("eof", "finish", "close") : List.of("row", "eof", "finish", "close"), events);
            assertThrows(IllegalStateException.class, () -> source.read(row -> fail("Single-use input")));
        }
    }

    @Test void completionCanFlushBufferedRowsThroughTheSameGatedConsumer() throws Exception {
        List<String> events = new ArrayList<>();
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) { events.add("eof"); }
            public void close() { events.add("close"); }
        };
        ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                consumer -> { consumer.accept(ROW); events.add("flushed"); }, HOOKS, System.nanoTime(), 10);
        source.read(row -> events.add("row"));
        source.close();
        assertEquals(List.of("eof", "row", "flushed", "close"), events);
    }

    @Test void readFailureNeverRunsCompletionEvenAfterSuccessfulCleanup() throws Exception {
        AtomicInteger finishes = new AtomicInteger(), closes = new AtomicInteger();
        IOException marker = new IOException("RAW_TAIL_FAILURE");
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { consumer.accept(ROW); throw marker; }
            public void close() { closes.incrementAndGet(); }
        };
        try (ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                consumer -> finishes.incrementAndGet(), HOOKS, System.nanoTime(), 10)) {
            assertSame(marker, assertThrows(IOException.class, () -> source.read(row -> { })));
        }
        assertEquals(0, finishes.get()); assertEquals(1, closes.get());
    }

    @Test void swallowedDownstreamFailureOrHaltStillVetoesCompletion() throws Exception {
        for (Exception marker : List.of(new IOException("SINK_FAILURE"), new ExecutionHooks.Halt(FailureCode.CANCELLED))) {
            AtomicInteger finishes = new AtomicInteger(), closes = new AtomicInteger();
            RecordSource raw = new RecordSource() {
                public void read(RowConsumer consumer) {
                    try { consumer.accept(ROW); } catch (Exception expected) { assertSame(marker, expected); }
                }
                public void close() { closes.incrementAndGet(); }
            };
            try (ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                    consumer -> finishes.incrementAndGet(), HOOKS, System.nanoTime(), 10)) {
                assertSame(marker, assertThrows(Exception.class, () -> source.read(row -> { throw marker; })));
            }
            assertEquals(0, finishes.get()); assertEquals(1, closes.get());
        }
    }

    @Test void cancellationAtEmptyEofVetoesCompletionAndCleanupStillRuns() throws Exception {
        AtomicInteger finishes = new AtomicInteger(), closes = new AtomicInteger();
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) { Thread.currentThread().interrupt(); }
            public void close() { closes.incrementAndGet(); }
        };
        ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                consumer -> finishes.incrementAndGet(), HOOKS, System.nanoTime(), 10);
        try {
            assertEquals(FailureCode.CANCELLED,
                    assertThrows(ExecutionHooks.Halt.class, () -> source.read(row -> fail("Empty"))).code());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); source.close(); }
        assertEquals(0, finishes.get()); assertEquals(1, closes.get());
    }

    @Test void expiredReadAndCloseWithoutReadNeverRunCompletion() throws Exception {
        AtomicInteger finishes = new AtomicInteger(), reads = new AtomicInteger(), closes = new AtomicInteger();
        for (boolean expired : List.of(false, true)) {
            RecordSource raw = new RecordSource() {
                public void read(RowConsumer consumer) { reads.incrementAndGet(); }
                public void close() { closes.incrementAndGet(); }
            };
            ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                    consumer -> finishes.incrementAndGet(), HOOKS, System.nanoTime() - (expired ? 2_000_000_000L : 0), 1);
            if (expired) {
                assertThrows(SQLTimeoutException.class, () -> source.read(row -> fail("Expired")));
                assertThrows(SQLTimeoutException.class, source::close);
            } else source.close();
        }
        assertEquals(0, finishes.get()); assertEquals(0, reads.get()); assertEquals(2, closes.get());
    }

    @Test void completionFailureRemainsPrimaryAndCannotBeRetriedByReadOrClose() throws Exception {
        AtomicInteger finishes = new AtomicInteger(), closes = new AtomicInteger();
        IllegalArgumentException marker = new IllegalArgumentException("QUALITY_THRESHOLD_EXCEEDED");
        RecordSource raw = new RecordSource() {
            public void read(RowConsumer consumer) { }
            public void close() { closes.incrementAndGet(); }
        };
        ChainRecordSource source = ChainRecordSource.route(raw, (row, sink) -> sink.accept(row),
                consumer -> { finishes.incrementAndGet(); throw marker; }, HOOKS, System.nanoTime(), 10);
        assertSame(marker, assertThrows(IllegalArgumentException.class, () -> source.read(row -> fail("Empty"))));
        source.close(); source.close();
        assertSame(marker, assertThrows(IllegalArgumentException.class, () -> source.read(row -> fail("Single-use"))));
        assertEquals(1, finishes.get()); assertEquals(1, closes.get());
    }
}
