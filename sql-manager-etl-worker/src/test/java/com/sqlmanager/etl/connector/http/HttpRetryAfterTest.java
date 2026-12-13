package com.sqlmanager.etl.connector.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HttpRetryAfterTest {
    private static final Instant RECEIVED = Instant.parse("1994-11-06T08:49:36Z");

    @Test void absentHeaderAndZeroDelayDoNotAddServerWait() throws Exception {
        assertEquals(0, HttpRetryAfter.delayNanos(List.of(), RECEIVED));
        for (String value : List.of("0", "000", " \t0\t ")) {
            assertEquals(0, delay(value, RECEIVED));
        }
    }

    @Test void integerSecondsPreserveLeadingZerosAndSaturateWithoutOverflow() throws Exception {
        assertEquals(TimeUnit.SECONDS.toNanos(120), delay("00120", RECEIVED));
        assertEquals(9_223_372_036_000_000_000L, delay("9223372036", RECEIVED));
        assertEquals(Long.MAX_VALUE, delay("9223372037", RECEIVED));
        assertEquals(Long.MAX_VALUE, delay("9".repeat(8192), RECEIVED));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Sun, 06 Nov 1994 08:49:37 GMT",
            "Sunday, 06-Nov-94 08:49:37 GMT",
            "Sun Nov  6 08:49:37 1994",
            "\t Sun, 06 Nov 1994 08:49:37 GMT \t"
    })
    void acceptsAllThreeHttpDateFormatsAndOnlyTrimsOuterOws(String header) throws Exception {
        assertEquals(TimeUnit.SECONDS.toNanos(1), delay(header, RECEIVED));
    }

    @Test void pastDatesAndFractionalReceiveTimeUseAnAbsoluteInstant() throws Exception {
        assertEquals(0, delay("Sun, 06 Nov 1994 08:49:36 GMT", RECEIVED));
        assertEquals(0, delay("Sun, 06 Nov 1994 08:49:35 GMT", RECEIVED));
        assertEquals(750_000_000L, delay("Sun, 06 Nov 1994 08:49:37 GMT", RECEIVED.plusMillis(250)));
        assertEquals(Long.MAX_VALUE, delay("Fri, 31 Dec 9999 23:59:59 GMT", RECEIVED));
    }

    @Test void rfc850UsesTheReceiveYearAndExactFiftyYearBoundary() throws Exception {
        Instant received = Instant.parse("2026-11-06T08:49:37Z");
        String fiftyYears = "Friday, 06-Nov-76 08:49:37 GMT";
        assertEquals(Duration.between(received, Instant.parse("2076-11-06T08:49:37Z")).toNanos(), delay(fiftyYears, received));
        assertEquals(0, delay("Saturday, 06-Nov-76 08:49:38 GMT", received));
        assertEquals(TimeUnit.SECONDS.toNanos(1), delay("Tuesday, 01-Jan-30 00:00:00 GMT", Instant.parse("2029-12-31T23:59:59Z")));
    }

    @Test void rfc850ResolvesLeapDayBeforeValidatingTheChosenCentury() throws Exception {
        assertEquals(0, delay("Tuesday, 29-Feb-00 00:00:00 GMT", Instant.parse("2049-01-01T00:00:00Z")));
        assertInvalid("Monday, 29-Feb-00 00:00:00 GMT", Instant.parse("2070-01-01T00:00:00Z"));
        assertInvalid("Wednesday, 29-Feb-00 00:00:00 GMT", Instant.parse("1949-01-01T00:00:00Z"));
    }

    @Test void recognizesEndOfDayLeapSecondAndValidatesItsOriginalWeekday() throws Exception {
        Instant before = Instant.parse("2016-12-31T23:59:59Z");
        assertEquals(TimeUnit.SECONDS.toNanos(1), delay("Sat, 31 Dec 2016 23:59:60 GMT", before));
        assertInvalid("Sun, 31 Dec 2016 23:59:60 GMT", before);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", " ", "\t", "+1", "-1", "1.0", "1e3", "١", "１", "1 2", "0, 0", "1,2",
            "\n1", "1\r", "1\u000b", "\u00a01", "Sun, 06 Nov 1994 08:49:37 GMT, 1",
            "Sun, 06 Nov 1994 08:49:37 GMT, Sun, 06 Nov 1994 08:49:37 GMT",
            "sun, 06 Nov 1994 08:49:37 GMT", "Sun, 06 nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 08:49:37 gmt", "Sun, 6 Nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 8:49:37 GMT", "Sun, 06 Nov 1994 08:49:37 UTC",
            "Sun, 06 Nov 1994  08:49:37 GMT", "Mon, 06 Nov 1994 08:49:37 GMT",
            "Mon, 29 Feb 2100 00:00:00 GMT", "Sun, 31 Nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 24:00:00 GMT", "Sun, 06 Nov 1994 08:60:00 GMT",
            "Sun, 06 Nov 1994 08:49:60 GMT", "Sun, 06 Nov 1994 23:59:61 GMT",
            "Sunday, 06-Nov-1994 08:49:37 GMT", "Sun Nov 6 08:49:37 1994",
            "Sun Nov   6 08:49:37 1994", "Sun Nov  6 08:49:37 0000"
    })
    void rejectsMalformedValuesWithoutExposingTheHeader(String value) {
        assertInvalid(value, RECEIVED);
    }

    @Test void rejectsDuplicateNullAndOverlongRawFields() {
        assertEquals("HTTP_RETRY_AFTER", assertThrows(IOException.class,
                () -> HttpRetryAfter.delayNanos(List.of("1", "1"), RECEIVED)).getMessage());
        assertEquals("HTTP_RETRY_AFTER", assertThrows(IOException.class,
                () -> HttpRetryAfter.delayNanos(Arrays.asList((String) null), RECEIVED)).getMessage());
        assertInvalid("0".repeat(8193), RECEIVED);
    }

    private static long delay(String value, Instant received) throws IOException {
        return HttpRetryAfter.delayNanos(List.of(value), received);
    }

    private static void assertInvalid(String value, Instant received) {
        IOException failure = assertThrows(IOException.class, () -> delay(value, received));
        assertEquals("HTTP_RETRY_AFTER", failure.getMessage());
        assertNull(failure.getCause());
    }
}
