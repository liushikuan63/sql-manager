package com.sqlmanager.etl.connector.http;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Retry-After is one raw field value. Its date comma is never treated as a list separator. */
final class HttpRetryAfter {
    private static final String MONTH = "(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)";
    private static final String DAY = "(Mon|Tue|Wed|Thu|Fri|Sat|Sun)";
    private static final String TIME = "([0-9]{2}):([0-9]{2}):([0-9]{2})";
    private static final Pattern IMF = Pattern.compile(DAY + ", ([0-9]{2}) " + MONTH + " ([0-9]{4}) " + TIME + " GMT");
    private static final Pattern RFC850 = Pattern.compile("(Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday), ([0-9]{2})-" + MONTH + "-([0-9]{2}) " + TIME + " GMT");
    private static final Pattern ASCTIME = Pattern.compile(DAY + " " + MONTH + " ([0-9]{2}| [0-9]) " + TIME + " ([0-9]{4})");
    private static final List<String> MONTHS = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec");
    private static final List<String> DAYS = List.of("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun");

    private HttpRetryAfter() { }

    static long delayNanos(List<String> values, Instant receivedAt) throws IOException {
        if (values.isEmpty()) return 0;
        if (values.size() != 1 || values.getFirst() == null || values.getFirst().length() > 8192) throw invalid();
        String raw = values.getFirst();
        int begin = 0;
        int end = raw.length();
        while (begin < end && ows(raw.charAt(begin))) begin++;
        while (end > begin && ows(raw.charAt(end - 1))) end--;
        String value = raw.substring(begin, end);
        if (value.matches("[0-9]+")) return secondsNanos(value);
        try {
            Instant retryAt = date(value, receivedAt);
            if (!retryAt.isAfter(receivedAt)) return 0;
            try { return Duration.between(receivedAt, retryAt).toNanos(); }
            catch (ArithmeticException excessiveWait) { return Long.MAX_VALUE; }
        } catch (DateTimeException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static Instant date(String value, Instant receivedAt) throws IOException {
        Matcher match = IMF.matcher(value);
        boolean reduced = false;
        if (!match.matches()) {
            match = RFC850.matcher(value);
            reduced = match.matches();
        }
        String weekday;
        int day;
        int month;
        int year;
        int hour;
        int minute;
        int second;
        if (match.matches()) {
            weekday = match.group(1).substring(0, 3);
            day = Integer.parseInt(match.group(2));
            month = MONTHS.indexOf(match.group(3)) + 1;
            year = Integer.parseInt(match.group(4));
            hour = Integer.parseInt(match.group(5));
            minute = Integer.parseInt(match.group(6));
            second = Integer.parseInt(match.group(7));
            if (reduced) {
                int currentYear = receivedAt.atZone(ZoneOffset.UTC).getYear();
                year += currentYear / 100 * 100;
                if (year < currentYear) year += 100;
            }
        } else {
            match = ASCTIME.matcher(value);
            if (!match.matches()) throw invalid();
            weekday = match.group(1);
            month = MONTHS.indexOf(match.group(2)) + 1;
            day = Integer.parseInt(match.group(3).trim());
            hour = Integer.parseInt(match.group(4));
            minute = Integer.parseInt(match.group(5));
            second = Integer.parseInt(match.group(6));
            year = Integer.parseInt(match.group(7));
        }
        if (year < 1 || second > 60 || second == 60 && (hour != 23 || minute != 59)) throw invalid();
        // Resolve the RFC850 century before strict day validation. February 29
        // can be valid in the chosen century even when its provisional year is not.
        LocalDate date = LocalDate.of(year, month, 1).plusDays(day - 1L);
        Instant result = date.atTime(hour, minute, Math.min(second, 59)).toInstant(ZoneOffset.UTC);
        if (second == 60) result = result.plusSeconds(1);
        if (reduced && result.isAfter(receivedAt.atZone(ZoneOffset.UTC).plusYears(50).toInstant())) {
            year -= 100;
        }
        if (year < 1) throw invalid();
        date = LocalDate.of(year, month, day);
        result = date.atTime(hour, minute, Math.min(second, 59)).toInstant(ZoneOffset.UTC);
        if (second == 60) result = result.plusSeconds(1);
        if (!DAYS.get(date.getDayOfWeek().getValue() - 1).equals(weekday)) throw invalid();
        return result;
    }

    private static long secondsNanos(String digits) {
        long seconds = 0;
        long maximumSeconds = Long.MAX_VALUE / 1_000_000_000L;
        for (int index = 0; index < digits.length(); index++) {
            int digit = digits.charAt(index) - '0';
            if (seconds > (maximumSeconds - digit) / 10) return Long.MAX_VALUE;
            seconds = seconds * 10 + digit;
        }
        return seconds * 1_000_000_000L;
    }

    private static boolean ows(char value) { return value == ' ' || value == '\t'; }
    private static IOException invalid() { return new IOException("HTTP_RETRY_AFTER"); }
}
