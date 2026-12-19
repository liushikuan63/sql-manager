package com.sqlmanager.etl.connector.jdbc;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B11 (REQ-R8-17): Worker custom querySql source safety & read execution tests.
 */
class R8B11CustomQuerySourceTest {

    @Test
    void customQueryReadsRowsAndBlocksUnsafeSql() throws Exception {
        String url = "jdbc:h2:mem:r8b11_qsrc_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE sales (id INT PRIMARY KEY, region VARCHAR(32), amount INT)");
                st.execute("INSERT INTO sales VALUES (1, 'APAC', 100), (2, 'APAC', 250), (3, 'EMEA', 50)");
            }

            List<Map<String, Object>> out = new ArrayList<>();
            long count = JdbcRecordSource.readCustomQuery(
                    conn,
                    "SELECT region, SUM(amount) AS total_amount FROM sales GROUP BY region ORDER BY region",
                    JdbcBudgets.defaults(),
                    out::add);
            assertEquals(2L, count);
            assertEquals(2, out.size());
            assertEquals("APAC", out.get(0).get("REGION"));
            assertEquals(350L, ((Number) out.get(0).get("TOTAL_AMOUNT")).longValue());

            assertThrows(IllegalArgumentException.class, () ->
                    JdbcRecordSource.validateReadOnlyQuerySql("DELETE FROM sales WHERE id = 1"));
            assertThrows(IllegalArgumentException.class, () ->
                    JdbcRecordSource.validateReadOnlyQuerySql("SELECT 1; DROP TABLE sales"));
            assertThrows(IllegalArgumentException.class, () ->
                    JdbcRecordSource.validateReadOnlyQuerySql("WITH x AS (DELETE FROM sales RETURNING *) SELECT * FROM x"));
        }
    }
}
