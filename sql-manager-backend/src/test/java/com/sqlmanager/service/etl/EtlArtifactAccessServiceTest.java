package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlArtifactAccessServiceTest {
    private static final String HASH = EtlFileOutputTestSupport.repeat('a');
    private ObjectNode snapshot;
    private String snapshotHash;
    private ObjectNode metadata;
    private EtlFlowStore store;
    private EtlArtifactStore artifacts;
    private EtlArtifactAccessService access;

    @BeforeEach
    void setup() { setup(EtlFileOutputTestSupport.snapshot()); }

    private void setupFormat(String format) {
        setup(EtlFileOutputTestSupport.snapshot(format));
    }

    private void setup(ObjectNode frozenSnapshot) {
        snapshot = frozenSnapshot;
        snapshotHash = EtlFileOutputTestSupport.hash(snapshot);
        metadata = EtlFileOutputTestSupport.metadata(snapshot);
        store = mock(EtlFlowStore.class);
        artifacts = mock(EtlArtifactStore.class);
        access = new EtlArtifactAccessService(store, artifacts);
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(run(7L, "SUCCEEDED", 1L));
        when(store.getVersion("flow", "version")).thenReturn(version());
        when(artifacts.inspect(snapshot, EtlFileOutputTestSupport.RUN, 2L, snapshotHash,
                EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText())).thenReturn(metadata);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void dbaCanListOnlyTheOwnedRunArtifactAndUsesPersistedIdentity(String format) {
        setupFormat(format);
        ObjectNode listed = access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA").get(0);
        assertEquals(6, listed.size());
        assertEquals(format, listed.path("format").asText());
        verify(store).getRunDetails(EtlFileOutputTestSupport.RUN);
        verify(store).getVersion("flow", "version");
        verify(artifacts).inspect(snapshot, EtlFileOutputTestSupport.RUN, 2L, snapshotHash,
                EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText());
        verifyNoMoreInteractions(artifacts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void administratorCanInspectAnotherActorsSuccessfulArtifact(String format) {
        setupFormat(format);
        assertEquals(1, access.list(EtlFileOutputTestSupport.RUN, 99L, "ADMIN").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void dbaCannotAccessAnotherActorsRun(String format) {
        setupFormat(format);
        assertEquals("ETL_ARTIFACT_FORBIDDEN", assertThrows(EtlFlowException.class,
                () -> access.list(EtlFileOutputTestSupport.RUN, 99L, "DBA")).getCode());
        verifyNoInteractions(artifacts);
        verify(store).getRunDetails(EtlFileOutputTestSupport.RUN);
        verifyNoMoreInteractions(store);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void accessRequiresSuccessfulRunAndDurableCommittedSummary(String format) {
        setupFormat(format);
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(run(7L, "FAILED", 1L));
        assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(runWithoutSummary());
        assertUnavailable(() -> access.open(EtlFileOutputTestSupport.RUN,
                EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText(), 7L, "DBA"));
        verifyNoInteractions(artifacts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void summaryRowCountMustMatchConfirmedArtifactBeforeListingOrOpening(String format) {
        setupFormat(format);
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(run(7L, "SUCCEEDED", 2L));
        assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
        assertUnavailable(() -> access.open(EtlFileOutputTestSupport.RUN,
                EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText(), 7L, "DBA"));
        verify(artifacts, times(2)).inspect(any(), anyString(), anyLong(), anyString(), anyString());
        verify(artifacts, never()).open(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void downloadOpensOnlyTheMetadataVerifiedAgainstRunAndSummary(String format) throws Exception {
        setupFormat(format);
        String artifactId = EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText();
        byte[] bytes = ("NDJSON".equals(format) ? "{\"key\":1}\n"
                : "JSON_ARRAY".equals(format) ? "[{\"key\":1}]" : "key\r\n1\r\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(metadata.path("sizeBytes").longValue(), bytes.length);
        when(artifacts.open(snapshot, metadata)).thenReturn(new ByteArrayInputStream(bytes));
        EtlArtifactAccessService.Download result = access.open(EtlFileOutputTestSupport.RUN, artifactId, 7L, "DBA");
        assertEquals(artifactId, result.getMetadata().path("artifactId").asText());
        assertEquals(format, result.getMetadata().path("format").asText());
        try (java.io.InputStream content = result.getContent()) {
            assertArrayEquals(bytes, org.springframework.util.StreamUtils.copyToByteArray(content));
        }
        ObjectNode copy = result.getMetadata();
        copy.put("format", "AVRO");
        assertEquals(format, result.getMetadata().path("format").asText());
        verify(artifacts).open(snapshot, metadata);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rejectsUnknownRoleAndNonOutputCapability(String format) {
        setupFormat(format);
        assertEquals("ETL_ARTIFACT_FORBIDDEN", assertThrows(EtlFlowException.class,
                () -> access.list(EtlFileOutputTestSupport.RUN, 7L, "VIEWER")).getCode());
        ObjectNode jdbcSnapshot = snapshot.deepCopy();
        jdbcSnapshot.put("capabilityVersion", "file-chain-v1");
        String jdbcHash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(jdbcSnapshot).toString());
        Map<String, Object> version = version();
        version.put("snapshot", jdbcSnapshot);
        version.put("snapshotHash", jdbcHash);
        Map<String, Object> run = run(7L, "SUCCEEDED", 1L);
        run.put("snapshotHash", jdbcHash);
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(run);
        when(store.getVersion("flow", "version")).thenReturn(version);
        assertTrue(access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA").isEmpty());
        assertUnavailable(() -> access.open(EtlFileOutputTestSupport.RUN, HASH, 7L, "DBA"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rejectsMalformedPersistedSummaryAndFractionalExecutionGeneration(String format) {
        setupFormat(format);
        Map<String, Object> malformed = run(7L, "SUCCEEDED", 1L);
        malformed.put("resultSummary", summary(1L).put("unrecognized", true));
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(malformed);
        assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
        verifyNoInteractions(artifacts);

        Map<String, Object> fractional = run(7L, "SUCCEEDED", 1L);
        fractional.put("executionGeneration", 2.5d);
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(fractional);
        assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
        verifyNoInteractions(artifacts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rejectsRunIdentityThatDoesNotMatchRequestedResource(String format) {
        setupFormat(format);
        Map<String, Object> mismatched = run(7L, "SUCCEEDED", 1L);
        mismatched.put("id", "different-run");
        when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(mismatched);
        assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
        verify(store, never()).getVersion(anyString(), anyString());
        verifyNoInteractions(artifacts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void rejectsFrozenRunVersionOrSnapshotHashDriftBeforeArtifactAccess(String format) {
        for (String change : new String[]{"runHash", "versionHash", "snapshot"}) {
            setupFormat(format);
            Map<String, Object> run = run(7L, "SUCCEEDED", 1L);
            Map<String, Object> version = version();
            if ("runHash".equals(change)) run.put("snapshotHash", HASH);
            if ("versionHash".equals(change)) version.put("snapshotHash", HASH);
            if ("snapshot".equals(change)) {
                ObjectNode altered = snapshot.deepCopy();
                altered.put("capabilityVersion", "file-output-v3");
                version.put("snapshot", altered);
            }
            when(store.getRunDetails(EtlFileOutputTestSupport.RUN)).thenReturn(run);
            when(store.getVersion("flow", "version")).thenReturn(version);
            assertUnavailable(() -> access.list(EtlFileOutputTestSupport.RUN, 7L, "DBA"));
            assertUnavailable(() -> access.open(EtlFileOutputTestSupport.RUN,
                    EtlFileOutputTestSupport.descriptor(snapshot).path("artifactId").asText(), 7L, "DBA"));
            verifyNoInteractions(artifacts);
        }
    }

    private static void assertUnavailable(Runnable action) {
        EtlFlowException error = assertThrows(EtlFlowException.class, action::run);
        assertEquals("ETL_ARTIFACT_UNAVAILABLE", error.getCode());
    }

    private Map<String, Object> run(long owner, String status, long rows) {
        Map<String, Object> result = new HashMap<>();
        result.put("id", EtlFileOutputTestSupport.RUN);
        result.put("flowId", "flow");
        result.put("versionId", "version");
        result.put("createBy", owner);
        result.put("status", status);
        result.put("executionGeneration", 2L);
        result.put("snapshotHash", snapshotHash);
        result.put("resultSummary", summary(rows));
        return result;
    }

    private Map<String, Object> runWithoutSummary() {
        Map<String, Object> result = run(7L, "SUCCEEDED", 1L);
        result.put("resultSummary", null);
        return result;
    }

    private Map<String, Object> version() {
        Map<String, Object> result = new HashMap<>();
        result.put("snapshot", snapshot);
        result.put("snapshotHash", snapshotHash);
        return result;
    }

    private static ObjectNode summary(long rows) {
        return EtlFileOutputTestSupport.JSON.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", rows).put("batchedRows", rows)
                .put("valueBytes", 8).put("elapsedMillis", 1);
    }
}
