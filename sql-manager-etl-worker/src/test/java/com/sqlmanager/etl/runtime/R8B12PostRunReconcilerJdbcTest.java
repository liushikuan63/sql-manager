package com.sqlmanager.etl.runtime;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B12 (REQ-R8-18): Worker PostRunReconciler real JDBC comparison and fail-closed query-error test.
 */
class R8B12PostRunReconcilerJdbcTest {

    @Test
    void typedCanonicalSeparatesNullTextNumberTextAndUsesBinaryContents() {
        Map<String, Object> nullValue = new LinkedHashMap<>();
        nullValue.put("value", null);
        Map<String, Object> sentinelText = new LinkedHashMap<>();
        sentinelText.put("value", "<NULL>");
        assertNotEquals(PostRunReconciler.checksum(Collections.singletonList(nullValue)),
                PostRunReconciler.checksum(Collections.singletonList(sentinelText)));

        Map<String, Object> number = new LinkedHashMap<>();
        number.put("value", 1);
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("value", "1");
        assertNotEquals(PostRunReconciler.checksum(Collections.singletonList(number)),
                PostRunReconciler.checksum(Collections.singletonList(text)));

        Map<String, Object> binaryOne = new LinkedHashMap<>();
        binaryOne.put("value", new byte[]{1, 2, 3});
        Map<String, Object> binaryTwo = new LinkedHashMap<>();
        binaryTwo.put("value", new byte[]{1, 2, 3});
        Map<String, Object> binaryDifferent = new LinkedHashMap<>();
        binaryDifferent.put("value", new byte[]{1, 2, 4});
        assertEquals(PostRunReconciler.checksum(Collections.singletonList(binaryOne)),
                PostRunReconciler.checksum(Collections.singletonList(binaryTwo)));
        assertNotEquals(PostRunReconciler.checksum(Collections.singletonList(binaryOne)),
                PostRunReconciler.checksum(Collections.singletonList(binaryDifferent)));

        Map<String, Object> second = new LinkedHashMap<>();
        second.put("value", "line, with = delimiters");
        assertEquals(PostRunReconciler.checksum(Arrays.asList(number, second)),
                PostRunReconciler.checksum(Arrays.asList(second, number)));
        assertFalse(PostRunReconciler.reconcile(null, Collections.emptyList()).matched());
    }

    @Test
    void reconcileJdbcMatchesDetectsMismatchAndThrowsOnMissingTable() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        try (Connection src = DriverManager.getConnection("jdbc:h2:mem:r8b12_w_src_" + suffix + ";DB_CLOSE_DELAY=-1", "sa", "");
             Connection dst = DriverManager.getConnection("jdbc:h2:mem:r8b12_w_dst_" + suffix + ";DB_CLOSE_DELAY=-1", "sa", "");
             Statement s1 = src.createStatement();
             Statement s2 = dst.createStatement()) {
            s1.execute("CREATE TABLE items (id INT PRIMARY KEY, name VARCHAR(64))");
            s2.execute("CREATE TABLE items (id INT PRIMARY KEY, name VARCHAR(64))");
            s1.execute("INSERT INTO items VALUES (1, 'a'), (2, 'b')");
            s2.execute("INSERT INTO items VALUES (1, 'a'), (2, 'b')");

            PostRunReconciler.ReconciliationReport matched = PostRunReconciler.reconcileJdbc(src, "items", dst, "items", 100);
            assertTrue(matched.matched());
            assertTrue(matched.checksumMatched());
            assertEquals(2L, matched.sourceRowCount());
            assertEquals(2L, matched.targetRowCount());

            s2.execute("UPDATE items SET name = 'corrupted' WHERE id = 2");
            PostRunReconciler.ReconciliationReport mismatch = PostRunReconciler.reconcileJdbc(src, "items", dst, "items", 100);
            assertFalse(mismatch.matched());
            assertFalse(mismatch.checksumMatched());

            // Missing table must fail loudly with SQLException, never return 0/matched
            assertThrows(SQLException.class, () -> PostRunReconciler.reconcileJdbc(src, "no_such_table", dst, "items", 100));
        }
    }
}
