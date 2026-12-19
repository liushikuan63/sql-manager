package com.sqlmanager.etl.connector.file;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * R8-B9 (REQ-R8-12): Explicit private columnar GZIP-JSON codec ({@code DFC1} header/footer)
 * for internal staging when Apache Parquet is not present in the offline build.
 * <p>
 * Standard Apache Parquet ({@code PAR1}) is explicitly reported as unavailable
 * ({@link #isStandardParquetAvailable()} == false) so callers never mislabel private payloads as Parquet.
 */
public final class ParquetRecordCodec {

    public static final String FORMAT_NAME = "DATAFORGE_COLUMNAR_GZIP_V1";
    private static final byte[] MAGIC = new byte[]{'D', 'F', 'C', '1'};
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, List<Object>>> COLUMNAR_TYPE = new TypeReference<>() {};

    private ParquetRecordCodec() {}

    /** Standard Apache Parquet requires org.apache.parquet on the classpath (absent in offline build). */
    public static boolean isStandardParquetAvailable() {
        return false;
    }

    /** Fails fast instead of silently emitting a private format when standard Apache Parquet is requested. */
    public static void requireStandardParquet() {
        throw new UnsupportedOperationException(
                "STANDARD_APACHE_PARQUET_UNAVAILABLE: org.apache.parquet dependency is not installed in this offline build");
    }

    public static void write(Path target, List<String> columns, List<Map<String, Object>> rows) throws IOException {
        if (target == null) {
            throw new IllegalArgumentException("target path is required");
        }
        Map<String, List<Object>> columnar = new LinkedHashMap<>();
        List<String> cols = columns != null ? columns : inferColumns(rows);
        for (String col : cols) {
            List<Object> values = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                values.add(row.get(col));
            }
            columnar.put(col, values);
        }
        byte[] jsonBytes = MAPPER.writeValueAsBytes(columnar);
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
            gzip.write(jsonBytes);
        }
        byte[] payload = gzOut.toByteArray();

        ByteArrayOutputStream framed = new ByteArrayOutputStream(payload.length + 8);
        framed.write(MAGIC);
        framed.write(payload);
        framed.write(MAGIC);
        Files.write(target, framed.toByteArray());
    }

    public static List<Map<String, Object>> read(Path source) throws IOException {
        byte[] all = Files.readAllBytes(source);
        if (all.length < 8
                || !Arrays.equals(Arrays.copyOfRange(all, 0, 4), MAGIC)
                || !Arrays.equals(Arrays.copyOfRange(all, all.length - 4, all.length), MAGIC)) {
            throw new IOException("INVALID_PARQUET_MAGIC: file does not start and end with DFC1 columnar frame");
        }
        byte[] payload = Arrays.copyOfRange(all, 4, all.length - 4);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(payload))) {
            gzip.transferTo(raw);
        }
        Map<String, List<Object>> columnar = MAPPER.readValue(
                raw.toString(StandardCharsets.UTF_8), COLUMNAR_TYPE);
        if (columnar.isEmpty()) {
            return new ArrayList<>();
        }
        int rowCount = columnar.values().iterator().next().size();
        List<Map<String, Object>> rows = new ArrayList<>(rowCount);
        for (int i = 0; i < rowCount; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (Map.Entry<String, List<Object>> entry : columnar.entrySet()) {
                List<Object> vals = entry.getValue();
                row.put(entry.getKey(), i < vals.size() ? vals.get(i) : null);
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<String> inferColumns(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(rows.get(0).keySet());
    }
}
