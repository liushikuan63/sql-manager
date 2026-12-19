package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B8 verification: JdbcRecordSource parallel sharded read via ParallelShardPlanner,
 * explicit 5M bounded extended budget, composite (updated_at, pk) TIMESTAMP_OVERLAP watermark,
 * and no watermark advancement on shard failure.
 */
public class R8B8ParallelShardAndWatermarkTest {

    @Test
    public void parallelFourShardReadMatchesSingleThreadAndFailingShardDoesNotAdvanceWatermark() throws Exception {
        String url = "jdbc:h2:mem:r8b8_shard_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            for (int i = 1; i <= 40; i++) {
                st.execute("INSERT INTO items (id, name) VALUES (" + i + ", 'item-" + i + "')");
            }

            JdbcTable table = new JdbcTable(JdbcDialect.MYSQL8, "PUBLIC", "items",
                    List.of(
                            new JdbcColumn(new FieldDefinition("id", ValueType.INT64, false), java.sql.Types.BIGINT, "BIGINT", 0, 0, false),
                            new JdbcColumn(new FieldDefinition("name", ValueType.STRING, false), java.sql.Types.VARCHAR, "VARCHAR", 64, 0, false)
                    ),
                    List.of("id"));

            // Extended budget allows 100,001..5,000,000 while legacy constructor rejects 100,001
            assertThrows(IllegalArgumentException.class,
                    () -> new JdbcBudgets(200, 100_001L, 300, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200));
            JdbcBudgets extended = JdbcBudgets.extended(200, 5_000_000L, 300, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200);
            assertEquals(5_000_000L, extended.maxRows());
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcBudgets.extended(200, 5_000_001L, 300, 65_536, JdbcBudgets.DEFAULT_BATCH_BYTES, 200));

            ExecutionHooks hooks = new ExecutionHooks() {
                public void checkMayWrite() {}
                public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
                public void afterCommit() {}
                public void afterRollback() {}
                public void outcomeUnknown() {}
            };
            JdbcPredicate allRows = JdbcPredicate.parse("id >= 0", new com.sqlmanager.etl.core.RecordSchema(
                    table.columns().stream().map(JdbcColumn::field).toList()));
            JdbcRecordSource source = new JdbcRecordSource(conn, table, allRows,
                    extended, hooks, false, List.of("id"));
            Set<Long> parallelIds = Collections.synchronizedSet(new TreeSet<>());
            source.readParallel(() -> DriverManager.getConnection(url, "sa", ""), "id", 4, null,
                    rec -> parallelIds.add((Long) rec.get("id")));

            assertEquals(40, parallelIds.size());
            assertEquals(1L, parallelIds.iterator().next());
            assertNotNull(source.resultWatermark());
            assertEquals(40L, ((Number) source.resultWatermark().values().get(0)).longValue());

            // Negative control: shard failure must abort and leave resultWatermark == null
            AtomicInteger opens = new AtomicInteger(0);
            JdbcRecordSource failingSource = new JdbcRecordSource(conn, table, allRows,
                    extended, hooks, false, List.of("id"));
            assertThrows(Exception.class, () -> failingSource.readParallel(() -> {
                if (opens.incrementAndGet() == 2) {
                    throw new IllegalStateException("SHARD_2_FAILED");
                }
                return DriverManager.getConnection(url, "sa", "");
            }, "id", 4, null, rec -> {}));
            assertNull(failingSource.resultWatermark());
        }
    }

    @Test
    public void compositeTimestampOverlapWatermarkCapturesSameSecondTieBreakerWithoutMissingRows() throws Exception {
        String url = "jdbc:h2:mem:r8b8_wm_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE events (id BIGINT PRIMARY KEY, updated_at TIMESTAMP NOT NULL)");
            Instant t1 = Instant.parse("2026-12-16T10:00:00Z");
            Instant t2 = Instant.parse("2026-12-16T10:00:05Z");
            try (var ps = conn.prepareStatement("INSERT INTO events (id, updated_at) VALUES (?, ?)")) {
                ps.setLong(1, 10L); ps.setTimestamp(2, Timestamp.from(t1)); ps.executeUpdate();
                ps.setLong(1, 11L); ps.setTimestamp(2, Timestamp.from(t1)); ps.executeUpdate();
                ps.setLong(1, 12L); ps.setTimestamp(2, Timestamp.from(t2)); ps.executeUpdate();
            }

            JdbcTable table = new JdbcTable(JdbcDialect.MYSQL8, "PUBLIC", "events",
                    List.of(
                            new JdbcColumn(new FieldDefinition("id", ValueType.INT64, false), java.sql.Types.BIGINT, "BIGINT", 0, 0, false),
                            new JdbcColumn(new FieldDefinition("updated_at", ValueType.INSTANT, false), java.sql.Types.TIMESTAMP, "TIMESTAMP", 19, 0, false)
                    ),
                    List.of("id"));

            // Tie-break at same timestamp t1 with previous pk=10 must include (t1, 11) and (t2, 12), skipping (t1, 10)
            ExecutionHooks hooks = new ExecutionHooks() {
                public void checkMayWrite() {}
                public CommitDecision beforeCommit() { return CommitDecision.ACKNOWLEDGED; }
                public void afterCommit() {}
                public void afterRollback() {}
                public void outcomeUnknown() {}
            };
            JdbcPredicate allEvents = JdbcPredicate.parse("id >= 0", new com.sqlmanager.etl.core.RecordSchema(
                    table.columns().stream().map(JdbcColumn::field).toList()));
            JdbcRecordSource src = new JdbcRecordSource(conn, table, allEvents,
                    JdbcBudgets.defaults(), hooks);
            List<Long> ids = new ArrayList<>();
            src.readWithWatermarkOverlap(new JdbcRecordSource.WatermarkOverlapSpec("updated_at", "id", 0L, t1, 10L),
                    (TypedRecord r) -> ids.add((Long) r.get("id")));
            assertEquals(List.of(11L, 12L), ids);
            assertNotNull(src.resultWatermark());
            assertEquals(List.of("updated_at", "id"), src.resultWatermark().columns());
            assertEquals(12L, ((Number) src.resultWatermark().values().get(1)).longValue());

            // With overlapSeconds=5 from t2, lower bound rewinds to t1 and re-reads all 3 rows safely
            JdbcRecordSource overlapSrc = new JdbcRecordSource(conn, table, allEvents,
                    JdbcBudgets.defaults(), hooks);
            List<Long> overlapIds = new ArrayList<>();
            overlapSrc.readWithWatermarkOverlap(new JdbcRecordSource.WatermarkOverlapSpec("updated_at", "id", 5L, t2, 12L),
                    (TypedRecord r) -> overlapIds.add((Long) r.get("id")));
            assertEquals(List.of(10L, 11L, 12L), overlapIds);
        }
    }
}
