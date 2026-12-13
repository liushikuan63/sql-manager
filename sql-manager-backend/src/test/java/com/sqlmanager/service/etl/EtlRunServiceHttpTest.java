package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlRunServiceHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ORIGINS = "https://export.example";
    private static final String TOKEN = "synthetic-private-url-token";
    private static final String REQUEST_URL = "HTTPS://EXPORT.EXAMPLE:443/exports/orders?q=" + TOKEN;
    private static final String CANONICAL_URL = "https://export.example/exports/orders?q=" + TOKEN;
    private static final String CONFIGURATION = "synthetic-private-http-configuration";
    private static final String USERNAME = "synthetic-target-user";
    private static final String ENCRYPTED = "synthetic-encrypted-target-reference";
    private static final String PASSWORD = "synthetic-decrypted-target-password";
    private static final String RUN = "947d581f-fce2-4471-b267-df4cfc759725";
    private static final String NONCE = "1111111111111111111111111111111111111111111111111111111111111111";

    @ParameterizedTest
    @CsvSource({"CSV,1", "JSON_ARRAY,67108864", "NDJSON,4096"})
    void httpStartContainsOnlyTrustedPolicyAndSinkCredentials(String format, long maxBytes) {
        try (Fixture fixture = new Fixture()) {
            fixture.source().put("format", format).put("maxBytes", maxBytes);
            fixture.sourceConfig().put("format", format).put("maxBytes", maxBytes);
            ObjectNode before = fixture.snapshot.deepCopy();

            ObjectNode start = fixture.start();

            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce", "snapshot", "http", "connections"), names(start));
            assertEquals(1, start.path("protocolVersion").intValue());
            assertEquals("START", start.path("type").textValue());
            assertEquals(RUN, start.path("runId").textValue());
            assertEquals(2L, start.path("generation").longValue());
            assertEquals(NONCE, start.path("nonce").textValue());
            assertEquals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(before).toString()), start.path("snapshotHash").textValue());
            assertEquals(before, fixture.snapshot);
            assertEquals(before, start.path("snapshot"));
            JsonNode http = start.path("http");
            assertEquals(names("policyId", "policyHash", "allowedOrigins"), names(http));
            assertEquals("http-public-v1", http.path("policyId").textValue());
            assertEquals(fixture.source().path("policyHash"), http.path("policyHash"));
            assertEquals(JSON.createArrayNode().add("https://export.example/"), http.path("allowedOrigins"));
            assertEquals(CANONICAL_URL, start.at("/snapshot/plan/source/url").textValue());
            assertEquals(format, start.at("/snapshot/plan/source/format").textValue());
            assertEquals(maxBytes, start.at("/snapshot/plan/source/maxBytes").longValue());
            assertFalse(start.has("file"));
            assertFalse(http.toString().contains(TOKEN));
            assertFalse(http.toString().contains("/exports/orders"));
            assertEquals(1, start.path("connections").size());
            JsonNode connection = start.at("/connections/0");
            assertEquals(names("id", "url", "username", "password"), names(connection));
            assertEquals(2L, connection.path("id").longValue());
            assertTrue(connection.path("url").textValue().startsWith("jdbc:postgresql://"));
            assertEquals(USERNAME, connection.path("username").textValue());
            assertEquals(PASSWORD, connection.path("password").textValue());
            assertFalse(connection.toString().contains(TOKEN));
            for (String marker : new String[]{USERNAME, PASSWORD, ENCRYPTED, fixture.sink.getHost()}) {
                assertFalse(start.path("snapshot").toString().contains(marker));
                assertFalse(http.toString().contains(marker));
            }
            ((ObjectNode) start.at("/snapshot/plan/source/fields/0")).put("name", "changed");
            assertEquals("id", fixture.source().at("/fields/0/name").textValue());
            verify(fixture.sources).selectById(2L);
            verifyNoMoreInteractions(fixture.sources);
            verify(fixture.cipher).decrypt(ENCRYPTED);
            verifyNoMoreInteractions(fixture.cipher);
            verifyNoInteractions(fixture.files, fixture.store, fixture.admission, fixture.gate);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "https://replacement.example", "https://export.example,https://additional.example"})
    void policyRevocationOrHashDriftRejectsBeforeSelectingOrDecryptingTheSink(String currentOrigins) {
        try (Fixture fixture = new Fixture(new EtlHttpPolicy(currentOrigins))) {
            assertFailure(fixture, "ETL_HTTP_POLICY_CHANGED", 409);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("changedPolicyBindings")
    void alteredUrlOriginOrFrozenPolicyRejectsBeforeSinkCredentialLookup(String property, String value) {
        try (Fixture fixture = new Fixture()) {
            fixture.source().put(property, value);
            assertFailure(fixture, "ETL_HTTP_POLICY_CHANGED", 409);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    static Stream<Arguments> changedPolicyBindings() {
        return Stream.of(
                Arguments.of("url", "https://other.example/exports/orders?q=" + TOKEN),
                Arguments.of("url", "http://export.example/exports/orders?q=" + TOKEN),
                Arguments.of("url", "https://export.example:8443/exports/orders?q=" + TOKEN),
                Arguments.of("url", "https://export.example/orders?token=" + TOKEN),
                Arguments.of("url", "https://user:" + TOKEN + "@export.example/orders"),
                Arguments.of("url", "https://export.example/orders#" + TOKEN),
                Arguments.of("origin", "https://other.example/"),
                Arguments.of("origin", "https://export.example"),
                Arguments.of("policyId", "http-private-v2"),
                Arguments.of("policyHash", "0000000000000000000000000000000000000000000000000000000000000000"));
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("malformedSources")
    void malformedFrozenSourceRejectsBeforeSelectingOrDecryptingTheSink(String property, String value) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if ("$source".equals(property)) {
                if (value == null) fixture.plan().remove("source");
                else fixture.plan().set("source", JSON.readTree(value));
            } else if (value == null) fixture.source().remove(property);
            else fixture.source().set(property, JSON.readTree(value));
            assertFailure(fixture, "ETL_SNAPSHOT_CORRUPT", 503);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    static Stream<Arguments> malformedSources() {
        return Stream.of(
                Arguments.of("$source", null), Arguments.of("$source", "null"), Arguments.of("$source", "[]"),
                Arguments.of("$source", "{}"), Arguments.of("nodeId", null), Arguments.of("nodeId", "null"),
                Arguments.of("nodeId", "1"), Arguments.of("nodeId", "\"\""), Arguments.of("nodeId", "\"invalid id\""),
                Arguments.of("url", null), Arguments.of("url", "null"), Arguments.of("url", "1"), Arguments.of("url", "\"\""),
                Arguments.of("origin", null), Arguments.of("origin", "null"), Arguments.of("origin", "[]"),
                Arguments.of("policyId", null), Arguments.of("policyId", "null"), Arguments.of("policyId", "{}"),
                Arguments.of("policyHash", null), Arguments.of("policyHash", "null"), Arguments.of("policyHash", "1"),
                Arguments.of("format", null), Arguments.of("format", "null"), Arguments.of("format", "1"), Arguments.of("format", "\"XML\""),
                Arguments.of("maxBytes", null), Arguments.of("maxBytes", "null"), Arguments.of("maxBytes", "\"1\""),
                Arguments.of("maxBytes", "1.0"), Arguments.of("maxBytes", "0"), Arguments.of("maxBytes", "-1"),
                Arguments.of("maxBytes", "67108865"), Arguments.of("maxBytes", "9223372036854775808"), Arguments.of("maxBytes", "true"),
                Arguments.of("fields", null), Arguments.of("fields", "null"), Arguments.of("fields", "{}"),
                Arguments.of("fields", "[]"), Arguments.of("fields", "[null]"), Arguments.of("fields", "[{}]"),
                Arguments.of("fields", "[{\"name\":\"id\",\"type\":\"INT64\",\"nullable\":\"false\"}]"),
                Arguments.of("fields", "[{\"name\":\"id\",\"type\":\"DECIMAL\",\"nullable\":false}]"),
                Arguments.of("fields", "[{\"name\":\"id\",\"type\":\"DOUBLE\",\"nullable\":false}]"),
                Arguments.of("fields", "[{\"name\":\"id\",\"type\":\"INT64\",\"nullable\":false,\"precision\":1}]"),
                Arguments.of("fields", "[{\"name\":\"id\",\"type\":\"INT64\",\"nullable\":false},{\"name\":\"id\",\"type\":\"INT64\",\"nullable\":false}]"),
                Arguments.of("headers", "\"" + CONFIGURATION + "\""));
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("unboundFrozenSources")
    void frozenHttpSourceMustMatchItsValidatedDefinition(String property, String value) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.source().set(property, JSON.readTree(value));
            assertFailure(fixture, "ETL_SNAPSHOT_CORRUPT", 503);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    static Stream<Arguments> unboundFrozenSources() {
        return Stream.of(
                Arguments.of("nodeId", "\"different-source\""),
                Arguments.of("format", "\"NDJSON\""),
                Arguments.of("maxBytes", "2"),
                Arguments.of("fields", "[{\"name\":\"renamed\",\"type\":\"INT64\",\"nullable\":false}]"),
                Arguments.of("url", "\"https://export.example/different?q=" + TOKEN + "\""),
                Arguments.of("url", "\"" + REQUEST_URL + "\""));
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("invalidDefinitions")
    void missingMalformedOrUnboundDefinitionCannotBootstrapCredentials(String pointer, String value) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if ("$definition".equals(pointer)) {
                if (value == null) fixture.snapshot.remove("definition");
                else fixture.snapshot.set("definition", JSON.readTree(value));
            } else {
                int separator = pointer.lastIndexOf('/');
                ObjectNode owner = (ObjectNode) fixture.snapshot.path("definition").at(pointer.substring(0, separator));
                String property = pointer.substring(separator + 1);
                if (value == null) owner.remove(property);
                else owner.set(property, JSON.readTree(value));
            }
            assertFailure(fixture, "ETL_SNAPSHOT_CORRUPT", 503);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    static Stream<Arguments> invalidDefinitions() {
        return Stream.of(
                Arguments.of("$definition", null), Arguments.of("$definition", "null"), Arguments.of("$definition", "[]"),
                Arguments.of("$definition", "{}"), Arguments.of("/protocolVersion", "2"),
                Arguments.of("/nodes/0/kind", "\"FILE_SOURCE\""), Arguments.of("/nodes/0/kind", "\"JDBC_SOURCE\""),
                Arguments.of("/nodes/0/id", "\"different-source\""), Arguments.of("/nodes/1/id", "\"source\""),
                Arguments.of("/edges/0/target", "\"missing\""), Arguments.of("/edges/0/sourcePort", "\"other\""),
                Arguments.of("/nodes/0/config/headers", "\"" + CONFIGURATION + "\""),
                Arguments.of("/nodes/0/config/url", null),
                Arguments.of("/nodes/0/config/url", "\"https://export.example/different?q=" + TOKEN + "\""),
                Arguments.of("/nodes/0/config/format", "\"NDJSON\""), Arguments.of("/nodes/0/config/maxBytes", "2"),
                Arguments.of("/nodes/0/config/fields", "[]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "object", "empty", "extra", "wrong", "text", "fraction", "overflow", "missingSink", "textSink", "wrongSink"})
    void onlyOneReferenceBoundToTheSinkMayBeResolved(String mismatch) {
        try (Fixture fixture = new Fixture()) {
            ArrayNode references = fixture.snapshot.withArray("connections");
            ObjectNode reference = (ObjectNode) references.get(0);
            if ("missing".equals(mismatch)) fixture.snapshot.remove("connections");
            else if ("null".equals(mismatch)) fixture.snapshot.putNull("connections");
            else if ("object".equals(mismatch)) fixture.snapshot.putObject("connections");
            else if ("empty".equals(mismatch)) references.removeAll();
            else if ("extra".equals(mismatch)) references.add(reference.deepCopy().put("id", 1L).put("credentialRef", "datasource:1"));
            else if ("wrong".equals(mismatch)) reference.put("id", 1L);
            else if ("text".equals(mismatch)) reference.put("id", "2");
            else if ("fraction".equals(mismatch)) reference.put("id", 2.0);
            else if ("overflow".equals(mismatch)) reference.put("id", new java.math.BigInteger("9223372036854775808"));
            else if ("missingSink".equals(mismatch)) ((ObjectNode) fixture.plan().get("sink")).remove("connectionId");
            else if ("textSink".equals(mismatch)) ((ObjectNode) fixture.plan().get("sink")).put("connectionId", "2");
            else ((ObjectNode) fixture.plan().get("sink")).put("connectionId", 1L);
            assertFailure(fixture, "ETL_SNAPSHOT_CORRUPT", 503);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unsupportedCapabilities")
    void unknownOrMalformedCapabilitiesFailClosedBeforeCredentialLookup(String value, String code, int status) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if (value == null) fixture.snapshot.remove("capabilityVersion");
            else fixture.snapshot.set("capabilityVersion", JSON.readTree(value));
            assertFailure(fixture, code, status);
            fixture.assertNoCredentialsOrFiles();
        }
    }

    static Stream<Arguments> unsupportedCapabilities() {
        return Stream.of(
                Arguments.of(null, "ETL_SNAPSHOT_CORRUPT", 503), Arguments.of("null", "ETL_SNAPSHOT_CORRUPT", 503),
                Arguments.of("1", "ETL_SNAPSHOT_CORRUPT", 503), Arguments.of("{}", "ETL_SNAPSHOT_CORRUPT", 503),
                Arguments.of("[]", "ETL_SNAPSHOT_CORRUPT", 503), Arguments.of("true", "ETL_SNAPSHOT_CORRUPT", 503),
                Arguments.of("\"\"", "ETL_CONNECTOR_UNAVAILABLE", 422),
                Arguments.of("\"http-jdbc-v2\"", "ETL_CONNECTOR_UNAVAILABLE", 422),
                Arguments.of("\"HTTP-JDBC-V1\"", "ETL_CONNECTOR_UNAVAILABLE", 422),
                Arguments.of("\"" + CONFIGURATION + "\"", "ETL_CONNECTOR_UNAVAILABLE", 422));
    }

    @ParameterizedTest
    @MethodSource("admissionPolicies")
    void changedHttpPoliciesRejectBothProtocolsDuringCreateRun(String capability, String origins, @TempDir Path directory) throws Exception {
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(java)) java = Paths.get(System.getProperty("java.home"), "bin", "java");
        Path jar = Files.createFile(directory.resolve("unused-worker.jar"));
        try (Fixture fixture = new Fixture(new EtlHttpPolicy(origins), java.toString(), jar.toString())) {
            fixture.snapshot.put("protocolVersion", "http-chain-v1".equals(capability) ? 2 : 1).put("capabilityVersion", capability);
            ((ObjectNode) fixture.snapshot.get("definition")).put("protocolVersion", fixture.snapshot.path("protocolVersion").intValue());
            ReflectionTestUtils.setField(fixture.service, "recovered", true);
            when(fixture.admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
            when(fixture.store.getVersion("flow", "version")).thenReturn(Collections.singletonMap("snapshot", fixture.snapshot));
            when(fixture.store.createRun(eq(7L), eq("flow"), eq("version"), eq("request"), nullable(EtlFlowStore.ResolvedParameters.class), any(Runnable.class)))
                    .thenAnswer(invocation -> {
                        invocation.<Runnable>getArgument(5).run();
                        fail("revoked policy must reject before persisting or scheduling the run");
                        return null;
                    });
            EtlFlowException failure = assertThrows(EtlFlowException.class,
                    () -> fixture.service.createRun(7L, "flow", "version", "request"));
            assertEquals("ETL_HTTP_POLICY_CHANGED", failure.getCode());
            assertEquals(409, failure.getStatus());
            verify(fixture.store, never()).getRun(anyString());
            verifyNoInteractions(fixture.sources, fixture.cipher, fixture.files);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http-jdbc-v1", "http-chain-v1"})
    void unchangedHttpPolicyAllowsBothProtocolsDuringCreateRun(String capability, @TempDir Path directory) throws Exception {
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(java)) java = Paths.get(System.getProperty("java.home"), "bin", "java");
        Path jar = Files.createFile(directory.resolve("unused-worker.jar"));
        try (Fixture fixture = new Fixture(new EtlHttpPolicy(ORIGINS), java.toString(), jar.toString())) {
            fixture.snapshot.put("protocolVersion", "http-chain-v1".equals(capability) ? 2 : 1).put("capabilityVersion", capability);
            ((ObjectNode) fixture.snapshot.get("definition")).put("protocolVersion", fixture.snapshot.path("protocolVersion").intValue());
            ReflectionTestUtils.setField(fixture.service, "recovered", true);
            Map<String, Object> accepted = new LinkedHashMap<>();
            accepted.put("id", RUN);
            accepted.put("status", "RUNNING");
            when(fixture.admission.admitRun(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
            when(fixture.store.getVersion("flow", "version")).thenReturn(Collections.singletonMap("snapshot", fixture.snapshot));
            when(fixture.store.createRun(eq(7L), eq("flow"), eq("version"), eq("request"), nullable(EtlFlowStore.ResolvedParameters.class), any(Runnable.class)))
                    .thenAnswer(invocation -> {
                        invocation.<Runnable>getArgument(5).run();
                        return accepted;
                    });
            when(fixture.store.getRun(RUN)).thenReturn(accepted);
            assertSame(accepted, fixture.service.createRun(7L, "flow", "version", "request"));
            verify(fixture.admission).checkNewRun();
            verify(fixture.store).getVersion("flow", "version");
            verifyNoInteractions(fixture.sources, fixture.cipher, fixture.files);
        }
    }

    static Stream<Arguments> admissionPolicies() {
        return Stream.of("http-jdbc-v1", "http-chain-v1").flatMap(capability ->
                Stream.of("", "https://replacement.example", ORIGINS + ",https://added.example")
                        .map(origins -> Arguments.of(capability, origins)));
    }

    @Test
    void sinkConfigurationChangesNeverDecryptStaleReferences() {
        try (Fixture fixture = new Fixture()) {
            fixture.sink.setHost("changed-target.example.invalid");
            assertFailure(fixture, "ETL_CONNECTION_CHANGED", 409);
            verify(fixture.sources).selectById(2L);
            verifyNoMoreInteractions(fixture.sources);
            verifyNoInteractions(fixture.cipher, fixture.files);
        }
    }

    @Test
    void decryptFailureDoesNotExposeUrlConfigurationOrCredentials() {
        try (Fixture fixture = new Fixture()) {
            when(fixture.cipher.decrypt(ENCRYPTED)).thenThrow(new IllegalStateException(
                    REQUEST_URL + " " + CONFIGURATION + " " + USERNAME + " " + ENCRYPTED + " " + PASSWORD));
            assertFailure(fixture, "ETL_CONNECTION_UNAVAILABLE", 503);
            verify(fixture.sources).selectById(2L);
            verify(fixture.cipher).decrypt(ENCRYPTED);
            verifyNoInteractions(fixture.files);
        }
    }

    private static void assertFailure(Fixture fixture, String code, int status) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, fixture::start);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        for (String marker : new String[]{TOKEN, REQUEST_URL, CANONICAL_URL, CONFIGURATION, USERNAME, ENCRYPTED, PASSWORD}) {
            assertFalse(failure.toString().contains(marker));
        }
    }

    private static Set<String> names(String... values) { return new HashSet<>(Arrays.asList(values)); }

    private static Set<String> names(JsonNode node) {
        Set<String> result = new HashSet<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    private static final class Fixture implements AutoCloseable {
        final EtlFlowStore store = mock(EtlFlowStore.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final DataSource sink = sink();
        final ObjectNode snapshot = JSON.createObjectNode();
        final EtlRunService service;

        Fixture() { this(new EtlHttpPolicy(ORIGINS)); }

        Fixture(EtlHttpPolicy currentPolicy) { this(currentPolicy, "", ""); }

        Fixture(EtlHttpPolicy currentPolicy, String javaExecutable, String workerJar) {
            // EtlHttpPolicy is a final, network-free value object; all I/O-facing collaborators are mocks.
            service = new EtlRunService(store, files, currentPolicy, admission, sources, cipher, gate, JSON, javaExecutable, workerJar);
            when(sources.selectById(2L)).thenReturn(sink);
            when(cipher.decrypt(ENCRYPTED)).thenReturn(PASSWORD);
            Map<String, Object> binding = new EtlHttpPolicy(ORIGINS).freeze(REQUEST_URL);
            snapshot.put("protocolVersion", 1).put("capabilityVersion", "http-jdbc-v1");
            ObjectNode plan = snapshot.putObject("plan");
            ObjectNode source = JSON.valueToTree(binding);
            source.put("nodeId", "source").put("format", "CSV").put("maxBytes", 1L);
            source.putArray("fields").addObject().put("name", "id").put("type", "INT64").put("nullable", false);
            plan.set("source", source);
            String targetIdentity = EtlJdbcCompiler.hash("synthetic-target-identity");
            plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2L).put("tableIdentity", targetIdentity);
            plan.putArray("mappings").addObject().put("source", "id").put("target", "id");
            plan.putObject("budgets").put("batchSize", 200).put("maxRows", 10000).put("timeoutSeconds", 300)
                    .put("maxValueBytes", 65536).put("writeMode", "INSERT");
            ObjectNode definition = snapshot.putObject("definition").put("protocolVersion", 1);
            ArrayNode nodes = definition.putArray("nodes");
            ObjectNode config = nodes.addObject().put("id", "source").put("kind", "HTTP_SOURCE").putObject("config")
                    .put("url", REQUEST_URL).put("format", "CSV").put("maxBytes", 1L);
            config.set("fields", source.path("fields").deepCopy());
            nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                    .set("mappings", plan.path("mappings").deepCopy());
            nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                    .put("dataSourceId", 2L).put("schema", "public").put("table", "orders_copy");
            ArrayNode edges = definition.putArray("edges");
            edges.addObject().put("id", "source-map").put("source", "source").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
            edges.addObject().put("id", "map-sink").put("source", "map").put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
            snapshot.putArray("connections").addObject().put("id", 2L)
                    .put("configurationHash", EtlJdbcCompiler.configurationHash(sink)).put("credentialRef", "datasource:2");
            snapshot.putArray("targetKeys").add(targetIdentity);
        }

        ObjectNode plan() { return (ObjectNode) snapshot.get("plan"); }
        ObjectNode source() { return (ObjectNode) plan().get("source"); }
        ObjectNode sourceConfig() { return (ObjectNode) snapshot.at("/definition/nodes/0/config"); }

        ObjectNode start() {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", RUN);
            run.put("executionGeneration", 2L);
            run.put("snapshotHash", EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()));
            return ReflectionTestUtils.invokeMethod(service, "start", run, snapshot, NONCE);
        }

        void assertNoCredentialsOrFiles() { verifyNoInteractions(sources, cipher, files, store, admission, gate); }

        @Override public void close() { service.close(); }
    }

    private static DataSource sink() {
        DataSource sink = new DataSource();
        sink.setId(2L);
        sink.setDbType("POSTGRESQL");
        sink.setHost("synthetic-target.example.invalid");
        sink.setPort(5432);
        sink.setDbName("warehouse");
        sink.setUsername(USERNAME);
        sink.setPassword(ENCRYPTED);
        sink.setCharset("UTF-8");
        sink.setDeleted(0);
        return sink;
    }
}
