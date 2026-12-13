package com.sqlmanager.etl.runtime.channel;

import com.sqlmanager.etl.core.RecordBatch;
import com.sqlmanager.etl.core.RecordSchema;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

// Abnormal termination supersedes graceful draining so graph cancellation releases queued data.
public final class BoundedBatchChannel implements AutoCloseable {
    public enum State { OPEN, COMPLETED, FAILED, CANCELLED }

    public record Snapshot(State state, int queuedBatchCount, long queuedRetainedWeightBytes) { }

    public static final class TerminationException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final State state;

        private TerminationException(State state) {
            super(switch (state) {
                case COMPLETED -> "Batch channel is completed";
                case FAILED -> "Batch channel failed";
                case CANCELLED -> "Batch channel was cancelled";
                case OPEN -> "Batch channel is open";
            });
            this.state = state;
        }

        public State state() {
            return state;
        }
    }

    private final RecordSchema schema;
    private final int capacity;
    private final long maxQueuedRetainedWeightBytes;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition readable = lock.newCondition();
    private final Condition writable = lock.newCondition();
    private final ArrayDeque<RecordBatch> queue = new ArrayDeque<>();
    private long queuedRetainedWeightBytes;
    private State state = State.OPEN;

    public BoundedBatchChannel(RecordSchema schema, int capacity, long maxQueuedRetainedWeightBytes) {
        if (schema == null || capacity <= 0 || maxQueuedRetainedWeightBytes <= 0) {
            throw new IllegalArgumentException("Schema and positive channel limits are required");
        }
        this.schema = schema;
        this.capacity = capacity;
        this.maxQueuedRetainedWeightBytes = maxQueuedRetainedWeightBytes;
    }

    public void send(RecordBatch batch, Duration timeout) throws InterruptedException, TimeoutException {
        long timeoutNanos = timeoutNanos(timeout);
        if (batch == null || !schema.equals(batch.schema())) {
            throw new IllegalArgumentException("Batch is missing or has a different channel schema");
        }
        long weight = batch.retainedWeightBytes();
        if (weight > maxQueuedRetainedWeightBytes) {
            // This batch can never fit, even in an empty channel: do not wait.
            throw new IllegalArgumentException("Batch exceeds channel retained weight budget");
        }
        long started = System.nanoTime();
        acquire(timeoutNanos);
        try {
            while (true) {
                if (state != State.OPEN) throw new TerminationException(state);
                // Subtraction avoids overflow even when the configured budget is Long.MAX_VALUE.
                if (queue.size() < capacity && weight <= maxQueuedRetainedWeightBytes - queuedRetainedWeightBytes) {
                    queue.addLast(batch);
                    queuedRetainedWeightBytes += weight;
                    readable.signal();
                    return;
                }
                long remaining = remaining(timeoutNanos, started);
                if (remaining <= 0L) throw timedOut();
                writable.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    public Optional<RecordBatch> receive(Duration timeout) throws InterruptedException, TimeoutException {
        long timeoutNanos = timeoutNanos(timeout);
        long started = System.nanoTime();
        acquire(timeoutNanos);
        try {
            while (true) {
                if (state == State.FAILED || state == State.CANCELLED) {
                    throw new TerminationException(state);
                }
                RecordBatch batch = queue.pollFirst();
                if (batch != null) {
                    queuedRetainedWeightBytes -= batch.retainedWeightBytes();
                    // Producers have different weights: wake all so an eligible one is not stranded.
                    writable.signalAll();
                    return Optional.of(batch);
                }
                if (state == State.COMPLETED) return Optional.empty();
                long remaining = remaining(timeoutNanos, started);
                if (remaining <= 0L) throw timedOut();
                readable.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (state == State.OPEN) {
                state = State.COMPLETED;
                wakeAll();
            }
        } finally {
            lock.unlock();
        }
    }

    public void fail() {
        abort(State.FAILED);
    }

    public void cancel() {
        abort(State.CANCELLED);
    }

    private void abort(State terminal) {
        lock.lock();
        try {
            if (state == State.OPEN || state == State.COMPLETED) {
                state = terminal;
                queue.clear();
                queuedRetainedWeightBytes = 0L;
                wakeAll();
            }
        } finally {
            lock.unlock();
        }
    }

    private void wakeAll() {
        readable.signalAll();
        writable.signalAll();
    }

    private void acquire(long timeoutNanos) throws InterruptedException, TimeoutException {
        if (!lock.tryLock(timeoutNanos, TimeUnit.NANOSECONDS)) throw timedOut();
    }

    private static long timeoutNanos(Duration timeout) {
        if (timeout == null || timeout.isNegative()) {
            throw new IllegalArgumentException("A finite nonnegative timeout is required");
        }
        try {
            return timeout.toNanos();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Timeout exceeds supported nanosecond range");
        }
    }

    private static long remaining(long timeoutNanos, long started) {
        return timeoutNanos - (System.nanoTime() - started);
    }

    private static TimeoutException timedOut() {
        return new TimeoutException("Batch channel wait timed out");
    }

    public RecordSchema schema() {
        return schema;
    }

    public int capacity() {
        return capacity;
    }

    public long maxQueuedRetainedWeightBytes() {
        return maxQueuedRetainedWeightBytes;
    }

    public Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(state, queue.size(), queuedRetainedWeightBytes);
        } finally {
            lock.unlock();
        }
    }
}
