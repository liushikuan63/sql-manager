package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;

final class FileDagRecordSource implements RecordSource {
    private record Delivery(String node, TypedRecord row, long bytes) { }
    private final FileDagProgram program;
    private final JdbcBudgets budgets;
    private final ExecutionHooks hooks;
    private final long started;
    private final NodeMetrics metrics;
    private final List<ChainRecordSource> inputs = new ArrayList<>();
    private final Map<String, Long> arrivals = new HashMap<>();
    private final ArrayBlockingQueue<Delivery> queue = new ArrayBlockingQueue<>(64);
    private long queuedBytes;
    private long rawRows;
    private boolean closeAttempted;
    private boolean closeFailed;

    FileDagRecordSource(FileDagProgram program, Map<String, RecordSource> sources, JdbcBudgets budgets,
                        ExecutionHooks hooks, long started) {
        this(program, sources, budgets, hooks, started, null);
    }

    FileDagRecordSource(FileDagProgram program, Map<String, RecordSource> sources, JdbcBudgets budgets,
                        ExecutionHooks hooks, long started, NodeMetrics metrics) {
        if (program == null || sources == null || budgets == null || hooks == null
                || !sources.keySet().equals(program.sources.keySet()) || sources.values().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("DAG_SOURCE_ARGUMENT");
        }
        this.program = program;
        this.budgets = budgets;
        this.hooks = hooks;
        this.started = started;
        this.metrics = metrics;
        if (metrics != null) for (FileDagProgram.Node node : program.nodes.values()) metrics.register(node.id(), node.kind());
        for (String id : program.sources.keySet()) {
            inputs.add(ChainRecordSource.route(ObservedRecordSource.wrap(sources.get(id), metrics, id, "FILE_SOURCE"),
                    (row, consumer) -> route(id, row, consumer),
                    hooks, started, budgets.timeoutSeconds()));
        }
    }

    @Override
    public void read(RowConsumer consumer) throws Exception {
        if (consumer == null || closeAttempted) throw new IllegalStateException("DAG_SOURCE_STATE");
        for (ChainRecordSource input : inputs) input.read(consumer);
    }

    private void route(String source, TypedRecord row, RowConsumer consumer) throws Exception {
        if (++rawRows > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        if (!queue.isEmpty() || queuedBytes != 0) throw new IllegalStateException("DAG_SOURCE_STATE");
        enqueue(source, row);
        try {
            Delivery delivery;
            while ((delivery = queue.poll()) != null) {
                queuedBytes -= delivery.bytes();
                checkpoint();
                FileDagProgram.Node node = program.nodes.get(delivery.node());
                long count = arrivals.merge(node.id(), 1L, Long::sum);
                if (count > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
                TypedRecord output = node.transform() == null ? delivery.row() : node.transform().apply(delivery.row(), metrics);
                if (metrics != null && "UNION_ALL".equals(node.kind())) {
                    metrics.record(node.id(), NodeMetrics.Outcome.OUTPUT, 1, null);
                }
                if (output == null) continue;
                checkpoint();
                if ("JDBC_SINK".equals(node.kind())) consumer.accept(output);
                else for (String next : node.next()) enqueue(next, output);
            }
        } finally {
            queue.clear();
            queuedBytes = 0;
        }
    }

    private void enqueue(String id, TypedRecord row) throws Exception {
        FileDagProgram.Node node = program.nodes.get(id);
        long bytes = TransformChain.check(node.schema(), node.fields(), row, budgets.maxValueBytes());
        if (queuedBytes + bytes > budgets.maxBatchBytes() || !queue.offer(new Delivery(id, row, bytes))) {
            throw new RecordSource.LimitExceeded(FailureCode.BATCH_LIMIT_EXCEEDED);
        }
        queuedBytes += bytes;
    }

    private void checkpoint() throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new ExecutionHooks.Halt(FailureCode.CANCELLED);
        if (System.nanoTime() - started >= budgets.timeoutSeconds() * 1000000000L) throw new SQLTimeoutException("TIMEOUT");
        try { hooks.checkMayWrite(); }
        catch (ExecutionHooks.Halt halt) { throw halt; }
        catch (Exception failure) { throw new IOException("HOOK_FAILED"); }
    }

    @Override
    public void close() throws Exception {
        if (!closeAttempted) {
            closeAttempted = true;
            for (ChainRecordSource input : inputs) {
                try { input.close(); }
                catch (Throwable failure) { closeFailed = true; }
            }
        }
        if (closeFailed) throw new IOException("DAG_SOURCE_CLOSE_FAILED");
    }
}
