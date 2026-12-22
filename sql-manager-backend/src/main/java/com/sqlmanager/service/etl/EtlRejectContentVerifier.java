package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Checks the exact bytes being hashed, without reopening a pathname or retaining the whole file.
 * Schema/attribution come exclusively from the owning frozen plan. This does not re-run ASSERT,
 * prove source EOF, grant publication permission, commit a result, or authorize a download.
 */
final class EtlRejectContentVerifier {
    private static final int NUMERIC_CHARS = 4096;
    private static final JsonFactory JSON = new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonParser.Feature.INCLUDE_SOURCE_IN_LOCATION)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES);
    private final ObjectNode identity;
    private final ArrayNode fields;
    private final Map<String, Integer> indexes = new HashMap<>();
    private final long maxRows, maxBytes;
    private final int maxField, maxEnvelope;

    private EtlRejectContentVerifier(EtlRejectArtifactContract.Plan plan) {
        identity = plan.identity();
        fields = plan.recordFields();
        EtlFileSchema.validateFields(fields);
        if (!EtlJdbcCompiler.hash(EtlGraphContract.canonical(fields).toString())
                .equals(identity.path("recordSchemaHash").textValue())) throw invalid();
        ObjectNode budget = plan.budget();
        maxRows = budget.path("maxRows").longValue();
        maxBytes = budget.path("maxBytes").longValue();
        maxField = budget.path("maxFieldBytes").intValue();
        maxEnvelope = budget.path("maxEnvelopeBytes").intValue();
        for (int i = 0; i < fields.size(); i++) indexes.put(fields.get(i).path("name").textValue(), i);
    }

    static void verify(FileChannel input, EtlRejectArtifactContract.Plan plan, JsonNode candidate) {
        verify(input, plan, candidate, null);
    }

    /** The line buffer includes LF and is reused. Discard the entire index if verify() fails. */
    interface LineIndex { void record(int row, byte[] line, int length); }

    static void verify(FileChannel input, EtlRejectArtifactContract.Plan plan, JsonNode candidate, LineIndex index) {
        try {
            if (input == null || plan == null || input.position() != 0) throw invalid();
            ObjectNode descriptor = EtlRejectArtifactContract.descriptor(candidate, plan);
            new EtlRejectContentVerifier(plan).read(input, descriptor, index);
        } catch (IOException | RuntimeException failure) { throw invalid(); }
    }

    private void read(FileChannel input, ObjectNode descriptor, LineIndex index) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw invalid(); }
        ByteBuffer block = ByteBuffer.allocate(8192);
        // Empty artifacts must not fail field-name budgets that the writer never used.
        byte[] line = new byte[Math.min(1024, maxEnvelope)];
        int length = 0;
        long bytes = 0, rows = 0;
        while (input.read(block) != -1) {
            int count = block.position();
            if (count > descriptor.path("sizeBytes").longValue() - bytes || count > maxBytes - bytes) throw invalid();
            digest.update(block.array(), 0, count);
            bytes += count;
            for (int i = 0; i < count; i++) {
                int value = block.array()[i] & 255;
                if (rows >= maxRows || length >= maxEnvelope || value == '\r') throw invalid();
                if (length == line.length) line = Arrays.copyOf(line, Math.min(maxEnvelope, line.length * 2));
                line[length++] = (byte) value;
                if (value == '\n') {
                    envelope(line, length - 1);
                    if (index != null) index.record((int) rows, line, length);
                    rows++;
                    length = 0;
                }
            }
            block.clear();
        }
        if (length != 0 || rows != descriptor.path("rowCount").longValue()
                || bytes != descriptor.path("sizeBytes").longValue()) throw invalid();
        StringBuilder hash = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hash.append(Character.forDigit((value & 255) >>> 4, 16));
            hash.append(Character.forDigit(value & 15, 16));
        }
        if (!hash.toString().equals(descriptor.path("sha256").textValue())) throw invalid();
    }

    private void envelope(byte[] bytes, int length) throws IOException {
        // Before Jackson allocates a token, bound its decoded string/numeric size, depth and UTF-8.
        new Scanner(bytes, length, maxField).check();
        try (JsonParser parser = JSON.createParser(bytes, 0, length)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw invalid();
            Set<String> seen = new HashSet<>();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) throw invalid();
                String name = parser.currentName();
                if (!seen.add(name)) throw invalid();
                JsonToken token = parser.nextToken();
                switch (name) {
                    case "schemaVersion": integer(parser, token, "1"); break;
                    case "nodeId":
                        if (token != JsonToken.VALUE_STRING || !identity.path("nodeId").textValue().equals(parser.getText())) throw invalid();
                        break;
                    case "ruleIndex": integer(parser, token, "0"); break;
                    case "fieldIndex":
                        if (identity.path("fieldIndex").isNull()) {
                            if (token != JsonToken.VALUE_NULL) throw invalid();
                        } else integer(parser, token, identity.path("fieldIndex").asText());
                        break;
                    case "record": record(parser, token); break;
                    default: throw invalid();
                }
            }
            if (seen.size() != 5 || parser.nextToken() != null) throw invalid();
        }
    }

    private static void integer(JsonParser parser, JsonToken token, String expected) throws IOException {
        if (token != JsonToken.VALUE_NUMBER_INT || !expected.equals(parser.getText())) throw invalid();
    }

    private void record(JsonParser parser, JsonToken token) throws IOException {
        if (token != JsonToken.START_OBJECT) throw invalid();
        boolean[] seen = new boolean[fields.size()];
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME) throw invalid();
            String name = parser.currentName();
            Integer index = indexes.get(name);
            if (index == null || seen[index]) throw invalid();
            seen[index] = true;
            utf8(name, maxField);
            scalar(parser, parser.nextToken(), fields.get(index));
        }
        for (boolean present : seen) if (!present) throw invalid();
    }

    private void scalar(JsonParser parser, JsonToken token, JsonNode field) throws IOException {
        if (token == JsonToken.VALUE_NULL) {
            if (!field.path("nullable").booleanValue() || maxField < 4) throw invalid();
            return;
        }
        String type = field.path("type").textValue();
        boolean numeric = "INT64".equals(type) || "DECIMAL".equals(type);
        if (numeric ? token != JsonToken.VALUE_NUMBER_INT && !("DECIMAL".equals(type) && token == JsonToken.VALUE_NUMBER_FLOAT)
                : "BOOLEAN".equals(type) ? token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE
                : token != JsonToken.VALUE_STRING) throw invalid();
        String text = parser.getText(), formatted = text;
        utf8(text, maxField);
        int nanos = -1;
        switch (type) {
            case "INT64":
                if (!text.matches("0|-?[1-9][0-9]{0,18}") && !text.matches("-[1-9][0-9]{19}")) throw invalid();
                formatted = Long.valueOf(text).toString();
                break;
            case "DECIMAL":
                BigDecimal decimal = decimal(text);
                long integerDigits = decimal.signum() == 0 ? 0 : Math.max(0L, (long) decimal.precision() - decimal.scale());
                if (decimal.scale() > field.path("scale").intValue()
                        || integerDigits > field.path("precision").intValue() - field.path("scale").intValue()) throw invalid();
                formatted = decimal.toString();
                if (formatted.length() > NUMERIC_CHARS) throw invalid();
                break;
            case "STRING":
                if (text.codePointCount(0, text.length()) > field.path("maxLength").intValue()) throw invalid();
                break;
            case "BINARY":
                byte[] binary = Base64.getDecoder().decode(text);
                if (binary.length > field.path("maxLength").intValue()
                        || !Base64.getEncoder().encodeToString(binary).equals(text)) throw invalid();
                break;
            case "DATE":
                temporal(text);
                formatted = DateTimeFormatter.ISO_LOCAL_DATE.format(LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE));
                break;
            case "TIME":
                temporal(text);
                LocalTime time = LocalTime.parse(text, DateTimeFormatter.ISO_LOCAL_TIME);
                nanos = time.getNano(); formatted = DateTimeFormatter.ISO_LOCAL_TIME.format(time);
                break;
            case "LOCAL_DATETIME":
                temporal(text);
                LocalDateTime local = LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                nanos = local.getNano(); formatted = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(local);
                break;
            case "INSTANT":
                temporal(text);
                TemporalAccessor parsed = DateTimeFormatter.ISO_INSTANT.parse(text);
                int start = text.indexOf('T');
                if (start < 0 || text.startsWith("24:", start + 1)
                        || Boolean.TRUE.equals(parsed.query(DateTimeFormatter.parsedLeapSecond()))) throw invalid();
                Instant instant = Instant.from(parsed);
                nanos = instant.getNano(); formatted = DateTimeFormatter.ISO_INSTANT.format(instant);
                break;
            case "BOOLEAN": break;
            default: throw invalid();
        }
        if (nanos >= 0) {
            int quantum = 1;
            for (int i = field.path("fractionalSecondPrecision").intValue(); i < 9; i++) quantum *= 10;
            if (nanos % quantum != 0) throw invalid();
        }
        utf8(formatted, maxField);
    }

    private static void temporal(String text) {
        if (text.isEmpty() || text.length() > 64) throw invalid();
    }

    /** Port of worker TextValueCodec: final scale, rather than exponent alone, must fit int. */
    private static BigDecimal decimal(String text) {
        if (text.isEmpty() || text.length() > NUMERIC_CHARS) throw invalid();
        int index = 0, fraction = 0;
        boolean negative = text.charAt(0) == '-', point = false;
        if (negative || text.charAt(0) == '+') index++;
        StringBuilder digits = new StringBuilder(text.length());
        while (index < text.length()) {
            char c = text.charAt(index);
            if (c >= '0' && c <= '9') { digits.append(c); if (point) fraction++; index++; }
            else if (c == '.' && !point) { point = true; index++; }
            else break;
        }
        if (digits.length() == 0) throw invalid();
        long exponent = 0;
        if (index < text.length()) {
            char marker = text.charAt(index++);
            if (marker != 'e' && marker != 'E') throw invalid();
            boolean minus = index < text.length() && text.charAt(index) == '-';
            if (index < text.length() && (minus || text.charAt(index) == '+')) index++;
            int start = index;
            long ceiling = (long) Integer.MAX_VALUE + NUMERIC_CHARS + 1;
            while (index < text.length()) {
                char c = text.charAt(index++);
                if (c < '0' || c > '9' || exponent > (ceiling - (c - '0')) / 10) throw invalid();
                exponent = exponent * 10 + c - '0';
            }
            if (index == start) throw invalid();
            if (minus) exponent = -exponent;
        }
        long scale = (long) fraction - exponent;
        if (scale < Integer.MIN_VALUE || scale > Integer.MAX_VALUE) throw invalid();
        BigInteger unscaled = new BigInteger(digits.toString());
        return new BigDecimal(negative ? unscaled.negate() : unscaled, (int) scale);
    }

    private static void utf8(String text, int maximum) {
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            int point = text.charAt(i);
            if (Character.isHighSurrogate((char) point)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid();
                point = Character.toCodePoint((char) point, text.charAt(i));
            } else if (Character.isLowSurrogate((char) point)) throw invalid();
            if (point == 0xfeff) throw invalid();
            bytes += width(point);
            if (bytes > maximum) throw invalid();
        }
    }

    /** Bounded lexical pass adapted from worker JsonRecordCodec, allowing only the record nesting. */
    private static final class Scanner {
        final byte[] bytes;
        final int end, maxField;
        int at, depth;
        Scanner(byte[] bytes, int end, int maxField) { this.bytes = bytes; this.end = end; this.maxField = maxField; }
        int next() { if (at >= end) throw invalid(); return bytes[at++] & 255; }
        void check() {
            int literal = 0;
            while (at < end) {
                int value = next();
                if (value == '"') { string(depth == 2 ? maxField : 128); literal = 0; }
                else if (value == '{') { if (++depth > 2) throw invalid(); literal = 0; }
                else if (value == '}') { if (--depth < 0) throw invalid(); literal = 0; }
                else if (value == '[' || value == ']') throw invalid();
                else if (value == ' ' || value == '\t' || value == ':' || value == ',') literal = 0;
                else {
                    if (value < 0x20 || value >= 0x80 || ++literal > NUMERIC_CHARS
                            || depth == 2 && literal > maxField) throw invalid();
                }
            }
            if (depth != 0) throw invalid();
        }
        void string(int maximum) {
            int size = 0;
            while (true) {
                int value = next(), point, count;
                if (value == '"') return;
                if (value < 0x20) throw invalid();
                if (value == '\\') {
                    int escape = next();
                    if (escape == 'u') {
                        point = hex();
                        if (Character.isHighSurrogate((char) point)) {
                            if (next() != '\\' || next() != 'u') throw invalid();
                            int low = hex();
                            if (!Character.isLowSurrogate((char) low)) throw invalid();
                            point = Character.toCodePoint((char) point, (char) low);
                        } else if (Character.isLowSurrogate((char) point)) throw invalid();
                        count = width(point);
                    } else {
                        if (escape != '"' && escape != '\\' && escape != '/' && escape != 'b'
                                && escape != 'f' && escape != 'n' && escape != 'r' && escape != 't') throw invalid();
                        point = escape; count = 1;
                    }
                } else if (value < 0x80) { point = value; count = 1; }
                else {
                    count = value >= 0xc2 && value <= 0xdf ? 2 : value >= 0xe0 && value <= 0xef ? 3
                            : value >= 0xf0 && value <= 0xf4 ? 4 : 0;
                    if (count == 0) throw invalid();
                    point = value & (count == 2 ? 0x1f : count == 3 ? 0x0f : 0x07);
                    for (int i = 1; i < count; i++) {
                        int part = next();
                        if (part < 0x80 || part > 0xbf || i == 1 && (value == 0xe0 && part < 0xa0
                                || value == 0xed && part > 0x9f || value == 0xf0 && part < 0x90 || value == 0xf4 && part > 0x8f)) throw invalid();
                        point = point << 6 | part & 0x3f;
                    }
                }
                if (point == 0xfeff || (size += count) > maximum) throw invalid();
            }
        }
        int hex() {
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int c = next(), digit = c >= '0' && c <= '9' ? c - '0'
                        : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (digit < 0) throw invalid();
                value = value << 4 | digit;
            }
            return value;
        }
    }

    private static int width(int point) { return point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4; }
    private static EtlFlowException invalid() { return new EtlFlowException("ETL_REJECT_CONTENT_INVALID", 409); }
}
