package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** New linear capability freezing and parent START assembly. No worker or network is launched. */
class EtlExtendedLinearCapabilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";
    private static final String ORIGINS = "https://export.example";
    private static final String URL = ORIGINS + "/records?batch=1";
    private static final String OUTPUT_STORAGE = EtlJdbcCompiler.hash("extended-linear-output-root");
    private static final String RUN = "10000000-0000-0000-0000-000000000001";
    private static final String NONCE = EtlJdbcCompiler.hash("extended-linear-bootstrap-nonce");
    private static final String OPERAND = "0.100000000000000001";
    private static final List<String> SOURCES = Arrays.asList("FILE_SOURCE", "HTTP_SOURCE", "JDBC_SOURCE");
    private static final List<String> OUTPUTS = Arrays.asList("JDBC", "CSV", "JSON_ARRAY", "NDJSON");

    static Stream<Arguments> extendedCases() {
        List<Arguments> cases = new ArrayList<>();
        for (String source : SOURCES) {
            for (String output : OUTPUTS) {
                for (String transform : Arrays.asList("STRING", "NUMBER", "ASSERT")) {
                    cases.add(Arguments.of(source, output, transform));
                }
            }
        }
        return cases.stream();
    }

    static Stream<Arguments> fileOutputCases() {
        return SOURCES.stream().flatMap(source -> Stream.of("CSV", "JSON_ARRAY", "NDJSON")
                .map(output -> Arguments.of(source, output)));
    }

    static Stream<Arguments> bootstrapCases() {
        return extendedCases().filter(arguments -> !"FILE_SOURCE".equals(arguments.get()[0]));
    }

    static Stream<Arguments> legacyCases() {
        return SOURCES.stream().flatMap(source -> OUTPUTS.stream().map(output -> Arguments.of(source, output)));
    }

    @ParameterizedTest(name = "{0}/{1}/{2}")
    @MethodSource("extendedCases")
    void compilerSelectsAndReplaysTheExtendedCapability(String source, String output, String transform) throws Exception {
        CompilerFixture fixture = new CompilerFixture();
        ObjectNode definition = definition(source, output, transform);
        ObjectNode before = definition.deepCopy();

        ObjectNode snapshot = fixture.compiler.compile(definition);

        assertEquals(expectedCapability(source, output, transform), snapshot.path("capabilityVersion").asText());
        assertEquals(before, definition);
        assertEquals(transform, snapshot.at("/plan/steps/0/kind").asText());
        assertEquals(3, snapshot.at("/plan/outputFields").size());
        assertEquals(2, snapshot.path("protocolVersion").intValue());
        if ("NUMBER".equals(transform)) {
            assertTrue(snapshot.at("/plan/steps/0/config/fields/0/operand").isTextual());
            assertEquals(OPERAND, snapshot.at("/plan/steps/0/config/fields/0/operand").textValue());
        }
        assertDoesNotThrow(() -> validate(snapshot, output));
        JsonNode persisted = JSON.readTree(snapshot.toString());
        assertDoesNotThrow(() -> validate(persisted, output));

        ObjectNode downgraded = snapshot.deepCopy();
        downgraded.put("capabilityVersion", expectedCapability(source, output, "MAP"));
        assertThrows(EtlGraphContract.ContractException.class, () -> validate(downgraded, output));
        if (!"JDBC".equals(output)) {
            assertEquals(output, snapshot.at("/plan/sink/format").asText());
            assertEquals(output, snapshot.at("/plan/budgets/format").asText());
            assertEquals(EtlFileOutputContract.targetKey(OUTPUT_STORAGE), snapshot.at("/targetKeys/0").asText());
        }
    }

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("fileOutputCases")
    void extendedFileOutputRecompilesBothTransformsAndRejectsPlanTampering(String source, String output) throws Exception {
        ObjectNode snapshot = new CompilerFixture().compiler.compile(definition(source, output, "BOTH"));
        assertEquals(expectedCapability(source, output, "NUMBER"), snapshot.path("capabilityVersion").asText());
        assertEquals("STRING", snapshot.at("/plan/steps/0/kind").asText());
        assertEquals("NUMBER", snapshot.at("/plan/steps/1/kind").asText());
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(snapshot));

        ObjectNode changedOperand = snapshot.deepCopy();
        object(changedOperand, "/plan/steps/1/config/fields/0").put("operand", "0.2");
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlFileOutputContract.validateSnapshot(changedOperand));

        ObjectNode changedFormat = snapshot.deepCopy();
        object(changedFormat, "/plan/sink").put("format", "CSV".equals(output) ? "JSON_ARRAY" : "CSV");
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlFileOutputContract.validateSnapshot(changedFormat));
    }

    @ParameterizedTest(name = "{0}/{1}/{2}")
    @MethodSource("bootstrapCases")
    void httpAndJdbcExtendedCapabilitiesReachTheCorrectStartBootstrap(String source, String output,
                                                                      String transform) throws Exception {
        CompilerFixture compiler = new CompilerFixture();
        ObjectNode snapshot = compiler.compiler.compile(definition(source, output, transform));
        ObjectNode before = snapshot.deepCopy();
        try (RunFixture fixture = new RunFixture(compiler, snapshot, ORIGINS, "", "")) {
            ObjectNode outputBootstrap = JSON.createObjectNode().put("artifactId", EtlJdbcCompiler.hash("output-artifact"))
                    .put("storageIdentity", OUTPUT_STORAGE).put("root", "synthetic-output-root");
            if (!"JDBC".equals(output)) {
                when(fixture.artifacts.bootstrap(eq(snapshot), eq(RUN), eq(2L), eq(hash(snapshot))))
                        .thenReturn(outputBootstrap);
            }

            ObjectNode start = fixture.start();

            assertEquals("START", start.path("type").asText());
            assertEquals(1, start.path("protocolVersion").intValue());
            assertEquals(RUN, start.path("runId").asText());
            assertEquals(2L, start.path("generation").longValue());
            assertEquals(NONCE, start.path("nonce").asText());
            assertEquals(hash(snapshot), start.path("snapshotHash").asText());
            assertEquals(before, start.get("snapshot"));
            assertNotSame(snapshot, start.get("snapshot"));
            assertFalse(start.has("file"));
            assertFalse(start.has("files"));
            assertEquals("HTTP_SOURCE".equals(source), start.has("http"));
            if (start.has("http")) {
                assertEquals(snapshot.at("/plan/source/policyId"), start.at("/http/policyId"));
                assertEquals(snapshot.at("/plan/source/policyHash"), start.at("/http/policyHash"));
                assertEquals(JSON.createArrayNode().add(ORIGINS + "/"), start.at("/http/allowedOrigins"));
            }
            assertEquals(!"JDBC".equals(output), start.has("output"));
            assertEquals(snapshot.path("connections").size(), start.path("connections").size());
            for (int index = 0; index < start.path("connections").size(); index++) {
                assertEquals(snapshot.path("connections").get(index).path("id"),
                        start.path("connections").get(index).path("id"));
            }
            if ("JDBC".equals(output)) verifyNoInteractions(fixture.artifacts);
            else {
                assertEquals(outputBootstrap, start.get("output"));
                verify(fixture.artifacts).bootstrap(snapshot, RUN, 2L, hash(snapshot));
                verifyNoMoreInteractions(fixture.artifacts);
            }
            assertEquals(before, snapshot);
            verifyNoInteractions(fixture.files, fixture.store, fixture.admission, fixture.gate);
        }
    }

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("legacyCases")
    void graphsWithoutValueTransformsKeepTheirExistingCapability(String source, String output) throws Exception {
        ObjectNode snapshot = new CompilerFixture().compiler.compile(definition(source, output, "MAP"));
        assertEquals(expectedCapability(source, output, "MAP"), snapshot.path("capabilityVersion").asText());
        assertDoesNotThrow(() -> validate(snapshot, output));

        ObjectNode relabeled = snapshot.deepCopy();
        relabeled.put("capabilityVersion", expectedCapability(source, output, "NUMBER"));
        assertThrows(EtlGraphContract.ContractException.class, () -> validate(relabeled, output));
    }

    @ParameterizedTest(name = "{0}/policy={1}")
    @CsvSource({"JDBC,true", "JDBC,false", "CSV,true", "CSV,false", "JSON_ARRAY,true", "JSON_ARRAY,false"})
    void newHttpCapabilitiesRecheckPolicyDuringRunAdmission(String output, boolean allowed,
                                                          @TempDir Path directory) throws Exception {
        CompilerFixture compiler = new CompilerFixture();
        ObjectNode snapshot = compiler.compiler.compile(definition("HTTP_SOURCE", output, "BOTH"));
        Path executable = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(executable)) executable = Paths.get(System.getProperty("java.home"), "bin", "java");
        Path worker = Files.createFile(directory.resolve("unused-worker.jar"));
        try (RunFixture fixture = new RunFixture(compiler, snapshot, allowed ? ORIGINS : "",
                executable.toString(), worker.toString())) {
            ReflectionTestUtils.setField(fixture.service, "recovered", true);
            Map<String, Object> accepted = row("id", RUN, "status", "RUNNING");
            when(fixture.admission.admitRun(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
            when(fixture.store.getVersion("flow", "version"))
                    .thenReturn(Collections.singletonMap("snapshot", snapshot));
            when(fixture.store.createRun(eq(7L), eq("flow"), eq("version"), eq("request"), any(Runnable.class)))
                    .thenAnswer(call -> {
                        call.<Runnable>getArgument(4).run();
                        assertTrue(allowed, "Revoked policy must reject before persistence");
                        return accepted;
                    });
            when(fixture.store.getRun(RUN)).thenReturn(accepted);

            if (allowed) {
                assertSame(accepted, fixture.service.createRun(7L, "flow", "version", "request"));
                if ("JDBC".equals(output)) verifyNoInteractions(fixture.artifacts);
                else {
                    verify(fixture.artifacts).checkReady(snapshot);
                    verifyNoMoreInteractions(fixture.artifacts);
                }
                verify(fixture.store).getRun(RUN);
            } else {
                EtlFlowException failure = assertThrows(EtlFlowException.class,
                        () -> fixture.service.createRun(7L, "flow", "version", "request"));
                assertEquals("ETL_HTTP_POLICY_CHANGED", failure.getCode());
                assertEquals(409, failure.getStatus());
                verifyNoInteractions(fixture.artifacts);
                verify(fixture.store, never()).getRun(anyString());
            }
            verify(fixture.admission).checkNewRun();
            verifyNoInteractions(fixture.sources, fixture.cipher, fixture.files);
        }
    }

    private static String expectedCapability(String source, String output, String transform) {
        if ("ASSERT".equals(transform)) {
            if ("JDBC".equals(output)) {
                return "FILE_SOURCE".equals(source) ? "file-chain-v4"
                        : "HTTP_SOURCE".equals(source) ? "http-chain-v3" : "jdbc-chain-v3";
            }
            String prefix = "FILE_SOURCE".equals(source) ? "file-output-v"
                    : "HTTP_SOURCE".equals(source) ? "http-file-output-v" : "jdbc-file-output-v";
            return prefix + ("NDJSON".equals(output) ? "9" : "CSV".equals(output) ? "5" : "6");
        }
        if ("JDBC".equals(output)) {
            if ("FILE_SOURCE".equals(source)) {
                if ("MAP".equals(transform)) return "file-chain-v1";
                return "STRING".equals(transform) ? "file-chain-v2" : "file-chain-v3";
            }
            String prefix = "HTTP_SOURCE".equals(source) ? "http-chain-v" : "jdbc-chain-v";
            return prefix + ("MAP".equals(transform) ? "1" : "2");
        }
        String prefix = "FILE_SOURCE".equals(source) ? "file-output-v"
                : "HTTP_SOURCE".equals(source) ? "http-file-output-v" : "jdbc-file-output-v";
        if ("MAP".equals(transform)) return prefix + ("NDJSON".equals(output) ? "7" : "CSV".equals(output) ? "1" : "2");
        return prefix + ("NDJSON".equals(output) ? "8" : "CSV".equals(output) ? "3" : "4");
    }

    private static void validate(JsonNode snapshot, String output) {
        if ("JDBC".equals(output)) EtlChainPlanner.validateSnapshot(snapshot);
        else EtlFileOutputContract.validateSnapshot(snapshot);
    }

    private static ObjectNode definition(String sourceKind, String output, String transform) {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "source").put("kind", sourceKind).putObject("config");
        if ("JDBC_SOURCE".equals(sourceKind)) {
            source.put("dataSourceId", 1L).put("schema", "public").put("table", "orders");
        } else {
            source.put("format", "JSON_ARRAY");
            source.set("fields", fields());
            if ("FILE_SOURCE".equals(sourceKind)) source.put("assetId", ASSET);
            else source.put("url", URL).put("maxBytes", 4096L).put("maxPages", 3);
        }
        if ("STRING".equals(transform) || "BOTH".equals(transform)) {
            nodes.addObject().put("id", "normalize").put("kind", "STRING").putObject("config")
                    .putArray("fields").addObject().put("name", "label").put("action", "TRIM");
        }
        if ("NUMBER".equals(transform) || "BOTH".equals(transform)) {
            nodes.addObject().put("id", "calculate").put("kind", "NUMBER").putObject("config")
                    .putArray("fields").addObject().put("name", "amount").put("action", "ADD")
                    .put("operand", OPERAND).put("roundingMode", "UNNECESSARY");
        }
        if ("MAP".equals(transform)) {
            nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                    .set("mappings", EtlChainPlanner.identityMappings(fields()));
        }
        if ("ASSERT".equals(transform)) {
            nodes.addObject().put("id", "assert").put("kind", "ASSERT").putObject("config")
                    .putObject("predicate").put("op", "IS_NOT_NULL").put("field", "id");
        }
        ObjectNode sink = nodes.addObject().put("id", "sink")
                .put("kind", "JDBC".equals(output) ? "JDBC_SINK" : "FILE_SINK").putObject("config");
        if ("JDBC".equals(output)) {
            sink.put("dataSourceId", 2L).put("schema", "public").put("table", "target_orders").put("writeMode", "INSERT");
        } else sink.put("format", output);
        ArrayNode edges = graph.putArray("edges");
        for (int index = 0; index < nodes.size() - 1; index++) {
            edges.addObject().put("id", "edge_" + index).put("source", nodes.get(index).path("id").asText())
                    .put("sourcePort", "out").put("target", nodes.get(index + 1).path("id").asText()).put("targetPort", "in");
        }
        return graph;
    }

    private static ArrayNode fields() {
        ArrayNode fields = JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 40);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 38).put("scale", 18);
        return fields;
    }

    private static ObjectNode object(ObjectNode node, String pointer) { return (ObjectNode) node.at(pointer); }
    private static String hash(JsonNode snapshot) { return EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()); }

    private static DataSource dataSource(long id) {
        DataSource source = new DataSource();
        source.setId(id);
        source.setDbType("POSTGRESQL");
        source.setHost("synthetic-database.example.invalid");
        source.setPort(5432);
        source.setDbName("warehouse");
        source.setUsername("synthetic-user-" + id);
        source.setPassword("synthetic-encrypted-reference-" + id);
        source.setCharset("UTF-8");
        source.setDeleted(0);
        return source;
    }

    private static final class CompilerFixture {
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final DataSource source = dataSource(1L);
        final DataSource target = dataSource(2L);
        final EtlJdbcCompiler compiler;

        CompilerFixture() throws Exception {
            when(sources.selectById(1L)).thenReturn(source);
            when(sources.selectById(2L)).thenReturn(target);
            Connection sourceConnection = connection("orders");
            Connection targetConnection = connection("target_orders");
            when(connections.getConnection(source)).thenReturn(sourceConnection);
            when(connections.getConnection(target)).thenReturn(targetConnection);
            when(files.inspect(ASSET)).thenReturn(row("assetId", ASSET, "sizeBytes", 64L,
                    "sha256", EtlJdbcCompiler.hash("synthetic-asset-bytes"),
                    "storageIdentity", EtlJdbcCompiler.hash("synthetic-input-root")));
            when(artifacts.storageIdentity()).thenReturn(OUTPUT_STORAGE);
            compiler = new EtlJdbcCompiler(sources, connections, gate, files, new EtlHttpPolicy(ORIGINS), artifacts);
        }
    }

    private static final class RunFixture implements AutoCloseable {
        final EtlFlowStore store = mock(EtlFlowStore.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final ObjectNode snapshot;
        final EtlRunService service;

        RunFixture(CompilerFixture compiler, ObjectNode snapshot, String origins, String java, String worker) {
            this.snapshot = snapshot;
            when(sources.selectById(1L)).thenReturn(compiler.source);
            when(sources.selectById(2L)).thenReturn(compiler.target);
            when(cipher.decrypt(anyString())).thenReturn("synthetic-decrypted-for-test");
            service = new EtlRunService(store, files, artifacts, new EtlHttpPolicy(origins), admission,
                    sources, cipher, gate, JSON, java, worker);
        }

        ObjectNode start() {
            Map<String, Object> run = row("id", RUN, "executionGeneration", 2L, "snapshotHash", hash(snapshot));
            return ReflectionTestUtils.invokeMethod(service, "start", run, snapshot, NONCE);
        }

        @Override public void close() { service.close(); }
    }

    private static Connection connection(String table) throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getCatalog()).thenReturn("warehouse");
        when(connection.getSchema()).thenReturn("public");
        when(metadata.supportsTransactions()).thenReturn(true);
        when(metadata.getDatabaseMajorVersion()).thenReturn(16);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(metadata.getDriverName()).thenReturn("PostgreSQL JDBC Driver");
        when(metadata.getDriverVersion()).thenReturn("synthetic-test-driver");
        when(metadata.getSearchStringEscape()).thenReturn("\\");
        when(metadata.getTables(anyString(), anyString(), anyString(), any(String[].class)))
                .thenAnswer(call -> rows(Collections.singletonList(row("TABLE_CAT", "warehouse", "TABLE_SCHEM", "public", "TABLE_NAME", table))));
        when(metadata.getColumns(anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> rows(Arrays.asList(
                        column(table, "id", Types.BIGINT, "int8", 19, 0, false),
                        column(table, "label", Types.VARCHAR, "varchar", 40, 0, true),
                        column(table, "amount", Types.NUMERIC, "numeric", 38, 18, true))));
        when(metadata.getPrimaryKeys(anyString(), anyString(), anyString()))
                .thenAnswer(call -> rows(Collections.singletonList(row("KEY_SEQ", 1, "COLUMN_NAME", "id"))));
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString()))
                .thenAnswer(call -> rows(Collections.singletonList(row("1", "7311122334"))));
        PreparedStatement prepared = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        when(prepared.executeQuery()).thenAnswer(call -> rows(Collections.emptyList()));
        return connection;
    }

    private static Map<String, Object> column(String table, String name, int type, String typeName,
                                               int precision, int scale, boolean nullable) {
        return row("TABLE_NAME", table, "COLUMN_NAME", name, "DATA_TYPE", type, "TYPE_NAME", typeName,
                "COLUMN_SIZE", precision, "DECIMAL_DIGITS", scale, "NULLABLE",
                nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                "IS_AUTOINCREMENT", "NO", "IS_GENERATEDCOLUMN", "NO", "COLUMN_DEF", null);
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) values.put((String) pairs[index], pairs[index + 1]);
        return values;
    }

    private static ResultSet rows(List<Map<String, Object>> values) throws Exception {
        ResultSet result = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(result.next()).thenAnswer(call -> index.incrementAndGet() < values.size());
        when(result.getString(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? null : value.toString();
        });
        when(result.getString(anyInt())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(String.valueOf((Integer) call.getArgument(0)));
            return value == null ? null : value.toString();
        });
        when(result.getInt(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? 0 : ((Number) value).intValue();
        });
        return result;
    }
}
