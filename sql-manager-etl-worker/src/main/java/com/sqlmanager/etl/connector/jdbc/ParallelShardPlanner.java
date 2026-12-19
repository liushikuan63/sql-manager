package com.sqlmanager.etl.connector.jdbc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * R6-B5 (REQ-10, REQ-11): Plans non-overlapping numeric primary-key shards
 * with optional incremental watermark lower-bound tightening, and executes them in parallel.
 */
public final class ParallelShardPlanner {

    public static final int MAX_PARALLELISM = 16;

    public record ShardRange(int index, long lowerInclusive, long upperInclusive) {}

    private ParallelShardPlanner() {}

    public static List<ShardRange> plan(long minId, long maxId, int parallelism, Long watermarkExclusiveLower) {
        long effectiveMin = minId;
        if (watermarkExclusiveLower != null && watermarkExclusiveLower >= effectiveMin) {
            effectiveMin = watermarkExclusiveLower + 1L;
        }
        if (effectiveMin > maxId) {
            return Collections.emptyList();
        }
        int shards = Math.max(1, Math.min(MAX_PARALLELISM, parallelism));
        long total = (maxId - effectiveMin) + 1L;
        if (total < shards) {
            shards = (int) total;
        }
        long baseSize = total / shards;
        long remainder = total % shards;

        List<ShardRange> ranges = new ArrayList<>(shards);
        long cursor = effectiveMin;
        for (int i = 0; i < shards; i++) {
            long len = baseSize + (i < remainder ? 1L : 0L);
            long upper = cursor + len - 1L;
            ranges.add(new ShardRange(i, cursor, upper));
            cursor = upper + 1L;
        }
        return Collections.unmodifiableList(ranges);
    }

    public static <T> List<T> executeShards(List<ShardRange> ranges, ShardReader<T> reader)
            throws InterruptedException, ExecutionException {
        if (ranges == null || ranges.isEmpty()) {
            return Collections.emptyList();
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(ranges.size(), MAX_PARALLELISM));
        try {
            List<Callable<List<T>>> tasks = new ArrayList<>(ranges.size());
            for (ShardRange range : ranges) {
                tasks.add(() -> reader.read(range));
            }
            List<Future<List<T>>> futures = pool.invokeAll(tasks);
            List<T> merged = new ArrayList<>();
            for (Future<List<T>> f : futures) {
                merged.addAll(f.get());
            }
            return merged;
        } finally {
            pool.shutdownNow();
        }
    }

    @FunctionalInterface
    public interface ShardReader<T> {
        List<T> read(ShardRange range) throws Exception;
    }
}
