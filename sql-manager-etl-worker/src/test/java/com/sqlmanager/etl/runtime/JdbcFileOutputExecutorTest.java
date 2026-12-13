package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.FileOutputFormat;
import com.sqlmanager.etl.connector.file.TrustedFileOutput;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.runtime.JdbcFileOutputTestSupport.startFrame;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.ack;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.frames;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.lines;
import static org.junit.jupiter.api.Assertions.*;

class JdbcFileOutputExecutorTest {
    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void closesJdbcSourceBeforeFinishingAndPublishingTheArtifact(String format) throws Exception {
        Fixture fixture = new Fixture(format);
        RecordSource source = fixture.source(false, false);

        ExecutionResult result = fixture.execute(source, fixture.outputFactory());

        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(FailureCode.NONE, result.code());
        assertEquals(1, result.readRows());
        assertEquals(1, result.batchedRows());
        assertEquals(17, result.valueBytes());
        assertEquals(1, fixture.hooks.commits);
        assertEquals(0, fixture.hooks.rollbacks);
        assertEquals(1, fixture.output.finishCalls);
        assertTrue(fixture.output.attempted);
        assertTrue(fixture.output.discards == 0);
        assertTrue(fixture.events.indexOf("source-close") < fixture.events.indexOf("output-finish"));
        assertTrue(fixture.events.indexOf("source-close") < fixture.events.indexOf("output-publish"));
        String expected = format.equals("CSV") ? "row_id,total\r\n9007199254740993,1.2300\r\n"
                : "[{\"row_id\":9007199254740993,\"total\":1.2300}]";
        if (format.equals("NDJSON")) expected = expected.substring(1, expected.length() - 1) + "\n";
        assertEquals(expected, fixture.output.bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("AFTER_COMMIT", frames(fixture.wire).getFirst().path("type").asText());
    }

    @Test void outputCreationFailureStillClosesThePreparedJdbcSource() throws Exception {
        Fixture fixture = new Fixture("CSV");
        ExecutionResult result = fixture.execute(fixture.source(false, false),
                (root, storage, artifact, maximum, format) -> { throw new IOException("OUTPUT_CREATE_FAILED"); });

        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(List.of("source-close"), fixture.events);
        assertEquals(0, fixture.hooks.commits);
        assertEquals(1, fixture.hooks.rollbacks);
        assertEquals(0, fixture.output.finishCalls);
        assertFalse(fixture.output.attempted);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void writerInitializationFailureStillClosesThePreparedJdbcSource(String format) throws Exception {
        Fixture fixture = new Fixture(format);
        FileArtifactExecutor.OutputFactory outputFactory = (root, storage, artifact, maximum, outputFormat) -> {
            fixture.output.stream = new OutputStream() {
                @Override public void write(int value) throws IOException { throw new IOException("WRITER_INIT_FAILED"); }
            };
            return fixture.output;
        };

        ExecutionResult result = fixture.execute(fixture.source(false, false), outputFactory);

        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(List.of("source-close"), fixture.events);
        assertTrue(fixture.output.discards > 0);
        assertEquals(0, fixture.output.finishCalls);
        assertFalse(fixture.output.attempted);
        assertEquals(1, fixture.hooks.rollbacks);
    }

    @Test void sourceReadFailureClosesThePreparedSourceAndDiscardsPartialOutput() throws Exception {
        Fixture fixture = new Fixture("CSV");
        ExecutionResult result = fixture.execute(fixture.source(false, true), fixture.outputFactory());

        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(List.of("source-read", "source-close"), fixture.events);
        assertEquals(0, fixture.output.finishCalls);
        assertFalse(fixture.output.attempted);
        assertTrue(fixture.output.discards > 0);
        assertEquals(1, fixture.hooks.rollbacks);
    }

    @Test void closeFailurePreventsFinishAndPublishAndStillClosesTheOwningConnection() throws Exception {
        Fixture fixture = new Fixture("CSV");
        AtomicInteger connectionCloses = new AtomicInteger();
        Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("close")) {
                        connectionCloses.incrementAndGet();
                        return null;
                    }
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    if (method.getReturnType() == long.class) return 0L;
                    return null;
                });
        RecordSource delegate = fixture.source(true, false);
        RecordSource owningSource = JdbcFileOutputSnapshotPlan.owningSource(delegate, connection);

        ExecutionResult result = fixture.execute(owningSource, fixture.outputFactory());

        assertEquals(FailureCode.READ_FAILED, result.code());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        assertEquals(1, connectionCloses.get());
        assertTrue(fixture.events.indexOf("source-close") >= 0);
        assertEquals(0, fixture.output.finishCalls);
        assertFalse(fixture.output.attempted);
        assertTrue(fixture.output.discards > 0);
        assertEquals(0, fixture.hooks.commits);
        assertEquals(1, fixture.hooks.rollbacks);
    }

    private static final class Fixture {
        final ObjectNode frame;
        final WorkerStart start;
        final long started = System.nanoTime();
        final List<String> events = new ArrayList<>();
        final FakeOutput output = new FakeOutput(events);
        final Hooks hooks = new Hooks();
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        final FileOutputSnapshotPlan.Metrics metrics = new FileOutputSnapshotPlan.Metrics();

        Fixture(String format) throws Exception {
            frame = startFrame(format);
            start = WorkerStart.parse(frame);
        }

        RecordSource source(boolean closeFails, boolean readFails) {
            TypedRecord row = new TypedRecord(start.jdbcFileOutputPlan.outputSchema,
                    List.of(9_007_199_254_740_993L, new BigDecimal("1.2300")));
            return new RecordSource() {
                @Override public void read(RowConsumer consumer) throws Exception {
                    events.add("source-read");
                    metrics.readRows++;
                    consumer.accept(row);
                    metrics.outputRows++;
                    metrics.valueBytes += 17;
                    if (readFails) throw new IOException("SOURCE_READ_FAILED");
                }

                @Override public void close() throws Exception {
                    events.add("source-close");
                    if (closeFails) throw new IOException("SOURCE_CLOSE_FAILED");
                }
            };
        }

        FileArtifactExecutor.OutputFactory outputFactory() {
            return (root, storage, artifact, maximum, format) -> {
                assertEquals(start.jdbcFileOutputRoot, root.toString());
                assertEquals(start.jdbcFileOutputPlan.outputStorageIdentity, storage);
                assertEquals(start.jdbcFileOutputArtifactId, artifact);
                assertEquals(start.jdbcFileOutputPlan.maxBytes, maximum);
                assertEquals(start.jdbcFileOutputPlan.outputFormat, format);
                return output;
            };
        }

        ExecutionResult execute(RecordSource source, FileArtifactExecutor.OutputFactory outputFactory) {
            PipeExecutionHooks pipe = new PipeExecutionHooks(start,
                    lines(ack(frame, 1, "ACKNOWLEDGED")), wire);
            FileArtifactExecutor executor = new FileArtifactExecutor(new CsvRecordCodec(), System::nanoTime,
                    outputFactory, (plan, root, policy, executionHooks, began, sourceMetrics) -> {
                        throw new AssertionError("Prepared JDBC source must be used directly");
                    });
            return executor.execute(start.jdbcFileOutputPlan, source, metrics,
                    start.jdbcFileOutputRoot, start.jdbcFileOutputArtifactId, hooks, pipe, started);
        }
    }

    private static final class FakeOutput implements FileArtifactExecutor.ArtifactOutput {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final List<String> events;
        OutputStream stream = bytes;
        boolean attempted;
        int finishCalls;
        int discards;

        FakeOutput(List<String> events) { this.events = events; }
        @Override public OutputStream outputStream() { return stream; }
        @Override public TrustedFileOutput.Metadata finish() {
            finishCalls++;
            events.add("output-finish");
            return new TrustedFileOutput.Metadata(bytes.size(), WorkerJson.hash(bytes.toString(java.nio.charset.StandardCharsets.UTF_8)));
        }
        @Override public void publish() {
            attempted = true;
            events.add("output-publish");
        }
        @Override public boolean discardUnpublished() { discards++; return true; }
        @Override public boolean publishAttempted() { return attempted; }
    }

    private static final class Hooks implements ExecutionHooks {
        int commits;
        int rollbacks;
        int unknowns;

        @Override public void checkMayWrite() { }
        @Override public CommitDecision beforeCommit() { commits++; return CommitDecision.ACKNOWLEDGED; }
        @Override public void afterCommit() { fail("Artifact descriptor uses PipeExecutionHooks"); }
        @Override public void afterRollback() { rollbacks++; }
        @Override public void outcomeUnknown() { unknowns++; }
    }
}
