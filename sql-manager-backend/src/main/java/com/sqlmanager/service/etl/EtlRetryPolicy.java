package com.sqlmanager.service.etl;

import java.util.Locale;
import java.util.Map;

/**
 * P6 configurable ETL run retry policy with fixed or exponential backoff.
 */
public final class EtlRetryPolicy {

    public static final int MAX_ALLOWED_RETRIES = 10;
    public static final long DEFAULT_INITIAL_DELAY_MS = 10_000L;
    public static final long DEFAULT_MAX_DELAY_MS = 300_000L;

    public enum BackoffMode {
        FIXED,
        EXPONENTIAL
    }

    private final int maxRetries;
    private final BackoffMode backoffMode;
    private final long initialDelayMs;
    private final long maxDelayMs;
    private final boolean retryableOnly;

    public EtlRetryPolicy(
            int maxRetries,
            BackoffMode backoffMode,
            long initialDelayMs,
            long maxDelayMs,
            boolean retryableOnly) {
        if (maxRetries < 0 || maxRetries > MAX_ALLOWED_RETRIES) {
            throw new IllegalArgumentException("maxRetries must be between 0 and " + MAX_ALLOWED_RETRIES);
        }
        if (initialDelayMs < 0 || maxDelayMs < initialDelayMs) {
            throw new IllegalArgumentException("initialDelayMs must be >= 0 and <= maxDelayMs");
        }
        this.maxRetries = maxRetries;
        this.backoffMode = backoffMode == null ? BackoffMode.EXPONENTIAL : backoffMode;
        this.initialDelayMs = initialDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.retryableOnly = retryableOnly;
    }

    public static EtlRetryPolicy disabled() {
        return new EtlRetryPolicy(0, BackoffMode.EXPONENTIAL, DEFAULT_INITIAL_DELAY_MS, DEFAULT_MAX_DELAY_MS, true);
    }

    public static EtlRetryPolicy fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return disabled();
        }
        int maxRetries = raw.get("maxRetries") instanceof Number ? ((Number) raw.get("maxRetries")).intValue() : 0;
        String modeStr = raw.get("backoffMode") == null ? "EXPONENTIAL" : String.valueOf(raw.get("backoffMode")).trim().toUpperCase(Locale.ROOT);
        BackoffMode mode;
        try {
            mode = BackoffMode.valueOf(modeStr);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported backoffMode: " + modeStr);
        }
        long initialDelay = raw.get("initialDelayMs") instanceof Number
                ? ((Number) raw.get("initialDelayMs")).longValue()
                : DEFAULT_INITIAL_DELAY_MS;
        long maxDelay = raw.get("maxDelayMs") instanceof Number
                ? ((Number) raw.get("maxDelayMs")).longValue()
                : Math.max(DEFAULT_MAX_DELAY_MS, initialDelay);
        boolean retryableOnly = raw.get("retryableOnly") == null || Boolean.TRUE.equals(raw.get("retryableOnly"));
        return new EtlRetryPolicy(maxRetries, mode, initialDelay, maxDelay, retryableOnly);
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public BackoffMode getBackoffMode() {
        return backoffMode;
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public long getMaxDelayMs() {
        return maxDelayMs;
    }

    public boolean isRetryableOnly() {
        return retryableOnly;
    }

    /**
     * @param completedAttempts number of attempts already completed (>= 1)
     * @param failureRetryable  whether the failure is classified as retryable (network/timeout/5xx)
     */
    public boolean shouldRetry(int completedAttempts, boolean failureRetryable) {
        if (completedAttempts <= 0 || completedAttempts > maxRetries) {
            return false;
        }
        return !retryableOnly || failureRetryable;
    }

    /**
     * Computes delay in milliseconds before the given retry index (1-based: 1 = first retry).
     */
    public long computeDelayMs(int retryAttempt) {
        if (retryAttempt <= 0) {
            return 0L;
        }
        if (backoffMode == BackoffMode.FIXED) {
            return Math.min(initialDelayMs, maxDelayMs);
        }
        int shift = Math.min(retryAttempt - 1, 20);
        long delay = initialDelayMs * (1L << shift);
        if (delay < 0 || delay > maxDelayMs) {
            return maxDelayMs;
        }
        return delay;
    }
}
