package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.CsvRecordCodec;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static org.junit.jupiter.api.Assertions.*;

/** Replays EtlPublishedReplayIT#publish from a different checkout. Keep fixtures separate from wire output. */
class PublishedReplayIT {
    @Test void replay() throws Exception {
        Path fixtures = directory("etl.replay.fixtures");
        Path wire = Files.createDirectory(directory("etl.replay.wire"));
        replay(fixtures.resolve("legacy.json"), wire.resolve("legacy.ndjson"), false);
        replay(fixtures.resolve("reject.json"), wire.resolve("reject.ndjson"), true);
    }

    private static Path directory(String name) {
        String configured = System.getProperty(name);
        assertNotNull(configured, "Specify a dedicated absolute directory: -D" + name);
        Path path = Path.of(configured);
        assertTrue(path.isAbsolute());
        return path.normalize();
    }

    private void replay(Path fixture, Path wire, boolean reject) throws Exception {
        byte[] original = Files.readAllBytes(fixture);
        ObjectNode bundle = WorkerJson.parse(original);
        ObjectNode frame = (ObjectNode) bundle.get("start");
        String csv = bundle.get("csv").textValue();
        assertEquals(WorkerJson.hash(csv), frame.at("/file/sha256").textValue());
        assertEquals(csv.getBytes(UTF_8).length, frame.at("/file/sizeBytes").longValue());
        assertEquals(WorkerJson.snapshotHash(frame.get("snapshot")), frame.get("snapshotHash").textValue());
        assertEquals(reject ? "file-output-v9-quality-reject-v1" : "file-output-v1",
                frame.at("/snapshot/capabilityVersion").textValue());
        assertTrue(frame.get("connections").isArray() && frame.get("connections").isEmpty());
        assertThrows(IOException.class, () -> WorkerStart.parse(frame.deepCopy().put("protocolVersion", 2), reject, reject));
        assertThrows(IOException.class, () -> WorkerStart.parse(frame.deepCopy().put("snapshotHash", "0".repeat(64)), reject, reject));
        if (reject) {
            assertThrows(IOException.class, () -> WorkerStart.parse(frame, true, false));
            assertThrows(IOException.class, () -> WorkerStart.parse(frame.deepCopy().put("rejectArtifactVersion", 2), true, true));
            ObjectNode downgrade = frame.deepCopy();
            downgrade.remove("rejectArtifactVersion");
            downgrade.remove("rejectOutput");
            assertThrows(IOException.class, () -> WorkerStart.parse(downgrade, true, false));
        }

        var keys = WorkerStart.newHandshakeKeyPair();
        ObjectNode hello = WorkerStart.hello(keys.getPublic(), reject, reject);
        ObjectNode sealed = RuntimeTestSupport.sealForWorker(frame, hello);
        if (reject) {
            assertThrows(IOException.class, () -> WorkerStart.parseSealed(sealed.deepCopy(), keys.getPrivate(), true, false));
        }
        WorkerStart start = WorkerStart.parseSealed(sealed, keys.getPrivate(), reject, reject);
        assertEquals(reject ? 1 : 0, start.rejectArtifactVersion);
        assertEquals(reject ? 1 : 0, start.diagnosticsVersion);
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(RuntimeTestSupport.line(hello));
        var acks = IntStream.rangeClosed(1, 64).mapToObj(n -> RuntimeTestSupport.ack(frame, n, "ACKNOWLEDGED"))
                .toArray(ObjectNode[]::new);
        var hooks = new PipeExecutionHooks(start, RuntimeTestSupport.lines(acks), requests);
        var primary = new MemoryOutput();
        FileArtifactExecutor.OutputFactory outputs = (root, storage, id, max, format) -> {
            assertEquals(frame.at("/output/artifactId").textValue(), id);
            return primary;
        };
        ExecutionResult result;
        if (reject) {
            assertNull(start.fileOutputPlan);
            assertEquals(WorkerJson.canonical(bundle.get("identity")).toString(),
                    WorkerJson.canonical(start.rejectArtifactPlan.identity()).toString());
            var rejected = new RejectArtifactWriterTest.MemoryOutput();
            var stager = new RejectFileArtifactStager(outputs,
                    (destination, root, checkpoint) -> new RejectArtifactWriter(destination, rejected, checkpoint),
                    (plan, root, execution, began, metrics) -> plan.input().protect(
                            ObservedRecordSource.wrap(source(csv, plan.input()), start.metrics, plan.input().nodeId(), "FILE_SOURCE"),
                            execution, began, metrics), new FileArtifactExecutor()::beginWrite, System::nanoTime);
            var outcome = new RejectFileArtifactExecutor(stager, System::nanoTime).execute(start.rejectExecutionPlan,
                    start.runId, start.generation, start.snapshotHash, start.rejectFileRoot, start.rejectOutputRoot,
                    hooks, System.nanoTime(), start.metrics);
            result = outcome.primary();
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result.code().name());
            assertEquals(RejectArtifactObservation.Status.CONFIRMED, outcome.reject().status());
            assertEquals(1, rejected.publishes);
            assertEquals("{\"id\":2}\n", primary.text());
            assertEquals("{\"schemaVersion\":1,\"nodeId\":\"map\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"id\":-1}}\n", rejected.text());
            RejectFileArtifactStagerTest.assertDescriptor((ObjectNode) outcome.reject().json().get("artifact"), rejected.data.toByteArray(), 1);
            hooks.result(result, start.metrics, outcome.reject());
        } else {
            assertNull(start.rejectExecutionPlan);
            var snapshot = frame.get("snapshot");
            var graph = ChainSnapshotSupport.graph(snapshot, "FILE_SOURCE", "file-output-v1", "FILE_SINK");
            var map = ChainSnapshotSupport.transform(graph, snapshot.get("plan"), (ArrayNode) snapshot.at("/plan/source/fields"));
            var executor = new FileArtifactExecutor(new CsvRecordCodec(), System::nanoTime, outputs,
                    (plan, root, policy, execution, began, metrics) -> ChainRecordSource.route(
                            plan.fileInput().protect(source(csv, plan.fileInput()), execution, began, metrics),
                            (row, consumer) -> {
                                var mapped = map.apply(row);
                                metrics.valueBytes += TransformChain.check(plan.outputSchema, plan.outputFields, mapped, plan.maxValueBytes);
                                consumer.accept(mapped);
                                metrics.outputRows++;
                            }, execution, began, plan.timeoutSeconds));
            result = executor.execute(start.fileOutputPlan, start.fileRoot, start.fileOutputRoot,
                    start.fileOutputArtifactId, hooks, hooks, System.nanoTime());
            assertEquals(ExecutionResult.Status.SUCCEEDED, result.status(), result.code().name());
            assertEquals("key\r\n-1\r\n2\r\n", primary.text());
            hooks.result(result);
        }
        assertEquals(2, result.readRows());
        assertEquals(reject ? 1 : 2, result.batchedRows());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(1, primary.publishes);
        var frames = RuntimeTestSupport.frames(requests);
        assertEquals("RESULT", frames.getLast().get("type").asText());
        assertEquals(reject ? 16 : 14, frames.getLast().size());
        ObjectNode committed = frames.stream().filter(f -> "AFTER_COMMIT".equals(f.get("type").asText())).findFirst().orElseThrow();
        RejectFileArtifactStagerTest.assertDescriptor((ObjectNode) committed.get("artifact"), primary.data.toByteArray(), result.batchedRows());
        assertArrayEquals(original, Files.readAllBytes(fixture));
        Files.write(wire, requests.toByteArray(), CREATE_NEW);
    }

    private static RecordSource source(String csv, FileOutputSnapshotPlan.FileInput input) {
        return new RecordSource() {
            public void read(RowConsumer consumer) throws Exception {
                new CsvRecordCodec().read(new ByteArrayInputStream(csv.getBytes(UTF_8)), input.schema(),
                        RecordFileLimits.defaults(), consumer::accept);
            }
            public void close() { }
        };
    }

    private static final class MemoryOutput extends RejectArtifactWriterTest.MemoryOutput implements FileArtifactExecutor.ArtifactOutput {
        public OutputStream outputStream() { return stream(); }
        public boolean publishAttempted() { return publishes != 0; }
        public boolean discardUnpublished() { return discard(); }
    }
}
