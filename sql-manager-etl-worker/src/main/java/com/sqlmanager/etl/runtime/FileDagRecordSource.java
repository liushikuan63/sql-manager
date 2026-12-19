package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.DagOperatorFailure;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcBudgets;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;

import java.io.IOException;
import java.sql.SQLTimeoutException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Two-phase DAG read: phase 1 drains every state source in node-id order and builds LOOKUP /
 * JOIN state without delivering anything; phase 2 drains every other source in node-id order
 * and routes rows through the graph to the single JDBC sink.
 */
final class FileDagRecordSource implements RecordSource {
    private record Delivery(String node, FileDagProgram.Port port, TypedRecord row, long bytes) { }
    private final FileDagProgram program;
    private final JdbcBudgets budgets;
    private final ExecutionHooks hooks;
    private final long started;
    private final NodeMetrics metrics;
    private final Map<String, ChainRecordSource> inputs = new LinkedHashMap<>();
    private final Map<String, TransformChain.Execution> executions = new LinkedHashMap<>();
    private final Map<String, Long> arrivals = new HashMap<>();
    private static final int MAX_QUEUE_ITEMS = 65536;
    private final ArrayDeque<Delivery> queue = new ArrayDeque<>(1024);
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
            String srcKind = program.sources.get(id).get("kind").textValue();
            inputs.put(id, ChainRecordSource.route(ObservedRecordSource.wrap(sources.get(id), metrics, id, srcKind),
                    (row, consumer) -> route(id, row, consumer),
                    hooks, started, budgets.timeoutSeconds()));
        }
        for (FileDagProgram.Node node : program.nodes.values()) {
            if (node.transform() != null && (node.transform().isStateful() || node.transform().hasAssertion())) {
                executions.put(node.id(), node.transform().execution(metrics));
            }
        }
    }

    @Override
    public void read(RowConsumer consumer) throws Exception {
        if (consumer == null || closeAttempted) throw new IllegalStateException("DAG_SOURCE_STATE");
        // Phase 1 (build): state sources only; every delivery is a state-node insert.
        for (String id : program.stateSources) {
            inputs.get(id).read(row -> {
                throw new IllegalStateException("DAG_STATE_PHASE_DELIVERY");
            });
        }
        // Phase 2 (stream): all remaining sources, in node-id order.
        for (String id : program.streamSources) inputs.get(id).read(consumer);
        // Phase 3 (flush stateful/quality nodes in topological order).
        if (!executions.isEmpty()) {
            for (Map.Entry<String, TransformChain.Execution> entry : executions.entrySet()) {
                FileDagProgram.Node node = program.nodes.get(entry.getKey());
                entry.getValue().finish(outRow -> {
                    checkpoint();
                    dispatch(node, outRow, consumer);
                    drainQueue(consumer);
                });
            }
        }
    }

    private void drainQueue(RowConsumer consumer) throws Exception {
        try {
            Delivery delivery;
            while ((delivery = queue.poll()) != null) {
                queuedBytes -= delivery.bytes();
                checkpoint();
                process(delivery, consumer);
            }
        } finally {
            queue.clear();
            queuedBytes = 0;
        }
    }

    private void route(String source, TypedRecord row, RowConsumer consumer) throws Exception {
        if (++rawRows > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        if (!queue.isEmpty() || queuedBytes != 0) throw new IllegalStateException("DAG_SOURCE_STATE");
        enqueue(source, FileDagProgram.Port.NONE, row);
        try {
            Delivery delivery;
            while ((delivery = queue.poll()) != null) {
                queuedBytes -= delivery.bytes();
                checkpoint();
                process(delivery, consumer);
            }
        } finally {
            queue.clear();
            queuedBytes = 0;
        }
    }

    private void process(Delivery delivery, RowConsumer consumer) throws Exception {
        FileDagProgram.Node node = program.nodes.get(delivery.node());
        long count = arrivals.merge(node.id(), 1L, Long::sum);
        if (count > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        switch (node.kind()) {
            case "LOOKUP" -> {
                if (delivery.port() == FileDagProgram.Port.LOOKUP) {
                    try {
                        node.lookup().build(delivery.row());
                    } catch (DagOperatorFailure failure) {
                        log(failure, node.id());
                        throw failure;
                    }
                } else if (delivery.port() == FileDagProgram.Port.MAIN) {
                    checkpoint();
                    if (metrics != null) metrics.input(node.id(), 1);
                    TypedRecord output = node.lookup().apply(delivery.row());
                    if (output == null) {
                        if (metrics != null) {
                            metrics.complete(node.id(), NodeMetrics.Outcome.REJECTED, 1,
                                    new NodeMetrics.ErrorDetail(NodeMetrics.ErrorCode.TRANSFORM_VALUE_INVALID, null, null));
                        }
                        throw new IllegalArgumentException("TRANSFORM_VALUE_INVALID");
                    }
                    if (metrics != null) metrics.complete(node.id(), NodeMetrics.Outcome.OUTPUT, 1, null);
                    dispatch(node, output, consumer);
                } else throw new IllegalStateException("DAG_SOURCE_STATE");
            }
            case "JOIN" -> {
                if (delivery.port() == FileDagProgram.Port.RIGHT) {
                    try {
                        node.join().build(delivery.row());
                    } catch (DagOperatorFailure failure) {
                        log(failure, node.id());
                        throw failure;
                    }
                } else if (delivery.port() == FileDagProgram.Port.LEFT) {
                    checkpoint();
                    if (metrics != null) metrics.input(node.id(), 1);
                    List<TypedRecord> outputs;
                    try {
                        outputs = node.join().apply(delivery.row());
                    } catch (DagOperatorFailure failure) {
                        log(failure, node.id());
                        throw failure;
                    }
                    if (metrics != null) metrics.recordJoin(node.id(), 0, outputs.size(), outputs.isEmpty() ? 1 : 0);
                    for (TypedRecord output : outputs) dispatch(node, output, consumer);
                } else throw new IllegalStateException("DAG_SOURCE_STATE");
            }
            case "ROUTE" -> {
                checkpoint();
                List<String> matchedPorts = node.route().evaluate(delivery.row());
                if (metrics != null) {
                    metrics.record(node.id(), matchedPorts.isEmpty()
                            ? NodeMetrics.Outcome.DROPPED : NodeMetrics.Outcome.OUTPUT, 1, null);
                }
                for (FileDagProgram.Edge edge : node.next()) {
                    if (matchedPorts.contains(edge.sourcePort())) {
                        enqueue(edge.target(), edge.port(), delivery.row());
                    }
                }
            }
            default -> {
                TransformChain chain = node.transform();
                if (chain == null) {
                    if (metrics != null && "UNION_ALL".equals(node.kind())) {
                        metrics.record(node.id(), NodeMetrics.Outcome.OUTPUT, 1, null);
                    }
                    checkpoint();
                    dispatch(node, delivery.row(), consumer);
                    return;
                }
                TransformChain.Execution exec = executions.get(node.id());
                if (exec != null) {
                    exec.accept(delivery.row(), outRow -> {
                        checkpoint();
                        dispatch(node, outRow, consumer);
                    });
                    return;
                }
                if (chain.hasFlatMap()) {
                    List<TypedRecord> expanded = chain.applyExpanded(delivery.row(), metrics);
                    for (TypedRecord outRow : expanded) {
                        checkpoint();
                        dispatch(node, outRow, consumer);
                    }
                    return;
                }
                TypedRecord output = chain.apply(delivery.row(), metrics);
                if (output == null) return;
                checkpoint();
                dispatch(node, output, consumer);
            }
        }
    }

    private void dispatch(FileDagProgram.Node node, TypedRecord output, RowConsumer consumer) throws Exception {
        if (FileDagProgram.isSinkKind(node.kind())) consumer.accept(output);
        else for (FileDagProgram.Edge edge : node.next()) enqueue(edge.target(), edge.port(), output);
    }

    private void enqueue(String id, FileDagProgram.Port port, TypedRecord row) throws Exception {
        FileDagProgram.Node node = program.nodes.get(id);
        long bytes = TransformChain.check(node.schemaFor(port), node.fieldsFor(port), row, budgets.maxValueBytes());
        if (queuedBytes + bytes > budgets.maxBatchBytes() || queue.size() >= MAX_QUEUE_ITEMS) {
            throw new RecordSource.LimitExceeded(FailureCode.BATCH_LIMIT_EXCEEDED);
        }
        queue.addLast(new Delivery(id, port, row, bytes));
        queuedBytes += bytes;
    }

    private void log(DagOperatorFailure failure, String nodeId) {
        if (metrics == null) return;
        metrics.log(NodeMetrics.ErrorCode.valueOf(failure.code().name()), nodeId, null, null);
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
            for (ChainRecordSource input : inputs.values()) {
                try { input.close(); }
                catch (Throwable failure) { closeFailed = true; }
            }
            for (FileDagProgram.Node node : program.nodes.values()) {
                if (node.lookup() != null) node.lookup().release();
                if (node.join() != null) node.join().release();
            }
        }
        if (closeFailed) throw new IOException("DAG_SOURCE_CLOSE_FAILED");
    }
}
