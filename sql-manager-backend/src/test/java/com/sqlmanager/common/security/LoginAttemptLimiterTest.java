package com.sqlmanager.common.security;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginAttemptLimiterTest {

    @Test
    void limitsBothIpAndNormalizedAccountIndependently() {
        AtomicLong clock = new AtomicLong(1_000L);
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(2, 60_000L, 10, clock::get);

        assertTrue(limiter.tryAcquire("192.0.2.1", "alice"));
        assertTrue(limiter.tryAcquire("192.0.2.1", "bob"));
        assertFalse(limiter.tryAcquire("192.0.2.1", "charlie"));

        assertTrue(limiter.tryAcquire("192.0.2.2", "Admin"));
        assertTrue(limiter.tryAcquire("192.0.2.3", "admin"));
        assertFalse(limiter.tryAcquire("192.0.2.4", "ADMIN"));
    }

    @Test
    void resetsAtWindowBoundaryAndRetainsOnlyBoundedKeys() {
        AtomicLong clock = new AtomicLong(1_000L);
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(1, 60_000L, 2, clock::get);

        assertTrue(limiter.tryAcquire("192.0.2.1", "alice"));
        assertFalse(limiter.tryAcquire("192.0.2.1", "alice"));
        clock.addAndGet(60_000L);
        assertTrue(limiter.tryAcquire("192.0.2.1", "alice"));

        assertTrue(limiter.tryAcquire("192.0.2.2", "bob"));
        assertTrue(limiter.tryAcquire("192.0.2.3", "charlie"));
        assertEquals(2, limiter.trackedIpCount());
        assertEquals(2, limiter.trackedAccountCount());
    }
}
