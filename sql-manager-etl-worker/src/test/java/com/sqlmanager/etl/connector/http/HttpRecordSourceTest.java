package com.sqlmanager.etl.connector.http;

import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Offline source tests: fake DNS and transport only; no socket, server or global policy changes. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class HttpRecordSourceTest {
    private static final String ORIGIN = "https://api.example.test";
    private static final String PRIVATE_MARKER = "SYNTHETIC_PRIVATE_VALUE";
    private static final String URL = ORIGIN + "/" + PRIVATE_MARKER + "?api_key=" + PRIVATE_MARKER;
    private static final long WAIT_SECONDS = 8;
    private static final RecordSchema IDS = new RecordSchema(List.of(
            new FieldDefinition("id", ValueType.INT64, false)));

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void preservesExactTypedValuesIncludingBomDecimalScaleBinaryAndNanoseconds(FileRecordSource.Format format)
            throws Exception {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("id", ValueType.INT64, false),
                FieldDefinition.decimal("decimal", false, 38, 4),
                new FieldDefinition("flag", ValueType.BOOLEAN, false),
                new FieldDefinition("text", ValueType.STRING, false),
                new FieldDefinition("binary", ValueType.BINARY, false),
                new FieldDefinition("day", ValueType.DATE, false),
                new FieldDefinition("clock", ValueType.TIME, false),
                new FieldDefinition("local", ValueType.LOCAL_DATETIME, false),
                new FieldDefinition("instant", ValueType.INSTANT, false),
                new FieldDefinition("optional", ValueType.STRING, true)));
        TypedRecord expected = new TypedRecord(schema, Arrays.asList(
                Long.MIN_VALUE, new BigDecimal("999999999999999999999999999999.1200"), true,
                "汉字,\n\"quoted\"", new byte[]{0, -1, 10, 127}, LocalDate.of(2024, 2, 29),
                LocalTime.of(23, 59, 59, 123456789),
                LocalDateTime.of(2026, 11, 29, 10, 20, 30, 987654321),
                Instant.parse("2026-11-29T10:20:30.123456789Z"), null));
        // Independent wire fixtures, not a codec-write/codec-read round trip.
        String json = "{\"id\":-9223372036854775808,\"decimal\":999999999999999999999999999999.1200,"
                + "\"flag\":true,\"text\":\"汉字,\\n\\\"quoted\\\"\",\"binary\":\"AP8Kfw==\","
                + "\"day\":\"2024-02-29\",\"clock\":\"23:59:59.123456789\","
                + "\"local\":\"2026-11-29T10:20:30.987654321\","
                + "\"instant\":\"2026-11-29T10:20:30.123456789Z\",\"optional\":null}";
        byte[] data;
        if (format == FileRecordSource.Format.XLSX) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            com.sqlmanager.etl.connector.file.ExcelXlsxCodec.writeRows(out,
                    List.of("id", "decimal", "flag", "text", "binary", "day", "clock", "local", "instant", "optional"),
                    List.of(Arrays.asList(
                            "-9223372036854775808", "999999999999999999999999999999.1200", "true",
                            "汉字,\n\"quoted\"", "AP8Kfw==", "2024-02-29", "23:59:59.123456789",
                            "2026-11-29T10:20:30.987654321", "2026-11-29T10:20:30.123456789Z", null)));
            data = out.toByteArray();
        } else {
            data = bytes("\ufeff" + switch (format) {
                case CSV -> "id,decimal,flag,text,binary,day,clock,local,instant,optional\r\n"
                        + "-9223372036854775808,999999999999999999999999999999.1200,true,"
                        + "\"汉字,\n\"\"quoted\"\"\",AP8Kfw==,2024-02-29,23:59:59.123456789,"
                        + "2026-11-29T10:20:30.987654321,2026-11-29T10:20:30.123456789Z,\\N\r\n";
                case JSON_ARRAY -> "[" + json + "]";
                case NDJSON -> json + "\n";
                case XLSX -> throw new AssertionError();
            });
        }
        FakeTransport transport = fake(data, Map.of("Content-Length", List.of(Integer.toString(data.length))));
        HttpRecordSource source = source(transport, format, schema, data.length);
        List<TypedRecord> rows = readAndClose(source);
        assertEquals(List.of(expected), rows);
        assertEquals(4, ((BigDecimal) rows.getFirst().get("decimal")).scale());
        assertArrayEquals(new byte[]{0, -1, 10, 127}, (byte[]) rows.getFirst().get("binary"));
        assertNull(rows.getFirst().get("optional"));
        assertEquals(1, transport.opens.get());
        assertEquals(1, transport.executions.get());
        assertArrayEquals(new byte[]{8, 8, 8, 8}, transport.target.get().pinnedAddresses().getFirst().getAddress());
        assertTrue(transport.timeoutMillis.get() >= 1 && transport.timeoutMillis.get() <= 10_000);
        assertEquals(1, transport.response.closes.get());
        assertEquals(1, transport.closes.get());
    }

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void followsSameOriginNextPagesAndClosesEachResponseBeforeOpeningTheNext(FileRecordSource.Format format)
            throws Exception {
        byte[] first = oneId(format);
        byte[] second = idPage(format, 2);
        SequenceTransport transport = new SequenceTransport(
                page(first, "</page/2>; rel=next"), page(second, ""));
        AtomicInteger resolutions = new AtomicInteger();
        HttpRecordSource source = new HttpRecordSource(ORIGIN + "/orders?page=1", IDS,
                RecordFileLimits.defaults(), format, first.length + second.length, 2,
                policy(resolutions), new HookProbe(), afterSeconds(20), transport);
        assertEquals(List.of(new TypedRecord(IDS, List.of(1L)), new TypedRecord(IDS, List.of(2L))),
                readAndClose(source));
        assertEquals(List.of(ORIGIN + "/orders?page=1", ORIGIN + "/page/2"), transport.urls);
        assertEquals(List.of(0, 1), transport.openCloseCounts);
        assertEquals(2, resolutions.get(), "Every page must independently authorize and pin DNS");
        assertEquals(2, transport.opens.get());
        assertEquals(2, transport.executions.get());
        assertEquals(2, transport.closedResponses());
        assertEquals(2, transport.closes.get());
    }

    @Test
    void legacyOnePageContractIgnoresEvenMalformedLinkHeaders() throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data, Map.of("Link", List.of("not a valid Link")));
        assertEquals(List.of(new TypedRecord(IDS, List.of(1L))),
                readAndClose(source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length)));
        assertEquals(1, transport.opens.get());
    }

    @Test
    void sharedAggregateByteBudgetProbesAtMostOneByteBeyondRemainingBudget() throws Exception {
        byte[] first = oneId(FileRecordSource.Format.JSON_ARRAY);
        byte[] second = idPage(FileRecordSource.Format.JSON_ARRAY, 2);
        SequenceTransport transport = new SequenceTransport(
                page(first, "</page/2>; rel=next"), page(second, ""));
        List<TypedRecord> delivered = new ArrayList<>();
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(),
                first.length + second.length - 1, 2)) {
            assertSafeCode("HTTP_BODY_LIMIT", assertThrows(IOException.class, () -> source.read(delivered::add)));
            assertEquals(2, transport.opens.get());
            assertEquals(first.length, transport.inputBytes(0));
            assertEquals(second.length, transport.inputBytes(1));
            assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), delivered);
        }
    }

    @Test
    void contentLengthOnLaterPageCannotExceedAggregateRemainingBudget() throws Exception {
        byte[] first = oneId(FileRecordSource.Format.JSON_ARRAY);
        byte[] second = idPage(FileRecordSource.Format.JSON_ARRAY, 2);
        TestResponse next = new TestResponse(200,
                Map.of("Content-Length", List.of(Integer.toString(second.length))), new TrackingBody(second));
        SequenceTransport transport = new SequenceTransport(page(first, "</page/2>; rel=next"), next);
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(),
                first.length + second.length - 1, 2)) {
            assertSafeCode("HTTP_BODY_LIMIT", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, next.bodyRequests.get());
            assertEquals(0, transport.inputBytes(1));
        }
    }

    @Test
    void sharedAggregateRowBudgetRejectsSecondPageBeforeDeliveringExcessRow() throws Exception {
        byte[] first = oneId(FileRecordSource.Format.JSON_ARRAY);
        byte[] second = idPage(FileRecordSource.Format.JSON_ARRAY, 2);
        RecordFileLimits limits = new RecordFileLimits(4096, 1, 1024, 4096);
        SequenceTransport transport = new SequenceTransport(
                page(first, "</page/2>; rel=next"), page(second, ""));
        List<TypedRecord> delivered = new ArrayList<>();
        try (HttpRecordSource source = pagedSource(transport, limits, 4096, 2)) {
            assertThrows(RecordSource.LimitExceeded.class, () -> source.read(delivered::add));
            assertEquals(2, transport.opens.get());
            assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), delivered);
        }
    }

    @Test
    void duplicateBodyFailsWithoutRequestingAnotherPage() throws Exception {
        byte[] body = oneId(FileRecordSource.Format.JSON_ARRAY);
        SequenceTransport transport = new SequenceTransport(
                page(body, "</page/2>; rel=next"), page(body, ""));
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(), body.length * 3L, 4)) {
            assertSafeCode("HTTP_PAGE_DUPLICATE_BODY", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(2, transport.opens.get());
        }
    }

    @Test
    void pageCycleFailsBeforeRepeatingARequest() throws Exception {
        byte[] first = oneId(FileRecordSource.Format.JSON_ARRAY);
        byte[] second = idPage(FileRecordSource.Format.JSON_ARRAY, 2);
        SequenceTransport transport = new SequenceTransport(
                page(first, "</page/2>; rel=next"), page(second, "</orders?page=1>; rel=next"));
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(), 4096, 4)) {
            assertSafeCode("HTTP_PAGE_CYCLE", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(2, transport.opens.get());
        }
    }

    @Test
    void maxPagesFailsInsteadOfSilentlyTruncatingAPaginatedRead() throws Exception {
        SequenceTransport transport = new SequenceTransport(
                page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next"),
                page(idPage(FileRecordSource.Format.JSON_ARRAY, 2), "</page/3>; rel=next"));
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(), 4096, 2)) {
            assertSafeCode("HTTP_PAGE_LIMIT", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(2, transport.opens.get());
            assertEquals(2, transport.executions.get());
        }
    }

    @Test
    void laterPageRateLimitFailsWithoutRetryOrReadingErrorBody() throws Exception {
        TestResponse rateLimit = new TestResponse(429, Map.of("Retry-After", List.of("1")),
                new TrackingBody(bytes(PRIVATE_MARKER)));
        SequenceTransport transport = new SequenceTransport(
                page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next"), rateLimit);
        try (HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(), 4096, 4)) {
            assertSafeCode("HTTP_STATUS", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(2, transport.executions.get());
            assertEquals(0, rateLimit.bodyRequests.get());
        }
    }

    @Test
    void pageCloseFailurePreventsNextRequestAndRemainsSticky() throws Exception {
        TestResponse first = page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next");
        first.closeFailure = new IOException(PRIVATE_MARKER);
        SequenceTransport transport = new SequenceTransport(first);
        HttpRecordSource source = pagedSource(transport, RecordFileLimits.defaults(), 4096, 2);
        assertSafeCode("HTTP_CLOSE_FAILED", assertThrows(IOException.class, () -> source.read(row -> { })));
        assertSafeCode("HTTP_CLOSE_FAILED", assertThrows(IOException.class, source::close));
        assertEquals(1, transport.opens.get());
        assertEquals(1, transport.closes.get());
        assertGuardsStopped(source);
    }

    @Test
    void nextPageDnsRebindingIsDeniedBeforeOpeningAnotherTransport() throws Exception {
        SequenceTransport transport = new SequenceTransport(
                page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next"));
        AtomicInteger resolutions = new AtomicInteger();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host ->
                new InetAddress[]{resolutions.incrementAndGet() == 1 ? publicAddress()
                        : InetAddress.getByAddress(new byte[]{127, 0, 0, 1})});
        try (HttpRecordSource source = new HttpRecordSource(ORIGIN + "/orders?page=1", IDS,
                RecordFileLimits.defaults(), FileRecordSource.Format.JSON_ARRAY, 4096, 2,
                policy, new HookProbe(), afterSeconds(20), transport)) {
            assertSafe(assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(2, resolutions.get());
            assertEquals(1, transport.opens.get());
        }
    }

    @Test
    void cancellationBetweenPagesPreventsAnotherRequest() throws Exception {
        SequenceTransport transport = new SequenceTransport(
                page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next"));
        HookProbe hooks = new HookProbe();
        HttpRecordSource source = new HttpRecordSource(ORIGIN + "/orders?page=1", IDS,
                RecordFileLimits.defaults(), FileRecordSource.Format.JSON_ARRAY, 4096, 2,
                policy(new AtomicInteger()), hooks, afterSeconds(20), transport);
        try {
            assertHalt(FailureCode.CANCELLED, assertThrows(ExecutionHooks.Halt.class,
                    () -> source.read(row -> hooks.rejection.set(FailureCode.CANCELLED))));
            assertEquals(1, transport.opens.get());
        } finally {
            cleanup(source, null);
        }
    }

    @Test
    void originalDeadlineStillCancelsABlockedLaterPageAndJoinsGuards() throws Exception {
        BlockingPoint body = new BlockingPoint();
        SequenceTransport transport = new SequenceTransport(
                page(oneId(FileRecordSource.Format.JSON_ARRAY), "</page/2>; rel=next"),
                new TestResponse(200, Map.of(), new BlockingBody(body)));
        HttpRecordSource source = new HttpRecordSource(ORIGIN + "/orders?page=1", IDS,
                RecordFileLimits.defaults(), FileRecordSource.Format.JSON_ARRAY, 4096, 2,
                policy(new AtomicInteger()), new HookProbe(), afterSeconds(2), transport);
        ReadAttempt read = new ReadAttempt(source, row -> { });
        try {
            body.awaitEntered();
            assertSafeCode("HTTP_DEADLINE", failure(SQLTimeoutException.class, read));
            assertEquals(2, transport.opens.get());
            assertTrue(transport.cancellations.get() >= 1);
        } finally {
            cleanup(source, read, body);
        }
    }

    @Test
    void csvNullTokenAndItsQuotedLiteralRemainDistinct() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("value", ValueType.STRING, true)));
        byte[] data = bytes("value\n\\N\n\"\\N\"\n");
        List<TypedRecord> rows = readAndClose(source(fake(data), FileRecordSource.Format.CSV, schema, data.length));
        assertEquals(2, rows.size());
        assertNull(rows.getFirst().get(0));
        assertEquals("\\N", rows.get(1).get(0));
    }

    @ParameterizedTest
    @EnumSource(value = FileRecordSource.Format.class, names = {"JSON_ARRAY", "NDJSON"})
    void emptyJsonWithLongSchemaNameDoesNotShrinkParserBudgetsToTinyHttpLimit(FileRecordSource.Format format)
            throws Exception {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("identifier_" + "n".repeat(256), ValueType.INT64, false)));
        byte[] data = bytes(format == FileRecordSource.Format.JSON_ARRAY ? "[]" : "\n");
        assertTrue(schema.field(0).name().length() > data.length);
        assertTrue(readAndClose(source(fake(data), format, schema, data.length)).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void actualBodyExactlyAtMaxBytesSucceedsWithoutContentLength(FileRecordSource.Format format) throws Exception {
        byte[] data = oneId(format);
        FakeTransport transport = fake(data);
        List<TypedRecord> rows = readAndClose(source(transport, format, IDS, data.length));
        assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), rows);
        TrackingBody body = (TrackingBody) transport.response.input;
        assertEquals(data.length, body.bytesRead.get());
        assertTrue(body.eof.get(), "Successful read must prove real EOF");
    }

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void oneExtraActualByteFailsAndDoesNotReadBeyondTheSingleByteProbe(FileRecordSource.Format format)
            throws Exception {
        byte[] valid = oneId(format);
        for (int extra : new int[]{1, 64}) {
            byte[] data = concat(valid, bytes(" ".repeat(extra)));
            FakeTransport transport = fake(data);
            try (HttpRecordSource source = source(transport, format, IDS, valid.length)) {
                assertSafe(assertThrows(IOException.class, () -> source.read(row -> { })));
                assertEquals(valid.length + 1, ((TrackingBody) transport.response.input).bytesRead.get());
                assertNoReplay(source, transport);
            }
        }
    }

    @Test
    void missingExactAndWhitespacePaddedContentLengthsAreAccepted() throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        for (List<String> lengths : List.of(List.<String>of(), List.of(Integer.toString(data.length)),
                List.of(" " + data.length + "\t"))) {
            FakeTransport transport = fake(data, Map.of("Content-Length", lengths));
            assertEquals(1, readAndClose(source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length)).size());
        }
        FakeTransport empty = fake(new byte[0], Map.of("Content-Length", List.of("0")));
        assertTrue(readAndClose(source(empty, FileRecordSource.Format.NDJSON, IDS, 1)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "-1", "+2", "2, 2", "2.0", "1e1", "NaN",
            "9223372036854775808", "10000000000000000000", "2\r\nprivate", PRIVATE_MARKER})
    void invalidContentLengthFailsBeforeOpeningBodyWithOnlySafeDiagnostics(String value) throws Exception {
        FakeTransport transport = fake(bytes("[]"), Map.of("Content-Length", List.of(value)));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
            assertSafeCode("HTTP_CONTENT_LENGTH", assertThrows(IOException.class,
                    () -> source.read(row -> fail("Invalid headers must not deliver rows"))));
            assertEquals(0, transport.response.bodyRequests.get());
            assertNoReplay(source, transport);
        }
    }

    @Test
    void duplicateContentLengthIsRejectedEvenWhenAllValuesAgree() throws Exception {
        for (List<String> lengths : List.of(List.of("2", "2"), List.of("2", "3"))) {
            FakeTransport transport = fake(bytes("[]"), Map.of("Content-Length", lengths));
            try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
                assertSafeCode("HTTP_CONTENT_LENGTH", assertThrows(IOException.class, () -> source.read(row -> { })));
                assertEquals(0, transport.response.bodyRequests.get());
            }
        }
    }

    @Test
    void contentLengthAboveHttpBudgetIsRejectedWithoutReadingAnyBodyByte() throws Exception {
        FakeTransport transport = fake(bytes("[]"), Map.of("Content-Length", List.of("3")));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 2)) {
            assertSafeCode("HTTP_BODY_LIMIT", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, transport.response.bodyRequests.get());
            assertEquals(0, ((TrackingBody) transport.response.input).bytesRead.get());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void contentLengthMustMatchActualEofEvenAfterARowWasDelivered(int delta) throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data, Map.of("Content-Length", List.of(Integer.toString(data.length + delta))));
        List<TypedRecord> rows = new ArrayList<>();
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length + 8)) {
            assertSafeCode("HTTP_BODY_LENGTH", assertThrows(IOException.class, () -> source.read(rows::add)));
            assertEquals(1, rows.size());
            assertEquals(data.length, ((TrackingBody) transport.response.input).bytesRead.get());
            assertTrue(((TrackingBody) transport.response.input).eof.get());
            assertNoReplay(source, transport);
        }
    }

    @Test
    void zeroContentLengthCannotTurnANonemptyResponseIntoSuccessfulEof() throws Exception {
        byte[] data = oneId(FileRecordSource.Format.NDJSON);
        FakeTransport transport = fake(data, Map.of("Content-Length", List.of("0")));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.NDJSON, IDS, data.length)) {
            assertSafeCode("HTTP_BODY_LENGTH", assertThrows(IOException.class, () -> source.read(row -> { })));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101, 201, 202, 204, 206, 301, 302, 303, 307, 308,
            400, 401, 403, 404, 429, 500, 502, 503})
    void onlyStatus200IsAcceptedWithoutRedirectOrStatusRetry(int status) throws Exception {
        FakeTransport transport = new FakeTransport(new TestResponse(status,
                Map.of("Location", List.of(ORIGIN + "/redirect?cursor=" + PRIVATE_MARKER),
                        "Retry-After", List.of("0")), new TrackingBody(oneId(FileRecordSource.Format.JSON_ARRAY))));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 128)) {
            assertSafeCode("HTTP_STATUS", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, transport.response.bodyRequests.get());
            assertNoReplay(source, transport);
        }
        assertEquals(1, transport.opens.get());
        assertEquals(1, transport.executions.get());
    }

    @Test
    void transportIoFailureIsSanitizedWithoutRetryOrRetainingItsCause() throws Exception {
        FakeTransport transport = fake(bytes("[]"));
        transport.executeFailure = new IOException(URL, new IOException(PRIVATE_MARKER));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
            assertSafeCode("HTTP_TRANSPORT_IO", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertNoReplay(source, transport);
        }
        assertEquals(0, transport.response.closes.get());
        assertEquals(1, transport.closes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "IDENTITY", " identity\t"})
    void explicitIdentityContentEncodingIsAcceptedWithoutTransformingTheBody(String value) throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data, Map.of("Content-Encoding", List.of(value)));
        assertEquals(1, readAndClose(source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length)).size());
        assertEquals(data.length, ((TrackingBody) transport.response.input).bytesRead.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "br", "deflate", "", "identity, gzip", "gzip, identity",
            "identity, identity", PRIVATE_MARKER})
    void compressedOrAmbiguousContentEncodingIsRejectedBeforeReadingBody(String value) throws Exception {
        FakeTransport transport = fake(bytes("[]"), Map.of("Content-Encoding", List.of(value)));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
            assertSafeCode("HTTP_CONTENT_ENCODING", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, transport.response.bodyRequests.get());
        }
    }

    @Test
    void duplicateIdentityHeadersAreNotTreatedAsASingleIdentityEncoding() throws Exception {
        FakeTransport transport = fake(bytes("[]"), Map.of("Content-Encoding", List.of("identity", "identity")));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
            assertSafeCode("HTTP_CONTENT_ENCODING", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, transport.response.bodyRequests.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"chunked", "CHUNKED", " chunked\t"})
    void oneChunkedTransferEncodingWithoutContentLengthIsAllowed(String value) throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data, Map.of("Transfer-Encoding", List.of(value)));
        assertEquals(1, readAndClose(source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length)).size());
    }

    @Test
    void conflictingDuplicateAndUnsupportedTransferEncodingsFailClosed() throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        List<Map<String, List<String>>> headers = List.of(
                Map.of("Transfer-Encoding", List.of("chunked"), "Content-Length", List.of(Integer.toString(data.length))),
                Map.of("Transfer-Encoding", List.of("chunked"), "Content-Length", List.of("0")),
                Map.of("Transfer-Encoding", List.of("chunked", "chunked")),
                Map.of("Transfer-Encoding", List.of("chunked, chunked")),
                Map.of("Transfer-Encoding", List.of("gzip, chunked")),
                Map.of("Transfer-Encoding", List.of("identity")),
                Map.of("Transfer-Encoding", List.of("")),
                Map.of("Transfer-Encoding", List.of(PRIVATE_MARKER)));
        for (Map<String, List<String>> header : headers) {
            FakeTransport transport = fake(data, header);
            try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length)) {
                assertSafeCode("HTTP_TRANSFER_ENCODING", assertThrows(IOException.class, () -> source.read(row -> { })));
                assertEquals(0, transport.response.bodyRequests.get());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = FileRecordSource.Format.class, names = {"CSV", "JSON_ARRAY", "NDJSON"})
    void malformedTailFailsAfterEarlierRowAndCannotBeReplayed(FileRecordSource.Format format) throws Exception {
        byte[] data = bytes(switch (format) {
            case CSV -> "id\n1\n\"" + PRIVATE_MARKER;
            case JSON_ARRAY -> "[{\"id\":1}] " + PRIVATE_MARKER;
            case NDJSON -> "{\"id\":1}\n{\"id\":";
            case XLSX -> throw new AssertionError();
        });
        FakeTransport transport = fake(data);
        List<TypedRecord> rows = new ArrayList<>();
        try (HttpRecordSource source = source(transport, format, IDS, data.length)) {
            assertSafe(assertThrows(IllegalArgumentException.class, () -> source.read(rows::add)));
            assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), rows);
            assertNoReplay(source, transport);
        }
    }

    @ParameterizedTest
    @EnumSource(value = FileRecordSource.Format.class, names = {"CSV", "JSON_ARRAY", "NDJSON"})
    void malformedUtf8NeverBecomesReplacementCharacters(FileRecordSource.Format format) throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("text", ValueType.STRING, false)));
        byte[] invalid = {(byte) 0xc3, 0x28};
        byte[] data = switch (format) {
            case CSV -> concat(bytes("text\n"), invalid, bytes("\n"));
            case JSON_ARRAY -> concat(bytes("[{\"text\":\""), invalid, bytes("\"}]"));
            case NDJSON -> concat(bytes("{\"text\":\""), invalid, bytes("\"}\n"));
            case XLSX -> throw new AssertionError();
        };
        FakeTransport transport = fake(data);
        AtomicInteger rows = new AtomicInteger();
        try (HttpRecordSource source = source(transport, format, schema, data.length)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> source.read(row -> rows.incrementAndGet()));
            assertSafe(failure);
            String expected = format == FileRecordSource.Format.CSV ? "CSV_UTF8 " : "JSON_UTF8 ";
            assertTrue(failure.getMessage().startsWith(expected), "UTF-8 must be rejected with a safe codec code");
            assertEquals(0, rows.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = FileRecordSource.Format.class, names = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rowLimitStopsBeforeDeliveringSecondRow(FileRecordSource.Format format) throws Exception {
        byte[] data = bytes(switch (format) {
            case CSV -> "id\n1\n2\n";
            case JSON_ARRAY -> "[{\"id\":1},{\"id\":2}]";
            case NDJSON -> "{\"id\":1}\n{\"id\":2}\n";
            case XLSX -> throw new AssertionError();
        });
        FakeTransport transport = fake(data);
        List<TypedRecord> rows = new ArrayList<>();
        RecordFileLimits limits = new RecordFileLimits(4096, 1, 1024, 4096);
        try (HttpRecordSource source = source(transport, format, IDS, limits, data.length,
                policy(new AtomicInteger()), new HookProbe(), afterSeconds(20))) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> source.read(rows::add));
            assertSafe(failure);
            assertTrue(failure.getMessage().startsWith(format == FileRecordSource.Format.CSV ? "CSV_ROWS " : "JSON_ROWS "),
                    "The row budget, not a smaller parser byte budget, must reject this row");
            assertEquals(List.of(new TypedRecord(IDS, List.of(1L))), rows);
            assertNoReplay(source, transport);
        }
    }

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void consumerCheckedExceptionIsPropagatedByIdentity(FileRecordSource.Format format) throws Exception {
        byte[] data = oneId(format);
        FakeTransport transport = fake(data);
        IOException expected = new IOException("CONSUMER_REJECTED");
        AtomicInteger calls = new AtomicInteger();
        try (HttpRecordSource source = source(transport, format, IDS, data.length)) {
            Exception actual = assertThrows(Exception.class, () -> source.read(row -> {
                calls.incrementAndGet();
                throw expected;
            }));
            assertSame(expected, actual);
            assertEquals(0, actual.getSuppressed().length);
            assertEquals(1, calls.get());
            assertNoReplay(source, transport);
        }
    }

    @ParameterizedTest
    @EnumSource(FileRecordSource.Format.class)
    void consumerRuntimeExceptionIsNotWrappedOrSwallowed(FileRecordSource.Format format) throws Exception {
        byte[] data = oneId(format);
        FakeTransport transport = fake(data);
        RuntimeException expected = new IllegalArgumentException("CONSUMER_REJECTED");
        try (HttpRecordSource source = source(transport, format, IDS, data.length)) {
            assertSame(expected, assertThrows(RuntimeException.class, () -> source.read(row -> { throw expected; })));
            assertNoReplay(source, transport);
        }
    }

    @Test
    void successfulReadIsSingleAttemptEvenBeforeClose() throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length);
        try (source) {
            source.read(row -> { });
            assertNoReplay(source, transport);
        }
        source.close();
        assertGuardsStopped(source);
        assertNoReplay(source, transport);
    }

    @Test
    void constructorAndUnopenedRepeatedCloseNeverResolveOrOpenTransport() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        FakeTransport transport = fake(bytes("[]"));
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 2, policy(resolutions), new HookProbe(), afterSeconds(20));
        assertEquals(0, resolutions.get());
        assertEquals(0, transport.opens.get());
        source.close();
        source.close();
        assertSafeCode("HTTP_SOURCE_STATE", assertThrows(IOException.class, () -> source.read(row -> { })));
        assertEquals(0, resolutions.get());
        assertEquals(0, transport.opens.get());
        assertEquals(0, transport.executions.get());
        assertGuardsStopped(source);
    }

    @Test
    void missingBodyFailsWithSafeCodeAndStillClosesBothOwners() throws Exception {
        FakeTransport transport = new FakeTransport(new TestResponse(200, Map.of(), null));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 32)) {
            assertSafeCode("HTTP_BODY_MISSING", assertThrows(IOException.class, () -> source.read(row -> { })));
        }
        assertEquals(1, transport.response.closes.get());
        assertEquals(1, transport.closes.get());
    }

    @Test
    void resolverFailureIsSanitizedBeforeTransportCreation() throws Exception {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            throw new UnknownHostException(URL + PRIVATE_MARKER);
        });
        FakeTransport transport = fake(bytes("[]"));
        try (HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 32, policy, new HookProbe(), afterSeconds(20))) {
            assertSafeCode("HTTP_ENDPOINT_REJECTED", assertThrows(IOException.class, () -> source.read(row -> { })));
            assertEquals(0, transport.opens.get());
            assertEquals(0, transport.executions.get());
        }
    }

    @Test
    void expiredAbsoluteDeadlineRejectsBeforeDnsOrTransport() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        FakeTransport transport = fake(bytes("[]"));
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 32, policy(resolutions), new HookProbe(), System.nanoTime() - 1);
        try {
            assertSafeCode("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, () -> source.read(row -> { })));
            assertEquals(0, resolutions.get());
            assertEquals(0, transport.opens.get());
            assertSafeCode("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, null);
        }
    }

    @Test
    void blockedDnsTimesOutAndLateResolverReturnCannotOpenTransport() throws Exception {
        BlockingPoint resolver = new BlockingPoint();
        FakeTransport transport = fake(bytes("[]"));
        HttpEndpointPolicy policy = blockingPolicy(resolver);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 32, policy, new HookProbe(), afterSeconds(3));
        ReadAttempt read = new ReadAttempt(source, row -> fail("DNS timeout must not deliver rows"));
        try {
            resolver.awaitEntered();
            assertSafeCode("HTTP_DEADLINE", failure(SQLTimeoutException.class, read));
            assertEquals(1L, resolver.exited.getCount(), "Read must stop without waiting for the resolver");
            assertEquals(0, transport.opens.get());
            resolver.release();
            resolver.awaitExited();
            joinThread(resolver.owner.get());
            assertEquals(0, transport.opens.get(), "A late authorized target must remain unusable");
            assertEquals(0, transport.executions.get());
            assertSafeCode("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, resolver);
        }
    }

    @Test
    void cancelledDnsCannotSendHttpEvenWhenResolverIgnoresInterruptAndLaterReturns() throws Exception {
        BlockingPoint resolver = new BlockingPoint();
        HookProbe hooks = new HookProbe();
        FakeTransport transport = fake(bytes("[]"));
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 32, blockingPolicy(resolver), hooks, afterSeconds(20));
        ReadAttempt read = new ReadAttempt(source, row -> fail("Cancelled DNS must not deliver rows"));
        try {
            resolver.awaitEntered();
            hooks.rejection.set(FailureCode.CANCELLED);
            assertHalt(FailureCode.CANCELLED, failure(ExecutionHooks.Halt.class, read));
            assertEquals(1L, resolver.exited.getCount());
            assertEquals(0, transport.opens.get());
            resolver.release();
            resolver.awaitExited();
            joinThread(resolver.owner.get());
            assertEquals(0, transport.opens.get());
            assertEquals(0, transport.executions.get());
            assertHalt(FailureCode.CANCELLED, assertThrows(ExecutionHooks.Halt.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, resolver);
        }
    }

    @ParameterizedTest
    @EnumSource(BlockingStage.class)
    void absoluteDeadlineIndependentlyCancelsBlockedExecuteOrBody(BlockingStage stage) throws Exception {
        BlockingPoint blocked = new BlockingPoint();
        FakeTransport transport = blockingTransport(stage, blocked);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 128, policy(new AtomicInteger()), new HookProbe(), afterSeconds(3));
        ReadAttempt read = new ReadAttempt(source, row -> fail("Blocked I/O must not deliver rows"));
        try {
            blocked.awaitEntered();
            await(transport.cancelled, "The absolute deadline must cancel the active transport");
            assertSafeCode("HTTP_DEADLINE", failure(SQLTimeoutException.class, read));
            assertTrue(transport.wasCancelled.get());
            assertEquals(1, transport.executions.get());
            assertSafeCode("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, blocked);
        }
    }

    @ParameterizedTest
    @MethodSource("remoteStops")
    void remoteHaltCancelsActiveTransportAndPreservesItsExactCode(BlockingStage stage, FailureCode code)
            throws Exception {
        BlockingPoint blocked = new BlockingPoint();
        FakeTransport transport = blockingTransport(stage, blocked);
        HookProbe hooks = new HookProbe();
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 128, policy(new AtomicInteger()), hooks, afterSeconds(20));
        ReadAttempt read = new ReadAttempt(source, row -> fail("A halted source must not deliver rows"));
        try {
            blocked.awaitEntered();
            hooks.rejection.set(code);
            await(transport.cancelled, "Remote Halt must cancel the active transport without caller close");
            assertHalt(code, failure(ExecutionHooks.Halt.class, read));
            assertEquals(1, transport.opens.get());
            assertEquals(1, transport.executions.get());
            assertHalt(code, assertThrows(ExecutionHooks.Halt.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, blocked);
        }
    }

    @Test
    void blockingAdmissionHookCannotDisableIndependentDeadlineCancellation() throws Exception {
        BlockingPoint body = new BlockingPoint();
        BlockingPoint hook = new BlockingPoint();
        HookProbe hooks = new HookProbe();
        hooks.blockPeriodicCheck = hook;
        FakeTransport transport = blockingTransport(BlockingStage.BODY, body);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), 128, policy(new AtomicInteger()), hooks, afterSeconds(3));
        ReadAttempt read = new ReadAttempt(source, row -> fail("Timed-out body must not deliver rows"));
        try {
            body.awaitEntered();
            hook.awaitEntered();
            await(transport.cancelled, "A blocked MAY_WRITE check must not stall the deadline guard");
            assertSafeCode("HTTP_DEADLINE", failure(SQLTimeoutException.class, read));
            assertEquals(1L, hook.exited.getCount(), "Deadline must act while the hook is still blocked");
            hook.release();
            hook.awaitExited();
            assertSafeCode("HTTP_DEADLINE", assertThrows(SQLTimeoutException.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, body, hook);
        }
    }

    @Test
    void successfulReadAndCloseStopBothGuardsAndAllFurtherMayWriteChecks() throws Exception {
        BlockingPoint consumer = new BlockingPoint();
        HookProbe hooks = new HookProbe();
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), data.length, policy(new AtomicInteger()), hooks, afterSeconds(20));
        ReadAttempt read = new ReadAttempt(source, row -> consumer.awaitRelease());
        try {
            consumer.awaitEntered();
            await(hooks.periodicChecked, "The admission guard must actually have checked MAY_WRITE");
            assertNotNull(guard(source, "deadlineGuard"));
            assertNotNull(guard(source, "admissionGuard"));
            assertTrue(guard(source, "deadlineGuard").isAlive());
            assertTrue(guard(source, "admissionGuard").isAlive());
            consumer.release();
            read.assertSuccess();
            source.close();
            assertGuardsStopped(source);
            int checksAfterClose = hooks.checks.get();
            int cancelsAfterClose = transport.cancellations.get();
            hooks.forbidFurtherChecks.set(true);
            assertFalse(hooks.checkedAfterClose.await(1, TimeUnit.SECONDS), "Closed source must not send MAY_WRITE");
            assertEquals(checksAfterClose, hooks.checks.get());
            assertEquals(cancelsAfterClose, transport.cancellations.get());
            source.close();
            assertEquals(checksAfterClose, hooks.checks.get());
        } finally {
            cleanup(source, read, consumer);
        }
    }

    @Test
    void closeCannotPretendSuccessWhenAdmissionGuardFailsToStopAndFailureStaysSticky() throws Exception {
        BlockingPoint consumer = new BlockingPoint();
        BlockingPoint hook = new BlockingPoint();
        HookProbe hooks = new HookProbe();
        hooks.blockPeriodicCheck = hook;
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS,
                RecordFileLimits.defaults(), data.length, policy(new AtomicInteger()), hooks, afterSeconds(20));
        ReadAttempt read = new ReadAttempt(source, row -> consumer.awaitRelease());
        try {
            consumer.awaitEntered();
            hook.awaitEntered();
            consumer.release();
            read.assertSuccess();
            assertSafeCode("HTTP_GUARD_ACTIVE", assertThrows(IOException.class, source::close));
            assertTrue(guard(source, "admissionGuard").isAlive(), "The test hook must still hold that guard");
            assertSafeCode("HTTP_GUARD_ACTIVE", assertThrows(IOException.class, source::close));
            assertEquals(1, transport.response.closes.get());
            assertEquals(1, transport.closes.get());
            hook.release();
            hook.awaitExited();
            joinThread(guard(source, "admissionGuard"));
            assertSafeCode("HTTP_GUARD_ACTIVE", assertThrows(IOException.class, source::close));
            assertGuardsStopped(source);
        } finally {
            cleanup(source, read, consumer, hook);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"response", "transport", "both"})
    void closeFailureCannotBeReportedAsSuccessAndDoesNotSkipOtherCleanup(String failingOwner) throws Exception {
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        FakeTransport transport = fake(data);
        if (!"transport".equals(failingOwner)) transport.response.closeFailure = new IOException(URL);
        if (!"response".equals(failingOwner)) transport.closeFailure = new IOException(PRIVATE_MARKER);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, data.length);
        try {
            source.read(row -> { });
            assertSafeCode("HTTP_CLOSE_FAILED", assertThrows(IOException.class, source::close));
            assertSafeCode("HTTP_CLOSE_FAILED", assertThrows(IOException.class, source::close));
            assertEquals(1, transport.response.closes.get());
            assertEquals(1, transport.closes.get());
            assertGuardsStopped(source);
        } finally {
            cleanup(source, null);
        }
    }

    @ParameterizedTest
    @EnumSource(BlockingStage.class)
    void concurrentSecondReadIsRejectedAndClosingIncompleteReadCannotSucceed(BlockingStage stage) throws Exception {
        BlockingPoint blocked = new BlockingPoint();
        FakeTransport transport = blockingTransport(stage, blocked);
        HttpRecordSource source = source(transport, FileRecordSource.Format.JSON_ARRAY, IDS, 128);
        ReadAttempt read = new ReadAttempt(source, row -> fail("An incomplete source must not deliver rows"));
        try {
            blocked.awaitEntered();
            assertNoReplay(source, transport);
            assertSafeCode("HTTP_SOURCE_INCOMPLETE", assertThrows(IOException.class, source::close));
            assertSafeCode("HTTP_SOURCE_INCOMPLETE", failure(IOException.class, read));
            assertTrue(transport.wasCancelled.get());
            assertGuardsStopped(source);
            assertNoReplay(source, transport);
        } finally {
            cleanup(source, read, blocked);
        }
    }

    private static Stream<Arguments> remoteStops() {
        return Arrays.stream(BlockingStage.values()).flatMap(stage -> Stream.of(
                FailureCode.CANCELLED, FailureCode.LEASE_LOST, FailureCode.ADMISSION_DENIED)
                .map(code -> Arguments.of(stage, code)));
    }

    private static HttpRecordSource source(FakeTransport transport, FileRecordSource.Format format,
                                           RecordSchema schema, long maxBytes) {
        return source(transport, format, schema, RecordFileLimits.defaults(), maxBytes,
                policy(new AtomicInteger()), new HookProbe(), afterSeconds(20));
    }

    private static HttpRecordSource source(FakeTransport transport, FileRecordSource.Format format,
                                           RecordSchema schema, RecordFileLimits limits, long maxBytes,
                                           HttpEndpointPolicy policy, ExecutionHooks hooks, long deadline) {
        return new HttpRecordSource(URL, schema, limits, format, maxBytes, policy, hooks, deadline, transport);
    }

    private static HttpRecordSource pagedSource(SequenceTransport transport, RecordFileLimits limits,
                                                long maxBytes, int maxPages) {
        return pagedSource(transport, FileRecordSource.Format.JSON_ARRAY, IDS, limits, maxBytes, maxPages);
    }

    private static HttpRecordSource pagedSource(SequenceTransport transport, FileRecordSource.Format format,
                                                RecordSchema schema, RecordFileLimits limits,
                                                long maxBytes, int maxPages) {
        return new HttpRecordSource(ORIGIN + "/orders?page=1", schema, limits, format, maxBytes, maxPages,
                policy(new AtomicInteger()), new HookProbe(), afterSeconds(20), transport);
    }

    private static TestResponse page(byte[] body, String link) {
        Map<String, List<String>> headers = link.isEmpty() ? Map.of() : Map.of("Link", List.of(link));
        return new TestResponse(200, headers, new TrackingBody(body));
    }

    private static byte[] idPage(FileRecordSource.Format format, long id) {
        if (format == FileRecordSource.Format.XLSX) {
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                com.sqlmanager.etl.connector.file.ExcelXlsxCodec.writeRows(out, List.of("id"), List.of(List.of(id)));
                return out.toByteArray();
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        }
        return bytes(switch (format) {
            case CSV -> "id\n" + id + "\n";
            case JSON_ARRAY -> "[{\"id\":" + id + "}]";
            case NDJSON -> "{\"id\":" + id + "}\n";
            case XLSX -> throw new AssertionError();
        });
    }

    private static HttpEndpointPolicy policy(AtomicInteger resolutions) {
        return new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            resolutions.incrementAndGet();
            return new InetAddress[]{publicAddress()};
        });
    }

    private static HttpEndpointPolicy blockingPolicy(BlockingPoint resolver) {
        return new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            resolver.awaitRelease();
            // Deliberately return an authorized address even after interruption/cancellation.
            return new InetAddress[]{publicAddress()};
        });
    }

    private static InetAddress publicAddress() throws UnknownHostException {
        return InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
    }

    private static long afterSeconds(long seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    private static List<TypedRecord> readAndClose(HttpRecordSource source) throws Exception {
        List<TypedRecord> rows = new ArrayList<>();
        try (source) {
            source.read(rows::add);
        }
        assertGuardsStopped(source);
        return rows;
    }

    private static void assertNoReplay(HttpRecordSource source, FakeTransport transport) {
        assertSafeCode("HTTP_SOURCE_STATE", assertThrows(IOException.class,
                () -> source.read(row -> fail("A repeated source read must not deliver rows"))));
        assertEquals(1, transport.opens.get());
        assertEquals(1, transport.executions.get());
    }

    private static void assertHalt(FailureCode expected, ExecutionHooks.Halt failure) {
        assertEquals(expected, failure.code());
        assertSafeCode(expected.name(), failure);
    }

    private static void assertSafeCode(String expected, Throwable failure) {
        assertSafe(failure);
        assertTrue(expected.equals(failure.getMessage()), "Failure must expose only the expected safe code");
    }

    private static void assertSafe(Throwable failure) {
        String message = failure.getMessage();
        assertTrue(message != null && message.matches(
                        "(?:HTTP_[A-Z_]+|(?:CSV|JSON)_(?:[A-Z_]+|UTF8)(?: [0-9]+ [0-9]+)?|CANCELLED|LEASE_LOST|ADMISSION_DENIED)"),
                "Failure must contain only a safe code and optional row/column numbers");
        assertTrue(failure.getCause() == null, "Source diagnostics must not retain a raw cause");
        assertEquals(0, failure.getSuppressed().length, "Source diagnostics must not retain raw suppressed failures");
        assertFalse(failure.toString().contains(ORIGIN), "Failure must not expose the request origin");
        assertFalse(failure.toString().contains(PRIVATE_MARKER), "Failure must not expose query or body content");
    }

    private static <T extends Throwable> T failure(Class<T> expectedType, ReadAttempt read) throws InterruptedException {
        Throwable actual = read.awaitFailure();
        assertTrue(expectedType.isInstance(actual), "Read must fail with the expected terminal failure type");
        return expectedType.cast(actual);
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        assertTrue(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), message);
    }

    private static Thread guard(HttpRecordSource source, String name) throws ReflectiveOperationException {
        Field field = HttpRecordSource.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Thread) field.get(source);
    }

    private static void assertGuardsStopped(HttpRecordSource source) throws ReflectiveOperationException {
        for (String name : List.of("deadlineGuard", "admissionGuard")) {
            Thread thread = guard(source, name);
            assertTrue(thread == null || !thread.isAlive(), "Source close must join both guards");
        }
    }

    private static void joinThread(Thread thread) throws InterruptedException {
        if (thread == null) return;
        thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertFalse(thread.isAlive(), "A test-owned or source-owned thread must not leak");
    }

    private static void cleanup(HttpRecordSource source, ReadAttempt read, BlockingPoint... blocked) throws Exception {
        // Release all test-owned blockers first, even when an assertion has already failed.
        for (BlockingPoint point : blocked) point.release();
        try {
            source.close();
        } catch (Exception ignored) {
            // Terminal read/close failures are asserted explicitly in the test, not reclassified as success here.
        }
        List<Executable> checks = new ArrayList<>();
        if (read != null) checks.add(() -> joinThread(read.thread));
        for (BlockingPoint point : blocked) {
            checks.add(() -> joinThread(point.owner.get()));
            checks.add(() -> assertFalse(point.expired.get(), "A test blocker must be released explicitly"));
        }
        checks.add(() -> joinThread(guard(source, "deadlineGuard")));
        checks.add(() -> joinThread(guard(source, "admissionGuard")));
        assertAll("All asynchronous work must terminate", checks);
    }

    private static FakeTransport fake(byte[] data) {
        return fake(data, Map.of());
    }

    private static FakeTransport fake(byte[] data, Map<String, List<String>> headers) {
        return new FakeTransport(new TestResponse(200, headers, new TrackingBody(data)));
    }

    private static FakeTransport blockingTransport(BlockingStage stage, BlockingPoint point) {
        if (stage == BlockingStage.BODY) {
            return new FakeTransport(new TestResponse(200, Map.of(), new BlockingBody(point)));
        }
        FakeTransport transport = fake(bytes("[]"));
        transport.executeBlock = point;
        return transport;
    }

    private static byte[] oneId(FileRecordSource.Format format) {
        return idPage(format, 1L);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    private enum BlockingStage { EXECUTE, BODY }

    private static final class SequenceTransport implements HttpRecordSource.TransportFactory {
        private final List<TestResponse> responses;
        private final List<String> urls = new ArrayList<>();
        private final List<Integer> openCloseCounts = new ArrayList<>();
        private final AtomicInteger opens = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger cancellations = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private final List<TestResponse> openedResponses = new ArrayList<>();

        private SequenceTransport(TestResponse... responses) {
            this.responses = List.of(responses);
        }

        @Override
        public HttpRecordSource.Transport open(HttpEndpointPolicy.ValidatedTarget target, int timeoutMillis)
                throws IOException {
            int index = opens.getAndIncrement();
            if (index >= responses.size()) throw new IOException(PRIVATE_MARKER);
            TestResponse response = responses.get(index);
            openedResponses.add(response);
            urls.add(target.uri().toString());
            openCloseCounts.add(closedResponses());
            return new HttpRecordSource.Transport() {
                @Override
                public PinnedHttpTransport.Response execute() {
                    executions.incrementAndGet();
                    return response;
                }

                @Override
                public void cancel() {
                    cancellations.incrementAndGet();
                    if (response.input instanceof BlockingBody body) body.abort();
                }

                @Override
                public void close() {
                    closes.incrementAndGet();
                }
            };
        }

        private int closedResponses() {
            return openedResponses.stream().mapToInt(response -> response.closes.get()).sum();
        }

        private long inputBytes(int index) {
            return ((TrackingBody) responses.get(index).input).bytesRead.get();
        }

    }

    private static final class FakeTransport implements HttpRecordSource.Transport, HttpRecordSource.TransportFactory {
        private final TestResponse response;
        private final AtomicInteger opens = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger cancellations = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private final AtomicInteger timeoutMillis = new AtomicInteger();
        private final AtomicReference<HttpEndpointPolicy.ValidatedTarget> target = new AtomicReference<>();
        private final AtomicBoolean wasCancelled = new AtomicBoolean();
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private volatile BlockingPoint executeBlock;
        private volatile IOException executeFailure;
        private volatile IOException closeFailure;

        private FakeTransport(TestResponse response) {
            this.response = response;
        }

        @Override
        public HttpRecordSource.Transport open(HttpEndpointPolicy.ValidatedTarget target, int timeoutMillis) {
            opens.incrementAndGet();
            this.target.set(target);
            this.timeoutMillis.set(timeoutMillis);
            return this;
        }

        @Override
        public PinnedHttpTransport.Response execute() throws IOException {
            executions.incrementAndGet();
            if (executeBlock != null) executeBlock.awaitRelease();
            if (wasCancelled.get()) throw new IOException(PRIVATE_MARKER);
            if (executeFailure != null) throw executeFailure;
            return response;
        }

        @Override
        public void cancel() {
            cancellations.incrementAndGet();
            wasCancelled.set(true);
            cancelled.countDown();
            if (executeBlock != null) executeBlock.release();
            if (response.input instanceof BlockingBody body) body.abort();
        }

        @Override
        public void close() throws IOException {
            closes.incrementAndGet();
            if (closeFailure != null) throw closeFailure;
        }
    }

    private static final class TestResponse implements PinnedHttpTransport.Response {
        private final int status;
        private final Map<String, List<String>> headers = new HashMap<>();
        private final InputStream input;
        private final AtomicInteger bodyRequests = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private volatile IOException closeFailure;

        private TestResponse(int status, Map<String, List<String>> headers, InputStream input) {
            this.status = status;
            headers.forEach((name, values) -> this.headers.put(name.toLowerCase(Locale.ROOT), List.copyOf(values)));
            this.input = input;
        }

        @Override
        public int statusCode() {
            return status;
        }

        @Override
        public List<String> headerValues(String name) {
            return headers.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
        }

        @Override
        public InputStream body() {
            bodyRequests.incrementAndGet();
            return input;
        }

        @Override
        public void close() throws IOException {
            closes.incrementAndGet();
            if (input != null) input.close();
            if (closeFailure != null) throw closeFailure;
        }
    }

    private static final class TrackingBody extends ByteArrayInputStream {
        private final AtomicInteger bytesRead = new AtomicInteger();
        private final AtomicBoolean eof = new AtomicBoolean();

        private TrackingBody(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read() {
            int value = super.read();
            if (value < 0) eof.set(true);
            else bytesRead.incrementAndGet();
            return value;
        }

        @Override
        public synchronized int read(byte[] bytes, int offset, int length) {
            int count = super.read(bytes, offset, length);
            if (count < 0) eof.set(true);
            else bytesRead.addAndGet(count);
            return count;
        }
    }

    private static final class BlockingBody extends InputStream {
        private final BlockingPoint point;
        private final AtomicBoolean aborted = new AtomicBoolean();

        private BlockingBody(BlockingPoint point) {
            this.point = point;
        }

        @Override
        public int read() throws IOException {
            return read(new byte[1], 0, 1);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            point.awaitRelease();
            if (aborted.get()) throw new IOException(PRIVATE_MARKER);
            return -1;
        }

        private void abort() {
            aborted.set(true);
            point.release();
        }

        @Override
        public void close() {
            abort();
        }
    }

    private static final class HookProbe implements ExecutionHooks {
        private final AtomicInteger checks = new AtomicInteger();
        private final AtomicReference<FailureCode> rejection = new AtomicReference<>();
        private final AtomicBoolean forbidFurtherChecks = new AtomicBoolean();
        private final CountDownLatch periodicChecked = new CountDownLatch(1);
        private final CountDownLatch checkedAfterClose = new CountDownLatch(1);
        private volatile BlockingPoint blockPeriodicCheck;

        @Override
        public void checkMayWrite() throws Exception {
            int count = checks.incrementAndGet();
            if (forbidFurtherChecks.get()) checkedAfterClose.countDown();
            if (count > 1) {
                periodicChecked.countDown();
                if (blockPeriodicCheck != null) blockPeriodicCheck.awaitRelease();
            }
            FailureCode code = rejection.get();
            if (code != null) throw new Halt(code);
        }

        @Override public CommitDecision beforeCommit() { throw new AssertionError("Source must not commit"); }
        @Override public void afterCommit() { throw new AssertionError("Source must not acknowledge commit"); }
        @Override public void afterRollback() { throw new AssertionError("Source must not acknowledge rollback"); }
        @Override public void outcomeUnknown() { throw new AssertionError("Source must not classify a transaction"); }
    }

    private static final class ReadAttempt {
        private final AtomicReference<Throwable> result = new AtomicReference<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private final Thread thread;

        private ReadAttempt(HttpRecordSource source, RecordSource.RowConsumer consumer) {
            thread = Thread.ofVirtual().name("http-source-test-read").start(() -> {
                try {
                    source.read(consumer);
                } catch (Throwable failure) {
                    result.set(failure);
                } finally {
                    done.countDown();
                }
            });
        }

        private Throwable awaitFailure() throws InterruptedException {
            await(done, "The asynchronous read must terminate within its bounded wait");
            assertTrue(result.get() != null, "The asynchronous read must not report success");
            return result.get();
        }

        private void assertSuccess() throws InterruptedException {
            await(done, "The asynchronous read must finish after the test releases its consumer");
            assertTrue(result.get() == null, "The asynchronous read must succeed");
        }
    }

    private static final class BlockingPoint {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final CountDownLatch exited = new CountDownLatch(1);
        private final AtomicReference<Thread> owner = new AtomicReference<>();
        private final AtomicBoolean expired = new AtomicBoolean();

        private void awaitRelease() {
            owner.compareAndSet(null, Thread.currentThread());
            entered.countDown();
            boolean interrupted = false;
            long end = afterSeconds(20);
            try {
                while (released.getCount() != 0) {
                    long remaining = end - System.nanoTime();
                    if (remaining <= 0) {
                        expired.set(true);
                        throw new IllegalStateException("TEST_BLOCK_TIMEOUT");
                    }
                    try {
                        if (released.await(remaining, TimeUnit.NANOSECONDS)) return;
                    } catch (InterruptedException ignored) {
                        // Model uninterruptible DNS or a stalled hook; only the test's latch releases it.
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
                exited.countDown();
            }
        }

        private void awaitEntered() throws InterruptedException {
            await(entered, "The intended blocking stage must be reached before asserting cancellation");
        }

        private void awaitExited() throws InterruptedException {
            await(exited, "An explicitly released blocker must exit");
        }

        private void release() {
            released.countDown();
        }
    }
}
