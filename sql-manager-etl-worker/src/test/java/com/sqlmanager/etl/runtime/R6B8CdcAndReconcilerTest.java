package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class R6B8CdcAndReconcilerTest {

    @Test
    void postRunReconcilerDetectsExactMatchAndMismatch() {
        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("id", 1);
        r1.put("amount", 100);
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("id", 2);
        r2.put("amount", 200);

        PostRunReconciler.ReconciliationReport ok = PostRunReconciler.reconcile(
                Arrays.asList(r1, r2), Arrays.asList(r1, r2));
        assertTrue(ok.matched());
        assertTrue(ok.checksumMatched());
        assertEquals(0L, ok.rowDiff());

        Map<String, Object> tampered = new LinkedHashMap<>(r2);
        tampered.put("amount", 999);
        PostRunReconciler.ReconciliationReport bad = PostRunReconciler.reconcile(
                Arrays.asList(r1, r2), Arrays.asList(r1, tampered));
        assertFalse(bad.matched());
        assertFalse(bad.checksumMatched());
    }

    @Test
    void microBatchCdcPollerAdvancesCursorWithoutReprocessing() throws Exception {
        Map<String, Object> e1 = new LinkedHashMap<>();
        e1.put("seq", 101L);
        e1.put("op", "INSERT");
        Map<String, Object> e2 = new LinkedHashMap<>();
        e2.put("seq", 102L);
        e2.put("op", "UPDATE");
        Map<String, Object> e3 = new LinkedHashMap<>();
        e3.put("seq", 103L);
        e3.put("op", "DELETE");
        List<Map<String, Object>> log = Arrays.asList(e1, e2, e3);

        MicroBatchCdcPoller poller = new MicroBatchCdcPoller("seq", "op", 2, 100L);
        MicroBatchCdcPoller.CdcBatchResult first = poller.pollOnce((cursor, limit) ->
                log.stream().filter(m -> ((Number) m.get("seq")).longValue() > cursor).limit(limit).toList());
        assertEquals(102L, first.nextCursor());
        assertEquals(2, first.eventCount());
        assertEquals(1, first.insertCount());
        assertEquals(1, first.updateCount());

        MicroBatchCdcPoller.CdcBatchResult second = poller.pollOnce((cursor, limit) ->
                log.stream().filter(m -> ((Number) m.get("seq")).longValue() > cursor).limit(limit).toList());
        assertEquals(103L, second.nextCursor());
        assertEquals(1, second.deleteCount());

        MicroBatchCdcPoller.CdcBatchResult third = poller.pollOnce((cursor, limit) -> Collections.emptyList());
        assertEquals(0, third.eventCount());
        assertEquals(103L, poller.getCurrentCursor());
    }
}
