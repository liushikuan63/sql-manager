package com.sqlmanager.etl.connector.file;

import com.sqlmanager.etl.connector.jdbc.PreviewLimitReached;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.connector.jdbc.FailureCode;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class FileRecordSource implements RecordSource {
    public enum Format { CSV, JSON_ARRAY, NDJSON, XLSX }

    private final Path root;
    private final String assetId;
    private final long sizeBytes;
    private final byte[] expectedHash;
    private final RecordSchema schema;
    private final RecordFileLimits limits;
    private final Format format;
    private TrustedFileAsset asset;
    private boolean attempted;
    private boolean closed;
    private IOException closeFailure;

    public FileRecordSource(String root, String assetId, long sizeBytes, String sha256, String storageIdentity,
                            RecordSchema schema, RecordFileLimits limits, Format format) {
        try {
            if (root == null || assetId == null
                    || !assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                    || sizeBytes < 1 || sizeBytes > RecordFileLimits.MAX_BYTES
                    || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                    || storageIdentity == null || !storageIdentity.matches("[0-9a-f]{64}")
                    || schema == null || schema.size() < 1 || schema.size() > 256
                    || limits == null || limits.maxBytes() < sizeBytes || format == null) throw argument();
            Path path = Path.of(root);
            if (!path.isAbsolute() || !path.equals(path.normalize()) || !root.equals(path.toString())
                    || !storageIdentity.equals(HexFormat.of().formatHex(digest().digest(root.getBytes(StandardCharsets.UTF_8))))) throw argument();
            this.root = path;
            this.assetId = assetId;
            this.sizeBytes = sizeBytes;
            this.expectedHash = HexFormat.of().parseHex(sha256);
            this.schema = schema;
            this.limits = limits;
            this.format = format;
        } catch (RuntimeException failure) {
            throw argument();
        }
    }

    @Override
    public synchronized void read(RowConsumer consumer) throws Exception {
        if (attempted || closed) throw new IllegalStateException("FILE_SOURCE_STATE");
        attempted = true;
        if (consumer == null) throw argument();
        interrupted();
        asset = TrustedFileAsset.open(root, assetId, sizeBytes);
        CheckedInput counted = new CheckedInput(asset.input(), sizeBytes);
        InputStream input = new BufferedInputStream(counted, 8192);
        PreviewLimitReached previewStopped = null;
        try {
            switch (format) {
                case CSV -> new CsvRecordCodec().read(input, schema, limits, consumer::accept);
                case JSON_ARRAY -> new JsonRecordCodec().read(input, schema, limits, JsonRecordCodec.InputFormat.ARRAY, consumer::accept);
                case NDJSON -> new JsonRecordCodec().read(input, schema, limits, JsonRecordCodec.InputFormat.NDJSON, consumer::accept);
                case XLSX -> readXlsx(input, schema, limits, consumer::accept);
            }
        } catch (PreviewLimitReached stopped) {
            previewStopped = stopped;
            byte[] drainBuffer = new byte[8192];
            while (input.read(drainBuffer) != -1) {
                interrupted();
            }
        }
        if (closed) throw new IllegalStateException("FILE_SOURCE_STATE");
        interrupted();
        if (input.read() != -1 || !counted.eof || counted.count != sizeBytes) throw new IOException("FILE_ASSET_SIZE");
        if (!MessageDigest.isEqual(expectedHash, counted.digest.digest())) throw new IOException("FILE_ASSET_DIGEST");
        asset.verify();
        if (previewStopped != null) throw previewStopped;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            if (closeFailure != null) throw closeFailure;
            return;
        }
        closed = true;
        if (asset == null) return;
        try { asset.close(); }
        catch (IOException failure) {
            closeFailure = failure;
            throw failure;
        }
    }

    public static void readXlsx(InputStream input, RecordSchema schema, RecordFileLimits limits,
                                RowConsumer consumer) throws Exception {
        InputStream nonClosing = new FilterInputStream(input) {
            @Override public void close() { /* Keep outer CheckedInput / CountedInput open for EOF & digest check. */ }
        };
        List<Map<String, String>> rows = ExcelXlsxCodec.readRowsAsMaps(nonClosing);
        // Drain any remaining ZIP EOCD bytes so counted stream reaches exact EOF.
        byte[] drain = new byte[4096];
        while (input.read(drain) != -1) {
            interrupted();
        }
        long count = 0;
        for (Map<String, String> row : rows) {
            interrupted();
            if (++count > limits.maxRows()) {
                throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
            }
            List<Object> values = new ArrayList<>(schema.size());
            long recordBytes = 0;
            for (int i = 0; i < schema.size(); i++) {
                FieldDefinition field = schema.field(i);
                String raw = row.get(field.name());
                if (raw != null && raw.isEmpty() && field.nullable()
                        && field.type() != com.sqlmanager.etl.core.ValueType.STRING) {
                    raw = null;
                }
                if (raw != null && raw.getBytes(StandardCharsets.UTF_8).length > limits.maxFieldBytes()) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                Object parsed = TextValueCodec.parse(field, raw);
                if (raw != null) recordBytes += raw.getBytes(StandardCharsets.UTF_8).length;
                if (recordBytes > limits.maxRecordBytes()) {
                    throw new RecordSource.LimitExceeded(FailureCode.VALUE_LIMIT_EXCEEDED);
                }
                values.add(parsed);
            }
            consumer.accept(new TypedRecord(schema, values));
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("FILE_ASSET_DIGEST_UNAVAILABLE"); }
    }

    private static void interrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("FILE_SOURCE_INTERRUPTED");
    }

    private static IllegalArgumentException argument() { return new IllegalArgumentException("FILE_SOURCE_ARGUMENT"); }

    private static final class CheckedInput extends InputStream {
        private final InputStream input;
        private final long size;
        private final MessageDigest digest = digest();
        private final byte[] single = new byte[1];
        private long count;
        private boolean eof;
        private IOException failure;

        private CheckedInput(InputStream input, long size) {
            this.input = input;
            this.size = size;
        }

        @Override
        public int read() throws IOException {
            int length = read(single, 0, 1);
            return length == -1 ? -1 : single[0] & 255;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset, length, buffer.length);
            if (length == 0) return 0;
            if (failure != null) throw failure;
            if (eof) return -1;
            interrupted();
            int received;
            try { received = input.read(buffer, offset, (int) Math.min(length, size - count + 1)); }
            catch (IOException | RuntimeException problem) {
                failure = new IOException("FILE_ASSET_IO");
                throw failure;
            }
            if (received == -1) {
                eof = true;
                return -1;
            }
            if (received <= 0 || count + received > size) {
                failure = new IOException("FILE_ASSET_SIZE");
                throw failure;
            }
            digest.update(buffer, offset, received);
            count += received;
            return received;
        }
    }
}
