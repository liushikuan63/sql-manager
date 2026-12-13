package com.sqlmanager.etl.connector.file;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic effect-boundary checks, not POSIX filesystem publication evidence. */
class TrustedFileOutputCreationTest {
    @Test void failureBeforeCreateHasNoEffectAndRetainsSanitizedError() {
        TrustedFileOutput.CreationFailure failure = new TrustedFileOutput.CreationAttempt().failure();
        assertFalse(failure.cleanupUncertain());
        assertEquals("FILE_OUTPUT_UNSAFE", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test void openThatDidNotReturnCannotBeAssumedEffectFree() {
        TrustedFileOutput.CreationAttempt attempt = new TrustedFileOutput.CreationAttempt();
        attempt.started = true;
        assertTrue(attempt.failure().cleanupUncertain());
    }

    @Test void missingFileIdentityClosesChannelButNeverClaimsRemoval() {
        TrustedFileOutput.CreationAttempt attempt = new TrustedFileOutput.CreationAttempt();
        AtomicBoolean closed = new AtomicBoolean();
        attempt.started = true;
        attempt.opened = () -> closed.set(true);
        assertTrue(attempt.failure().cleanupUncertain());
        assertTrue(closed.get());
        assertNull(attempt.cleanup, "No path-only deletion fallback may be attached without identity");
    }

    @Test void failedCloseDoesNotEscapeOrTurnUnknownIntoRollbackProof() {
        TrustedFileOutput.CreationAttempt attempt = new TrustedFileOutput.CreationAttempt();
        attempt.started = true;
        attempt.opened = () -> { throw new IOException("sensitive local diagnostic"); };
        TrustedFileOutput.CreationFailure failure = attempt.failure();
        assertTrue(failure.cleanupUncertain());
        assertEquals("FILE_OUTPUT_UNSAFE", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test void incompleteIdentityDeletionOrDirectorySyncProofRemainsUnknown() {
        TrustedFileOutput.CreationAttempt attempt = new TrustedFileOutput.CreationAttempt();
        attempt.started = true;
        attempt.cleanup = () -> false;
        assertTrue(attempt.failure().cleanupUncertain());
        attempt.cleanup = () -> { throw new IllegalStateException("cleanup failed"); };
        assertTrue(attempt.failure().cleanupUncertain());
    }

    @Test void onlyCompleteProtectedDiscardProofClearsUncertainty() {
        TrustedFileOutput.CreationAttempt attempt = new TrustedFileOutput.CreationAttempt();
        AtomicBoolean cleaned = new AtomicBoolean();
        attempt.started = true;
        attempt.cleanup = () -> { cleaned.set(true); return true; };
        assertFalse(attempt.failure().cleanupUncertain());
        assertTrue(cleaned.get());
    }

    @Test void invalidInputNeverCrossesCreationBoundary() {
        TrustedFileOutput.CreationFailure failure = assertThrows(TrustedFileOutput.CreationFailure.class,
                () -> TrustedFileOutput.create(Path.of("relative-output"), "a".repeat(64), "b".repeat(64), 100));
        assertFalse(failure.cleanupUncertain());
    }

    @Test void unsupportedPlatformStillFailsClosedBeforeCreate() {
        if ("/".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().containsAll(java.util.Set.of("posix", "unix"))) return;
        Path root = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        TrustedFileOutput.CreationFailure failure = assertThrows(TrustedFileOutput.CreationFailure.class,
                () -> TrustedFileOutput.create(root, "a".repeat(64), "b".repeat(64), 100));
        assertFalse(failure.cleanupUncertain());
    }
}
