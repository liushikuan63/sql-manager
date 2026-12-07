package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static com.sqlmanager.etl.runtime.FileOutputTestSupport.CONTENT;
import static com.sqlmanager.etl.runtime.FileOutputTestSupport.startFrame;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.posixRoot;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.writeAsset;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.ack;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.frames;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.lines;
import static org.junit.jupiter.api.Assertions.*;

class FileArtifactExecutorTest {
    @Test void streamsSourceTransformsPublishesAndConfirmsOneCsvArtifact(@TempDir Path temporary) throws Exception {
        Path inputRoot = posixRoot(temporary);
        Path outputRoot = posixRoot(temporary);
        writeAsset(inputRoot, CONTENT);
        ObjectNode frame = startFrame(inputRoot.toString(), outputRoot.toString(), CONTENT);
        WorkerStart start = WorkerStart.parse(frame);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(
                ack(frame, 1, "ACKNOWLEDGED"), ack(frame, 2, "ACKNOWLEDGED"),
                ack(frame, 3, "ACKNOWLEDGED"), ack(frame, 4, "ACKNOWLEDGED"),
                ack(frame, 5, "ACKNOWLEDGED")), wire);
        hooks.checkMayWrite();

        ExecutionResult result = new FileArtifactExecutor().execute(start.fileOutputPlan, start.fileRoot,
                start.fileOutputRoot, start.fileOutputArtifactId, hooks, hooks, System.nanoTime());

        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        assertEquals(1, result.readRows());
        assertEquals(1, result.batchedRows());
        try (Stream<Path> files = Files.list(outputRoot)) {
            assertEquals(1, files.filter(path -> path.getFileName().toString()
                    .equals(start.fileOutputArtifactId + ".csv")).count());
        }
        assertEquals("row_id,total\r\n2,1.2300\r\n", Files.readString(
                outputRoot.resolve(start.fileOutputArtifactId + ".csv"), StandardCharsets.UTF_8));
        List<ObjectNode> requests = frames(wire);
        assertEquals(List.of("MAY_WRITE", "MAY_WRITE", "BEFORE_COMMIT", "MAY_WRITE", "AFTER_COMMIT"),
                requests.stream().map(request -> request.path("type").asText()).toList());
        assertEquals(1, requests.get(4).path("artifact").path("rowCount").asLong());
        assertEquals(WorkerJson.hash("row_id,total\r\n2,1.2300\r\n"),
                requests.get(4).path("artifact").path("sha256").asText());
    }

    @Test void streamsAndPublishesJsonArrayWithoutChangingThePosixGate(@TempDir Path temporary) throws Exception {
        Path inputRoot = posixRoot(temporary);
        Path outputRoot = posixRoot(temporary);
        writeAsset(inputRoot, CONTENT);
        ObjectNode frame = FileOutputTestSupport.jsonOutput(startFrame(inputRoot.toString(), outputRoot.toString(), CONTENT));
        WorkerStart start = WorkerStart.parse(frame);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(
                ack(frame, 1, "ACKNOWLEDGED"), ack(frame, 2, "ACKNOWLEDGED"),
                ack(frame, 3, "ACKNOWLEDGED"), ack(frame, 4, "ACKNOWLEDGED"),
                ack(frame, 5, "ACKNOWLEDGED")), wire);
        hooks.checkMayWrite();
        ExecutionResult result = new FileArtifactExecutor().execute(start.fileOutputPlan, start.fileRoot,
                start.fileOutputRoot, start.fileOutputArtifactId, hooks, hooks, System.nanoTime());
        assertEquals(ExecutionResult.Status.SUCCEEDED, result.status());
        assertEquals(ExecutionResult.TargetState.COMMITTED, result.targetState());
        String expected = "[{\"row_id\":2,\"total\":1.2300}]";
        assertEquals(expected, Files.readString(outputRoot.resolve(start.fileOutputArtifactId + ".json"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(outputRoot.resolve(start.fileOutputArtifactId + ".csv")));
        ObjectNode afterCommit = frames(wire).stream().filter(r -> r.has("artifact")).findFirst().orElseThrow();
        assertEquals("JSON_ARRAY", afterCommit.path("artifact").path("format").asText());
        assertEquals(WorkerJson.hash(expected), afterCommit.path("artifact").path("sha256").asText());
        assertEquals(expected.getBytes(StandardCharsets.UTF_8).length, afterCommit.path("artifact").path("sizeBytes").asLong());
    }

    @Test void preCommitFailureRemovesOnlyItsTemporaryAndAcknowledgesRollback(@TempDir Path temporary) throws Exception {
        Path inputRoot = posixRoot(temporary);
        Path outputRoot = posixRoot(temporary);
        writeAsset(inputRoot, "not-json");
        ObjectNode frame = startFrame(inputRoot.toString(), outputRoot.toString(), "not-json");
        WorkerStart start = WorkerStart.parse(frame);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        PipeExecutionHooks hooks = new PipeExecutionHooks(start, lines(
                ack(frame, 1, "ACKNOWLEDGED"), ack(frame, 2, "ACKNOWLEDGED")), wire);
        hooks.checkMayWrite();

        ExecutionResult result = new FileArtifactExecutor().execute(start.fileOutputPlan, start.fileRoot,
                start.fileOutputRoot, start.fileOutputArtifactId, hooks, hooks, System.nanoTime());

        assertEquals(ExecutionResult.Status.FAILED, result.status());
        assertEquals(ExecutionResult.TargetState.ROLLED_BACK, result.targetState());
        try (var files = Files.list(outputRoot)) { assertEquals(0, files.count()); }
        assertEquals(List.of("MAY_WRITE", "AFTER_ROLLBACK"),
                frames(wire).stream().map(request -> request.path("type").asText()).toList());
    }

    @Test void workerMainUsesNoJdbcOpenerForPureFileOutput(@TempDir Path temporary) throws Exception {
        try {
            Path inputRoot = posixRoot(temporary);
            Path outputRoot = posixRoot(temporary);
            writeAsset(inputRoot, CONTENT);
            ObjectNode frame = startFrame(inputRoot.toString(), outputRoot.toString(), CONTENT);
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            AtomicBoolean jdbcOpened = new AtomicBoolean();
            int exit;
            try (PrintStream errors = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
                exit = EtlWorkerMain.run(new RuntimeTestSupport.ParentPipe(frame, wire, request -> switch (request.path("type").asText()) {
                    case "MAY_WRITE", "BEFORE_COMMIT", "AFTER_COMMIT", "RESULT" -> "ACKNOWLEDGED";
                    default -> null;
                }), wire, errors, credentials -> {
                    jdbcOpened.set(true);
                    throw new AssertionError("Pure file execution must not open JDBC");
                });
            }
            assertEquals(0, exit);
            assertFalse(jdbcOpened.get());
            assertTrue(wire.toString(StandardCharsets.UTF_8).contains("\"type\":\"HELLO\""));
            String artifactId = frame.at("/output/artifactId").asText();
            assertEquals("row_id,total\r\n2,1.2300\r\n", Files.readString(
                    outputRoot.resolve(artifactId + ".csv"), StandardCharsets.UTF_8));
            List<ObjectNode> requests = frames(wire);
            assertEquals("AFTER_COMMIT", requests.stream().filter(request -> request.has("artifact"))
                    .findFirst().orElseThrow().path("type").asText());
        } finally {
            try (Stream<Path> paths = Files.walk(temporary)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
