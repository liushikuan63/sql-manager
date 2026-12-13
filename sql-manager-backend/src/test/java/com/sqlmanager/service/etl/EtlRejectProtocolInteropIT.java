package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Java 8 consumer of independently exported Java 21 protocol bytes; no runtime admission. */
class EtlRejectProtocolInteropIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long[] GENERATIONS = {7L, 9007199254740993L, Long.MAX_VALUE};
    private static final String[] MEMBERS = {
            "hello-0.json", "hello-1.json", "hello-2.json",
            "start-0.json", "start-1.json", "start-2.json",
            "result-0.json", "result-1.json", "result-2.json"};

    @Test void actualJava21WireIsNonEmptyExactAndConsumedWithoutChangingBytes() throws Exception {
        String configured = System.getenv("ETL_REJECT_PROTOCOL_WIRE_DIR");
        assertNotNull(configured, "Run the Java 21 producer before this explicit IT");
        Path root = Paths.get(configured).toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(root));
        Map<String, byte[]> before = new HashMap<>();
        List<Path> members;
        try (Stream<Path> paths = Files.list(root)) {
            members = paths.collect(Collectors.toList());
        }
        for (Path path : members) {
            assertTrue(Arrays.asList(MEMBERS).contains(path.getFileName().toString()), "unexpected wire member");
        }
        assertEquals(MEMBERS.length, members.size());
        for (String member : MEMBERS) {
            Path path = root.resolve(member);
            assertTrue(Files.isRegularFile(path));
            byte[] bytes = Files.readAllBytes(path);
            assertTrue(bytes.length > 0, member);
            before.put(member, bytes);
        }

        for (int index = 0; index < GENERATIONS.length; index++) {
            ObjectNode hello = JSON.readValue(before.get("hello-" + index + ".json"), ObjectNode.class);
            ObjectNode start = JSON.readValue(before.get("start-" + index + ".json"), ObjectNode.class);
            assertEquals("HELLO", hello.path("type").asText());
            assertEquals("START", start.path("type").asText());
            assertEquals(GENERATIONS[index], start.path("generation").longValue());
            EtlWorkerProtocol protocol = new EtlWorkerProtocol(start.path("runId").asText(),
                    start.path("generation").longValue(), start.path("snapshotHash").asText(), start.path("nonce").asText());
            EtlWorkerProtocol.Handshake handshake = EtlWorkerProtocol.readHandshake(
                    line(before.get("hello-" + index + ".json")), true, true);
            protocol.enableDiagnostics(start.get("snapshot"));
            protocol.enableRejectArtifact(handshake, start);
            ObjectNode result = protocol.read(line(before.get("result-" + index + ".json")));
            assertEquals("RESULT", result.path("type").asText());
            assertEquals(16, result.size());
            assertEquals(GENERATIONS[index], result.path("generation").longValue());
            assertTrue(result.get("diagnostics").isObject());
            JsonNode artifact = result.get("rejectArtifact");
            assertTrue(artifact.isObject());
            if (index == 1) assertTrue(artifact.path("artifact").isNull());
            if (index == 2) assertTrue(artifact.path("artifact").isObject());
            if (index == 2) assertEquals(Long.MAX_VALUE, artifact.at("/artifact/generation").longValue());
        }
        for (String member : MEMBERS) assertArrayEquals(before.get(member), Files.readAllBytes(root.resolve(member)), member);
        for (String member : MEMBERS) assertEquals(sha(before.get(member)), sha(Files.readAllBytes(root.resolve(member))), member);
    }

    private static ByteArrayInputStream line(byte[] bytes) {
        byte[] withLf = bytes.length > 0 && bytes[bytes.length - 1] == '\n' ? bytes
                : Arrays.copyOf(bytes, bytes.length + 1);
        if (withLf != bytes) withLf[withLf.length - 1] = '\n';
        return new ByteArrayInputStream(withLf);
    }
    private static String sha(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out = new StringBuilder();
        for (byte value : digest) out.append(String.format("%02x", value & 0xff));
        return out.toString();
    }
}
