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
 * Read exclusive build sources first, then the remaining streams exactly once. Only merges
 * with a shared or transformed build need to defer probes until topological completion.
 */
final class FileDagRecordSource implements RecordSource {
    private record Delivery(String node, FileDagProgram.Port port, TypedRecord row, long bytes) { }
    private final FileDagProgram program;
    private final JdbcBudgets budgets;
    private final ExecutionHooks hooks;
    private final long started;
    private final NodeMetrics metrics;
    private final Map<String, ChainRecordSource> inputs = new LinkedHashMap<>();
    private final Map<String, TransformChain.Execution> executions = new HashMap<>();
    private final Map<String, JoinOperator.Execution> joins = new HashMap<>();
    private final Map<String, LookupOperator.Execution> lookups = new HashMap<>();
    private final Map<String, ArrayDeque<Delivery>> deferred = new HashMap<>();
    private final Map<String, Long> arrivals = new HashMap<>();
    private final Map<String, Long> buildArrivals = new HashMap<>();
    private static final int MAX_QUEUE_ITEMS = 65536;
    private final ArrayDeque<Delivery> queue = new ArrayDeque<>(1024);
    // One hard budget across the ready queue and every waiting probe, not one per branch.
    private long queuedBytes;
    private int queuedItems;
    private int deferredRows;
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
            if (node.join() != null) joins.put(node.id(), node.join().new Execution());
            if (node.lookup() != null) lookups.put(node.id(), node.lookup().new Execution());
            if (!program.stateSources.contains(node.id())) {
                for (FileDagProgram.Edge edge : node.next()) {
                    if (isBuild(edge.port())) deferred.put(edge.target(), new ArrayDeque<>());
                }
            }
            if (node.transform() != null && (node.transform().isStateful() || node.transform().hasAssertion())) {
                executions.put(node.id(), node.transform().execution(metrics));
            }
        }
    }

    @Override
    public void read(RowConsumer consumer) throws Exception {
        if (consumer == null || closeAttempted) throw new IllegalStateException("DAG_SOURCE_STATE");
        try {
            for (String id : program.stateSources) {
                inputs.get(id).read(row -> { throw new IllegalStateException("DAG_STATE_PHASE_DELIVERY"); });
            }
            for (String id : program.streamSources) inputs.get(id).read(consumer);
            // Both parents (including earlier merges and buffered transforms) are now complete
            // by the time their child is visited. Feed each output through the normal queue.
            for (FileDagProgram.Node node : program.nodes.sequencedValues()) {
                ArrayDeque<Delivery> probes = deferred.remove(node.id());
                if (probes != null) {
                    checkpoint();
                    while (!probes.isEmpty()) {
                        deferredRows--;
                        deliver(probes.removeFirst(), consumer);
                        drainQueue(consumer);
                    }
                }
                TransformChain.Execution execution = executions.get(node.id());
                if (execution != null) {
                    execution.finish(outRow -> {
                        checkpoint();
                        dispatch(node, outRow, consumer);
                        drainQueue(consumer);
                    });
                }
                // A completed merge cannot receive more rows. Drop its table before the next one.
                joins.remove(node.id());
                lookups.remove(node.id());
            }
        } finally {
            discard();
        }
    }

    private void drainQueue(RowConsumer consumer) throws Exception {
        while (!queue.isEmpty()) deliver(queue.removeFirst(), consumer);
    }

    private void deliver(Delivery delivery, RowConsumer consumer) throws Exception {
        queuedBytes -= delivery.bytes();
        queuedItems--;
        checkpoint();
        process(delivery, consumer);
    }

    private void route(String source, TypedRecord row, RowConsumer consumer) throws Exception {
        if (++rawRows > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        if (!queue.isEmpty()) throw new IllegalStateException("DAG_SOURCE_STATE");
        enqueue(source, FileDagProgram.Port.NONE, row);
        drainQueue(consumer);
    }

    private void process(Delivery delivery, RowConsumer consumer) throws Exception {
        FileDagProgram.Node node = program.nodes.get(delivery.node());
        // A single raw row may legitimately reach both ports of the same v7 merge.
        Map<String, Long> counts = isBuild(delivery.port()) && deferred.containsKey(node.id()) ? buildArrivals : arrivals;
        long count = counts.merge(node.id(), 1L, Long::sum);
        if (count > budgets.maxRows()) throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        switch (node.kind()) {
            case "LOOKUP" -> {
                if (delivery.port() == FileDagProgram.Port.LOOKUP) {
                    try {
                        lookups.get(node.id()).build(delivery.row());
                    } catch (DagOperatorFailure failure) {
                        log(failure, node.id());
                        throw failure;
                    }
                } else if (delivery.port() == FileDagProgram.Port.MAIN) {
                    checkpoint();
                    if (metrics != null) metrics.input(node.id(), 1);
                    TypedRecord output = lookups.get(node.id()).apply(delivery.row());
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
                        joins.get(node.id()).build(delivery.row());
                    } catch (DagOperatorFailure failure) {
                        log(failure, node.id());
                        throw failure;
                    }
                } else if (delivery.port() == FileDagProgram.Port.LEFT) {
                    checkpoint();
                    if (metrics != null) metrics.input(node.id(), 1);
                    List<TypedRecord> outputs;
                    try {
                        outputs = joins.get(node.id()).apply(delivery.row());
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
        if (queuedBytes + bytes > budgets.maxBatchBytes() || queuedItems >= MAX_QUEUE_ITEMS) {
            throw new RecordSource.LimitExceeded(FailureCode.BATCH_LIMIT_EXCEEDED);
        }
        ArrayDeque<Delivery> probes = port == FileDagProgram.Port.LEFT || port == FileDagProgram.Port.MAIN
                ? deferred.get(id) : null;
        if (probes != null && ++deferredRows > budgets.maxRows()) {
            throw new RecordSource.LimitExceeded(FailureCode.ROW_LIMIT_EXCEEDED);
        }
        (probes == null ? queue : probes).addLast(new Delivery(id, port, row, bytes));
        queuedItems++;
        queuedBytes += bytes;
    }

    private static boolean isBuild(FileDagProgram.Port port) {
        return port == FileDagProgram.Port.RIGHT || port == FileDagProgram.Port.LOOKUP;
    }

    private void discard() {
        queue.clear();
        deferred.clear();
        queuedBytes = queuedItems = deferredRows = 0;
        joins.clear();
        lookups.clear();
        for (TransformChain.Execution execution : executions.values()) execution.discard();
        executions.clear();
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
            discard();
        }
        if (closeFailed) throw new IOException("DAG_SOURCE_CLOSE_FAILED");
    }
}
