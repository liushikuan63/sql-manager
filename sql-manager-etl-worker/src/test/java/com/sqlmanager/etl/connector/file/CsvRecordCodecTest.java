package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class CsvRecordCodecTest {
    private final CsvRecordCodec codec = new CsvRecordCodec();
    private final RecordFileLimits defaults = RecordFileLimits.defaults();
    private final RecordSchema strings = new RecordSchema(List.of(new FieldDefinition("s", ValueType.STRING, true)));

    @Test
    void allNineTypesNullsBinaryAndExactNumbersRoundTrip() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("long", ValueType.INT64, false), FieldDefinition.decimal("decimal", false, 20, 4),
                new FieldDefinition("string", ValueType.STRING, false), new FieldDefinition("bool", ValueType.BOOLEAN, false),
                new FieldDefinition("binary", ValueType.BINARY, false), new FieldDefinition("date", ValueType.DATE, false),
                new FieldDefinition("time", ValueType.TIME, false), new FieldDefinition("local", ValueType.LOCAL_DATETIME, false),
                new FieldDefinition("instant", ValueType.INSTANT, false), new FieldDefinition("nullable", ValueType.STRING, true)));
        TypedRecord record = new TypedRecord(schema, Arrays.asList(9_007_199_254_740_993L, new BigDecimal("123.4500"),
                "逗号,双\"引号\r\n多行\n🙂\r保留", true, new byte[]{-1, 0, -128, 10}, LocalDate.of(2024, 2, 29),
                LocalTime.parse("12:34:56.123456"), LocalDateTime.parse("2024-02-29T12:34:56.123456"),
                Instant.parse("2024-02-29T12:34:56.123456Z"), null));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(1, codec.write(output, schema, defaults, List.of(record)));
        List<TypedRecord> decoded = new ArrayList<>();
        assertEquals(1, codec.read(new ByteArrayInputStream(output.toByteArray()), schema, defaults, decoded::add));
        assertEquals(List.of(record), decoded);
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.startsWith("long,decimal,string,bool,binary,date,time,local,instant,nullable\r\n"));
        assertTrue(text.contains("9007199254740993,123.4500,"));
        assertTrue(text.contains("2024-02-29T12:34:56.123456Z"));
        assertTrue(text.endsWith(",\\N\r\n"));
    }

    @Test
    void nullEmptyStringAndQuotedNullLiteralStayDistinct() throws Exception {
        List<TypedRecord> rows = Arrays.asList(stringRow(null), stringRow(""), stringRow("\\N"), stringRow("x"));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(4, codec.write(output, strings, defaults, rows));
        assertEquals("s\r\n\\N\r\n\r\n\"\\N\"\r\nx\r\n", output.toString(StandardCharsets.UTF_8));
        assertEquals(rows, read(output.toString(StandardCharsets.UTF_8), strings, defaults));
        assertEquals(Arrays.asList(stringRow(""), stringRow("")), read("s\n\"\"\n\n", strings, defaults));
    }

    @Test
    void emptyBinaryAndNullBinaryStayDistinct() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("b", ValueType.BINARY, true)));
        List<TypedRecord> rows = List.of(new TypedRecord(schema, Collections.singletonList(null)),
                new TypedRecord(schema, List.of(new byte[0])), new TypedRecord(schema, List.of(new byte[]{-1, -128})));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        codec.write(output, schema, defaults, rows);
        assertEquals("b\r\n\\N\r\n\r\n/4A=\r\n", output.toString(StandardCharsets.UTF_8));
        assertEquals(rows, read(output.toString(StandardCharsets.UTF_8), schema, defaults));
    }

    @Test
    void quotedCommasDoubledQuotesMultilineCrLfChineseAndEmojiArePreserved() throws Exception {
        String csv = "s\r\n\"a,b\"\r\n\"a\"\"b\"\n\"中文🙂\n下一行\r\n末行\r结束\"";
        assertEquals(List.of(stringRow("a,b"), stringRow("a\"b"), stringRow("中文🙂\n下一行\r\n末行\r结束")),
                read(csv, strings, defaults));
    }

    @Test
    void quotedHeaderNamesRoundTripInExactOrder() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("中,\"文\n🙂", ValueType.STRING, true),
                new FieldDefinition("second", ValueType.STRING, true)));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        codec.write(output, schema, defaults, List.of());
        assertEquals(List.of(), read(output.toString(StandardCharsets.UTF_8), schema, defaults));
    }

    @Test
    void headerOnlyIsZeroRowsAndFinalRecordMayEndAtEof() throws Exception {
        for (String header : List.of("s", "s\n", "s\r\n")) assertEquals(List.of(), read(header, strings, defaults));
        assertEquals(List.of(stringRow("last")), read("s\nlast", strings, defaults));
        assertEquals(List.of(stringRow("last")), read("s\n\"last\"", strings, defaults));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "wrong\n", "S\n", "s,s\n", "s,extra\n", "s\nx,y", "s\nx,", "s\n\"open",
            "s\na\"b", "s\n\"x\"tail", "s\n\"x\" \n", "s\n\"x\"\"", "s\rx", "s\r", "s\nx\ry",
            "s\n\"x\"\r", "s\n\uFEFFx", "s\n\"\uFEFF\"", "s\n\"x\"\ntrailing\"junk"})
    void rejectsMalformedCsvHeaderDriftAndTrailingGarbage(String input) {
        safeFailure(() -> read(input, strings, defaults));
    }

    @Test
    void orderMissingExtraAndDuplicateColumnsFailBeforeAnyDataDelivery() {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("a", ValueType.STRING, true),
                new FieldDefinition("b", ValueType.STRING, true)));
        for (String csv : List.of("b,a\nx,y", "a\nx,y", "a,b,c\nx,y,z", "a,a\nx,y", "a,b\nx", "a,b\nx,y,z")) {
            AtomicInteger delivered = new AtomicInteger();
            safeFailure(() -> codec.read(input(csv), schema, defaults, row -> delivered.incrementAndGet()));
            assertEquals(0, delivered.get());
        }
    }

    @Test
    void schemaMustHaveOneThrough256ColumnsAndWriterRejectsDrift() throws Exception {
        RecordSchema empty = new RecordSchema(List.of());
        RecordSchema tooWide = width(257);
        for (RecordSchema schema : List.of(empty, tooWide)) {
            safeFailure(() -> codec.read(input(""), schema, defaults, row -> fail()));
            safeFailure(() -> codec.write(new ByteArrayOutputStream(), schema, defaults, List.of()));
        }
        RecordSchema maximum = width(256);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(0, codec.write(output, maximum, defaults, List.of()));
        assertEquals(List.of(), read(output.toString(StandardCharsets.UTF_8), maximum, defaults));
        TypedRecord wrong = new TypedRecord(new RecordSchema(List.of(new FieldDefinition("other", ValueType.STRING, true))),
                List.of("secret"));
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), strings, defaults, List.of(wrong)));
    }

    @Test
    void utf8BomIsOnlyAcceptedAsTheFilePrefix() throws Exception {
        assertEquals(List.of(stringRow("中文🙂")), read("\uFEFFs\n中文🙂", strings, defaults));
        safeFailure(() -> read("\uFEFF", strings, defaults));
        safeFailure(() -> read("\uFEFF\uFEFFs\n", strings, defaults));
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), strings, defaults, List.of(stringRow("\uFEFFsecret"))));
        RecordSchema startsWithEf = new RecordSchema(List.of(new FieldDefinition("\uFE0F", ValueType.STRING, true)));
        assertEquals(List.of(), read("\uFE0F", startsWithEf, defaults));
        RecordSchema bomName = new RecordSchema(List.of(new FieldDefinition("s\uFEFF", ValueType.STRING, true)));
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), bomName, defaults, List.of()));
    }

    @Test
    void malformedUtf8IsReportedNeverReplacedAndNeverDelivered() {
        byte[][] invalid = {{(byte) 0xc0, (byte) 0xaf}, {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, {(byte) 0xc3, 0x28},
                {(byte) 0x80}, {(byte) 0xff}, {(byte) 0xe2, (byte) 0x82}};
        for (byte[] bytes : invalid) {
            byte[] csv = new byte[bytes.length + 2];
            csv[0] = 's';
            csv[1] = '\n';
            System.arraycopy(bytes, 0, csv, 2, bytes.length);
            AtomicInteger delivered = new AtomicInteger();
            IllegalArgumentException error = safeFailure(() -> codec.read(new ByteArrayInputStream(csv), strings,
                    defaults, row -> delivered.incrementAndGet()));
            assertTrue(error.getMessage().startsWith("CSV_UTF8"));
            assertEquals(0, delivered.get());
        }
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), strings, defaults,
                List.of(stringRow("\uD800"))));
    }

    @Test
    void exactUtf8TotalFieldRecordAndRowBoundariesWorkBothDirections() throws Exception {
        String csv = "s\r\n🙂\r\n";
        RecordFileLimits limits = new RecordFileLimits(9, 1, 4, 6);
        assertEquals(List.of(stringRow("🙂")), read(csv, strings, limits));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(1, codec.write(output, strings, limits, List.of(stringRow("🙂"))));
        assertEquals(csv, output.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(), read("s\r\n", strings, new RecordFileLimits(3, 1, 1, 3)));
    }

    @Test
    void everyOverBudgetRowIsRejectedBeforeDelivery() {
        String csv = "s\r\n🙂\r\n";
        for (RecordFileLimits limits : List.of(new RecordFileLimits(8, 1, 4, 6),
                new RecordFileLimits(9, 1, 3, 6), new RecordFileLimits(9, 1, 4, 5))) {
            AtomicInteger delivered = new AtomicInteger();
            safeFailure(() -> codec.read(input(csv), strings, limits, row -> delivered.incrementAndGet()));
            assertEquals(0, delivered.get());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            safeFailure(() -> codec.write(output, strings, limits, List.of(stringRow("🙂"))));
            assertEquals("s\r\n", output.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void rawRecordBudgetIncludesQuotesEscapesDelimitersAndTerminators() throws Exception {
        String csv = "s\r\n\"a\"\"b\"\r\n";
        assertEquals(List.of(stringRow("a\"b")), read(csv, strings, new RecordFileLimits(11, 1, 3, 8)));
        safeFailure(() -> read(csv, strings, new RecordFileLimits(11, 1, 3, 7)));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        codec.write(output, strings, new RecordFileLimits(11, 1, 3, 8), List.of(stringRow("a\"b")));
        assertEquals(csv, output.toString(StandardCharsets.UTF_8));
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), strings,
                new RecordFileLimits(11, 1, 3, 7), List.of(stringRow("a\"b"))));
        assertEquals(List.of(stringRow("x")), read("\uFEFFs\nx\n", strings, new RecordFileLimits(7, 1, 1, 2)));
        safeFailure(() -> read("\uFEFFs\nx\n", strings, new RecordFileLimits(6, 1, 1, 2)));
    }

    @Test
    void rowLimitStopsAtFirstExcessByteAndDoesNotRequestExcessOutputRow() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        GuardedInput input = new GuardedInput("s\nok\n".getBytes(StandardCharsets.UTF_8), 6, 'x');
        safeFailure(() -> codec.read(input, strings, new RecordFileLimits(100, 1, 8, 16),
                row -> delivered.incrementAndGet()));
        assertEquals(1, delivered.get());
        assertEquals(6, input.reads);
        AtomicInteger requests = new AtomicInteger();
        Iterable<TypedRecord> rows = () -> new Iterator<>() {
            public boolean hasNext() { return true; }
            public TypedRecord next() {
                assertEquals(1, requests.incrementAndGet());
                return stringRow("ok");
            }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        safeFailure(() -> codec.write(output, strings, new RecordFileLimits(100, 1, 8, 16), rows));
        assertEquals("s\r\nok\r\n", output.toString(StandardCharsets.UTF_8));
        assertEquals(1, requests.get());
    }

    @Test
    void fieldAndRecordLimitsStopAnUnendingSourceWithoutUnboundedAccumulation() {
        GuardedInput field = new GuardedInput("s\n".getBytes(StandardCharsets.UTF_8), 7, 'x');
        IllegalArgumentException failure = safeFailure(() -> codec.read(field, strings,
                new RecordFileLimits(100, 10, 4, 16), row -> fail()));
        assertTrue(failure.getMessage().startsWith("CSV_FIELD_BYTES"));
        assertEquals(7, field.reads);
        GuardedInput record = new GuardedInput("s\n".getBytes(StandardCharsets.UTF_8), 11, '"');
        failure = safeFailure(() -> codec.read(record, strings,
                new RecordFileLimits(100, 10, 8, 8), row -> fail()));
        assertTrue(failure.getMessage().startsWith("CSV_RECORD_BYTES"));
        assertEquals(11, record.reads);
    }

    @Test
    void consumerRunsBeforeAnyBytesOfTheNextRecordAreRead() throws Exception {
        byte[] first = "s\nfirst\n".getBytes(StandardCharsets.UTF_8);
        GuardedInput input = new GuardedInput(first, first.length, 'x');
        Exception cancellation = new Exception("caller-private-cancellation");
        AtomicInteger calls = new AtomicInteger();
        Exception actual = assertThrows(Exception.class, () -> codec.read(input, strings, defaults, row -> {
            assertEquals(stringRow("first"), row);
            calls.incrementAndGet();
            throw cancellation;
        }));
        assertSame(cancellation, actual);
        assertEquals(1, calls.get());
        assertEquals(first.length, input.reads);
        assertFalse(input.closed);
    }

    @Test
    void callbackInterruptionEscapesUnchangedWithoutClearingInterruptFlag() {
        InterruptedException cancellation = new InterruptedException("caller-private-interrupt");
        try {
            Exception actual = assertThrows(Exception.class, () -> codec.read(input("s\nx\n"), strings, defaults, row -> {
                Thread.currentThread().interrupt();
                throw cancellation;
            }));
            assertSame(cancellation, actual);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void inputAndOutputIoFailuresEscapeByIdentityAndStreamsStayOpen() {
        IOException diskFailure = new IOException("private-disk-path");
        AtomicInteger closes = new AtomicInteger();
        OutputStream output = new OutputStream() {
            int written;
            public void write(int value) throws IOException {
                if (++written > 4) throw diskFailure;
            }
            public void close() { closes.incrementAndGet(); }
        };
        assertSame(diskFailure, assertThrows(IOException.class,
                () -> codec.write(output, strings, defaults, List.of(stringRow("secret")))));
        IOException readFailure = new IOException("private-input-path");
        InputStream input = new InputStream() {
            public int read() throws IOException { throw readFailure; }
            public void close() { closes.incrementAndGet(); }
        };
        assertSame(readFailure, assertThrows(IOException.class, () -> codec.read(input, strings, defaults, row -> fail())));
        assertEquals(0, closes.get());
    }

    @Test
    void successDoesNotCloseOrFlushCallerStreamsAndWriterIsLazy() throws Exception {
        AtomicInteger lifecycle = new AtomicInteger();
        ByteArrayInputStream input = new ByteArrayInputStream("s\nx\n".getBytes(StandardCharsets.UTF_8)) {
            public void close() { lifecycle.incrementAndGet(); }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            public void close() { lifecycle.incrementAndGet(); }
            public void flush() { lifecycle.incrementAndGet(); }
        };
        assertEquals(1, codec.read(input, strings, defaults, row -> {}));
        Iterable<TypedRecord> rows = () -> new Iterator<>() {
            int count;
            public boolean hasNext() { return count < 3; }
            public TypedRecord next() {
                assertEquals(3 + count * 3, output.size());
                count++;
                return stringRow("x");
            }
        };
        assertEquals(3, codec.write(output, strings, defaults, rows));
        assertEquals(0, lifecycle.get());
    }

    @Test
    void binaryExpansionAndMultiColumnRecordBudgetsAreCheckedBeforeRowWrite() {
        RecordSchema binary = new RecordSchema(List.of(new FieldDefinition("b", ValueType.BINARY, false)));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        safeFailure(() -> codec.write(output, binary, new RecordFileLimits(100, 2, 4, 16),
                List.of(new TypedRecord(binary, List.of(new byte[4])))));
        assertEquals("b\r\n", output.toString(StandardCharsets.UTF_8));
        RecordSchema two = new RecordSchema(List.of(new FieldDefinition("a", ValueType.STRING, true),
                new FieldDefinition("b", ValueType.STRING, true)));
        safeFailure(() -> codec.write(new ByteArrayOutputStream(), two, new RecordFileLimits(100, 1, 4, 8),
                List.of(new TypedRecord(two, List.of("1234", "5678")))));
        AtomicInteger delivered = new AtomicInteger();
        safeFailure(() -> codec.read(input("a,b\r\n1234,5678\r\n"), two, new RecordFileLimits(100, 1, 4, 8),
                row -> delivered.incrementAndGet()));
        assertEquals(0, delivered.get());
    }

    @Test
    void nullabilityDecimalScaleAndParserErrorsNeverExposeDataNamesOrCauses() throws Exception {
        RecordSchema integer = new RecordSchema(List.of(new FieldDefinition("secret-column", ValueType.INT64, false)));
        for (String value : List.of("secret-row-value", "9223372036854775808", "\\N", "\"\\N\"", "")) {
            IllegalArgumentException error = safeFailure(() -> read("secret-column\n" + value + "\n", integer, defaults));
            assertEquals("CSV_VALUE 2 1", error.getMessage());
        }
        RecordSchema decimal = new RecordSchema(List.of(FieldDefinition.decimal("d", false, 1000, 4)));
        BigDecimal extreme = new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE);
        TypedRecord row = new TypedRecord(decimal, List.of(extreme));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        codec.write(output, decimal, defaults, List.of(row));
        assertEquals("d\r\n0E+2147483648\r\n", output.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(row), read(output.toString(StandardCharsets.UTF_8), decimal, defaults));
        safeFailure(() -> read("d\n1.23000", decimal, defaults));
        safeFailure(() -> read("d\n0E+2147483649", decimal, defaults));
    }

    private TypedRecord stringRow(String value) {
        return new TypedRecord(strings, Collections.singletonList(value));
    }

    private List<TypedRecord> read(String csv, RecordSchema schema, RecordFileLimits limits) throws Exception {
        List<TypedRecord> rows = new ArrayList<>();
        codec.read(input(csv), schema, limits, rows::add);
        return rows;
    }

    private static ByteArrayInputStream input(String csv) {
        return new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8));
    }

    private static RecordSchema width(int width) {
        return new RecordSchema(IntStream.range(0, width)
                .mapToObj(i -> new FieldDefinition("c" + i, ValueType.STRING, true)).toList());
    }

    private static IllegalArgumentException safeFailure(org.junit.jupiter.api.function.Executable action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action);
        assertTrue(failure.getMessage().matches("CSV_[A-Z0-9_]+ [0-9]+ [0-9]+"), failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        return failure;
    }

    private static final class GuardedInput extends InputStream {
        private final byte[] prefix;
        private final int maximumReads;
        private final int repeating;
        private int reads;
        private boolean closed;

        private GuardedInput(byte[] prefix, int maximumReads, int repeating) {
            this.prefix = prefix;
            this.maximumReads = maximumReads;
            this.repeating = repeating;
        }

        public int read() {
            if (reads >= maximumReads) throw new AssertionError("read past streaming boundary");
            int value = reads < prefix.length ? prefix[reads] & 0xff : repeating;
            reads++;
            return value;
        }

        public void close() { closed = true; }
    }
}
