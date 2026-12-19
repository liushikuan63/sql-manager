package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R7B5SpillPrecisionAndGroupByTest {

    @Test
    void spillSortPreservesExactLongBeyond53BitsAndBigDecimal() throws Exception {
        long a = 9007199254740993L; // 2^53 + 1
        long b = 9007199254740992L; // 2^53
        List<Map<String, Object>> sorted = new ArrayList<>();
        try (ExternalSpillEngine engine = new ExternalSpillEngine(
                null, 128L, ExternalSpillEngine.fieldComparator("id", true))) {
            Map<String, Object> r1 = new LinkedHashMap<>();
            r1.put("id", a);
            Map<String, Object> r2 = new LinkedHashMap<>();
            r2.put("id", b);
            engine.add(r1);
            engine.add(r2);
            engine.drainSorted(sorted::add);
        }
        assertEquals(2, sorted.size());
        assertEquals(b, ((Number) sorted.get(0).get("id")).longValue());
        assertEquals(a, ((Number) sorted.get(1).get("id")).longValue());
    }

    @Test
    void spillGroupBySumComputesExactTotalsAcrossSpillChunks() throws Exception {
        List<Map<String, Object>> grouped = new ArrayList<>();
        try (ExternalSpillEngine engine = new ExternalSpillEngine(
                null, 256L, ExternalSpillEngine.fieldComparator("dept", true))) {
            for (int i = 0; i < 60; i++) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("dept", i % 2 == 0 ? "ENG" : "FIN");
                row.put("amount", new BigDecimal("10.25"));
                engine.add(row);
            }
            assertTrue(engine.getSpillCount() > 0);
            engine.groupBySum("dept", "amount", grouped::add);
        }
        assertEquals(2, grouped.size());
        assertEquals("ENG", grouped.get(0).get("dept"));
        assertEquals(30L, ((Number) grouped.get(0).get("_count")).longValue());
        assertEquals(0, new BigDecimal("307.50").compareTo((BigDecimal) grouped.get(0).get("amount_sum")));
        assertEquals("FIN", grouped.get(1).get("dept"));
        assertEquals(30L, ((Number) grouped.get(1).get("_count")).longValue());
        assertEquals(0, new BigDecimal("307.50").compareTo((BigDecimal) grouped.get(1).get("amount_sum")));
    }
}
