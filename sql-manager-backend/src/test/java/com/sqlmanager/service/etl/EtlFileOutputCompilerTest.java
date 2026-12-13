package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlFileOutputCompilerTest {
    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void compilerSelectsTheVersionFromValidatedSinkAndFreezesAllFormatBindings(String format) {
        EtlFileStore files = mock(EtlFileStore.class);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        ObjectNode baseline = EtlFileOutputTestSupport.snapshot();
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("assetId", EtlFileOutputTestSupport.ASSET);
        asset.put("sizeBytes", 6L);
        asset.put("sha256", baseline.at("/plan/source/sha256").textValue());
        asset.put("storageIdentity", baseline.at("/plan/source/storageIdentity").textValue());
        when(files.inspect(EtlFileOutputTestSupport.ASSET)).thenReturn(asset);
        when(artifacts.storageIdentity()).thenReturn(baseline.at("/plan/sink/storageIdentity").textValue());
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(mapper, connections, TestExecutionGate.ready(),
                files, new EtlHttpPolicy(""), artifacts);
        ObjectNode draft = (ObjectNode) baseline.get("definition").deepCopy();
        ((ObjectNode) draft.at("/nodes/2/config")).put("format", format);

        ObjectNode snapshot = compiler.compile(draft);

        assertEquals(EtlArtifactFormat.fromName(format).capability(), snapshot.path("capabilityVersion").asText());
        assertEquals(format, snapshot.at("/definition/nodes/2/config/format").asText());
        assertEquals(format, snapshot.at("/plan/sink/format").asText());
        assertEquals(format, snapshot.at("/plan/budgets/format").asText());
        assertEquals(baseline.get("targetKeys"), snapshot.get("targetKeys"));
        assertEquals(0, snapshot.path("connections").size());
        EtlFileOutputContract.validateSnapshot(snapshot);
        ((ObjectNode) draft.at("/nodes/2/config")).put("format", "AVRO");
        assertEquals(format, snapshot.at("/definition/nodes/2/config/format").asText());
        verifyNoInteractions(mapper, connections);
    }

    @Test
    void unapprovedOutputFormatAndClientSelectedNamesAreRejectedBeforeStorageUse() {
        EtlFileStore files = mock(EtlFileStore.class);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(mock(DataSourceMapper.class), mock(JdbcConnectionFactory.class),
                TestExecutionGate.ready(), files, new EtlHttpPolicy(""), artifacts);
        for (String field : new String[]{"format", "filename", "contentType", "path"}) {
            ObjectNode draft = (ObjectNode) EtlFileOutputTestSupport.jsonSnapshot().get("definition").deepCopy();
            ((ObjectNode) draft.at("/nodes/2/config")).put(field, "format".equals(field) ? "AVRO" : "unapproved");
            assertThrows(RuntimeException.class, () -> compiler.compile(draft), field);
        }
        verifyNoInteractions(files, artifacts);
    }
}
