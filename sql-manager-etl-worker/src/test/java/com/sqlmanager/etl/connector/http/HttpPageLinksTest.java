package com.sqlmanager.etl.connector.http;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HttpPageLinksTest {
    private static final String ORIGIN = "https://api.example.test/";
    private static final String CURRENT = ORIGIN + "orders?page=1";

    @Test
    void resolvesRelativeAndQueryOnlyNextLinksWithoutChangingOrigin() throws Exception {
        assertEquals(ORIGIN + "orders?page=2", HttpPageLinks.next(
                List.of("<orders?page=2>; rel=\"next\""), CURRENT, ORIGIN));
        assertEquals(ORIGIN + "orders?page=3", HttpPageLinks.next(
                List.of("<?page=3>; rel=next"), CURRENT, ORIGIN));
        assertEquals(ORIGIN + "next?page=2", HttpPageLinks.next(
                List.of("</next?page=2>; rel=\"next prev\"; title=\"a,b\""), CURRENT, ORIGIN));
    }

    @Test
    void ignoresNonNextLinksAndAllowsNoLinkHeader() throws Exception {
        assertNull(HttpPageLinks.next(List.of(), CURRENT, ORIGIN));
        assertNull(HttpPageLinks.next(List.of("<https://api.example.test/orders?page=1>; rel=\"prev\""), CURRENT, ORIGIN));
        assertNull(HttpPageLinks.next(List.of("<https://api.example.test/orders?page=2>; rel=\"last\""), CURRENT, ORIGIN));
    }

    @Test
    void rejectsCrossOriginDuplicateNextAnchorAndMalformedHeaders() {
        assertInvalid(List.of("<https://other.example.test/orders?page=2>; rel=next"));
        assertInvalid(List.of(
                "<orders?page=2>; rel=next, <orders?page=3>; rel=next"));
        assertInvalid(List.of("<orders?page=2>; rel=next; anchor=\"x\""));
        assertInvalid(List.of("orders?page=2; rel=next"));
        assertInvalid(List.of("<orders?page=2>; rel=\"next"));
    }

    @Test
    void rejectsCredentialLikeQueryKeysWithoutExposingRawLink() {
        IOException failure = assertThrows(IOException.class, () -> HttpPageLinks.next(
                List.of("<orders?page=2&api_key=sample>; rel=next"), CURRENT, ORIGIN));
        assertEquals("HTTP_PAGE_LINK", failure.getMessage());
        assertFalse(failure.toString().contains("api.example.test"));
        assertFalse(failure.toString().contains("api_key"));
    }

    private static void assertInvalid(List<String> headers) {
        IOException failure = assertThrows(IOException.class, () -> HttpPageLinks.next(headers, CURRENT, ORIGIN));
        assertEquals("HTTP_PAGE_LINK", failure.getMessage());
        assertFalse(failure.toString().contains("api.example.test"));
        assertFalse(failure.toString().contains("api_key"));
    }
}
