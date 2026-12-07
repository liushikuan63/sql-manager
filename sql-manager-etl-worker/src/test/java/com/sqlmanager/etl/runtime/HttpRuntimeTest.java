package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpRuntimeTest {
    private static final String ORIGIN = "https://example.com/";
    private static final String URL = ORIGIN + "records";

    @Test void eachFormatParsesOnlySinkCredentialsAndConstructsWithoutHttpIo() throws Exception {
        for (String format : List.of("CSV", "JSON_ARRAY", "NDJSON")) {
            ObjectNode frame = httpStart(format);
            WorkerStart parsed = WorkerStart.parse(frame);
            assertNull(parsed.plan);
            assertNull(parsed.filePlan);
            assertNull(parsed.fileRoot);
            assertNotNull(parsed.httpPlan);
            assertNotNull(parsed.httpPolicy);
            assertEquals(Set.of(2L), parsed.connections.keySet());
            assertEquals("jdbc:postgresql://127.0.0.1/warehouse", parsed.connections.get(2L).url);
            try (RecordSource source = parsed.httpPlan.source(parsed.httpPolicy, unreachableHooks(), System.nanoTime())) {
                assertNotNull(source);
            }
        }
    }

    @Test void malformedHttpFramesFailBeforeAnyConnectionAndExposeOnlyProtocolCode() {
        List<Consumer<ObjectNode>> changes = List.of(
                frame -> frame.remove("http"),
                frame -> frame.putNull("http"),
                frame -> frame.putArray("http"),
                frame -> frame.putObject("file").put("root", "private-file-root"),
                frame -> ((ObjectNode) frame.get("http")).put("extra", "private-header"),
                frame -> ((ObjectNode) frame.get("http")).put("policyId", "different-policy"),
                frame -> ((ObjectNode) frame.get("http")).put("policyHash", "ff".repeat(32)),
                frame -> ((ObjectNode) frame.get("http")).putArray("allowedOrigins"),
                frame -> ((ObjectNode) frame.get("http")).putArray("allowedOrigins").add("http://127.0.0.1/"),
                frame -> ((ObjectNode) frame.get("http")).putArray("allowedOrigins").add(ORIGIN).add(ORIGIN),
                frame -> ((ArrayNode) frame.get("connections")).remove(0),
                frame -> ((ArrayNode) frame.get("connections")).add(frame.at("/connections/0").deepCopy()),
                frame -> ((ObjectNode) frame.at("/connections/0")).put("id", 1),
                frame -> ((ObjectNode) frame.at("/connections/0")).put("url", "jdbc:mysql://private-host/warehouse"),
                frame -> ((ObjectNode) frame.at("/connections/0")).remove("password"),
                frame -> ((ObjectNode) frame.at("/connections/0")).putNull("username"),
                frame -> ((ObjectNode) frame.at("/snapshot/plan/source")).put("format", "XML"),
                frame -> ((ObjectNode) frame.at("/snapshot/plan/source")).putNull("fields"),
                frame -> ((ObjectNode) frame.at("/snapshot/plan/source")).put("nodeId", "map"),
                frame -> ((ObjectNode) frame.at("/snapshot/definition/nodes/0")).put("kind", "FILE_SOURCE")
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = httpStart("JSON_ARRAY");
            change.accept(frame);
            rehash(frame);
            AtomicInteger opens = new AtomicInteger();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> null), output, print(errors), credentials -> {
                opens.incrementAndGet();
                throw new SQLException("MUST_NOT_OPEN");
            });
            assertEquals(1, exit);
            assertEquals(0, opens.get());
            assertTrue(frames(output).isEmpty());
            assertEquals("HELLO", wireFrames(output).get(0).path("type").asText());
            assertEquals("WORKER_PROTOCOL_ERROR\n", errors.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
        }
    }

    @Test void cancellationBeforeAdmissionDoesNotOpenSinkOrHttp() {
        ObjectNode frame = httpStart("CSV");
        AtomicInteger opens = new AtomicInteger();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output,
                request -> "MAY_WRITE".equals(request.path("type").asText()) ? "CANCELLED" : "ACKNOWLEDGED"),
                output, print(errors), credentials -> {
                    opens.incrementAndGet();
                    throw new SQLException("MUST_NOT_OPEN");
                });
        assertEquals(1, exit);
        assertEquals(0, opens.get());
        assertEquals(0, errors.size());
        ObjectNode result = frames(output).get(frames(output).size() - 1);
        assertEquals("RESULT", result.path("type").asText());
        assertEquals("CANCELLED", result.path("code").asText());
        assertEquals("NOT_STARTED", result.path("targetState").asText());
        assertEquals(0, result.path("batchedRows").asLong());
    }

    @Test void sinkOpenFailureIsSanitizedWithoutOpeningAnyHttpSourceCredential() {
        ObjectNode frame = httpStart("NDJSON");
        AtomicInteger opens = new AtomicInteger();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> "ACKNOWLEDGED"), output,
                print(errors), credentials -> {
                    opens.incrementAndGet();
                    assertEquals(2L, credentials.id);
                    assertEquals("jdbc:postgresql://127.0.0.1/warehouse", credentials.url);
                    throw new SQLException("private-password jdbc:private-host SELECT secret");
                });
        assertEquals(1, exit);
        assertEquals(1, opens.get());
        assertEquals(0, errors.size());
        ObjectNode result = frames(output).get(frames(output).size() - 1);
        assertEquals("INVALID_CONNECTION", result.path("code").asText());
        assertEquals("NOT_STARTED", result.path("targetState").asText());
        for (String value : List.of("private-password", "jdbc:", "private-host", "SELECT", "secret", URL)) {
            assertFalse(output.toString(StandardCharsets.UTF_8).contains(value));
        }
    }

    @Test void failedSinkIdentityClosesTheOnlyConnectionWithoutStartingSource() {
        ObjectNode frame = httpStart("JSON_ARRAY");
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        Connection target = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) { closes.incrementAndGet(); return null; }
                    if ("isClosed".equals(method.getName())) return false;
                    throw new SQLException("private-identity-detail");
                });
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> "ACKNOWLEDGED"), output,
                print(errors), credentials -> { opens.incrementAndGet(); assertEquals(2L, credentials.id); return target; });
        assertEquals(1, exit);
        assertEquals(1, opens.get());
        assertEquals(1, closes.get());
        assertEquals(0, errors.size());
        ObjectNode result = frames(output).get(frames(output).size() - 1);
        assertEquals("NOT_STARTED", result.path("targetState").asText());
        assertEquals(0, result.path("batchedRows").asLong());
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("private-identity-detail"));
    }

    private static ObjectNode httpStart(String format) {
        ObjectNode frame = start();
        ObjectNode snapshot = ((ObjectNode) frame.get("snapshot")).put("capabilityVersion", "http-jdbc-v1");
        ObjectNode node = (ObjectNode) frame.at("/snapshot/definition/nodes/0");
        node.put("kind", "HTTP_SOURCE");
        node.putObject("config").put("url", URL).put("format", format).put("maxBytes", 67108864)
                .set("fields", defaultFields());
        String policyHash = WorkerJson.snapshotHash(WorkerJson.JSON.createArrayNode().add(ORIGIN));
        ((ObjectNode) snapshot.get("plan")).putObject("source").put("nodeId", "read")
                .put("url", URL).put("origin", ORIGIN).put("policyId", "http-public-v1").put("policyHash", policyHash)
                .put("format", format).put("maxBytes", 67108864).set("fields", defaultFields());
        ((ArrayNode) snapshot.get("connections")).remove(0);
        ((ArrayNode) frame.get("connections")).remove(0);
        frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", policyHash)
                .putArray("allowedOrigins").add(ORIGIN);
        return rehash(frame);
    }

    private static ExecutionHooks unreachableHooks() {
        return new ExecutionHooks() {
            @Override public void checkMayWrite() { fail("No admission without read"); }
            @Override public CommitDecision beforeCommit() { return fail("No commit without read"); }
            @Override public void afterCommit() { fail("No commit without read"); }
            @Override public void afterRollback() { fail("No rollback without read"); }
            @Override public void outcomeUnknown() { fail("No transaction without read"); }
        };
    }

    private static PrintStream print(ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }
}
