package com.sqlmanager.service.etl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(20)
class EtlRunServiceFileTest {
    private static final String RUN = "947d581f-fce2-4471-b267-df4cfc759725";
    private static final String FLOW = "06f2a25c-5b6e-4f4f-98b0-c8f218da9915";
    private static final String VERSION = "cf42c976-85c5-4a4f-bb4f-3272da173a59";
    private static final String ASSET = "947d581f-fce2-8471-b267-df4cfc759725";
    private static final String SECOND_ASSET = "947d581f-fce2-8471-b267-df4cfc759726";
    private static final String SHA256 = "1111111111111111111111111111111111111111111111111111111111111111";
    private static final String STORAGE = "2222222222222222222222222222222222222222222222222222222222222222";
    private static final String ROOT = "/synthetic-etl-root";
    private static final String PASSWORD = "synthetic-target-password";
    private static final String TOKEN = "synthetic-private-token";
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"CSV,1", "JSON_ARRAY,67108864", "NDJSON,16"})
    void fileStartUsesOnlyBoundBootstrapAndTargetCredentials(String format, long size) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.source().put("format", format).put("sizeBytes", size);
            ((ObjectNode) fixture.snapshot.path("definition").path("nodes").get(0).path("config")).put("format", format);
            when(fixture.files.bootstrap(ASSET, size, SHA256, STORAGE)).thenReturn(binding(size));
            fixture.launch();
            fixture.await("SUCCEEDED");
            ObjectNode start = fixture.child.get().start;
            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file"), names(start));
            assertEquals(1, start.path("protocolVersion").intValue());
            assertEquals("START", start.path("type").textValue());
            assertEquals(RUN, start.path("runId").textValue());
            assertEquals(2L, start.path("generation").longValue());
            assertEquals(fixture.snapshot.toString(), start.path("snapshot").toString());
            assertEquals(fixture.state.get().get("snapshotHash"), start.path("snapshotHash").textValue());
            assertTrue(start.path("nonce").textValue().matches("[0-9a-f]{64}"));
            JsonNode file = start.path("file");
            assertEquals(names("assetId", "sizeBytes", "sha256", "storageIdentity", "root"), names(file));
            assertEquals(ASSET, file.path("assetId").textValue());
            assertEquals(size, file.path("sizeBytes").longValue());
            assertEquals(SHA256, file.path("sha256").textValue());
            assertEquals(STORAGE, file.path("storageIdentity").textValue());
            assertEquals(ROOT, file.path("root").textValue());
            assertEquals(1, start.path("connections").size());
            JsonNode connection = start.path("connections").get(0);
            assertEquals(names("id", "url", "username", "password"), names(connection));
            assertEquals(2L, connection.path("id").longValue());
            assertEquals("synthetic-target-user", connection.path("username").textValue());
            assertEquals(PASSWORD, connection.path("password").textValue());
            assertFalse(start.path("snapshot").toString().contains(ROOT));
            assertFalse(start.path("snapshot").toString().contains(PASSWORD));
            assertFalse(start.toString().contains(TOKEN));
            verify(fixture.files).bootstrap(ASSET, size, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
            verify(fixture.sources).selectById(2L);
            verifyNoMoreInteractions(fixture.sources);
            verify(fixture.store, times(2)).checkExecutionLease(RUN, 2L, start.path("snapshotHash").textValue());
            verify(fixture.store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRIM", "LOWER", "UPPER", "MAP"})
    void fileChainStartDispatchesExactCapabilityAndSealsOnlyTheSink(String action) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileChain(action);
            fixture.launch();
            fixture.await("SUCCEEDED");
            ObjectNode start = fixture.child.get().start;
            assertEquals("MAP".equals(action) ? "file-chain-v1" : "file-chain-v2",
                    start.at("/snapshot/capabilityVersion").textValue());
            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "file"), names(start));
            assertTrue(EtlChainPlanner.same(fixture.snapshot, start.path("snapshot")));
            assertEquals(1, start.path("connections").size());
            assertEquals(2L, start.at("/connections/0/id").longValue());
            assertEquals(ROOT, start.at("/file/root").textValue());
            assertFalse(start.path("snapshot").toString().contains(ROOT));
            assertFalse(start.path("snapshot").toString().contains(PASSWORD));
            assertFalse(start.toString().contains(TOKEN));
            verify(fixture.files).bootstrap(ASSET, 16L, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
            verify(fixture.sources).selectById(2L);
            verifyNoMoreInteractions(fixture.sources);
            verify(fixture.cipher).decrypt("synthetic-encrypted-2");
            verifyNoMoreInteractions(fixture.cipher);
            verify(fixture.store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"WARN", "DROP"})
    void qualityFileChainStartUsesTheBoundFileRouteAndExactPolicy(String action) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileChain("MAP");
            ObjectNode definition = (ObjectNode) fixture.snapshot.get("definition");
            ObjectNode config = ((ObjectNode) definition.at("/nodes/1")).put("kind", "ASSERT").putObject("config");
            config.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id");
            config.putObject("quality").put("action", action).put("maxFailures", 0).put("maxFailureRatioBps", 0);
            ObjectNode derived = EtlChainPlanner.compile(EtlChainContract.validate(definition));
            fixture.plan().set("steps", derived.get("steps"));
            fixture.plan().set("outputFields", derived.get("outputFields"));
            fixture.plan().set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
            fixture.snapshot.put("capabilityVersion", EtlChainPlanner.capability(definition));
            EtlChainPlanner.validateSnapshot(fixture.snapshot);
            fixture.launch();
            fixture.await("SUCCEEDED");
            ObjectNode start = fixture.child.get().start;
            assertEquals("file-chain-v4-quality-v1", start.at("/snapshot/capabilityVersion").asText());
            assertEquals(config.get("quality"), start.at("/snapshot/plan/steps/0/config/quality"));
            assertEquals(ROOT, start.at("/file/root").asText());
            assertEquals(1, start.path("connections").size());
            verify(fixture.files).bootstrap(ASSET, 16L, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DOWNGRADE", "EMPTY_V2", "UNKNOWN_CAPABILITY", "ACTION", "SCHEMA", "BUDGET"})
    void rehashedFileChainTamperingFailsBeforeBootstrapCredentialsOrWorker(String mutation) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileChain("EMPTY_V2".equals(mutation) ? "MAP" : "TRIM");
            switch (mutation) {
                case "DOWNGRADE": fixture.snapshot.put("capabilityVersion", "file-chain-v1"); break;
                case "EMPTY_V2": fixture.snapshot.put("capabilityVersion", "file-chain-v2"); break;
                case "UNKNOWN_CAPABILITY": fixture.snapshot.put("capabilityVersion", "file-chain-v3"); break;
                case "ACTION": ((ObjectNode) fixture.snapshot.at("/plan/steps/0/config/fields/0")).put("action", "LOWER"); break;
                case "SCHEMA": ((ObjectNode) fixture.snapshot.at("/plan/steps/0/inputFields/0")).put("nullable", true); break;
                case "BUDGET": ((ObjectNode) fixture.snapshot.at("/plan/budgets")).put("maxRows", 1); break;
                default: fail(mutation);
            }
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            fixture.assertNoWriteFailure();
            verifyNoInteractions(fixture.files);
        }
    }

    @Test
    void stringChainDisconnectAfterMayWriteRetainsUnknownOutcome() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileChain("TRIM");
            fixture.disconnectAfterMayWrite = true;
            fixture.launch();
            fixture.await("COMMIT_OUTCOME_UNKNOWN");
            fixture.assertWorkerExitAfterMayWrite();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileDagStartBindsEverySortedInputAndSealsOnlyTheSink(boolean strings) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileDag(strings);
            fixture.launch();
            fixture.await("SUCCEEDED");
            ObjectNode start = fixture.child.get().start;
            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections", "files"), names(start));
            assertTrue(EtlChainPlanner.same(fixture.snapshot, start.path("snapshot")));
            assertEquals(2, start.path("files").size());
            for (int i = 0; i < 2; i++) {
                JsonNode input = start.path("files").get(i);
                assertEquals(names("nodeId", "file"), names(input));
                assertEquals(i == 0 ? "read_a" : "read_b", input.path("nodeId").textValue());
                JsonNode file = input.path("file");
                assertEquals(names("assetId", "sizeBytes", "sha256", "storageIdentity", "root"), names(file));
                assertEquals(i == 0 ? ASSET : SECOND_ASSET, file.path("assetId").textValue());
                assertEquals(i == 0 ? 16L : 32L, file.path("sizeBytes").longValue());
                assertEquals(i == 0 ? ROOT : ROOT + "-second", file.path("root").textValue());
                assertEquals(SHA256, file.path("sha256").textValue());
                assertEquals(STORAGE, file.path("storageIdentity").textValue());
            }
            assertEquals(1, start.path("connections").size());
            assertEquals(2L, start.path("connections").get(0).path("id").longValue());
            assertFalse(start.path("snapshot").toString().contains(ROOT));
            assertFalse(start.path("snapshot").toString().contains(PASSWORD));
            verify(fixture.files).bootstrap(ASSET, 16L, SHA256, STORAGE);
            verify(fixture.files).bootstrap(SECOND_ASSET, 32L, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
            verify(fixture.sources).selectById(2L);
            verifyNoMoreInteractions(fixture.sources);
            verify(fixture.cipher).decrypt("synthetic-encrypted-2");
            verifyNoMoreInteractions(fixture.cipher);
            verify(fixture.store).transitionRun(RUN, 2L, "COMMITTING", "SUCCEEDED", EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ETL_FILE_CHANGED", "ETL_FILE_NOT_FOUND"})
    void secondDagInputBootstrapFailureCannotStartWorkerOrHydrateCredentials(String code) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileDag();
            when(fixture.files.bootstrap(SECOND_ASSET, 32L, SHA256, STORAGE)).thenThrow(new EtlFlowException(code, 409));
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            fixture.assertNoWriteFailure();
            verify(fixture.files).bootstrap(ASSET, 16L, SHA256, STORAGE);
            verify(fixture.files).bootstrap(SECOND_ASSET, 32L, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOURCE_ID", "SOURCE_FORMAT", "BUDGET", "TARGET", "CONNECTION"})
    void rehashedDagTamperingFailsBeforeFileBootstrapOrCredentials(String mutation) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.useFileDag();
            switch (mutation) {
                case "SOURCE_ID": ((ObjectNode) fixture.plan().path("sources").get(1)).put("nodeId", "read_a"); break;
                case "SOURCE_FORMAT": ((ObjectNode) fixture.plan().path("sources").get(1)).put("format", "NDJSON"); break;
                case "BUDGET": ((ObjectNode) fixture.plan().path("budgets")).put("maxRows", 9999); break;
                case "TARGET": fixture.snapshot.withArray("targetKeys").set(0, fixture.json.getNodeFactory().textNode(STORAGE)); break;
                case "CONNECTION": ((ObjectNode) fixture.snapshot.path("connections").get(0)).put("id", 1L); break;
                default: fail("UNKNOWN_MUTATION");
            }
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            fixture.assertNoWriteFailure();
            verifyNoInteractions(fixture.files);
        }
    }

    @Test
    void jdbcStartKeepsItsFrameAndDoesNotBootstrapFiles() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.snapshot.put("capabilityVersion", "jdbc-batch-v1");
            fixture.plan().putObject("source").put("nodeId", "source").put("connectionId", 1L);
            fixture.snapshot.withArray("connections").insert(0, fixture.reference(fixture.jdbcSource));
            ObjectNode node = (ObjectNode) fixture.snapshot.path("definition").path("nodes").get(0);
            node.put("kind", "JDBC_SOURCE");
            node.putObject("config").put("dataSourceId", 1L).put("schema", "").put("table", "synthetic_source");
            fixture.launch();
            fixture.await("SUCCEEDED");
            ObjectNode start = fixture.child.get().start;
            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "connections"), names(start));
            assertFalse(start.has("file"));
            assertEquals(2, start.path("connections").size());
            assertEquals(1L, start.path("connections").get(0).path("id").longValue());
            assertEquals(2L, start.path("connections").get(1).path("id").longValue());
            assertEquals(fixture.snapshot.toString(), start.path("snapshot").toString());
            verifyNoInteractions(fixture.files);
        }
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("malformedBindings")
    void rejectsMalformedFrozenFileBindingBeforeBootstrapOrWorker(String field, String value) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if ("$source".equals(field)) fixture.plan().set("source", fixture.json.readTree(value));
            else if (value == null) fixture.source().remove(field);
            else fixture.source().set(field, fixture.json.readTree(value));
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            verifyNoInteractions(fixture.files);
            fixture.assertNoWriteFailure();
        }
    }

    static Stream<Arguments> malformedBindings() {
        return Stream.of(
                Arguments.of("$source", "null"), Arguments.of("$source", "[]"),
                Arguments.of("assetId", null), Arguments.of("assetId", "null"),
                Arguments.of("assetId", "123"), Arguments.of("assetId", "\"../synthetic\""),
                Arguments.of("assetId", "\"947d581f-fce2-4471-b267-df4cfc759725\""),
                Arguments.of("assetId", "\"947D581F-FCE2-8471-B267-DF4CFC759725\""),
                Arguments.of("sizeBytes", null), Arguments.of("sizeBytes", "null"),
                Arguments.of("sizeBytes", "\"16\""), Arguments.of("sizeBytes", "16.0"),
                Arguments.of("sizeBytes", "0"), Arguments.of("sizeBytes", "-1"),
                Arguments.of("sizeBytes", "67108865"), Arguments.of("sizeBytes", "9223372036854775808"),
                Arguments.of("sizeBytes", "true"), Arguments.of("sha256", null),
                Arguments.of("sha256", "null"), Arguments.of("sha256", "17"),
                Arguments.of("sha256", "\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\""),
                Arguments.of("sha256", "\"short\""), Arguments.of("storageIdentity", null),
                Arguments.of("storageIdentity", "null"), Arguments.of("storageIdentity", "{}"),
                Arguments.of("storageIdentity", "\"\""),
                Arguments.of("storageIdentity", "\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\""),
                Arguments.of("nodeId", null), Arguments.of("format", null), Arguments.of("fields", null),
                Arguments.of("root", "\"/untrusted-root\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"future-jdbc-v9\"", "\"\"", "\"FILE-JDBC-V1\"", "null", "1", "{}", "[]"})
    void rejectsUnknownOrNonTextualCapabilityBeforeBootstrapOrWorker(String capability) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.snapshot.set("capabilityVersion", fixture.json.readTree(capability));
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            verifyNoInteractions(fixture.files);
            fixture.assertNoWriteFailure();
        }
    }

    @Test
    void rejectsMissingCapabilityBeforeBootstrapOrWorker() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.snapshot.remove("capabilityVersion");
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            verifyNoInteractions(fixture.files);
            fixture.assertNoWriteFailure();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"extra", "wrong", "text", "missing"})
    void rejectsExtraOrWrongFileConnectionsBeforeBootstrapOrWorker(String mismatch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            ArrayNode references = fixture.snapshot.withArray("connections");
            if ("extra".equals(mismatch)) references.add(fixture.reference(fixture.jdbcSource));
            else if ("wrong".equals(mismatch)) references.set(0, fixture.reference(fixture.jdbcSource));
            else if ("text".equals(mismatch)) ((ObjectNode) references.get(0)).put("id", "2");
            else fixture.plan().with("sink").remove("connectionId");
            fixture.launch();
            fixture.await("FAILED");
            fixture.assertNoWorkerOrCredentials();
            verifyNoInteractions(fixture.files);
            fixture.assertNoWriteFailure();
        }
    }

    @ParameterizedTest
    @CsvSource({"ETL_FILE_CHANGED,409", "ETL_FILE_NOT_FOUND,404", "ETL_FILE_ROOT_NOT_CONFIGURED,503", "ETL_FILE_ROOT_UNSAFE,503", "ETL_FILE_STORAGE_UNAVAILABLE,503"})
    void bootstrapFailureIsNoWriteAndDoesNotStartWorker(String code, int status) throws Exception {
        try (Fixture fixture = new Fixture()) {
            when(fixture.files.bootstrap(ASSET, 16L, SHA256, STORAGE)).thenThrow(new EtlFlowException(code, status));
            fixture.launch();
            fixture.await("FAILED");
            verify(fixture.files).bootstrap(ASSET, 16L, SHA256, STORAGE);
            verifyNoMoreInteractions(fixture.files);
            fixture.assertNoWorkerOrCredentials();
            fixture.assertNoWriteFailure();
            fixture.service.createRun(7L, FLOW, VERSION, "same-run");
            verify(fixture.files, times(1)).bootstrap(ASSET, 16L, SHA256, STORAGE);
        }
    }

    @Test
    void bootstrapFailureWithChangedExecutionLeaseRetainsReservations() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch inspected = new CountDownLatch(1);
            when(fixture.files.bootstrap(ASSET, 16L, SHA256, STORAGE)).thenAnswer(invocation -> {
                Map<String, Object> replaced = new HashMap<>(fixture.state.get());
                replaced.put("executionGeneration", 3L);
                fixture.state.set(replaced);
                inspected.countDown();
                throw new EtlFlowException("ETL_FILE_CHANGED", 409);
            });
            fixture.launch();
            assertTrue(inspected.await(5, TimeUnit.SECONDS));
            fixture.service.close();
            assertEquals("STARTING", fixture.state.get().get("status"));
            fixture.assertNoWorkerOrCredentials();
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED));
            verify(fixture.store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED));
        }
    }

    @Test
    void workerDisconnectAfterWritePermissionRemainsUnknown() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.disconnectAfterMayWrite = true;
            fixture.launch();
            fixture.await("COMMIT_OUTCOME_UNKNOWN");
            fixture.assertWorkerExitAfterMayWrite();
        }
    }

    @Test
    void concurrentIdempotentSubmissionsBootstrapAndStartWorkerOnce() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch bootstrapping = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(fixture.files.bootstrap(ASSET, 16L, SHA256, STORAGE)).thenAnswer(invocation -> {
                bootstrapping.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return binding(16L);
            });
            fixture.freeze();
            fixture.service.recoverUnfinishedRuns();
            ExecutorService callers = Executors.newFixedThreadPool(4);
            CountDownLatch submit = new CountDownLatch(1);
            try {
                List<Future<Map<String, Object>>> accepted = new ArrayList<>();
                for (int i = 0; i < 8; i++) accepted.add(callers.submit(() -> {
                    assertTrue(submit.await(5, TimeUnit.SECONDS));
                    return fixture.service.createRun(7L, FLOW, VERSION, "same-run");
                }));
                submit.countDown();
                assertTrue(bootstrapping.await(5, TimeUnit.SECONDS));
                for (Future<Map<String, Object>> result : accepted) assertEquals(RUN, result.get(5, TimeUnit.SECONDS).get("id"));
                verify(fixture.files, times(1)).bootstrap(ASSET, 16L, SHA256, STORAGE);
                verify(fixture.service, never()).startWorker(any(String[].class));
                release.countDown();
                fixture.await("SUCCEEDED");
                fixture.service.createRun(7L, FLOW, VERSION, "same-run");
                verify(fixture.files, times(1)).bootstrap(ASSET, 16L, SHA256, STORAGE);
                verify(fixture.service, times(1)).startWorker(any(String[].class));
                verify(fixture.store, times(1)).transitionRun(RUN, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
            } finally {
                release.countDown();
                callers.shutdownNow();
            }
        }
    }

    @Test
    void cancellationDuringBootstrapCannotObtainWritePermission() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch bootstrapping = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(fixture.files.bootstrap(ASSET, 16L, SHA256, STORAGE)).thenAnswer(invocation -> {
                bootstrapping.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return binding(16L);
            });
            try {
                fixture.launch();
                assertTrue(bootstrapping.await(5, TimeUnit.SECONDS));
                assertEquals("CANCEL_REQUESTED", fixture.service.cancel(RUN).get("status"));
                release.countDown();
                fixture.await("CANCELLED");
                assertEquals("CANCELLED", fixture.child.get().acknowledgements.get(0).path("decision").textValue());
                verify(fixture.store, never()).checkExecutionLease(anyString(), anyLong(), anyString());
                verify(fixture.store).transitionRun(RUN, 2L, "CANCEL_REQUESTED", "CANCELLED",
                        EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void bootstrapFailureDoesNotLeakPathTokenOrPassword() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(EtlRunService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture()) {
            when(fixture.files.bootstrap(ASSET, 16L, SHA256, STORAGE))
                    .thenThrow(new IllegalStateException(ROOT + " " + TOKEN + " " + PASSWORD));
            fixture.launch();
            fixture.await("FAILED");
            fixture.service.close();
            String messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
            assertTrue(messages.contains("ETL_WORKER_EXECUTION_STOPPED"));
            assertFalse(messages.contains(ROOT));
            assertFalse(messages.contains(TOKEN));
            assertFalse(messages.contains(PASSWORD));
            assertTrue(appender.list.stream().allMatch(event -> event.getThrowableProxy() == null));
            assertFalse(fixture.state.get().toString().contains(ROOT));
            assertFalse(fixture.snapshot.toString().contains(ROOT));
            fixture.assertNoWorkerOrCredentials();
            fixture.assertNoWriteFailure();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static Map<String, Object> binding(long size) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("assetId", ASSET);
        result.put("sizeBytes", size);
        result.put("sha256", SHA256);
        result.put("storageIdentity", STORAGE);
        result.put("root", ROOT);
        return result;
    }

    private static Set<String> names(String... values) { return new HashSet<>(Arrays.asList(values)); }
    private static Set<String> names(JsonNode node) {
        Set<String> result = new HashSet<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    private final class Fixture implements AutoCloseable {
        final EtlFlowStore store = mock(EtlFlowStore.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = TestExecutionGate.ready();
        final ObjectMapper json = new ObjectMapper();
        final DataSource sink = connection(2L, "synthetic_target");
        final DataSource jdbcSource = connection(1L, "synthetic_source");
        final ObjectNode snapshot = json.createObjectNode();
        final Map<String, Object> version = new HashMap<>();
        final AtomicReference<Map<String, Object>> state = new AtomicReference<>();
        final AtomicReference<ScriptedProcess> child = new AtomicReference<>();
        final CountDownLatch terminal = new CountDownLatch(1);
        final EtlRunService service;
        volatile boolean disconnectAfterMayWrite;

        Fixture() throws Exception {
            Path java = Paths.get(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            Path jar = Files.createTempFile(directory, "worker-", ".jar");
            assertTrue(Files.isExecutable(java));
            service = spy(new EtlRunService(store, files, new EtlHttpPolicy(""), admission, sources, cipher, gate, json,
                    java.toString(), jar.toString()));
            when(admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
            when(store.listUnfinishedRuns(100)).thenReturn(Collections.emptyList());
            when(store.getRun(RUN)).thenAnswer(invocation -> new HashMap<>(state.get()));
            when(store.getVersion(FLOW, VERSION)).thenAnswer(invocation -> new HashMap<>(version));
            when(store.createRun(eq(7L), eq(FLOW), eq(VERSION), anyString(), nullable(EtlFlowStore.ResolvedParameters.class), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(5)).run();
                return new HashMap<>(state.get());
            });
            Answer<Map<String, Object>> transition = invocation -> {
                synchronized (state) {
                    Map<String, Object> current = state.get();
                    if (!current.get("status").equals(invocation.getArgument(2))
                            || ((Number) current.get("executionGeneration")).longValue() != (Long) invocation.getArgument(1)
                            || (invocation.getArguments().length == 7 && !current.get("snapshotHash").equals(invocation.getArgument(5)))) {
                        throw new EtlFlowException("ETL_STATE_CONFLICT", 409);
                    }
                    Map<String, Object> next = new HashMap<>(current);
                    String status = invocation.getArgument(3);
                    next.put("status", status);
                    if ("STARTING".equals(status)) next.put("executionGeneration", 2L);
                    state.set(next);
                    if (names("SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN").contains(status)) terminal.countDown();
                    return new HashMap<>(next);
                }
            };
            when(store.transitionRun(eq(RUN), anyLong(), anyString(), anyString(), any())).thenAnswer(transition);
            when(store.transitionRun(eq(RUN), anyLong(), anyString(), anyString(), any(), anyString(),
                    any(EtlRunSession.SupervisorStop.class))).thenAnswer(transition);
            when(sources.selectById(2L)).thenReturn(sink);
            when(sources.selectById(1L)).thenReturn(jdbcSource);
            when(cipher.decrypt("synthetic-encrypted-2")).thenReturn(PASSWORD);
            when(cipher.decrypt("synthetic-encrypted-1")).thenReturn("synthetic-source-password");
            when(files.bootstrap(ASSET, 16L, SHA256, STORAGE)).thenReturn(binding(16L));
            doAnswer(invocation -> {
                ScriptedProcess process = new ScriptedProcess(disconnectAfterMayWrite);
                if (!child.compareAndSet(null, process)) {
                    process.destroyForcibly();
                    throw new IOException("duplicate synthetic worker");
                }
                return process;
            }).when(service).startWorker(any(String[].class));
            snapshot.put("protocolVersion", 1).put("capabilityVersion", "file-jdbc-v1");
            ObjectNode plan = snapshot.putObject("plan");
            ObjectNode source = plan.putObject("source").put("nodeId", "source").put("assetId", ASSET)
                    .put("sizeBytes", 16L).put("sha256", SHA256).put("storageIdentity", STORAGE).put("format", "CSV");
            source.putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
            plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2L).put("tableIdentity", "synthetic-target-identity");
            plan.putArray("mappings").addObject().put("source", "id").put("target", "id");
            plan.putObject("budgets").put("batchSize", 200).put("maxRows", 10000).put("timeoutSeconds", 30)
                    .put("maxValueBytes", 65536).put("writeMode", "INSERT");
            ObjectNode definition = snapshot.putObject("definition").put("protocolVersion", 1);
            ArrayNode nodes = definition.putArray("nodes");
            ObjectNode config = nodes.addObject().put("id", "source").put("kind", "FILE_SOURCE").putObject("config");
            config.put("assetId", ASSET).put("format", "CSV");
            config.set("fields", source.path("fields").deepCopy());
            nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").set("mappings", plan.path("mappings").deepCopy());
            nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                    .put("dataSourceId", 2L).put("schema", "").put("table", "synthetic_target");
            ArrayNode edges = definition.putArray("edges");
            edges.addObject().put("id", "source-map").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
            edges.addObject().put("id", "map-sink").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
            snapshot.putArray("connections").add(reference(sink));
            snapshot.putArray("targetKeys").add("synthetic-target-identity");
        }

        void useFileChain(String action) {
            ObjectNode definition = (ObjectNode) snapshot.get("definition");
            definition.put("protocolVersion", 2);
            ((ArrayNode) definition.at("/nodes/0/config/fields")).addObject().put("name", "label")
                    .put("type", "STRING").put("nullable", true).put("maxLength", 50);
            if (!"MAP".equals(action)) {
                ObjectNode step = (ObjectNode) definition.at("/nodes/1");
                step.put("kind", "STRING").putObject("config").putArray("fields")
                        .addObject().put("name", "label").put("action", action);
            }
            ((ObjectNode) definition.at("/nodes/2/config")).setAll((ObjectNode) plan().get("budgets"));
            source().set("fields", definition.at("/nodes/0/config/fields").deepCopy());
            ((ObjectNode) plan().get("sink")).put("configurationHash", EtlJdbcCompiler.configurationHash(sink))
                    .put("dialect", "MYSQL").put("catalog", "synthetic_target").put("schema", "")
                    .put("table", "synthetic_target").put("tableIdentity", SHA256);
            ObjectNode derived = EtlChainPlanner.compile(definition);
            plan().set("steps", derived.get("steps"));
            plan().set("outputFields", derived.get("outputFields"));
            plan().set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
            plan().set("budgets", definition.at("/nodes/2/config").deepCopy());
            snapshot.put("protocolVersion", 2).put("capabilityVersion", "MAP".equals(action) ? "file-chain-v1" : "file-chain-v2");
            snapshot.putArray("targetKeys").add(SHA256);
        }

        void useFileDag() { useFileDag(false); }

        void useFileDag(boolean strings) {
            ObjectNode first = source().deepCopy().put("nodeId", "read_a");
            ObjectNode second = first.deepCopy().put("nodeId", "read_b").put("assetId", SECOND_ASSET).put("sizeBytes", 32L);
            if (strings) for (ObjectNode input : Arrays.asList(first, second)) {
                ((ArrayNode) input.get("fields")).addObject().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 50);
            }
            ObjectNode definition = json.createObjectNode().put("protocolVersion", 2);
            ArrayNode nodes = definition.putArray("nodes");
            for (ObjectNode input : Arrays.asList(second, first)) {
                ObjectNode config = nodes.addObject().put("id", input.path("nodeId").textValue()).put("kind", "FILE_SOURCE").putObject("config");
                config.put("assetId", input.path("assetId").textValue()).put("format", "CSV");
                config.set("fields", input.path("fields").deepCopy());
            }
            nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
            ObjectNode sinkConfig = nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config");
            sinkConfig.setAll((ObjectNode) plan().get("budgets"));
            sinkConfig.put("dataSourceId", 2L).put("schema", "").put("table", "synthetic_target");
            ArrayNode edges = definition.putArray("edges");
            edges.addObject().put("id", "b").put("source", "read_b").put("sourcePort", "out").put("target", "merge").put("targetPort", "in1");
            edges.addObject().put("id", "a").put("source", "read_a").put("sourcePort", "out").put("target", "merge").put("targetPort", "in0");
            edges.addObject().put("id", "write").put("source", strings ? "normalize" : "merge").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
            if (strings) {
                nodes.addObject().put("id", "normalize").put("kind", "STRING").putObject("config")
                        .putArray("fields").addObject().put("name", "label").put("action", "TRIM");
                edges.addObject().put("id", "normalize").put("source", "merge").put("sourcePort", "out").put("target", "normalize").put("targetPort", "in");
            }
            definition = EtlDagContract.validate(definition);
            ObjectNode derived = EtlDagPlanner.compile(definition);
            ObjectNode plan = json.createObjectNode();
            plan.putArray("sources").add(first).add(second);
            ObjectNode target = plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2L)
                    .put("configurationHash", EtlJdbcCompiler.configurationHash(sink)).put("dialect", "MYSQL")
                    .put("catalog", "synthetic_target").put("schema", "").put("table", "synthetic_target")
                    .put("tableIdentity", SHA256).put("serverIdentity", STORAGE).put("driverName", "MySQL Connector/J")
                    .put("driverVersion", "8.0.33").put("serverMajorVersion", 8);
            target.putArray("columns"); target.putArray("primaryKeys");
            plan.set("steps", derived.get("steps"));
            plan.set("outputFields", derived.get("outputFields"));
            plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
            plan.set("budgets", sinkConfig.deepCopy());
            snapshot.put("protocolVersion", 2).put("capabilityVersion", EtlDagPlanner.capability(definition));
            snapshot.set("definition", definition);
            snapshot.set("plan", plan);
            snapshot.putArray("targetKeys").add(SHA256);
            EtlDagPlanner.validateSnapshot(snapshot);
            Map<String, Object> binding = binding(32L);
            binding.put("assetId", SECOND_ASSET);
            binding.put("root", ROOT + "-second");
            when(files.bootstrap(SECOND_ASSET, 32L, SHA256, STORAGE)).thenReturn(binding);
        }

        ObjectNode plan() { return (ObjectNode) snapshot.get("plan"); }
        ObjectNode source() { return (ObjectNode) plan().get("source"); }
        ObjectNode reference(DataSource source) {
            return json.createObjectNode().put("id", source.getId()).put("configurationHash", EtlJdbcCompiler.configurationHash(source))
                    .put("credentialRef", "datasource:" + source.getId());
        }
        void freeze() {
            String hash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString());
            Map<String, Object> run = new HashMap<>();
            run.put("id", RUN);
            run.put("flowId", FLOW);
            run.put("versionId", VERSION);
            run.put("snapshotHash", hash);
            run.put("status", "QUEUED");
            run.put("executionGeneration", 1L);
            state.set(run);
            version.put("snapshot", snapshot);
            version.put("snapshotHash", hash);
        }
        void launch() {
            freeze();
            service.recoverUnfinishedRuns();
            service.createRun(7L, FLOW, VERSION, "same-run");
        }
        void await(String status) throws Exception {
            assertTrue(terminal.await(5, TimeUnit.SECONDS));
            if (child.get() != null) child.get().awaitScript();
            assertEquals(status, state.get().get("status"));
        }
        void assertWorkerExitAfterMayWrite() {
            assertEquals(1, child.get().acknowledgements.size());
            assertEquals("ACKNOWLEDGED", child.get().acknowledgements.get(0).path("decision").textValue());
            verify(store).transitionRun(RUN, 2L, "RUNNING", "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE,
                    (String) version.get("snapshotHash"), EtlRunSession.SupervisorStop.WORKER_EXITED);
            verify(store, times(1)).transitionRun(eq(RUN), anyLong(), anyString(), anyString(), any(), any(), any());
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), eq("FAILED"), any(), any(), any());
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), eq("FAILED"), any());
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), eq("COMMIT_OUTCOME_UNKNOWN"), any());
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED));
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), anyString(),
                    eq(EtlFlowStore.OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED));
        }
        void assertNoWorkerOrCredentials() throws Exception {
            verify(service, never()).startWorker(any(String[].class));
            verifyNoInteractions(sources, cipher);
            verify(store, never()).checkExecutionLease(anyString(), anyLong(), anyString());
        }
        void assertNoWriteFailure() {
            verify(store).transitionRun(RUN, 2L, "STARTING", "FAILED", EtlFlowStore.OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
            verify(store, never()).transitionRun(eq(RUN), anyLong(), anyString(), eq("COMMIT_OUTCOME_UNKNOWN"), any());
        }
        @Override public void close() {
            service.close();
            if (child.get() != null) child.get().destroyForcibly();
        }
    }

    private static DataSource connection(long id, String database) {
        DataSource source = new DataSource();
        source.setId(id);
        source.setDbType("MYSQL");
        source.setHost("127.0.0.1");
        source.setPort(3306);
        source.setDbName(database);
        source.setUsername("synthetic-target-user");
        source.setPassword("synthetic-encrypted-" + id);
        return source;
    }

    private static final class ScriptedProcess extends Process {
        private final ObjectMapper json = new ObjectMapper();
        private final PipedInputStream events = new PipedInputStream();
        private final PipedOutputStream eventWriter = new PipedOutputStream(events);
        private final PipedInputStream commands = new PipedInputStream();
        private final PipedOutputStream commandWriter = new PipedOutputStream(commands);
        private final CountDownLatch dead = new CountDownLatch(1);
        private final AtomicBoolean destroyed = new AtomicBoolean();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread script;
        final List<ObjectNode> acknowledgements = new ArrayList<>();
        volatile ObjectNode start;
        private long sequence;

        ScriptedProcess(boolean disconnectAfterMayWrite) throws IOException {
            script = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(commands, StandardCharsets.UTF_8))) {
                    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                    generator.initialize(2048);
                    KeyPair key = generator.generateKeyPair();
                    send(json.createObjectNode().put("protocolVersion", 1).put("type", "HELLO")
                            .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                            .put("publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded())));
                    ObjectNode wire = read(reader);
                    assertFalse(wire.has("connections"));
                    assertTrue(wire.has("sealedConnections"));
                    assertFalse(wire.toString().contains(PASSWORD));
                    assertFalse(wire.toString().contains("synthetic-source-password"));
                    assertFalse(wire.toString().contains("synthetic-target-user"));
                    assertFalse(wire.toString().contains("jdbc:mysql:"));
                    start = openStart(wire, key.getPrivate());
                    assertEquals("START", start.path("type").textValue());
                    send(event("MAY_WRITE"));
                    ObjectNode permit = ack(reader);
                    if ("ACKNOWLEDGED".equals(permit.path("decision").textValue())) {
                        if (disconnectAfterMayWrite) return;
                        send(event("BEFORE_COMMIT"));
                        assertEquals("ACKNOWLEDGED", ack(reader).path("decision").textValue());
                        send(event("AFTER_COMMIT"));
                        assertEquals("ACKNOWLEDGED", ack(reader).path("decision").textValue());
                        send(result("SUCCEEDED", "NONE", "COMMITTED"));
                    } else {
                        send(result("FAILED", "CANCELLED", "NOT_STARTED"));
                    }
                    assertEquals("ACKNOWLEDGED", ack(reader).path("decision").textValue());
                } catch (Throwable unsafe) {
                    if (!destroyed.get()) failure.set(unsafe);
                } finally {
                    close(eventWriter);
                    dead.countDown();
                }
            }, "synthetic-etl-worker");
            script.setDaemon(true);
            script.start();
        }

        private ObjectNode openStart(ObjectNode wire, PrivateKey key) throws Exception {
            Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
            wrapping.init(Cipher.DECRYPT_MODE, key,
                    new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            byte[] contentKey = wrapping.doFinal(Base64.getDecoder().decode(wire.path("sealedConnections").path("wrappedKey").textValue()));
            byte[] clear = null;
            try {
                Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
                content.init(Cipher.DECRYPT_MODE, new SecretKeySpec(contentKey, "AES"),
                        new GCMParameterSpec(128, Base64.getDecoder().decode(wire.path("sealedConnections").path("iv").textValue())));
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream output = new DataOutputStream(bytes)) {
                    for (String name : new String[]{"runId", "generation", "snapshotHash", "nonce"}) {
                        byte[] field = wire.path(name).asText().getBytes(StandardCharsets.UTF_8);
                        output.writeInt(field.length);
                        output.write(field);
                    }
                }
                content.updateAAD(bytes.toByteArray());
                clear = content.doFinal(Base64.getDecoder().decode(wire.path("sealedConnections").path("ciphertext").textValue()));
                ObjectNode payload = (ObjectNode) json.readTree(clear);
                assertEquals(names("connections"), names(payload));
                ObjectNode frame = wire.deepCopy();
                frame.remove("sealedConnections");
                frame.set("connections", payload.get("connections"));
                return frame;
            } finally {
                Arrays.fill(contentKey, (byte) 0);
                if (clear != null) Arrays.fill(clear, (byte) 0);
            }
        }

        private ObjectNode event(String type) {
            return json.createObjectNode().put("protocolVersion", 1).put("type", type)
                    .put("runId", start.path("runId").textValue()).put("generation", start.path("generation").longValue())
                    .put("snapshotHash", start.path("snapshotHash").textValue()).put("nonce", start.path("nonce").textValue())
                    .put("seq", ++sequence);
        }
        private ObjectNode result(String status, String code, String target) {
            return event("RESULT").put("status", status).put("code", code).put("targetState", target)
                    .put("readRows", 0).put("batchedRows", 0).put("valueBytes", 0).put("elapsedMillis", 1);
        }
        private void send(ObjectNode frame) throws IOException { EtlWorkerProtocol.write(frame, EtlWorkerProtocol.FRAME_BYTES, eventWriter); }
        private ObjectNode read(BufferedReader reader) throws IOException {
            String line = reader.readLine();
            if (line == null) throw new IOException("synthetic control stream closed");
            return (ObjectNode) json.readTree(line);
        }
        private ObjectNode ack(BufferedReader reader) throws IOException {
            ObjectNode ack = read(reader);
            assertEquals("ACK", ack.path("type").textValue());
            assertEquals(1, ack.path("protocolVersion").intValue());
            assertEquals(start.path("runId"), ack.path("runId"));
            assertEquals(start.path("generation"), ack.path("generation"));
            assertEquals(start.path("snapshotHash"), ack.path("snapshotHash"));
            assertEquals(start.path("nonce"), ack.path("nonce"));
            assertEquals(sequence, ack.path("seq").longValue());
            acknowledgements.add(ack);
            return ack;
        }
        void awaitScript() throws Exception {
            assertTrue(dead.await(5, TimeUnit.SECONDS));
            assertNull(failure.get(), "synthetic worker must finish its control exchange");
        }
        @Override public OutputStream getOutputStream() { return commandWriter; }
        @Override public InputStream getInputStream() { return events; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() throws InterruptedException { dead.await(); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return dead.await(timeout, unit); }
        @Override public int exitValue() { if (isAlive()) throw new IllegalThreadStateException(); return 0; }
        @Override public boolean isAlive() { return dead.getCount() != 0; }
        @Override public void destroy() { destroyForcibly(); }
        @Override public Process destroyForcibly() {
            if (destroyed.compareAndSet(false, true)) {
                close(commandWriter);
                close(eventWriter);
                close(commands);
                close(events);
                script.interrupt();
            }
            return this;
        }
        private static void close(java.io.Closeable stream) { try { stream.close(); } catch (IOException ignored) { } }
    }
}
