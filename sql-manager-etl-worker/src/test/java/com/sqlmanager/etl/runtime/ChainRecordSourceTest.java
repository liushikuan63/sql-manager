package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBatchPlan;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.JdbcColumn;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.JdbcTable;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcExecutor;
import com.sqlmanager.etl.connector.jdbc.RecordJdbcPlan;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ChainRecordSourceTest {
    private static final RecordSchema SCHEMA = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));

    @Test void allFilteredRowsStillReachDelegateEofAndRealCloseBeforeAnyOwnerCommitHook() throws Exception {
        List<String> events = new ArrayList<>();
        Hooks hooks = new Hooks(events);
        Source raw = new Source(events, row(1), row(2), row(3));
        ChainRecordSource source = wrap(raw, true, hooks);
        source.read(value -> fail("FILTER must not deliver a row"));
        assertEquals(3, raw.offered); assertEquals(3, hooks.checks);
        assertEquals(List.of("read", "check", "check", "check", "eof"), events);
        assertEquals(0, raw.closes);
        source.close(); source.close();
        assertEquals(1, raw.closes);
        assertEquals(List.of("read", "check", "check", "check", "eof", "close", "closed"), events);
        // Only the owner calls this hook, after close has returned successfully.
        hooks.beforeCommit();
        assertTrue(events.indexOf("eof") < events.indexOf("closed"));
        assertTrue(events.indexOf("closed") < events.indexOf("before"));
    }

    @Test void wrapperDoesNotCloseOrCommitSinkAndForwardsTransformedRowsSynchronously() throws Exception {
        List<String> events = new ArrayList<>();
        Hooks hooks = new Hooks(events);
        Source raw = new Source(events, row(7), row(8));
        ChainRecordSource source = wrap(raw, false, hooks);
        Thread owner = Thread.currentThread();
        List<TypedRecord> received = new ArrayList<>();
        source.read(value -> { assertSame(owner, Thread.currentThread()); received.add(value); });
        assertEquals(List.of(row(7), row(8)), received);
        assertFalse(events.contains("before")); assertFalse(events.contains("after"));
        source.close();
        assertEquals(1, raw.reads); assertEquals(1, raw.closes);
    }

    @Test void tailFailureAfterAllRowsWereFilteredIsPreservedAndResourcesStillClose() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1), row(2));
        IOException marker = new IOException("TAIL_FAILURE"); raw.readFailure = marker;
        ChainRecordSource source = wrap(raw, true, new Hooks(raw.events));
        assertSame(marker, assertThrows(IOException.class, () -> source.read(value -> fail("discarded"))));
        source.close();
        assertEquals(2, raw.offered); assertEquals(1, raw.closes); assertFalse(raw.events.contains("eof"));
        assertSame(marker, assertThrows(IOException.class, () -> source.read(value -> fail("reread"))));
    }

    @Test void closeFailureIsLatchedAndDelegateCloseIsNotRetried() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        IOException marker = new IOException("CLOSE_FAILURE"); raw.closeFailure = marker;
        ChainRecordSource source = wrap(raw, true, new Hooks(raw.events));
        source.read(value -> fail("discarded"));
        assertSame(marker, assertThrows(IOException.class, source::close));
        assertSame(marker, assertThrows(IOException.class, source::close));
        assertSame(marker, assertThrows(IOException.class, () -> source.read(value -> fail("reread"))));
        assertEquals(1, raw.closes);
    }

    @Test void successfulCloseAfterFailedReadDoesNotSelfSuppressOrMaskOriginalHalt() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        Hooks hooks = new Hooks(raw.events);
        ExecutionHooks.Halt marker = new ExecutionHooks.Halt(FailureCode.LEASE_LOST);
        hooks.failure = marker;
        ExecutionHooks.Halt failure = assertThrows(ExecutionHooks.Halt.class, () -> {
            try (ChainRecordSource source = wrap(raw, true, hooks)) { source.read(value -> fail("discarded")); }
        });
        assertSame(marker, failure); assertEquals(0, failure.getSuppressed().length);
        assertEquals(1, raw.closes);
    }

    @Test void independentReadAndCloseErrorsPreservePrimaryAndActualSecondaryWithoutReplay() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        IOException first = new IOException("READ_FAILURE"), second = new IOException("CLOSE_FAILURE");
        raw.readFailure = first; raw.closeFailure = second;
        ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
        IOException caught = assertThrows(IOException.class, () -> { try (source) { source.read(value -> { }); } });
        assertSame(first, caught); assertArrayEquals(new Throwable[]{second}, caught.getSuppressed());
        assertSame(second, assertThrows(IOException.class, source::close));
        assertSame(first, assertThrows(IOException.class, () -> source.read(value -> fail("reread"))));
        assertEquals(1, raw.closes);
    }

    @Test void delegateReplayingTheSameReadErrorOnCloseCannotTriggerSelfSuppression() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        IOException marker = new IOException("REPLAYED_FAILURE"); raw.readFailure = marker; raw.closeFailure = marker;
        IOException failure = assertThrows(IOException.class, () -> {
            try (ChainRecordSource source = wrap(raw, false, new Hooks(raw.events))) { source.read(value -> { }); }
        });
        assertSame(marker, failure);
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("CHAIN_SOURCE_CLOSE_FAILED", failure.getSuppressed()[0].getMessage());
        assertNull(failure.getSuppressed()[0].getCause());
        assertEquals(1, raw.closes);
    }

    @Test void eachDiscardedInputChecksCancellationLeaseAndAdmissionAndRetainsHaltIdentity() throws Exception {
        for (FailureCode code : List.of(FailureCode.CANCELLED, FailureCode.LEASE_LOST, FailureCode.ADMISSION_DENIED)) {
            Source raw = new Source(new ArrayList<>(), row(1), row(2), row(3)); raw.swallow = true;
            Hooks hooks = new Hooks(raw.events);
            ExecutionHooks.Halt marker = new ExecutionHooks.Halt(code);
            hooks.failAt = 2; hooks.failure = marker;
            ChainRecordSource source = wrap(raw, true, hooks);
            assertSame(marker, assertThrows(ExecutionHooks.Halt.class, () -> source.read(value -> fail("discarded"))));
            assertEquals(3, raw.offered); assertEquals(2, hooks.checks);
            assertTrue(raw.events.contains("eof")); assertEquals(2, raw.callbackFailures.size());
            assertSame(marker, raw.callbackFailures.get(0)); assertSame(marker, raw.callbackFailures.get(1));
            source.close(); assertEquals(1, raw.closes);
        }
    }

    @Test void interruptionIsCheckedBeforeHooksEvenForFilteredRowsAndInterruptFlagIsPreserved() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1), row(2));
        Hooks hooks = new Hooks(raw.events);
        raw.beforeRow = index -> { if (index == 1) Thread.currentThread().interrupt(); };
        ChainRecordSource source = wrap(raw, true, hooks);
        try {
            ExecutionHooks.Halt halt = assertThrows(ExecutionHooks.Halt.class, () -> source.read(value -> fail("discarded")));
            assertEquals(FailureCode.CANCELLED, halt.code()); assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, hooks.checks); assertEquals(2, raw.offered);
        } finally {
            Thread.interrupted(); source.close();
        }
    }

    @Test void absoluteDeadlineIsCheckedOnTheSecondDiscardedRawInputNotRestartedPerRow() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1), row(2), row(3)); raw.swallow = true;
        Hooks hooks = new Hooks(raw.events);
        TransformChain chain = chain(true);
        long started = System.nanoTime();
        raw.beforeRow = index -> {
            if (index == 1) while (System.nanoTime() - started < 1_000_000_000L) Thread.onSpinWait();
        };
        ChainRecordSource source = new ChainRecordSource(raw, chain, hooks, started, 1);
        SQLTimeoutException failure = assertThrows(SQLTimeoutException.class, () -> source.read(value -> fail("discarded")));
        assertEquals("TIMEOUT", failure.getMessage()); assertNull(failure.getCause());
        assertEquals(1, hooks.checks); assertEquals(3, raw.offered); assertTrue(raw.events.contains("eof"));
        assertSame(failure, raw.callbackFailures.get(0)); assertSame(failure, raw.callbackFailures.get(1));
        assertThrows(SQLTimeoutException.class, source::close);
        assertEquals(1, raw.closes);
    }

    @Test void expiredOrInterruptedReadStillAllowsRealCleanupAndNeverStartsDelegateRead() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        Hooks hooks = new Hooks(raw.events);
        ChainRecordSource source = new ChainRecordSource(raw, chain(false), hooks, System.nanoTime() - 2_000_000_000L, 1);
        assertThrows(SQLTimeoutException.class, () -> source.read(value -> fail("expired")));
        assertThrows(SQLTimeoutException.class, source::close);
        assertEquals(0, raw.reads); assertEquals(1, raw.closes); assertEquals(0, hooks.checks);
        Source interrupted = new Source(new ArrayList<>(), row(1));
        ChainRecordSource second = wrap(interrupted, false, hooks);
        try {
            Thread.currentThread().interrupt();
            assertEquals(FailureCode.CANCELLED, assertThrows(ExecutionHooks.Halt.class, () -> second.read(value -> fail("interrupted"))).code());
        } finally { Thread.interrupted(); second.close(); }
        assertEquals(0, interrupted.reads); assertEquals(1, interrupted.closes);
    }

    @Test void ordinaryHookFailureExposesOnlySafeCodeAndIsStickyWhenDelegateSwallowsIt() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1), row(2)); raw.swallow = true;
        Hooks hooks = new Hooks(raw.events); hooks.failure = new IOException("secret row and credential");
        ChainRecordSource source = wrap(raw, true, hooks);
        IOException failure = assertThrows(IOException.class, () -> source.read(value -> fail("discarded")));
        assertEquals("HOOK_FAILED", failure.getMessage()); assertNull(failure.getCause()); assertEquals(0, failure.getSuppressed().length);
        assertEquals(1, hooks.checks); assertEquals(2, raw.offered);
        assertSame(failure, raw.callbackFailures.get(0)); assertSame(failure, raw.callbackFailures.get(1));
        source.close();
    }

    @Test void sourceSchemaAndValueValidationCannotBeBypassedByDiscardingAllRows() throws Exception {
        for (TypedRecord bad : Arrays.asList(null, new TypedRecord(new RecordSchema(List.of(
                new FieldDefinition("forged", ValueType.INT64, false))), List.of(1L)))) {
            Source raw = new Source(new ArrayList<>(), bad); raw.swallow = true;
            Hooks hooks = new Hooks(raw.events);
            ChainRecordSource source = wrap(raw, true, hooks);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(value -> fail("discarded")));
            assertEquals("TRANSFORM_VALUE_INVALID", failure.getMessage()); assertNull(failure.getCause());
            assertEquals(1, hooks.checks); source.close();
        }
    }

    @Test void swallowedConsumerExceptionErrorOrDirectThrowableIsLatchedBeforeFurtherRowsOrTailErrors() throws Exception {
        for (Throwable marker : List.of(new IOException("SINK_FAILURE"), new AssertionError("SINK_ERROR"), new Throwable("SINK_THROWABLE"))) {
            Source raw = new Source(new ArrayList<>(), row(1), row(2)); raw.swallow = true;
            raw.readFailure = new IOException("SECONDARY_TAIL_FAILURE");
            ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
            AtomicInteger deliveries = new AtomicInteger();
            Throwable failure = assertThrows(Throwable.class, () -> source.read(value -> {
                deliveries.incrementAndGet(); rethrow(marker);
            }));
            assertSame(marker, failure); assertEquals(1, deliveries.get()); assertEquals(2, raw.offered);
            assertSame(marker, raw.callbackFailures.get(0)); assertSame(marker, raw.callbackFailures.get(1));
            source.close(); assertEquals(1, raw.closes);
        }
    }

    @Test void foreignThreadCallbackIsRejectedAndCannotReachSinkEvenIfSourceSwallowsIt() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1));
        AtomicReference<Throwable> asynchronous = new AtomicReference<>();
        raw.beforeRow = index -> {
            Thread thread = new Thread(() -> {
                try { raw.consumer.accept(row(9)); } catch (Throwable failure) { asynchronous.set(failure); }
            });
            thread.start(); thread.join(2000); assertFalse(thread.isAlive());
        };
        raw.swallow = true;
        ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
        AtomicInteger delivered = new AtomicInteger();
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> source.read(value -> delivered.incrementAndGet()));
        assertEquals("CHAIN_SOURCE_STATE", failure.getMessage()); assertSame(failure, asynchronous.get());
        assertEquals(0, delivered.get()); source.close();
    }

    @Test void reentrantCallbackIsRejectedEvenWhenSinkAndSourceBothSwallowTheRejection() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1), row(2)); raw.swallow = true;
        ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
        AtomicInteger delivered = new AtomicInteger();
        AtomicReference<Throwable> reentrant = new AtomicReference<>();
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> source.read(value -> {
            delivered.incrementAndGet();
            reentrant.set(assertThrows(IllegalStateException.class, () -> raw.consumer.accept(row(8))));
        }));
        assertSame(reentrant.get(), failure); assertEquals(1, delivered.get()); assertEquals(2, raw.offered);
        source.close();
    }

    @Test void lateCallbackBeforeDuringAndAfterCloseNeverDeliversAndIsSticky() throws Exception {
        for (int phase = 0; phase < 3; phase++) {
            Source raw = new Source(new ArrayList<>(), row(1));
            ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
            AtomicInteger delivered = new AtomicInteger(); source.read(value -> delivered.incrementAndGet());
            AtomicReference<Throwable> late = new AtomicReference<>();
            Action callback = () -> late.set(assertThrows(IllegalStateException.class, () -> raw.consumer.accept(row(9))));
            if (phase == 0) callback.run();
            if (phase == 1) raw.onClose = callback;
            if (phase < 2) assertThrows(IllegalStateException.class, source::close);
            else { source.close(); callback.run(); }
            assertSame(late.get(), assertThrows(IllegalStateException.class, source::close));
            assertEquals(1, delivered.get()); assertEquals(1, raw.closes);
        }
    }

    @Test void observedSourceLateCallbacksCannotMutateCountsBeforeDuringOrAfterClose() throws Exception {
        for (int phase = 0; phase < 3; phase++) {
            Source raw = new Source(new ArrayList<>(), row(1));
            NodeMetrics metrics = new NodeMetrics();
            ChainRecordSource source = observed(raw, metrics);
            source.read(value -> { });
            List<NodeMetrics.Snapshot> frozen = metrics.snapshots();
            List<NodeMetrics.Event> events = metrics.events();
            AtomicReference<Throwable> late = new AtomicReference<>();
            Action callback = () -> late.set(assertThrows(IllegalStateException.class, () -> raw.consumer.accept(row(9))));
            if (phase == 0) callback.run();
            if (phase == 1) raw.onClose = callback;
            if (phase < 2) assertThrows(IllegalStateException.class, source::close);
            else { source.close(); callback.run(); }
            assertEquals(frozen, metrics.snapshots(), "late raw callback changed source counts");
            assertEquals(events, metrics.events(), "late raw callback changed terminal diagnostics");
            assertSame(late.get(), assertThrows(IllegalStateException.class, () -> raw.consumer.accept(row(10))));
            assertEquals(frozen, metrics.snapshots());
            assertEquals(1, raw.closes);
        }
    }

    @Test void observedSourceRejectsForeignThreadBeforeCountingAndRetainsFirstIdentity() throws Exception {
        Source raw = new Source(new ArrayList<>(), row(1)); raw.swallow = true;
        NodeMetrics metrics = new NodeMetrics();
        AtomicReference<Throwable> foreign = new AtomicReference<>();
        raw.beforeRow = index -> {
            Thread thread = new Thread(() -> {
                try { raw.consumer.accept(row(9)); } catch (Throwable failure) { foreign.set(failure); }
            });
            thread.start(); thread.join(2000); assertFalse(thread.isAlive());
        };
        ChainRecordSource source = observed(raw, metrics);
        Throwable failure = assertThrows(IllegalStateException.class, () -> source.read(value -> fail("foreign callback delivered")));
        assertSame(foreign.get(), failure); assertSame(failure, raw.callbackFailures.getFirst());
        assertEquals(0, metrics.snapshots().getFirst().input());
        source.close();
    }

    @Test void observedSourceRejectsReentryBeforeCountingAndStopsAfterSwallowedFirstError() throws Exception {
        for (boolean reenter : List.of(false, true)) {
            Source raw = new Source(new ArrayList<>(), row(1), row(2)); raw.swallow = true;
            NodeMetrics metrics = new NodeMetrics();
            ChainRecordSource source = observed(raw, metrics);
            IOException downstream = new IOException("private-downstream");
            AtomicReference<Throwable> first = new AtomicReference<>();
            Throwable failure = assertThrows(Throwable.class, () -> source.read(value -> {
                if (reenter) first.set(assertThrows(IllegalStateException.class, () -> raw.consumer.accept(row(9))));
                else throw downstream;
            }));
            assertSame(reenter ? first.get() : downstream, failure);
            assertSame(failure, raw.callbackFailures.getFirst());
            assertSame(failure, raw.callbackFailures.getLast());
            assertEquals(1, metrics.snapshots().getFirst().input());
            assertEquals(1, metrics.snapshots().getFirst().output());
            assertTrue(metrics.events().isEmpty(), "downstream error must not become source failure");
            source.close();
        }
    }

    private static ChainRecordSource observed(Source raw, NodeMetrics metrics) throws IOException {
        return new ChainRecordSource(ObservedRecordSource.wrap(raw, metrics, "actual-source", "FILE_SOURCE"),
                chain(false), new Hooks(raw.events), System.nanoTime(), 5);
    }

    @Test void readIsSingleUseCloseIsIdempotentAndClosingBeforeReadStillClosesDelegate() throws Exception {
        Source raw = new Source(new ArrayList<>());
        ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
        source.read(value -> fail("empty"));
        assertThrows(IllegalStateException.class, () -> source.read(value -> fail("reread")));
        source.close(); source.close();
        assertEquals(1, raw.reads); assertEquals(1, raw.closes);
        Source unopened = new Source(new ArrayList<>(), row(1));
        ChainRecordSource second = wrap(unopened, false, new Hooks(unopened.events));
        second.close(); second.close();
        assertThrows(IllegalStateException.class, () -> second.read(value -> fail("closed")));
        assertEquals(0, unopened.reads); assertEquals(1, unopened.closes);
    }

    @Test void overlappingReadAndCloseAreRejectedWithoutConcurrentDelegateAccess() throws Exception {
        for (boolean close : new boolean[]{false, true}) {
            Source raw = new Source(new ArrayList<>(), row(1));
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            raw.beforeRow = index -> { entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)); };
            ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
            AtomicReference<Throwable> readerFailure = new AtomicReference<>();
            Thread thread = new Thread(() -> {
                try { source.read(value -> fail("concurrent misuse must veto delivery")); }
                catch (Throwable failure) { readerFailure.set(failure); }
            });
            thread.start();
            Throwable rejection;
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                rejection = close ? assertThrows(IllegalStateException.class, source::close)
                        : assertThrows(IllegalStateException.class, () -> source.read(value -> fail("second reader")));
                assertEquals(0, raw.closes); assertEquals(1, raw.reads);
            } finally { release.countDown(); thread.join(3000); }
            assertFalse(thread.isAlive()); assertSame(rejection, readerFailure.get());
            source.close(); assertEquals(1, raw.closes);
        }
    }

    @Test void concurrentCloseCallsNeverCloseDelegateTwiceAndBothObserveTheStickyRejection() throws Exception {
        Source raw = new Source(new ArrayList<>());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        raw.onClose = () -> { entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)); };
        ChainRecordSource source = wrap(raw, false, new Hooks(raw.events));
        AtomicReference<Throwable> first = new AtomicReference<>();
        Thread closer = new Thread(() -> { try { source.close(); } catch (Throwable failure) { first.set(failure); } });
        closer.start();
        Throwable rejection;
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            rejection = assertThrows(IllegalStateException.class, source::close);
        } finally { release.countDown(); closer.join(3000); }
        assertFalse(closer.isAlive()); assertSame(rejection, first.get());
        assertSame(rejection, assertThrows(IllegalStateException.class, source::close));
        assertEquals(1, raw.closes);
    }

    @Test void nullConsumerAndConstructorArgumentsAreSafeAndDoNotLoseCleanup() throws Exception {
        Source raw = new Source(new ArrayList<>());
        TransformChain chain = chain(false); Hooks hooks = new Hooks(raw.events);
        for (int fault = 0; fault < 4; fault++) {
            int selected = fault;
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new ChainRecordSource(
                    selected == 0 ? null : raw, selected == 1 ? null : chain, selected == 2 ? null : hooks,
                    System.nanoTime(), selected == 3 ? 0 : 10));
            assertEquals("CHAIN_SOURCE_ARGUMENT", failure.getMessage()); assertNull(failure.getCause());
        }
        ChainRecordSource source = wrap(raw, false, hooks);
        assertThrows(IllegalArgumentException.class, () -> source.read(null));
        source.close(); assertEquals(0, raw.reads); assertEquals(1, raw.closes);
    }

    @Test void actualExecutorRequiresFilteredSourceEofAndCloseBeforeCommitAndRollsBackOnEitherFailure() throws Exception {
        for (int fault = 0; fault < 3; fault++) {
            try (JdbcFixture fixture = new JdbcFixture()) {
                Source raw = new Source(fixture.events, row(1), row(2), row(3));
                if (fault == 1) raw.readFailure = new IOException("TAIL_FAILURE");
                if (fault == 2) raw.closeFailure = new IOException("CLOSE_FAILURE");
                ChainRecordSource source = wrap(raw, true, fixture.hooks);
                ExecutionResult result = new RecordJdbcExecutor().execute(source, fixture.connection, fixture.plan(), fixture.hooks);
                assertEquals(3, raw.offered); assertEquals(1, raw.reads); assertEquals(1, raw.closes);
                assertEquals(0, fixture.rows()); assertEquals(0, fixture.sinkCloses);
                if (fault == 0) {
                    assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                    assertEquals(0, result.committedRows()); assertEquals(1, fixture.commits);
                    assertTrue(fixture.events.indexOf("eof") < fixture.events.indexOf("closed"));
                    assertTrue(fixture.events.indexOf("closed") < fixture.events.indexOf("before"));
                    assertTrue(fixture.events.indexOf("before") < fixture.events.indexOf("commit"));
                } else {
                    assertEquals(ExecutionResult.Status.FAILED, result.status(), result::toString);
                    assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
                    assertEquals(0, fixture.commits); assertEquals(1, fixture.rollbacks);
                    assertFalse(fixture.events.contains("before"));
                }
            }
        }
    }

    @Test void actualExecutorCannotAcknowledgeCommittingWhenSwallowedHaltOccursOnDiscardedRows() throws Exception {
        try (JdbcFixture fixture = new JdbcFixture()) {
            Source raw = new Source(fixture.events, row(1), row(2), row(3)); raw.swallow = true;
            // Executor admission also uses these hooks, so arm the halt at the first raw input.
            raw.beforeRow = index -> { if (index == 1) fixture.hooks.failure = new ExecutionHooks.Halt(FailureCode.LEASE_LOST); };
            ChainRecordSource source = wrap(raw, true, fixture.hooks);
            ExecutionResult result = new RecordJdbcExecutor().execute(source, fixture.connection, fixture.plan(), fixture.hooks);
            assertEquals(FailureCode.LEASE_LOST, result.code()); assertEquals(ExecutionResult.Status.FAILED, result.status());
            assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
            assertFalse(fixture.events.contains("before")); assertEquals(0, fixture.commits);
            assertEquals(1, raw.closes); assertEquals(0, fixture.rows());
        }
    }

    @Test void existingExecutorCommitUnknownBoundaryRemainsIntactWithTheDecorator() throws Exception {
        for (boolean commitFails : new boolean[]{false, true}) {
            try (JdbcFixture fixture = new JdbcFixture()) {
                Source raw = new Source(fixture.events, row(1));
                if (commitFails) fixture.failAfterCommit = true;
                else fixture.hooks.beforeFailure = new IOException("ACK_UNKNOWN");
                ChainRecordSource source = wrap(raw, false, fixture.hooks);
                ExecutionResult result = new RecordJdbcExecutor().execute(source, fixture.connection, fixture.plan(), fixture.hooks);
                assertEquals(ExecutionResult.Status.COMMIT_OUTCOME_UNKNOWN, result.status(), result::toString);
                assertEquals(ExecutionResult.TargetState.UNKNOWN, result.targetState()); assertEquals(0, result.committedRows());
                assertEquals(commitFails ? 1 : 0, fixture.commits); assertTrue(fixture.events.contains("unknown"));
                assertEquals(commitFails ? 0 : 1, fixture.rollbacks);
                assertTrue(fixture.events.indexOf("closed") < fixture.events.indexOf("before"));
                assertEquals(1, raw.closes); assertEquals(0, fixture.sinkCloses);
            }
        }
    }

    @Test void actualExecutorChecksFinalQualityRatioBeforeAcknowledgementAndRollsBackBatchedRows() throws Exception {
        for (boolean exceeds : new boolean[]{false, true}) {
            try (JdbcFixture fixture = new JdbcFixture()) {
                Source raw = new Source(fixture.events, row(-1), row(0), row(1), row(2));
                NodeMetrics metrics = new NodeMetrics();
                ChainRecordSource source = new ChainRecordSource(raw, quality(exceeds ? 2499 : 2500), fixture.hooks,
                        System.nanoTime(), 5, metrics);
                ExecutionResult result = new RecordJdbcExecutor().execute(source, fixture.connection, fixture.plan(), fixture.hooks);
                assertEquals(4, raw.offered); assertEquals(1, raw.closes);
                assertEquals(4, metrics.snapshots().getFirst().input());
                assertEquals(3, metrics.snapshots().getFirst().output());
                assertEquals(1, metrics.snapshots().getFirst().dropped());
                if (exceeds) {
                    assertEquals(ExecutionResult.Status.FAILED, result.status());
                    assertEquals(FailureCode.INVALID_VALUE, result.code());
                    assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
                    assertEquals(0, fixture.rows()); assertEquals(0, fixture.commits); assertEquals(1, fixture.rollbacks);
                    assertFalse(fixture.events.contains("before"));
                } else {
                    assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result::toString);
                    assertEquals(3, fixture.rows()); assertEquals(1, fixture.commits);
                    assertTrue(fixture.events.indexOf("eof") < fixture.events.indexOf("closed"));
                    assertTrue(fixture.events.indexOf("closed") < fixture.events.indexOf("before"));
                }
            }
        }
    }

    @Test void sourceTailFailureIsNotReplacedByAFinalQualityFailureAndCleanupStillRuns() throws Exception {
        List<String> events = new ArrayList<>();
        Source raw = new Source(events, row(-1));
        IOException tail = new IOException("SOURCE_TAIL_FAILURE"); raw.readFailure = tail;
        NodeMetrics metrics = new NodeMetrics();
        ChainRecordSource source = new ChainRecordSource(raw, quality(0), new Hooks(events), System.nanoTime(), 5, metrics);
        assertSame(tail, assertThrows(IOException.class, () -> source.read(value -> fail("dropped"))));
        source.close(); assertEquals(1, raw.closes);
        assertEquals(1, metrics.events().size(), "no threshold check after failed input");
    }

    private static TransformChain quality(int ratioBps) throws IOException {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "guard").put("kind", "ASSERT");
        ObjectNode config = step.putObject("config");
        config.putObject("predicate").put("op", "GE").put("field", "id").put("value", 0);
        config.putObject("quality").put("action", "DROP").put("maxFailureRatioBps", ratioBps);
        step.set("inputFields", fields.deepCopy()); step.set("outputFields", fields.deepCopy());
        return TransformChain.compileQuality(fields, WorkerJson.JSON.createArrayNode().add(step), 65_536);
    }

    private static ChainRecordSource wrap(Source source, boolean discard, Hooks hooks) throws IOException {
        return new ChainRecordSource(source, chain(discard), hooks, System.nanoTime(), 5);
    }
    private static TransformChain chain(boolean discard) throws IOException {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "filter").put("kind", "FILTER");
        step.putObject("config").putObject("predicate").put("op", discard ? "IS_NULL" : "IS_NOT_NULL").put("field", "id");
        step.set("inputFields", fields.deepCopy()); step.set("outputFields", fields.deepCopy());
        return TransformChain.compile(fields, WorkerJson.JSON.createArrayNode().add(step), 65_536);
    }
    private static TypedRecord row(long id) { return new TypedRecord(SCHEMA, List.of(id)); }
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable failure) throws T {
        throw (T) failure;
    }
    @FunctionalInterface private interface Action { void run() throws Exception; }
    @FunctionalInterface private interface BeforeRow { void run(int index) throws Exception; }

    private static final class Source implements RecordSource {
        final List<String> events;
        final List<TypedRecord> rows;
        final List<Throwable> callbackFailures = new ArrayList<>();
        int reads, closes, offered;
        boolean swallow;
        Throwable readFailure, closeFailure;
        RowConsumer consumer;
        BeforeRow beforeRow = index -> { };
        Action onClose = () -> { };
        Source(List<String> events, TypedRecord... rows) { this.events = events; this.rows = Arrays.asList(rows); }
        public void read(RowConsumer consumer) throws Exception {
            reads++; events.add("read"); this.consumer = consumer;
            for (int i = 0; i < rows.size(); i++) {
                beforeRow.run(i); offered++;
                try { consumer.accept(rows.get(i)); }
                catch (Throwable failure) { callbackFailures.add(failure); if (!swallow) rethrow(failure); }
            }
            if (readFailure != null) rethrow(readFailure);
            events.add("eof");
        }
        public void close() throws Exception {
            closes++; events.add("close"); onClose.run();
            if (closeFailure != null) rethrow(closeFailure);
            events.add("closed");
        }
    }
    private static final class Hooks implements ExecutionHooks {
        final List<String> events;
        int checks, failAt = 1;
        Exception failure, beforeFailure;
        Hooks(List<String> events) { this.events = events; }
        public void checkMayWrite() throws Exception {
            events.add("check"); checks++;
            if (checks >= failAt && failure != null) throw failure;
        }
        public CommitDecision beforeCommit() throws Exception {
            events.add("before"); if (beforeFailure != null) throw beforeFailure; return CommitDecision.ACKNOWLEDGED;
        }
        public void afterCommit() { events.add("after"); }
        public void afterRollback() { events.add("rolled"); }
        public void outcomeUnknown() { events.add("unknown"); }
    }

    /** Real H2 SQL, metadata, batches and transactions; only advertised dialect/version and explicit commit fault are shimmed. */
    private static final class JdbcFixture implements AutoCloseable {
        final List<String> events = new ArrayList<>();
        final Hooks hooks = new Hooks(events);
        final Connection raw;
        final Connection connection;
        final JdbcTable target;
        int commits, rollbacks, sinkCloses;
        boolean failAfterCommit;
        JdbcFixture() throws Exception {
            raw = DriverManager.getConnection("jdbc:h2:mem:chain_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL");
            try (Statement statement = raw.createStatement()) { statement.execute("CREATE TABLE \"dst\" (\"id\" BIGINT NOT NULL PRIMARY KEY)"); }
            DatabaseMetaData metadata = raw.getMetaData();
            try (ResultSet columns = metadata.getColumns(raw.getCatalog(), "PUBLIC", "dst", null)) {
                assertTrue(columns.next());
                JdbcColumn column = new JdbcColumn("id", false, SCHEMA.field(0), columns.getInt("DATA_TYPE"),
                        columns.getString("TYPE_NAME"), columns.getInt("COLUMN_SIZE"), columns.getInt("DECIMAL_DIGITS"), false);
                target = new JdbcTable(JdbcDialect.POSTGRESQL16, "PUBLIC", "dst", List.of(column), List.of("id"));
                assertFalse(columns.next());
            }
            DatabaseMetaData advertised = (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DatabaseMetaData.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getDatabaseProductName" -> "PostgreSQL";
                        case "getDatabaseMajorVersion" -> 16;
                        default -> call(metadata, method, args);
                    });
            connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getMetaData": return advertised;
                    case "commit":
                        commits++; events.add("commit"); raw.commit();
                        if (failAfterCommit) throw new SQLException("COMMIT_UNKNOWN");
                        return null;
                    case "rollback": rollbacks++; events.add("rollback"); raw.rollback(); return null;
                    case "close": sinkCloses++; raw.close(); return null;
                    default: return call(raw, method, args);
                }
            });
        }
        RecordJdbcPlan plan() {
            return new RecordJdbcPlan(SCHEMA, target, List.of(new JdbcBatchPlan.Mapping("id", "id")),
                    new JdbcBudgets(2, 100, 5, 65_536, 8L * 1024 * 1024, 2));
        }
        long rows() throws SQLException {
            try (Statement statement = raw.createStatement(); ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM \"dst\"")) {
                assertTrue(rows.next()); return rows.getLong(1);
            }
        }
        public void close() throws SQLException { raw.close(); }
        private static Object call(Object target, Method method, Object[] args) throws Throwable {
            try { return method.invoke(target, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }
    }
}
