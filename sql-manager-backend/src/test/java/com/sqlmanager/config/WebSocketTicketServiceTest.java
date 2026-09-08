package com.sqlmanager.config;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WebSocketTicketServiceTest {

    @Test
    void ticketIsOpaqueAndCanOnlyBeConsumedOnce() {
        WebSocketTicketService service = new WebSocketTicketService(60);
        String first = service.issue(7L, "operator", "DBA");
        String second = service.issue(7L, "operator", "DBA");

        assertNotEquals(first, second);
        // 同一用户的新票据会主动废弃旧票据，避免重复重连保留无界待消费票据。
        assertNull(service.consume(first));
        WebSocketTicketService.Ticket consumed = service.consume(second);
        assertEquals(Long.valueOf(7L), consumed.getUserId());
        assertEquals("operator", consumed.getUsername());
        assertEquals("DBA", consumed.getRole());
        assertNull(service.consume(first));
    }

    @Test
    void ticketExpiresAtItsExactExpiryTime() {
        AtomicLong clock = new AtomicLong(1000L);
        WebSocketTicketService service = new WebSocketTicketService(10, clock::get);
        String ticket = service.issue(7L, "operator", "DBA");

        clock.addAndGet(10_000L);

        assertNull(service.consume(ticket));
    }

    @Test
    void carriesJwtExpiryIntoTheConsumedTicket() {
        AtomicLong clock = new AtomicLong(1000L);
        WebSocketTicketService service = new WebSocketTicketService(10, clock::get);
        String value = service.issue(7L, "operator", "DBA", 9_999L);

        WebSocketTicketService.Ticket ticket = service.consume(value);

        assertEquals(9_999L, ticket.getSessionExpiresAtMillis());
    }

    @Test
    void boundsPendingTicketsAndReclaimsExpiredEntriesBeforeRejecting() {
        AtomicLong clock = new AtomicLong(1000L);
        WebSocketTicketService service = new WebSocketTicketService(10, 2, clock::get);
        service.issue(1L, "one", "DBA");
        service.issue(2L, "two", "DBA");

        assertThrows(WebSocketTicketService.TicketCapacityExceededException.class,
                () -> service.issue(3L, "three", "DBA"));
        assertEquals(2, service.pendingCount());

        clock.addAndGet(10_000L);
        service.issue(3L, "three", "DBA");
        assertEquals(1, service.pendingCount());
    }
}
