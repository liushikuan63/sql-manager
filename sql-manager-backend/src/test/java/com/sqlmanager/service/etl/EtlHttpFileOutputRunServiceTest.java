package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

import static com.sqlmanager.service.etl.EtlFileOutputTestSupport.*;
import static com.sqlmanager.service.etl.EtlHttpFileOutputTestSupport.ORIGINS;
import static com.sqlmanager.service.etl.EtlHttpFileOutputTestSupport.object;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Parent assembly/admission only: no worker, transport or native publication is launched. */
class EtlHttpFileOutputRunServiceTest {
    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void startContainsOnlyHttpPolicyAndOutputBootstrapWithAnImmutableSnapshot(String format) {
        try (Fixture f = new Fixture(format, ORIGINS, "", "")) {
            ObjectNode output = JSON.createObjectNode().put("artifactId", repeat('a'))
                    .put("storageIdentity", repeat('d')).put("root", "synthetic-output-root");
            when(f.artifacts.bootstrap(eq(f.snapshot), eq(RUN), eq(2L), eq(hash(f.snapshot)))).thenReturn(output);
            ObjectNode before = f.snapshot.deepCopy();

            ObjectNode start = f.start();

            assertEquals(names("protocolVersion", "type", "runId", "generation", "snapshotHash", "nonce",
                    "snapshot", "http", "output", "connections"), names(start));
            assertEquals(1, start.path("protocolVersion").intValue());
            assertEquals("START", start.path("type").asText());
            assertEquals(RUN, start.path("runId").asText());
            assertEquals(2L, start.path("generation").longValue());
            assertEquals(hash(f.snapshot), start.path("snapshotHash").asText());
            assertEquals(NONCE, start.path("nonce").asText());
            assertEquals(before, start.path("snapshot"));
            assertNotSame(f.snapshot, start.get("snapshot"));
            assertEquals(2, start.at("/snapshot/protocolVersion").intValue());
            assertEquals(0, start.path("connections").size());
            assertEquals(names("policyId", "policyHash", "allowedOrigins"), names(start.path("http")));
            assertEquals("http-public-v1", start.at("/http/policyId").asText());
            assertEquals(f.snapshot.at("/plan/source/policyHash"), start.at("/http/policyHash"));
            assertEquals(JSON.createArrayNode().add("https://export.example/"), start.at("/http/allowedOrigins"));
            assertEquals(output, start.get("output"));
            verify(f.artifacts).bootstrap(f.snapshot, RUN, 2L, hash(f.snapshot));
            verifyNoMoreInteractions(f.artifacts);
            verifyNoInteractions(f.sources, f.cipher, f.files, f.store, f.admission, f.gate);
            object(start, "/snapshot/plan/source/fields/0").put("nullable", true);
            assertEquals(before, f.snapshot);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void revokedOrExpandedPolicyRejectsStartBeforeAnyOutputOrCredentialLookup(String format) {
        for (String origins : Arrays.asList("", "https://replacement.example", ORIGINS + ",https://added.example")) {
            try (Fixture f = new Fixture(format, origins, "", "")) {
                assertFailure("ETL_HTTP_POLICY_CHANGED", 409, f::start);
                verifyNoInteractions(f.artifacts, f.sources, f.cipher, f.files, f.store, f.admission, f.gate);
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void malformedFrozenDefinitionUrlIsSnapshotCorruptionNotAClientValidationError(String format) {
        try (Fixture f = new Fixture(format, ORIGINS, "", "")) {
            object(f.snapshot, "/definition/nodes/0/config").put("url",
                    EtlHttpFileOutputTestSupport.REQUEST_URL + "#bad");
            assertFailure("ETL_SNAPSHOT_CORRUPT", 503, f::start);
            verifyNoInteractions(f.artifacts, f.sources, f.cipher, f.files, f.store, f.admission, f.gate);
        }
    }

    @ParameterizedTest
    @CsvSource({"CSV,true", "CSV,false", "JSON_ARRAY,true", "JSON_ARRAY,false"})
    void createRunRechecksPolicyBeforeOutputReadinessWithoutSchedulingAWorker(
            String format, boolean allowed, @TempDir Path directory) throws Exception {
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(java)) java = Paths.get(System.getProperty("java.home"), "bin", "java");
        Path jar = Files.createFile(directory.resolve("unused-worker.jar"));
        try (Fixture f = new Fixture(format, allowed ? ORIGINS : "", java.toString(), jar.toString())) {
            ReflectionTestUtils.setField(f.service, "recovered", true);
            Map<String, Object> accepted = new LinkedHashMap<>();
            accepted.put("id", RUN);
            accepted.put("status", "RUNNING");
            when(f.admission.admitRun(any())).thenAnswer(i -> ((Supplier<?>) i.getArgument(0)).get());
            when(f.store.getVersion("flow", "version")).thenReturn(Collections.singletonMap("snapshot", f.snapshot));
            when(f.store.createRun(eq(7L), eq("flow"), eq("version"), eq("request"), nullable(EtlFlowStore.ResolvedParameters.class), any(Runnable.class)))
                    .thenAnswer(i -> {
                        i.<Runnable>getArgument(5).run();
                        assertTrue(allowed, "Revoked policy must reject before persisting the run");
                        return accepted;
                    });
            when(f.store.getRun(RUN)).thenReturn(accepted);
            if (allowed) {
                assertSame(accepted, f.service.createRun(7L, "flow", "version", "request"));
                verify(f.artifacts).checkReady(f.snapshot);
                verifyNoMoreInteractions(f.artifacts);
                verify(f.store).getRun(RUN);
            } else {
                assertFailure("ETL_HTTP_POLICY_CHANGED", 409,
                        () -> f.service.createRun(7L, "flow", "version", "request"));
                verifyNoInteractions(f.artifacts);
                verify(f.store, never()).getRun(anyString());
            }
            verify(f.admission).checkNewRun();
            verifyNoInteractions(f.sources, f.cipher, f.files);
        }
    }

    private static void assertFailure(String code, int status, Runnable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action::run);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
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
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final ObjectNode snapshot;
        final EtlRunService service;

        Fixture(String format, String origins, String java, String jar) {
            snapshot = EtlHttpFileOutputTestSupport.snapshot("JSON_ARRAY", format);
            service = new EtlRunService(store, files, artifacts, new EtlHttpPolicy(origins), admission,
                    sources, cipher, gate, JSON, java, jar);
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
