package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.http.HttpRecordSourceTestSupport;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sqlmanager.etl.runtime.HttpFileOutputTestSupport.rebind;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** In-memory executor seam only: not evidence of HTTP transport or native POSIX publication. */
class HttpFileOutputExecutorTest {
    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void forwardsOnlyHttpPolicyAndOriginalStartTimeThenConfirmsExactDescriptor(String format) throws Exception {
        Fixture f = new Fixture(format);
        ExecutionResult result = f.execute();
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(FailureCode.NONE, result.code());
        assertEquals(1, f.sourceCreates);
        assertEquals(1, f.sourceCloses);
        assertEquals(1, f.outputCreates);
        assertEquals(1, f.hooks.commits);
        assertEquals(1, f.hooks.permits.get());
        assertEquals(0, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        assertTrue(f.output.attempted);
        assertEquals(0, f.output.discards);
        assertEquals(FileOutputFormat.valueOf(format), f.requestedFormat);
        String expected = format.equals("CSV")
                ? String.join("\r\n", "row_id,total", "9007199254740993,1.2300", "")
                : "[{\"row_id\":9007199254740993,\"total\":1.2300}]";
        if (format.equals("NDJSON")) expected = expected.substring(1, expected.length() - 1) + "\n";
        assertEquals(expected, f.output.bytes.toString(StandardCharsets.UTF_8));
        assertEquals(1, frames(f.wire).size());
        ObjectNode event = frames(f.wire).getFirst();
        assertEquals("AFTER_COMMIT", event.path("type").asText());
        var descriptor = event.get("artifact");
        assertEquals(6, descriptor.size());
        assertEquals(f.start.fileOutputArtifactId, descriptor.path("artifactId").asText());
        assertEquals("write", descriptor.path("nodeId").asText());
        assertEquals(format, descriptor.path("format").asText());
        assertEquals(expected.getBytes(StandardCharsets.UTF_8).length, descriptor.path("sizeBytes").asLong());
        assertEquals(WorkerJson.hash(expected), descriptor.path("sha256").asText());
        assertEquals(1, descriptor.path("rowCount").asLong());
    }

    @Test void emptyHttpJsonOutputIsExactlyTwoBytes() throws Exception {
        Fixture f = new Fixture("JSON_ARRAY");
        f.records = List.of();
        assertEquals(ExecutionResult.Status.SUCCEEDED, f.execute().status());
        assertEquals("[]", f.output.bytes.toString(StandardCharsets.UTF_8));
        assertEquals(2, frames(f.wire).getFirst().at("/artifact/sizeBytes").asLong());
        assertEquals(0, frames(f.wire).getFirst().at("/artifact/rowCount").asLong());
    }

    @Test void emptyHttpNdjsonOutputIsExactlyZeroBytes() throws Exception {
        Fixture f = new Fixture("NDJSON");
        f.records = List.of();
        assertEquals(ExecutionResult.Status.SUCCEEDED, f.execute().status());
        assertEquals(0, f.output.bytes.size());
        ObjectNode artifact = (ObjectNode) frames(f.wire).getFirst().get("artifact");
        assertEquals(0, artifact.path("sizeBytes").asLong());
        assertEquals(0, artifact.path("rowCount").asLong());
        assertEquals(WorkerJson.hash(""), artifact.path("sha256").asText());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void invalidBootstrapIsRejectedBeforeAnyOutputOrSourceIsCreated(String format) throws Exception {
        Fixture f = new Fixture(format);
        FileArtifactExecutor executor = f.executor();
        for (boolean extraRoot : List.of(false, true)) {
            ExecutionResult result = executor.execute(f.start.fileOutputPlan,
                    extraRoot ? "unusable-input-root" : null,
                    extraRoot ? f.start.httpPolicy : null, f.start.fileOutputRoot, f.start.fileOutputArtifactId,
                    f.hooks, f.pipe(), f.started);
            assertEquals(FailureCode.INVALID_CONNECTION, result.code());
            assertEquals(ExecutionResult.TargetState.NOT_STARTED, result.targetState());
        }
        ExecutionResult legacy = executor.execute(f.start.fileOutputPlan, null, f.start.fileOutputRoot,
                f.start.fileOutputArtifactId, f.hooks, f.pipe(), f.started);
        assertEquals(ExecutionResult.TargetState.NOT_STARTED, legacy.targetState());
        assertEquals(0, f.outputCreates);
        assertEquals(0, f.sourceCreates);
        assertEquals(0, f.hooks.commits);
        assertEquals(0, frames(f.wire).size());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void sourceFailureCannotPublishEvenAfterWritingRows(String format) throws Exception {
        Fixture f = new Fixture(format);
        f.failSource = true;
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertFalse(f.output.attempted);
        assertTrue(f.output.discards > 0);
        assertEquals(0, f.hooks.commits);
        assertEquals(1, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        assertEquals(0, frames(f.wire).size());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void timeoutAfterCommitIntentRetainsUnknownAndNeverPublishes(String format) throws Exception {
        Fixture f = new Fixture(format);
        f.hooks.onCommit = () -> f.now = f.deadline();
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.TIMEOUT, result.code());
        assertEquals(ExecutionResult.TargetState.UNKNOWN, result.targetState());
        assertEquals(1, f.hooks.unknowns);
        assertEquals(0, f.hooks.rollbacks);
        assertFalse(f.output.attempted);
        assertEquals(0, frames(f.wire).size());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void inputRowBudgetIsEnforcedEvenWhenMostRowsWereFiltered(String format) throws Exception {
        ObjectNode frame = HttpFileOutputTestSupport.startFrame(format);
        HttpFileOutputTestSupport.sinkNode(frame).with("config").put("maxRows", 1);
        HttpFileOutputTestSupport.object(frame, "/snapshot/plan/budgets").put("maxRows", 1);
        Fixture f = new Fixture(rebind(frame));
        f.filteredReadRows = 1;
        ExecutionResult result = f.execute();
        assertEquals(FailureCode.ROW_LIMIT_EXCEEDED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertFalse(f.output.attempted);
        assertEquals(0, f.hooks.commits);
        assertEquals(1, f.hooks.rollbacks);
    }

    @ParameterizedTest
    @CsvSource({"CSV,false", "JSON_ARRAY,false", "NDJSON,false", "CSV,true", "JSON_ARRAY,true", "NDJSON,true"})
    void parsesHttpBodyThroughMapFilterAndRejectsMalformedTypedInput(String format, boolean malformed) throws Exception {
        Fixture f = new Fixture(format);
        byte[] body = (malformed ? "[{\"id\":\"not-an-integer\",\"amount\":1.2300}]"
                : "[{\"id\":1,\"amount\":0.0000},{\"id\":9007199254740993,\"amount\":1.2300}]")
                .getBytes(StandardCharsets.UTF_8);
        HttpSourcePlan input = HttpSourcePlan.parse(f.frame.at("/snapshot/plan/source"),
                HttpFileOutputTestSupport.sourceNode(f.frame), f.frame.at("/snapshot/capabilityVersion").asText());
        TransformChain transform = ChainSnapshotSupport.transform(
                ChainSnapshotSupport.graph(f.frame.get("snapshot"), "HTTP_SOURCE",
                        f.frame.at("/snapshot/capabilityVersion").asText(), "FILE_SINK"),
                f.frame.at("/snapshot/plan"), (ArrayNode) f.frame.at("/snapshot/plan/source/fields"));
        AtomicReference<HttpRecordSourceTestSupport.Exchange> opened = new AtomicReference<>();
        f.output.beforePublish = () -> {
            assertNotNull(opened.get());
            assertEquals(1, opened.get().responseCloses(), "HTTP response must close before publish");
            assertEquals(1, opened.get().transportCloses(), "HTTP transport must close before publish");
        };
        FileArtifactExecutor executor = new FileArtifactExecutor(new CsvRecordCodec(), System::nanoTime,
                (root, storage, artifact, maximum, outputFormat) -> {
                    assertEquals(FileOutputFormat.valueOf(format), outputFormat);
                    return f.output;
                }, (plan, root, policy, hooks, began, metrics) -> {
                    assertNull(root);
                    assertSame(f.start.httpPolicy, policy);
                    assertEquals(f.started, began);
                    RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, plan.maxRows,
                            plan.maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
                    var exchange = HttpRecordSourceTestSupport.inMemoryJsonSource(input.url, input.schema, limits,
                            input.maxBytes, input.maxPages, hooks,
                            began + plan.timeoutSeconds * 1_000_000_000L, body);
                    assertTrue(opened.compareAndSet(null, exchange));
                    return ChainRecordSource.route(input.checkedSource(exchange.source()), (row, consumer) -> {
                        metrics.readRows = Math.addExact(metrics.readRows, 1);
                        TypedRecord transformed = transform.apply(row);
                        if (transformed != null) {
                            RecordSnapshotSupport.checkRow(plan.outputSchema, plan.outputFields, transformed, "FILE_FIELD_LIMIT");
                            metrics.valueBytes = Math.addExact(metrics.valueBytes,
                                    TransformChain.check(plan.outputSchema, plan.outputFields, transformed, plan.maxValueBytes));
                            consumer.accept(transformed);
                            metrics.outputRows = Math.addExact(metrics.outputRows, 1);
                        }
                    }, hooks, began, plan.timeoutSeconds);
                });

        ExecutionResult result = executor.execute(f.start.fileOutputPlan, null, f.start.httpPolicy,
                f.start.fileOutputRoot, f.start.fileOutputArtifactId, f.hooks, f.pipe(), f.started);

        assertNotNull(opened.get());
        assertEquals(1, opened.get().opens());
        assertEquals(1, opened.get().executions());
        assertEquals(1, opened.get().responseCloses());
        assertEquals(1, opened.get().transportCloses());
        assertTrue(f.hooks.permits.get() > 0);
        if (malformed) {
            // A schema/type rejection is INVALID_VALUE; transport/I/O failures remain READ_FAILED.
            assertEquals(FailureCode.INVALID_VALUE, result.code());
            assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
            assertFalse(f.output.attempted);
            assertTrue(f.output.discards > 0);
            assertEquals(0, f.hooks.commits);
            assertEquals(1, f.hooks.rollbacks);
            assertEquals(0, frames(f.wire).size());
            return;
        }
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(FailureCode.NONE, result.code());
        assertEquals(2, result.readRows());
        assertEquals(1, result.batchedRows());
        assertTrue(f.output.attempted);
        assertEquals(1, f.hooks.commits);
        assertEquals(0, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        String expected = format.equals("CSV")
                ? String.join("\r\n", "row_id,total", "9007199254740993,1.2300", "")
                : "[{\"row_id\":9007199254740993,\"total\":1.2300}]";
        if (format.equals("NDJSON")) expected = expected.substring(1, expected.length() - 1) + "\n";
        assertEquals(expected, f.output.bytes.toString(StandardCharsets.UTF_8));
        assertEquals(1, frames(f.wire).size());
        var event = frames(f.wire).getFirst();
        assertEquals("AFTER_COMMIT", event.path("type").asText());
        var descriptor = event.get("artifact");
        assertEquals(6, descriptor.size());
        assertEquals(f.start.fileOutputArtifactId, descriptor.path("artifactId").asText());
        assertEquals("write", descriptor.path("nodeId").asText());
        assertEquals(format, descriptor.path("format").asText());
        assertEquals(expected.getBytes(StandardCharsets.UTF_8).length, descriptor.path("sizeBytes").asLong());
        assertEquals(WorkerJson.hash(expected), descriptor.path("sha256").asText());
        assertEquals(1, descriptor.path("rowCount").asLong());
    }

    @ParameterizedTest
    @CsvSource({"CSV,false", "JSON_ARRAY,false", "NDJSON,false", "CSV,true", "JSON_ARRAY,true", "NDJSON,true"})
    void laterPageHttpRetryCannotPublishPartialOutputAndRecoveryPublishesOnce(String format, boolean recovered) throws Exception {
        Fixture f = new Fixture(HttpRetrySnapshotPlanTest.retry(HttpFileOutputTestSupport.startFrame(format), 1));
        HttpSourcePlan input = HttpSourcePlan.parse(f.frame.at("/snapshot/plan/source"),
                HttpFileOutputTestSupport.sourceNode(f.frame), f.frame.at("/snapshot/capabilityVersion").asText());
        TransformChain transform = ChainSnapshotSupport.transform(
                ChainSnapshotSupport.graph(f.frame.get("snapshot"), "HTTP_SOURCE",
                        f.frame.at("/snapshot/capabilityVersion").asText(), "FILE_SINK"),
                f.frame.at("/snapshot/plan"), (ArrayNode) f.frame.at("/snapshot/plan/source/fields"));
        AtomicReference<HttpRecordSourceTestSupport.Exchange> opened = new AtomicReference<>();
        f.output.beforePublish = () -> {
            assertEquals(3, opened.get().responseCloses());
            assertEquals(3, opened.get().transportCloses());
        };
        FileArtifactExecutor executor = new FileArtifactExecutor(new CsvRecordCodec(), System::nanoTime,
                (root, storage, artifact, maximum, outputFormat) -> f.output,
                (plan, root, policy, hooks, began, metrics) -> {
                    RecordFileLimits limits = new RecordFileLimits(RecordFileLimits.MAX_BYTES, plan.maxRows,
                            plan.maxValueBytes, RecordFileLimits.MAX_RECORD_BYTES);
                    var exchange = HttpRecordSourceTestSupport.inMemoryJsonSequence(input.url, input.schema, limits,
                            input.maxBytes, input.maxPages, input.maxRetries, hooks,
                            began + plan.timeoutSeconds * 1_000_000_000L,
                            new HttpRecordSourceTestSupport.Reply(200, Map.of("link", List.of("</page/2>; rel=next")),
                                    "[{\"id\":3,\"amount\":1.2300}]".getBytes(StandardCharsets.UTF_8)),
                            new HttpRecordSourceTestSupport.Reply(503, Map.of(), "PRIVATE_ERROR_BODY".getBytes(StandardCharsets.UTF_8)),
                            new HttpRecordSourceTestSupport.Reply(recovered ? 200 : 503, Map.of(),
                                    (recovered ? "[{\"id\":4,\"amount\":2.3400}]" : "PRIVATE_ERROR_BODY").getBytes(StandardCharsets.UTF_8)));
                    assertTrue(opened.compareAndSet(null, exchange));
                    return ChainRecordSource.route(input.checkedSource(exchange.source()), (row, consumer) -> {
                        metrics.readRows = Math.addExact(metrics.readRows, 1);
                        TypedRecord transformed = transform.apply(row);
                        if (transformed != null) {
                            RecordSnapshotSupport.checkRow(plan.outputSchema, plan.outputFields, transformed, "FILE_FIELD_LIMIT");
                            metrics.valueBytes = Math.addExact(metrics.valueBytes,
                                    TransformChain.check(plan.outputSchema, plan.outputFields, transformed, plan.maxValueBytes));
                            consumer.accept(transformed);
                            metrics.outputRows = Math.addExact(metrics.outputRows, 1);
                        }
                    }, hooks, began, plan.timeoutSeconds);
                });

        ExecutionResult result = executor.execute(f.start.fileOutputPlan, null, f.start.httpPolicy,
                f.start.fileOutputRoot, f.start.fileOutputArtifactId, f.hooks, f.pipe(), f.started);

        assertEquals(3, opened.get().opens());
        assertEquals(3, opened.get().executions());
        assertEquals(3, opened.get().responseCloses());
        assertEquals(3, opened.get().transportCloses());
        assertEquals(recovered ? 2 : 1, opened.get().bodyRequests());
        assertTrue(f.output.bytes.toString(StandardCharsets.UTF_8).contains("1.2300"), "A first-page row must have reached the temporary output");
        assertEquals(recovered, f.output.attempted);
        assertEquals(recovered ? 1 : 0, f.hooks.commits);
        assertEquals(recovered ? 0 : 1, f.hooks.rollbacks);
        assertEquals(0, f.hooks.unknowns);
        assertEquals(recovered ? 1 : 0, frames(f.wire).size(), "A failed source must emit no commit event");
        assertEquals(recovered ? ExecutionResult.Status.SUCCEEDED : ExecutionResult.Status.FAILED, result.status());
        assertEquals(recovered ? ExecutionResult.TargetState.COMMITTED : ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(recovered ? FailureCode.NONE : FailureCode.READ_FAILED, result.code());
        if (recovered) assertEquals("AFTER_COMMIT", frames(f.wire).getFirst().path("type").asText());
        else assertTrue(f.output.discards > 0);
    }

    private static final class Fixture {
        final ObjectNode frame;
        final WorkerStart start;
        final long started = System.nanoTime();
        long now = started;
        final FakeOutput output = new FakeOutput();
        final Hooks hooks = new Hooks();
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        List<TypedRecord> records;
        int sourceCreates;
        int sourceCloses;
        int outputCreates;
        long filteredReadRows;
        boolean failSource;
        FileOutputFormat requestedFormat;

        Fixture(String format) throws Exception { this(HttpFileOutputTestSupport.startFrame(format)); }
        Fixture(ObjectNode frame) throws Exception {
            this.frame = frame;
            start = WorkerStart.parse(frame);
            records = List.of(new TypedRecord(start.fileOutputPlan.outputSchema,
                    List.of(9007199254740993L, new BigDecimal("1.2300"))));
        }
        long deadline() { return started + start.fileOutputPlan.timeoutSeconds * 1_000_000_000L; }
        PipeExecutionHooks pipe() { return new PipeExecutionHooks(start, lines(ack(frame, 1, "ACKNOWLEDGED")), wire); }
        FileArtifactExecutor executor() {
            return new FileArtifactExecutor(new CsvRecordCodec(), () -> now,
                    (root, storage, artifact, maximum, format) -> {
                        outputCreates++;
                        assertEquals(start.fileOutputRoot, root.toString());
                        assertEquals(start.fileOutputPlan.outputStorageIdentity, storage);
                        assertEquals(start.fileOutputArtifactId, artifact);
                        assertEquals(start.fileOutputPlan.maxBytes, maximum);
                        requestedFormat = format;
                        return output;
                    }, (plan, root, policy, executionHooks, began, metrics) -> {
                        sourceCreates++;
                        assertSame(start.fileOutputPlan, plan);
                        assertNull(root);
                        assertSame(start.httpPolicy, policy);
                        assertSame(hooks, executionHooks);
                        assertEquals(started, began);
                        return new RecordSource() {
                            public void read(RowConsumer consumer) throws Exception {
                                metrics.readRows += filteredReadRows;
                                for (TypedRecord record : records) {
                                    metrics.readRows++;
                                    consumer.accept(record);
                                    metrics.outputRows++;
                                }
                                if (failSource) throw new IOException("SYNTHETIC_SOURCE_FAILURE");
                            }
                            public void close() { sourceCloses++; }
                        };
                    });
        }
        ExecutionResult execute() {
            return executor().execute(start.fileOutputPlan, null, start.httpPolicy,
                    start.fileOutputRoot, start.fileOutputArtifactId, hooks, pipe(), started);
        }
    }

    private static final class FakeOutput implements FileArtifactExecutor.ArtifactOutput {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean attempted;
        int discards;
        public ByteArrayOutputStream outputStream() { return bytes; }
        public TrustedFileOutput.Metadata finish() {
            return new TrustedFileOutput.Metadata(bytes.size(), WorkerJson.hash(bytes.toString(StandardCharsets.UTF_8)));
        }
        Runnable beforePublish = () -> { };
        public void publish() { beforePublish.run(); attempted = true; }
        public boolean discardUnpublished() { discards++; return true; }
        public boolean publishAttempted() { return attempted; }
    }

    private static final class Hooks implements ExecutionHooks {
        final AtomicInteger permits = new AtomicInteger();
        int commits;
        int rollbacks;
        int unknowns;
        Runnable onCommit = () -> { };
        public void checkMayWrite() { permits.incrementAndGet(); }
        public CommitDecision beforeCommit() { commits++; onCommit.run(); return CommitDecision.ACKNOWLEDGED; }
        public void afterCommit() { fail("Descriptor must use dedicated PipeExecutionHooks event"); }
        public void afterRollback() { rollbacks++; }
        public void outcomeUnknown() { unknowns++; }
    }
}
