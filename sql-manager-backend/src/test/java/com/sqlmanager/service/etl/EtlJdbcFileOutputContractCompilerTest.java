package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtlJdbcFileOutputContractCompilerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OUTPUT_STORAGE = repeat('d');

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "JSON_ARRAY", "NDJSON"})
    void compilerFreezesJdbcSourceConnectionAndFormatIntoAValidFileOutputSnapshot(String format) throws Exception {
        CompilerFixture fixture = new CompilerFixture();
        ObjectNode definition = definition(format);
        ObjectNode definitionBefore = definition.deepCopy();

        ObjectNode snapshot = fixture.compiler.compile(definition);

        String capability = "NDJSON".equals(format) ? "jdbc-file-output-v7" : "CSV".equals(format) ? "jdbc-file-output-v1" : "jdbc-file-output-v2";
        assertEquals(capability, snapshot.path("capabilityVersion").asText());
        assertEquals(definitionBefore, definition);
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(snapshot));
        assertEquals(format, snapshot.at("/plan/sink/format").asText());
        assertEquals(format, snapshot.at("/plan/budgets/format").asText());
        assertEquals(1, snapshot.path("connections").size());
        assertEquals(1L, snapshot.at("/connections/0/id").asLong());
        assertEquals(EtlJdbcCompiler.configurationHash(fixture.source),
                snapshot.at("/connections/0/configurationHash").asText());
        assertEquals("datasource:1", snapshot.at("/connections/0/credentialRef").asText());
        assertEquals(1L, snapshot.at("/plan/source/connectionId").asLong());
        assertEquals("source", snapshot.at("/plan/source/nodeId").asText());
        assertEquals("orders", snapshot.at("/plan/source/table").asText());
        assertEquals("key", snapshot.at("/plan/outputFields/0/name").asText());
        assertEquals(EtlFileOutputContract.targetKey(OUTPUT_STORAGE), snapshot.at("/targetKeys/0").asText());
        assertFalse(snapshot.toString().contains(fixture.source.getUsername()));
        assertFalse(snapshot.toString().contains(fixture.source.getPassword()));
        verify(fixture.artifacts).storageIdentity();
        verifyNoMoreInteractions(fixture.artifacts);
        verifyNoInteractions(fixture.files);
    }

    @ParameterizedTest
    @CsvSource({"CSV,jdbc-file-output-v2", "JSON_ARRAY,jdbc-file-output-v1"})
    void capabilityCannotBeReboundToTheOtherOutputFormat(String format, String capability) throws Exception {
        ObjectNode snapshot = new CompilerFixture().compiler.compile(definition(format));
        snapshot.put("capabilityVersion", capability);

        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlFileOutputContract.validateSnapshot(snapshot));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEFINITION_TABLE", "DERIVED_STEP", "DERIVED_OUTPUT"})
    void definitionOrDerivedPlanTamperingIsRejected(String mutation) throws Exception {
        ObjectNode snapshot = new CompilerFixture().compiler.compile(definition("CSV"));
        switch (mutation) {
            case "DEFINITION_TABLE":
                ((ObjectNode) snapshot.at("/definition/nodes/0/config")).put("table", "replacement");
                break;
            case "DERIVED_STEP":
                ((ObjectNode) snapshot.at("/plan/steps/0/config/mappings/0")).put("target", "replacement");
                break;
            case "DERIVED_OUTPUT":
                ((ObjectNode) snapshot.at("/plan/outputFields/0")).put("name", "replacement");
                break;
            default:
                fail("UNKNOWN_MUTATION");
        }

        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlFileOutputContract.validateSnapshot(snapshot));
    }

    static ObjectNode definition(String format) {
        ObjectNode definition = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings").addObject().put("source", "id").put("target", "key");
        nodes.addObject().put("id", "sink").put("kind", "FILE_SINK").putObject("config")
                .put("format", format);
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "source-map").put("source", "source").put("sourcePort", "out")
                .put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "map-sink").put("source", "map").put("sourcePort", "out")
                .put("target", "sink").put("targetPort", "in");
        return definition;
    }

    static DataSource sourceDataSource() {
        DataSource source = new DataSource();
        source.setId(1L);
        source.setDbType("POSTGRESQL");
        source.setHost("synthetic-source.example.invalid");
        source.setPort(5432);
        source.setDbName("warehouse");
        source.setUsername("synthetic-source-user");
        source.setPassword("synthetic-encrypted-source-reference");
        source.setCharset("UTF-8");
        source.setDeleted(0);
        return source;
    }

    private static final class CompilerFixture {
        final DataSourceMapper dataSources = mock(DataSourceMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
        final EtlFileStore files = mock(EtlFileStore.class);
        final EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        final DataSource source = sourceDataSource();
        final EtlJdbcCompiler compiler;

        CompilerFixture() throws Exception {
            Connection connection = sourceConnection();
            when(dataSources.selectById(1L)).thenReturn(source);
            when(connections.getConnection(source)).thenReturn(connection);
            when(artifacts.storageIdentity()).thenReturn(OUTPUT_STORAGE);
            compiler = new EtlJdbcCompiler(dataSources, connections, gate, files,
                    new EtlHttpPolicy(""), artifacts);
        }

        private Connection sourceConnection() throws Exception {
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
                    .thenAnswer(call -> rows(Collections.singletonList(row(
                            "TABLE_CAT", "warehouse", "TABLE_SCHEM", "public", "TABLE_NAME", "orders"))));
            when(metadata.getColumns(anyString(), anyString(), anyString(), anyString()))
                    .thenAnswer(call -> rows(Collections.singletonList(column("id", Types.BIGINT, "int8", 19, 0, false))));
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
    }

    private static Map<String, Object> column(String name, int type, String typeName, int precision,
                                               int scale, boolean nullable) {
        return row("TABLE_NAME", "orders", "COLUMN_NAME", name, "DATA_TYPE", type, "TYPE_NAME", typeName,
                "COLUMN_SIZE", precision, "DECIMAL_DIGITS", scale, "NULLABLE",
                nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                "IS_AUTOINCREMENT", "NO", "IS_GENERATEDCOLUMN", "NO", "COLUMN_DEF", null);
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) row.put((String) pairs[i], pairs[i + 1]);
        return row;
    }

    private static ResultSet rows(List<Map<String, Object>> values) throws Exception {
        ResultSet rows = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(rows.next()).thenAnswer(call -> index.incrementAndGet() < values.size());
        when(rows.getString(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? null : value.toString();
        });
        when(rows.getString(anyInt())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(String.valueOf((Integer) call.getArgument(0)));
            return value == null ? null : value.toString();
        });
        when(rows.getInt(anyString())).thenAnswer(call -> {
            Object value = values.get(index.get()).get(call.getArgument(0));
            return value == null ? 0 : ((Number) value).intValue();
        });
        return rows;
    }

    private static String repeat(char value) {
        char[] chars = new char[64];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }
}
