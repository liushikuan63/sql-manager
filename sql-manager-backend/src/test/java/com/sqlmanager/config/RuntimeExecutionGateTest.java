package com.sqlmanager.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeExecutionGateTest {
    private final AtomicLong clock = new AtomicLong();
    private final RuntimeExecutionGate gate = new RuntimeExecutionGate(1000L, clock::get);

    @Test
    void allPhasesWithoutOwnershipNeverOpenGate() {
        completeAll();
        assertFalse(gate.isReady());
        assertThrows(IllegalStateException.class, gate::assertReady);
        assertThrows(IllegalStateException.class, gate::assertOwnershipHeld);
        gate.confirmOwnership();
        assertTrue(gate.isReady());
    }

    @Test
    void ownershipDoesNotReplaceAnyStartupPhase() {
        gate.confirmOwnership();
        gate.assertOwnershipHeld();
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) {
            assertFalse(gate.isReady());
            gate.complete(stage);
            gate.complete(stage);
        }
        assertTrue(gate.isReady());
    }

    @Test
    void expiredProofPermanentlyClosesEvenWithoutAReadinessPoll() {
        completeAll();
        gate.confirmOwnership();
        clock.set(1_000_000_000L);
        assertThrows(IllegalStateException.class, gate::confirmOwnership);
        clock.set(1_000_000_001L);
        assertFalse(gate.isReady());
        assertTrue(gate.getStateDescription().contains("OWNERSHIP_PROOF_EXPIRED"));
    }

    @Test
    void freshProofExtendsValidityButLatePhasesCannotReopenFailure() {
        gate.confirmOwnership();
        clock.set(900_000_000L);
        gate.confirmOwnership();
        clock.set(1_100_000_000L);
        gate.assertOwnershipHeld();
        gate.failClosed("LOCK_LOST");
        completeAll();
        assertFalse(gate.isReady());
        assertThrows(IllegalStateException.class, gate::confirmOwnership);
        gate.failClosed("LATER_ERROR");
        assertTrue(gate.getStateDescription().contains("LOCK_LOST"));
        assertFalse(gate.getStateDescription().contains("LATER_ERROR"));
    }

    @Test
    void timeRegressionFailsClosed() {
        clock.set(42L);
        gate.confirmOwnership();
        clock.set(41L);
        assertThrows(IllegalStateException.class, gate::assertOwnershipHeld);
        completeAll();
        assertFalse(gate.isReady());
    }

    @Test
    void concurrentAndDuplicateFactsCannotUndoPermanentLatch() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        try {
            gate.confirmOwnership();
            for (int i = 0; i < 32; i++) {
                jobs.add(workers.submit(() -> {
                    start.await();
                    completeAll();
                    try { gate.confirmOwnership(); } catch (IllegalStateException expected) { }
                    return null;
                }));
            }
            jobs.add(workers.submit(() -> { start.await(); gate.failClosed("LOCK_LOST"); return null; }));
            start.countDown();
            for (Future<?> job : jobs) { job.get(); }
            completeAll();
            assertFalse(gate.isReady());
            assertThrows(IllegalStateException.class, gate::assertReady);
        } finally {
            workers.shutdownNow();
        }
    }

    private void completeAll() {
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) {
            gate.complete(stage);
        }
    }
}
