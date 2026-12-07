package com.sqlmanager.etl.connector.file;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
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
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.connector.file.JsonRecordCodec.InputFormat.ARRAY;
import static com.sqlmanager.etl.connector.file.JsonRecordCodec.InputFormat.NDJSON;
import static org.junit.jupiter.api.Assertions.*;

class JsonRecordCodecTest {
    private final JsonRecordCodec codec = new JsonRecordCodec();
    private static final RecordFileLimits LIMITS = RecordFileLimits.defaults();
    private static final RecordSchema STRING = single(ValueType.STRING, false);
    private static final RecordSchema ALL = new RecordSchema(List.of(
            new FieldDefinition("text", ValueType.STRING, true),
            new FieldDefinition("number", ValueType.INT64, true),
            FieldDefinition.decimal("money", true, 38, 20),
            new FieldDefinition("flag", ValueType.BOOLEAN, true),
            new FieldDefinition("bytes", ValueType.BINARY, true),
            new FieldDefinition("date", ValueType.DATE, true),
            new FieldDefinition("time", ValueType.TIME, true),
            new FieldDefinition("local", ValueType.LOCAL_DATETIME, true),
            new FieldDefinition("instant", ValueType.INSTANT, true)));

    @Test
    void writesNdjsonWithExactTypesAndOnePhysicalLinePerRecord() throws Exception {
        TypedRecord value = new TypedRecord(ALL, List.of("中文😀\n\r\"\\", Long.MAX_VALUE,
                new BigDecimal("0.10000000000000000500"), false, new byte[]{0, -1},
                LocalDate.of(2024, 2, 29), LocalTime.of(23, 59, 59, 123456789),
                LocalDateTime.of(2024, 2, 29, 23, 59, 59, 123456789), Instant.parse("2024-02-29T23:59:59.123456789Z")));
        TypedRecord nulls = new TypedRecord(ALL, Collections.nCopies(ALL.size(), null));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWriteLines(output, ALL, LIMITS);
        writer.write(value);
        writer.write(nulls);
        assertEquals(2, writer.finish());
        assertEquals(2, writer.finish());
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.endsWith("\n"));
        assertEquals(2, text.chars().filter(character -> character == '\n').count());
        assertFalse(text.contains("\r"));
        assertTrue(text.contains("9223372036854775807"));
        assertTrue(text.contains("0.10000000000000000500"));
        assertEquals(List.of(value, nulls), read(output.toByteArray(), ALL, LIMITS, NDJSON));
        assertThrows(IllegalArgumentException.class, () -> writer.write(value));
    }

    @Test
    void emptyNdjsonFinishesAsZeroBytesWithoutClosingTheCallerStream() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWriteLines(output, STRING, LIMITS);
        assertEquals(0, writer.finish());
        assertEquals(0, output.size());
        assertEquals(List.of(), read(output.toByteArray(), STRING, LIMITS, NDJSON));
        output.write('x');
        assertEquals(1, output.size());
    }

    @Test
    void ndjsonReservesThePhysicalLineTerminatorBeforeExposingAnyRowBytes() throws Exception {
        TypedRecord row = new TypedRecord(STRING, List.of("x"));
        for (RecordFileLimits limits : List.of(new RecordFileLimits(9, 1, 1, 9),
                new RecordFileLimits(10, 1, 1, 9))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            JsonRecordCodec.Writer writer = codec.beginWriteLines(output, STRING, limits);
            assertThrows(IllegalArgumentException.class, () -> writer.write(row));
            assertEquals(0, output.size());
            assertThrows(IllegalArgumentException.class, writer::finish);
        }
        ByteArrayOutputStream exact = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWriteLines(exact, STRING, new RecordFileLimits(10, 1, 1, 10));
        writer.write(row);
        assertEquals(1, writer.finish());
        assertEquals("{\"s\":\"x\"}\n", exact.toString(StandardCharsets.UTF_8));
    }

    @Test
    void roundTripsAllNineTypesWithoutNumericOrTemporalLoss() throws Exception {
        TypedRecord record = new TypedRecord(ALL, List.of("中文😀 O’Brien \"\\\n\u0000", Long.MIN_VALUE,
                new BigDecimal("0.10000000000000000500"), true, new byte[]{0, 1, 127, -128, -1},
                LocalDate.of(2024, 2, 29), LocalTime.of(23, 59, 59, 123456789),
                LocalDateTime.of(2026, 11, 29, 9, 0, 0, 123456789), Instant.parse("2026-11-29T09:00:00.123456789Z")));
        byte[] encoded = write(ALL, List.of(record));
        assertEquals(List.of(record), read(encoded, ALL, LIMITS, ARRAY));
        assertTrue(new String(encoded, StandardCharsets.UTF_8).contains("中文"));
        try (JsonParser parser = new JsonFactory().createParser(encoded)) {
            assertEquals(JsonToken.START_ARRAY, parser.nextToken());
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            assertEquals("text", parser.nextFieldName());
            assertEquals(JsonToken.VALUE_STRING, parser.nextToken());
            assertEquals("number", parser.nextFieldName());
            assertEquals(JsonToken.VALUE_NUMBER_INT, parser.nextToken());
            assertEquals(Long.MIN_VALUE, parser.getLongValue());
            assertEquals("money", parser.nextFieldName());
            assertEquals(JsonToken.VALUE_NUMBER_FLOAT, parser.nextToken());
            assertEquals("0.10000000000000000500", parser.getText());
        }
    }

    @Test
    void preservesNullEmptyStringAndEmptyBinaryAsDifferentValues() throws Exception {
        TypedRecord nulls = new TypedRecord(ALL, Collections.nCopies(ALL.size(), null));
        List<Object> values = new ArrayList<>(Collections.nCopies(ALL.size(), null));
        values.set(0, "");
        values.set(4, new byte[0]);
        TypedRecord empties = new TypedRecord(ALL, values);
        assertEquals(List.of(nulls, empties), read(write(ALL, List.of(nulls, empties)), ALL, LIMITS, ARRAY));
        assertNotEquals(nulls, empties);
    }

    @Test
    void matchesExactFieldNamesAndReordersValuesToSchemaOrder() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("n", ValueType.INT64, false),
                new FieldDefinition("s", ValueType.STRING, false)));
        List<TypedRecord> rows = read("[{\"s\":\"中文\",\"n\":9007199254740993}]", schema, ARRAY);
        assertEquals(List.of(9007199254740993L, "中文"), rows.getFirst().values());
    }

    @Test
    void supportsUnicodeAndEscapedFieldNamesWithoutInterningThem() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("名😀\"\\\n", ValueType.STRING, false)));
        TypedRecord record = new TypedRecord(schema, List.of("value"));
        assertEquals(List.of(record), read(write(schema, List.of(record)), schema, LIMITS, ARRAY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "-1", "9007199254740993", "9223372036854775807", "-9223372036854775808"})
    void readsInt64Exactly(String number) throws Exception {
        RecordSchema schema = single(ValueType.INT64, false);
        assertEquals(Long.valueOf(number), read("[{\"s\":" + number + "}]", schema, ARRAY).getFirst().get(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-0", "01", "+1", "1.0", "1e0", "9223372036854775808", "-9223372036854775809", "\"1\"", "true", "[]", "{}", "null"})
    void rejectsNonCanonicalOverflowedOrWrongTokenIntegers(String number) {
        assertInvalid("[{\"s\":" + number + "}]", single(ValueType.INT64, false), ARRAY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "-0.000", "1e3", "1.2300", "-12.3400", "0E+2147483648", "0.0E+2147483649"})
    void preservesDecimalScaleIncludingExtremeZeroExponent(String number) throws Exception {
        RecordSchema schema = new RecordSchema(List.of(FieldDefinition.decimal("s", false, 1000, 50)));
        Object expected = TextValueCodec.parse(schema.field(0), number);
        TypedRecord record = read("[{\"s\":" + number + "}]", schema, ARRAY).getFirst();
        assertEquals(expected, record.get(0));
        assertEquals(List.of(record), read(write(schema, List.of(record)), schema, LIMITS, ARRAY));
    }

    @Test
    void writesIntMinimumScaleWithoutExpandingPowersOfTen() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(FieldDefinition.decimal("s", false, 10, 2)));
        TypedRecord record = new TypedRecord(schema, List.of(new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE)));
        byte[] encoded = write(schema, List.of(record));
        assertTrue(encoded.length < 50);
        assertEquals(List.of(record), read(encoded, schema, LIMITS, ARRAY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.000", "999999999.99", "0e2147483649", "1e2147483648", "1e-2147483648", "\"1.00\"", "true", "NaN", "Infinity", "-Infinity", ".5", "1.", "00", "+1"})
    void rejectsDecimalNarrowingInvalidJsonAndNonNumbers(String number) {
        RecordSchema schema = new RecordSchema(List.of(FieldDefinition.decimal("s", false, 10, 2)));
        assertInvalid("[{\"s\":" + number + "}]", schema, ARRAY);
    }

    @Test
    void acceptsExactly4096NumericCharactersAndRejectsTheNextByteBeforeJackson() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(FieldDefinition.decimal("s", false, 10, 2)));
        RecordFileLimits limits = new RecordFileLimits(64_000, 10, 8192, 32_768);
        String exact = "0e+" + "0".repeat(TextValueCodec.MAX_NUMERIC_CHARS - 3);
        assertEquals(BigDecimal.ZERO, read(bytes("[{\"s\":" + exact + "}]"), schema, limits, ARRAY).getFirst().get(0));
        RepeatingInput input = new RepeatingInput("[{\"s\":", '1');
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> codec.read(input, schema, limits, ARRAY, row -> fail()));
        assertCode("JSON_NUMBER_BYTES", failure);
        assertEquals(bytes("[{\"s\":").length + 4097, input.reads);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "1", "0", "null", "TRUE", "[]"})
    void rejectsNonBooleanTokens(String value) {
        assertInvalid("[{\"s\":" + value + "}]", single(ValueType.BOOLEAN, false), ARRAY);
    }

    @Test
    void readsBothBooleanTokensAndAccountsTheirLiteralByteBudgets() throws Exception {
        RecordSchema schema = single(ValueType.BOOLEAN, false);
        assertEquals(List.of(new TypedRecord(schema, List.of(true)), new TypedRecord(schema, List.of(false))),
                read("[{\"s\":true},{\"s\":false}]", schema, ARRAY));
        assertEquals(true, read(bytes("[{\"s\":true}]"), schema, limits(4, 32, 64, 3), ARRAY).getFirst().get(0));
        assertThrows(IllegalArgumentException.class,
                () -> read(bytes("[{\"s\":false}]"), schema, limits(4, 32, 64, 3), ARRAY));
        assertThrows(IllegalArgumentException.class,
                () -> codec.write(new ByteArrayOutputStream(), schema, limits(4, 32, 64, 3), List.of(new TypedRecord(schema, List.of(false)))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "true", "null", "[]", "{}"})
    void requiresRealStringTokensForStrings(String value) {
        assertInvalid("[{\"s\":" + value + "}]", STRING, ARRAY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AAE", "AB==", "_-==", "AAE===", "AA\\nE=", "*"})
    void requiresCanonicalBase64Strings(String value) {
        assertInvalid("[{\"s\":\"" + value + "\"}]", single(ValueType.BINARY, false), ARRAY);
    }

    @Test
    void decodesCanonicalBase64WithoutConfusingEmptyAndNull() throws Exception {
        RecordSchema schema = single(ValueType.BINARY, true);
        List<TypedRecord> rows = read("[{\"s\":\"AAE=\"},{\"s\":\"\"},{\"s\":null}]", schema, ARRAY);
        assertArrayEquals(new byte[]{0, 1}, (byte[]) rows.get(0).get(0));
        assertArrayEquals(new byte[0], (byte[]) rows.get(1).get(0));
        assertNull(rows.get(2).get(0));
    }

    @Test
    void reusesStrictTemporalParsingRatherThanNormalizingInvalidDatesOrTimes() {
        for (var entry : List.of(new Object[]{ValueType.DATE, "2026-02-29"}, new Object[]{ValueType.TIME, "24:00:00"},
                new Object[]{ValueType.LOCAL_DATETIME, "2026-11-29T12:00:00Z"},
                new Object[]{ValueType.INSTANT, "2016-12-31T23:59:60Z"},
                new Object[]{ValueType.INSTANT, "2026-11-29T24:00:00Z"})) {
            assertInvalid("[{\"s\":\"" + entry[1] + "\"}]", single((ValueType) entry[0], false), ARRAY);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"[{}]", "[{\"S\":\"x\"}]", "[{\"other\":\"x\"}]", "[{\"s\":\"a\",\"s\":\"b\"}]", "[{\"s\":\"a\",\"\\u0073\":\"b\"}]", "[{\"s\":\"a\",\"extra\":null}]"})
    void rejectsMissingUnknownCaseChangedAndDuplicateFields(String input) {
        assertInvalid(input, STRING, ARRAY);
    }

    @Test
    void stillRequiresNullableFieldsToBePresent() {
        assertInvalid("[{}]", single(ValueType.STRING, true), ARRAY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "{}", "null", "[1]", "[null]", "[[]]", "[{\"s\":\"a\",}]", "[{\"s\":\"a\"},]", "[{'s':'a'}]", "[{s:\"a\"}]", "[{\"s\":\"a\"}]{}", "[{\"s\":\"a\"}][{\"s\":\"b\"}]", "[{\"s\":\"a\"},\"b\"]", "[{\"s\":\"a\"}", "/*comment*/[]", "[{\"s\":\"a\"}//comment\n]"})
    void rejectsInvalidArrayDocumentsWithoutLenientJacksonFeatures(String input) {
        assertInvalid(input, STRING, ARRAY);
    }

    @Test
    void acceptsEmptyArrayAndEmptyNdjsonButNotMissingArray() throws Exception {
        assertEquals(List.of(), read(" \n[ ]\r\n\t", STRING, ARRAY));
        assertEquals(List.of(), read("", STRING, NDJSON));
        assertEquals(List.of(), read("\n \t\r\n", STRING, NDJSON));
        assertEquals(0, codec.write(new ByteArrayOutputStream(), STRING, LIMITS, List.of()));
        assertInvalid("", STRING, ARRAY);
    }

    @Test
    void readsNdjsonWithBlankLinesCrlfAndEscapedLineBreaks() throws Exception {
        String input = "\r\n \t\n {\"s\":\"line\\n中文😀\"} \t\r\n\n{\"s\":\"last\"}";
        List<TypedRecord> rows = read(input, STRING, NDJSON);
        assertEquals(List.of("line\n中文😀", "last"), rows.stream().map(row -> row.get(0)).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}\n", "{\"s\":\"a\"} {\"s\":\"b\"}\n", "{\n\"s\":\"a\"}\n", "{\"s\":\r\n\"a\"}\n", "[{\"s\":\"a\"}]\n", "{\"s\":\"a\"}\r", "{\"s\":\"a\"}\r{\"s\":\"b\"}", "{\"s\":\"a\"}x", "{\"s\":\"a\"}\\n", "{\"s\":\"raw\nline\"}\n"})
    void rejectsMultipleRootsMultilineObjectsAndBareCrNdjson(String input) {
        assertInvalid(input, STRING, NDJSON);
    }

    @Test
    void doesNotDeliverAnObjectFromAnInvalidNdjsonLine() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> codec.read(stream("{\"s\":\"a\"} {}\n"), STRING, LIMITS, NDJSON,
                row -> calls.incrementAndGet()));
        assertEquals(0, calls.get());
    }

    @Test
    void acceptsBomOnlyAtTheFileBeginningAndIncludesItInTotalBudget() throws Exception {
        byte[] document = bytes("[{\"s\":\"a\"}]");
        byte[] bom = new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
        byte[] combined = concat(bom, document);
        assertEquals("a", read(combined, STRING, new RecordFileLimits(combined.length, 1, 1, document.length - 2), ARRAY).getFirst().get(0));
        assertThrows(IllegalArgumentException.class,
                () -> read(combined, STRING, new RecordFileLimits(combined.length - 1, 1, 1, document.length - 2), ARRAY));
        assertInvalid(" \ufeff[]", STRING, ARRAY);
        assertInvalid("[{\"s\":\"\ufeff\"}]", STRING, ARRAY);
        assertInvalid("[{\"s\":\"\\uFEFF\"}]", STRING, ARRAY);
        assertInvalid("{\"s\":\"a\"}\n\ufeff{\"s\":\"b\"}", STRING, NDJSON);
        assertEquals(1, read(concat(bom, bytes("{\"s\":\"a\"}\n")), STRING, LIMITS, NDJSON).size());
    }

    @Test
    void includesInitialBomInTheNdjsonPhysicalLineBudget() throws Exception {
        byte[] line = concat(new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, bytes("{\"s\":\"a\"}\n"));
        assertEquals(1, read(line, STRING, new RecordFileLimits(line.length, 1, 1, line.length), NDJSON).size());
        AtomicInteger delivered = new AtomicInteger();
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class,
                () -> codec.read(new ByteArrayInputStream(line), STRING,
                        new RecordFileLimits(line.length, 1, 1, line.length - 1), NDJSON,
                        row -> delivered.incrementAndGet())));
        assertEquals(0, delivered.get());
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class,
                () -> read(new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, STRING,
                        new RecordFileLimits(3, 1, 1, 2), NDJSON)));
    }

    @Test
    void rejectsMalformedUtf8OverlongSurrogateAndOutOfRangeSequences() {
        List<byte[]> invalid = List.of(new byte[]{(byte) 0x80}, new byte[]{(byte) 0xc0, (byte) 0xaf},
                new byte[]{(byte) 0xc2}, new byte[]{(byte) 0xe0, (byte) 0x80, (byte) 0x80},
                new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80}, new byte[]{(byte) 0xf0, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                new byte[]{(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, new byte[]{(byte) 0xf5, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                new byte[]{(byte) 0xe2, 0x28, (byte) 0xa1});
        for (byte[] sequence : invalid) {
            assertThrows(IllegalArgumentException.class, () -> read(concat(bytes("[{\"s\":\""), sequence, bytes("\"}]")), STRING, LIMITS, ARRAY));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\uD800", "\\uDC00", "\\uD800x", "\\uD800\\u0041", "\\uD800\\uD800", "\\uZZZZ", "\\x20", "\\", "raw\tcontrol", "raw\u0000control"})
    void rejectsUnpairedEscapedSurrogatesAndInvalidStringLexemes(String value) {
        assertInvalid("[{\"s\":\"" + value + "\"}]", STRING, ARRAY);
    }

    @Test
    void countsDecodedUtf8BytesRatherThanEscapedSourceCharacters() throws Exception {
        String pair = "[{\"s\":\"\\uD83D\\uDE00\"}]";
        assertEquals("😀", read(bytes(pair), STRING, limits(4, 64, 128, 2), ARRAY).getFirst().get(0));
        assertThrows(IllegalArgumentException.class, () -> read(bytes(pair), STRING, limits(3, 64, 128, 2), ARRAY));
        String escapes = "[{\"s\":\"\\u0061\\u0062\\u0063\\u0064\"}]";
        assertEquals("abcd", read(bytes(escapes), STRING, limits(4, 64, 128, 2), ARRAY).getFirst().get(0));
        assertEquals("中文", read(bytes("[{\"s\":\"中文\"}]"), STRING, limits(6, 64, 128, 2), ARRAY).getFirst().get(0));
        assertThrows(IllegalArgumentException.class, () -> read(bytes("[{\"s\":\"中文\"}]"), STRING, limits(5, 64, 128, 2), ARRAY));
    }

    @Test
    void stopsOversizedStringsBeforeTheEntireTokenOrRecordIsMaterialized() {
        for (var format : List.of(ARRAY, NDJSON)) {
            String prefix = (format == ARRAY ? "[" : "") + "{\"s\":\"";
            RepeatingInput input = new RepeatingInput(prefix, 'a');
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> codec.read(input, STRING, limits(16, 128, 1024, 2), format, row -> fail()));
            assertCode("JSON_FIELD_BYTES", failure);
            assertEquals(bytes(prefix).length + 17, input.reads);
        }
    }

    @Test
    void rejectsNestedContainersBeforeReadingDeepContent() {
        RepeatingInput input = new RepeatingInput("[{\"s\":", '[');
        assertCode("JSON_NESTED", assertThrows(IllegalArgumentException.class,
                () -> codec.read(input, STRING, LIMITS, ARRAY, row -> fail())));
        assertEquals(bytes("[{\"s\":").length + 1, input.reads);
    }

    @Test
    void enforcesExactRawObjectRecordBoundary() throws Exception {
        byte[] document = bytes("[{\"s\":\"\\u0061\"}]");
        int rawObject = document.length - 2;
        assertEquals("a", read(document, STRING, new RecordFileLimits(document.length, 1, 1, rawObject), ARRAY).getFirst().get(0));
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class,
                () -> read(document, STRING, new RecordFileLimits(document.length, 1, 1, rawObject - 1), ARRAY)));
    }

    @Test
    void includesNdjsonLineWhitespaceAndTerminatorsInRecordBudget() throws Exception {
        byte[] line = bytes(" \t{\"s\":\"a\"} \r\n");
        assertEquals("a", read(line, STRING, new RecordFileLimits(line.length, 1, 1, line.length), NDJSON).getFirst().get(0));
        AtomicInteger delivered = new AtomicInteger();
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class, () -> codec.read(new ByteArrayInputStream(line), STRING,
                new RecordFileLimits(line.length, 1, 1, line.length - 1), NDJSON, row -> delivered.incrementAndGet())));
        assertEquals(0, delivered.get());
        assertThrows(IllegalArgumentException.class,
                () -> read(bytes(" ".repeat(20) + "\n"), STRING, limits(1, 10, 32, 1), NDJSON));
    }

    @Test
    void totalByteBoundaryIncludesArraySyntaxAndTrailingWhitespace() throws Exception {
        byte[] exact = bytes(" \n[{\"s\":\"a\"}]\t ");
        RecordFileLimits limits = new RecordFileLimits(exact.length, 1, 1, exact.length - 4);
        assertEquals(1, read(exact, STRING, limits, ARRAY).size());
        AtomicInteger delivered = new AtomicInteger();
        assertCode("JSON_BYTES", assertThrows(IllegalArgumentException.class, () -> codec.read(
                new ByteArrayInputStream(concat(exact, bytes(" "))), STRING, limits, ARRAY, row -> delivered.incrementAndGet())));
        assertEquals(1, delivered.get());
    }

    @Test
    void checksRowLimitsBeforeParsingTheAdditionalObject() throws Exception {
        RecordFileLimits limits = limits(32, 128, 1024, 1);
        for (var format : List.of(ARRAY, NDJSON)) {
            String first = format == ARRAY ? "[{\"s\":\"a\"}," : "{\"s\":\"a\"}\n\n";
            CountingInput input = new CountingInput(bytes(first + "{\"s\":\"must not parse\"}" + (format == ARRAY ? "]" : "\n")));
            AtomicInteger delivered = new AtomicInteger();
            assertCode("JSON_ROWS", assertThrows(IllegalArgumentException.class,
                    () -> codec.read(input, STRING, limits, format, row -> delivered.incrementAndGet())));
            assertEquals(1, delivered.get());
            assertEquals(bytes(first).length + 1, input.position());
        }
    }

    @Test
    void validatesTheWholeRowBeforeCallingTheConsumer() {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("first", ValueType.STRING, false),
                new FieldDefinition("last", ValueType.INT64, false)));
        AtomicInteger delivered = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> codec.read(stream("[{\"first\":\"valid\",\"last\":\"wrong type\"}]"), schema,
                LIMITS, ARRAY, row -> delivered.incrementAndGet()));
        assertEquals(0, delivered.get());
    }

    @Test
    void preservesConsumerExceptionAndStopsBeforeTheNextRowOrDelimiter() {
        for (var format : List.of(ARRAY, NDJSON)) {
            String prefix = format == ARRAY ? "[{\"s\":\"first\"}" : "{\"s\":\"first\"}\n";
            String suffix = format == ARRAY ? ",{\"s\":\"unread\"}]" : "{\"s\":\"unread\"}\n";
            CountingInput input = new CountingInput(bytes(prefix + suffix));
            Exception stop = new Exception("consumer stop");
            Exception caught = assertThrows(Exception.class,
                    () -> codec.read(input, STRING, LIMITS, format, row -> { throw stop; }));
            assertSame(stop, caught);
            assertEquals(bytes(prefix).length, input.position());
            assertFalse(input.closed);
        }
    }

    @Test
    void streamsManyRowsWithoutReadingTheWholeArrayBeforeFirstCallback() throws Exception {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 500; i++) {
            if (i != 0) json.append(',');
            json.append("{\"s\":").append(i).append('}');
        }
        json.append(']');
        CountingInput input = new CountingInput(bytes(json.toString()));
        AtomicInteger rows = new AtomicInteger();
        long count = codec.read(input, single(ValueType.INT64, false), LIMITS, ARRAY, row -> {
            assertEquals((long) rows.getAndIncrement(), row.get(0));
            if (rows.get() == 1) assertEquals(bytes("[{\"s\":0}").length, input.position());
        });
        assertEquals(500, count);
        assertEquals(500, rows.get());
    }

    @Test
    void leavesBothCallerStreamsOpenAndDoesNotFlushThem() throws Exception {
        CountingInput input = new CountingInput(bytes("[{\"s\":\"x\"}]"));
        assertEquals(1, codec.read(input, STRING, LIMITS, ARRAY, row -> {}));
        assertFalse(input.closed);
        TrackedOutput output = new TrackedOutput();
        assertEquals(1, codec.write(output, STRING, LIMITS, List.of(new TypedRecord(STRING, List.of("x")))));
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void redactsInputAndOutputIoFailuresWithoutCauses() {
        String secret = "SYNTHETIC_SECRET_MUST_NOT_ESCAPE";
        IOException readFailure = assertThrows(IOException.class, () -> codec.read(new InputStream() {
            @Override public int read() throws IOException { throw new IOException(secret); }
        }, STRING, LIMITS, ARRAY, row -> fail()));
        assertEquals("JSON_IO", readFailure.getMessage());
        assertNull(readFailure.getCause());
        IOException writeFailure = assertThrows(IOException.class, () -> codec.write(new OutputStream() {
            @Override public void write(int value) throws IOException { throw new IOException(secret); }
        }, STRING, LIMITS, List.of()));
        assertEquals("JSON_IO", writeFailure.getMessage());
        assertNull(writeFailure.getCause());
        assertEquals(0, writeFailure.getSuppressed().length);
    }

    @Test
    void redactsJacksonErrorsInsteadOfReturningRawTokensFieldNamesOrSource() {
        String marker = "SYNTHETIC_SECRET_MUST_NOT_ESCAPE";
        for (String input : List.of("[{\"" + marker + "\":\"x\"}]", "[{\"s\":\"" + marker + "\",}]",
                "[{\"s\":\"\\q" + marker + "\"}]")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> read(input, STRING, ARRAY));
            assertTrue(failure.getMessage().matches("JSON_[A-Z_]+ [0-9]+ [0-9]+"));
            assertFalse(failure.getMessage().contains(marker));
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @Test
    void rejectsInvalidArgumentsAndSchemasBeforeReadingInput() {
        CountingInput input = new CountingInput(bytes("[]"));
        assertCode("JSON_ARGUMENT", assertThrows(IllegalArgumentException.class, () -> codec.read(input, null, LIMITS, ARRAY, row -> {})));
        assertThrows(IllegalArgumentException.class, () -> codec.read(null, STRING, LIMITS, ARRAY, row -> {}));
        assertThrows(IllegalArgumentException.class, () -> codec.read(input, STRING, null, ARRAY, row -> {}));
        assertThrows(IllegalArgumentException.class, () -> codec.read(input, STRING, LIMITS, null, row -> {}));
        assertThrows(IllegalArgumentException.class, () -> codec.read(input, STRING, LIMITS, ARRAY, null));
        assertCode("JSON_SCHEMA", assertThrows(IllegalArgumentException.class,
                () -> codec.read(input, new RecordSchema(List.of()), LIMITS, ARRAY, row -> {})));
        List<FieldDefinition> many = new ArrayList<>();
        for (int i = 0; i < 257; i++) many.add(new FieldDefinition("f" + i, ValueType.STRING, false));
        assertThrows(IllegalArgumentException.class, () -> codec.read(input, new RecordSchema(many), LIMITS, ARRAY, row -> {}));
        for (String name : List.of("long", "\ud800", "\ufeff")) {
            RecordSchema schema = new RecordSchema(List.of(new FieldDefinition(name, ValueType.STRING, false)));
            assertThrows(IllegalArgumentException.class, () -> codec.read(input, schema, limits(3, 32, 64, 1), ARRAY, row -> {}));
        }
        assertEquals(0, input.position());
        assertThrows(IllegalArgumentException.class, () -> codec.write(null, STRING, LIMITS, List.of()));
        assertThrows(IllegalArgumentException.class, () -> codec.write(new ByteArrayOutputStream(), null, LIMITS, List.of()));
        assertThrows(IllegalArgumentException.class, () -> codec.write(new ByteArrayOutputStream(), STRING, null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> codec.write(new ByteArrayOutputStream(), STRING, LIMITS, null));
    }

    @Test
    void supportsTheMaximumSchemaWidthWithoutBuildingAJsonTree() throws Exception {
        List<FieldDefinition> fields = new ArrayList<>();
        for (int i = 0; i < 256; i++) fields.add(new FieldDefinition("f" + i, ValueType.INT64, false));
        RecordSchema schema = new RecordSchema(fields);
        TypedRecord record = new TypedRecord(schema, Collections.nCopies(256, 1L));
        assertEquals(List.of(record), read(write(schema, List.of(record)), schema, LIMITS, ARRAY));
    }

    @Test
    void encodesAllControlCharactersAndValidSurrogatesWithoutLoss() throws Exception {
        StringBuilder value = new StringBuilder("\"\\/中文😀");
        for (char c = 0; c < 32; c++) value.append(c);
        TypedRecord record = new TypedRecord(STRING, List.of(value.toString()));
        byte[] encoded = write(STRING, List.of(record));
        assertEquals(List.of(record), read(encoded, STRING, LIMITS, ARRAY));
        assertFalse(new String(encoded, StandardCharsets.UTF_8).contains("\u0000"));
    }

    @Test
    void checksOutputFieldBytesBeforePublishingTheInvalidRow() {
        RecordFileLimits limits = limits(4, 128, 1024, 10);
        for (String value : List.of("abcde", "中文", "\ud800", "\udc00", "\ufeff")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertThrows(IllegalArgumentException.class,
                    () -> codec.write(output, STRING, limits, List.of(new TypedRecord(STRING, List.of(value)))));
            assertEquals("[", output.toString(StandardCharsets.UTF_8));
        }
        RecordSchema binary = single(ValueType.BINARY, false);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertCode("JSON_FIELD_BYTES", assertThrows(IllegalArgumentException.class,
                () -> codec.write(output, binary, limits, List.of(new TypedRecord(binary, List.of(new byte[]{0, 1, 2, 3}))))));
        assertEquals("[", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void acceptsExactOutputFieldAndRecordByteLimits() throws Exception {
        TypedRecord record = new TypedRecord(STRING, List.of("😀"));
        byte[] expected = write(STRING, List.of(record));
        ByteArrayOutputStream exact = new ByteArrayOutputStream();
        assertEquals(1, codec.write(exact, STRING, new RecordFileLimits(expected.length, 1, 4, expected.length - 2), List.of(record)));
        assertArrayEquals(expected, exact.toByteArray());
        ByteArrayOutputStream undersized = new ByteArrayOutputStream();
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class, () -> codec.write(undersized, STRING,
                new RecordFileLimits(expected.length, 1, 4, expected.length - 3), List.of(record))));
        assertEquals("[", undersized.toString(StandardCharsets.UTF_8));
    }

    @Test
    void reservesArrayClosingByteAndNeverPublishesPartOfAnOverBudgetRow() throws Exception {
        TypedRecord record = new TypedRecord(STRING, List.of("a"));
        byte[] expected = write(STRING, List.of(record));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertCode("JSON_BYTES", assertThrows(IllegalArgumentException.class, () -> codec.write(output, STRING,
                new RecordFileLimits(expected.length - 1, 1, 1, expected.length - 2), List.of(record))));
        assertEquals("[", output.toString(StandardCharsets.UTF_8));
        assertCode("JSON_BYTES", assertThrows(IllegalArgumentException.class,
                () -> codec.write(new ByteArrayOutputStream(), STRING, new RecordFileLimits(1, 1, 1, 1), List.of())));
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        assertEquals(0, codec.write(empty, STRING, new RecordFileLimits(2, 1, 1, 1), List.of()));
        assertEquals("[]", empty.toString(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsNullOrMismatchedRowsWithoutEmittingASeparator() throws Exception {
        TypedRecord first = new TypedRecord(STRING, List.of("ok"));
        TypedRecord wrong = new TypedRecord(single(ValueType.INT64, false), List.of(1L));
        for (TypedRecord invalid : Arrays.asList(null, wrong)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertCode("JSON_SCHEMA", assertThrows(IllegalArgumentException.class,
                    () -> codec.write(output, STRING, LIMITS, Arrays.asList(first, invalid))));
            assertEquals("[{\"s\":\"ok\"}", output.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void stopsOutputAtRowLimitWithoutConsumingTheExtraRecord() {
        AtomicInteger nextCalls = new AtomicInteger();
        Iterable<TypedRecord> endless = () -> new Iterator<>() {
            @Override public boolean hasNext() { return true; }
            @Override public TypedRecord next() { nextCalls.incrementAndGet(); return new TypedRecord(STRING, List.of("a")); }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertCode("JSON_ROWS", assertThrows(IllegalArgumentException.class,
                () -> codec.write(output, STRING, limits(4, 32, 128, 1), endless)));
        assertEquals(1, nextCalls.get());
        assertEquals("[{\"s\":\"a\"}", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void consumesAndWritesRowsIncrementallyInsteadOfCollectingTheIterable() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicInteger generated = new AtomicInteger();
        RecordSchema numbers = single(ValueType.INT64, false);
        Iterable<TypedRecord> records = () -> new Iterator<>() {
            @Override public boolean hasNext() { return generated.get() < 500; }
            @Override public TypedRecord next() {
                int value = generated.getAndIncrement();
                if (value > 0) assertTrue(output.size() >= bytes("[{\"s\":0}").length);
                return new TypedRecord(numbers, List.of((long) value));
            }
        };
        assertEquals(500, codec.write(output, numbers, LIMITS, records));
        assertEquals(500, read(output.toByteArray(), numbers, LIMITS, ARRAY).size());
    }

    @Test
    void deterministicUnicodeRoundTripsCoverMixedEscapesAndUtf8Widths() throws Exception {
        Random random = new Random(0x51afeL);
        int[] alphabet = {'a', '"', '\\', '\n', '\r', '\t', 0, 31, 0x7f, 0x80, 0x7ff, 0x800, 0x4e2d, 0x2028, 0x1f600, 0x10ffff};
        List<TypedRecord> records = new ArrayList<>();
        for (int row = 0; row < 200; row++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(100);
            for (int i = 0; i < length; i++) text.appendCodePoint(alphabet[random.nextInt(alphabet.length)]);
            records.add(new TypedRecord(STRING, List.of(text.toString())));
        }
        assertEquals(records, read(write(STRING, records), STRING, LIMITS, ARRAY));
    }

    @Test
    void keepsLegacyArrayOutputBytesForAllTypesNullsAndEscapes() throws Exception {
        TypedRecord record = new TypedRecord(ALL, List.of("中文\"\n", Long.MIN_VALUE,
                new BigDecimal("0.10000000000000000500"), true, new byte[]{0, 1},
                LocalDate.of(2024, 2, 29), LocalTime.of(23, 59, 59, 123456789),
                LocalDateTime.of(2026, 11, 29, 9, 0, 0, 123456789), Instant.parse("2026-11-29T09:00:00.123456789Z")));
        TypedRecord nulls = new TypedRecord(ALL, Collections.nCopies(ALL.size(), null));
        String expected = "[{\"text\":\"中文\\\"\\n\",\"number\":-9223372036854775808,"
                + "\"money\":0.10000000000000000500,\"flag\":true,\"bytes\":\"AAE=\","
                + "\"date\":\"2024-02-29\",\"time\":\"23:59:59.123456789\","
                + "\"local\":\"2026-11-29T09:00:00.123456789\",\"instant\":\"2026-11-29T09:00:00.123456789Z\"},"
                + "{\"text\":null,\"number\":null,\"money\":null,\"flag\":null,\"bytes\":null,"
                + "\"date\":null,\"time\":null,\"local\":null,\"instant\":null}]";
        assertArrayEquals(bytes(expected), write(ALL, List.of(record, nulls)));
        assertArrayEquals(bytes(expected), pushWrite(ALL, List.of(record, nulls)));
    }

    @Test
    void pushesEachRowBeforeReturningAndFinishesOnlyOnce() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
        assertEquals("[", output.toString(StandardCharsets.UTF_8));
        assertEquals(0, writer.rowsWritten());
        writer.write(new TypedRecord(STRING, List.of("first")));
        assertEquals("[{\"s\":\"first\"}", output.toString(StandardCharsets.UTF_8));
        assertEquals(1, writer.rowsWritten());
        writer.write(new TypedRecord(STRING, List.of("中文😀")));
        assertEquals(2, writer.rowsWritten());
        assertEquals(2, writer.finish());
        byte[] completed = output.toByteArray();
        assertEquals(2, writer.finish());
        assertCode("JSON_FINISHED", assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(STRING, List.of("late")))));
        assertEquals(2, writer.finish());
        assertArrayEquals(completed, output.toByteArray());
        assertEquals(List.of("first", "中文😀"), read(completed, STRING, LIMITS, ARRAY).stream().map(row -> row.get(0)).toList());
    }

    @Test
    void finishesAnEmptyArrayAtExactlyTwoBytesWithoutClosingOrFlushing() throws Exception {
        TrackedOutput output = new TrackedOutput();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, new RecordFileLimits(2, 1, 1, 1));
        assertEquals(0, writer.finish());
        assertEquals(0, writer.finish());
        assertEquals("[]", output.toString(StandardCharsets.UTF_8));
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void rejectsPushArgumentsSchemaAndMissingArrayBudgetBeforeWriting() {
        TrackedOutput output = new TrackedOutput();
        assertCode("JSON_ARGUMENT", assertThrows(IllegalArgumentException.class, () -> codec.beginWrite(null, STRING, LIMITS)));
        assertCode("JSON_ARGUMENT", assertThrows(IllegalArgumentException.class, () -> codec.beginWrite(output, null, LIMITS)));
        assertCode("JSON_ARGUMENT", assertThrows(IllegalArgumentException.class, () -> codec.beginWrite(output, STRING, null)));
        assertCode("JSON_SCHEMA", assertThrows(IllegalArgumentException.class,
                () -> codec.beginWrite(output, new RecordSchema(List.of()), LIMITS)));
        RecordSchema invalidName = new RecordSchema(List.of(new FieldDefinition("\ud800", ValueType.STRING, false)));
        assertCode("JSON_SCHEMA", assertThrows(IllegalArgumentException.class, () -> codec.beginWrite(output, invalidName, LIMITS)));
        assertCode("JSON_BYTES", assertThrows(IllegalArgumentException.class,
                () -> codec.beginWrite(output, STRING, new RecordFileLimits(1, 1, 1, 1))));
        assertEquals(0, output.size());
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void pushBudgetCountsOpeningCommaAndReservedClosingBytes(int rows) throws Exception {
        List<TypedRecord> records = Collections.nCopies(rows, new TypedRecord(STRING, List.of("a")));
        byte[] expected = write(STRING, records);
        RecordFileLimits exactLimits = new RecordFileLimits(expected.length, rows, 1, 9);
        ByteArrayOutputStream exact = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWrite(exact, STRING, exactLimits);
        for (TypedRecord record : records) writer.write(record);
        assertEquals(rows, writer.finish());
        assertArrayEquals(expected, exact.toByteArray());
        assertEquals(expected.length, exact.size());

        ByteArrayOutputStream tooSmall = new ByteArrayOutputStream();
        JsonRecordCodec.Writer failed = codec.beginWrite(tooSmall, STRING,
                new RecordFileLimits(expected.length - 1, rows, 1, 9));
        for (int i = 0; i < rows - 1; i++) failed.write(records.get(i));
        byte[] before = tooSmall.toByteArray();
        assertCode("JSON_BYTES", assertThrows(IllegalArgumentException.class, () -> failed.write(records.getLast())));
        assertArrayEquals(before, tooSmall.toByteArray());
        assertFailedWriter(failed, tooSmall, rows - 1);
    }

    @Test
    void rowOverflowPermanentlyFailsPushWriterWithoutClosingPartialArray() throws Exception {
        TrackedOutput output = new TrackedOutput();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, limits(4, 32, 128, 1));
        TypedRecord record = new TypedRecord(STRING, List.of("a"));
        writer.write(record);
        assertEquals("JSON_ROWS 2 0", assertThrows(IllegalArgumentException.class, () -> writer.write(record)).getMessage());
        assertFailedWriter(writer, output, 1);
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void invalidPushSchemasFailWithoutWritingACommaAndCannotResume() throws Exception {
        TypedRecord wrong = new TypedRecord(single(ValueType.INT64, false), List.of(1L));
        for (TypedRecord record : Arrays.asList(null, wrong)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
            writer.write(new TypedRecord(STRING, List.of("a")));
            assertCode("JSON_SCHEMA", assertThrows(IllegalArgumentException.class, () -> writer.write(record)));
            assertEquals("[{\"s\":\"a\"}", output.toString(StandardCharsets.UTF_8));
            assertFailedWriter(writer, output, 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"abcde", "中文", "\ud800", "\udc00", "﻿"})
    void invalidPushValuesLatchFailureBeforePublishingASeparator(String value) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, limits(4, 128, 1024, 10));
        writer.write(new TypedRecord(STRING, List.of("a")));
        assertThrows(IllegalArgumentException.class, () -> writer.write(new TypedRecord(STRING, List.of(value))));
        assertEquals("[{\"s\":\"a\"}", output.toString(StandardCharsets.UTF_8));
        assertFailedWriter(writer, output, 1);
    }

    @Test
    void encodedPushRecordLimitLatchesFailureBeforePublishingASeparator() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, limits(4, 10, 1024, 10));
        writer.write(new TypedRecord(STRING, List.of("a")));
        assertCode("JSON_RECORD_BYTES", assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(STRING, List.of("abc")))));
        assertEquals("[{\"s\":\"a\"}", output.toString(StandardCharsets.UTF_8));
        assertFailedWriter(writer, output, 1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 10, 11, 15})
    void partialPushIoFailureIsRedactedAndCannotBeFinishedOrRetried(int failAfter) throws Exception {
        FailingOutput output = new FailingOutput(failAfter);
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
        TypedRecord record = new TypedRecord(STRING, List.of("a"));
        IOException failure;
        long completed;
        if (failAfter < 10) {
            failure = assertThrows(IOException.class, () -> writer.write(record));
            completed = 0;
        } else {
            writer.write(record);
            failure = assertThrows(IOException.class, () -> writer.write(record));
            completed = 1;
        }
        assertEquals("JSON_IO", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(completed, writer.rowsWritten());
        byte[] before = output.bytes.toByteArray();
        output.failAfter = Integer.MAX_VALUE;
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class, writer::finish));
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class, () -> writer.write(record)));
        assertArrayEquals(before, output.bytes.toByteArray());
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void failedClosingBracketCannotBeRetriedAsACompletedArray() throws Exception {
        FailingOutput output = new FailingOutput(10);
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
        writer.write(new TypedRecord(STRING, List.of("a")));
        IOException failure = assertThrows(IOException.class, writer::finish);
        assertEquals("JSON_IO", failure.getMessage());
        assertNull(failure.getCause());
        byte[] before = output.bytes.toByteArray();
        output.failAfter = Integer.MAX_VALUE;
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class, writer::finish));
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(STRING, List.of("a")))));
        assertEquals(1, writer.rowsWritten());
        assertArrayEquals(before, output.bytes.toByteArray());
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void openingBracketIoFailureDoesNotReturnAWriterOrCloseTheStream() {
        FailingOutput output = new FailingOutput(0);
        IOException failure = assertThrows(IOException.class, () -> codec.beginWrite(output, STRING, LIMITS));
        assertEquals("JSON_IO", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, output.bytes.size());
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    @Test
    void uncheckedOutputFailureAlsoPreventsFurtherWritesAndFinish() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        OutputStream output = new OutputStream() {
            @Override public void write(int value) {
                if (calls.getAndIncrement() > 0) throw new IllegalStateException("synthetic output failure");
            }
        };
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
        assertThrows(IllegalStateException.class, () -> writer.write(new TypedRecord(STRING, List.of("a"))));
        int afterFailure = calls.get();
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class, writer::finish));
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(STRING, List.of("a")))));
        assertEquals(0, writer.rowsWritten());
        assertEquals(afterFailure, calls.get());
    }

    @Test
    void connectsTheReaderCallbackToThePushWriterWithoutCollectingRows() throws Exception {
        String document = "[{\"s\":\"中文😀\"},{\"s\":\"line\\nnext\"},{\"s\":\"\"}]";
        TrackedOutput output = new TrackedOutput();
        CountingInput input = new CountingInput(bytes(document));
        JsonRecordCodec.Writer writer = codec.beginWrite(output, STRING, LIMITS);
        AtomicInteger delivered = new AtomicInteger();
        assertEquals(3, codec.read(input, STRING, LIMITS, ARRAY, row -> {
            int before = output.size();
            writer.write(row);
            assertTrue(output.size() > before);
            assertEquals(delivered.incrementAndGet(), writer.rowsWritten());
        }));
        assertEquals(3, writer.finish());
        assertEquals(read(document, STRING, ARRAY), read(output.toByteArray(), STRING, LIMITS, ARRAY));
        assertFalse(input.closed);
        assertFalse(output.closed);
        assertFalse(output.flushed);
    }

    private void assertFailedWriter(JsonRecordCodec.Writer writer, ByteArrayOutputStream output, long completed) {
        byte[] before = output.toByteArray();
        assertEquals(completed, writer.rowsWritten());
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class, writer::finish));
        assertCode("JSON_FAILED", assertThrows(IllegalArgumentException.class,
                () -> writer.write(new TypedRecord(STRING, List.of("a")))));
        assertArrayEquals(before, output.toByteArray());
        assertEquals(completed, writer.rowsWritten());
    }

    private byte[] pushWrite(RecordSchema schema, List<TypedRecord> records) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        JsonRecordCodec.Writer writer = codec.beginWrite(output, schema, LIMITS);
        for (TypedRecord record : records) writer.write(record);
        assertEquals(records.size(), writer.finish());
        return output.toByteArray();
    }

    private static final class FailingOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int failAfter;
        private boolean closed;
        private boolean flushed;

        private FailingOutput(int failAfter) { this.failAfter = failAfter; }

        @Override public void write(int value) throws IOException {
            if (bytes.size() >= failAfter) throw new IOException("SYNTHETIC_SECRET_MUST_NOT_ESCAPE");
            bytes.write(value);
        }
        @Override public void close() { closed = true; }
        @Override public void flush() { flushed = true; }
    }

    private static RecordSchema single(ValueType type, boolean nullable) {
        return new RecordSchema(List.of(new FieldDefinition("s", type, nullable)));
    }

    private static RecordFileLimits limits(int field, int record, long total, long rows) {
        return new RecordFileLimits(total, rows, field, record);
    }

    private byte[] write(RecordSchema schema, List<TypedRecord> rows) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(rows.size(), codec.write(output, schema, LIMITS, rows));
        return output.toByteArray();
    }

    private List<TypedRecord> read(String input, RecordSchema schema, JsonRecordCodec.InputFormat format) throws Exception {
        return read(bytes(input), schema, LIMITS, format);
    }

    private List<TypedRecord> read(byte[] input, RecordSchema schema, RecordFileLimits limits,
                                   JsonRecordCodec.InputFormat format) throws Exception {
        List<TypedRecord> rows = new ArrayList<>();
        long count = codec.read(new ByteArrayInputStream(input), schema, limits, format, rows::add);
        assertEquals(rows.size(), count);
        return rows;
    }

    private void assertInvalid(String input, RecordSchema schema, JsonRecordCodec.InputFormat format) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> read(input, schema, format));
        assertTrue(failure.getMessage().startsWith("JSON_"), failure.getMessage());
        assertNull(failure.getCause());
    }

    private static void assertCode(String code, IllegalArgumentException failure) {
        assertTrue(failure.getMessage().startsWith(code + " "), failure.getMessage());
        assertNull(failure.getCause());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static InputStream stream(String value) {
        return new ByteArrayInputStream(bytes(value));
    }

    private static byte[] concat(byte[]... values) {
        int length = Arrays.stream(values).mapToInt(value -> value.length).sum();
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static final class RepeatingInput extends InputStream {
        private final byte[] prefix;
        private final int repeated;
        private int reads;

        private RepeatingInput(String prefix, int repeated) {
            this.prefix = bytes(prefix);
            this.repeated = repeated;
        }

        @Override public int read() {
            int index = reads++;
            return index < prefix.length ? prefix[index] & 0xff : repeated;
        }
    }

    private static final class CountingInput extends ByteArrayInputStream {
        private boolean closed;
        private CountingInput(byte[] bytes) { super(bytes); }
        private int position() { return pos; }
        @Override public void close() { closed = true; }
    }

    private static final class TrackedOutput extends ByteArrayOutputStream {
        private boolean closed;
        private boolean flushed;
        @Override public void close() { closed = true; }
        @Override public void flush() { flushed = true; }
    }
}
