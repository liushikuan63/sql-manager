package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileRecordSourceTest {
    private static final String ID = "12345678-1234-8123-8123-123456789abc";
    private static final String HASH = "a".repeat(64);
    private static final RecordSchema IDS = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));
    @TempDir Path temporary;

    @Test
    void constructorAndUnopenedCloseDoNotAccessOrCreateAssets() throws Exception {
        Path missing = temporary.resolve("missing");
        FileRecordSource source = source(missing, bytes("id\n1\n"), FileRecordSource.Format.CSV, IDS);
        source.close();
        source.close();
        assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS));
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> source.read(row -> fail("closed")));
        assertEquals("FILE_SOURCE_STATE", error.getMessage());
    }

    @Test
    void malformedIdsAndHashesAreRejectedWithoutFilesystemUse() throws Exception {
        Path missing = temporary.resolve("missing");
        for (String id : new String[]{null, "", "../secret", "12345678-1234-4123-8123-123456789abc", ID.toUpperCase()}) {
            argument(() -> construct(missing.toString(), id, 10, HASH, hash(missing.toString()), IDS, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
        for (String digest : new String[]{null, "", "ab", HASH.toUpperCase(), "z".repeat(64)}) {
            argument(() -> construct(missing.toString(), ID, 10, digest, hash(missing.toString()), IDS, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
        for (String storage : new String[]{null, "", "ab", HASH.toUpperCase(), HASH}) {
            argument(() -> construct(missing.toString(), ID, 10, HASH, storage, IDS, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
        assertFalse(Files.exists(missing));
    }

    @Test
    void malformedAndNoncanonicalRootsHaveOnlySafeArgumentDiagnostics() throws Exception {
        for (String root : new String[]{null, "", "relative", temporary + "/../secret", temporary + "/./secret", temporary + "\u0000SECRET"}) {
            argument(() -> construct(root, ID, 10, HASH, HASH, IDS, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
    }

    @Test
    void sizeSchemaFormatAndLimitsAreValidatedWithoutOpeningAFile() throws Exception {
        Path missing = temporary.resolve("missing");
        for (long size : new long[]{-1, 0, RecordFileLimits.MAX_BYTES + 1, Long.MAX_VALUE}) {
            argument(() -> construct(missing.toString(), ID, size, HASH, hash(missing.toString()), IDS, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
        RecordSchema tooMany = new RecordSchema(IntStream.range(0, 257)
                .mapToObj(i -> new FieldDefinition("f" + i, ValueType.STRING, true)).toList());
        for (RecordSchema schema : Arrays.asList(null, new RecordSchema(List.of()), tooMany)) {
            argument(() -> construct(missing.toString(), ID, 10, HASH, hash(missing.toString()), schema, RecordFileLimits.defaults(), FileRecordSource.Format.CSV));
        }
        argument(() -> construct(missing.toString(), ID, 10, HASH, hash(missing.toString()), IDS, null, FileRecordSource.Format.CSV));
        argument(() -> construct(missing.toString(), ID, 10, HASH, hash(missing.toString()), IDS, RecordFileLimits.defaults(), null));
        argument(() -> construct(missing.toString(), ID, 10, HASH, hash(missing.toString()), IDS, new RecordFileLimits(9, 1, 9, 9), FileRecordSource.Format.CSV));
        assertFalse(Files.exists(missing));
    }

    @Test
    void nullConsumerConsumesTheSingleAttemptWithoutOpeningAnAsset() throws Exception {
        Path missing = temporary.resolve("missing");
        try (FileRecordSource source = source(missing, bytes("id\n1\n"), FileRecordSource.Format.CSV, IDS)) {
            argument(() -> source.read(null));
            assertThrows(IllegalStateException.class, () -> source.read(row -> fail("second attempt")));
        }
        assertFalse(Files.exists(missing));
    }

    @Test
    void unsupportedProvidersFailClosedInsteadOfFallingBackToPathOrTimestamp() throws Exception {
        assumeTrue(!posix(), "The default provider supplies real POSIX/unix views");
        try (FileRecordSource source = source(temporary, bytes("id\n1\n"), FileRecordSource.Format.CSV, IDS)) {
            IOException error = assertThrows(IOException.class, () -> source.read(row -> fail("unsupported provider")));
            assertEquals("FILE_ASSET_UNSAFE", error.getMessage());
            safe(error);
        }
    }

    @Test
    void alreadyInterruptedReadFailsBeforeOpeningTheAssetAndPreservesTheFlag() throws Exception {
        Path missing = temporary.resolve("missing");
        FileRecordSource source = source(missing, bytes("id\n1\n"), FileRecordSource.Format.CSV, IDS);
        try {
            Thread.currentThread().interrupt();
            InterruptedIOException failure = assertThrows(InterruptedIOException.class, () -> source.read(row -> fail("interrupted")));
            assertEquals("FILE_SOURCE_INTERRUPTED", failure.getMessage());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            source.close();
        }
        assertFalse(Files.exists(missing));
    }

    @Test
    void csvQuotedNewlinesBomAndAllNineTypesRemainExact() throws Exception {
        allTypes(FileRecordSource.Format.CSV, true);
    }

    @Test
    void jsonArrayBomAndAllNineTypesRemainExact() throws Exception {
        allTypes(FileRecordSource.Format.JSON_ARRAY, true);
    }

    @Test
    void ndjsonBomAndAllNineTypesRemainExact() throws Exception {
        allTypes(FileRecordSource.Format.NDJSON, true);
    }

    @Test
    void nullableCsvDistinguishesNullTokenFromItsQuotedLiteral() throws Exception {
        Path root = root();
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("value", ValueType.STRING, true)));
        byte[] data = bytes("value\n\\N\n\"\\N\"\n");
        write(root, data);
        List<TypedRecord> rows = new ArrayList<>();
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, schema)) { source.read(rows::add); }
        assertEquals(2, rows.size());
        assertNull(rows.get(0).get(0));
        assertEquals("\\N", rows.get(1).get(0));
    }

    @Test
    void validReadCannotBeReplayedAndSourceDoesNotModifyTheAsset() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        var permissions = Files.getPosixFilePermissions(file);
        FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS);
        List<TypedRecord> rows = new ArrayList<>();
        source.read(rows::add);
        assertThrows(IllegalStateException.class, () -> source.read(rows::add));
        source.close();
        source.close();
        assertEquals(1, rows.size());
        assertArrayEquals(data, Files.readAllBytes(file));
        assertEquals(permissions, Files.getPosixFilePermissions(file));
        try (var entries = Files.list(root)) { assertEquals(1, entries.count()); }
    }

    @Test
    void emptyJsonInputsKeepTheConfiguredSchemaBudgetWhileHonoringFrozenSize() throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("identifier_name", ValueType.INT64, false)));
        for (FileRecordSource.Format format : new FileRecordSource.Format[]{FileRecordSource.Format.JSON_ARRAY, FileRecordSource.Format.NDJSON}) {
            Path root = root();
            byte[] data = bytes(format == FileRecordSource.Format.JSON_ARRAY ? "[]" : "\n");
            write(root, data);
            AtomicInteger rows = new AtomicInteger();
            try (FileRecordSource source = source(root, data, format, schema)) {
                source.read(row -> rows.incrementAndGet());
            }
            assertEquals(0, rows.get());
        }
    }

    @Test
    void callbackCannotTurnAnEarlyCloseIntoSuccessfulRead() throws Exception {
        Path root = root();
        byte[] data = bytes("{\"id\":1}");
        write(root, data);
        FileRecordSource source = source(root, data, FileRecordSource.Format.NDJSON, IDS);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> source.read(row -> source.close()));
        assertEquals("FILE_SOURCE_STATE", failure.getMessage());
        source.close();
    }

    @Test
    void consumerCheckedExceptionIsPropagatedWithoutSanitizingOrReplacingIt() throws Exception {
        for (FileRecordSource.Format format : FileRecordSource.Format.values()) {
            Path root = root();
            byte[] data = oneId(format);
            write(root, data);
            IOException expected = new IOException("consumer SECRET /private/path");
            AtomicInteger called = new AtomicInteger();
            try (FileRecordSource source = source(root, data, format, IDS)) {
                Exception actual = assertThrows(Exception.class, () -> source.read(row -> { called.incrementAndGet(); throw expected; }));
                assertSame(expected, actual);
                assertEquals(0, actual.getSuppressed().length);
                assertThrows(IllegalStateException.class, () -> source.read(row -> fail("replay")));
            }
            assertEquals(1, called.get());
        }
    }

    @Test
    void consumerRuntimeFailureIsAlsoPreserved() throws Exception {
        Path root = root();
        byte[] data = oneId(FileRecordSource.Format.JSON_ARRAY);
        write(root, data);
        RuntimeException expected = new IllegalArgumentException("consumer SECRET /private/path");
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.JSON_ARRAY, IDS)) {
            assertSame(expected, assertThrows(RuntimeException.class, () -> source.read(row -> { throw expected; })));
        }
    }

    @Test
    void malformedCsvTailFailsEvenAfterAnEarlierRowWasDelivered() throws Exception {
        badTail(FileRecordSource.Format.CSV, bytes("id\n1\n\"unfinished"));
    }

    @Test
    void malformedJsonTailFailsEvenAfterAnEarlierRowWasDelivered() throws Exception {
        badTail(FileRecordSource.Format.JSON_ARRAY, bytes("[{\"id\":1}] SECRET"));
    }

    @Test
    void malformedNdjsonTailFailsEvenAfterAnEarlierRowWasDelivered() throws Exception {
        badTail(FileRecordSource.Format.NDJSON, bytes("{\"id\":1}\n{\"id\":"));
    }

    @Test
    void sameSizedWrongDigestFailsAfterParsingRatherThanPretendingToSucceed() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        write(root, data);
        List<TypedRecord> rows = new ArrayList<>();
        try (FileRecordSource source = new FileRecordSource(root.toString(), ID, data.length, HASH, hash(root.toString()), IDS,
                RecordFileLimits.defaults(), FileRecordSource.Format.CSV)) {
            IOException failure = assertThrows(IOException.class, () -> source.read(rows::add));
            assertEquals("FILE_ASSET_DIGEST", failure.getMessage());
            safe(failure);
        }
        assertEquals(1, rows.size());
    }

    @Test
    void preexistingSizeMismatchPreventsAnyCallback() throws Exception {
        for (int delta : new int[]{-1, 1}) {
            Path root = root();
            byte[] data = bytes("id\n1\n");
            write(root, data);
            try (FileRecordSource source = new FileRecordSource(root.toString(), ID, data.length + delta, hash(data), hash(root.toString()), IDS,
                    RecordFileLimits.defaults(), FileRecordSource.Format.CSV)) {
                IOException failure = assertThrows(IOException.class, () -> source.read(row -> fail("size mismatch")));
                safe(failure);
            }
        }
    }

    @Test
    void appendedBytesDuringCallbackCannotEscapeTheFrozenLength() throws Exception {
        changedLength(true);
    }

    @Test
    void truncationDuringCallbackCannotBecomeSuccessfulEof() throws Exception {
        changedLength(false);
    }

    @Test
    void sourceEnforcesCodecRowBudgetAndDoesNotReadAgainAfterFailure() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n2\n");
        write(root, data);
        List<TypedRecord> rows = new ArrayList<>();
        RecordFileLimits limits = new RecordFileLimits(data.length, 1, data.length, data.length);
        try (FileRecordSource source = new FileRecordSource(root.toString(), ID, data.length, hash(data), hash(root.toString()), IDS, limits, FileRecordSource.Format.CSV)) {
            Exception failure = assertThrows(Exception.class, () -> source.read(rows::add));
            assertEquals(1, rows.size());
            assertTrue(failure.getMessage().startsWith("CSV_ROWS"));
            assertThrows(IllegalStateException.class, () -> source.read(rows::add));
        }
    }

    @Test
    void replacementAtTheSamePathAndSizeIsRejectedAfterParsing() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS);
        IOException error = assertThrows(IOException.class, () -> source.read(row -> {
            Files.move(file, root.resolve("saved"));
            write(root, data);
        }));
        assertEquals("FILE_ASSET_CHANGED", error.getMessage());
        assertThrows(IOException.class, source::close);
    }

    @Test
    void directoryReplacementDuringCallbackInvalidatesTheCapturedRoot() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        write(root, data);
        FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS);
        IOException error = assertThrows(IOException.class, () -> source.read(row -> {
            Files.move(root, temporary.resolve("saved-root"));
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            write(root, data);
        }));
        assertEquals("FILE_ASSET_CHANGED", error.getMessage());
        assertThrows(IOException.class, source::close);
    }

    @Test
    void replacementAfterSuccessfulReadFailsCloseAndTheFailureStaysSticky() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS);
        source.read(row -> { });
        Files.move(file, root.resolve("saved"));
        write(root, data);
        IOException first = assertThrows(IOException.class, source::close);
        assertEquals("FILE_ASSET_CHANGED", first.getMessage());
        assertSame(first, assertThrows(IOException.class, source::close));
        assertThrows(IllegalStateException.class, () -> source.read(row -> fail("closed")));
    }

    @Test
    void unsafeFilePermissionsAreNotRepairedOrInferredFromTheDirectory() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        var unsafe = PosixFilePermissions.fromString("rw-rw----");
        Files.setPosixFilePermissions(file, unsafe);
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("unsafe file"))));
        }
        assertEquals(unsafe, Files.getPosixFilePermissions(file));
    }

    @Test
    void stickyBitCannotExcuseAWritableConfiguredRoot() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        write(root, data);
        Files.setAttribute(root, "unix:mode", 01777);
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("unsafe root"))));
        }
    }

    @Test
    void nonstickyWritableAncestorIsRejected() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        write(root, data);
        Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rwxrwx---"));
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("unsafe ancestor"))));
        }
    }

    @Test
    void fileHardlinksAreRejected() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        Files.createLink(temporary.resolve("alias"), file);
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("hardlink"))));
        }
    }

    @Test
    void symbolicFileAndDirectoryAliasesAreRejected() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        Path file = write(root, data);
        Path original = temporary.resolve("original");
        Files.move(file, original);
        Files.createSymbolicLink(file, original);
        try (FileRecordSource source = source(root, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("symlink"))));
        }
        Files.delete(file);
        Files.move(original, file);
        Path alias = temporary.resolve("root-alias");
        Files.createSymbolicLink(alias, root);
        try (FileRecordSource source = source(alias, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("root symlink"))));
        }
    }

    @Test
    void symbolicAncestorIsRejectedEvenWhenFinalFileIsRegular() throws Exception {
        Path root = root();
        byte[] data = bytes("id\n1\n");
        write(root, data);
        Path alias = temporary.resolve("parent-alias");
        Files.createSymbolicLink(alias, temporary);
        Path aliasedRoot = alias.resolve(root.getFileName());
        try (FileRecordSource source = source(aliasedRoot, data, FileRecordSource.Format.CSV, IDS)) {
            safe(assertThrows(IOException.class, () -> source.read(row -> fail("ancestor symlink"))));
        }
    }

    @Test
    void absentOrDirectoryAssetHasNoRawFilesystemDiagnostic() throws Exception {
        for (boolean directory : new boolean[]{false, true}) {
            Path root = root();
            if (directory) Files.createDirectory(root.resolve(ID + ".blob"));
            try (FileRecordSource source = source(root, bytes("id\n1\n"), FileRecordSource.Format.CSV, IDS)) {
                IOException failure = assertThrows(IOException.class, () -> source.read(row -> fail("not a file")));
                safe(failure);
                assertFalse(failure.toString().contains(root.toString()));
            }
        }
    }

    private void allTypes(FileRecordSource.Format format, boolean bom) throws Exception {
        Path root = root();
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("id", ValueType.INT64, false), FieldDefinition.decimal("decimal", false, 38, 4),
                new FieldDefinition("flag", ValueType.BOOLEAN, false), new FieldDefinition("text", ValueType.STRING, false),
                new FieldDefinition("binary", ValueType.BINARY, false), new FieldDefinition("day", ValueType.DATE, false),
                new FieldDefinition("clock", ValueType.TIME, false), new FieldDefinition("local", ValueType.LOCAL_DATETIME, false),
                new FieldDefinition("instant", ValueType.INSTANT, false)));
        TypedRecord expected = new TypedRecord(schema, List.of(Long.MIN_VALUE, new BigDecimal("999999999999999999999999999999.1200"),
                true, "中文💡,\n\"quoted\"", new byte[]{0, -1, 10, 127}, LocalDate.of(2024, 2, 29),
                LocalTime.of(23, 59, 59, 123456789), LocalDateTime.of(2026, 11, 29, 10, 20, 30, 987654321),
                Instant.parse("2026-11-29T10:20:30.123456789Z")));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (format == FileRecordSource.Format.CSV) new CsvRecordCodec().write(output, schema, RecordFileLimits.defaults(), List.of(expected));
        else new JsonRecordCodec().write(output, schema, RecordFileLimits.defaults(), List.of(expected));
        byte[] data = output.toByteArray();
        if (format == FileRecordSource.Format.NDJSON) data = Arrays.copyOfRange(data, 1, data.length - 1);
        if (bom) {
            byte[] prefixed = new byte[data.length + 3];
            prefixed[0] = (byte) 0xef; prefixed[1] = (byte) 0xbb; prefixed[2] = (byte) 0xbf;
            System.arraycopy(data, 0, prefixed, 3, data.length);
            data = prefixed;
        }
        Path file = write(root, data);
        List<TypedRecord> rows = new ArrayList<>();
        try (FileRecordSource source = source(root, data, format, schema)) { source.read(rows::add); }
        assertEquals(List.of(expected), rows);
        assertEquals(4, ((BigDecimal) rows.getFirst().get("decimal")).scale());
        assertArrayEquals(data, Files.readAllBytes(file));
    }

    private void badTail(FileRecordSource.Format format, byte[] data) throws Exception {
        Path root = root();
        write(root, data);
        List<TypedRecord> rows = new ArrayList<>();
        try (FileRecordSource source = source(root, data, format, IDS)) {
            Exception failure = assertThrows(Exception.class, () -> source.read(rows::add));
            assertEquals(1, rows.size());
            assertFalse(failure.toString().contains("SECRET"));
            assertFalse(failure.toString().contains(root.toString()));
            assertThrows(IllegalStateException.class, () -> source.read(rows::add));
        }
    }

    private void changedLength(boolean append) throws Exception {
        Path root = root();
        byte[] data = bytes("[{\"id\":1}]" + " ".repeat(20_000));
        Path file = write(root, data);
        FileRecordSource source = source(root, data, FileRecordSource.Format.JSON_ARRAY, IDS);
        AtomicInteger rows = new AtomicInteger();
        assertThrows(IOException.class, () -> source.read(row -> {
            rows.incrementAndGet();
            if (append) Files.write(file, new byte[20_000], StandardOpenOption.APPEND);
            else Files.write(file, bytes("["), StandardOpenOption.TRUNCATE_EXISTING);
        }));
        assertEquals(1, rows.get());
        safe(assertThrows(IOException.class, source::close));
    }

    private Path root() throws Exception {
        assumeTrue(posix(), "Real POSIX/unix native identities are required; unsupported positive tests are aborted");
        assumeTrue(Files.readAttributes(temporary, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey() != null,
                "Provider does not expose native file identity");
        return Files.createTempDirectory(temporary, "assets-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath();
    }

    private static boolean posix() {
        var views = FileSystems.getDefault().supportedFileAttributeViews();
        return "/".equals(FileSystems.getDefault().getSeparator()) && views.contains("posix") && views.contains("unix");
    }

    private static Path write(Path root, byte[] data) throws IOException {
        Path path = Files.createFile(root.resolve(ID + ".blob"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.write(path, data);
    }

    private static FileRecordSource source(Path root, byte[] data, FileRecordSource.Format format, RecordSchema schema) throws Exception {
        return new FileRecordSource(root.toString(), ID, data.length, hash(data), hash(root.toString()), schema, RecordFileLimits.defaults(), format);
    }

    private static FileRecordSource construct(String root, String id, long size, String sha256, String storageIdentity,
                                              RecordSchema schema, RecordFileLimits limits, FileRecordSource.Format format) {
        return new FileRecordSource(root, id, size, sha256, storageIdentity, schema, limits, format);
    }

    private static byte[] oneId(FileRecordSource.Format format) {
        if (format == FileRecordSource.Format.XLSX) {
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                ExcelXlsxCodec.writeRows(out, List.of("id"), List.of(List.of(1)));
                return out.toByteArray();
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        }
        return bytes(switch (format) {
            case CSV -> "id\n1\n";
            case JSON_ARRAY -> "[{\"id\":1}]";
            case NDJSON -> "{\"id\":1}\n";
            case XLSX -> throw new AssertionError();
        });
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String hash(String value) throws Exception { return hash(bytes(value)); }
    private static String hash(byte[] value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }

    private static void argument(Throwing operation) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, operation::run);
        assertEquals("FILE_SOURCE_ARGUMENT", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static void safe(IOException failure) {
        assertTrue(failure.getMessage().matches("FILE_(ASSET|SOURCE)_[A-Z_]+"));
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains("SECRET"));
    }

    private interface Throwing { void run() throws Exception; }
}
