package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actual Java child processes, but no database/socket service and no real credentials. */
@Timeout(25)
class EtlWorkerProcessTest {
    @Test void publicMainRunsOverPrivatePipesAndPersistsCancelledNotStartedResult() throws Exception {
        ObjectNode frame = start();
        Process process = launch();
        try {
            ObjectNode hello = readFrame(process.getInputStream());
            assertEquals("HELLO", hello.path("type").asText());
            ObjectNode sealed = sealForWorker(frame, hello);
            assertFalse(sealed.has("connections"));
            for (var connection : frame.path("connections")) {
                assertFalse(sealed.toString().contains(connection.path("password").asText()));
            }
            try (var input = process.getOutputStream()) {
                input.write(line(sealed));
                input.write(line(ack(frame, 1, "CANCELLED")));
                input.write(line(ack(frame, 2, "ACKNOWLEDGED")));
            }
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Worker must exit after RESULT ACK");
            assertEquals(1, process.exitValue());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            output.write(WorkerJson.JSON.writeValueAsBytes(hello)); output.write('\n');
            output.writeBytes(process.getInputStream().readAllBytes());
            List<ObjectNode> requests = frames(output);
            assertEquals(List.of("MAY_WRITE", "RESULT"), requests.stream().map(n -> n.get("type").textValue()).toList());
            assertEquals("CANCELLED", requests.get(1).get("code").textValue());
            assertEquals("NOT_STARTED", requests.get(1).get("targetState").textValue());
            assertEquals(0, process.getErrorStream().readAllBytes().length);
            assertFalse(output.toString(StandardCharsets.UTF_8).contains("private-source-password"));
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    @Test void malformedInputExitsWithOnlyAFixedSafeErrorCode() throws Exception {
        Process process = launch();
        try {
            ObjectNode hello = readFrame(process.getInputStream());
            assertEquals("HELLO", hello.path("type").asText());
            try (var input = process.getOutputStream()) {
                input.write("{\"password\":\"private-value\",\"password\":\"duplicate\"}\n".getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(1, process.exitValue());
            assertEquals(0, process.getInputStream().readAllBytes().length);
            assertEquals("WORKER_PROTOCOL_ERROR\n", new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n"));
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    private static ObjectNode readFrame(java.io.InputStream input) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (;;) {
            int value = input.read();
            if (value < 0) throw new java.io.IOException("WORKER_HELLO_EOF");
            if (value == '\n') break;
            if (bytes.size() >= WorkerJson.FRAME_BYTES) throw new java.io.IOException("WORKER_HELLO_TOO_LARGE");
            bytes.write(value);
        }
        return WorkerJson.parse(bytes.toByteArray());
    }

    private static Process launch() throws Exception {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(executable, "-cp", classPath, EtlWorkerMain.class.getName()).start();
    }
}
