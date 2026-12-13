package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.sqlmanager.etl.runtime.FileDagTestSupport.*;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static com.sqlmanager.etl.runtime.ObservedRecordSourceTest.rows;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class FileDagMetricsTest {
    @Test void eachActualUnionArrivalCountsAndCollectorDoesNotLeakAcrossRuns() throws Exception {
        WorkerStart start = WorkerStart.parse(fixture());
        NodeMetrics first = new NodeMetrics(), second = new NodeMetrics();
        List<TypedRecord> output = run(start, Map.of("read_a", rows(2), "read_b", rows(1)), first);
        assertEquals(3, output.size());
        counts(first, "read_a", 2, 2, 0); counts(first, "read_b", 1, 1, 0);
        counts(first, "merge", 3, 3, 0); counts(first, "project", 3, 3, 0);
        // The source collector does not claim that a sink has confirmed a batch.
        counts(first, "write", 0, 0, 0);
        assertEquals(0, run(start, Map.of("read_a", rows(0), "read_b", rows(0)), second).size());
        assertTrue(second.snapshots().stream().allMatch(n -> n.input() == 0 && n.output() == 0));
        counts(first, "merge", 3, 3, 0);
    }

    @Test void fanoutCountsOneSourceDeliveryButTwoUnionArrivals() throws Exception {
        ObjectNode frame = fixture();
        ObjectNode definition = object(frame, "/snapshot/definition");
        ((ArrayNode) definition.get("nodes")).remove(2);
        ObjectNode projectNode = node(definition, "project").deepCopy();
        ((ArrayNode) definition.get("nodes")).remove(1);
        ((ArrayNode) definition.get("nodes")).add(projectNode.deepCopy().put("id", "left")).add(projectNode.deepCopy().put("id", "right"));
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "a", "read_a", "left", "in"); edge(edges, "b", "read_a", "right", "in");
        edge(edges, "c", "left", "merge", "in0"); edge(edges, "d", "right", "merge", "in1"); edge(edges, "e", "merge", "write", "in");
        ObjectNode plan = object(frame, "/snapshot/plan");
        ObjectNode project = object(plan, "/steps/1").deepCopy(), union = object(plan, "/steps/0").deepCopy();
        union.set("inputFields", plan.get("outputFields").deepCopy()); union.set("outputFields", plan.get("outputFields").deepCopy());
        plan.putArray("steps").add(project.deepCopy().put("nodeId", "left")).add(project.deepCopy().put("nodeId", "right")).add(union);
        ((ArrayNode) plan.get("sources")).remove(1); ((ArrayNode) frame.get("files")).remove(1);
        NodeMetrics metrics = new NodeMetrics();
        assertEquals(2, run(WorkerStart.parse(rehash(frame)), Map.of("read_a", rows(1)), metrics).size());
        counts(metrics, "read_a", 1, 1, 0); counts(metrics, "left", 1, 1, 0);
        counts(metrics, "right", 1, 1, 0); counts(metrics, "merge", 2, 2, 0);
    }

    @Test void filterDropsDoNotInventDownstreamArrivalsOrSourceErrors() throws Exception {
        ObjectNode frame = fixture(), definition = object(frame, "/snapshot/definition");
        ObjectNode filter = ((ArrayNode) definition.get("nodes")).addObject().put("id", "drop").put("kind", "FILTER");
        ObjectNode config = filter.putObject("config");
        config.putObject("predicate").put("op", "GT").put("field", "id").put("value", 99);
        object(definition, "/edges/2").put("target", "drop");
        edge((ArrayNode) definition.get("edges"), "filtered", "drop", "project", "in");
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "drop").put("kind", "FILTER");
        step.set("config", config.deepCopy()); step.set("inputFields", defaultFields()); step.set("outputFields", defaultFields());
        ((ArrayNode) frame.at("/snapshot/plan/steps")).insert(1, step);
        NodeMetrics metrics = new NodeMetrics();
        assertTrue(run(WorkerStart.parse(rehash(frame)), Map.of("read_a", rows(2), "read_b", rows(1)), metrics).isEmpty());
        counts(metrics, "read_a", 2, 2, 0); counts(metrics, "read_b", 1, 1, 0);
        counts(metrics, "merge", 3, 3, 0); counts(metrics, "drop", 3, 0, 3);
        counts(metrics, "project", 0, 0, 0); counts(metrics, "write", 0, 0, 0);
        assertTrue(metrics.events().isEmpty());
    }

    private static ObjectNode fixture() {
        String content = "[{\"id\":1,\"amount\":1.2300}]";
        return frame(start(), "/fixture/a", content, "/fixture/b", content);
    }
    private static List<TypedRecord> run(WorkerStart start, Map<String, RecordSource> inputs, NodeMetrics metrics) throws Exception {
        var output = new ArrayList<TypedRecord>();
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, inputs, start.fileDagPlan.records.budgets(), hooks(), System.nanoTime(), metrics)) {
            source.read(output::add);
        }
        return output;
    }
    private static void counts(NodeMetrics metrics, String id, long in, long out, long drop) {
        var n = metrics.snapshots().stream().filter(s -> id.equals(s.nodeId())).findFirst().orElseThrow();
        assertEquals(in, n.input(), id); assertEquals(out, n.output(), id); assertEquals(drop, n.dropped(), id); assertEquals(0, n.rejected(), id);
    }
    private static ExecutionHooks hooks() {
        return new ExecutionHooks() {
            public void checkMayWrite() { }
            public CommitDecision beforeCommit() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
            public void afterCommit() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
            public void afterRollback() { }
            public void outcomeUnknown() { throw new AssertionError("SOURCE_CANNOT_COMMIT"); }
        };
    }
}
