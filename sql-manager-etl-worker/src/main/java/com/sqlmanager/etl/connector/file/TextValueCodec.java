package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.ValueType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.Base64;

public final class TextValueCodec {
    static final int MAX_NUMERIC_CHARS = 4096;
    private static final int MAX_TEMPORAL_CHARS = 64;

    private TextValueCodec() {
    }

    public static Object parse(FieldDefinition field, String text) {
        try {
            if (field == null) throw invalid();
            if (text == null) {
                validate(field, null);
                return null;
            }
            Object value = switch (field.type()) {
                case STRING -> checkedString(text);
                case INT64 -> integer(text);
                case DECIMAL -> decimal(text);
                case BOOLEAN -> {
                    if (!text.equals("true") && !text.equals("false")) throw invalid();
                    yield Boolean.valueOf(text);
                }
                case BINARY -> {
                    byte[] bytes = Base64.getDecoder().decode(text);
                    if (!Base64.getEncoder().encodeToString(bytes).equals(text)) throw invalid();
                    yield bytes;
                }
                case DATE -> LocalDate.parse(temporal(text), DateTimeFormatter.ISO_LOCAL_DATE);
                case TIME -> LocalTime.parse(temporal(text), DateTimeFormatter.ISO_LOCAL_TIME);
                case LOCAL_DATETIME -> LocalDateTime.parse(temporal(text), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                case INSTANT -> instant(temporal(text));
            };
            validate(field, value);
            return value;
        } catch (RuntimeException ignored) {
            throw invalid();
        }
    }

    public static String format(FieldDefinition field, Object value) {
        try {
            if (field == null) throw invalid();
            validate(field, value);
            if (value == null) return null;
            return switch (field.type()) {
                case STRING -> checkedString((String) value);
                case INT64, BOOLEAN -> value.toString();
                case DECIMAL -> {
                    // Scientific notation preserves scale without materializing powers of ten.
                    String text = ((BigDecimal) value).toString();
                    if (text.length() > MAX_NUMERIC_CHARS) throw invalid();
                    yield text;
                }
                case BINARY -> Base64.getEncoder().encodeToString((byte[]) value);
                case DATE -> DateTimeFormatter.ISO_LOCAL_DATE.format((LocalDate) value);
                case TIME -> DateTimeFormatter.ISO_LOCAL_TIME.format((LocalTime) value);
                case LOCAL_DATETIME -> DateTimeFormatter.ISO_LOCAL_DATE_TIME.format((LocalDateTime) value);
                case INSTANT -> DateTimeFormatter.ISO_INSTANT.format((Instant) value);
            };
        } catch (RuntimeException ignored) {
            throw invalid();
        }
    }

    private static Long integer(String text) {
        int length = text.length();
        if (length == 0 || length > 20) throw invalid();
        int start = text.charAt(0) == '-' ? 1 : 0;
        if (start == length || length - start > 1 && text.charAt(start) == '0'
                || start == 1 && text.equals("-0")) throw invalid();
        for (int i = start; i < length; i++) {
            if (!digit(text.charAt(i))) throw invalid();
        }
        return Long.valueOf(text);
    }

    private static BigDecimal decimal(String text) {
        int length = text.length();
        if (length == 0 || length > MAX_NUMERIC_CHARS) throw invalid();
        int index = 0;
        boolean negative = text.charAt(0) == '-';
        if (negative || text.charAt(0) == '+') index++;
        StringBuilder digits = new StringBuilder(length);
        int fraction = 0;
        boolean point = false;
        while (index < length) {
            char c = text.charAt(index);
            if (digit(c)) {
                digits.append(c);
                if (point) fraction++;
                index++;
            } else if (c == '.' && !point) {
                point = true;
                index++;
            } else {
                break;
            }
        }
        if (digits.isEmpty()) throw invalid();
        long exponent = 0;
        if (index < length) {
            char marker = text.charAt(index++);
            if (marker != 'e' && marker != 'E') throw invalid();
            boolean minus = index < length && text.charAt(index) == '-';
            if (index < length && (minus || text.charAt(index) == '+')) index++;
            int start = index;
            long ceiling = (long) Integer.MAX_VALUE + MAX_NUMERIC_CHARS + 1;
            while (index < length) {
                char c = text.charAt(index++);
                if (!digit(c) || exponent > (ceiling - (c - '0')) / 10) throw invalid();
                exponent = exponent * 10 + c - '0';
            }
            if (index == start) throw invalid();
            if (minus) exponent = -exponent;
        }
        long scale = (long) fraction - exponent;
        if (scale < Integer.MIN_VALUE || scale > Integer.MAX_VALUE) throw invalid();
        BigInteger unscaled = new BigInteger(digits.toString());
        if (negative) unscaled = unscaled.negate();
        // BigDecimal(String) rejects some exponents even when their final scale fits int.
        return new BigDecimal(unscaled, (int) scale);
    }

    private static Instant instant(String text) {
        TemporalAccessor parsed = DateTimeFormatter.ISO_INSTANT.parse(text);
        int time = text.indexOf('T');
        if (time < 0 || text.startsWith("24:", time + 1)
                || Boolean.TRUE.equals(parsed.query(DateTimeFormatter.parsedLeapSecond()))) throw invalid();
        return Instant.from(parsed);
    }

    private static String temporal(String text) {
        if (text.isEmpty() || text.length() > MAX_TEMPORAL_CHARS) throw invalid();
        return text;
    }

    private static String checkedString(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid();
            } else if (Character.isLowSurrogate(c)) {
                throw invalid();
            }
        }
        return text;
    }

    private static void validate(FieldDefinition field, Object value) {
        if (value == null) {
            if (!field.nullable()) throw invalid();
            return;
        }
        if (value.getClass() != field.type().javaType()) throw invalid();
        if (field.type() == ValueType.DECIMAL) {
            BigDecimal decimal = (BigDecimal) value;
            long integerDigits = decimal.signum() == 0 ? 0
                    : Math.max(0L, (long) decimal.precision() - decimal.scale());
            if (decimal.scale() > field.scale() || integerDigits > field.precision() - field.scale()) {
                throw invalid();
            }
        }
    }

    private static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("VALUE_INVALID");
    }
}
