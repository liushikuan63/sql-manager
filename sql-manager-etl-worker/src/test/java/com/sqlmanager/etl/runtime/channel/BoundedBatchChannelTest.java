package com.sqlmanager.etl.runtime.channel;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordBatch;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.sqlmanager.etl.runtime.channel.BoundedBatchChannel.State;
import static com.sqlmanager.etl.runtime.channel.BoundedBatchChannel.TerminationException;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class BoundedBatchChannelTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final RecordSchema SCHEMA = new RecordSchema(
            List.of(new FieldDefinition("id", ValueType.INT64, false)));

    private static RecordBatch batch(long id) {
        return new RecordBatch(SCHEMA, List.of(new TypedRecord(SCHEMA, List.of(id))));
    }

    private static BoundedBatchChannel channel(int capacity, long budget) {
        return new BoundedBatchChannel(SCHEMA, capacity, budget);
    }

    /** No executors, sleeps or unbounded waits; cleanup also works after an assertion failure. */
    private static final class Async<T> implements AutoCloseable {
        private final FutureTask<T> result;
        private final Thread thread;

        private Async(Callable<T> action) throws InterruptedException {
            CountDownLatch started = new CountDownLatch(1);
            result = new FutureTask<>(() -> {
                started.countDown();
                return action.call();
            });
            thread = new Thread(result, "bounded-batch-channel-test");
            thread.setDaemon(true);
            thread.start();
            assertTrue(started.await(3, TimeUnit.SECONDS), "Test task did not start");
        }

        private T get() throws InterruptedException, ExecutionException, TimeoutException {
            return result.get(3, TimeUnit.SECONDS);
        }

        private void assertPending() {
            assertThrows(TimeoutException.class, () -> result.get(40, TimeUnit.MILLISECONDS));
        }

        @Override
        public void close() throws InterruptedException {
            thread.interrupt();
            thread.join(3000);
            assertFalse(thread.isAlive(), "Test task did not terminate");
        }
    }

    private static State sendUntilTerminated(BoundedBatchChannel channel, RecordBatch batch) throws Exception {
        try {
            channel.send(batch, WAIT);
            throw new AssertionError("Blocked send unexpectedly succeeded");
        } catch (TerminationException ended) {
            return ended.state();
        }
    }

    private static State receiveUntilTerminated(BoundedBatchChannel channel) throws Exception {
        try {
            channel.receive(WAIT);
            throw new AssertionError("Blocked receive unexpectedly succeeded");
        } catch (TerminationException ended) {
            return ended.state();
        }
    }

    private static void abort(BoundedBatchChannel channel, State state) {
        if (state == State.FAILED) channel.fail();
        else if (state == State.CANCELLED) channel.cancel();
        else throw new AssertionError("Not an abnormal terminal state");
    }

    private static void assertSnapshot(BoundedBatchChannel channel, State state, int count, long weight) {
        assertEquals(new BoundedBatchChannel.Snapshot(state, count, weight), channel.snapshot());
    }

    @Test
    void validatesConfigurationAndExposesFixedLimits() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedBatchChannel(null, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> channel(0, 1));
        assertThrows(IllegalArgumentException.class, () -> channel(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> channel(1, 0));
        assertThrows(IllegalArgumentException.class, () -> channel(1, -1));
        BoundedBatchChannel channel = channel(2, Long.MAX_VALUE);
        assertSame(SCHEMA, channel.schema());
        assertEquals(2, channel.capacity());
        assertEquals(Long.MAX_VALUE, channel.maxQueuedRetainedWeightBytes());
        assertSnapshot(channel, State.OPEN, 0, 0);
    }

    @Test
    void rejectsInvalidOrPermanentlyOversizedBatchesWithoutChangingQueue() throws Exception {
        RecordBatch valid = batch(1);
        BoundedBatchChannel channel = channel(2, valid.retainedWeightBytes());
        channel.send(valid, Duration.ZERO);
        RecordSchema mismatch = new RecordSchema(List.of(new FieldDefinition("ID", ValueType.INT64, false)));
        RecordBatch wrong = new RecordBatch(mismatch, List.of(new TypedRecord(mismatch, List.of(2L))));
        RecordBatch tooHeavy = new RecordBatch(SCHEMA, List.of(valid.row(0), valid.row(0)));
        assertThrows(IllegalArgumentException.class, () -> channel.send(null, WAIT));
        assertThrows(IllegalArgumentException.class, () -> channel.send(wrong, WAIT));
        assertThrows(IllegalArgumentException.class, () -> channel.send(tooHeavy, WAIT));
        assertThrows(IllegalArgumentException.class,
                () -> channel.send(new RecordBatch(SCHEMA, Arrays.asList((TypedRecord) null)), WAIT));
        assertSnapshot(channel, State.OPEN, 1, valid.retainedWeightBytes());
        assertSame(valid, channel.receive(Duration.ZERO).orElseThrow());
        BoundedBatchChannel neverFits = channel(1, valid.retainedWeightBytes() - 1);
        assertThrows(IllegalArgumentException.class, () -> neverFits.send(valid, WAIT));
        assertSnapshot(neverFits, State.OPEN, 0, 0);
    }

    @Test
    void exactSchemaEqualityAndFifoPreserveBinaryNullAndIdentity() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("b", ValueType.BINARY, true),
                new FieldDefinition("s", ValueType.STRING, true)));
        RecordSchema equal = new RecordSchema(schema.fields());
        byte[] bytes = {0, -1, 2};
        RecordBatch first = new RecordBatch(equal,
                List.of(new TypedRecord(equal, Arrays.asList(bytes, null))));
        RecordBatch second = new RecordBatch(equal,
                List.of(new TypedRecord(equal, Arrays.asList(null, "two"))));
        BoundedBatchChannel channel = new BoundedBatchChannel(schema, 2,
                first.retainedWeightBytes() + second.retainedWeightBytes());
        channel.send(first, Duration.ZERO);
        channel.send(second, Duration.ZERO);
        bytes[0] = 9;
        RecordBatch received = channel.receive(Duration.ZERO).orElseThrow();
        assertSame(first, received);
        ((byte[]) received.row(0).values().getFirst())[1] = 9;
        assertArrayEquals(new byte[]{0, -1, 2}, (byte[]) received.row(0).get(0));
        assertNull(received.row(0).get(1));
        assertSame(second, channel.receive(Duration.ZERO).orElseThrow());
        assertNull(second.row(0).get(0));
        assertSnapshot(channel, State.OPEN, 0, 0);
    }

    @Test
    void emptyBatchIsDataAndConsumesCapacityAndWeightNotEof() throws Exception {
        RecordBatch empty = new RecordBatch(SCHEMA, List.of());
        BoundedBatchChannel channel = channel(1, empty.retainedWeightBytes());
        channel.send(empty, Duration.ZERO);
        assertSnapshot(channel, State.OPEN, 1, empty.retainedWeightBytes());
        assertThrows(TimeoutException.class, () -> channel.send(empty, Duration.ZERO));
        channel.close();
        assertSame(empty, channel.receive(Duration.ZERO).orElseThrow());
        assertEquals(Optional.empty(), channel.receive(Duration.ZERO));
    }

    @Test
    void countLimitBackpressuresAndReceiveReleasesSender() throws Exception {
        RecordBatch first = batch(1), second = batch(2);
        BoundedBatchChannel channel = channel(1, 2 * first.retainedWeightBytes());
        channel.send(first, Duration.ZERO);
        try (Async<Boolean> sender = new Async<>(() -> {
            channel.send(second, WAIT);
            return true;
        })) {
            sender.assertPending();
            assertSnapshot(channel, State.OPEN, 1, first.retainedWeightBytes());
            assertSame(first, channel.receive(WAIT).orElseThrow());
            assertTrue(sender.get());
            assertSame(second, channel.receive(WAIT).orElseThrow());
            assertSnapshot(channel, State.OPEN, 0, 0);
        }
    }

    @Test
    void totalWeightBackpressuresEvenWithSpareCountCapacity() throws Exception {
        RecordBatch first = batch(1), second = batch(2);
        long weight = first.retainedWeightBytes();
        BoundedBatchChannel channel = channel(3, 2 * weight - 1);
        channel.send(first, Duration.ZERO);
        try (Async<Boolean> sender = new Async<>(() -> {
            channel.send(second, WAIT);
            return true;
        })) {
            sender.assertPending();
            assertSnapshot(channel, State.OPEN, 1, weight);
            assertSame(first, channel.receive(WAIT).orElseThrow());
            assertTrue(sender.get());
            assertSnapshot(channel, State.OPEN, 1, weight);
        }
    }

    @Test
    void freeingWeightWakesEligibleProducerWhenAnotherNeedsMore() throws Exception {
        RecordBatch small = batch(1);
        RecordBatch large = new RecordBatch(SCHEMA, List.of(small.row(0), small.row(0)));
        long budget = large.retainedWeightBytes();
        BoundedBatchChannel channel = channel(4, budget);
        channel.send(small, Duration.ZERO);
        try (Async<Boolean> heavy = new Async<>(() -> { channel.send(large, WAIT); return true; });
             Async<Boolean> light = new Async<>(() -> { channel.send(small, WAIT); return true; })) {
            heavy.assertPending();
            light.assertPending();
            assertSame(small, channel.receive(WAIT).orElseThrow());
            // Whichever producer wins, consume it to allow the other one to finish.
            RecordBatch winner = channel.receive(WAIT).orElseThrow();
            assertTrue(winner == small || winner == large);
            assertTrue(heavy.get());
            assertTrue(light.get());
            RecordBatch last = channel.receive(WAIT).orElseThrow();
            assertNotSame(winner, last);
            assertSnapshot(channel, State.OPEN, 0, 0);
        }
    }

    @Test
    void closeWakesAllBlockedSendersAndDrainsBeforeRepeatableEof() throws Exception {
        RecordBatch first = batch(1), second = batch(2);
        BoundedBatchChannel channel = channel(2, Long.MAX_VALUE);
        channel.send(first, Duration.ZERO);
        channel.send(second, Duration.ZERO);
        List<Async<State>> senders = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) senders.add(new Async<>(() -> sendUntilTerminated(channel, batch(3))));
            for (Async<State> sender : senders) sender.assertPending();
            channel.close();
            channel.close();
            for (Async<State> sender : senders) assertEquals(State.COMPLETED, sender.get());
            assertSnapshot(channel, State.COMPLETED, 2, first.retainedWeightBytes() + second.retainedWeightBytes());
            assertSame(first, channel.receive(Duration.ZERO).orElseThrow());
            assertSame(second, channel.receive(Duration.ZERO).orElseThrow());
            assertTrue(channel.receive(Duration.ZERO).isEmpty());
            assertTrue(channel.receive(WAIT).isEmpty());
            TerminationException error = assertThrows(TerminationException.class, () -> channel.send(first, WAIT));
            assertEquals(State.COMPLETED, error.state());
            assertSnapshot(channel, State.COMPLETED, 0, 0);
        } finally {
            for (Async<State> sender : senders) sender.close();
        }
    }

    @Test
    void closeWakesAllEmptyReceiversWithEof() throws Exception {
        BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
        List<Async<Optional<RecordBatch>>> receivers = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) receivers.add(new Async<>(() -> channel.receive(WAIT)));
            for (Async<Optional<RecordBatch>> receiver : receivers) receiver.assertPending();
            channel.close();
            for (Async<Optional<RecordBatch>> receiver : receivers) assertTrue(receiver.get().isEmpty());
        } finally {
            for (Async<Optional<RecordBatch>> receiver : receivers) receiver.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"FAILED", "CANCELLED"})
    void abnormalTerminationClearsQueueAndWakesEverySender(State terminal) throws Exception {
        RecordBatch batch = batch(1);
        BoundedBatchChannel channel = channel(1, batch.retainedWeightBytes());
        channel.send(batch, Duration.ZERO);
        List<Async<State>> senders = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) senders.add(new Async<>(() -> sendUntilTerminated(channel, batch)));
            for (Async<State> sender : senders) sender.assertPending();
            abort(channel, terminal);
            for (Async<State> sender : senders) assertEquals(terminal, sender.get());
            assertSnapshot(channel, terminal, 0, 0);
            assertEquals(terminal, assertThrows(TerminationException.class, () -> channel.receive(WAIT)).state());
            assertEquals(terminal, assertThrows(TerminationException.class, () -> channel.send(batch, WAIT)).state());
        } finally {
            for (Async<State> sender : senders) sender.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"FAILED", "CANCELLED"})
    void abnormalTerminationWakesEveryEmptyReceiver(State terminal) throws Exception {
        BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
        List<Async<State>> receivers = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) receivers.add(new Async<>(() -> receiveUntilTerminated(channel)));
            for (Async<State> receiver : receivers) receiver.assertPending();
            abort(channel, terminal);
            for (Async<State> receiver : receivers) assertEquals(terminal, receiver.get());
            assertSnapshot(channel, terminal, 0, 0);
        } finally {
            for (Async<State> receiver : receivers) receiver.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"FAILED", "CANCELLED"})
    void abnormalTerminationCanAbortGracefulDrainingAndFirstAbnormalWins(State terminal) throws Exception {
        BoundedBatchChannel channel = channel(2, Long.MAX_VALUE);
        channel.send(batch(1), Duration.ZERO);
        channel.close();
        abort(channel, terminal);
        channel.fail();
        channel.cancel();
        channel.close();
        abort(channel, terminal);
        assertSnapshot(channel, terminal, 0, 0);
        TerminationException error = assertThrows(TerminationException.class, () -> channel.receive(Duration.ZERO));
        assertEquals(terminal, error.state());
        assertNull(error.getCause());
    }

    @Test
    void errorsNeverContainRowValuesOrRetainExternalFailureCauses() throws Exception {
        String secret = "private-row-value";
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("text", ValueType.STRING, false)));
        RecordBatch batch = new RecordBatch(schema, List.of(new TypedRecord(schema, List.of(secret))));
        BoundedBatchChannel channel = new BoundedBatchChannel(schema, 1, batch.retainedWeightBytes());
        channel.send(batch, Duration.ZERO);
        TimeoutException timeout = assertThrows(TimeoutException.class, () -> channel.send(batch, Duration.ZERO));
        assertFalse(timeout.toString().contains(secret));
        channel.fail();
        TerminationException ended = assertThrows(TerminationException.class, () -> channel.receive(WAIT));
        assertFalse(ended.toString().contains(secret));
        assertNull(ended.getCause());
        assertSnapshot(channel, State.FAILED, 0, 0);
    }

    @Test
    void zeroAndFiniteTimeoutsLeaveStateAndCountersUnchanged() throws Exception {
        BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
        assertThrows(TimeoutException.class, () -> channel.receive(Duration.ZERO));
        assertThrows(TimeoutException.class, () -> channel.receive(Duration.ofMillis(20)));
        RecordBatch first = batch(1), next = batch(2);
        channel.send(first, Duration.ZERO);
        assertThrows(TimeoutException.class, () -> channel.send(next, Duration.ZERO));
        assertThrows(TimeoutException.class, () -> channel.send(next, Duration.ofMillis(20)));
        assertSnapshot(channel, State.OPEN, 1, first.retainedWeightBytes());
        assertSame(first, channel.receive(Duration.ZERO).orElseThrow());
        channel.send(next, Duration.ZERO);
        assertSame(next, channel.receive(Duration.ZERO).orElseThrow());
        assertSnapshot(channel, State.OPEN, 0, 0);
    }

    @Test
    void invalidDurationsAreRejectedIncludingNanosecondOverflow() {
        BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
        for (Duration invalid : Arrays.asList(null, Duration.ofNanos(-1), Duration.ofSeconds(Long.MAX_VALUE))) {
            assertThrows(IllegalArgumentException.class, () -> channel.send(batch(1), invalid));
            assertThrows(IllegalArgumentException.class, () -> channel.receive(invalid));
        }
        assertSnapshot(channel, State.OPEN, 0, 0);
    }

    @Test
    void interruptingBlockedSenderDoesNotEnqueueOrConsumeBudget() throws Exception {
        RecordBatch first = batch(1);
        BoundedBatchChannel channel = channel(1, first.retainedWeightBytes());
        channel.send(first, Duration.ZERO);
        try (Async<Boolean> sender = new Async<>(() -> {
            assertThrows(InterruptedException.class, () -> channel.send(batch(2), WAIT));
            return true;
        })) {
            sender.assertPending();
            sender.thread.interrupt();
            assertTrue(sender.get());
            assertSnapshot(channel, State.OPEN, 1, first.retainedWeightBytes());
            assertSame(first, channel.receive(Duration.ZERO).orElseThrow());
        }
    }

    @Test
    void interruptingBlockedReceiverDoesNotCloseChannel() throws Exception {
        BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
        try (Async<Boolean> receiver = new Async<>(() -> {
            assertThrows(InterruptedException.class, () -> channel.receive(WAIT));
            return true;
        })) {
            receiver.assertPending();
            receiver.thread.interrupt();
            assertTrue(receiver.get());
            assertSnapshot(channel, State.OPEN, 0, 0);
            RecordBatch batch = batch(1);
            channel.send(batch, Duration.ZERO);
            assertSame(batch, channel.receive(Duration.ZERO).orElseThrow());
        }
    }

    @Test
    void alreadyInterruptedCallerCannotSendOrReceiveEvenWhenImmediatelyReady() throws Exception {
        BoundedBatchChannel channel = channel(2, Long.MAX_VALUE);
        RecordBatch batch = batch(1);
        channel.send(batch, Duration.ZERO);
        try (Async<Boolean> caller = new Async<>(() -> {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> channel.send(batch, Duration.ZERO));
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> channel.receive(Duration.ZERO));
            return true;
        })) {
            assertTrue(caller.get());
            assertSnapshot(channel, State.OPEN, 1, batch.retainedWeightBytes());
        }
    }

    @Test
    void sendRacingCloseEitherCommitsBeforeCloseOrIsRejected() throws Exception {
        for (int attempt = 0; attempt < 60; attempt++) {
            BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
            RecordBatch batch = batch(attempt);
            CountDownLatch go = new CountDownLatch(1);
            try (Async<Boolean> sender = new Async<>(() -> {
                assertTrue(go.await(3, TimeUnit.SECONDS));
                try {
                    channel.send(batch, WAIT);
                    return true;
                } catch (TerminationException ended) {
                    assertEquals(State.COMPLETED, ended.state());
                    return false;
                }
            }); Async<Boolean> closer = new Async<>(() -> {
                assertTrue(go.await(3, TimeUnit.SECONDS));
                channel.close();
                return true;
            })) {
                go.countDown();
                boolean sent = sender.get();
                assertTrue(closer.get());
                assertSnapshot(channel, State.COMPLETED, sent ? 1 : 0, sent ? batch.retainedWeightBytes() : 0);
                if (sent) assertSame(batch, channel.receive(Duration.ZERO).orElseThrow());
                assertTrue(channel.receive(Duration.ZERO).isEmpty());
                assertThrows(TerminationException.class, () -> channel.send(batch, Duration.ZERO));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"FAILED", "CANCELLED"})
    void sendRacingAbortCannotLeaveQueuedReferencesOrWeight(State terminal) throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            BoundedBatchChannel channel = channel(1, Long.MAX_VALUE);
            CountDownLatch go = new CountDownLatch(1);
            try (Async<Boolean> sender = new Async<>(() -> {
                assertTrue(go.await(3, TimeUnit.SECONDS));
                try { channel.send(batch(1), WAIT); }
                catch (TerminationException ended) { assertEquals(terminal, ended.state()); }
                return true;
            }); Async<Boolean> aborter = new Async<>(() -> {
                assertTrue(go.await(3, TimeUnit.SECONDS));
                abort(channel, terminal);
                return true;
            })) {
                go.countDown();
                assertTrue(sender.get());
                assertTrue(aborter.get());
                assertSnapshot(channel, terminal, 0, 0);
                assertEquals(terminal, assertThrows(TerminationException.class,
                        () -> channel.receive(Duration.ZERO)).state());
            }
        }
    }

    @Test
    void concurrentProducersAndConsumersDeliverExactlyOnceWithinBothLimits() throws Exception {
        int producerCount = 4, each = 40;
        long budget = 2 * batch(0).retainedWeightBytes();
        BoundedBatchChannel channel = channel(3, budget);
        Set<Long> observed = ConcurrentHashMap.newKeySet();
        List<Async<Boolean>> consumers = new ArrayList<>();
        List<Async<Boolean>> producers = new ArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        try {
            for (int i = 0; i < 3; i++) consumers.add(new Async<>(() -> {
                assertTrue(go.await(3, TimeUnit.SECONDS));
                Optional<RecordBatch> received;
                while ((received = channel.receive(WAIT)).isPresent()) {
                    assertTrue(observed.add((Long) received.orElseThrow().row(0).get(0)), "Duplicate delivery");
                    assertWithinLimits(channel, budget);
                }
                return true;
            }));
            for (int p = 0; p < producerCount; p++) {
                int producer = p;
                producers.add(new Async<>(() -> {
                    assertTrue(go.await(3, TimeUnit.SECONDS));
                    for (int i = 0; i < each; i++) {
                        channel.send(batch((long) producer * each + i), WAIT);
                        assertWithinLimits(channel, budget);
                    }
                    return true;
                }));
            }
            go.countDown();
            for (Async<Boolean> producer : producers) assertTrue(producer.get());
            channel.close();
            for (Async<Boolean> consumer : consumers) assertTrue(consumer.get());
            Set<Long> expected = new HashSet<>();
            for (long id = 0; id < (long) producerCount * each; id++) expected.add(id);
            assertEquals(expected, observed);
            assertSnapshot(channel, State.COMPLETED, 0, 0);
        } finally {
            channel.cancel();
            for (Async<Boolean> producer : producers) producer.close();
            for (Async<Boolean> consumer : consumers) consumer.close();
        }
    }

    private static void assertWithinLimits(BoundedBatchChannel channel, long budget) {
        BoundedBatchChannel.Snapshot snapshot = channel.snapshot();
        assertTrue(snapshot.queuedBatchCount() >= 0 && snapshot.queuedBatchCount() <= channel.capacity());
        assertTrue(snapshot.queuedRetainedWeightBytes() >= 0 && snapshot.queuedRetainedWeightBytes() <= budget);
    }
}
