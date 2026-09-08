package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Issues short-lived, one-time WebSocket handshake tickets.
 *
 * <p>A browser URL is commonly logged by reverse proxies, so a bearer JWT must
 * never be placed in a WebSocket query parameter. The ticket is opaque, expires
 * quickly, and is atomically consumed during the handshake.
 */
@Component
public class WebSocketTicketService {

    private static final int TICKET_BYTES = 32;
    private static final int DEFAULT_MAX_PENDING_TICKETS = 1024;
    private static final long PURGE_INTERVAL_MILLIS = 10_000L;

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    /** One pending ticket per user avoids reconnect storms retaining unbounded tickets. */
    private final Map<Long, String> ticketByUser = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final int maxPendingTickets;
    private final LongSupplier clock;
    private long nextPurgeAtMillis;

    @Autowired
    public WebSocketTicketService(
            @Value("${app.security.websocket-ticket-ttl-seconds:60}") long ttlSeconds,
            @Value("${app.security.websocket-ticket-max-pending:1024}") int maxPendingTickets) {
        this(ttlSeconds, maxPendingTickets, System::currentTimeMillis);
    }

    WebSocketTicketService(long ttlSeconds) {
        this(ttlSeconds, DEFAULT_MAX_PENDING_TICKETS, System::currentTimeMillis);
    }

    WebSocketTicketService(long ttlSeconds, LongSupplier clock) {
        this(ttlSeconds, DEFAULT_MAX_PENDING_TICKETS, clock);
    }

    WebSocketTicketService(long ttlSeconds, int maxPendingTickets, LongSupplier clock) {
        if (ttlSeconds < 10 || ttlSeconds > 300) {
            throw new IllegalStateException("WEBSOCKET_TICKET_TTL_SECONDS 必须介于 10 和 300 秒之间");
        }
        if (maxPendingTickets < 1 || maxPendingTickets > 100_000) {
            throw new IllegalStateException("WEBSOCKET_TICKET_MAX_PENDING 必须介于 1 和 100000 之间");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为空");
        }
        this.ttlMillis = ttlSeconds * 1000L;
        this.maxPendingTickets = maxPendingTickets;
        this.clock = clock;
    }

    /**
     * Issues at most one pending ticket per user and bounds total retained tickets.
     * Synchronization covers both indexes so replacement and consumption cannot
     * leave an orphan ticket under concurrent reconnects.
     */
    public synchronized String issue(Long userId, String username, String role) {
        return issue(userId, username, role, Long.MAX_VALUE);
    }

    /**
     * Issues a ticket whose resulting WebSocket session cannot outlive the
     * authenticated JWT that requested it. The ticket's own short expiry still
     * controls only the interval before the handshake.
     */
    public synchronized String issue(Long userId, String username, String role, long sessionExpiresAtMillis) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("用户标识无效，不能签发握手票据");
        }
        long now = clock.getAsLong();
        if (sessionExpiresAtMillis <= now) {
            throw new IllegalArgumentException("登录凭据已过期，不能签发握手票据");
        }
        purgeExpiredIfDue(now);
        String previous = ticketByUser.remove(userId);
        if (previous != null) {
            tickets.remove(previous);
        }
        if (tickets.size() >= maxPendingTickets) {
            // A forced pass prevents a stale expired entry from consuming the last
            // slot while still avoiding an O(n) scan for every normal issuance.
            purgeExpired(now);
            if (tickets.size() >= maxPendingTickets) {
                throw new TicketCapacityExceededException();
            }
        }
        byte[] bytes = new byte[TICKET_BYTES];
        secureRandom.nextBytes(bytes);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(value, new Ticket(userId, username, role, now + ttlMillis, sessionExpiresAtMillis));
        ticketByUser.put(userId, value);
        return value;
    }

    /** Atomically consumes a non-expired ticket, preventing URL-log replay. */
    public synchronized Ticket consume(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        Ticket ticket = tickets.remove(value);
        if (ticket == null) {
            return null;
        }
        ticketByUser.remove(ticket.userId, value);
        if (ticket.expiresAtMillis <= clock.getAsLong()) {
            return null;
        }
        return ticket;
    }

    int pendingCount() {
        return tickets.size();
    }

    private void purgeExpiredIfDue(long now) {
        if (now >= nextPurgeAtMillis) {
            purgeExpired(now);
        }
    }

    private void purgeExpired(long now) {
        for (Map.Entry<String, Ticket> entry : tickets.entrySet()) {
            Ticket ticket = entry.getValue();
            if (ticket.expiresAtMillis <= now && tickets.remove(entry.getKey(), ticket)) {
                ticketByUser.remove(ticket.userId, entry.getKey());
            }
        }
        nextPurgeAtMillis = now + PURGE_INTERVAL_MILLIS;
    }

    /** Raised when authenticated callers exhaust the bounded pending-ticket pool. */
    public static final class TicketCapacityExceededException extends RuntimeException {
        private TicketCapacityExceededException() {
            super("当前 WebSocket 握手请求过多，请稍后重试");
        }
    }

    public static final class Ticket {
        private final Long userId;
        private final String username;
        private final String role;
        private final long expiresAtMillis;
        private final long sessionExpiresAtMillis;

        private Ticket(Long userId, String username, String role, long expiresAtMillis,
                       long sessionExpiresAtMillis) {
            this.userId = userId;
            this.username = username;
            this.role = role;
            this.expiresAtMillis = expiresAtMillis;
            this.sessionExpiresAtMillis = sessionExpiresAtMillis;
        }

        public Long getUserId() {
            return userId;
        }

        public String getUsername() {
            return username;
        }

        public String getRole() {
            return role;
        }

        public long getSessionExpiresAtMillis() {
            return sessionExpiresAtMillis;
        }
    }
}
