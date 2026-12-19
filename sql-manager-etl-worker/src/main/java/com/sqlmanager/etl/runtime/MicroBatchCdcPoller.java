package com.sqlmanager.etl.runtime;

import java.util.List;
import java.util.Map;

/**
 * R6-B8 (REQ-17): Micro-batch CDC poller advancing a durable cursor across incremental change batches.
 */
public final class MicroBatchCdcPoller {

    public record CdcBatchResult(
            long previousCursor,
            long nextCursor,
            int eventCount,
            int insertCount,
            int updateCount,
            int deleteCount) {}

    @FunctionalInterface
    public interface ChangeFetcher {
        List<Map<String, Object>> fetchAfter(long exclusiveCursor, int limit) throws Exception;
    }

    private final String cursorColumn;
    private final String opColumn;
    private final int batchSize;
    private long currentCursor;

    public MicroBatchCdcPoller(String cursorColumn, String opColumn, int batchSize, long initialCursor) {
        this.cursorColumn = cursorColumn;
        this.opColumn = opColumn;
        this.batchSize = Math.max(1, batchSize);
        this.currentCursor = initialCursor;
    }

    public CdcBatchResult pollOnce(ChangeFetcher fetcher) throws Exception {
        long prev = this.currentCursor;
        List<Map<String, Object>> events = fetcher.fetchAfter(prev, batchSize);
        int inserts = 0;
        int updates = 0;
        int deletes = 0;
        long maxCursor = prev;
        if (events != null) {
            for (Map<String, Object> evt : events) {
                Object c = evt.get(cursorColumn);
                if (c instanceof Number) {
                    long v = ((Number) c).longValue();
                    if (v > maxCursor) {
                        maxCursor = v;
                    }
                }
                String op = String.valueOf(evt.getOrDefault(opColumn, "INSERT")).toUpperCase();
                if ("DELETE".equals(op) || "D".equals(op)) {
                    deletes++;
                } else if ("UPDATE".equals(op) || "U".equals(op)) {
                    updates++;
                } else {
                    inserts++;
                }
            }
        }
        this.currentCursor = maxCursor;
        int count = events == null ? 0 : events.size();
        return new CdcBatchResult(prev, maxCursor, count, inserts, updates, deletes);
    }

    public long getCurrentCursor() {
        return currentCursor;
    }
}
