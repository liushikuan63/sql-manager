package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class EtlWorkerMainTest {
    @Test void negotiatedDiagnosticsRegisterEveryFrozenNodeBeforeEarlyCancellationWithoutOpeningConnections() throws Exception {
        for (ObjectNode frame : List.of(start(), FileRuntimeTestSupport.fileStart(), FileOutputTestSupport.startFrame(),
                HttpFileOutputTestSupport.startFrame("CSV"), JdbcFileOutputTestSupport.startFrame("CSV"),
                FileDagTestSupport.frame(start(), "/synthetic/first", "[]", "/synthetic/second", "[]"))) {
            frame.put("diagnosticsVersion", 1);
            ByteArrayOutputStream output = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
            AtomicInteger opens = new AtomicInteger();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> request.path("seq").asLong() == 1
                    ? "CANCELLED" : "ACKNOWLEDGED"), output, print(errors), credentials -> {
                opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
            }, true);
            assertEquals(1, wireFrames(output).getFirst().at("/diagnosticsVersions/0").asInt());
            assertEquals(1, exit); assertEquals(0, opens.get()); assertEquals(0, errors.size());
            ObjectNode result = frames(output).getLast();
            assertEquals("RESULT", result.path("type").asText());
            assertEquals("CANCELLED", result.path("code").asText());
            assertEquals(1, result.at("/diagnostics/version").asInt());
            assertEquals(frame.at("/snapshot/definition/nodes").size(), result.at("/diagnostics/nodes").size());
            for (var node : result.at("/diagnostics/nodes")) {
                assertEquals(0, node.path("input").longValue()); assertEquals(0, node.path("output").longValue());
                assertEquals(0, node.path("rejected").longValue()); assertTrue(node.path("error").isNull());
            }
        }
    }

    @Test void offeredButUnselectedDiagnosticsKeepLegacyResultShape() throws Exception {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        EtlWorkerMain.run(new ParentPipe(frame, output, request -> request.path("seq").asLong() == 1
                ? "CANCELLED" : "ACKNOWLEDGED"), output, print(errors), credentials -> { throw new AssertionError("MUST_NOT_OPEN"); }, true);
        assertEquals(1, wireFrames(output).getFirst().at("/diagnosticsVersions/0").asInt());
        assertEquals(0, errors.size()); assertEquals(14, frames(output).getLast().size());
        assertFalse(frames(output).getLast().has("diagnostics"));
    }

    @Test void invalidStartNeverOpensAnyConnectionOrEchoesPrivateData() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> f.put("protocolVersion", 2), f -> f.put("generation", "7"), f -> f.put("generation", 0),
                f -> f.put("runId", "1-1-1-1-1"), f -> f.put("nonce", "not-a-nonce"), f -> f.put("extra", true),
                f -> f.put("snapshotHash", "00".repeat(32)),
                f -> ((ObjectNode) f.at("/connections/0")).remove("password"),
                f -> ((ObjectNode) f.at("/connections/0")).putNull("username"),
                f -> ((ObjectNode) f.at("/connections/0")).put("url", "jdbc:h2:mem:forbidden"),
                f -> ((ObjectNode) f.at("/connections/0")).put("url", "jdbc:postgresql://wrong-dialect/database"),
                f -> ((ObjectNode) f.at("/connections/1")).put("url", "http://not-jdbc/"),
                f -> ((ArrayNode) f.get("connections")).remove(1),
                f -> ((ArrayNode) f.get("connections")).add(f.at("/connections/0").deepCopy()),
                f -> ((ObjectNode) f.at("/connections/1")).put("id", 99),
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("driverVersion", "tampered")
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = start(); change.accept(frame);
            AtomicInteger opens = new AtomicInteger(); ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> null), output, print(errors), credentials -> {
                opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
            });
            assertEquals(1, exit);
            assertEquals(0, opens.get());
            assertTrue(frames(output).isEmpty());
            assertEquals("HELLO", wireFrames(output).get(0).path("type").asText());
            assertEquals("WORKER_PROTOCOL_ERROR\n", normalize(errors));
        }
    }

    @Test void rejectsCiphertextAndAuthenticatedIdentityTamperingBeforeAnyRequestOrConnection() {
        for (boolean changeGeneration : List.of(false, true)) {
            ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream(); AtomicInteger opens = new AtomicInteger();
            int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> "ACKNOWLEDGED", sealed -> {
                if (changeGeneration) sealed.put("generation", sealed.path("generation").asLong() + 1);
                else {
                    ObjectNode envelope = (ObjectNode) sealed.get("sealedConnections");
                    String ciphertext = envelope.path("ciphertext").asText();
                    envelope.put("ciphertext", (ciphertext.charAt(0) == 'A' ? 'B' : 'A') + ciphertext.substring(1));
                }
            }), output, print(errors), credentials -> {
                opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
            });
            assertEquals(1, exit);
            assertEquals(0, opens.get());
            assertTrue(frames(output).isEmpty());
            assertEquals("WORKER_PROTOCOL_ERROR\n", normalize(errors));
        }
    }

    @Test void sealedCredentialsAreBoundToOneWorkerKeyAndAllExecutionIdentityFields() throws Exception {
        ObjectNode frame = start();
        var key = WorkerStart.newHandshakeKeyPair();
        ObjectNode sealed = sealForWorker(frame, WorkerStart.hello(key.getPublic()));
        WorkerStart parsed = WorkerStart.parseSealed(sealed, key.getPrivate());
        for (var expected : frame.path("connections")) {
            WorkerStart.Credentials actual = parsed.connections.get(expected.path("id").asLong());
            assertEquals(expected.path("url").asText(), actual.url);
            assertEquals(expected.path("username").asText(), actual.username);
            assertEquals(expected.path("password").asText(), actual.password);
            assertFalse(sealed.toString().contains(expected.path("password").asText()));
        }
        assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(sealed, WorkerStart.newHandshakeKeyPair().getPrivate()));
        for (String field : List.of("runId", "generation", "snapshotHash", "nonce")) {
            ObjectNode changed = sealed.deepCopy();
            if ("runId".equals(field)) changed.put(field, "20000000-0000-0000-0000-000000000002");
            else if ("generation".equals(field)) changed.put(field, changed.path(field).asLong() + 1);
            else changed.put(field, "c".repeat(64));
            assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(changed, key.getPrivate()));
        }
        ObjectNode mixed = sealed.deepCopy();
        mixed.set("connections", frame.get("connections"));
        assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(mixed, key.getPrivate()));
        for (String field : List.of("wrappedKey", "iv", "ciphertext", "keyAlgorithm", "contentAlgorithm")) {
            ObjectNode malformed = sealed.deepCopy();
            ((ObjectNode) malformed.path("sealedConnections")).put(field, "invalid");
            assertThrows(java.io.IOException.class, () -> WorkerStart.parseSealed(malformed, key.getPrivate()));
        }
    }

    @Test void plaintextStartIsRejectedWithoutEchoingCredentials() {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream(); AtomicInteger opens = new AtomicInteger();
        int exit = EtlWorkerMain.run(lines(frame), output, print(errors), credentials -> {
            opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
        });
        assertEquals(1, exit);
        assertEquals(0, opens.get());
        assertEquals("WORKER_PROTOCOL_ERROR\n", normalize(errors));
        assertEquals(List.of("HELLO"), wireFrames(output).stream().map(f -> f.path("type").asText()).toList());
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("private-source-password"));
    }

    @Test void cancelledBeforeFirstConnectionReportsNotStartedNotRolledBack() {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream(); AtomicInteger opens = new AtomicInteger();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> request.path("seq").asLong() == 1
                ? "CANCELLED" : "ACKNOWLEDGED"), output, print(errors), credentials -> {
            opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
        });
        assertEquals(1, exit); assertEquals(0, opens.get()); assertEquals(0, errors.size());
        ObjectNode result = frames(output).get(1);
        assertEquals("RESULT", result.get("type").textValue());
        assertEquals("FAILED", result.get("status").textValue());
        assertEquals("CANCELLED", result.get("code").textValue());
        assertEquals("NOT_STARTED", result.get("targetState").textValue());
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("AFTER_ROLLBACK"));
    }

    @Test void cancellationAfterJdbcFileSourcePreflightClosesSourceWithoutOpeningTarget() {
        ObjectNode frame = JdbcFileOutputTestSupport.startFrame("CSV");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        List<Long> openedConnectionIds = new ArrayList<>();
        List<String> events = new ArrayList<>();
        AtomicInteger sourceCloses = new AtomicInteger();
        AtomicInteger identityQueries = new AtomicInteger();
        Connection source = verifiedMysqlConnection(events, sourceCloses, identityQueries);

        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> {
            String type = request.path("type").asText();
            events.add(type + ":" + request.path("seq").asLong());
            return request.path("seq").asLong() == 2 ? "CANCELLED" : "ACKNOWLEDGED";
        }), output, print(errors), credentials -> {
            openedConnectionIds.add(credentials.id);
            events.add("open:" + credentials.id);
            return source;
        });

        assertEquals(1, exit);
        assertEquals(0, errors.size());
        assertEquals(List.of(1L), openedConnectionIds);
        assertEquals(1, identityQueries.get());
        assertEquals(1, sourceCloses.get());
        assertEquals(List.of("MAY_WRITE", "MAY_WRITE", "RESULT"), frames(output).stream()
                .map(request -> request.path("type").asText()).toList());
        assertEquals("FAILED", frames(output).get(2).path("status").asText());
        assertEquals("CANCELLED", frames(output).get(2).path("code").asText());
        assertEquals("NOT_STARTED", frames(output).get(2).path("targetState").asText());
        assertEquals(List.of("MAY_WRITE:1", "open:1", "verify-source", "MAY_WRITE:2", "close-source", "RESULT:3"), events);
    }

    @Test void realOpenerFailureIsSanitizedAndPersistedBeforeExit() {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream(); AtomicInteger opens = new AtomicInteger();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> "ACKNOWLEDGED"), output, print(errors), credentials -> {
            opens.incrementAndGet();
            throw new SQLException("private-source-password jdbc:mysql://private-host SELECT secret FROM rows");
        });
        assertEquals(1, exit); assertEquals(1, opens.get()); assertEquals(0, errors.size());
        ObjectNode result = frames(output).get(1);
        assertEquals("INVALID_CONNECTION", result.get("code").textValue());
        assertEquals("NOT_STARTED", result.get("targetState").textValue());
        assertEquals(0, result.get("batchedRows").longValue());
        for (String secret : List.of("password", "jdbc:", "private-host", "SELECT", "secret")) {
            assertFalse(output.toString(StandardCharsets.UTF_8).contains(secret));
        }
    }

    @Test void missingInitialAckNeverOpensAConnectionAndMissingResultAckIsNotSuccess() {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream(); AtomicInteger opens = new AtomicInteger();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> null), output, print(errors), credentials -> {
            opens.incrementAndGet(); throw new SQLException("MUST_NOT_OPEN");
        });
        assertEquals(2, exit); assertEquals(0, opens.get());
        assertEquals("WORKER_ACK_FAILED\n", normalize(errors));
        assertEquals("NOT_STARTED", frames(output).get(1).get("targetState").textValue());
    }

    @Test void rejectedResultAckCannotProduceAZeroExit() {
        ObjectNode frame = start(); ByteArrayOutputStream output = new ByteArrayOutputStream();
        int exit = EtlWorkerMain.run(new ParentPipe(frame, output, request -> request.path("seq").asLong() == 1
                ? "CANCELLED" : "REJECTED"), output,
                print(new ByteArrayOutputStream()), credentials -> { throw new SQLException("MUST_NOT_OPEN"); });
        assertEquals(2, exit);
        assertEquals("NOT_STARTED", frames(output).get(1).get("targetState").textValue());
    }

    private static Connection verifiedMysqlConnection(List<String> events, AtomicInteger closes,
                                                      AtomicInteger identityQueries) {
        DatabaseMetaData metadata = proxy(DatabaseMetaData.class, (proxy, method, arguments) -> switch (method.getName()) {
            case "getDatabaseProductName" -> "MySQL";
            case "getDatabaseMajorVersion" -> 8;
            case "getDriverName" -> "MySQL Connector/J";
            case "getDriverVersion" -> "8.0.33";
            case "supportsTransactions" -> true;
            default -> defaultValue(method.getReturnType());
        });
        ResultSet identity = proxy(ResultSet.class, new InvocationHandler() {
            private boolean returned;

            @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
                return switch (method.getName()) {
                    case "next" -> {
                        if (returned) yield false;
                        returned = true;
                        yield true;
                    }
                    case "getString" -> MYSQL_ID;
                    case "getInt" -> 0;
                    case "wasNull" -> false;
                    default -> defaultValue(method.getReturnType());
                };
            }
        });
        Statement statement = proxy(Statement.class, (proxy, method, arguments) -> switch (method.getName()) {
            case "executeQuery" -> {
                identityQueries.incrementAndGet();
                events.add("verify-source");
                yield identity;
            }
            default -> defaultValue(method.getReturnType());
        });
        return proxy(Connection.class, (proxy, method, arguments) -> switch (method.getName()) {
            case "isClosed" -> false;
            case "getAutoCommit" -> true;
            case "getNetworkTimeout" -> PhysicalConnectionVerifier.NETWORK_TIMEOUT_MILLIS;
            case "getMetaData" -> metadata;
            case "getCatalog" -> "SourceDb";
            case "createStatement" -> statement;
            case "close" -> {
                closes.incrementAndGet();
                events.add("close-source");
                yield null;
            }
            default -> defaultValue(method.getReturnType());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(EtlWorkerMainTest.class.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    private static PrintStream print(ByteArrayOutputStream bytes) { return new PrintStream(bytes, true, StandardCharsets.UTF_8); }
    private static String normalize(ByteArrayOutputStream bytes) { return bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"); }
}
