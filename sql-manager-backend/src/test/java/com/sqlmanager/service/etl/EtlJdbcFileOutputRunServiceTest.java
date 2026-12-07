package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Types;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.sqlmanager.service.etl.EtlJdbcFileOutputContractCompilerTest.sourceDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Parent START assembly only: no worker process or native artifact publication is launched. */
class EtlJdbcFileOutputRunServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String NONCE = repeat('b');
    private static final String PASSWORD = "synthetic-decrypted-source-password";
    private static final String ENCRYPTED = "synthetic-encrypted-source-reference";
    private static final String OUTPUT_STORAGE = repeat('d');

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void startCarriesOnlyTheBoundJdbcSourceCredentialAndOutputBootstrap(String format) {
        try (Fixture fixture = new Fixture(format)) {
            ObjectNode output = JSON.createObjectNode().put("artifactId", repeat('a'))
                    .put("storageIdentity", OUTPUT_STORAGE).put("root", "synthetic-output-root");
            when(fixture.artifacts.bootstrap(eq(fixture.snapshot), eq(RUN), eq(2L), eq(hash(fixture.snapshot))))
                    .thenReturn(output);
            ObjectNode before = fixture.snapshot.deepCopy();

            ObjectNode start = fixture.start();

            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "snapshot", "output", "connections"), names(start));
            assertEquals(1, start.path("protocolVersion").intValue());
            assertEquals("START", start.path("type").asText());
            assertEquals(RUN, start.path("runId").asText());
            assertEquals(2L, start.path("generation").longValue());
            assertEquals(hash(fixture.snapshot), start.path("snapshotHash").asText());
            assertEquals(NONCE, start.path("nonce").asText());
            assertEquals(before, start.path("snapshot"));
            assertNotSame(fixture.snapshot, start.get("snapshot"));
            assertEquals(format.equals("CSV") ? "jdbc-file-output-v1" : "jdbc-file-output-v2",
                    start.at("/snapshot/capabilityVersion").asText());
            assertFalse(start.has("file"));
            assertFalse(start.has("http"));
            assertEquals(output, start.get("output"));

            JsonNode connections = start.path("connections");
            assertEquals(1, connections.size());
            JsonNode connection = connections.get(0);
            assertEquals(names("id", "url", "username", "password"), names(connection));
            assertEquals(1L, connection.path("id").asLong());
            assertTrue(connection.path("url").asText().startsWith("jdbc:postgresql://"));
            assertEquals(fixture.source.getUsername(), connection.path("username").asText());
            assertEquals(PASSWORD, connection.path("password").asText());
            assertFalse(start.path("snapshot").toString().contains(fixture.source.getUsername()));
            assertFalse(start.path("snapshot").toString().contains(PASSWORD));
            assertFalse(start.path("snapshot").toString().contains(ENCRYPTED));
            assertFalse(start.path("output").toString().contains(PASSWORD));

            verify(fixture.artifacts).bootstrap(fixture.snapshot, RUN, 2L, hash(fixture.snapshot));
            verifyNoMoreInteractions(fixture.artifacts);
            verify(fixture.sources).selectById(1L);
            verifyNoMoreInteractions(fixture.sources);
            verify(fixture.cipher).decrypt(ENCRYPTED);
            verifyNoMoreInteractions(fixture.cipher);
            verifyNoInteractions(fixture.files, fixture.store, fixture.admission, fixture.gate);
            ((ObjectNode) start.at("/snapshot/plan/source/columns/0")).put("name", "changed");
            assertEquals(before, fixture.snapshot);
        }
    }

    @Test
    void changedSourceConnectionBindingRejectsBeforeOutputBootstrapOrCredentialLookup() {
        try (Fixture fixture = new Fixture("CSV")) {
            ((ObjectNode) fixture.snapshot.at("/connections/0")).put("configurationHash", repeat('c'));

            EtlFlowException failure = assertThrows(EtlFlowException.class, fixture::start);

            assertEquals("ETL_SNAPSHOT_CORRUPT", failure.getCode());
            assertEquals(503, failure.getStatus());
            verifyNoInteractions(fixture.artifacts, fixture.sources, fixture.cipher, fixture.files,
                    fixture.store, fixture.admission, fixture.gate);
        }
    }

    private static ObjectNode snapshot(String format, DataSource source) {
        ObjectNode snapshot = "CSV".equals(format)
                ? EtlFileOutputTestSupport.snapshot() : EtlFileOutputTestSupport.jsonSnapshot();
        String capability = "CSV".equals(format) ? "jdbc-file-output-v1" : "jdbc-file-output-v2";
        snapshot.put("capabilityVersion", capability);

        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        ObjectNode sourceNode = (ObjectNode) definition.at("/nodes/0");
        sourceNode.put("id", "jdbc").put("kind", "JDBC_SOURCE");
        ObjectNode sourceConfig = JSON.createObjectNode().put("dataSourceId", source.getId())
                .put("schema", "public").put("table", "orders");
        sourceNode.set("config", sourceConfig);
        ((ObjectNode) definition.at("/edges/0")).put("source", "jdbc");

        ObjectNode frozenSource = JSON.createObjectNode().put("nodeId", "jdbc")
                .put("connectionId", source.getId())
                .put("configurationHash", EtlJdbcCompiler.configurationHash(source))
                .put("dialect", "POSTGRESQL").put("catalog", "warehouse").put("schema", "public")
                .put("table", "orders").put("tableIdentity", repeat('e'))
                .put("serverIdentity", repeat('f')).put("driverName", "PostgreSQL JDBC Driver")
                .put("driverVersion", "synthetic-test-driver").put("serverMajorVersion", 16)
                .put("whereCondition", "");
        frozenSource.putArray("columns").addObject().put("name", "id").put("sqlType", Types.BIGINT)
                .put("typeName", "int8").put("precision", 19).put("scale", 0)
                .put("nullable", false).put("autoIncrement", false).put("generated", false)
                .put("defaultPresent", false).put("unsigned", false).put("type", "INT64");
        frozenSource.putArray("primaryKeys").add("id");

        ((ObjectNode) snapshot.get("plan")).set("source", frozenSource);
        snapshot.putArray("connections").addObject().put("id", source.getId())
                .put("configurationHash", EtlJdbcCompiler.configurationHash(source))
                .put("credentialRef", "datasource:" + source.getId());
        EtlFileOutputContract.validateSnapshot(snapshot);
        return snapshot;
    }

    private static Set<String> names(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private static Set<String> names(JsonNode node) {
        Set<String> result = new HashSet<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    private static String hash(ObjectNode snapshot) {
        return EtlFileOutputTestSupport.hash(snapshot);
    }

    private static String repeat(char value) {
        char[] chars = new char[64];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }

    private static final class Fixture implements AutoCloseable {
        final EtlFlowStore store = mock(EtlFlowStore.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final DataSource source = sourceDataSource();
        final ObjectNode snapshot;
        final EtlRunService service;

        Fixture(String format) {
            source.setPassword(ENCRYPTED);
            snapshot = snapshot(format, source);
            service = new EtlRunService(store, files, artifacts, new EtlHttpPolicy(""), admission,
                    sources, cipher, gate, JSON, "", "");
            when(sources.selectById(1L)).thenReturn(source);
            when(cipher.decrypt(ENCRYPTED)).thenReturn(PASSWORD);
        }

        ObjectNode start() {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", RUN);
            run.put("executionGeneration", 2L);
            run.put("snapshotHash", hash(snapshot));
            return ReflectionTestUtils.invokeMethod(service, "start", run, snapshot, NONCE);
        }

        @Override public void close() { service.close(); }
    }
}
