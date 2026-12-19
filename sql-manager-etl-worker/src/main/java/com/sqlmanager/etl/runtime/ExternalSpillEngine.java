package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Consumer;

/**
 * P7 External Spill Engine for large SORT / DEDUP / GROUP_BY operations.
 * Buffers rows up to maxMemoryBytes, spills sorted NDJSON chunks to disk,
 * performs k-way merge on drain, and cleans up all temporary files on close().
 */
public final class ExternalSpillEngine implements Closeable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Path spillDir;
    private final long maxMemoryBytes;
    private final long maxSpillBytes;
    private final Comparator<Map<String, Object>> comparator;

    private final List<Map<String, Object>> inMemoryBuffer = new ArrayList<>();
    private final List<Path> spillFiles = new ArrayList<>();
    private long estimatedBufferBytes = 0L;
    private int spillCount = 0;
    private long totalSpilledBytes = 0L;

    private final boolean ownedTempDir;

    public ExternalSpillEngine(Path spillDir, long maxMemoryBytes, Comparator<Map<String, Object>> comparator) throws IOException {
        this(spillDir, maxMemoryBytes, 1_073_741_824L, comparator);
    }

    public ExternalSpillEngine(Path spillDir, long maxMemoryBytes, long maxSpillBytes,
                               Comparator<Map<String, Object>> comparator) throws IOException {
        this.ownedTempDir = (spillDir == null);
        this.spillDir = spillDir != null ? spillDir : Files.createTempDirectory("dataforge-spill-");
        Files.createDirectories(this.spillDir);
        this.maxMemoryBytes = Math.max(1024L, maxMemoryBytes);
        this.maxSpillBytes = maxSpillBytes <= 0 ? 1_073_741_824L : maxSpillBytes;
        this.comparator = comparator;
    }

    public void add(Map<String, Object> record) throws IOException {
        String json = MAPPER.writeValueAsString(record);
        inMemoryBuffer.add(record);
        estimatedBufferBytes += json.length() * 2L + 64L;
        if (estimatedBufferBytes >= maxMemoryBytes) {
            flushToDisk();
        }
    }

    public void flushToDisk() throws IOException {
        if (inMemoryBuffer.isEmpty()) {
            return;
        }
        inMemoryBuffer.sort(comparator);
        Path chunk = Files.createTempFile(spillDir, "spill-chunk-" + spillCount + "-", ".ndjson");
        long written = 0L;
        try (BufferedWriter writer = Files.newBufferedWriter(chunk, StandardCharsets.UTF_8)) {
            for (Map<String, Object> rec : inMemoryBuffer) {
                String line = MAPPER.writeValueAsString(rec);
                writer.write(line);
                writer.newLine();
                written += line.length() + 1L;
                if (totalSpilledBytes + written > maxSpillBytes) {
                    throw new IOException("ETL_SPILL_BUDGET_EXCEEDED");
                }
            }
        } catch (IOException ex) {
            Files.deleteIfExists(chunk);
            throw ex;
        }
        spillFiles.add(chunk);
        spillCount++;
        totalSpilledBytes += written;
        inMemoryBuffer.clear();
        estimatedBufferBytes = 0L;
    }

    /**
     * Drains all records in sorted order using k-way merge across spilled chunks.
     */
    public void drainSorted(Consumer<Map<String, Object>> consumer) throws IOException {
        if (spillFiles.isEmpty()) {
            inMemoryBuffer.sort(comparator);
            for (Map<String, Object> rec : inMemoryBuffer) {
                consumer.accept(rec);
            }
            inMemoryBuffer.clear();
            return;
        }
        if (!inMemoryBuffer.isEmpty()) {
            flushToDisk();
        }

        List<BufferedReader> readers = new ArrayList<>(spillFiles.size());
        PriorityQueue<ChunkEntry> pq = new PriorityQueue<>((a, b) -> comparator.compare(a.record, b.record));
        try {
            for (int i = 0; i < spillFiles.size(); i++) {
                BufferedReader br = Files.newBufferedReader(spillFiles.get(i), StandardCharsets.UTF_8);
                readers.add(br);
                String line = br.readLine();
                if (line != null) {
                    pq.offer(new ChunkEntry(i, MAPPER.readValue(line, MAP_TYPE)));
                }
            }
            while (!pq.isEmpty()) {
                ChunkEntry next = pq.poll();
                consumer.accept(next.record);
                String line = readers.get(next.chunkIndex).readLine();
                if (line != null) {
                    pq.offer(new ChunkEntry(next.chunkIndex, MAPPER.readValue(line, MAP_TYPE)));
                }
            }
        } finally {
            for (BufferedReader br : readers) {
                try {
                    br.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    /**
     * Drains deduplicated records (preserving first occurrence per comparator == 0).
     */
    public void drainDedup(Consumer<Map<String, Object>> consumer) throws IOException {
        final Map<String, Object>[] last = new Map[]{null};
        drainSorted(rec -> {
            if (last[0] == null || comparator.compare(last[0], rec) != 0) {
                last[0] = rec;
                consumer.accept(rec);
            }
        });
    }

    public int getSpillCount() {
        return spillCount;
    }

    public long getTotalSpilledBytes() {
        return totalSpilledBytes;
    }

    @Override
    public void close() throws IOException {
        for (Path f : spillFiles) {
            Files.deleteIfExists(f);
        }
        spillFiles.clear();
        inMemoryBuffer.clear();
        if (ownedTempDir) {
            Files.deleteIfExists(spillDir);
        }
    }

    private record ChunkEntry(int chunkIndex, Map<String, Object> record) {
    }

    public static Comparator<Map<String, Object>> fieldComparator(String fieldName, boolean ascending) {
        return (a, b) -> {
            Object va = a == null ? null : a.get(fieldName);
            Object vb = b == null ? null : b.get(fieldName);
            int cmp = compareValues(va, vb);
            return ascending ? cmp : -cmp;
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareValues(Object a, Object b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (a instanceof Number && b instanceof Number) {
            return toBigDecimal((Number) a).compareTo(toBigDecimal((Number) b));
        }
        if (a instanceof Comparable && a.getClass().isInstance(b)) {
            return ((Comparable) a).compareTo(b);
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static java.math.BigDecimal toBigDecimal(Number n) {
        if (n instanceof java.math.BigDecimal bd) return bd;
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            return java.math.BigDecimal.valueOf(n.longValue());
        }
        if (n instanceof java.math.BigInteger bi) {
            return new java.math.BigDecimal(bi);
        }
        return new java.math.BigDecimal(String.valueOf(n));
    }

    /**
     * Spill-backed GROUP_BY aggregation: sorts by groupKeyField on disk, then streams
     * contiguous groups to compute count and exact BigDecimal sum of valueField.
     */
    public void groupBySum(String groupKeyField, String valueField,
                           java.util.function.Consumer<Map<String, Object>> consumer) throws IOException {
        final Object[] currentKey = new Object[1];
        final boolean[] hasGroup = new boolean[1];
        final long[] count = new long[1];
        final java.math.BigDecimal[] sum = new java.math.BigDecimal[]{java.math.BigDecimal.ZERO};

        drainSorted(rec -> {
            Object k = rec == null ? null : rec.get(groupKeyField);
            if (!hasGroup[0]) {
                hasGroup[0] = true;
                currentKey[0] = k;
                count[0] = 0L;
                sum[0] = java.math.BigDecimal.ZERO;
            } else if (compareValues(currentKey[0], k) != 0) {
                Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put(groupKeyField, currentKey[0]);
                out.put("_count", count[0]);
                out.put(valueField + "_sum", sum[0]);
                consumer.accept(out);
                currentKey[0] = k;
                count[0] = 0L;
                sum[0] = java.math.BigDecimal.ZERO;
            }
            count[0]++;
            Object v = rec == null ? null : rec.get(valueField);
            if (v instanceof Number n) {
                sum[0] = sum[0].add(toBigDecimal(n));
            } else if (v != null) {
                try {
                    sum[0] = sum[0].add(new java.math.BigDecimal(String.valueOf(v).trim()));
                } catch (NumberFormatException ignored) {
                    // skip non-numeric value
                }
            }
        });
        if (hasGroup[0]) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put(groupKeyField, currentKey[0]);
            out.put("_count", count[0]);
            out.put(valueField + "_sum", sum[0]);
            consumer.accept(out);
        }
    }
}
