package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class BatchReaderFilterCountTest {
    @Test
    void countUsesTheSameParenthesizedOrFilterAndTimeWindowAsMigrationReads() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:filter-count-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE records (id INT, state VARCHAR(20), created_at TIMESTAMP)");
            statement.execute("INSERT INTO records VALUES (1,'READY',TIMESTAMP '2025-01-01 00:00:00'),"
                    + "(2,'DONE',TIMESTAMP '2026-01-02 00:00:00'),(3,'OTHER',TIMESTAMP '2026-01-02 00:00:00')");
            MigrationContext context = MigrationContext.builder().srcDbType("POSTGRESQL").srcTable("records")
                    .whereCondition("state = 'READY' OR state = 'DONE'").timeField("created_at")
                    .timeStart("2026-01-01 00:00:00").build();

            assertEquals(1L, new BatchReader().countTotalRows(connection, context));
        }
    }

    @Test
    void countPrimaryKeyRangeAndBothReadersShareTheSameOrFilterAndTimeWindow() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:filter-range-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE records (id INT PRIMARY KEY, state VARCHAR(20), created_at TIMESTAMP)");
            statement.execute("INSERT INTO records VALUES (1,'READY',TIMESTAMP '2025-01-01 00:00:00'),"
                    + "(2,'DONE',TIMESTAMP '2026-01-02 00:00:00'),(3,'OTHER',TIMESTAMP '2026-01-02 00:00:00')");
            MigrationContext context = filteredContext("POSTGRESQL");
            context.setTimeField("created_at");
            context.setTimeStart("2026-01-01 00:00:00");
            BatchReader reader = new BatchReader();

            assertEquals(1L, reader.countTotalRows(connection, context));
            assertArrayEquals(new long[]{2L, 2L}, reader.readPkMinMax(connection, context, "id"));
            BatchReader.BatchResult ordinary = reader.readBatch(connection, context, null);
            BatchReader.BatchResult sharded = reader.readBatchShard(connection, context, null, 1L, 3L);
            assertEquals(1, ordinary.getRows().size());
            assertEquals(2, ((Number) ordinary.getRows().get(0)[0]).intValue());
            assertEquals(1, sharded.getRows().size());
            assertEquals(2, ((Number) sharded.getRows().get(0)[0]).intValue());
        }
    }

    @Test
    void oracleFamilyFiltersFailBeforeJdbcForBothCursorModesAndPrimaryKeyShapes() {
        for (String type : Arrays.asList("ORACLE", "DAMENG")) {
            for (boolean indexedTime : Arrays.asList(false, true)) {
                for (boolean primaryKey : Arrays.asList(false, true)) {
                    MigrationContext context = filteredContext(type);
                    if (!primaryKey) context.setPrimaryKeyColumns(Collections.emptyList());
                    if (indexedTime) {
                        context.setTimeField("CREATED_AT");
                        context.setTimeStart("2026-01-01 00:00:00");
                        context.setTimeCursorIndexed(true);
                        context.setTimeCursorIndexName("IDX_CREATED_AT");
                    }
                    Connection connection = mock(Connection.class);
                    BatchReader reader = new BatchReader();

                    SQLException failure = assertThrows(SQLException.class,
                            () -> reader.readBatch(connection, context, null));

                    assertTrue(failure.getMessage().contains("过滤范围"), failure.getMessage());
                    verifyNoInteractions(connection);
                }
            }
        }
    }

    @Test
    void unsupportedFiltersCannotReachCountRangeProbeOrShardRead() {
        for (String type : Arrays.asList("ORACLE", "DAMENG", "MYSQL", "POSTGRESQL")) {
            MigrationContext context = filteredContext(type);
            if ("MYSQL".equals(type) || "POSTGRESQL".equals(type)) {
                context.setWhereCondition("LOWER(state) = 'ready'");
            }
            Connection connection = mock(Connection.class);
            BatchReader reader = new BatchReader();

            assertThrows(SQLException.class, () -> reader.countTotalRows(connection, context));
            assertThrows(SQLException.class, () -> reader.readPkMinMax(connection, context, "id"));
            assertThrows(SQLException.class, () -> reader.readBatchShard(connection, context, null, 1L, 3L));
            verifyNoInteractions(connection);
        }
    }

    @Test
    void malformedPersistedTimeRangeFailsBeforeAnySourceQuery() {
        for (String field : Arrays.asList("", "created_at; SELECT 1", "created_at")) {
            MigrationContext context = filteredContext("POSTGRESQL");
            context.setTimeField(field);
            context.setTimeStart("2026-02-30 00:00:00");
            Connection connection = mock(Connection.class);

            assertThrows(SQLException.class, () -> new BatchReader().readBatch(connection, context, null));
            assertThrows(SQLException.class, () -> new BatchReader().countTotalRows(connection, context));
            verifyNoInteractions(connection);
        }
    }

    private MigrationContext filteredContext(String type) {
        return MigrationContext.builder().srcDbType(type).srcTable("records")
                .whereCondition("state = 'READY' OR state = 'DONE'")
                .primaryKeyColumns(Collections.singletonList("id"))
                .columnMappings(Collections.singletonList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("id").build()))
                .readBatchSize(10).build();
    }
}
