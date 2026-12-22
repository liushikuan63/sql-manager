package com.sqlmanager.service.ecosystem;

import com.sqlmanager.config.RuntimeExecutionGate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/** Runs once under the management owner lock, before task recovery opens the request gate. */
@Component
public class ReplayStartupRecovery {
    private final RuntimeExecutionGate gate;
    private final EtlReplayReceiptStore receipts;
    private final EcosystemService ecosystem;
    private final AtomicBoolean started = new AtomicBoolean();

    public ReplayStartupRecovery(RuntimeExecutionGate gate, EtlReplayReceiptStore receipts, EcosystemService ecosystem) {
        this.gate = gate;
        this.receipts = receipts;
        this.ecosystem = ecosystem;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(5)
    public void recover() {
        if (!started.compareAndSet(false, true)) return;
        try {
            receipts.recoverInterrupted(gate, ecosystem::jdbcTarget);
        } catch (RuntimeException failure) {
            gate.failClosed("REPLAY_RECOVERY_FAILED");
            throw new IllegalStateException("REPLAY_RECOVERY_FAILED", failure);
        }
    }
}
