package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileDagTestSupport.*;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FileDagSnapshotPlanTest {
    @TempDir Path temporary;
    private static final String FIRST = "[{\"id\":1,\"amount\":1.2300},{\"id\":2,\"amount\":-2.5000}]";
    private static final String SECOND = "[{\"id\":3,\"amount\":0.0000}]";

    @Test void parsesAndSealsOnlyTheSingleSinkWhileRecompilingBothInputs() throws Exception {
        ObjectNode frame = fixture();
        WorkerStart parsed = WorkerStart.parse(WorkerJson.parse(line(frame)));
        assertNotNull(parsed.fileDagPlan); assertNull(parsed.filePlan); assertNull(parsed.plan);
        assertEquals(Set.of(2L), parsed.connections.keySet());
        assertEquals(Set.of("read_a", "read_b"), parsed.fileDagRoots.keySet());
        assertEquals(List.of("row_id", "total"), parsed.fileDagPlan.records.sourceSchema().fields().stream().map(f -> f.name()).toList());
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
        assertFalse(sealed.toString().contains("private-sink-password"));
        assertNotNull(WorkerStart.parseSealed(sealed, keys.getPrivate()).fileDagPlan);
        sealed.put("generation", 8);
        assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed, keys.getPrivate()));
    }

    @Test void toleratesDataSourceRefSinkBindingAndMirroredBudgets() throws Exception {
        ObjectNode base = fixture();
        String sink = bindingConfig(base, "write");

        WorkerStart parsed = WorkerStart.parse(refBindings(base, sink, PLAN_BUDGETS));
        assertNotNull(parsed.fileDagPlan);
        assertEquals(2L, parsed.fileDagPlan.sink.connectionId);
        assertEquals(10_000, parsed.fileDagPlan.records.budgets().maxRows());
        assertNotNull(WorkerStart.parse(fixture()).fileDagPlan); // Legacy ID-only frame stays unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(fixture(), sink, PLAN_BUDGETS);
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
        for (String pointer : List.of(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(fixture(), sink, PLAN_BUDGETS);
            unknownBindingKey(pointer).accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), pointer);
        }
    }

    @Test void acceptsOptionalDefinitionParametersArrayAndRejectsAnythingElse() throws Exception {
        assertNotNull(WorkerStart.parse(fixture()).fileDagPlan);
        assertEquals(Set.of("read_a", "read_b"), WorkerStart.parse(parameters(fixture(), definitionParameters())).fileDagRoots.keySet());
        assertNotNull(WorkerStart.parse(parameters(fixture(), WorkerJson.JSON.createArrayNode())).fileDagPlan);
        for (com.fasterxml.jackson.databind.JsonNode invalid : nonArrayParameters()) {
            ObjectNode frame = parameters(fixture(), invalid);
            IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(frame), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = fixture();
        object(unknown, "/snapshot/definition").put("parameterz", definitionParameters());
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown)));
    }

    @TestFactory Stream<DynamicTest> rejectsRehashedTopologySchemaAssetsBootstrapAndReservationTampering() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> object(f, "/snapshot").put("protocolVersion", 1),
                f -> object(f, "/snapshot/definition").put("protocolVersion", 1),
                f -> object(f, "/snapshot").put("capabilityVersion", "file-chain-v1"),
                f -> object(f, "/snapshot/definition/edges/0").put("targetPort", "in2"),
                f -> object(f, "/snapshot/definition/edges/1").put("targetPort", "in0"),
                f -> object(f, "/snapshot/definition/edges/0").put("sourcePort", "out1"),
                f -> object(f, "/snapshot/definition/edges/1").put("source", "read_a"),
                f -> object(f, "/snapshot/definition/edges/2").put("target", "merge"),
                f -> node(f.at("/snapshot/definition"), "merge").putObject("config").put("distinct", true),
                f -> node(f.at("/snapshot/definition"), "read_b").put("kind", "HTTP_SOURCE"),
                f -> object(node(f.at("/snapshot/definition"), "read_b"), "/config/fields/1").put("nullable", true),
                f -> object(f, "/snapshot/plan/steps/0/outputFields/0").put("name", "changed"),
                f -> object(f, "/snapshot/plan/steps/1/inputFields/0").put("nullable", true),
                f -> object(f, "/snapshot/plan/steps/1/config/mappings/0").put("source", "amount"),
                f -> object(f, "/snapshot/plan/outputFields/0").put("name", "changed"),
                f -> object(f, "/snapshot/plan/mappings/0").put("source", "id"),
                f -> object(f, "/snapshot/plan/sources/0").put("nodeId", "read_b"),
                f -> object(f, "/snapshot/plan/sources/1").put("sizeBytes", 0),
                f -> object(f, "/snapshot/plan/sources/1").put("sha256", "F".repeat(64)),
                f -> object(f, "/snapshot/plan/sources/1").put("format", "CSV"),
                f -> object(f, "/snapshot/plan/sources/1").put("root", "/private"),
                f -> object(f, "/snapshot/plan/budgets").put("maxRows", 1),
                f -> object(f, "/snapshot/plan/sink").put("connectionId", 99),
                f -> object(f, "/snapshot/connections/0").put("credentialRef", "datasource:1"),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).removeAll(),
                f -> object(f, "/files/0").put("nodeId", "read_b"),
                f -> object(f, "/files/1/file").put("sha256", "0".repeat(64)),
                f -> ((ArrayNode) f.get("files")).remove(0),
                f -> f.putObject("file"),
                f -> object(f, "/snapshot").put("unexpected", true));
        return java.util.stream.IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("tamper_" + i, () -> {
            ObjectNode frame = fixture(); changes.get(i).accept(frame); rehash(frame);
            assertThrows(Exception.class, () -> WorkerStart.parse(WorkerJson.parse(line(frame))));
        }));
    }

    @Test void readsBothNativeFilesInStableOrderWithoutConvertingDecimalValuesToStrings() throws Exception {
        Path first = posixRoot(temporary), second = posixRoot(temporary);
        writeAsset(first, FIRST); writeAsset(second, SECOND);
        WorkerStart start = WorkerStart.parse(frame(start(), first.toString(), FIRST, second.toString(), SECOND));
        List<TypedRecord> rows = new ArrayList<>();
        try (RecordSource source = start.fileDagPlan.source(start.fileDagRoots, hooks(), System.nanoTime())) { source.read(rows::add); }
        assertEquals(List.of(1L, 2L, 3L), rows.stream().map(row -> row.get("row_id")).toList());
        assertEquals(new BigDecimal("-2.5000"), rows.get(1).get("total"));
    }

    @Test void fanoutRoutesEachBranchIntoAnExplicitUnion() throws Exception {
        ObjectNode frame = fixture();
        ObjectNode definition = object(frame, "/snapshot/definition");
        ((ArrayNode) definition.get("nodes")).remove(2);
        ObjectNode original = node(definition, "project").deepCopy();
        ObjectNode left = original.deepCopy().put("id", "left"), right = original.deepCopy().put("id", "right");
        ((ArrayNode) definition.get("nodes")).remove(1);
        ((ArrayNode) definition.get("nodes")).add(left).add(right);
        ArrayNode edges = definition.putArray("edges");
        edge(edges, "a", "read_a", "left", "in"); edge(edges, "b", "read_a", "right", "in");
        edge(edges, "c", "left", "merge", "in0"); edge(edges, "d", "right", "merge", "in1"); edge(edges, "e", "merge", "write", "in");
        ObjectNode plan = object(frame, "/snapshot/plan");
        ObjectNode project = object(plan, "/steps/1").deepCopy();
        ArrayNode output = (ArrayNode) plan.get("outputFields");
        ObjectNode union = object(plan, "/steps/0").deepCopy();
        union.set("inputFields", output.deepCopy()); union.set("outputFields", output.deepCopy());
        plan.putArray("steps").add(project.deepCopy().put("nodeId", "left")).add(project.deepCopy().put("nodeId", "right")).add(union);
        ((ArrayNode) plan.get("sources")).remove(1); ((ArrayNode) frame.get("files")).remove(1);
        FileDagProgram program = FileDagProgram.parse(frame.get("snapshot"));
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        TypedRecord row = new TypedRecord(schema, List.of(7L, new BigDecimal("1.25")));
        List<TypedRecord> delivered = new ArrayList<>();
        try (RecordSource source = new FileDagRecordSource(program, Map.of("read_a", rows(row)),
                WorkerStart.parse(rehash(frame)).fileDagPlan.records.budgets(), hooks(), System.nanoTime())) { source.read(delivered::add); }
        assertEquals(2, delivered.size()); assertEquals(7L, delivered.get(0).get("row_id")); assertEquals(7L, delivered.get(1).get("row_id"));
    }

    @Test void globalRawBudgetFailsAcrossSourcesBeforeDownstreamFiltering() throws Exception {
        ObjectNode frame = fixture();
        object(frame, "/snapshot/plan/budgets").put("maxRows", 2);
        object(node(frame.at("/snapshot/definition"), "write"), "/config").put("maxRows", 2);
        ObjectNode definition = object(frame, "/snapshot/definition");
        ObjectNode filter = ((ArrayNode) definition.get("nodes")).addObject().put("id", "drop").put("kind", "FILTER");
        ObjectNode config = filter.putObject("config");
        config.putObject("predicate").put("op", "GT").put("field", "id").put("value", 99);
        object(definition, "/edges/2").put("target", "drop");
        edge((ArrayNode) definition.get("edges"), "filtered", "drop", "project", "in");
        ObjectNode step = WorkerJson.JSON.createObjectNode().put("nodeId", "drop").put("kind", "FILTER");
        step.set("config", config.deepCopy()); step.set("inputFields", defaultFields()); step.set("outputFields", defaultFields());
        ((ArrayNode) frame.at("/snapshot/plan/steps")).insert(1, step);
        WorkerStart start = WorkerStart.parse(rehash(frame));
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        TypedRecord row = new TypedRecord(schema, List.of(1L, new BigDecimal("1.0")));
        List<TypedRecord> received = new ArrayList<>();
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program,
                Map.of("read_a", rows(row, row), "read_b", rows(row)), start.fileDagPlan.records.budgets(), hooks(), System.nanoTime())) {
            RecordSource.LimitExceeded failure = assertThrows(RecordSource.LimitExceeded.class, () -> source.read(received::add));
            assertEquals(FailureCode.ROW_LIMIT_EXCEEDED, failure.code());
        }
        assertEquals(0, received.size());
    }

    @Test void queueBytesAreBoundedAndAllInputsAreClosedEvenWhenTheFirstCloseFails() throws Exception {
        WorkerStart start = WorkerStart.parse(fixture());
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        TypedRecord row = new TypedRecord(schema, List.of(1L, new BigDecimal("1.0")));
        var small = new com.sqlmanager.etl.connector.jdbc.JdbcBudgets(1, 10, 30, 1024, 7, 1);
        List<String> closed = new ArrayList<>();
        RecordSource first = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { consumer.accept(row); }
            public void close() throws Exception { closed.add("a"); throw new IOException("TEST_CLOSE_FAILED"); }
        };
        RecordSource second = new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { consumer.accept(row); }
            public void close() { closed.add("b"); }
        };
        RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, Map.of("read_a", first, "read_b", second), small, hooks(), System.nanoTime());
        RecordSource.LimitExceeded failure = assertThrows(RecordSource.LimitExceeded.class, () -> source.read(r -> fail("QUEUE_LIMIT_BYPASSED")));
        assertEquals(FailureCode.BATCH_LIMIT_EXCEEDED, failure.code());
        assertEquals("DAG_SOURCE_CLOSE_FAILED", assertThrows(IOException.class, source::close).getMessage());
        assertEquals(List.of("a", "b"), closed);
        assertThrows(IOException.class, source::close);
        assertEquals(List.of("a", "b"), closed);
        assertThrows(IllegalStateException.class, () -> source.read(r -> fail("CLOSED_SOURCE_USED")));
    }

    @Test void expiredDeadlineAndCancelledAdmissionCannotDeliverRows() throws Exception {
        WorkerStart start = WorkerStart.parse(fixture());
        var schema = RecordSnapshotSupport.schema(RecordSnapshotSupport.fields(defaultFields()));
        TypedRecord row = new TypedRecord(schema, List.of(1L, new BigDecimal("1.0")));
        List<String> closed = new ArrayList<>();
        RecordSource first = new RecordSource() {
            public void read(RowConsumer consumer) { fail("EXPIRED_SOURCE_READ"); }
            public void close() { closed.add("a"); }
        };
        RecordSource second = new RecordSource() {
            public void read(RowConsumer consumer) { fail("EXPIRED_SOURCE_READ"); }
            public void close() { closed.add("b"); }
        };
        RecordSource expired = new FileDagRecordSource(start.fileDagPlan.program, Map.of("read_a", first, "read_b", second),
                start.fileDagPlan.records.budgets(), hooks(), System.nanoTime() - 301_000_000_000L);
        try {
            assertThrows(java.sql.SQLTimeoutException.class, () -> expired.read(r -> fail("DEADLINE_BYPASSED")));
        } finally {
            assertEquals("DAG_SOURCE_CLOSE_FAILED", assertThrows(IOException.class, expired::close).getMessage());
        }
        assertEquals(List.of("a", "b"), closed);
        assertThrows(IOException.class, expired::close);
        assertEquals(List.of("a", "b"), closed);
        ExecutionHooks cancelled = new ExecutionHooks() {
            public void checkMayWrite() throws Exception { throw new Halt(FailureCode.CANCELLED); }
            public CommitDecision beforeCommit() { throw new AssertionError(); }
            public void afterCommit() { throw new AssertionError(); }
            public void afterRollback() { }
            public void outcomeUnknown() { throw new AssertionError(); }
        };
        try (RecordSource source = new FileDagRecordSource(start.fileDagPlan.program, Map.of("read_a", rows(row), "read_b", rows(row)),
                start.fileDagPlan.records.budgets(), cancelled, System.nanoTime())) {
            assertEquals(FailureCode.CANCELLED, assertThrows(ExecutionHooks.Halt.class,
                    () -> source.read(r -> fail("CANCELLATION_BYPASSED"))).code());
        }
        assertThrows(IllegalArgumentException.class, () -> new RecordSource.LimitExceeded(FailureCode.CANCELLED));
    }

    private static RecordSource rows(TypedRecord... rows) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception { for (TypedRecord row : rows) consumer.accept(row); }
            public void close() { }
        };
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

    @Test void stringDagBindsTheNewCapabilityAndReadsNativeValuesThroughBothActions() throws Exception {
        String firstContent = "[{\"id\":1,\"amount\":1.2300,\"label\":\"  Alpha \"},{\"id\":2,\"amount\":-2.5000,\"label\":null}]";
        String secondContent = "[{\"id\":3,\"amount\":0.0000,\"label\":\"ß中\"}]";
        Path first = posixRoot(temporary), second = posixRoot(temporary);
        writeAsset(first, firstContent); writeAsset(second, secondContent);
        ObjectNode frame = stringFixture(first.toString(), firstContent, second.toString(), secondContent);
        WorkerStart start = WorkerStart.parse(frame);
        List<TypedRecord> rows = new ArrayList<>();
        try (RecordSource source = start.fileDagPlan.source(start.fileDagRoots, hooks(), System.nanoTime())) { source.read(rows::add); }
        assertEquals(List.of(1L, 2L, 3L), rows.stream().map(row -> row.get("row_id")).toList());
        assertEquals("ALPHA", rows.get(0).get("label"));
        assertNull(rows.get(1).get("label"));
        assertEquals("SS中", rows.get(2).get("label"));
        assertEquals(new BigDecimal("-2.5000"), rows.get(1).get("total"));
        KeyPair keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(keys.getPublic()));
        assertNotNull(WorkerStart.parseSealed(sealed, keys.getPrivate()).fileDagPlan);
        object(frame, "/snapshot").put("capabilityVersion", "file-dag-v1");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @TestFactory Stream<DynamicTest> stringDagRejectsRehashedActionSchemaAndCapabilityTampering() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> object(f, "/snapshot").put("capabilityVersion", "file-dag-v1"),
                f -> object(f, "/snapshot").put("capabilityVersion", "file-chain-v1"),
                f -> object(node(f.at("/snapshot/definition"), "normalize"), "/config/fields/0").put("action", "SCRIPT"),
                f -> object(node(f.at("/snapshot/definition"), "normalize"), "/config/fields/0").put("name", "id"),
                f -> object(f, "/snapshot/plan/steps/2/config/fields/0").put("action", "LOWER"),
                f -> object(f, "/snapshot/plan/steps/2/outputFields/2").put("maxLength", 500),
                f -> object(f, "/snapshot/definition").put("future", true));
        return java.util.stream.IntStream.range(0, changes.size()).mapToObj(i -> DynamicTest.dynamicTest("string_tamper_" + i, () -> {
            ObjectNode frame = stringFixture("/tmp/string-a", FIRST, "/tmp/string-b", SECOND);
            changes.get(i).accept(frame);
            assertThrows(Exception.class, () -> WorkerStart.parse(rehash(frame)));
        }));
    }

    private static ObjectNode stringFixture(String firstRoot, String firstContent, String secondRoot, String secondContent) {
        ObjectNode frame = frame(start(), firstRoot, firstContent, secondRoot, secondContent);
        ObjectNode snapshot = object(frame, "/snapshot").put("capabilityVersion", "file-dag-v2");
        ObjectNode definition = object(snapshot, "/definition"), plan = object(snapshot, "/plan");
        ObjectNode label = WorkerJson.JSON.createObjectNode().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 50);
        for (var source : plan.get("sources")) ((ArrayNode) source.get("fields")).add(label.deepCopy());
        for (var input : definition.get("nodes")) {
            if ("FILE_SOURCE".equals(input.get("kind").asText())) ((ArrayNode) input.at("/config/fields")).add(label.deepCopy());
        }
        ((ArrayNode) node(definition, "project").at("/config/mappings")).addObject().put("source", "label").put("target", "label");
        for (var step : plan.get("steps")) {
            ((ArrayNode) step.get("inputFields")).add(label.deepCopy());
            ((ArrayNode) step.get("outputFields")).add(label.deepCopy());
        }
        object(plan, "/steps/1").set("config", node(definition, "project").get("config").deepCopy());
        ((ArrayNode) plan.get("outputFields")).add(label.deepCopy());
        ((ArrayNode) plan.get("mappings")).addObject().put("source", "label").put("target", "label");
        column((ArrayNode) plan.at("/sink/columns"), "label", java.sql.Types.VARCHAR, "varchar", 50, 0, true, "STRING");
        object(definition, "/edges/3").put("target", "normalize");
        edge((ArrayNode) definition.get("edges"), "normalized", "normalize", "uppercase", "in");
        edge((ArrayNode) definition.get("edges"), "upper_write", "uppercase", "write", "in");
        for (String id : List.of("normalize", "uppercase")) {
            ObjectNode node = ((ArrayNode) definition.get("nodes")).addObject().put("id", id).put("kind", "STRING");
            node.putObject("config").putArray("fields").addObject().put("name", "label").put("action", "normalize".equals(id) ? "TRIM" : "UPPER");
            ObjectNode step = ((ArrayNode) plan.get("steps")).addObject().put("nodeId", id).put("kind", "STRING");
            step.set("config", node.get("config").deepCopy());
            step.set("inputFields", plan.get("outputFields").deepCopy());
            step.set("outputFields", plan.get("outputFields").deepCopy());
        }
        return rehash(frame);
    }

    private static ObjectNode fixture() { return frame(start(), "/tmp/dag-a", FIRST, "/tmp/dag-b", SECOND); }
}
