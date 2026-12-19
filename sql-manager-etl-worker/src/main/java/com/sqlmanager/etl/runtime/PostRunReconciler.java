package com.sqlmanager.etl.runtime;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * R6-B8 / R8-B12 (REQ-R8-18): Post-run data reconciliation comparing source vs target row counts and canonical SHA-256 checksums.
 */
public final class PostRunReconciler {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$.]{0,127}$");

    public record ReconciliationReport(
            boolean matched,
            long sourceRowCount,
            long targetRowCount,
            long rowDiff,
            String sourceChecksum,
            String targetChecksum,
            boolean checksumMatched,
            String coverageMode,
            long sampledSourceRows,
            long sampledTargetRows,
            boolean scanComplete) {}

    private static ReconciliationReport report(boolean sourceComplete, boolean targetComplete,
                                               long srcCount, long dstCount, long sampledSrc, long sampledDst,
                                               String srcHash, String dstHash) {
        boolean hashMatch = srcHash.equals(dstHash);
        boolean complete = sourceComplete && targetComplete;
        boolean matched = complete && srcCount == dstCount && hashMatch;
        return new ReconciliationReport(matched, srcCount, dstCount, dstCount - srcCount, srcHash, dstHash,
                hashMatch, complete ? "FULL" : "BOUNDED_SAMPLE", sampledSrc, sampledDst, complete);
    }

    private PostRunReconciler() {}

    public static ReconciliationReport reconcile(List<Map<String, Object>> sourceRows,
                                                 List<Map<String, Object>> targetRows) {
        long srcCount = sourceRows == null ? -1L : sourceRows.size();
        long dstCount = targetRows == null ? -1L : targetRows.size();
        if (sourceRows == null || targetRows == null) {
            String emptyChecksum = checksum(Collections.emptyList());
            return new ReconciliationReport(false, srcCount, dstCount, dstCount - srcCount,
                    emptyChecksum, emptyChecksum, false, "INCOMPLETE", 0, 0, false);
        }
        String srcHash = checksum(sourceRows);
        String dstHash = checksum(targetRows);
        return report(true, true, srcCount, dstCount, srcCount, dstCount, srcHash, dstHash);
    }

    /**
     * R8-B12: Real JDBC post-run reconciliation. Fails loudly (throws SQLException / IllegalArgumentException)
     * if either source or target query fails — never masks a query error as 0/matched.
     */
    public static ReconciliationReport reconcileJdbc(Connection sourceConn,
                                                     String sourceTable,
                                                     Connection targetConn,
                                                     String targetTable,
                                                     int sampleLimit) throws SQLException {
        if (sourceConn == null || targetConn == null) {
            throw new IllegalArgumentException("Source and target JDBC connections are required");
        }
        String safeSrc = requireSafeIdentifier(sourceTable, "sourceTable");
        String safeDst = requireSafeIdentifier(targetTable, "targetTable");
        int limit = Math.max(1, Math.min(sampleLimit <= 0 ? 1000 : sampleLimit, 5000));

        long srcCount = queryCount(sourceConn, safeSrc);
        long dstCount = queryCount(targetConn, safeDst);
        List<Map<String, Object>> srcRows = queryRows(sourceConn, safeSrc, limit + 1);
        List<Map<String, Object>> dstRows = queryRows(targetConn, safeDst, limit + 1);
        boolean srcComplete = srcRows.size() <= limit;
        boolean dstComplete = dstRows.size() <= limit;
        if (srcCount != dstCount) {
            String srcHash = checksum(srcRows.subList(0, Math.min(srcRows.size(), limit)));
            String dstHash = checksum(dstRows.subList(0, Math.min(dstRows.size(), limit)));
            return new ReconciliationReport(false, srcCount, dstCount, dstCount - srcCount, srcHash, dstHash,
                    false, "COUNTERS_ONLY", 0, 0, false);
        }
        if (!srcComplete || !dstComplete) {
            String srcHash = checksum(srcRows.subList(0, Math.min(srcRows.size(), limit)));
            String dstHash = checksum(dstRows.subList(0, Math.min(dstRows.size(), limit)));
            return new ReconciliationReport(false, srcCount, dstCount, 0, srcHash, dstHash,
                    false, "INCOMPLETE", 0, 0, false);
        }
        String srcHash = checksum(srcRows);
        String dstHash = checksum(dstRows);
        return report(true, true, srcCount, dstCount, srcRows.size(), dstRows.size(), srcHash, dstHash);
    }

    private static String requireSafeIdentifier(String identifier, String label) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier.trim()).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier for " + label);
        }
        return identifier.trim();
    }

    private static long queryCount(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("COUNT(*) returned no row for table " + table);
            }
            return rs.getLong(1);
        }
    }

    private static List<Map<String, Object>> queryRows(Connection conn, String table, int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        String orderCol = resolvePrimaryKeyColumn(conn, table);
        String sql = "SELECT * FROM " + table + (orderCol != null ? " ORDER BY " + orderCol + " ASC" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                while (rs.next() && rows.size() < limit) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        row.put(meta.getColumnLabel(i).toLowerCase(), rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
        }
        rows.sort((left, right) -> compareUnsigned(canonicalRowBytesUnchecked(left), canonicalRowBytesUnchecked(right)));
        return rows;
    }

    private static byte[] canonicalRowBytesUnchecked(Map<String, Object> row) {
        try { return canonicalRowBytes(row); }
        catch (IOException failure) { throw new IllegalArgumentException("Unsupported reconciliation value", failure); }
    }

    private static String resolvePrimaryKeyColumn(Connection conn, String qualifiedTable) {
        if (conn == null || qualifiedTable == null) {
            return null;
        }
        String table = qualifiedTable.contains(".")
                ? qualifiedTable.substring(qualifiedTable.lastIndexOf('.') + 1)
                : qualifiedTable;
        String schema = qualifiedTable.contains(".")
                ? qualifiedTable.substring(0, qualifiedTable.lastIndexOf('.'))
                : null;
        try {
            java.sql.DatabaseMetaData meta = conn.getMetaData();
            String[] candidates = new String[]{table, table.toUpperCase(), table.toLowerCase()};
            for (String candidate : candidates) {
                try (ResultSet rs = meta.getPrimaryKeys(null, schema, candidate)) {
                    if (rs.next()) {
                        String col = rs.getString("COLUMN_NAME");
                        if (col != null && col.matches("[A-Za-z0-9_]{1,64}")) {
                            return col;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort PK discovery for deterministic ordering.
        }
        return null;
    }

    public static String checksum(List<Map<String, Object>> rows) {
        try {
            List<byte[]> encoded = new ArrayList<>();
            if (rows != null) for (Map<String, Object> row : rows) encoded.add(canonicalRowBytes(row));
            encoded.sort(PostRunReconciler::compareUnsigned);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(ByteBuffer.allocate(4).putInt(encoded.size()).array());
            for (byte[] row : encoded) {
                md.update(ByteBuffer.allocate(4).putInt(row.length).array());
                md.update(row);
            }
            return hex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (IOException e) {
            throw new IllegalArgumentException("Unsupported reconciliation value", e);
        }
    }

    private static byte[] canonicalRowBytes(Map<String, Object> row) throws IOException {
        TreeMap<String, Object> sorted = new TreeMap<>(row);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(sorted.size());
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                writeFrame(out, entry.getKey().getBytes(StandardCharsets.UTF_8));
                CanonicalValue value = canonicalValue(entry.getValue());
                writeFrame(out, value.type.getBytes(StandardCharsets.US_ASCII));
                writeFrame(out, value.bytes);
            }
        }
        return bytes.toByteArray();
    }

    private static CanonicalValue canonicalValue(Object value) {
        if (value == null) return new CanonicalValue("NULL", new byte[0]);
        if (value instanceof CharSequence) return textValue("STRING", value.toString());
        if (value instanceof Boolean) return textValue("BOOLEAN", value.toString());
        if (value instanceof Number) return textValue("NUMBER", canonicalNumber((Number) value));
        if (value instanceof byte[]) return new CanonicalValue("BINARY", ((byte[]) value).clone());
        if (value instanceof ByteBuffer) {
            ByteBuffer duplicate = ((ByteBuffer) value).duplicate();
            byte[] data = new byte[duplicate.remaining()];
            duplicate.get(data);
            return new CanonicalValue("BINARY", data);
        }
        if (value instanceof java.sql.Timestamp) return textValue("TIMESTAMP", ((java.sql.Timestamp) value).toLocalDateTime().toString());
        if (value instanceof java.sql.Date) return textValue("DATE", ((java.sql.Date) value).toLocalDate().toString());
        if (value instanceof java.sql.Time) return textValue("TIME", ((java.sql.Time) value).toLocalTime().toString());
        if (value instanceof java.time.LocalDate) return textValue("DATE", value.toString());
        if (value instanceof java.time.LocalTime) return textValue("TIME", value.toString());
        if (value instanceof java.time.LocalDateTime) return textValue("TIMESTAMP", value.toString());
        if (value instanceof java.time.Instant) return textValue("INSTANT", value.toString());
        if (value instanceof java.time.OffsetDateTime) return textValue("INSTANT", ((java.time.OffsetDateTime) value).toInstant().toString());
        if (value instanceof java.time.ZonedDateTime) return textValue("INSTANT", ((java.time.ZonedDateTime) value).toInstant().toString());
        if (value instanceof java.time.OffsetTime) return textValue("OFFSET_TIME", ((java.time.OffsetTime) value).toString());
        if (value instanceof java.util.Date) return textValue("INSTANT", ((java.util.Date) value).toInstant().toString());
        throw new IllegalArgumentException("Unsupported reconciliation value type: " + value.getClass().getName());
    }

    private static String canonicalNumber(Number value) {
        BigDecimal decimal;
        if (value instanceof BigDecimal) decimal = (BigDecimal) value;
        else if (value instanceof BigInteger) decimal = new BigDecimal((BigInteger) value);
        else if (value instanceof Float) {
            float number = value.floatValue();
            if (!Float.isFinite(number)) throw new IllegalArgumentException("Non-finite number unsupported");
            decimal = new BigDecimal(Float.toString(number));
        } else if (value instanceof Double) {
            double number = value.doubleValue();
            if (!Double.isFinite(number)) throw new IllegalArgumentException("Non-finite number unsupported");
            decimal = BigDecimal.valueOf(number);
        } else decimal = new BigDecimal(value.toString());
        if (decimal.signum() == 0) return "0";
        return decimal.stripTrailingZeros().toPlainString();
    }

    private static CanonicalValue textValue(String type, String value) {
        return new CanonicalValue(type, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFrame(DataOutputStream out, byte[] value) throws IOException {
        out.writeInt(value.length);
        out.write(value);
    }

    private static int compareUnsigned(byte[] left, byte[] right) {
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int a = left[i] & 0xff, b = right[i] & 0xff;
            if (a != b) return Integer.compare(a, b);
        }
        return Integer.compare(left.length, right.length);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) result.append(String.format("%02x", b & 0xff));
        return result.toString();
    }

    private static final class CanonicalValue {
        final String type;
        final byte[] bytes;
        CanonicalValue(String type, byte[] bytes) { this.type = type; this.bytes = bytes; }
    }
}
