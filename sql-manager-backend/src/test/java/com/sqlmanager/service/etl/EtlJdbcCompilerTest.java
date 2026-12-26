package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.controller.EtlDraftDiagnosticsController;
import com.sqlmanager.controller.EtlFlowController;
import com.sqlmanager.controller.EtlRunController;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.COMMIT_CONFIRMED;
import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.NONE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EtlJdbcCompilerTest {
    private final ObjectMapper json = new ObjectMapper();
    private DataSourceMapper mapper;
    private JdbcConnectionFactory factory;
    private RuntimeExecutionGate gate;
    private EtlFileStore files;
    private EtlHttpPolicy httpPolicy;
    private EtlJdbcCompiler compiler;
    private List<Map<String, Object>> sourceColumns;
    private List<Map<String, Object>> targetColumns;
    private Connection source;
    private Connection target;
    private DataSource sourceDataSource;
    private DataSource targetDataSource;

    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(DataSourceMapper.class);
        factory = mock(JdbcConnectionFactory.class);
        gate = mock(RuntimeExecutionGate.class);
        files = mock(EtlFileStore.class);
        httpPolicy = new EtlHttpPolicy("https://export.example");
        compiler = new EtlJdbcCompiler(mapper, factory, gate, files, httpPolicy);
        when(files.inspect("00000000-0000-8000-8000-000000000001")).thenAnswer(call -> assetView());
        sourceDataSource = dataSource(1L);
        targetDataSource = dataSource(2L);
        when(mapper.selectById(1L)).thenReturn(sourceDataSource);
        when(mapper.selectById(2L)).thenReturn(targetDataSource);
        sourceColumns = new ArrayList<>();
        targetColumns = new ArrayList<>();
        sourceColumns.add(column("id", Types.BIGINT, "int8", 19, 0, false));
        sourceColumns.add(column("amount", Types.NUMERIC, "numeric", 18, 4, true));
        targetColumns.add(column("id", Types.BIGINT, "int8", 19, 0, false));
        targetColumns.add(column("amount", Types.NUMERIC, "numeric", 20, 6, true));
        source = connection("orders", sourceColumns);
        target = connection("orders_copy", targetColumns);
        when(factory.getConnection(sourceDataSource)).thenReturn(source);
        when(factory.getConnection(targetDataSource)).thenReturn(target);
    }

    @Test
    void queryFreezesActualProjectionAndRejectsTamperedSemantics() throws Exception {
        ObjectNode definition = graph().put("protocolVersion", 2);
        ((ObjectNode) definition.at("/nodes/2/config")).put("dataSourceId", 1);
        when(factory.getConnection(sourceDataSource)).thenReturn(source, target);
        ObjectNode config = (ObjectNode) definition.at("/nodes/0/config");
        config.removeAll().put("dataSourceId", 1).put("sourceMode", "QUERY").put("querySql",
                "WITH selected AS (SELECT id, amount FROM orders WHERE id > :low) "
                        + "SELECT s.id, s.amount FROM selected s JOIN lookup l ON l.id=s.id AND l.id > :low");
        definition.putArray("parameters").addObject().put("name", "low").put("type", "INT64").put("required", true);
        when(source.getAutoCommit()).thenReturn(true);
        when(source.isReadOnly()).thenReturn(true);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(source.prepareStatement(anyString())).thenReturn(ps);
        java.sql.ResultSetMetaData meta = mock(java.sql.ResultSetMetaData.class);
        when(ps.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(meta.getColumnType(1)).thenReturn(Types.BIGINT);
        when(meta.getColumnTypeName(1)).thenReturn("int8");
        when(meta.getPrecision(1)).thenReturn(19);
        when(meta.getColumnLabel(2)).thenReturn("amount");
        when(meta.getColumnType(2)).thenReturn(Types.NUMERIC);
        when(meta.getColumnTypeName(2)).thenReturn("numeric");
        when(meta.getPrecision(2)).thenReturn(18);
        when(meta.getScale(2)).thenReturn(4);
        when(meta.isNullable(2)).thenReturn(java.sql.ResultSetMetaData.columnNullable);
        when(meta.isSigned(anyInt())).thenReturn(true);
        ObjectNode result = compiler.compile(definition);
        verify(source).prepareStatement(config.path("querySql").asText().replace(":low", "?"));
        verify(ps, never()).executeQuery();
        verify(source.getMetaData(), never()).getPrimaryKeys(any(), any(), any());
        assertEquals("jdbc-query-chain-v1", result.path("capabilityVersion").asText());
        assertEquals("[\"low\",\"low\"]", result.at("/plan/source/parameterOrder").toString());
        assertEquals("DECIMAL", result.at("/plan/source/columns/1/type").asText());
        assertFalse(result.at("/plan/source").has("table"));
        for (String key : new String[]{"querySql", "parameterSchemaHash", "outputSchemaHash", "queryHash", "driverName"}) {
            ObjectNode altered = result.deepCopy();
            ((ObjectNode) altered.at("/plan/source")).put(key, "");
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(altered), key);
        }
        ObjectNode altered = result.deepCopy().put("capabilityVersion", "jdbc-chain-v1");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(altered));
        when(meta.getColumnLabel(2)).thenReturn("ID");
        assertThrows(EtlJdbcCompiler.CompilationException.class, () -> compiler.compile(definition));
    }

    @Test
    void queryGuardDoesNotDegradeToTableOrAcceptUnsupportedSyntax() throws Exception {
        ObjectNode definition = graph().put("protocolVersion", 2);
        ((ObjectNode) definition.at("/nodes/2/config")).put("dataSourceId", 1);
        when(factory.getConnection(sourceDataSource)).thenReturn(source, target);
        ObjectNode config = (ObjectNode) definition.at("/nodes/0/config");
        config.removeAll().put("dataSourceId", 1).put("sourceMode", "QUERY");
        for (String sql : new String[]{"", "UPDATE orders SET amount=0", "SELECT * FROM orders; SELECT * FROM orders",
                "WITH p AS (UPDATE orders SET amount=0 RETURNING id) SELECT * FROM p", "SELECT * FROM orders FOR UPDATE",
                "SELECT id INTO archive FROM orders", "SELECT unknown_func(id) FROM orders", "SELECT * FROM orders WHERE id = ?",
                "SELECT * FROM orders WHERE id = :missing", "SELECT * FROM orders /* wrong mode */",
                "SELECT usename FROM pg_catalog.pg_shadow", "SELECT table_name FROM information_schema.tables",
                "SELECT user FROM mysql.user", "SELECT * FROM performance_schema.events_statements_current",
                "SELECT * FROM sys.schema_auto_increment_columns", "SELECT usename FROM pg_shadow",
                "SELECT * FROM pg_class", "SELECT * FROM pg_user_mappings", "SELECT * FROM \"pg_proc\"",
                "SELECT id FROM other_db.public.orders"}) {
            config.put("querySql", sql);
            assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(definition), sql);
        }
        // CTE named pg_* is allowed when sourced from a normal user table
        assertEquals("WITH pg_summary AS (SELECT id FROM orders) SELECT id FROM pg_summary",
                QuerySqlContract.validate("WITH pg_summary AS (SELECT id FROM orders) SELECT id FROM pg_summary").normalizedSql);
        config.put("querySql", "SELECT id, amount FROM orders");
        EtlGraphContract.validate(definition);
        for (String key : new String[]{"table", "whereCondition", "watermarkColumns", "deleteFlagColumn"}) {
            config.put(key, "id");
            assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(definition), key);
            config.remove(key);
        }
        config.remove("sourceMode");
        assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(definition));
        config.put("sourceMode", "QUERY");
        ((ObjectNode) definition.at("/nodes/2/config")).put("writeMode", "UPSERT");
        assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(definition));
        verifyNoInteractions(factory);
    }

    @Test
    void configurationHashRemainsStableForThePreS1SnapshotIdentity() {
        DataSource source = dataSource(1L);
        assertEquals("204027557e0bceb1a63925f4b286bbcd46e99255722f2e85abf282c3056c98d5", EtlJdbcCompiler.configurationHash(source));
    }

    @Test
    void freezesMetadataIdentityReferencesAndMappingWithoutCredentials() {
        ObjectNode snapshot = compiler.compile(graph());
        assertEquals(1, snapshot.path("protocolVersion").asInt());
        assertEquals("jdbc-batch-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.path("connections").size());
        assertEquals("datasource:1", snapshot.path("connections").get(0).path("credentialRef").asText());
        assertTrue(snapshot.path("targetKeys").get(0).asText().matches("[0-9a-f]{64}"));
        assertEquals("DECIMAL", snapshot.path("plan").path("source").path("columns").get(1).path("type").asText());
        assertEquals(4, snapshot.path("plan").path("source").path("columns").get(1).path("scale").asInt());
        assertEquals("id", snapshot.path("plan").path("source").path("primaryKeys").get(0).asText());
        assertFalse(snapshot.toString().contains(sourceDataSource.getPassword()));
        assertFalse(snapshot.toString().contains(sourceDataSource.getUsername()));
        assertFalse(snapshot.toString().contains(sourceDataSource.getHost()));
        verify(gate, atLeast(3)).assertReady();
    }

    @Test
    void temporalMappingsUseDeclaredMysqlFractionalPrecisionAndKeepRawMetadata() throws Exception {
        for (String type : new String[]{"TIME", "DATETIME", "TIMESTAMP"}) {
            for (boolean sourceMysql : new boolean[]{true, false}) {
                for (int digits : new int[]{0, 1, 6}) {
                    setUp();
                    temporalEndpoint(source, sourceDataSource, sourceColumns, "orders", sourceMysql, type, digits);
                    temporalEndpoint(target, targetDataSource, targetColumns, "orders_copy", !sourceMysql, type, 6);
                    ObjectNode snapshot = compiler.compile(graph());
                    assertEquals(sourceMysql ? 0 : digits, snapshot.at("/plan/source/columns/1/scale").asInt());
                    assertEquals(sourceMysql ? 6 : 0, snapshot.at("/plan/sink/columns/1/scale").asInt());
                }
            }
        }
    }

    @Test
    void temporalNarrowingAndUnknownMysqlWidthsAreRejected() throws Exception {
        for (String type : new String[]{"TIME", "DATETIME", "TIMESTAMP"}) {
            for (boolean[] dialects : new boolean[][]{{true, false}, {false, true}, {true, true}}) {
                for (int digits : new int[]{0, 3}) {
                    setUp();
                    temporalEndpoint(source, sourceDataSource, sourceColumns, "orders", dialects[0], type, 6);
                    temporalEndpoint(target, targetDataSource, targetColumns, "orders_copy", dialects[1], type, digits);
                    assertEquals("ETL_MAPPING_PRECISION_MISMATCH", assertThrows(EtlJdbcCompiler.CompilationException.class,
                            () -> compiler.compile(graph())).getMessage());
                }
            }
            setUp();
            temporalEndpoint(source, sourceDataSource, sourceColumns, "orders", true, type, 6);
            temporalEndpoint(target, targetDataSource, targetColumns, "orders_copy", false, type, 6);
            sourceColumns.get(1).put("COLUMN_SIZE", type.equals("TIME") ? 9 : 20);
            assertEquals("ETL_MAPPING_PRECISION_MISMATCH", assertThrows(EtlJdbcCompiler.CompilationException.class,
                    () -> compiler.compile(graph())).getMessage());
        }
    }

    private void temporalEndpoint(Connection connection, DataSource dataSource, List<Map<String, Object>> columns,
                                  String table, boolean mysql, String type, int digits) throws Exception {
        int base = type.equals("TIME") ? 8 : 19;
        String logicalName = type.equals("TIME") ? "time" : type.equals("TIMESTAMP") ? "timestamptz" : "timestamp";
        columns.set(1, column("amount", type.equals("TIME") ? Types.TIME : Types.TIMESTAMP,
                mysql ? type : logicalName, mysql ? digits == 0 ? base : base + 1 + digits : 35, mysql ? 0 : digits, true));
        if (!mysql) return;
        dataSource.setDbType("MYSQL");
        DatabaseMetaData metadata = connection.getMetaData();
        when(metadata.getDatabaseMajorVersion()).thenReturn(8);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        when(metadata.getDriverVersion()).thenReturn("8.0.33");
        Statement identity = connection.createStatement();
        when(identity.executeQuery(anyString())).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("1", "synthetic-mysql-server"); row.put("2", 0); row.put("3", "STRICT_TRANS_TABLES");
            return rows(java.util.Collections.singletonList(row));
        });
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            PreparedStatement prepared = mock(PreparedStatement.class);
            String sql = call.getArgument(0);
            when(prepared.executeQuery()).thenAnswer(ignored -> {
                List<Map<String, Object>> values = new ArrayList<>();
                if (sql.startsWith("SELECT ENGINE")) {
                    Map<String, Object> row = new LinkedHashMap<>(); row.put("1", "InnoDB"); values.add(row);
                }
                return rows(values);
            });
            return prepared;
        });
        when(metadata.getTables(any(), any(), any(), any(String[].class))).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("TABLE_CAT", "public"); row.put("TABLE_SCHEM", null); row.put("TABLE_NAME", table);
            return rows(java.util.Collections.singletonList(row));
        });
        when(metadata.getColumns(any(), any(), any(), any())).thenAnswer(call -> {
            List<Map<String, Object>> bound = new ArrayList<>();
            for (Map<String, Object> original : columns) {
                Map<String, Object> row = new LinkedHashMap<>(original);
                row.put("TABLE_NAME", table); bound.add(row);
            }
            return rows(bound);
        });
        when(metadata.getPrimaryKeys(any(), any(), any())).thenAnswer(call -> {
            Map<String, Object> key = new LinkedHashMap<>(); key.put("KEY_SEQ", 1); key.put("COLUMN_NAME", "id");
            return rows(java.util.Collections.singletonList(key));
        });
    }

    @Test
    void acceptsPostgresNullTableCatalogWhilePreservingConnectionIdentity() throws Exception {
        setTableIdentity(source, null, "public", "orders");
        setTableIdentity(target, null, "public", "orders_copy");

        ObjectNode snapshot = compiler.compile(graph());

        assertEquals("warehouse", snapshot.path("plan").path("source").path("catalog").asText());
        assertEquals("warehouse", snapshot.path("plan").path("sink").path("catalog").asText());
        verify(source.getMetaData()).getTables(eq("warehouse"), eq("public"), eq("orders"), any(String[].class));
        verify(target.getMetaData()).getTables(eq("warehouse"), eq("public"), eq("orders\\_copy"), any(String[].class));
    }

    @Test
    void rejectsPostgresMismatchedCatalogSchemaAndTableMetadata() throws Exception {
        for (String dimension : new String[]{"catalog", "schema", "table"}) {
            setTableIdentity(source, "catalog".equals(dimension) ? "other_database" : null,
                    "schema".equals(dimension) ? "other_schema" : "public",
                    "table".equals(dimension) ? "other_table" : "orders");
            rejected("ETL_TABLE_NOT_FOUND");
        }
    }

    @Test
    void keepsMysqlCatalogMandatoryForTableMetadata() throws Exception {
        sourceDataSource.setDbType("MYSQL");
        when(source.getMetaData().getDatabaseProductName()).thenReturn("MySQL");
        when(source.getMetaData().getDatabaseMajorVersion()).thenReturn(8);
        for (String catalog : new String[]{null, "other_database"}) {
            setTableIdentity(source, catalog, null, "orders");
            rejected("ETL_TABLE_NOT_FOUND");
        }
        verify(source.getMetaData(), times(2)).getTables(eq("public"), isNull(), eq("orders"), any(String[].class));
    }

    @Test
    void connectionHashBindsCredentialAndConfigurationChanges() {
        String original = EtlJdbcCompiler.configurationHash(sourceDataSource);
        sourceDataSource.setPassword("synthetic-other-encrypted-reference");
        assertNotEquals(original, EtlJdbcCompiler.configurationHash(sourceDataSource));
        sourceDataSource = dataSource(1L);
        sourceDataSource.setHost("different.example.invalid");
        assertNotEquals(original, EtlJdbcCompiler.configurationHash(sourceDataSource));
    }

    @Test
    void narrowingPrecisionAndNullabilityAreRejected() {
        targetColumns.get(1).put("COLUMN_SIZE", 12);
        rejected("ETL_MAPPING_PRECISION_MISMATCH");
    }

    @Test
    void decimalScaleNarrowingIsRejected() {
        targetColumns.get(1).put("DECIMAL_DIGITS", 2);
        rejected("ETL_MAPPING_PRECISION_MISMATCH");
    }

    @Test
    void integerNarrowingIsRejected() {
        targetColumns.get(0).put("DATA_TYPE", Types.INTEGER);
        targetColumns.get(0).put("TYPE_NAME", "int4");
        rejected("ETL_MAPPING_PRECISION_MISMATCH");
    }

    @Test
    void nullableSourceCannotSilentlyBecomeRequired() {
        targetColumns.get(1).put("NULLABLE", DatabaseMetaData.columnNoNulls);
        rejected("ETL_MAPPING_NULLABILITY_MISMATCH");
    }

    @Test
    void unmappedRequiredTargetColumnIsRejected() {
        targetColumns.add(column("required", Types.VARCHAR, "varchar", 20, 0, false));
        rejected("ETL_REQUIRED_TARGET_COLUMN");
    }

    @Test
    void completePrimaryKeyMappingIsRequired() {
        ObjectNode graph = graph();
        ArrayNode mappings = (ArrayNode) graph.path("nodes").get(1).path("config").path("mappings");
        mappings.remove(0);
        assertEquals("ETL_PRIMARY_KEY_MAPPING_REQUIRED", assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(graph)).getCode());
    }

    @Test
    void unsupportedMappedTypesAreRejectedWithoutCoercion() {
        sourceColumns.get(1).put("DATA_TYPE", Types.DOUBLE);
        sourceColumns.get(1).put("TYPE_NAME", "float8");
        rejected("ETL_MAPPING_TYPE_MISMATCH");
    }

    @Test
    void unsupportedUnmappedFieldsDoNotBecomeStringColumns() {
        sourceColumns.add(column("unmapped_json", Types.OTHER, "jsonb", 0, 0, true));
        assertEquals("UNSUPPORTED", compiler.compile(graph()).path("plan").path("source")
                .path("columns").get(2).path("type").asText());
    }

    @Test
    void wrongServerVersionsAndMissingSourcesAreRejected() throws Exception {
        when(source.getMetaData().getDatabaseMajorVersion()).thenReturn(15);
        rejected("ETL_SERVER_CAPABILITY_UNAVAILABLE");
    }

    @Test
    void missingDataSourceDoesNotTryToConnect() throws Exception {
        when(mapper.selectById(1L)).thenReturn(null);
        rejected("ETL_CONNECTION_NOT_FOUND");
        verify(factory, never()).getConnection(any(DataSource.class));
    }

    @Test
    void connectionFailureDoesNotLeakJdbcMessages() throws Exception {
        when(factory.getConnection(sourceDataSource)).thenThrow(new SQLException("synthetic-private-jdbc-diagnostic"));
        EtlJdbcCompiler.CompilationException failure = assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(graph()));
        assertEquals("ETL_JDBC_PREFLIGHT_FAILED", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void predicateIsPreparedAndErrorsRemainSanitized() throws Exception {
        when(source.prepareStatement(anyString())).thenThrow(new SQLException("synthetic-private-predicate"));
        ObjectNode graph = graph();
        ((ObjectNode) graph.path("nodes").get(0).path("config"))
                .put("whereCondition", "amount >= 1 OR amount IS NULL");
        EtlJdbcCompiler.CompilationException failure = assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(graph));
        assertEquals("ETL_SOURCE_QUERY_REJECTED", failure.getCode());
        assertNull(failure.getCause());
    }

    @Test
    void identifierQuotingEscapesTheWholeIdentifier() {
        assertEquals("\"line\"\"items\"", EtlJdbcCompiler.quoted("POSTGRESQL", "line\"items"));
        assertEquals("`line``items`", EtlJdbcCompiler.quoted("MYSQL", "line`items"));
        assertEquals("\"schema.table\"", EtlJdbcCompiler.quoted("POSTGRESQL", "schema.table"));
    }

    @Test
    void fileSnapshotsFreezeOnlyTheAssetAndRealSinkReference() throws Exception {
        when(mapper.selectById(1L)).thenReturn(null);
        for (String format : new String[]{"CSV", "JSON_ARRAY", "NDJSON"}) {
            ObjectNode draft = fileGraph();
            ((ObjectNode) draft.at("/nodes/0/config")).put("format", format);
            ObjectNode before = draft.deepCopy();
            ObjectNode snapshot = compiler.compile(draft);
            assertEquals("file-jdbc-v1", snapshot.get("capabilityVersion").textValue());
            assertEquals(1, snapshot.get("protocolVersion").intValue());
            assertEquals(before, draft);
            assertEquals(before, snapshot.get("definition"));
            assertEquals(1, snapshot.get("connections").size());
            assertEquals(2, snapshot.at("/connections/0/id").intValue());
            assertEquals("datasource:2", snapshot.at("/connections/0/credentialRef").textValue());
            JsonNode frozen = snapshot.at("/plan/source");
            assertEquals(7, frozen.size());
            assertEquals("source", frozen.get("nodeId").textValue());
            assertEquals(format, frozen.get("format").textValue());
            for (Map.Entry<String, Object> entry : assetView().entrySet()) {
                assertEquals(json.valueToTree(entry.getValue()), frozen.get(entry.getKey()));
            }
            assertEquals(draft.at("/nodes/0/config/fields"), frozen.get("fields"));
            assertEquals(snapshot.at("/plan/sink/tableIdentity"), snapshot.at("/targetKeys/0"));
            assertFalse(frozen.has("primaryKeys"));
            assertFalse(frozen.has("columns"));
            assertFalse(frozen.has("connectionId"));
            assertFalse(snapshot.toString().contains("\"root\""));
            assertFalse(snapshot.toString().contains(targetDataSource.getPassword()));
            ((ObjectNode) draft.at("/nodes/0/config/fields/0")).put("name", "changed");
            assertEquals("id", frozen.at("/fields/0/name").textValue());
        }
        verify(mapper, never()).selectById(1L);
        verify(factory, never()).getConnection(sourceDataSource);
        verify(files, never()).bootstrap(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    void fileBindingsAreCheckedBeforeAnyJdbcConnection() throws Exception {
        for (String key : new String[]{"assetId", "sha256", "storageIdentity"}) {
            Map<String, Object> asset = assetView();
            asset.put(key, "invalid-binding");
            when(files.inspect(anyString())).thenReturn(asset);
            rejectedFile("ETL_FILE_BINDING_INVALID", fileGraph());
        }
        Map<String, Object> asset = assetView();
        asset.put("sizeBytes", 0L);
        when(files.inspect(anyString())).thenReturn(asset);
        assertEquals("ETL_INVALID_INTEGER", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(fileGraph())).getCode());
        verifyNoInteractions(factory, mapper);
    }

    @Test
    void fileMappingsRejectMissingGeneratedAndNullableTargets() {
        ObjectNode draft = fileGraph();
        ((ObjectNode) draft.at("/nodes/1/config/mappings/0")).put("source", "missing");
        rejectedFile("ETL_MAPPING_COLUMN_NOT_FOUND", draft);
        targetColumns.get(1).put("IS_GENERATEDCOLUMN", "YES");
        rejectedFile("ETL_GENERATED_COLUMN_UNSUPPORTED", fileGraph());
        targetColumns.get(1).put("IS_GENERATEDCOLUMN", "NO");
        targetColumns.get(1).put("NULLABLE", DatabaseMetaData.columnNoNulls);
        rejectedFile("ETL_MAPPING_NULLABILITY_MISMATCH", fileGraph());
    }

    @Test
    void fileMappingsRejectIntegerDecimalAndLengthNarrowing() {
        targetColumns.set(0, column("id", Types.INTEGER, "int4", 10, 0, false));
        rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", fileGraph());
        targetColumns.set(0, column("id", Types.BIGINT, "int8", 19, 0, false));
        ObjectNode draft = fileGraph();
        ((ObjectNode) draft.at("/nodes/0/config/fields/1")).put("precision", 19);
        rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", draft);
        for (String type : new String[]{"STRING", "BINARY"}) {
            targetColumns.set(1, column("amount", "STRING".equals(type) ? Types.VARCHAR : Types.VARBINARY,
                    "STRING".equals(type) ? "varchar" : "bytea", 16, 0, true));
            draft = fileGraph();
            ObjectNode field = json.createObjectNode().put("name", "amount").put("type", type).put("nullable", true).put("maxLength", 17);
            ((ArrayNode) draft.at("/nodes/0/config/fields")).set(1, field);
            rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", draft);
        }
    }

    @Test
    void fileMappingsRequireTargetKeysAndEveryNonDefaultedColumn() {
        ObjectNode draft = fileGraph();
        ((ArrayNode) draft.at("/nodes/1/config/mappings")).remove(0);
        rejectedFile("ETL_PRIMARY_KEY_MAPPING_REQUIRED", draft);
        targetColumns.add(column("required_value", Types.VARCHAR, "varchar", 30, 0, false));
        rejectedFile("ETL_REQUIRED_TARGET_COLUMN", fileGraph());
        targetColumns.get(2).put("COLUMN_DEF", "synthetic-default");
        assertDoesNotThrow(() -> compiler.compile(fileGraph()));
    }

    @Test
    void fileTemporalMappingsMatchMysqlAndPostgresqlPrecision() throws Exception {
        for (String type : new String[]{"TIME", "DATETIME", "TIMESTAMP"}) {
            for (boolean mysql : new boolean[]{true, false}) {
                setUp();
                temporalEndpoint(target, targetDataSource, targetColumns, "orders_copy", mysql, type, 6);
                ObjectNode draft = fileGraph();
                String logical = type.equals("TIME") ? "TIME" : type.equals("DATETIME") ? "LOCAL_DATETIME" : "INSTANT";
                ObjectNode field = json.createObjectNode().put("name", "amount").put("type", logical)
                        .put("nullable", true).put("fractionalSecondPrecision", 6);
                ((ArrayNode) draft.at("/nodes/0/config/fields")).set(1, field);
                assertDoesNotThrow(() -> compiler.compile(draft));
                field.put("fractionalSecondPrecision", 7);
                rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", draft);
            }
        }
    }

    @Test
    void fileMappingsSupportAllNineLogicalTypesWithoutSourceMetadata() {
        ObjectNode draft = fileGraph();
        ArrayNode fields = (ArrayNode) draft.at("/nodes/0/config/fields");
        ArrayNode mappings = (ArrayNode) draft.at("/nodes/1/config/mappings");
        String[] names = {"flag", "title", "payload", "day", "clock", "local_time", "event_time"};
        String[] types = {"BOOLEAN", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT"};
        String[] sqlNames = {"bool", "varchar", "bytea", "date", "time", "timestamp", "timestamptz"};
        int[] sqlTypes = {Types.BOOLEAN, Types.VARCHAR, Types.VARBINARY, Types.DATE, Types.TIME, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE};
        int[] precisions = {1, 64, 64, 10, 15, 29, 35};
        for (int i = 0; i < names.length; i++) {
            ObjectNode field = fields.addObject().put("name", names[i]).put("type", types[i]).put("nullable", false);
            if (i == 1 || i == 2) field.put("maxLength", 64);
            if (i >= 4) field.put("fractionalSecondPrecision", 6);
            targetColumns.add(column(names[i], sqlTypes[i], sqlNames[i], precisions[i], i >= 4 ? 6 : 0, true));
            mappings.addObject().put("source", names[i]).put("target", names[i]);
        }
        assertEquals(9, compiler.compile(draft).at("/plan/source/fields").size());
        verify(mapper, never()).selectById(1L);
    }

    @Test
    void httpSnapshotsFreezeCanonicalPolicyAndOnlyTheRealSinkReference() throws Exception {
        for (String format : new String[]{"CSV", "JSON_ARRAY", "NDJSON"}) {
            ObjectNode draft = httpGraph();
            ((ObjectNode) draft.at("/nodes/0/config")).put("format", format);
            ObjectNode before = draft.deepCopy();

            ObjectNode snapshot = compiler.compile(draft);

            assertEquals(1, snapshot.get("protocolVersion").intValue());
            assertEquals("http-jdbc-v1", snapshot.get("capabilityVersion").textValue());
            assertEquals(before, draft);
            assertEquals(before, snapshot.get("definition"));
            assertEquals(1, snapshot.get("connections").size());
            assertEquals(2L, snapshot.at("/connections/0/id").longValue());
            assertEquals("datasource:2", snapshot.at("/connections/0/credentialRef").textValue());
            assertEquals(EtlJdbcCompiler.configurationHash(targetDataSource),
                    snapshot.at("/connections/0/configurationHash").textValue());
            JsonNode frozen = snapshot.at("/plan/source");
            assertEquals(9, frozen.size());
            assertEquals(1, frozen.get("maxPages").intValue());
            assertEquals("source", frozen.get("nodeId").textValue());
            assertEquals("https://export.example/exports/orders?batch=1", frozen.get("url").textValue());
            assertEquals("https://export.example/", frozen.get("origin").textValue());
            assertEquals("http-public-v1", frozen.get("policyId").textValue());
            assertEquals(EtlJdbcCompiler.hash("[\"https://export.example/\"]"), frozen.get("policyHash").textValue());
            assertEquals(format, frozen.get("format").textValue());
            assertEquals(67108864L, frozen.get("maxBytes").longValue());
            assertEquals(before.at("/nodes/0/config/fields"), frozen.get("fields"));
            assertFalse(frozen.has("assetId"));
            assertFalse(frozen.has("connectionId"));
            assertFalse(frozen.has("columns"));
            assertFalse(frozen.has("primaryKeys"));
            assertEquals("POSTGRESQL", snapshot.at("/plan/sink/dialect").textValue());
            assertEquals("orders_copy", snapshot.at("/plan/sink/table").textValue());
            assertEquals("id", snapshot.at("/plan/sink/primaryKeys/0").textValue());
            assertEquals("DECIMAL", snapshot.at("/plan/sink/columns/1/type").textValue());
            assertEquals(20, snapshot.at("/plan/sink/columns/1/precision").intValue());
            assertEquals(6, snapshot.at("/plan/sink/columns/1/scale").intValue());
            assertEquals(snapshot.at("/plan/sink/tableIdentity"), snapshot.at("/targetKeys/0"));
            assertFalse(snapshot.toString().contains(targetDataSource.getPassword()));
            assertFalse(snapshot.toString().contains(targetDataSource.getUsername()));
            assertFalse(snapshot.toString().contains(targetDataSource.getHost()));
            ((ObjectNode) draft.at("/nodes/0/config/fields/0")).put("name", "changed");
            assertEquals("id", frozen.at("/fields/0/name").textValue());
        }
        verify(mapper, times(3)).selectById(2L);
        verify(mapper, never()).selectById(1L);
        verify(factory, times(3)).getConnection(targetDataSource);
        verify(factory, never()).getConnection(sourceDataSource);
        verifyNoInteractions(files, source);
    }

    @Test
    void httpOAuthTokenEndpointMustBeAllowedByTheFrozenPolicy() {
        ObjectNode node = (ObjectNode) httpGraph().at("/nodes/0");
        ObjectNode config = (ObjectNode) node.get("config");
        config.put("authType", "OAUTH2").put("secretRef", "secret:global:oauth-cred")
                .put("oauthTokenUrl", "https://other.example/token")
                .put("format", "JSON_ARRAY");
        EtlFlowException rejected = assertThrows(EtlFlowException.class, () -> compiler.inspectHttp(node));
        assertEquals("ETL_HTTP_ORIGIN_NOT_ALLOWED", rejected.getCode());
        verifyNoInteractions(mapper, factory, files);

        config.put("oauthTokenUrl", "https://export.example/token");
        assertEquals("https://export.example/token", compiler.inspectHttp(node).path("oauthTokenUrl").textValue());
    }

    @Test
    void httpSnapshotFreezesConfiguredPageLimit() {
        ObjectNode draft = httpGraph();
        ((ObjectNode) draft.at("/nodes/0/config")).put("maxPages", 3);

        ObjectNode snapshot = compiler.compile(draft);

        assertEquals(3, snapshot.at("/plan/source/maxPages").intValue());
    }

    @Test
    void disabledHttpPolicyRejectsBeforeReadingTargetConfigurationOrOpeningJdbc() {
        compiler = new EtlJdbcCompiler(mapper, factory, gate, files, new EtlHttpPolicy(""));
        ObjectNode draft = httpGraph();
        ((ObjectNode) draft.at("/nodes/0/config")).put("url", "https://export.example/private?token=synthetic-http-secret");

        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> compiler.compile(draft));

        assertEquals("ETL_HTTP_DISABLED", failure.getCode());
        assertEquals(422, failure.getStatus());
        assertEquals(failure.getCode(), failure.getMessage());
        assertFalse(failure.toString().contains("synthetic-http-secret"));
        assertNull(failure.getCause());
        verifyNoInteractions(mapper, factory, files);
    }

    @Test
    void disallowedOrMalformedHttpUrlsRejectBeforeReadingTargetCredentials() {
        String[][] cases = {
                {"https://other.example/export?q=synthetic-http-secret", "ETL_HTTP_ORIGIN_NOT_ALLOWED"},
                {"https://export.example:8443/export?q=synthetic-http-secret", "ETL_HTTP_ORIGIN_NOT_ALLOWED"},
                {"http://export.example/export?q=synthetic-http-secret", "ETL_HTTP_ORIGIN_NOT_ALLOWED"},
                {"https://export.example/export?token=synthetic-http-secret", "ETL_HTTP_URL_INVALID"},
                {"https://user:synthetic-http-secret@export.example/export", "ETL_HTTP_URL_INVALID"},
                {"https://export.example/export#synthetic-http-secret", "ETL_HTTP_URL_INVALID"},
                {"file:///synthetic-http-secret", "ETL_HTTP_URL_INVALID"}
        };
        for (String[] candidate : cases) {
            ObjectNode draft = httpGraph();
            ((ObjectNode) draft.at("/nodes/0/config")).put("url", candidate[0]);
            EtlFlowException failure = assertThrows(EtlFlowException.class, () -> compiler.compile(draft));
            assertEquals(candidate[1], failure.getCode());
            assertEquals(failure.getCode(), failure.getMessage());
            assertFalse(failure.toString().contains("synthetic-http-secret"));
            assertNull(failure.getCause());
        }
        verifyNoInteractions(mapper, factory, files);
    }

    @Test
    void httpConfigurationCannotInjectHeadersAuthenticationProxiesRedirectsOrSourceBindings() {
        for (String key : new String[]{"header", "headers", "auth", "authentication", "authorization", "proxy",
                "redirect", "redirects", "followRedirects", "method", "body", "assetId", "dataSourceId", "password"}) {
            ObjectNode draft = httpGraph();
            ((ObjectNode) draft.at("/nodes/0/config")).put(key, "synthetic-http-private-configuration");
            EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                    () -> compiler.compile(draft));
            assertEquals("ETL_UNKNOWN_FIELD", failure.getCode(), key);
            assertEquals("ETL_UNKNOWN_FIELD", failure.getMessage());
            assertFalse(failure.toString().contains("synthetic-http-private-configuration"));
            assertNull(failure.getCause());
        }
        verifyNoInteractions(mapper, factory, files);
    }

    @Test
    void httpAndFileMappingsShareAllNineLogicalTypesWithoutSourceMetadata() throws Exception {
        ObjectNode http = httpGraph();
        ArrayNode fields = (ArrayNode) http.at("/nodes/0/config/fields");
        ArrayNode mappings = (ArrayNode) http.at("/nodes/1/config/mappings");
        String[] names = {"flag", "title", "payload", "day", "clock", "local_time", "event_time"};
        String[] types = {"BOOLEAN", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT"};
        String[] sqlNames = {"bool", "varchar", "bytea", "date", "time", "timestamp", "timestamptz"};
        int[] sqlTypes = {Types.BOOLEAN, Types.VARCHAR, Types.VARBINARY, Types.DATE, Types.TIME, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE};
        int[] precisions = {1, 64, 64, 10, 15, 29, 35};
        for (int i = 0; i < names.length; i++) {
            ObjectNode field = fields.addObject().put("name", names[i]).put("type", types[i]).put("nullable", false);
            if (i == 1 || i == 2) field.put("maxLength", 64);
            if (i >= 4) field.put("fractionalSecondPrecision", 6);
            targetColumns.add(column(names[i], sqlTypes[i], sqlNames[i], precisions[i], i >= 4 ? 6 : 0, true));
            mappings.addObject().put("source", names[i]).put("target", names[i]);
        }
        ObjectNode file = fileGraph();
        ((ObjectNode) file.at("/nodes/0/config")).set("fields", fields.deepCopy());
        ((ObjectNode) file.at("/nodes/1/config")).set("mappings", mappings.deepCopy());

        ObjectNode httpSnapshot = compiler.compile(http);
        ObjectNode fileSnapshot = compiler.compile(file);

        assertEquals(9, httpSnapshot.at("/plan/source/fields").size());
        assertEquals(fields, httpSnapshot.at("/plan/source/fields"));
        assertEquals(fileSnapshot.at("/plan/source/fields"), httpSnapshot.at("/plan/source/fields"));
        assertEquals(fileSnapshot.at("/plan/sink"), httpSnapshot.at("/plan/sink"));
        assertEquals(fileSnapshot.at("/plan/mappings"), httpSnapshot.at("/plan/mappings"));
        assertEquals(fileSnapshot.path("connections"), httpSnapshot.path("connections"));
        verify(mapper, never()).selectById(1L);
        verify(factory, never()).getConnection(sourceDataSource);
        verify(files, times(1)).inspect("00000000-0000-8000-8000-000000000001");
        verifyNoMoreInteractions(files);
    }

    @Test
    void httpMappingsRejectMissingGeneratedNullableAndIncompatibleTargets() throws Exception {
        for (String mismatch : new String[]{"source", "target", "generated", "nullable", "type"}) {
            setUp();
            ObjectNode draft = httpGraph();
            String expected;
            if ("source".equals(mismatch) || "target".equals(mismatch)) {
                ((ObjectNode) draft.at("/nodes/1/config/mappings/1")).put(mismatch, "missing");
                expected = "ETL_MAPPING_COLUMN_NOT_FOUND";
            } else if ("generated".equals(mismatch)) {
                targetColumns.get(1).put("IS_GENERATEDCOLUMN", "YES");
                expected = "ETL_GENERATED_COLUMN_UNSUPPORTED";
            } else if ("nullable".equals(mismatch)) {
                targetColumns.get(1).put("NULLABLE", DatabaseMetaData.columnNoNulls);
                expected = "ETL_MAPPING_NULLABILITY_MISMATCH";
            } else {
                targetColumns.set(1, column("amount", Types.DOUBLE, "float8", 53, 0, true));
                expected = "ETL_MAPPING_TYPE_MISMATCH";
            }
            rejectedFile(expected, draft);
            verifyNoInteractions(files);
            verify(mapper, never()).selectById(1L);
            verify(factory, never()).getConnection(sourceDataSource);
        }
    }

    @Test
    void httpAndFileMappingsBothRequireEveryTargetKeyAndNonDefaultedColumn() {
        for (ObjectNode draft : new ObjectNode[]{httpGraph(), fileGraph()}) {
            ((ArrayNode) draft.at("/nodes/1/config/mappings")).remove(0);
            rejectedFile("ETL_PRIMARY_KEY_MAPPING_REQUIRED", draft);
        }
        targetColumns.add(column("required_value", Types.VARCHAR, "varchar", 30, 0, false));
        for (ObjectNode draft : new ObjectNode[]{httpGraph(), fileGraph()}) {
            rejectedFile("ETL_REQUIRED_TARGET_COLUMN", draft);
        }
        targetColumns.get(2).put("COLUMN_DEF", "synthetic-default");
        assertDoesNotThrow(() -> compiler.compile(httpGraph()));
        assertDoesNotThrow(() -> compiler.compile(fileGraph()));
    }

    @Test
    void httpAndFileMappingsShareIntegerDecimalAndLengthNarrowingRules() throws Exception {
        for (boolean http : new boolean[]{true, false}) {
            setUp();
            targetColumns.set(0, column("id", Types.INTEGER, "int4", 10, 0, false));
            rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", http ? httpGraph() : fileGraph());
            targetColumns.set(0, column("id", Types.BIGINT, "int8", 19, 0, false));
            ObjectNode decimal = http ? httpGraph() : fileGraph();
            ((ObjectNode) decimal.at("/nodes/0/config/fields/1")).put("precision", 19);
            rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", decimal);
            targetColumns.get(1).put("DECIMAL_DIGITS", 3);
            rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", http ? httpGraph() : fileGraph());
            for (String type : new String[]{"STRING", "BINARY"}) {
                targetColumns.set(1, column("amount", "STRING".equals(type) ? Types.VARCHAR : Types.VARBINARY,
                        "STRING".equals(type) ? "varchar" : "bytea", 16, 0, true));
                ObjectNode draft = http ? httpGraph() : fileGraph();
                ObjectNode field = json.createObjectNode().put("name", "amount").put("type", type)
                        .put("nullable", true).put("maxLength", 17);
                ((ArrayNode) draft.at("/nodes/0/config/fields")).set(1, field);
                rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", draft);
                field.put("maxLength", 16);
                assertDoesNotThrow(() -> compiler.compile(draft));
            }
        }
    }

    @Test
    void httpAndFileTemporalMappingsShareMysqlAndPostgresqlNarrowingRules() throws Exception {
        for (boolean http : new boolean[]{true, false}) {
            for (String type : new String[]{"TIME", "DATETIME", "TIMESTAMP"}) {
                for (boolean mysql : new boolean[]{true, false}) {
                    setUp();
                    temporalEndpoint(target, targetDataSource, targetColumns, "orders_copy", mysql, type, 6);
                    ObjectNode draft = http ? httpGraph() : fileGraph();
                    String logical = "TIME".equals(type) ? "TIME" : "DATETIME".equals(type) ? "LOCAL_DATETIME" : "INSTANT";
                    ObjectNode field = json.createObjectNode().put("name", "amount").put("type", logical)
                            .put("nullable", true).put("fractionalSecondPrecision", 6);
                    ((ArrayNode) draft.at("/nodes/0/config/fields")).set(1, field);
                    assertDoesNotThrow(() -> compiler.compile(draft));
                    field.put("fractionalSecondPrecision", 7);
                    rejectedFile("ETL_MAPPING_PRECISION_MISMATCH", draft);
                }
            }
        }
    }

    private ObjectNode httpGraph() {
        ObjectNode graph = fileGraph();
        ObjectNode source = (ObjectNode) graph.withArray("nodes").get(0);
        source.put("kind", "HTTP_SOURCE");
        ObjectNode config = (ObjectNode) source.get("config");
        config.remove("assetId");
        config.put("url", "HTTPS://EXPORT.EXAMPLE:443/exports/orders?batch=1").put("maxBytes", 67108864L);
        return graph;
    }

    @Test
    void freezesJdbcChainFromRealMetadataAndRecompilesEveryStepWithoutCredentials() {
        ObjectNode graph = sourceChain(false);
        ObjectNode snapshot = compiler.compile(graph);
        assertEquals(2, snapshot.path("protocolVersion").asInt());
        assertEquals("jdbc-chain-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.path("connections").size());
        assertEquals("id >= 2", snapshot.at("/plan/source/whereCondition").asText());
        assertEquals(2, snapshot.at("/plan/steps").size());
        assertEquals("INT64", snapshot.at("/plan/steps/0/inputFields/0/type").asText());
        assertEquals(18, snapshot.at("/plan/steps/0/inputFields/1/precision").asInt());
        assertEquals(4, snapshot.at("/plan/steps/0/inputFields/1/scale").asInt());
        assertEquals(EtlChainPlanner.identityMappings(snapshot.at("/plan/outputFields")), snapshot.at("/plan/mappings"));
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
        assertFalse(snapshot.toString().contains(sourceDataSource.getPassword()));
        assertFalse(snapshot.toString().contains(sourceDataSource.getHost()));
        ((ObjectNode) snapshot.at("/plan/steps/0/inputFields/1")).put("scale", 3);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
    }

    @Test
    void deleteMarkedChecksTheSourceOfTheKeyAtPublishAndWhenReadingOldSnapshots() {
        ObjectNode graph = deleteMarkedGraph();
        ((ArrayNode) graph.at("/nodes/1/config/mappings")).remove(1);
        ObjectNode snapshot = compiler.compile(graph);
        assertEquals("is_deleted", snapshot.at("/plan/source/deleteFlagColumn").textValue());
        assertEquals("is_deleted = TRUE", snapshot.at("/plan/source/whereCondition").textValue());
        assertEquals(1, snapshot.at("/plan/mappings").size());
        assertEquals("id", snapshot.at("/plan/mappings/0/target").textValue());
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));

        ((ObjectNode) graph.at("/nodes/1/config/mappings/0")).put("source", "other_id");
        rejectedFile("ETL_UPSERT_KEY_UNSUPPORTED", graph);

        // Old compilers froze a consistent definition and step even when the identity output hid a substituted key.
        ((ObjectNode) snapshot.at("/definition/nodes/1/config/mappings/0")).put("source", "other_id");
        ((ObjectNode) snapshot.at("/plan/steps/0/config/mappings/0")).put("source", "other_id");
        assertEquals("ETL_UPSERT_KEY_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    void deleteMarkedRejectsDuplicateKeysInBothFrozenTables() {
        ObjectNode snapshot = compiler.compile(deleteMarkedGraph());
        for (String end : new String[]{"source", "sink"}) {
            ((ArrayNode) snapshot.at("/plan/" + end + "/primaryKeys")).add("id");
        }
        assertEquals("ETL_UPSERT_KEY_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    void deleteMarkedRechecksTheFrozenTargetType() {
        ObjectNode snapshot = compiler.compile(deleteMarkedGraph());
        ObjectNode target = (ObjectNode) snapshot.at("/plan/sink/columns/0");
        assertEquals("id", target.path("name").asText());
        target.put("type", "STRING").put("sqlType", Types.VARCHAR).put("typeName", "varchar");
        assertEquals("ETL_MAPPING_TYPE_MISMATCH", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    void deleteMarkedRejectsADroppedKeyRecreatedBeforeAFinalIdentityMap() {
        ObjectNode graph = deleteMarkedGraph();
        ((ObjectNode) graph.at("/nodes/1/config/mappings/0")).put("source", "other_id").put("target", "other_id");
        map(graph, "recreate", "other_id", "id", "amount", "amount");
        map(graph, "final_map", "id", "id", "amount", "amount");
        ((ObjectNode) graph.at("/edges/1")).put("target", "recreate");
        edge(graph, "recreate", "out", "final_map", "in");
        edge(graph, "final_map", "out", "sink", "in");
        rejectedFile("ETL_UPSERT_KEY_UNSUPPORTED", graph);

        // An UPSERT may intentionally take its target key from a business field of a change event.
        ObjectNode changes = (ObjectNode) graph.at("/nodes/0/config");
        changes.remove("deleteFlagColumn");
        changes.remove("whereCondition");
        changes.put("watermarkMode", "APPEND_ONLY").putArray("watermarkColumns").add("id");
        ((ObjectNode) graph.at("/nodes/2/config")).put("writeMode", "UPSERT");
        ObjectNode upsert = compiler.compile(graph);
        assertEquals("id", upsert.at("/plan/source/watermarkColumns/0").textValue());
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(upsert));
    }

    @Test
    void deleteMarkedChecksAllCompositeKeyPartsAndTheFrozenKeyOrder() throws Exception {
        ObjectNode graph = deleteMarkedGraph();
        sourceColumns.add(column("tenant_id", Types.BIGINT, "int8", 19, 0, false));
        targetColumns.add(column("tenant_id", Types.BIGINT, "int8", 19, 0, false));
        Map<String, Object> id = new LinkedHashMap<>();
        id.put("KEY_SEQ", 1);
        id.put("COLUMN_NAME", "id");
        Map<String, Object> tenant = new LinkedHashMap<>();
        tenant.put("KEY_SEQ", 2);
        tenant.put("COLUMN_NAME", "tenant_id");
        for (Connection jdbc : new Connection[]{source, target}) {
            when(jdbc.getMetaData().getPrimaryKeys(anyString(), anyString(), anyString()))
                    .thenAnswer(call -> rows(java.util.Arrays.asList(id, tenant)));
        }
        ObjectNode part = ((ArrayNode) graph.at("/nodes/1/config/mappings")).addObject()
                .put("source", "tenant_id").put("target", "tenant_id");
        ObjectNode snapshot = compiler.compile(graph);
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
        part.put("source", "other_id");
        rejectedFile("ETL_UPSERT_KEY_UNSUPPORTED", graph);
        ((ObjectNode) snapshot.at("/plan/sink")).putArray("primaryKeys").add("tenant_id").add("id");
        assertEquals("ETL_UPSERT_KEY_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    void deleteMarkedRejectsKeyReplacementButAllowsNonKeyDefaultsAndKeyChecks() {
        ObjectNode graph = deleteMarkedGraph();
        ArrayNode rules = node(graph, "defaults", "NULL_POLICY").putArray("fields");
        rules.addObject().put("name", "amount").put("action", "DEFAULT").put("value", 0);
        ObjectNode key = rules.addObject().put("name", "id").put("action", "FAIL");
        ((ObjectNode) graph.at("/edges/1")).put("target", "defaults");
        edge(graph, "defaults", "out", "sink", "in");
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(compiler.compile(graph)));
        key.put("action", "DEFAULT").put("value", 0);
        rejectedFile("ETL_UPSERT_KEY_UNSUPPORTED", graph);

        ((ObjectNode) graph.at("/nodes/3")).put("kind", "TYPE_CAST");
        rules.removeAll().addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        rejectedFile("ETL_UPSERT_KEY_UNSUPPORTED", graph);
    }

    private ObjectNode deleteMarkedGraph() {
        sourceColumns.add(column("is_deleted", Types.BOOLEAN, "bool", 1, 0, false));
        sourceColumns.add(column("other_id", Types.BIGINT, "int8", 19, 0, false));
        ObjectNode graph = graph().put("protocolVersion", 2);
        ((ObjectNode) graph.at("/nodes/0/config")).put("whereCondition", "is_deleted = TRUE")
                .put("deleteFlagColumn", "is_deleted");
        ((ObjectNode) graph.at("/nodes/2/config")).put("writeMode", "DELETE_MARKED");
        return graph;
    }

    @Test
    void freezesHttpChainWithCanonicalPolicyBindingAndOnlyTheSinkConnection() throws Exception {
        ObjectNode snapshot = compiler.compile(sourceChain(true));
        assertEquals("http-chain-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(1, snapshot.path("connections").size());
        assertEquals(2, snapshot.at("/connections/0/id").asLong());
        assertEquals("https://export.example/exports/orders?batch=1", snapshot.at("/plan/source/url").asText());
        assertEquals("https://export.example/", snapshot.at("/plan/source/origin").asText());
        assertEquals("http-public-v1", snapshot.at("/plan/source/policyId").asText());
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
        ((ObjectNode) snapshot.at("/plan/source")).put("maxBytes", 1);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
        verifyNoInteractions(files);
        verify(factory, never()).getConnection(sourceDataSource);
    }

    @Test
    void compiledHttpChainPublishesReadsBackAndAcquiresAValidatedExecutionLease() throws Exception {
        ObjectNode definition = sourceChain(true);
        ObjectNode snapshot = compiler.compile(definition);
        JdbcDataSource storeDataSource = new JdbcDataSource();
        storeDataSource.setURL("jdbc:h2:mem:etl-http-chain-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(storeDataSource);
        JdbcTemplate storeJdbc = new JdbcTemplate(storeDataSource);
        EtlFlowStore store = new EtlFlowStore(storeJdbc, new DataSourceTransactionManager(storeDataSource), json);

        String flowId = (String) store.create(7L, "http-chain-create", "HTTP chain", "", definition).get("id");
        String versionId = (String) store.publish(7L, flowId, 1L, "http-chain-publish", ignored -> snapshot).get("id");
        JsonNode persisted = (JsonNode) store.getVersion(flowId, versionId).get("snapshot");

        assertEquals("http-chain-v1", persisted.path("capabilityVersion").asText());
        assertEquals("source", persisted.at("/plan/source/nodeId").asText());
        assertEquals("https://export.example/exports/orders?batch=1", persisted.at("/plan/source/url").asText());
        assertEquals("HTTPS://EXPORT.EXAMPLE:443/exports/orders?batch=1", persisted.at("/definition/nodes/0/config/url").asText());
        String runId = (String) store.createRun(7L, flowId, versionId, "http-chain-run", () -> {}).get("id");
        store.transitionRun(runId, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(runId, 2L, "STARTING", "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
        assertEquals("RUNNING", store.checkExecutionLease(runId, 2L, (String) store.getRun(runId).get("snapshotHash")).get("status"));
    }

    @Test
    void httpChainSnapshotRejectsTamperedSourceBindingAndUnmodeledUrls() throws Exception {
        ObjectNode definition = sourceChain(true);
        JdbcDataSource storeDataSource = new JdbcDataSource();
        storeDataSource.setURL("jdbc:h2:mem:etl-http-chain-negative-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(storeDataSource);
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(storeDataSource), new DataSourceTransactionManager(storeDataSource), json);
        String flowId = (String) store.create(7L, "http-chain-negative-create", "HTTP chain", "", definition).get("id");
        ObjectNode valid = compiler.compile(definition);
        ObjectNode mismatchedUrl = valid.deepCopy();
        ((ObjectNode) mismatchedUrl.at("/plan/source")).put("url", "https://export.example/other.csv");
        ObjectNode mismatchedNode = valid.deepCopy();
        ((ObjectNode) mismatchedNode.at("/plan/source")).put("nodeId", "sink");
        ObjectNode nestedUrl = valid.deepCopy();
        ((ObjectNode) nestedUrl.path("plan")).putObject("metadata").put("url", "https://export.example/private.csv");

        for (ObjectNode unsafe : new ObjectNode[]{mismatchedUrl, mismatchedNode, nestedUrl}) {
            EtlFlowException failure = assertThrows(EtlFlowException.class, () ->
                    store.publish(7L, flowId, 1L, java.util.UUID.randomUUID().toString(), ignored -> unsafe));
            assertEquals("ETL_UNSAFE_JSON", failure.getCode());
            assertEquals(400, failure.getStatus());
        }
    }

    @Test
    void freezesFileDagWithIndependentInputsAndOneAtomicSinkReservation() throws Exception {
        ObjectNode graph = fileGraph().put("protocolVersion", 2);
        ArrayNode nodes = (ArrayNode) graph.get("nodes");
        nodes.add(((ObjectNode) nodes.get(0)).deepCopy().put("id", "source_b"));
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        ((ObjectNode) graph.at("/edges/0")).put("source", "merge");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "c").put("source", "source").put("sourcePort", "out")
                .put("target", "merge").put("targetPort", "in0");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "d").put("source", "source_b").put("sourcePort", "out")
                .put("target", "merge").put("targetPort", "in1");
        ObjectNode snapshot = compiler.compile(graph);
        assertEquals("file-dag-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.at("/plan/sources").size());
        assertEquals("source", snapshot.at("/plan/sources/0/nodeId").asText());
        assertEquals("source_b", snapshot.at("/plan/sources/1/nodeId").asText());
        assertEquals(1, snapshot.path("connections").size());
        assertEquals(1, snapshot.path("targetKeys").size());
        assertEquals("UNION_ALL", snapshot.at("/plan/steps/0/kind").asText());
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot));
        assertFalse(snapshot.toString().contains(sourceDataSource.getPassword()));
        verify(factory, never()).getConnection(sourceDataSource);
        ((ObjectNode) snapshot.at("/plan/sources/1")).put("nodeId", "source");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
    }

    @Test
    void freezesStringDagWithCapabilityBoundToTheActualOperators() throws Exception {
        ObjectNode graph = fileGraph().put("protocolVersion", 2);
        ((ArrayNode) graph.at("/nodes/0/config/fields")).addObject().put("name", "label").put("type", "STRING")
                .put("nullable", true).put("maxLength", 50);
        ObjectNode normalize = ((ArrayNode) graph.get("nodes")).addObject().put("id", "normalize").put("kind", "STRING");
        normalize.putObject("config").putArray("fields").addObject().put("name", "label").put("action", "UPPER");
        ((ObjectNode) graph.at("/edges/0")).put("target", "normalize");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "normalize_map").put("source", "normalize")
                .put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        assertEquals("file-chain-v1", compiler.compile(fileGraph().put("protocolVersion", 2))
                .path("capabilityVersion").asText());
        for (String action : new String[]{"TRIM", "LOWER", "UPPER"}) {
            ((ObjectNode) normalize.at("/config/fields/0")).put("action", action);
            ObjectNode chain = compiler.compile(graph);
            assertEquals("file-chain-v2", chain.path("capabilityVersion").asText());
            assertEquals(2, chain.path("protocolVersion").asInt());
            assertEquals(1, chain.path("connections").size());
            assertEquals(1, chain.path("targetKeys").size());
            assertEquals("STRING", chain.at("/plan/steps/0/kind").asText());
            assertEquals(action, chain.at("/plan/steps/0/config/fields/0/action").asText());
            assertEquals(chain.at("/plan/steps/0/inputFields"), chain.at("/plan/steps/0/outputFields"));
            assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(chain));
            assertFalse(chain.toString().contains(targetDataSource.getPassword()));
            chain.put("capabilityVersion", "file-chain-v1");
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(chain));
        }
        ArrayNode nodes = (ArrayNode) graph.get("nodes");
        nodes.add(((ObjectNode) nodes.get(0)).deepCopy().put("id", "source_b"));
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        ((ObjectNode) graph.at("/edges/0")).put("source", "merge");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "source_merge").put("source", "source")
                .put("sourcePort", "out").put("target", "merge").put("targetPort", "in0");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "source_b_merge").put("source", "source_b")
                .put("sourcePort", "out").put("target", "merge").put("targetPort", "in1");
        for (String action : new String[]{"TRIM", "LOWER", "UPPER"}) {
            ((ObjectNode) normalize.at("/config/fields/0")).put("action", action);
            ObjectNode snapshot = compiler.compile(graph);
            assertEquals("file-dag-v2", snapshot.path("capabilityVersion").asText());
            assertEquals(2, snapshot.at("/plan/sources").size());
            assertEquals("UNION_ALL", snapshot.at("/plan/steps/0/kind").asText());
            assertEquals("STRING", snapshot.at("/plan/steps/1/kind").asText());
            assertEquals(action, snapshot.at("/plan/steps/1/config/fields/0/action").asText());
            assertEquals(snapshot.at("/plan/steps/1/inputFields"), snapshot.at("/plan/steps/1/outputFields"));
            assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot));
            snapshot.put("capabilityVersion", "file-dag-v1");
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        }
        verify(factory, never()).getConnection(sourceDataSource);
    }

    @Test
    void unsupportedJdbcChainMetadataCannotBeHiddenByAProjection() {
        sourceColumns.add(column("opaque", Types.OTHER, "jsonb", 0, 0, true));
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(sourceChain(false))).getCode());
    }

    private ObjectNode sourceChain(boolean http) {
        ObjectNode graph = http ? httpGraph() : graph();
        graph.put("protocolVersion", 2);
        if (!http) ((ObjectNode) graph.at("/nodes/0/config")).put("whereCondition", "id >= 2");
        ArrayNode nodes = (ArrayNode) graph.get("nodes");
        nodes.addObject().put("id", "filter").put("kind", "FILTER").putObject("config")
                .putObject("predicate").put("op", "GE").put("field", "id").put("value", 2);
        ((ObjectNode) graph.at("/edges/1")).put("target", "filter");
        ((ArrayNode) graph.get("edges")).addObject().put("id", "c").put("source", "filter").put("sourcePort", "out")
                .put("target", "sink").put("targetPort", "in");
        return graph;
    }

    private void rejectedFile(String code, ObjectNode graph) {
        assertEquals(code, assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(graph)).getCode());
    }

    private Map<String, Object> assetView() {
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("assetId", "00000000-0000-8000-8000-000000000001");
        asset.put("sizeBytes", 30L);
        asset.put("sha256", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        asset.put("storageIdentity", "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789");
        return asset;
    }

    @Test void jdbcRejectFreezesBothReservationsAndOnlyAnInspectedInsertTarget() throws Exception {
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        String storage = EtlJdbcCompiler.hash("reject-root");
        when(artifacts.storageIdentity()).thenReturn(storage);
        EtlJdbcCompiler publisher = new EtlJdbcCompiler(mapper, factory, gate, files, httpPolicy, artifacts);
        ObjectNode graph = jdbcRejectGraph();
        ObjectNode snapshot = publisher.compile(graph);
        assertEquals("file-jdbc-quality-reject-v1", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.path("targetKeys").size());
        assertEquals(snapshot.at("/plan/sink/tableIdentity"), snapshot.at("/targetKeys/0"));
        assertEquals(EtlFileOutputContract.targetKey(storage), snapshot.at("/targetKeys/1").textValue());
        assertEquals("orders_copy", snapshot.at("/plan/sink/table").asText());
        assertEquals("INSERT", snapshot.at("/plan/budgets/writeMode").asText());
        assertEquals(2L, snapshot.at("/connections/0/id").longValue());
        assertEquals(snapshot.at("/connections/0/configurationHash"), snapshot.at("/plan/sink/configurationHash"));
        assertEquals(snapshot.at("/plan/source/fields"), snapshot.at("/plan/reject/recordFields"));
        assertEquals(1, snapshot.at("/plan/reject/fieldIndex").intValue());
        assertEquals("REJECT", snapshot.at("/plan/steps/0/config/quality/action").asText());
        verify(factory).getConnection(targetDataSource);
        verify(factory, never()).getConnection(sourceDataSource);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
        EtlRejectSnapshotContract.derive(snapshot, EtlFileOutputTestSupport.RUN, 1, EtlFileOutputTestSupport.hash(snapshot));
        for (String[] drift : new String[][] {{"/plan/sink", "table"}, {"/plan/sink", "tableIdentity"},
                {"/plan/reject", "storageIdentity"}, {"/plan/sink", "configurationHash"},
                {"/plan/mappings/0", "target"}, {"/plan/steps/0/config/quality", "action"}}) {
            ObjectNode changed = snapshot.deepCopy();
            ((ObjectNode) changed.at(drift[0])).put(drift[1], EtlJdbcCompiler.hash("other"));
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlRejectSnapshotContract.derive(changed,
                    EtlFileOutputTestSupport.RUN, 1, EtlFileOutputTestSupport.hash(changed)));
        }
        ((ObjectNode) graph.at("/nodes/2/config")).put("writeMode", "UPSERT");
        assertThrows(EtlGraphContract.ContractException.class, () -> publisher.compile(graph));
        verify(factory, times(1)).getConnection(targetDataSource);
    }

    @Test void jdbcRejectPersistsDefaultInsertAndRetainsBothLocksAcrossUnknownAndRestart() throws Exception {
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        when(artifacts.storageIdentity()).thenReturn(EtlJdbcCompiler.hash("reject-root"));
        EtlJdbcCompiler publisher = new EtlJdbcCompiler(mapper, factory, gate, files, httpPolicy, artifacts);
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:etl-jdbc-reject-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(db);
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "jdbc-reject-create", "JDBC reject", "", jdbcRejectGraph()).get("id");
        String version = (String) store.publish(7L, flow, 1L, "jdbc-reject-publish", publisher::compile).get("id");
        JsonNode snapshot = (JsonNode) store.getVersion(flow, version).get("snapshot");
        assertEquals("file-jdbc-quality-reject-v1", snapshot.path("capabilityVersion").asText());
        assertTrue(snapshot.at("/definition/nodes/2/config/writeMode").isMissingNode());
        assertEquals("INSERT", snapshot.at("/plan/budgets/writeMode").asText());
        String table = snapshot.at("/plan/sink/tableIdentity").textValue();
        String root = EtlFileOutputContract.targetKey(snapshot.at("/plan/reject/storageIdentity").textValue());
        String run = (String) store.createRun(7L, flow, version, "jdbc-reject-run", () -> {}).get("id");
        assertTrue(store.isTargetLocked(table)); assertTrue(store.isTargetLocked(root));
        store.transitionRun(run, 1L, "QUEUED", "STARTING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", EtlFlowStore.OutcomeEvidence.NONE);
        assertEquals("RUNNING", store.checkExecutionLease(run, 2L, (String) store.getRun(run).get("snapshotHash")).get("status"));
        store.transitionRun(run, 2L, "RUNNING", "COMMITTING", EtlFlowStore.OutcomeEvidence.NONE);
        store.transitionRun(run, 2L, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", EtlFlowStore.OutcomeEvidence.NONE);
        EtlFlowStore restarted = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        assertTrue(restarted.isTargetLocked(table)); assertTrue(restarted.isTargetLocked(root));
        assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class,
                () -> restarted.createRun(7L, flow, version, "jdbc-reject-retry", () -> {})).getCode());
    }

    private ObjectNode jdbcRejectGraph() {
        ObjectNode graph = fileGraph().put("protocolVersion", 2);
        ObjectNode guard = ((ObjectNode) graph.at("/nodes/1")).put("kind", "ASSERT").putObject("config");
        guard.putObject("predicate").put("op", "IS_NOT_NULL").put("field", "amount");
        guard.putObject("quality").put("action", "REJECT");
        return graph;
    }

    private ObjectNode fileGraph() {
        ObjectNode graph = graph();
        ObjectNode source = (ObjectNode) graph.withArray("nodes").get(0);
        source.put("kind", "FILE_SOURCE");
        ArrayNode fields = source.putObject("config").put("assetId", "00000000-0000-8000-8000-000000000001")
                .put("format", "CSV").putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 18).put("scale", 4);
        return graph;
    }

    private void rejected(String code) {
        assertEquals(code, assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(graph())).getCode());
    }

    @Test
    void resolvesLogicalReferencesByNameAndFreezesResolvedIds() {
        when(mapper.selectActiveByName("orders")).thenReturn(java.util.Collections.singletonList(sourceDataSource));
        when(mapper.selectActiveByName("target")).thenReturn(java.util.Collections.singletonList(targetDataSource));
        ObjectNode snapshot = compiler.compile(refGraph("orders", "target"));
        assertEquals(1L, snapshot.path("plan").path("source").path("connectionId").asLong());
        assertEquals(2L, snapshot.path("plan").path("sink").path("connectionId").asLong());
        assertEquals("datasource:1", snapshot.path("connections").get(0).path("credentialRef").asText());
        assertEquals("datasource:2", snapshot.path("connections").get(1).path("credentialRef").asText());
        assertEquals(EtlJdbcCompiler.configurationHash(sourceDataSource),
                snapshot.path("plan").path("source").path("configurationHash").asText());
        assertEquals(EtlJdbcCompiler.configurationHash(targetDataSource),
                snapshot.path("plan").path("sink").path("configurationHash").asText());
    }

    @Test
    void missingLogicalReferenceFailsAsBindingMissing() {
        when(mapper.selectActiveByName("missing")).thenReturn(java.util.Collections.emptyList());
        EtlJdbcCompiler.CompilationException failure = assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler.compile(refGraph("missing", "target")));
        assertEquals("ETL_ENVIRONMENT_BINDING_MISSING", failure.getCode());
        assertEquals(422, failure.getStatus());
    }

    @Test
    void logicalReferenceAndLocalIdAreMutuallyExclusive() {
        ObjectNode graph = refGraph("orders", "target");
        ((ObjectNode) graph.withArray("nodes").get(0).path("config")).put("dataSourceId", 1);
        EtlGraphContract.ContractException failure = assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph));
        assertEquals("ETL_ENVIRONMENT_BINDING_AMBIGUOUS", failure.getCode());
    }

    private ObjectNode refGraph(String sourceRef, String sinkRef) {
        ObjectNode graph = graph();
        ((ObjectNode) graph.withArray("nodes").get(0)).putObject("config")
                .put("dataSourceRef", sourceRef).put("schema", "public").put("table", "orders");
        ((ObjectNode) graph.withArray("nodes").get(2)).putObject("config")
                .put("dataSourceRef", sinkRef).put("schema", "public").put("table", "orders_copy");
        return graph;
    }

    private ObjectNode graph() {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "source").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        ArrayNode mappings = nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config")
                .putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "id");
        mappings.addObject().put("source", "amount").put("target", "amount");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "source").put("sourcePort", "out")
                .put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out")
                .put("target", "sink").put("targetPort", "in");
        return graph;
    }

    @Test
    void v7SavesEmptyDraftButPublishesOnlyAfterBindingBothInputsAndBothMappedBranches() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:etl-v7-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(db);
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        EtlEnvironmentProvider env = mock(EtlEnvironmentProvider.class);
        when(env.current()).thenReturn(new EtlEnvironment("dev", "Development"));
        when(gate.isReady()).thenReturn(true);
        MockMvc http = MockMvcBuilders.standaloneSetup(new EtlFlowController(store, compiler, gate, env, mapper))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        ObjectNode empty = json.createObjectNode().put("protocolVersion", 2);
        // Flow designer's unbound UNION starter: draft persistence is not publication.
        for (String id : new String[]{"source_1", "source_2"}) {
            node(empty, id, "JDBC_SOURCE").putNull("dataSourceId").put("schema", "").put("table", "").put("whereCondition", "");
        }
        node(empty, "map_1", "MAP").putArray("mappings");
        node(empty, "map_2", "MAP").putArray("mappings");
        node(empty, "union_1", "UNION_ALL");
        node(empty, "sink_1", "JDBC_SINK").putNull("dataSourceId").put("schema", "").put("table", "")
                .put("writeMode", "INSERT").put("batchSize", 200);
        edge(empty, "source_1", "out", "map_1", "in");
        edge(empty, "source_2", "out", "map_2", "in");
        edge(empty, "map_1", "out", "union_1", "in0");
        edge(empty, "map_2", "out", "union_1", "in1");
        edge(empty, "union_1", "out", "sink_1", "in");
        ObjectNode body = json.createObjectNode().put("name", "Both branches");
        body.set("definition", empty);
        String root = "/etl/flows";
        String id = request(http, post(root).header("Idempotency-Key", "draft-v7"), body, 201).at("/data/id").asText();
        assertFalse(id.isEmpty());
        String path = root + "/" + id;
        assertEquals(empty, request(http, get(path), null, 200).at("/data/definition"));
        ObjectNode revision = json.createObjectNode().put("expectedRevision", 1);
        request(http, post(path + "/publish").header("Idempotency-Key", "incomplete-v7"), revision, 422);
        node(empty, "sink_2", "JDBC_SINK").setAll((ObjectNode) empty.at("/nodes/5/config"));
        edge(empty, "union_1", "out", "sink_2", "in");
        request(http, put(path + "/draft"), body.put("expectedRevision", 1), 200);
        assertEquals(empty, request(http, get(path), null, 200).at("/data/definition"));
        request(http, post(path + "/publish").header("Idempotency-Key", "two-empty-v7"),
                revision.put("expectedRevision", 2), 422);
        assertNull(store.latestVersion(id));
        verifyNoInteractions(factory);

        ObjectNode graph = mappedBranches("JOIN", true);
        body.set("definition", graph);
        request(http, put(path + "/draft"), body.put("expectedRevision", 2), 200);
        assertEquals(graph, request(http, get(path), null, 200).at("/data/definition"));
        JsonNode check = request(http, post(path + "/validate"), revision.put("expectedRevision", 3), 200);
        assertEquals("file-dag-v7", check.at("/data/capabilityVersion").asText());
        http.perform(post(path + "/publish").header("Idempotency-Key", "viewer-v7").requestAttr("role", "VIEWER")
                .requestAttr("userId", 8L).contentType("application/json").content(revision.toString()))
                .andExpect(status().isForbidden());
        assertNull(store.latestVersion(id));
        String version = request(http, post(path + "/publish").header("Idempotency-Key", "bound-v7"),
                revision, 200).at("/data/id").asText();
        assertFalse(version.isEmpty());
        JsonNode snapshot = request(http, get(path + "/versions/" + version), null, 200).at("/data/snapshot");
        EtlDagPlanner.validateSnapshot(snapshot);
        assertEquals(graph, snapshot.get("definition"));
        assertEquals(check.at("/data/plan"), snapshot.get("plan"));
        assertEquals(4, snapshot.path("connections").size());
        assertEquals("id > 0", snapshot.at("/plan/sources/0/whereCondition").asText());
        assertEquals("orderKey", snapshot.at("/plan/steps/2/inputFields/0/name").asText());
        assertEquals("accountKey", snapshot.at("/plan/steps/2/rightFields/0/name").asText());
        assertEquals("joined", snapshot.at("/plan/steps/2/outputFields/1/name").asText());
        assertTrue(snapshot.at("/plan/steps/2/outputFields/1/nullable").asBoolean());
        assertEquals("amount", snapshot.at("/plan/sinks/0/outputFields/1/name").asText());
        assertEquals(1, snapshot.at("/plan/sinks/1/outputFields").size());
        assertEquals("orders_copy", snapshot.at("/plan/sinks/0/table").asText());
        assertEquals("orders_copy", snapshot.at("/plan/sinks/1/table").asText());
        assertNotEquals(snapshot.at("/targetKeys/0"), snapshot.at("/targetKeys/1"));
        assertEquals(200, snapshot.at("/plan/sinks/0/budgets/batchSize").intValue());
        assertEquals("INSERT", snapshot.at("/plan/sinks/0/budgets/writeMode").textValue());
        assertEquals("amount", snapshot.at("/plan/sinks/0/mappings/1/target").textValue());
        // Edits affect the next draft, never the immutable definition or plan of a published version.
        ((ObjectNode) graph.at("/nodes/0/config")).put("whereCondition", "id > 99");
        request(http, put(path + "/draft"), body.put("expectedRevision", 3), 200);
        assertEquals(graph, request(http, get(path), null, 200).at("/data/definition"));
        assertEquals(snapshot, request(http, get(path + "/versions/" + version), null, 200).at("/data/snapshot"));
        ObjectNode altered = snapshot.deepCopy();
        ((ObjectNode) altered.at("/plan/steps/2/rightFields/0")).put("name", "id");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(altered));
        ObjectNode duplicate = snapshot.deepCopy();
        ((ObjectNode) duplicate.at("/plan/sinks/1")).put("tableIdentity", snapshot.at("/targetKeys/0").asText());
        ((ArrayNode) duplicate.get("targetKeys")).set(1, snapshot.at("/targetKeys/0"));
        assertEquals("ETL_MULTI_SINK_DUPLICATE_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagPlanner.validateSnapshot(duplicate)).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LEFT_ROUTE", "INNER", "UNION_ALL"})
    void v7PublishedMultiEndpointRunShowsOnlyReceiptsAndNeverScansForReconciliation(String shape) throws Exception {
        ObjectNode graph = mappedBranches("JOIN", true);
        boolean twoSinks = "LEFT_ROUTE".equals(shape);
        if (!twoSinks) {
            // Keep both independent frozen sources and bind the merged rows directly to one sink.
            ArrayNode nodes = (ArrayNode) graph.get("nodes"), edges = (ArrayNode) graph.get("edges");
            nodes.remove(9);
            nodes.remove(7);
            nodes.remove(5);
            while (edges.size() > 4) edges.remove(edges.size() - 1);
            edge(graph, "merge", "out", "present", "in");
            edge(graph, "present", "out", "sink_a", "in");
            if ("INNER".equals(shape)) {
                ((ObjectNode) nodes.get(4).get("config")).put("type", "INNER");
            } else {
                ((ObjectNode) nodes.get(4)).put("kind", "UNION_ALL").putObject("config");
                ((ObjectNode) edges.get(2)).put("targetPort", "in1");
                ((ObjectNode) edges.get(3)).put("targetPort", "in0");
                ((ArrayNode) nodes.at("/3/config/mappings")).remove(1);
                ((ObjectNode) nodes.at("/3/config/mappings/0")).put("target", "orderKey");
                ((ArrayNode) nodes.at("/5/config/mappings")).remove(1);
            }
        }
        ObjectNode snapshot = compiler.compile(graph);
        assertEquals("file-dag-v7", snapshot.get("capabilityVersion").asText());
        assertEquals(2, snapshot.at("/plan/sources").size());
        assertEquals(twoSinks ? 2 : 1, snapshot.at("/plan/sinks").size());
        JdbcDataSource db = versionDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t_etl_reconcile_report (run_id VARCHAR(64) PRIMARY KEY, "
                + "source_count BIGINT NOT NULL, target_count BIGINT NOT NULL, reject_count BIGINT NOT NULL, "
                + "diff_count BIGINT NOT NULL, status VARCHAR(32) NOT NULL, detail_json TEXT, created_at TIMESTAMP NOT NULL)");
        EtlFlowStore store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "multi", "Multi", "", snapshot.get("definition")).get("id");
        String version = (String) store.publish(7L, flow, 1L, "publish-multi", ignored -> snapshot).get("id");
        String run = (String) store.createRun(7L, flow, version, "run-multi", () -> { }).get("id");
        String hash = (String) store.getRun(run).get("snapshotHash");
        store.transitionRun(run, 1, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2, "STARTING", "RUNNING", NONE);
        store.transitionRun(run, 2, "RUNNING", "COMMITTING", NONE);
        ArrayNode sinks = json.createArrayNode();
        for (JsonNode target : snapshot.at("/plan/sinks")) {
            String name = target.get("nodeId").asText();
            store.recordSinkCommit(run, 2L, hash, name, sinks.size() + 1);
            long n = sinks.isEmpty() ? 7L : 0L;
            sinks.addObject().put("nodeId", name).put("status", "SUCCEEDED").put("code", "NONE")
                    .put("targetState", "COMMITTED").put("readRows", n).put("batchedRows", n)
                    .put("valueBytes", 8 * n).put("elapsedMillis", 2);
        }
        store.transitionRun(run, 2, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        ObjectNode summary = json.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                .put("targetState", "COMMITTED").put("readRows", 7).put("batchedRows", 7)
                .put("valueBytes", 56).put("elapsedMillis", 5);
        store.recordMultiSinkResultObservation(run, 2L, hash, summary, null, sinks);
        clearInvocations(mapper, factory);
        EtlReconcileService service = new EtlReconcileService(jdbc, mapper, factory, store, json);
        EtlRunController controller = new EtlRunController(null, null, gate, null);
        controller.setReconcileService(service);
        MockMvc http = MockMvcBuilders.standaloneSetup(controller,
                new EtlFlowController(store, compiler, gate, mock(EtlEnvironmentProvider.class), mapper)).build();
        String path = "/etl/runs/" + run;
        // A previous automatic ERROR is history until a new reconciliation is actually requested.
        String prior = json.createObjectNode().put("factsVersion", 2).put("executionGeneration", 2)
                .put("snapshotHash", hash).put("runStatus", "SUCCEEDED").put("matched", false)
                .put("error", "RECONCILE_SNAPSHOT_ERROR: ETL_RECONCILE_MULTI_ENDPOINT_UNSUPPORTED").toString();
        jdbc.update("INSERT INTO t_etl_reconcile_report VALUES (?,-1,-1,-1,-1,'ERROR',?,CURRENT_TIMESTAMP)", run, prior);
        String find = "SELECT * FROM t_etl_reconcile_report WHERE run_id=?";
        Map<String, Object> before = jdbc.queryForMap(find, run);
        JsonNode old = request(http, get(path + "/reconciliation"), null, 200).path("data");
        assertEquals("ERROR", old.path("status").asText());
        assertEquals(json.readTree(prior).get("error"), old.at("/detail/error"));
        assertEquals(before, jdbc.queryForMap(find, run));
        // The automatic path, explicit POST and durable GET must give the same bounded interpretation.
        JsonNode automatic = json.valueToTree(service.reconcileRun(run));
        JsonNode posted = request(http, post(path + "/reconciliation"), null, 200).path("data");
        JsonNode loaded = request(http, get(path + "/reconciliation"), null, 200).path("data");
        for (JsonNode report : new JsonNode[]{automatic, posted, loaded}) {
            assertEquals("INCOMPLETE", report.path("status").asText());
            assertEquals("COUNTER_BASED", report.at("/detail/mode").asText());
            assertEquals("COUNTERS_ONLY", report.at("/detail/coverageMode").asText());
            assertEquals("MULTI_ENDPOINT", report.at("/detail/inconclusiveReason").asText());
            assertFalse(report.at("/detail/counterApplicable").asBoolean(true));
            assertFalse(report.path("matched").asBoolean(true));
            assertEquals(2, report.path("executionGeneration").asInt());
            assertEquals(hash, report.path("snapshotHash").asText());
            assertEquals(7, report.path("targetCount").asLong(-1L));
            for (String field : new String[]{"sourceCount", "rejectCount", "counterGap", "diffCount", "checksumMatched"}) {
                assertFalse(report.hasNonNull(field), field);
            }
            assertFalse(report.get("detail").hasNonNull("readRows"));
        }
        JsonNode receipts = request(http, get(path), null, 200).at("/data/sinkReceipts");
        assertEquals(sinks.size(), receipts.size());
        for (int i = 0; i < sinks.size(); i++) {
            JsonNode receipt = receipts.get(i);
            assertEquals(6, receipt.size());
            assertEquals(sinks.get(i).get("nodeId"), receipt.get("nodeId"));
            assertEquals(i + 1, receipt.get("commitOrder").intValue());
            assertEquals("COMMITTED", receipt.path("status").asText());
            assertEquals("COMMITTED", receipt.path("targetState").asText());
            assertEquals(i == 0 ? 7L : 0L, receipt.path("readRows").asLong(-1L));
            assertEquals(i == 0 ? 7L : 0L, receipt.path("batchedRows").asLong(-1L));
        }
        verifyNoInteractions(mapper, factory);
    }

    @Test
    void v7CanLookupThroughAProjectedRightInputAndRejectsUnavailableKeys() throws Exception {
        ObjectNode graph = mappedBranches("LOOKUP", true);
        ObjectNode snapshot = compiler.compile(graph);
        EtlDagPlanner.validateSnapshot(snapshot);
        assertEquals("accountKey", snapshot.at("/plan/steps/2/lookupFields/0/name").asText());
        assertEquals("joined", snapshot.at("/plan/steps/2/outputFields/1/name").asText());
        ((ObjectNode) graph.at("/nodes/4/config/match/0")).put("lookup", "id");
        assertEquals("ETL_JOIN_SCHEMA_CONFLICT", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
    }

    @Test
    void v7ForksOneSourceThenRejoinsThroughIndependentMaps() throws Exception {
        ObjectNode graph = mappedBranches("JOIN", true);
        ((ArrayNode) graph.get("nodes")).remove(1);
        ((ObjectNode) graph.at("/edges/1")).put("source", "a");
        ((ObjectNode) graph.at("/nodes/2/config/mappings/1")).put("source", "amount");
        ObjectNode snapshot = compiler.compile(graph);
        EtlDagPlanner.validateSnapshot(snapshot);
        assertEquals(1, snapshot.at("/plan/sources").size());
        assertEquals("orderKey", snapshot.at("/plan/steps/2/inputFields/0/name").textValue());
        assertEquals("price", snapshot.at("/plan/steps/2/rightFields/1/name").textValue());
    }

    @Test
    void v7AllowsOneOutputOnBothPortsEvenWhenAnotherMergeSuppliesState() {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        node(graph, "src", "JDBC_SOURCE").put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        node(graph, "union", "UNION_ALL");
        ObjectNode join = node(graph, "join", "JOIN").put("type", "INNER");
        join.putArray("keys").addObject().put("left", "id").put("right", "id");
        join.putArray("project").addObject().put("right", "amount").put("as", "fromJoin");
        ObjectNode lookup = node(graph, "lookup", "LOOKUP").put("onMissing", "FAIL");
        lookup.putArray("match").addObject().put("main", "id").put("lookup", "id");
        lookup.putArray("project").addObject().put("lookup", "fromJoin").put("as", "fromLookup");
        map(graph, "project", "id", "id", "fromLookup", "amount");
        node(graph, "sink", "JDBC_SINK").put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy");
        edge(graph, "src", "out", "union", "in0");
        edge(graph, "src", "out", "union", "in1");
        edge(graph, "union", "out", "join", "right");
        edge(graph, "union", "out", "join", "left");
        edge(graph, "join", "out", "lookup", "main");
        edge(graph, "join", "out", "lookup", "lookup");
        edge(graph, "lookup", "out", "project", "in");
        edge(graph, "project", "out", "sink", "in");
        ObjectNode snapshot = compiler.compile(graph);
        EtlDagPlanner.validateSnapshot(snapshot);
        assertEquals("UNION_ALL", snapshot.at("/plan/steps/0/kind").textValue());
        assertEquals("JOIN", snapshot.at("/plan/steps/1/kind").textValue());
        assertEquals("fromJoin", snapshot.at("/plan/steps/2/lookupFields/2/name").textValue());
        assertEquals("fromLookup", snapshot.at("/plan/steps/3/inputFields/3/name").textValue());
        ((ObjectNode) graph.at("/edges/3")).put("targetPort", "right");
        assertEquals("ETL_DUPLICATE_EDGE", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
    }

    @Test
    void v7ChecksPredicateColumnsAndTypedLiteralsOnPublicationAndReplay() throws Exception {
        ObjectNode graph = mappedBranches("JOIN", true);
        ObjectNode sourceConfig = (ObjectNode) graph.at("/nodes/0/config");
        String valid = "(id IN (1, +2, 3) OR amount IS NULL) AND amount BETWEEN -12.34 AND 10";
        sourceConfig.put("whereCondition", valid);
        ObjectNode snapshot = compiler.compile(graph);
        assertEquals(valid, snapshot.at("/plan/sources/0/whereCondition").textValue());
        ((ObjectNode) snapshot.at("/plan/sources/0")).put("whereCondition", "");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        for (String invalid : new String[]{"unknown_column = 1", "id = 'x'", "id = NULL", "id > 1.5",
                "id IN (1, 'x')", "amount BETWEEN -1 AND 1.23456", "id > 1 OR nonexistent IS NULL"}) {
            sourceConfig.put("whereCondition", invalid);
            assertEquals("ETL_PREDICATE_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                    () -> compiler.compile(graph), invalid).getCode());
            ((ObjectNode) snapshot.at("/definition/nodes/0/config")).put("whereCondition", invalid);
            ((ObjectNode) snapshot.at("/plan/sources/0")).put("whereCondition", invalid);
            assertEquals("ETL_PREDICATE_UNSUPPORTED", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlDagPlanner.validateSnapshot(snapshot), invalid).getCode());
        }
    }

    @Test
    void v7RejectsPhysicalCollisionsAcrossIndependentBindings() throws Exception {
        ObjectNode graph = mappedBranches("JOIN", false);
        assertEquals("ETL_MULTI_SINK_DUPLICATE_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
        ((ObjectNode) graph.at("/nodes/9/config")).put("dataSourceId", 1).put("table", "orders");
        assertEquals("ETL_SOURCE_EQUALS_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "case_0", "case_1"})
    void v7UnwiredRouteCanBeSavedButFailsLiveCheckValidationAndPublish(String missing) throws Exception {
        JdbcDataSource db = versionDatabase();
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        EtlEnvironmentProvider env = mock(EtlEnvironmentProvider.class);
        when(env.current()).thenReturn(new EtlEnvironment("dev", "Development"));
        when(gate.isReady()).thenReturn(true);
        MockMvc http = MockMvcBuilders.standaloneSetup(new EtlFlowController(store, compiler, gate, env, mapper),
                        new EtlDraftDiagnosticsController(new EtlPreviewCompiler(compiler, gate), gate))
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        ObjectNode graph = singleBranch();
        ObjectNode route = (ObjectNode) graph.at("/nodes/1/config");
        if ("case_1".equals(missing)) {
            route.withArray("cases").addObject().put("port", missing).putObject("predicate")
                    .put("op", "LT").put("field", "id").put("value", 0);
        } else {
            route.put("defaultPort", "default");
            if ("case_0".equals(missing)) ((ObjectNode) graph.at("/edges/1")).put("sourcePort", "default");
        }
        ObjectNode body = json.createObjectNode().set("definition", graph);
        JsonNode report = request(http, post("/etl/drafts/validate"), body, 200).path("data");
        String flow = request(http, post("/etl/flows").header("Idempotency-Key", "save-route"),
                body.put("name", "Incomplete route"), 201).at("/data/id").asText();
        String path = "/etl/flows/" + flow;
        assertEquals(graph, request(http, get(path), null, 200).at("/data/definition"));
        ObjectNode revision = json.createObjectNode().put("expectedRevision", 1);
        assertAll(missing,
                () -> assertFalse(report.path("valid").asBoolean(true)),
                () -> assertEquals("ETL_INVALID_PORT", report.path("errorCode").textValue()),
                () -> assertEquals("ETL_INVALID_PORT", request(http, post(path + "/validate"), revision, 422)
                        .path("message").textValue()),
                () -> assertEquals("ETL_INVALID_PORT", request(http, post(path + "/publish")
                        .header("Idempotency-Key", "publish-route"), revision, 422).path("message").textValue()),
                () -> assertNull(store.latestVersion(flow)));
    }

    @Test
    void v7RouteCoversDistinctPortsPerNodeNotJustEdgeCounts() {
        ObjectNode graph = singleBranch();
        ObjectNode route = (ObjectNode) graph.at("/nodes/1/config");
        route.put("matchMode", "ALL_MATCH");
        node(graph, "out", "HTTP_SINK").put("url", "https://example.invalid/out");
        edge(graph, "branch", "case_0", "out", "in");
        // Fan-out is valid and an undeclared default remains optional.
        assertEquals(2, compiler.compile(graph).at("/plan/sinks").size());
        route.put("defaultPort", "default");
        assertEquals("ETL_INVALID_PORT", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
        ((ObjectNode) graph.at("/edges/2")).put("sourcePort", "default");
        assertEquals(2, compiler.compile(graph).at("/plan/sinks").size());
        // A second router cannot use the first router's default edge as its own.
        node(graph, "downstream", "ROUTE").setAll(route);
        ((ObjectNode) graph.at("/edges/1")).put("target", "downstream");
        edge(graph, "downstream", "case_0", "sink", "in");
        assertEquals("ETL_INVALID_PORT", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(graph)).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"case_0", "default"})
    void v7OldRouteOrSingleSinkProjectionReplaysButCannotBecomeANewPublication(String port) {
        ObjectNode snapshot = compiler.compile(singleBranch());
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        ((ObjectNode) definition.at("/nodes/1/config")).put("defaultPort", "default");
        ((ObjectNode) snapshot.at("/plan/steps/0/config")).put("defaultPort", "default");
        ((ObjectNode) definition.at("/edges/1")).put("sourcePort", port);
        EtlDagPlanner.validateSnapshot(snapshot);
        JdbcDataSource db = versionDatabase();
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "route-projection", "Projection", "", definition).get("id");
        assertEquals("ETL_INVALID_SNAPSHOT", assertThrows(EtlFlowException.class,
                () -> store.publish(7L, flow, 1L, "republish-route", ignored -> snapshot)).getCode());
        String version = insertVersion(db, flow, snapshot, EtlJdbcCompiler.hash(snapshot.toString()));
        assertTrue(EtlChainPlanner.same(snapshot, (JsonNode) store.getVersion(flow, version).get("snapshot")));
        ((ObjectNode) definition.at("/edges/1")).put("sourcePort", "case_7");
        assertEquals("ETL_INVALID_PORT", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagPlanner.validateSnapshot(snapshot)).getCode());
    }

    @Test
    void v7SameTableHistoryIsReadableButNeverPublishableOrRunnable() {
        // fee1ac8 could publish public.orders -> ROUTE(case_0: id > 0) -> public.orders.
        // Reproduce the original single connection and all matching frozen table bindings.
        ObjectNode snapshot = compiler.compile(singleBranch());
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        JsonNode source = snapshot.at("/plan/sources/0");
        ObjectNode sink = (ObjectNode) snapshot.at("/plan/sinks/0");
        for (String path : new String[]{"/definition/nodes/2/config", "/plan/sinks/0/budgets"}) {
            ((ObjectNode) snapshot.at(path)).put("dataSourceId", 1).put("table", "orders");
        }
        for (String field : new String[]{"connectionId", "configurationHash", "table", "tableIdentity", "columns"}) {
            sink.set(field, source.get(field).deepCopy());
        }
        snapshot.withArray("connections").remove(1);
        snapshot.withArray("targetKeys").set(0, source.get("tableIdentity"));
        assertEquals("ETL_SOURCE_EQUALS_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> compiler.compile(definition)).getCode());
        assertEquals("ETL_SOURCE_EQUALS_TARGET", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlDagPlanner.validateSnapshot(snapshot)).getCode());

        JdbcDataSource db = versionDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(db);
        EtlFlowStore store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "same-table-create", "Historical", "", definition).get("id");
        assertEquals("ETL_INVALID_SNAPSHOT", assertThrows(EtlFlowException.class,
                () -> store.publish(7L, flow, 1L, "same-table-publish", ignored -> snapshot)).getCode());
        String hash = EtlJdbcCompiler.hash(snapshot.toString());
        String version = insertVersion(db, flow, snapshot, hash);
        assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                () -> store.createRun(7L, flow, version, "same-table-run", () -> { })).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock", Integer.class));
        assertAll(() -> assertTrue(EtlChainPlanner.same(snapshot, (JsonNode) store.getVersion(flow, version).get("snapshot"))),
                () -> assertEquals(hash, store.latestVersion(flow).get("snapshotHash")));

        String corruptFlow = (String) store.create(7L, "bad-same-table", "Bad hash", "", definition).get("id");
        String corrupt = insertVersion(db, corruptFlow, snapshot, EtlJdbcCompiler.hash("wrong"));
        assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                () -> store.getVersion(corruptFlow, corrupt)).getCode());
        assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                () -> store.latestVersion(corruptFlow)).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPSERT", "DELETE_MARKED", "watermarkMode", "watermarkColumns", "deleteFlagColumn", "whereCondition"})
    void v7ReadsHistoricalJdbcOptionsWithoutAllowingNewPublicationOrExecution(String option) {
        // fee1ac8 retained incremental options in the definition, writeMode also in budgets,
        // and the trimmed predicate in the frozen scan. Rebuild that shape without relaxing the compiler.
        ObjectNode snapshot = compiler.compile(singleBranch());
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        ObjectNode source = (ObjectNode) definition.at("/nodes/0/config");
        String expected = "ETL_WRITE_MODE_UNAVAILABLE";
        switch (option) {
            case "watermarkMode": source.put(option, "APPEND_ONLY"); expected = "ETL_WATERMARK_KEY_UNSUPPORTED"; break;
            case "watermarkColumns": source.putArray(option).add("id"); expected = "ETL_WATERMARK_KEY_UNSUPPORTED"; break;
            case "deleteFlagColumn": source.put(option, "deleted"); break;
            case "whereCondition":
                source.put(option, "unknown_column = 1");
                ((ObjectNode) snapshot.at("/plan/sources/0")).put(option, "unknown_column = 1");
                expected = "ETL_PREDICATE_UNSUPPORTED";
                break;
            default:
                ((ObjectNode) definition.at("/nodes/2/config")).put("writeMode", option);
                ((ObjectNode) snapshot.at("/plan/sinks/0/budgets")).put("writeMode", option);
        }
        assertEquals(expected, assertThrows(EtlGraphContract.ContractException.class, () -> compiler.compile(definition)).getCode());
        assertEquals(expected, assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot)).getCode());
        JdbcDataSource db = versionDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(db);
        EtlFlowStore store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "legacy-create", "Historical", "", definition).get("id");
        assertEquals("ETL_INVALID_SNAPSHOT", assertThrows(EtlFlowException.class,
                () -> store.publish(7L, flow, 1L, "legacy-publish", ignored -> snapshot)).getCode());
        String hash = EtlJdbcCompiler.hash(snapshot.toString());
        String version = insertVersion(db, flow, snapshot, hash);
        for (Map<String, Object> read : java.util.Arrays.asList(store.getVersion(flow, version), store.latestVersion(flow))) {
            assertEquals(hash, read.get("snapshotHash"));
            assertTrue(EtlChainPlanner.same(snapshot, (JsonNode) read.get("snapshot")));
        }
        assertEquals("ETL_SNAPSHOT_CORRUPT", assertThrows(EtlFlowException.class,
                () -> store.createRun(7L, flow, version, "legacy-run", () -> { })).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hash", "budget", "writeMode", "watermarkColumns", "predicate", "route"})
    void v7HistoryStillRejectsHashAndStructuralCorruption(String field) {
        ObjectNode snapshot = compiler.compile(singleBranch());
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        String mode = "writeMode".equals(field) ? "UNKNOWN" : "UPSERT";
        ((ObjectNode) definition.at("/nodes/2/config")).put("writeMode", mode);
        if (!"budget".equals(field)) ((ObjectNode) snapshot.at("/plan/sinks/0/budgets")).put("writeMode", mode);
        if ("watermarkColumns".equals(field)) ((ObjectNode) definition.at("/nodes/0/config")).put("watermarkColumns", 1);
        if ("predicate".equals(field)) ((ObjectNode) definition.at("/nodes/0/config")).put("whereCondition", "id = 1");
        if ("route".equals(field)) ((ObjectNode) definition.at("/edges/1")).put("sourcePort", "case_7");
        JdbcDataSource db = versionDatabase();
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), json);
        String flow = (String) store.create(7L, "bad-create", "Corrupt", "", definition).get("id");
        String version = insertVersion(db, flow, snapshot, EtlJdbcCompiler.hash("hash".equals(field) ? "bad" : snapshot.toString()));
        for (EtlFlowException error : java.util.Arrays.asList(
                assertThrows(EtlFlowException.class, () -> store.getVersion(flow, version)),
                assertThrows(EtlFlowException.class, () -> store.latestVersion(flow)))) {
            assertEquals(503, error.getStatus());
            assertEquals("ETL_SNAPSHOT_CORRUPT", error.getCode());
        }
    }

    private static JdbcDataSource versionDatabase() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:etl-v7-history-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(db);
        return db;
    }

    private static String insertVersion(JdbcDataSource db, String flow, ObjectNode snapshot, String hash) {
        String version = java.util.UUID.randomUUID().toString();
        assertEquals(1, new JdbcTemplate(db).update("INSERT INTO t_etl_flow_version "
                        + "(id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,snapshot_hash,create_by,create_time) "
                        + "VALUES (?,?,1,1,2,?,?,7,CURRENT_TIMESTAMP)", version, flow, snapshot.toString(), hash));
        return version;
    }

    private ObjectNode singleBranch() {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        node(graph, "src", "JDBC_SOURCE").put("dataSourceId", 1).put("schema", "public").put("table", "orders");
        node(graph, "branch", "ROUTE").put("matchMode", "FIRST_MATCH").putArray("cases").addObject()
                .put("port", "case_0").putObject("predicate").put("op", "GT").put("field", "id").put("value", 0);
        node(graph, "sink", "JDBC_SINK").put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy")
                .put("writeMode", "INSERT");
        edge(graph, "src", "out", "branch", "in");
        edge(graph, "branch", "case_0", "sink", "in");
        return graph;
    }

    private JsonNode request(MockMvc http, MockHttpServletRequestBuilder request, JsonNode body, int expected) throws Exception {
        request.requestAttr("role", "DBA").requestAttr("userId", 7L);
        if (body != null) request.contentType("application/json").content(body.toString());
        return json.readTree(http.perform(request).andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray());
    }

    private ObjectNode mappedBranches(String kind, boolean separateDatabase) throws Exception {
        List<Map<String, Object>> accounts = new ArrayList<>();
        accounts.add(column("id", Types.BIGINT, "int8", 19, 0, false));
        accounts.add(column("balance", Types.NUMERIC, "numeric", 18, 4, false));
        DataSource dimension = dataSource(3L);
        DataSource other = dataSource(4L);
        when(mapper.selectById(3L)).thenReturn(dimension);
        when(mapper.selectById(4L)).thenReturn(other);
        Connection dimensionConnection = connection("accounts", accounts);
        Connection archive = connection("orders_copy", targetColumns);
        if (separateDatabase) {
            when(archive.getCatalog()).thenReturn("archive");
            setTableIdentity(archive, "archive", "public", "orders_copy");
        }
        when(factory.getConnection(dimension)).thenReturn(dimensionConnection);
        when(factory.getConnection(other)).thenReturn(archive);
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        node(graph, "a", "JDBC_SOURCE").put("dataSourceId", 1).put("schema", "public").put("table", "orders")
                .put("whereCondition", " id > 0 ");
        node(graph, "b", "JDBC_SOURCE").put("dataSourceId", 3).put("schema", "public").put("table", "accounts");
        map(graph, "leftMap", "id", "orderKey");
        map(graph, "rightMap", "id", "accountKey", "balance", "price");
        ObjectNode merge = node(graph, "merge", kind);
        boolean lookup = "LOOKUP".equals(kind);
        String first = lookup ? "main" : "left";
        String second = lookup ? "lookup" : "right";
        merge.put(lookup ? "onMissing" : "type", lookup ? "NULL" : "LEFT");
        merge.putArray(lookup ? "match" : "keys").addObject().put(first, "orderKey").put(second, "accountKey");
        merge.putArray("project").addObject().put(second, "price").put("as", "joined");
        node(graph, "branch", "ROUTE").put("defaultPort", "default").putArray("cases").addObject()
                .put("port", "case_0").putObject("predicate").put("op", "IS_NOT_NULL").put("field", "joined");
        map(graph, "present", "orderKey", "id", "joined", "amount");
        map(graph, "missing", "orderKey", "id");
        node(graph, "sink_a", "JDBC_SINK").put("dataSourceId", 2).put("schema", "public").put("table", "orders_copy")
                .put("writeMode", "INSERT").put("batchSize", 200);
        node(graph, "sink_b", "JDBC_SINK").put("dataSourceId", 4).put("schema", "public").put("table", "orders_copy");
        edge(graph, "a", "out", "leftMap", "in");
        edge(graph, "b", "out", "rightMap", "in");
        edge(graph, "rightMap", "out", "merge", second);
        edge(graph, "leftMap", "out", "merge", first);
        edge(graph, "merge", "out", "branch", "in");
        edge(graph, "branch", "case_0", "present", "in");
        edge(graph, "branch", "default", "missing", "in");
        edge(graph, "present", "out", "sink_a", "in");
        edge(graph, "missing", "out", "sink_b", "in");
        return graph;
    }

    private static ObjectNode node(ObjectNode graph, String id, String kind) {
        return graph.withArray("nodes").addObject().put("id", id).put("kind", kind).putObject("config");
    }

    private static void map(ObjectNode graph, String id, String... fields) {
        ArrayNode mappings = node(graph, id, "MAP").putArray("mappings");
        for (int i = 0; i < fields.length; i += 2) {
            mappings.addObject().put("source", fields[i]).put("target", fields[i + 1]);
        }
    }

    private static void edge(ObjectNode graph, String from, String port, String to, String input) {
        ArrayNode edges = graph.withArray("edges");
        edges.addObject().put("id", "edge_" + edges.size()).put("source", from).put("sourcePort", port)
                .put("target", to).put("targetPort", input);
    }

    private void setTableIdentity(Connection connection, String catalog, String schema, String table) throws Exception {
        when(connection.getMetaData().getTables(any(), any(), any(), any(String[].class))).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("TABLE_CAT", catalog);
            row.put("TABLE_SCHEM", schema);
            row.put("TABLE_NAME", table);
            return rows(java.util.Collections.singletonList(row));
        });
    }

    private Connection connection(String table, List<Map<String, Object>> columns) throws Exception {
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
        when(metadata.getTables(anyString(), anyString(), anyString(), any(String[].class))).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("TABLE_CAT", "warehouse");
            row.put("TABLE_SCHEM", "public");
            row.put("TABLE_NAME", table);
            return rows(java.util.Collections.singletonList(row));
        });
        when(metadata.getColumns(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            List<Map<String, Object>> bound = new ArrayList<>();
            for (Map<String, Object> column : columns) {
                Map<String, Object> row = new LinkedHashMap<>(column);
                row.put("TABLE_NAME", table);
                bound.add(row);
            }
            return rows(bound);
        });
        when(metadata.getPrimaryKeys(anyString(), anyString(), anyString())).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("KEY_SEQ", 1);
            row.put("COLUMN_NAME", "id");
            return rows(java.util.Collections.singletonList(row));
        });
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("1", "7311122334");
            return rows(java.util.Collections.singletonList(row));
        });
        PreparedStatement prepared = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        when(prepared.executeQuery()).thenAnswer(call -> rows(new ArrayList<>()));
        return connection;
    }

    private static Map<String, Object> column(String name, int type, String typeName, int precision,
                                               int scale, boolean nullable) {
        Map<String, Object> column = new LinkedHashMap<>();
        column.put("COLUMN_NAME", name);
        column.put("DATA_TYPE", type);
        column.put("TYPE_NAME", typeName);
        column.put("COLUMN_SIZE", precision);
        column.put("DECIMAL_DIGITS", scale);
        column.put("NULLABLE", nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls);
        column.put("IS_AUTOINCREMENT", "NO");
        column.put("IS_GENERATEDCOLUMN", "NO");
        return column;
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

    private static DataSource dataSource(long id) {
        DataSource source = new DataSource();
        source.setId(id);
        source.setDbType("POSTGRESQL");
        source.setHost("synthetic-db.example.invalid");
        source.setPort(5432);
        source.setDbName("warehouse");
        source.setUsername("synthetic-test-user");
        source.setPassword("synthetic-test-encrypted-reference");
        source.setCharset("UTF-8");
        source.setDeleted(0);
        return source;
    }
}
