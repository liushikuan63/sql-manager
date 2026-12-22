package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static com.sqlmanager.service.etl.EtlRejectContentVerifierTest.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real temporary data channels; measures bytes delivered by read(), not OS disk traffic or sidecar I/O. */
class EtlRejectPageCacheTest {
    @TempDir Path temporary;
    private final EtlRejectPageCache cache = new EtlRejectPageCache();
    private final EtlRejectPageCache.Version version = version("file", 1, 1);
    private final EtlRejectArtifactContract.Plan plan = plan(fields("STRING", false),
            budget().put("maxRows", 10000).put("maxBytes", 67108864));

    @Test void readsOnlyRequestedPhysicalRowsOnceWarm() throws Exception {
        StringBuilder all = new StringBuilder();
        for (int line = 1; line <= 10000; line++) all.append(row(line));
        byte[] raw = all.toString().getBytes(UTF_8);
        Path file = Files.write(temporary.resolve("rows.ndjson"), raw, StandardOpenOption.CREATE_NEW);
        ObjectNode descriptor = plan.identity().put("sizeBytes", raw.length).put("rowCount", 10000).put("sha256", hash(raw));
        List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(pool -> pool.getType() == MemoryType.HEAP).collect(Collectors.toList());
        assertFalse(pools.isEmpty());
        long maxWarmRead = 0;
        for (int[] request : new int[][]{{1, 1}, {201, 1}, {2001, 1}, {10000, 1}, {201, 200}, {2001, 200}, {9801, 200}}) {
            int line = request[0], limit = request[1];
            StringBuilder slice = new StringBuilder();
            for (int i = line; i < line + limit; i++) slice.append(row(i));
            byte[] expected = slice.toString().getBytes(UTF_8);
            AtomicLong bytes = new AtomicLong();
            try (FileChannel actual = FileChannel.open(file, StandardOpenOption.READ)) {
                FileChannel measured = counting(actual, bytes);
                pools.forEach(MemoryPoolMXBean::resetPeakUsage);
                long start = pools.stream().mapToLong(p -> p.getUsage().getUsed()).sum();
                long allocatedBefore = threadBytes();
                byte[] page = cache.read(measured, plan, descriptor, version, line - 1, limit);
                long allocated = allocatedBefore < 0 ? -1 : threadBytes() - allocatedBefore;
                // A whole-JVM upper bound (pool peaks need not coincide), not per-request live memory.
                long peak = pools.stream().mapToLong(p -> p.getPeakUsage().getUsed()).sum();
                System.out.printf("F23 line=%d limit=%d inputBytes=%d fileBytes=%d pageBytes=%d heapBefore=%d "
                                + "heapPoolPeaksSum=%d threadAllocatedBytes=%d%n",
                        line, limit, bytes.get(), raw.length, expected.length, start, peak, allocated);
                assertArrayEquals(expected, page);
                assertTrue(start > 0 && peak > 0);
                assertEquals(expected.length + (line == 1 ? raw.length : 0), bytes.get());
                if (line != 1) maxWarmRead = Math.max(maxWarmRead, bytes.get());
            }
        }
        assertTrue(maxWarmRead < raw.length, "warm read bytes=" + maxWarmRead + ", file bytes=" + raw.length);
    }

    private static long threadBytes() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof com.sun.management.ThreadMXBean)) return -1;
        com.sun.management.ThreadMXBean extended = (com.sun.management.ThreadMXBean) bean;
        if (!extended.isThreadAllocatedMemorySupported() || !extended.isThreadAllocatedMemoryEnabled()) return -1;
        return extended.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static String row(int line) { return envelope("\"雪😀\\n-" + line + "\""); }

    @Test void supportsMultipleRowsPartialLastPageEmptyFilesAndOverflowSafeBounds() throws Exception {
        String text = row(1) + row(2) + row(3);
        ObjectNode expected = descriptor(plan, text, 3);
        Path file = Files.write(temporary.resolve("multi.ndjson"), text.getBytes(UTF_8));
        assertArrayEquals((row(2) + row(3)).getBytes(UTF_8), page(file, expected, version, 1, 2));
        assertArrayEquals(row(3).getBytes(UTF_8), page(file, expected, version, 2, Integer.MAX_VALUE));
        assertArrayEquals(new byte[0], page(file, expected, version, 3, 1));
        assertArrayEquals(new byte[0], page(file, expected, version, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertArrayEquals(text.getBytes(UTF_8), page(file, expected, version, 0, 3));
        assertArrayEquals(new byte[0], page(Files.createFile(temporary.resolve("empty.ndjson")),
                descriptor(plan, "", 0), version, 0, 1));
    }

    @Test void rejectsUnverifiedRowsWrongCountsAndDigestChangesEvenOutsideThePage() throws Exception {
        String bad = row(1) + envelope("false"); // hash matches but this plan requires a string
        Path file = Files.write(temporary.resolve("invalid.ndjson"), bad.getBytes(UTF_8));
        ObjectNode malformed = descriptor(plan, bad, 2);
        assertThrows(EtlFlowException.class, () -> page(file, malformed, version, 0, 1));
        assertThrows(EtlFlowException.class, () -> page(file, malformed, version, 2, 1));
        String text = row(1) + row(2);
        Files.write(file, text.getBytes(UTF_8));
        ObjectNode expected = descriptor(plan, text, 2);
        assertArrayEquals(row(1).getBytes(UTF_8), page(file, expected, version, 0, 1));
        assertThrows(EtlFlowException.class, () -> page(file, expected.deepCopy().put("rowCount", 1), version, 0, 1));
        assertThrows(EtlFlowException.class, () -> page(file, descriptor(plan, row(1) + row(3), 2), version, 0, 1));
        Files.write(file, (row(1) + row(3)).getBytes(UTF_8));
        // A changed file key, mtime or ctime must each force a full check even for the unaffected first line.
        assertThrows(EtlFlowException.class, () -> page(file, expected, version("replacement", 1, 1), 0, 1));
        assertThrows(EtlFlowException.class, () -> page(file, expected, version("file", 2, 1), 0, 1));
        assertThrows(EtlFlowException.class, () -> page(file, expected, version("file", 1, 2), 0, 1));
        // Simulate identical attributes: only checking the requested bytes catches this change.
        assertThrows(IOException.class, () -> page(file, expected, version, 1, 1));
        assertThrows(IOException.class, () -> page(file, expected, version, 0, 2));
    }

    @Test void leastRecentlyUsedIndexIsEvictedAndReverified() throws Exception {
        String text = row(1) + row(2);
        Path file = Files.write(temporary.resolve("lru.ndjson"), text.getBytes(UTF_8));
        List<EtlRejectArtifactContract.Plan> plans = new ArrayList<>();
        for (int i = 1; i <= EtlRejectPageCache.MAX_ENTRIES + 1; i++) {
            plans.add(EtlRejectArtifactContractTest.plan(i, 0, plan.recordFields(), plan.budget()));
        }
        int last = plans.size() - 1;
        for (int i = 0; i < last; i++) assertTrue(firstLineReadBytes(file, text, plans.get(i)) > Files.size(file));
        assertEquals(row(1).getBytes(UTF_8).length, firstLineReadBytes(file, text, plans.get(0)));
        assertTrue(firstLineReadBytes(file, text, plans.get(last)) > Files.size(file));
        assertEquals(row(1).getBytes(UTF_8).length, firstLineReadBytes(file, text, plans.get(0)));
        assertTrue(firstLineReadBytes(file, text, plans.get(1)) > Files.size(file));
    }

    @Test void concurrentFirstReadsShareOneVerificationNotOneCursor() throws Exception {
        String text = row(1) + row(2);
        Path file = Files.write(temporary.resolve("concurrent.ndjson"), text.getBytes(UTF_8));
        ObjectNode expected = descriptor(plan, text, 2);
        AtomicLong bytes = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<byte[]>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                int after = i;
                results.add(executor.submit(() -> {
                    try (FileChannel input = FileChannel.open(file, StandardOpenOption.READ)) {
                        start.await();
                        return cache.read(counting(input, bytes), plan, expected, version, after, 1);
                    }
                }));
            }
            start.countDown();
            for (int i = 0; i < 2; i++) assertArrayEquals(row(i + 1).getBytes(UTF_8), results.get(i).get(10, TimeUnit.SECONDS));
            assertEquals(2 * Files.size(file), bytes.get()); // one scan, two disjoint rows
        } finally { executor.shutdownNow(); }
    }

    private long firstLineReadBytes(Path file, String text, EtlRejectArtifactContract.Plan owner) throws Exception {
        AtomicLong bytes = new AtomicLong();
        try (FileChannel input = FileChannel.open(file, StandardOpenOption.READ)) {
            assertArrayEquals(row(1).getBytes(UTF_8), cache.read(counting(input, bytes), owner,
                    descriptor(owner, text, 2), version, 0, 1));
        }
        return bytes.get();
    }

    private byte[] page(Path file, ObjectNode expected, EtlRejectPageCache.Version stamp, int after, int limit) throws IOException {
        try (FileChannel input = FileChannel.open(file, StandardOpenOption.READ)) {
            return cache.read(input, plan, expected, stamp, after, limit);
        }
    }

    private static EtlRejectPageCache.Version version(String key, int modified, int changed) {
        return new EtlRejectPageCache.Version(key, FileTime.fromMillis(modified), FileTime.fromMillis(changed));
    }

    private static ObjectNode descriptor(EtlRejectArtifactContract.Plan owner, String text, int rows) throws Exception {
        byte[] raw = text.getBytes(UTF_8);
        return owner.identity().put("sizeBytes", raw.length).put("rowCount", rows).put("sha256", hash(raw));
    }

    private static FileChannel counting(FileChannel file, AtomicLong bytes) {
        Answer<Object> forward = AdditionalAnswers.delegatesTo(file);
        return mock(FileChannel.class, call -> {
            Object result = forward.answer(call);
            if ("read".equals(call.getMethod().getName())) bytes.addAndGet(Math.max(0L, ((Number) result).longValue()));
            return result;
        });
    }
}
