package com.sqlmanager.etl.connector.file;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonFactoryBuilder;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Iterator;

public final class JsonRecordCodec {
    private static final JsonFactory JSON = factory();

    public enum InputFormat { ARRAY, NDJSON }

    @FunctionalInterface
    public interface RowConsumer {
        void accept(TypedRecord record) throws Exception;
    }

    public long read(InputStream input, RecordSchema schema, RecordFileLimits limits,
                     InputFormat format, RowConsumer consumer) throws Exception {
        if (input == null || schema == null || limits == null || format == null || consumer == null) {
            throw error("JSON_ARGUMENT", 0, 0);
        }
        checkSchema(schema, limits);
        Cursor cursor = new Cursor(input, limits, format == InputFormat.NDJSON);
        return format == InputFormat.ARRAY ? readArray(cursor, schema, consumer) : readLines(cursor, schema, consumer);
    }

    public Writer beginWrite(OutputStream output, RecordSchema schema, RecordFileLimits limits) throws IOException {
        return beginWrite(output, schema, limits, false);
    }

    public Writer beginWriteLines(OutputStream output, RecordSchema schema, RecordFileLimits limits) throws IOException {
        return beginWrite(output, schema, limits, true);
    }

    private Writer beginWrite(OutputStream output, RecordSchema schema, RecordFileLimits limits, boolean lines) throws IOException {
        if (output == null || schema == null || limits == null) throw error("JSON_ARGUMENT", 0, 0);
        checkSchema(schema, limits);
        if (!lines && limits.maxBytes() < 2) throw error("JSON_BYTES", 0, 0);
        return new Writer(output, schema, limits, lines);
    }

    public long write(OutputStream output, RecordSchema schema, RecordFileLimits limits,
                      Iterable<TypedRecord> records) throws IOException {
        if (records == null) throw error("JSON_ARGUMENT", 0, 0);
        Writer writer = beginWrite(output, schema, limits);
        Iterator<TypedRecord> iterator = records.iterator();
        while (iterator.hasNext()) {
            if (writer.rowsWritten() >= limits.maxRows()) throw error("JSON_ROWS", writer.rowsWritten() + 1, 0);
            writer.write(iterator.next());
        }
        return writer.finish();
    }

    /** Single-row-bounded JSON emitter; the caller retains ownership of the stream. */
    public static final class Writer {
        private final OutputStream output;
        private final RecordSchema schema;
        private final RecordFileLimits limits;
        private final boolean lines;
        private long total;
        private long rows;
        private boolean failed;
        private boolean finished;

        private Writer(OutputStream output, RecordSchema schema, RecordFileLimits limits, boolean lines) throws IOException {
            this.output = output;
            this.schema = schema;
            this.limits = limits;
            this.lines = lines;
            if (!lines) {
                emit(output, '[', 0);
                total = 1;
            }
        }

        public void write(TypedRecord record) throws IOException {
            if (failed) throw error("JSON_FAILED", rows + 1, 0);
            if (finished) throw error("JSON_FINISHED", rows + 1, 0);
            try {
                if (rows >= limits.maxRows()) throw error("JSON_ROWS", rows + 1, 0);
                if (record == null || !schema.equals(record.schema())) throw error("JSON_SCHEMA", rows + 1, 0);
                BoundedBytes encoded = encode(record, limits, rows + 1);
                int separator = !lines && rows != 0 ? 1 : 0;
                // Reserve the closing bracket or line terminator before exposing any row bytes.
                if (total + separator + encoded.size + 1 > limits.maxBytes()) throw error("JSON_BYTES", rows + 1, 0);
                if (lines && encoded.size + 1 > limits.maxRecordBytes()) throw error("JSON_RECORD_BYTES", rows + 1, 0);
                if (separator != 0) emit(output, ',', rows + 1);
                try {
                    output.write(encoded.bytes, 0, encoded.size);
                } catch (IOException ignored) {
                    throw new IOException("JSON_IO");
                }
                total += separator + encoded.size;
                if (lines) {
                    emit(output, '\n', rows + 1);
                    total++;
                }
                rows++;
            } catch (IOException | RuntimeException failure) {
                failed = true;
                throw failure;
            }
        }

        /** Idempotent only after success; a failed writer never closes a partial document as valid JSON. */
        public long finish() throws IOException {
            if (failed) throw error("JSON_FAILED", rows + 1, 0);
            if (finished) return rows;
            try {
                if (!lines) {
                    emit(output, ']', rows);
                    total++;
                }
                finished = true;
                return rows;
            } catch (IOException | RuntimeException failure) {
                failed = true;
                throw failure;
            }
        }

        public long rowsWritten() { return rows; }
    }

    private static long readArray(Cursor cursor, RecordSchema schema, RowConsumer consumer) throws Exception {
        if (nonWhitespace(cursor) != '[') throw error("JSON_DOCUMENT", cursor.row, 0);
        int first = nonWhitespace(cursor);
        if (first == ']') return endArray(cursor, 0);
        long rows = 0;
        while (true) {
            cursor.row = rows + 1;
            if (first != '{') throw error("JSON_RECORD", cursor.row, 0);
            if (rows >= cursor.limits.maxRows()) throw error("JSON_ROWS", cursor.row, 0);
            BoundedBytes raw = object(cursor);
            TypedRecord record = decode(raw, schema, cursor.row);
            consumer.accept(record);
            rows++;
            int next = nonWhitespace(cursor);
            if (next == ']') return endArray(cursor, rows);
            if (next != ',') throw error("JSON_DOCUMENT", cursor.row, 0);
            first = nonWhitespace(cursor);
        }
    }

    private static long endArray(Cursor cursor, long rows) throws IOException {
        if (nonWhitespace(cursor) != -1) throw error("JSON_DOCUMENT", cursor.row, 0);
        return rows;
    }

    private static long readLines(Cursor cursor, RecordSchema schema, RowConsumer consumer) throws Exception {
        long rows = 0;
        while (true) {
            cursor.row = rows + 1;
            int first;
            while (true) {
                first = cursor.next();
                if (first == '\r') {
                    if (cursor.next() != '\n') throw error("JSON_LINE", cursor.row, 0);
                } else if (first != ' ' && first != '\t' && first != '\n') {
                    break;
                }
            }
            if (first == -1) return rows;
            if (first != '{') throw error("JSON_RECORD", cursor.row, 0);
            if (rows >= cursor.limits.maxRows()) throw error("JSON_ROWS", cursor.row, 0);
            BoundedBytes raw = object(cursor);
            int tail;
            do { tail = cursor.next(); } while (tail == ' ' || tail == '\t');
            if (tail == '\r') {
                if (cursor.next() != '\n') throw error("JSON_LINE", cursor.row, 0);
            } else if (tail != '\n' && tail != -1) {
                throw error("JSON_LINE", cursor.row, 0);
            }
            TypedRecord record = decode(raw, schema, cursor.row);
            consumer.accept(record);
            rows++;
            if (tail == -1) return rows;
        }
    }

    private static int nonWhitespace(Cursor cursor) throws IOException {
        int next;
        do { next = cursor.next(); } while (whitespace(next));
        return next;
    }

    private static boolean whitespace(int value) {
        return value == ' ' || value == '\t' || value == '\r' || value == '\n';
    }

    private static BoundedBytes object(Cursor cursor) throws IOException {
        BoundedBytes raw = new BoundedBytes(cursor.limits.maxRecordBytes(), cursor.row);
        raw.write('{');
        int literalBytes = 0;
        while (true) {
            int value = objectByte(cursor, raw);
            if (value < 0) throw error("JSON_SYNTAX", cursor.row, 0);
            if (value == '"') {
                string(cursor, raw);
                literalBytes = 0;
            } else if (value == '{' || value == '[' || value == ']') {
                throw error("JSON_NESTED", cursor.row, 0);
            } else if (value == '}') {
                return raw;
            } else if (whitespace(value) || value == ':' || value == ',') {
                literalBytes = 0;
            } else {
                if (value < 0x20 || value >= 0x80) throw error("JSON_SYNTAX", cursor.row, 0);
                literalBytes++;
                if (literalBytes > TextValueCodec.MAX_NUMERIC_CHARS) throw error("JSON_NUMBER_BYTES", cursor.row, 0);
                if (literalBytes > cursor.limits.maxFieldBytes()) throw error("JSON_FIELD_BYTES", cursor.row, 0);
            }
        }
    }

    private static int objectByte(Cursor cursor, BoundedBytes raw) throws IOException {
        int value = cursor.next();
        if (cursor.lines && (value == '\n' || value == '\r')) throw error("JSON_LINE", cursor.row, 0);
        if (value >= 0) raw.write(value);
        return value;
    }

    private static void string(Cursor cursor, BoundedBytes raw) throws IOException {
        int bytes = 0;
        while (true) {
            int value = objectByte(cursor, raw);
            if (value == '"') return;
            if (value < 0 || value < 0x20) throw error("JSON_SYNTAX", cursor.row, 0);
            int point;
            int width;
            if (value == '\\') {
                int escape = objectByte(cursor, raw);
                if (escape == 'u') {
                    point = hexUnit(cursor, raw);
                    if (Character.isHighSurrogate((char) point)) {
                        if (objectByte(cursor, raw) != '\\' || objectByte(cursor, raw) != 'u') {
                            throw error("JSON_UNICODE", cursor.row, 0);
                        }
                        int low = hexUnit(cursor, raw);
                        if (!Character.isLowSurrogate((char) low)) throw error("JSON_UNICODE", cursor.row, 0);
                        point = Character.toCodePoint((char) point, (char) low);
                    } else if (Character.isLowSurrogate((char) point)) {
                        throw error("JSON_UNICODE", cursor.row, 0);
                    }
                    width = utf8Width(point);
                } else {
                    if (escape != '"' && escape != '\\' && escape != '/' && escape != 'b' && escape != 'f'
                            && escape != 'n' && escape != 'r' && escape != 't') throw error("JSON_SYNTAX", cursor.row, 0);
                    point = escape;
                    width = 1;
                }
            } else if (value < 0x80) {
                point = value;
                width = 1;
            } else {
                width = value >= 0xc2 && value <= 0xdf ? 2 : value >= 0xe0 && value <= 0xef ? 3
                        : value >= 0xf0 && value <= 0xf4 ? 4 : 0;
                if (width == 0) throw error("JSON_UTF8", cursor.row, 0);
                point = value & (width == 2 ? 0x1f : width == 3 ? 0x0f : 0x07);
                for (int i = 1; i < width; i++) {
                    int part = objectByte(cursor, raw);
                    if (part < 0x80 || part > 0xbf || i == 1 && (value == 0xe0 && part < 0xa0
                            || value == 0xed && part > 0x9f || value == 0xf0 && part < 0x90 || value == 0xf4 && part > 0x8f)) {
                        throw error("JSON_UTF8", cursor.row, 0);
                    }
                    point = point << 6 | part & 0x3f;
                }
            }
            if (point == 0xfeff) throw error("JSON_BOM", cursor.row, 0);
            bytes += width;
            if (bytes > cursor.limits.maxFieldBytes()) throw error("JSON_FIELD_BYTES", cursor.row, 0);
        }
    }

    private static int hexUnit(Cursor cursor, BoundedBytes raw) throws IOException {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int next = objectByte(cursor, raw);
            int digit = next >= '0' && next <= '9' ? next - '0' : next >= 'a' && next <= 'f' ? next - 'a' + 10
                    : next >= 'A' && next <= 'F' ? next - 'A' + 10 : -1;
            if (digit < 0) throw error("JSON_SYNTAX", cursor.row, 0);
            value = value << 4 | digit;
        }
        return value;
    }

    private static TypedRecord decode(BoundedBytes raw, RecordSchema schema, long row) {
        try (JsonParser parser = JSON.createParser(raw.bytes, 0, raw.size)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw error("JSON_RECORD", row, 0);
            Object[] values = new Object[schema.size()];
            boolean[] seen = new boolean[schema.size()];
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) throw error("JSON_SYNTAX", row, 0);
                int index;
                try {
                    index = schema.indexOf(parser.currentName());
                } catch (IllegalArgumentException ignored) {
                    throw error("JSON_FIELDS", row, 0);
                }
                if (seen[index]) throw error("JSON_FIELDS", row, index + 1);
                seen[index] = true;
                JsonToken token = parser.nextToken();
                FieldDefinition field = schema.field(index);
                try {
                    if (token == JsonToken.VALUE_NULL) {
                        values[index] = TextValueCodec.parse(field, null);
                    } else {
                        boolean correct = switch (field.type()) {
                            case INT64 -> token == JsonToken.VALUE_NUMBER_INT;
                            case DECIMAL -> token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT;
                            case BOOLEAN -> token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE;
                            default -> token == JsonToken.VALUE_STRING;
                        };
                        if (!correct) throw error("JSON_VALUE", row, index + 1);
                        values[index] = TextValueCodec.parse(field, parser.getText());
                    }
                } catch (IllegalArgumentException ignored) {
                    throw error("JSON_VALUE", row, index + 1);
                }
            }
            for (boolean present : seen) if (!present) throw error("JSON_FIELDS", row, 0);
            if (parser.nextToken() != null) throw error("JSON_SYNTAX", row, 0);
            return new TypedRecord(schema, Arrays.asList(values));
        } catch (JsonProcessingException ignored) {
            throw error("JSON_SYNTAX", row, 0);
        } catch (IOException ignored) {
            throw error("JSON_SYNTAX", row, 0);
        }
    }

    private static BoundedBytes encode(TypedRecord record, RecordFileLimits limits, long row) throws IOException {
        BoundedBytes bytes = new BoundedBytes(limits.maxRecordBytes(), row);
        try (JsonGenerator generator = JSON.createGenerator(bytes, JsonEncoding.UTF8)) {
            generator.writeStartObject();
            for (int i = 0; i < record.size(); i++) {
                FieldDefinition field = record.schema().field(i);
                Object value = record.get(i);
                if (value instanceof String text) utf8Length(text, limits.maxFieldBytes(), row, i + 1);
                if (value instanceof byte[] binary && ((long) binary.length + 2) / 3 * 4 > limits.maxFieldBytes()) {
                    throw error("JSON_FIELD_BYTES", row, i + 1);
                }
                String text;
                try {
                    text = TextValueCodec.format(field, value);
                } catch (IllegalArgumentException ignored) {
                    throw error("JSON_VALUE", row, i + 1);
                }
                utf8Length(text == null ? "null" : text, limits.maxFieldBytes(), row, i + 1);
                generator.writeFieldName(field.name());
                if (text == null) {
                    generator.writeNull();
                } else {
                    switch (field.type()) {
                        case INT64, DECIMAL -> generator.writeNumber(text);
                        case BOOLEAN -> generator.writeBoolean((Boolean) value);
                        default -> generator.writeString(text);
                    }
                }
            }
            generator.writeEndObject();
        } catch (JsonProcessingException ignored) {
            throw error("JSON_VALUE", row, 0);
        } catch (IOException ignored) {
            throw new IOException("JSON_ENCODING");
        }
        return bytes;
    }

    private static void checkSchema(RecordSchema schema, RecordFileLimits limits) {
        if (schema.size() < 1 || schema.size() > 256) throw error("JSON_SCHEMA", 0, 0);
        for (FieldDefinition field : schema.fields()) {
            try {
                utf8Length(field.name(), limits.maxFieldBytes(), 0, 0);
            } catch (IllegalArgumentException ignored) {
                throw error("JSON_SCHEMA", 0, 0);
            }
        }
    }

    private static void utf8Length(String text, int maximum, long row, int column) {
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            int point = text.charAt(i);
            if (Character.isHighSurrogate((char) point)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw error("JSON_UNICODE", row, column);
                point = Character.toCodePoint((char) point, text.charAt(i));
            } else if (Character.isLowSurrogate((char) point)) {
                throw error("JSON_UNICODE", row, column);
            }
            if (point == 0xfeff) throw error("JSON_BOM", row, column);
            bytes += utf8Width(point);
            if (bytes > maximum) throw error("JSON_FIELD_BYTES", row, column);
        }
    }

    private static int utf8Width(int point) {
        return point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
    }

    private static JsonFactory factory() {
        return new JsonFactoryBuilder()
                .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION, StreamReadFeature.AUTO_CLOSE_SOURCE)
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET, StreamWriteFeature.AUTO_CLOSE_CONTENT,
                        StreamWriteFeature.FLUSH_PASSED_TO_STREAM)
                .build();
    }

    private static void emit(OutputStream output, int value, long row) throws IOException {
        try {
            output.write(value);
        } catch (IOException ignored) {
            throw new IOException("JSON_IO");
        }
    }

    private static IllegalArgumentException error(String code, long row, int column) {
        return new IllegalArgumentException(code + " " + row + " " + column);
    }

    private static final class Cursor {
        private final InputStream input;
        private final RecordFileLimits limits;
        private final boolean lines;
        private final int[] prefix = new int[3];
        private int prefixSize;
        private int prefixIndex;
        private long total;
        private int lineBytes;
        private long row = 1;

        private Cursor(InputStream input, RecordFileLimits limits, boolean lines) throws IOException {
            this.input = input;
            this.limits = limits;
            this.lines = lines;
            int first = raw();
            if (first >= 0) prefix[prefixSize++] = first;
            if (first == 0xef) {
                for (int i = 0; i < 2; i++) {
                    int next = raw();
                    if (next < 0) break;
                    prefix[prefixSize++] = next;
                }
                if (prefixSize == 3 && prefix[1] == 0xbb && prefix[2] == 0xbf) {
                    prefixSize = 0;
                    if (lines) {
                        lineBytes = 3;
                        if (lineBytes > limits.maxRecordBytes()) throw error("JSON_RECORD_BYTES", row, 0);
                    }
                }
            }
        }

        private int raw() throws IOException {
            int value;
            try {
                value = input.read();
            } catch (IOException ignored) {
                throw new IOException("JSON_IO");
            }
            if (value >= 0 && ++total > limits.maxBytes()) throw error("JSON_BYTES", row, 0);
            return value;
        }

        private int next() throws IOException {
            int value = prefixIndex < prefixSize ? prefix[prefixIndex++] : raw();
            // NDJSON budgets include the whole physical line, including its terminator.
            if (lines && value >= 0) {
                if (++lineBytes > limits.maxRecordBytes()) throw error("JSON_RECORD_BYTES", row, 0);
                if (value == '\n') lineBytes = 0;
            }
            return value;
        }
    }

    private static final class BoundedBytes extends OutputStream {
        private final int maximum;
        private final long row;
        private byte[] bytes;
        private int size;

        private BoundedBytes(int maximum, long row) {
            this.maximum = maximum;
            this.row = row;
            bytes = new byte[Math.min(maximum, 256)];
        }

        @Override
        public void write(int value) {
            reserve(1);
            bytes[size++] = (byte) value;
        }

        @Override
        public void write(byte[] source, int offset, int length) {
            reserve(length);
            System.arraycopy(source, offset, bytes, size, length);
            size += length;
        }

        private void reserve(int length) {
            if (length > maximum - size) throw error("JSON_RECORD_BYTES", row, 0);
            int required = size + length;
            if (required > bytes.length) bytes = Arrays.copyOf(bytes, Math.min(maximum, Math.max(required, bytes.length * 2)));
        }
    }
}
