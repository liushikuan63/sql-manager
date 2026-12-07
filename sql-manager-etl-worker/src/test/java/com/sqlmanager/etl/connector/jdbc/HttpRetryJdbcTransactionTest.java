package com.sqlmanager.etl.connector.jdbc;

import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpRecordSourceTestSupport;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sqlmanager.etl.connector.jdbc.JdbcTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actual HTTP source and real H2 transaction, with offline transport and advertised PG dialect. */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class HttpRetryJdbcTransactionTest {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void laterPageRetryEitherCommitsAllRowsOnceOrRollsBackAnAlreadyFlushedBatch(boolean recovered) throws Exception {
        RecordSchema schema = new RecordSchema(List.of(new FieldDefinition("id", ValueType.INT64, false)));
        AtomicReference<HttpRecordSourceTestSupport.Exchange> exchange = new AtomicReference<>();
        Hooks hooks = new Hooks();
        hooks.before = () -> {
            assertEquals(3, exchange.get().responseCloses());
            assertEquals(3, exchange.get().transportCloses());
        };
        try (Connection admin = open(database())) {
            sql(admin, "CREATE TABLE " + table("dst") + " (\"id\" BIGINT PRIMARY KEY)");
            try (Probe sink = new Probe(DriverManager.getConnection(admin.getMetaData().getURL()))) {
                RecordJdbcPlan plan = new RecordJdbcPlan(schema, snapshot(admin, "dst"),
                        List.of(new JdbcBatchPlan.Mapping("id", "id")), limits(1, 100, 1024, 4096));
                var opened = HttpRecordSourceTestSupport.inMemoryJsonSequence("https://api.example.test/orders", schema,
                        RecordFileLimits.defaults(), 4096, 2, 1, hooks,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(8),
                        new HttpRecordSourceTestSupport.Reply(200, Map.of("link", List.of("</page/2>; rel=next")), bytes("[{\"id\":1}]")),
                        new HttpRecordSourceTestSupport.Reply(503, Map.of(), bytes("PRIVATE_ERROR_BODY")),
                        new HttpRecordSourceTestSupport.Reply(recovered ? 200 : 503, Map.of(), bytes(recovered ? "[{\"id\":2}]" : "PRIVATE_ERROR_BODY")));
                exchange.set(opened);

                ExecutionResult result = new RecordJdbcExecutor().execute(opened.source(), sink.connection, plan, hooks);

                assertEquals(3, opened.opens());
                assertEquals(3, opened.executions());
                assertEquals(3, opened.responseCloses());
                assertEquals(3, opened.transportCloses());
                assertEquals(recovered ? 2 : 1, opened.bodyRequests());
                assertEquals(recovered ? 2 : 1, sink.batches, "First-page batch must really execute before the later-page failure");
                assertEquals(recovered ? 2 : 1, result.batchedRows());
                assertEquals(recovered ? 2 : 0, result.committedRows());
                assertEquals(recovered ? 2 : 0, count(admin, "dst"));
                assertEquals(recovered ? 1 : 0, sink.commits);
                assertEquals(recovered ? 0 : 1, sink.rollbacks);
                assertEquals(recovered ? 1 : 0, hooks.beforeCommits.get());
                assertEquals(recovered ? 1 : 0, hooks.afterCommits.get());
                assertEquals(recovered ? 0 : 1, hooks.rollbacks.get());
                assertEquals(0, hooks.unknowns.get());
                assertEquals(recovered ? ExecutionResult.Status.SUCCEEDED : ExecutionResult.Status.FAILED, result.status());
                assertEquals(recovered ? ExecutionResult.TargetState.COMMITTED : ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
                assertEquals(recovered ? FailureCode.NONE : FailureCode.READ_FAILED, result.code());
            }
        }
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static final class Hooks implements ExecutionHooks {
        final AtomicInteger beforeCommits = new AtomicInteger();
        final AtomicInteger afterCommits = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final AtomicInteger unknowns = new AtomicInteger();
        Runnable before = () -> { };
        public void checkMayWrite() { }
        public CommitDecision beforeCommit() { before.run(); beforeCommits.incrementAndGet(); return CommitDecision.ACKNOWLEDGED; }
        public void afterCommit() { afterCommits.incrementAndGet(); }
        public void afterRollback() { rollbacks.incrementAndGet(); }
        public void outcomeUnknown() { unknowns.incrementAndGet(); }
    }
}
