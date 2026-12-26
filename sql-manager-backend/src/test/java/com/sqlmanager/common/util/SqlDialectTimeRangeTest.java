package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlDialectTimeRangeTest {
    @Test
    void upperBoundaryAloneExecutesAndKeepsTheInclusiveEnd() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:time-boundary-" + UUID.randomUUID());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events (\"created_at\" TIMESTAMP)");
            statement.execute("INSERT INTO events VALUES (TIMESTAMP '2026-01-01 00:00:00'), (TIMESTAMP '2026-01-02 00:00:00')");
            String condition = SqlDialectUtil.buildTimeRangeCondition("created_at", null, "2026-01-01 00:00:00", "POSTGRESQL");
            assertEquals("(\"created_at\" <= TIMESTAMP '2026-01-01 00:00:00')", condition);
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM events WHERE " + condition)) {
                rs.next(); assertEquals(1L, rs.getLong(1));
            }
        }
    }

    @Test
    void postgresAndHighGoTimeFieldsKeepTheirCaseOnBothBoundaries() {
        for (String type : new String[]{"POSTGRESQL", "HIGHGO"}) {
            assertEquals("(\"CreatedAt\" >= TIMESTAMP '2026-01-01 00:00:00' AND \"CreatedAt\" <= TIMESTAMP '2026-01-02 00:00:00')",
                    SqlDialectUtil.buildTimeRangeCondition("CreatedAt", "2026-01-01 00:00:00", "2026-01-02 00:00:00", type));
        }
    }

    @Test
    void otherBoundaryFormsKeepTheirExistingSemantics() {
        assertEquals("(created_at >= '2026-01-01 00:00:00')",
                SqlDialectUtil.buildTimeRangeCondition("created_at", "2026-01-01 00:00:00", null, "MYSQL"));
        assertEquals("(created_at >= '2026-01-01 00:00:00' AND created_at <= '2026-01-02 00:00:00')",
                SqlDialectUtil.buildTimeRangeCondition("created_at", "2026-01-01 00:00:00", "2026-01-02 00:00:00", "MYSQL"));
        assertEquals("", SqlDialectUtil.buildTimeRangeCondition("created_at", null, null, "MYSQL"));
    }
}
