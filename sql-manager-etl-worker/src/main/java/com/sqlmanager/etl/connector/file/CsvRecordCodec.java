package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

public final class CsvRecordCodec {
    private static final String NULL_TOKEN = "\\N";

    @FunctionalInterface
    public interface RowConsumer {
        void accept(TypedRecord record) throws Exception;
    }

    public long read(InputStream input, RecordSchema schema, RecordFileLimits limits, RowConsumer consumer)
            throws Exception {
        checkSchema(schema);
        if (input == null || limits == null || consumer == null) throw error("CSV_ARGUMENT", 0, 0);
        Parser parser = new Parser(input, limits, schema.size());
        List<Cell> header = parser.record(1, true);
        if (header == null) throw error("CSV_HEADER", 1, 0);
        for (int i = 0; i < schema.size(); i++) {
            if (!schema.field(i).name().equals(header.get(i).text())) throw error("CSV_HEADER", 1, i + 1);
        }
        long rows = 0;
        while (true) {
            List<Cell> cells = parser.record(rows + 2, rows < limits.maxRows());
            if (cells == null) return rows;
            List<Object> values = new ArrayList<>(schema.size());
            for (int i = 0; i < schema.size(); i++) {
                Cell cell = cells.get(i);
                String text = !cell.quoted() && cell.text().equals(NULL_TOKEN) ? null : cell.text();
                try {
                    values.add(TextValueCodec.parse(schema.field(i), text));
                } catch (IllegalArgumentException ignored) {
                    throw error("CSV_VALUE", rows + 2, i + 1);
                }
            }
            TypedRecord record;
            try {
                record = new TypedRecord(schema, values);
            } catch (IllegalArgumentException ignored) {
                throw error("CSV_VALUE", rows + 2, 0);
            }
            consumer.accept(record);
            rows++;
        }
    }

    public Writer beginWrite(OutputStream output, RecordSchema schema, RecordFileLimits limits) throws IOException {
        checkSchema(schema);
        if (output == null || limits == null) throw error("CSV_ARGUMENT", 0, 0);
        return new Writer(output, schema, limits);
    }

    public long write(OutputStream output, RecordSchema schema, RecordFileLimits limits, Iterable<TypedRecord> records)
            throws IOException {
        if (records == null) throw error("CSV_ARGUMENT", 0, 0);
        Writer writer = beginWrite(output, schema, limits);
        Iterator<TypedRecord> iterator = records.iterator();
        while (iterator.hasNext()) {
            if (writer.rowsWritten() >= limits.maxRows()) throw error("CSV_ROWS", writer.rowsWritten() + 2, 0);
            writer.write(iterator.next());
        }
        return writer.finish();
    }

    /** Bounded single-row-at-a-time CSV emitter; it never owns or closes the supplied stream. */
    public static final class Writer {
        private final OutputStream output;
        private final RecordSchema schema;
        private final RecordFileLimits limits;
        private final Emitter emitter;
        private long rows;
        private boolean finished;

        private Writer(OutputStream output, RecordSchema schema, RecordFileLimits limits) throws IOException {
            this.output = output;
            this.schema = schema;
            this.limits = limits;
            emitter = new Emitter(output, limits);
            List<String> header = new ArrayList<>(schema.size());
            for (FieldDefinition field : schema.fields()) header.add(field.name());
            emitter.record(header, 1);
        }

        public void write(TypedRecord record) throws IOException {
            if (finished) throw error("CSV_FINISHED", rows + 2, 0);
            if (rows >= limits.maxRows()) throw error("CSV_ROWS", rows + 2, 0);
            if (record == null || !schema.equals(record.schema())) throw error("CSV_SCHEMA", rows + 2, 0);
            List<String> texts = new ArrayList<>(schema.size());
            long recordBytes = 2L + schema.size() - 1;
            for (int i = 0; i < schema.size(); i++) {
                Object value = record.get(i);
                if (value instanceof byte[] bytes && ((long) bytes.length + 2) / 3 * 4 > limits.maxFieldBytes()) {
                    throw error("CSV_FIELD_BYTES", rows + 2, i + 1);
                }
                try {
                    texts.add(TextValueCodec.format(schema.field(i), value));
                } catch (IllegalArgumentException ignored) {
                    throw error("CSV_VALUE", rows + 2, i + 1);
                }
                // Check each formatted field before retaining the next one.
                recordBytes += emitter.checkField(texts.getLast(), rows + 2, i + 1).rawBytes();
                emitter.checkRecordBytes(recordBytes, rows + 2, i + 1);
            }
            emitter.record(texts, rows + 2);
            rows++;
        }

        public long finish() {
            finished = true;
            return rows;
        }

        public long rowsWritten() { return rows; }
    }

    private static void checkSchema(RecordSchema schema) {
        if (schema == null || schema.size() < 1 || schema.size() > 256) throw error("CSV_SCHEMA", 0, 0);
    }

    private static IllegalArgumentException error(String code, long row, int column) {
        return new IllegalArgumentException(code + " " + row + " " + column);
    }

    private record Cell(String text, boolean quoted) {
    }

    private static final class Parser {
        private final InputStream input;
        private final RecordFileLimits limits;
        private final int columns;
        private final int[] prefix = new int[3];
        private int prefixLength;
        private int prefixIndex;
        private long totalBytes;
        private int recordBytes;
        private long row;
        private int column;

        private Parser(InputStream input, RecordFileLimits limits, int columns) throws IOException {
            this.input = input;
            this.limits = limits;
            this.columns = columns;
            row = 1;
            int first = raw();
            if (first >= 0) prefix[prefixLength++] = first;
            if (first == 0xef) {
                for (int i = 0; i < 2; i++) {
                    int next = raw();
                    if (next < 0) break;
                    prefix[prefixLength++] = next;
                }
                // A BOM belongs to the file prefix, not to the first raw CSV record.
                if (prefixLength == 3 && prefix[1] == 0xbb && prefix[2] == 0xbf) prefixLength = 0;
            }
        }

        private List<Cell> record(long number, boolean allowed) throws IOException {
            row = number;
            column = 1;
            recordBytes = 0;
            int current = take();
            if (current < 0) return null;
            if (!allowed) throw error("CSV_ROWS", row, 0);
            List<Cell> cells = new ArrayList<>(columns);
            while (true) {
                if (column > columns) throw error("CSV_COLUMNS", row, column);
                FieldBytes field = new FieldBytes(limits.maxFieldBytes());
                boolean quoted = current == '"';
                if (quoted) {
                    current = take();
                    while (true) {
                        if (current < 0) throw error("CSV_QUOTES", row, column);
                        if (current == '"') {
                            current = take();
                            if (current != '"') break;
                            field.append('"', row, column);
                        } else {
                            field.append(current, row, column);
                        }
                        current = take();
                    }
                } else {
                    while (current >= 0 && current != ',' && current != '\n' && current != '\r') {
                        if (current == '"') throw error("CSV_QUOTES", row, column);
                        field.append(current, row, column);
                        current = take();
                    }
                }
                if (current >= 0 && current != ',' && current != '\n' && current != '\r') {
                    throw error("CSV_QUOTES", row, column);
                }
                cells.add(new Cell(field.text(row, column), quoted));
                if (current == ',') {
                    column++;
                    if (column > columns) throw error("CSV_COLUMNS", row, column);
                    current = take();
                    continue;
                }
                if (current == '\r' && take() != '\n') throw error("CSV_CR", row, column);
                if (cells.size() != columns) throw error("CSV_COLUMNS", row, column);
                return cells;
            }
        }

        private int raw() throws IOException {
            int value = input.read();
            if (value >= 0) {
                if (totalBytes >= limits.maxBytes()) throw error("CSV_BYTES", row, column);
                totalBytes++;
            }
            return value;
        }

        private int take() throws IOException {
            int value = prefixIndex < prefixLength ? prefix[prefixIndex++] : raw();
            if (value >= 0) {
                if (recordBytes >= limits.maxRecordBytes()) throw error("CSV_RECORD_BYTES", row, column);
                recordBytes++;
            }
            return value;
        }
    }

    private static final class FieldBytes {
        private byte[] bytes;
        private int length;
        private final int maximum;

        private FieldBytes(int maximum) {
            this.maximum = maximum;
            bytes = new byte[Math.min(64, maximum)];
        }

        private void append(int value, long row, int column) {
            if (length >= maximum) throw error("CSV_FIELD_BYTES", row, column);
            if (length == bytes.length) bytes = Arrays.copyOf(bytes, Math.min(maximum, bytes.length * 2));
            bytes[length++] = (byte) value;
        }

        private String text(long row, int column) {
            try {
                String text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, 0, length)).toString();
                if (text.indexOf(0xfeff) >= 0) throw error("CSV_BOM", row, column);
                return text;
            } catch (CharacterCodingException ignored) {
                throw error("CSV_UTF8", row, column);
            }
        }
    }

    private record Shape(int bytes, int quotes, boolean quote) {
        long rawBytes() {
            return (long) bytes + (quote ? quotes + 2L : 0);
        }
    }

    private static final class Emitter {
        private final OutputStream output;
        private final RecordFileLimits limits;
        private long totalBytes;

        private Emitter(OutputStream output, RecordFileLimits limits) {
            this.output = output;
            this.limits = limits;
        }

        private Shape checkField(String value, long row, int column) {
            String text = value == null ? NULL_TOKEN : value;
            int bytes = 0;
            int quotes = 0;
            boolean quote = value != null && text.equals(NULL_TOKEN);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == 0xfeff) throw error("CSV_BOM", row, column);
                int width;
                if (Character.isHighSurrogate(c)) {
                    if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) {
                        throw error("CSV_UTF8", row, column);
                    }
                    width = 4;
                } else if (Character.isLowSurrogate(c)) {
                    throw error("CSV_UTF8", row, column);
                } else {
                    width = c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
                }
                if (bytes > limits.maxFieldBytes() - width) throw error("CSV_FIELD_BYTES", row, column);
                bytes += width;
                if (c == '"') quotes++;
                if (c == ',' || c == '"' || c == '\r' || c == '\n') quote = true;
            }
            return new Shape(bytes, quotes, quote);
        }

        private long checkPartialRecord(List<String> texts, long row) {
            long bytes = 2L + Math.max(0, texts.size() - 1);
            for (int i = 0; i < texts.size(); i++) {
                bytes += checkField(texts.get(i), row, i + 1).rawBytes();
                checkRecordBytes(bytes, row, i + 1);
            }
            return bytes;
        }

        private void checkRecordBytes(long bytes, long row, int column) {
            if (bytes > limits.maxRecordBytes()) throw error("CSV_RECORD_BYTES", row, column);
            if (bytes > limits.maxBytes() - totalBytes) throw error("CSV_BYTES", row, column);
        }

        private void record(List<String> texts, long row) throws IOException {
            long bytes = checkPartialRecord(texts, row);
            for (int i = 0; i < texts.size(); i++) {
                if (i > 0) output.write(',');
                String value = texts.get(i);
                String text = value == null ? NULL_TOKEN : value;
                Shape shape = checkField(value, row, i + 1);
                ByteBuffer encoded;
                try {
                    encoded = StandardCharsets.UTF_8.newEncoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text));
                } catch (CharacterCodingException ignored) {
                    throw error("CSV_UTF8", row, i + 1);
                }
                if (shape.quote()) output.write('"');
                byte[] data = encoded.array();
                int start = encoded.arrayOffset() + encoded.position();
                int end = start + encoded.remaining();
                int segment = start;
                for (int j = start; shape.quote() && j < end; j++) {
                    if (data[j] == '"') {
                        output.write(data, segment, j - segment + 1);
                        output.write('"');
                        segment = j + 1;
                    }
                }
                output.write(data, segment, end - segment);
                if (shape.quote()) output.write('"');
            }
            output.write('\r');
            output.write('\n');
            totalBytes += bytes;
        }
    }
}
