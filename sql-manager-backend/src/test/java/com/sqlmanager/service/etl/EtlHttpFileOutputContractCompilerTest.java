package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.sqlmanager.service.etl.EtlFileOutputTestSupport.repeat;
import static com.sqlmanager.service.etl.EtlHttpFileOutputTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Contract/compiler checks only; I/O-facing collaborators are mocks. */
class EtlHttpFileOutputContractCompilerTest {
    private static final List<String> FORMATS = Arrays.asList("CSV", "JSON_ARRAY");
    private static final List<String> CAPABILITIES = Arrays.asList(
            "file-output-v1", "file-output-v2", "http-file-output-v1", "http-file-output-v2");

    @Test void fourCapabilitiesBindSourceAndFormatWithoutSplittingTheRootLock() {
        String target = EtlJdbcCompiler.hash("file-output-root-v1\n" + repeat('d'));
        java.util.Set<String> artifactIds = new java.util.HashSet<>();
        for (boolean http : Arrays.asList(false, true)) {
            for (String format : FORMATS) {
                ObjectNode value = fixture(http, format);
                assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(value));
                assertEquals(format, EtlFileOutputContract.format(value).name());
                assertEquals(http, EtlFileOutputContract.httpSource(value.path("capabilityVersion").asText()));
                assertEquals(0, value.path("connections").size());
                assertEquals(1, value.path("targetKeys").size());
                assertEquals(target, value.path("targetKeys").get(0).asText());
                assertTrue(artifactIds.add(EtlFileOutputContract.artifactId(EtlFileOutputTestSupport.RUN, 2,
                        EtlFileOutputTestSupport.hash(value), "sink")));
            }
        }
    }

    @TestFactory Stream<DynamicTest> capabilityCrossProductsCannotReinterpretSourceOrFormat() {
        List<DynamicTest> tests = new ArrayList<>();
        for (boolean http : Arrays.asList(false, true)) {
            for (String format : FORMATS) {
                String correct = fixture(http, format).path("capabilityVersion").asText();
                for (String capability : CAPABILITIES) {
                    if (correct.equals(capability)) continue;
                    tests.add(DynamicTest.dynamicTest(correct + " rejects " + capability, () -> {
                        ObjectNode value = fixture(http, format).put("capabilityVersion", capability);
                        assertThrows(EtlGraphContract.ContractException.class,
                                () -> EtlFileOutputContract.validateSnapshot(value));
                    }));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory Stream<DynamicTest> frozenHttpAndDerivedOutputMustMatchTheDefinition() {
        List<Consumer<ObjectNode>> changes = Arrays.asList(
                s -> object(s, "/definition/nodes/0").put("kind", "JDBC_SOURCE"),
                s -> object(s, "/definition/nodes/0/config").put("url", REQUEST_URL + "#bad"),
                s -> object(s, "/plan/source").put("nodeId", "sink"),
                s -> object(s, "/plan/source").put("url", "https://export.example/different"),
                s -> object(s, "/plan/source").put("url", REQUEST_URL),
                s -> object(s, "/plan/source").put("origin", "https://other.example/"),
                s -> object(s, "/plan/source").put("policyId", "http-public-v2"),
                s -> object(s, "/plan/source").put("policyHash", repeat('A')),
                s -> object(s, "/plan/source").put("format", "NDJSON"),
                s -> object(s, "/plan/source").put("maxBytes", 4095L),
                s -> object(s, "/plan/source").put("maxPages", 1),
                s -> object(s, "/plan/source/fields/0").put("nullable", true),
                s -> object(s, "/plan/source").put("assetId", EtlFileOutputTestSupport.ASSET),
                s -> object(s, "/plan/source").put("connectionId", 1L),
                s -> object(s, "/plan/steps/0/config/mappings/0").put("target", "other"),
                s -> {
                    com.fasterxml.jackson.databind.JsonNode steps = s.at("/plan/steps").deepCopy();
                    object(s, "/plan").set("outputFields", s.at("/plan/outputFields").deepCopy());
                    object(s, "/plan/outputFields/0").put("nullable", true);
                    assertEquals(steps, s.at("/plan/steps"), "Top-level drift must not also mutate steps");
                },
                s -> object(s, "/plan/mappings/0").put("source", "other"),
                s -> object(s, "/plan/budgets").put("maxRows", 1),
                s -> object(s, "/plan/sink").put("path", "chosen.json"),
                s -> object(s, "/definition/nodes/2/config").put("filename", "chosen.json"),
                s -> ((ArrayNode) s.get("connections")).addObject().put("id", 1L),
                s -> s.putArray("targetKeys").add(EtlJdbcCompiler.hash("http-file-output-root-v1\n" + repeat('d'))));
        List<DynamicTest> tests = new ArrayList<>();
        for (String format : FORMATS) {
            for (int i = 0; i < changes.size(); i++) {
                Consumer<ObjectNode> change = changes.get(i);
                tests.add(DynamicTest.dynamicTest(format + " frozen drift " + i, () -> {
                    ObjectNode value = snapshot("JSON_ARRAY", format);
                    change.accept(value);
                    assertThrows(EtlGraphContract.ContractException.class,
                            () -> EtlFileOutputContract.validateSnapshot(value));
                }));
            }
        }
        return tests.stream();
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void absentPagingDefaultsToOneAndCannotHideAnExplicitMismatch(String output) {
        ObjectNode value = snapshot("CSV", output);
        object(value, "/definition/nodes/0/config").remove("maxPages");
        object(value, "/plan/source").remove("maxPages");
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(value));
        object(value, "/plan/source").put("maxPages", 1);
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(value));
        object(value, "/plan/source").remove("maxPages");
        object(value, "/definition/nodes/0/config").put("maxPages", 1);
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(value));
        object(value, "/definition/nodes/0/config").remove("maxPages");
        object(value, "/plan/source").put("maxPages", 3);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(value));
    }

    @ParameterizedTest
    @CsvSource({"CSV,CSV", "CSV,JSON_ARRAY", "JSON_ARRAY,CSV", "JSON_ARRAY,JSON_ARRAY", "NDJSON,CSV", "NDJSON,JSON_ARRAY"})
    void compilerFreezesAllHttpInputsWithoutAnyJdbcOrFileInputLookup(String input, String output) {
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        EtlFileStore files = mock(EtlFileStore.class);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        when(artifacts.storageIdentity()).thenReturn(repeat('d'));
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(mapper, connections, gate, files,
                new EtlHttpPolicy(ORIGINS), artifacts);
        ObjectNode expected = snapshot(input, output);
        ObjectNode definition = object(expected, "/definition").deepCopy();
        ObjectNode before = definition.deepCopy();

        ObjectNode actual = compiler.compile(definition);

        assertTrue(EtlChainPlanner.same(expected, actual), "Compiler differs from the shared fixture");
        assertEquals(EtlFileOutputTestSupport.JSON.createObjectNode()
                        .put("name", "key").put("type", "INT64").put("nullable", false),
                actual.at("/plan/outputFields/0"));
        assertEquals(1, actual.at("/plan/outputFields").size());
        assertEquals(EtlFileOutputTestSupport.JSON.createObjectNode()
                        .put("source", "key").put("target", "key"),
                actual.at("/plan/mappings/0"));
        assertEquals(1, actual.at("/plan/mappings").size());
        assertEquals(before, definition);
        assertEquals(CANONICAL_URL, actual.at("/plan/source/url").asText());
        assertEquals("https://export.example/", actual.at("/plan/source/origin").asText());
        assertEquals(9, actual.at("/plan/source").size());
        assertEquals(3, actual.at("/plan/source/maxPages").intValue());
        assertEquals(0, actual.path("connections").size());
        verify(artifacts).storageIdentity();
        verifyNoMoreInteractions(artifacts);
        verifyNoInteractions(mapper, connections, files);
        object(definition, "/nodes/0/config/fields/0").put("nullable", true);
        assertFalse(actual.at("/plan/source/fields/0/nullable").booleanValue());
        assertFalse(actual.at("/definition/nodes/0/config/fields/0/nullable").booleanValue());
    }

    @ParameterizedTest @ValueSource(strings = {"CSV", "JSON_ARRAY"})
    void compilerFreezesMissingPagingAsExactlyOne(String output) {
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        EtlFileStore files = mock(EtlFileStore.class);
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        when(artifacts.storageIdentity()).thenReturn(repeat('d'));
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(mapper, connections, gate, files,
                new EtlHttpPolicy(ORIGINS), artifacts);
        ObjectNode definition = object(snapshot("JSON_ARRAY", output), "/definition").deepCopy();
        object(definition, "/nodes/0/config").remove("maxPages");
        ObjectNode before = definition.deepCopy();

        ObjectNode actual = compiler.compile(definition);

        assertEquals(1, actual.at("/plan/source/maxPages").intValue());
        assertEquals(before, definition);
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(actual));
        verify(artifacts).storageIdentity();
        verifyNoMoreInteractions(artifacts);
        verifyNoInteractions(mapper, connections, files);
    }

    private static ObjectNode fixture(boolean http, String output) {
        return http ? snapshot("JSON_ARRAY", output) : "CSV".equals(output)
                ? EtlFileOutputTestSupport.snapshot() : EtlFileOutputTestSupport.jsonSnapshot();
    }
}
