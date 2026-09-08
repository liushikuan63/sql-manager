package com.sqlmanager.common.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * A bounded fixed-window login limiter. Each login consumes one slot in both
 * its source-IP bucket and its normalized-account bucket, which prevents a
 * single IP from spraying accounts and a single account from being sprayed by
 * many IPs.
 */
@Component
public class LoginAttemptLimiter {

    private static final int MAX_ALLOWED_ATTEMPTS = 100;
    private static final int MAX_TRACKED_KEYS = 100_000;
    private static final long MAX_WINDOW_MILLIS = 3_600_000L;

    private final int maxAttempts;
    private final long windowMillis;
    private final int maxTrackedKeys;
    private final LongSupplier clock;
    private final LinkedHashMap<String, AttemptWindow> attemptsByIp = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<String, AttemptWindow> attemptsByAccount = new LinkedHashMap<>(16, 0.75f, true);

    private long nextPurgeAtMillis;

    @Autowired
    public LoginAttemptLimiter(
            @Value("${app.security.login-rate-limit-max-attempts:10}") int maxAttempts,
            @Value("${app.security.login-rate-limit-window-seconds:60}") long windowSeconds,
            @Value("${app.security.login-rate-limit-max-keys:10000}") int maxTrackedKeys) {
        this(maxAttempts, secondsToMillis(windowSeconds), maxTrackedKeys, System::currentTimeMillis);
    }

    LoginAttemptLimiter(int maxAttempts, long windowMillis, int maxTrackedKeys, LongSupplier clock) {
        if (maxAttempts < 1 || maxAttempts > MAX_ALLOWED_ATTEMPTS) {
            throw new IllegalStateException("LOGIN_RATE_LIMIT_MAX_ATTEMPTS 必须介于 1 和 100 之间");
        }
        if (windowMillis < 1000L || windowMillis > MAX_WINDOW_MILLIS) {
            throw new IllegalStateException("LOGIN_RATE_LIMIT_WINDOW_SECONDS 必须介于 1 和 3600 秒之间");
        }
        if (maxTrackedKeys < 1 || maxTrackedKeys > MAX_TRACKED_KEYS) {
            throw new IllegalStateException("LOGIN_RATE_LIMIT_MAX_KEYS 必须介于 1 和 100000 之间");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为空");
        }
        this.maxAttempts = maxAttempts;
        this.windowMillis = windowMillis;
        this.maxTrackedKeys = maxTrackedKeys;
        this.clock = clock;
    }

    /** Returns false once either the source IP or account reaches its limit. */
    public synchronized boolean tryAcquire(String remoteAddress, String username) {
        long now = clock.getAsLong();
        purgeExpiredIfDue(now);

        String ipKey = normalizeIp(remoteAddress);
        String accountKey = normalizeAccount(username);
        if (isExhausted(attemptsByIp, ipKey, now) || isExhausted(attemptsByAccount, accountKey, now)) {
            return false;
        }

        increment(attemptsByIp, ipKey, now);
        increment(attemptsByAccount, accountKey, now);
        return true;
    }

    synchronized int trackedIpCount() {
        return attemptsByIp.size();
    }

    synchronized int trackedAccountCount() {
        return attemptsByAccount.size();
    }

    private static long secondsToMillis(long seconds) {
        if (seconds < 1 || seconds > 3600) {
            throw new IllegalStateException("LOGIN_RATE_LIMIT_WINDOW_SECONDS 必须介于 1 和 3600 秒之间");
        }
        return seconds * 1000L;
    }

    private boolean isExhausted(Map<String, AttemptWindow> attempts, String key, long now) {
        AttemptWindow window = attempts.get(key);
        return window != null && !window.isExpired(now, windowMillis) && window.attempts >= maxAttempts;
    }

    private void increment(LinkedHashMap<String, AttemptWindow> attempts, String key, long now) {
        AttemptWindow window = attempts.get(key);
        if (window == null || window.isExpired(now, windowMillis)) {
            ensureCapacity(attempts, now);
            attempts.put(key, new AttemptWindow(now));
        } else {
            window.attempts++;
        }
    }

    private void ensureCapacity(LinkedHashMap<String, AttemptWindow> attempts, long now) {
        if (attempts.size() < maxTrackedKeys) {
            return;
        }
        purgeExpired(attempts, now);
        if (attempts.size() >= maxTrackedKeys) {
            Iterator<String> keys = attempts.keySet().iterator();
            if (keys.hasNext()) {
                keys.next();
                keys.remove();
            }
        }
    }

    private void purgeExpiredIfDue(long now) {
        if (now >= nextPurgeAtMillis) {
            purgeExpired(attemptsByIp, now);
            purgeExpired(attemptsByAccount, now);
            nextPurgeAtMillis = now + windowMillis;
        }
    }

    private void purgeExpired(Map<String, AttemptWindow> attempts, long now) {
        Iterator<Map.Entry<String, AttemptWindow>> entries = attempts.entrySet().iterator();
        while (entries.hasNext()) {
            if (entries.next().getValue().isExpired(now, windowMillis)) {
                entries.remove();
            }
        }
    }

    private static String normalizeIp(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.trim().isEmpty()) {
            return "unknown";
        }
        return remoteAddress.trim();
    }

    private static String normalizeAccount(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    private static final class AttemptWindow {
        private final long startedAtMillis;
        private int attempts = 1;

        private AttemptWindow(long startedAtMillis) {
            this.startedAtMillis = startedAtMillis;
        }

        private boolean isExpired(long now, long windowMillis) {
            return now >= startedAtMillis && now - startedAtMillis >= windowMillis;
        }
    }
}
