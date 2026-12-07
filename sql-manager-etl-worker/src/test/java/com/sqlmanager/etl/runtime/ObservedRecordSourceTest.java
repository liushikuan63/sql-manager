package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ObservedRecordSourceTest {
    @Test void countsTypedDeliveriesBeforeDownstreamAndKeepsEmptySourcesAtZero() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        List<TypedRecord> received = new ArrayList<>();
        try (RecordSource source = ObservedRecordSource.wrap(rows(2), metrics, "actual_source", "JDBC_SOURCE")) {
            source.read(row -> {
                assertEquals(received.size() + 1, metrics.snapshots().getFirst().output());
                received.add(row);
            });
        }
        assertEquals(2, received.size());
        assertEquals(2, metrics.snapshots().getFirst().input());
        NodeMetrics empty = new NodeMetrics();
        try (RecordSource source = ObservedRecordSource.wrap(rows(0), empty, "empty", "FILE_SOURCE")) {
            source.read(row -> fail("EMPTY_SOURCE_DELIVERED"));
        }
        assertEquals(0, empty.snapshots().getFirst().input());
        assertEquals(0, empty.snapshots().getFirst().output());
        assertTrue(empty.events().isEmpty());
    }

    @Test void downstreamFailureKeepsIdentityAndDoesNotBecomeASourceEvent() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        IOException marker = new IOException("private-downstream-value");
        try (RecordSource source = ObservedRecordSource.wrap(rows(2), metrics, "read", "FILE_SOURCE")) {
            assertSame(marker, assertThrows(IOException.class, () -> source.read(row -> { throw marker; })));
        }
        assertEquals(1, metrics.snapshots().getFirst().output());
        assertEquals(0, metrics.snapshots().getFirst().rejected());
        assertTrue(metrics.events().isEmpty());
    }

    @Test void independentLateCloseFailureStillBelongsToSourceAfterDownstreamFailure() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        IOException downstream = new IOException("private-downstream");
        IOException close = new IOException("private-source-close");
        RecordSource delegate = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { rows(1).read(consumer); }
            public void close() throws Exception { throw close; }
        };
        RecordSource source = ObservedRecordSource.wrap(delegate, metrics, "read", "HTTP_SOURCE");
        assertSame(downstream, assertThrows(IOException.class, () -> source.read(row -> { throw downstream; })));
        assertTrue(metrics.events().isEmpty());
        assertSame(close, assertThrows(IOException.class, source::close));
        assertEquals(1, metrics.events().size());
        assertEquals("read", metrics.events().getFirst().nodeId());
        assertEquals(0, metrics.snapshots().getFirst().rejected());
        assertFalse(metrics.events().toString().contains("private-"));
    }

    @Test void replayedDownstreamFailureDuringCloseDoesNotBecomeASourceEvent() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        IOException downstream = new IOException("private-downstream");
        RecordSource delegate = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { rows(1).read(consumer); }
            public void close() throws Exception { throw downstream; }
        };
        RecordSource source = ObservedRecordSource.wrap(delegate, metrics, "read", "FILE_SOURCE");
        assertSame(downstream, assertThrows(IOException.class, () -> source.read(row -> { throw downstream; })));
        assertSame(downstream, assertThrows(IOException.class, source::close));
        assertTrue(metrics.events().isEmpty());
    }

    @Test void sourceFailureAndRepeatedCloseEmitOneSafeEventWithoutInventedRejection() throws Exception {
        NodeMetrics metrics = new NodeMetrics();
        IOException marker = new IOException("private-row-and-field");
        RecordSource delegate = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { throw marker; }
            public void close() throws Exception { throw marker; }
        };
        RecordSource source = ObservedRecordSource.wrap(delegate, metrics, "read", "FILE_SOURCE");
        assertSame(marker, assertThrows(IOException.class, () -> source.read(row -> fail())));
        assertSame(marker, assertThrows(IOException.class, source::close));
        assertSame(marker, assertThrows(IOException.class, source::close));
        assertEquals(1, metrics.events().size());
        assertEquals(0, metrics.snapshots().getFirst().input());
        assertEquals(0, metrics.snapshots().getFirst().rejected());
        assertFalse(metrics.events().toString().contains("private-"));
    }

    @Test void sourceCancellationAndTimeoutRetainSafeClassification() throws Exception {
        List<Exception> failures = List.of(new ExecutionHooks.Halt(FailureCode.CANCELLED), new SQLTimeoutException("private-timeout"));
        List<NodeMetrics.ErrorCode> expected = List.of(NodeMetrics.ErrorCode.CANCELLED, NodeMetrics.ErrorCode.TIMEOUT);
        for (int i = 0; i < failures.size(); i++) {
            Exception failure = failures.get(i);
            NodeMetrics metrics = new NodeMetrics();
            RecordSource delegate = new RecordSource() {
                public void read(RowConsumer consumer) throws Exception { throw failure; }
                public void close() { }
            };
            try (RecordSource source = ObservedRecordSource.wrap(delegate, metrics, "read", "JDBC_SOURCE")) {
                assertSame(failure, assertThrows(Exception.class, () -> source.read(row -> fail())));
            }
            assertEquals(expected.get(i), metrics.events().getFirst().code());
        }
    }

    @Test void absentCollectorPreservesOriginalSourceIdentity() throws Exception {
        RecordSource source = rows(1);
        assertSame(source, ObservedRecordSource.wrap(source, null, "read", "FILE_SOURCE"));
    }

    static RecordSource rows(int count) throws Exception {
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        var row = new TypedRecord(schema, List.of(7L, new java.math.BigDecimal("1.25")));
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { for (int i = 0; i < count; i++) consumer.accept(row); }
            public void close() { }
        };
    }
}
