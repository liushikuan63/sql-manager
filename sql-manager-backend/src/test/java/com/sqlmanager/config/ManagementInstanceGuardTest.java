package com.sqlmanager.config;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagementInstanceGuardTest {
    private final AtomicLong clock = new AtomicLong();
    private final RuntimeExecutionGate gate = new RuntimeExecutionGate(5000L, clock::get);
    private final ManagementLockSession session = mock(ManagementLockSession.class);

    @Test
    void refusedSecondInstanceDoesNotClaimOrInitializeAnything() throws Exception {
        when(session.acquire()).thenReturn(false);
        try (ManagementInstanceGuard guard = guard()) {
            assertThrows(IllegalStateException.class, guard::start);
            verify(session, never()).claimOwner();
            verify(session, never()).proveHeld();
            assertFalse(gate.isReady());
        }
    }

    @Test
    void proofIsNotAReentrantAcquireAndLossNeverReconnects() throws Exception {
        when(session.acquire()).thenReturn(true);
        when(session.proveHeld()).thenReturn(true, true, false);
        ManagementInstanceGuard.SessionFactory factory = mock(ManagementInstanceGuard.SessionFactory.class);
        when(factory.open()).thenReturn(session);
        try (ManagementInstanceGuard guard = new ManagementInstanceGuard(gate, factory, 100000L)) {
            guard.start();
            completeAll();
            assertTrue(gate.isReady());
            guard.proveNow();
            assertFalse(gate.isReady());
            assertThrows(IllegalStateException.class, guard::start);
            verify(factory, times(1)).open();
            verify(session, times(1)).acquire();
            verify(session, times(1)).claimOwner();
        }
    }

    @Test
    void proofExceptionAndDelayedPhasesStayClosed() throws Exception {
        when(session.acquire()).thenReturn(true);
        when(session.proveHeld()).thenReturn(true, true).thenThrow(new SQLException("private-url"));
        try (ManagementInstanceGuard guard = guard()) {
            guard.start();
            guard.proveNow();
            completeAll();
            assertFalse(gate.isReady());
            assertFalse(gate.getStateDescription().contains("private-url"));
        }
    }

    @Test
    void uncleanOwnerOrUnknownClaimCommitStopsBeforeFacts() throws Exception {
        when(session.acquire()).thenReturn(true);
        when(session.proveHeld()).thenReturn(true);
        doThrow(new SQLException("unclean or unknown commit")).when(session).claimOwner();
        try (ManagementInstanceGuard guard = guard()) {
            assertThrows(IllegalStateException.class, guard::start);
            completeAll();
            assertFalse(gate.isReady());
            verify(session).close();
        }
    }

    @Test
    void expiredProofCannotBeRenewedByLateSuccessfulHeartbeat() throws Exception {
        when(session.acquire()).thenReturn(true);
        when(session.proveHeld()).thenReturn(true);
        try (ManagementInstanceGuard guard = guard()) {
            guard.start();
            completeAll();
            clock.set(5_000_000_000L);
            guard.proveNow();
            assertFalse(gate.isReady());
        }
    }

    @Test
    void shutdownNeverWritesACleanOwner() throws Exception {
        when(session.acquire()).thenReturn(true);
        when(session.proveHeld()).thenReturn(true);
        ManagementInstanceGuard guard = guard();
        guard.start();
        guard.close();
        assertFalse(gate.isReady());
        verify(session, times(1)).claimOwner();
        verify(session, times(1)).close();
        verifyNoMoreInteractions(ignoreStubs(session));
    }

    private ManagementInstanceGuard guard() {
        return new ManagementInstanceGuard(gate, () -> session, 100000L);
    }

    private void completeAll() {
        for (RuntimeExecutionGate.Stage stage : RuntimeExecutionGate.Stage.values()) { gate.complete(stage); }
    }
}
