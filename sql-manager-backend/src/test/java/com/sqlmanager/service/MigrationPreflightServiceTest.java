package com.sqlmanager.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.I18nConfig;
import com.sqlmanager.controller.MigrationPreflightController;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.typemapping.TypeExpressionParser;
import com.sqlmanager.engine.typemapping.TypeMappingEngineImpl;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.TypeMappingMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MigrationPreflightServiceTest {
    private String url;
    private final DataSourceMapper sources = mock(DataSourceMapper.class);
    private final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
    private final MetadataExtractor extractor = mock(MetadataExtractor.class);
    private final MigrationDestinationPlanner destinations = mock(MigrationDestinationPlanner.class);
    private final DataSource source = source(1L, "source");
    private final DataSource target = source(2L, "target");
    private TableMeta sourceTable;
    private MigrationPreflightService service;
    private TargetTablePlanner planner;

    @BeforeEach
    void setup() throws Exception {
        url = "jdbc:h2:mem:m3_preflight_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url)) {
            connection.createStatement().execute("CREATE SCHEMA src_a");
            connection.createStatement().execute("CREATE SCHEMA src_b");
            connection.createStatement().execute("CREATE SCHEMA dst_a");
            connection.createStatement().execute("CREATE SCHEMA dst_b");
            connection.createStatement().execute("CREATE TABLE src_a.orders(id INT PRIMARY KEY,state VARCHAR(20),created_at TIMESTAMP)");
            connection.createStatement().execute("CREATE TABLE src_b.orders(id INT PRIMARY KEY,state VARCHAR(20),created_at TIMESTAMP)");
        }
        when(sources.selectById(1L)).thenReturn(source);
        when(sources.selectById(2L)).thenReturn(target);
        when(connections.getConnection(any())).thenAnswer(invocation -> DriverManager.getConnection(url));
        when(destinations.occupied(target)).thenAnswer(invocation -> new HashSet<>());
        sourceTable = table(true);
        when(extractor.extractFullTable(any(), anyString(), anyString())).thenAnswer(invocation -> sourceTable);
        MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        when(metadata.isSupported("POSTGRESQL")).thenReturn(true);
        when(metadata.getExtractor("POSTGRESQL")).thenReturn(extractor);
        TypeMappingMapper mappings = mock(TypeMappingMapper.class);
        when(mappings.selectList(isNull())).thenReturn(Collections.emptyList());
        TypeMappingEngineImpl engine = new TypeMappingEngineImpl();
        ReflectionTestUtils.setField(engine, "typeMappingMapper", mappings);
        ReflectionTestUtils.setField(engine, "expressionParser", new TypeExpressionParser());
        engine.init();
        planner = spy(new TargetTablePlanner());
        ReflectionTestUtils.setField(planner, "typeMappingEngine", engine);
        DDLGeneratorFactory ddl = mock(DDLGeneratorFactory.class);
        when(ddl.isSupported("POSTGRESQL")).thenReturn(true);
        when(ddl.getGenerator("POSTGRESQL")).thenReturn(new PostgreSQLDDLGenerator());
        service = new MigrationPreflightService(sources, connections, metadata, planner, ddl,
                new ProjectDependencyPlanner(), destinations, new ObjectMapper());
    }

    @AfterEach
    void resetRequestLocale() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    void liveReadOnlyEntryChecksScopeAndGeneratesTheSameMappedDdlWithoutCreatingTargetTables() throws Exception {
        MigrationConfiguration config = configuration();
        config.getTasks().get(0).setWhereCondition("state = 'READY' OR state = 'DONE'");
        config.getTasks().get(0).setTimeField("created_at");
        config.getTasks().get(0).setTimeStart("2026-01-01 00:00:00");

        MigrationPreflightService.Report report = service.inspect(config);

        assertTrue(report.isValid(), report.toString());
        assertTrue(report.getTables().get(0).getSourcePredicate().contains("(state = 'READY' OR state = 'DONE')"));
        assertTrue(report.getTables().get(0).getSourcePredicate().contains("created_at"));
        assertTrue(report.getTables().get(0).getDdl().contains("\"dst_a\".\"orders\""));
        assertTrue(report.getChecks().stream().anyMatch(check -> "writePermissions".equals(check.getCode()) && "UNKNOWN".equals(check.getStatus())));
        try (Connection connection = DriverManager.getConnection(url)) {
            java.sql.ResultSet result = connection.createStatement().executeQuery(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='dst_a'");
            assertTrue(result.next()); assertEquals(0, result.getInt(1));
        }
        assertNull(config.getProject().getSrcSchema(), "inspection must not mutate caller-owned input");
    }

    @Test
    void probeRequiresTheSelectedUppercaseSourceEvenWhenItsLowercaseTwinExists() throws Exception {
        MigrationConfiguration config = configuration();
        MigrationConfiguration.Task task = config.getTasks().get(0);
        task.setSrcSchema("SRC_A");
        task.setSrcTable("ORDERS");
        sourceTable.setSchemaName("SRC_A");
        sourceTable.setTableName("ORDERS");
        assertFalse(service.inspect(config).isValid());

        try (Connection connection = DriverManager.getConnection(url);
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"SRC_A\"");
            statement.execute("CREATE TABLE \"SRC_A\".\"ORDERS\"(id INT PRIMARY KEY, state VARCHAR(20), \"CREATED_AT\" TIMESTAMP)");
        }
        sourceTable.getColumns().get(2).setColumnName("CREATED_AT");
        task.setTimeField("CREATED_AT");
        task.setTimeStart("2026-01-01 00:00:00");
        MigrationPreflightService.Report report = service.inspect(config);
        assertTrue(report.isValid(), report.toString());
        assertTrue(report.getTables().get(0).getSourcePredicate().contains("\"CREATED_AT\""));
    }

    @Test
    void explicitDifferentTargetSchemasAllowSameNamedSourceTablesButSameTargetIsRejected() {
        MigrationConfiguration config = configuration();
        MigrationConfiguration.Task second = task("src_b", "dst_b");
        config.setTasks(Arrays.asList(config.getTasks().get(0), second));
        assertTrue(service.inspect(config).isValid());
        second.setDestSchema("dst_a");
        MigrationPreflightService.Report rejected = service.inspect(config);
        assertFalse(rejected.isValid());
        assertTrue(rejected.getTables().get(1).getChecks().stream().anyMatch(check -> "targetConflict".equals(check.getCode()) && "FAILED".equals(check.getStatus())));
    }

    @Test
    void dataModeRequiresAStableCursorWhileStructureOnlyDoesNot() {
        sourceTable = table(false);
        MigrationConfiguration config = configuration();
        assertFalse(service.inspect(config).isValid());
        config.getTasks().get(0).setMigrateMode(1);
        assertTrue(service.inspect(config).isValid());
    }

    @Test
    void missingSchemaAndInvalidTimeColumnCannotPassOrChangeTheRequestedScope() {
        MigrationConfiguration config = configuration();
        config.getTasks().get(0).setDestSchema("missing");
        assertFalse(service.inspect(config).isValid());
        config.getTasks().get(0).setDestSchema("dst_a");
        config.getTasks().get(0).setTimeField("missing_time");
        config.getTasks().get(0).setTimeEnd("2026-12-01 00:00:00");
        MigrationPreflightService.Report rejected = service.inspect(config);
        assertFalse(rejected.isValid());
        assertEquals("missing_time", rejected.getConfiguration().getTasks().get(0).getTimeField());
    }

    @Test
    void optionalIntervalDefaultsToZeroAndParticipatesInThePlanWhenPositive() throws Exception {
        MigrationConfiguration config = configuration();
        MigrationPreflightService.Report original = service.inspect(config);
        assertEquals(0, original.getConfiguration().getTasks().get(0).entity(null).getBatchIntervalMs());
        ObjectMapper json = new ObjectMapper();
        MigrationConfiguration.Task task = config.getTasks().get(0);
        json.readerForUpdating(task).readValue("{\"batchIntervalMs\":0}");
        assertEquals(original.getPlanHash(), service.inspect(config).getPlanHash());
        json.readerForUpdating(task).readValue("{\"batchIntervalMs\":2147483647}");
        MigrationPreflightService.Report delayed = service.inspect(config);
        assertTrue(delayed.isValid());
        assertNotEquals(original.getPlanHash(), delayed.getPlanHash());
        assertEquals(Integer.MAX_VALUE, delayed.getConfiguration().getTasks().get(0).entity(null).getBatchIntervalMs());
        json.readerForUpdating(task).readValue("{\"batchIntervalMs\":-1}");
        assertEquals(400, assertThrows(MigrationPreflightService.Problem.class, () -> service.normalize(config)).getStatus());
    }

    @Test
    void batchIntervalMustBeAnIntegerTokenWithinRange() {
        ObjectMapper json = new ObjectMapper();
        for (String invalid : Arrays.asList("null", "false", "1.2", "\"25\"", "2147483648")) {
            assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class, () ->
                    json.readValue("{\"batchIntervalMs\":" + invalid + "}", MigrationConfiguration.Task.class), invalid);
        }
    }

    @Test
    void rowEstimatesAndDataChangesDoNotInvalidatePlanButMetadataMappingAndConnectionConfigurationDo() throws Exception {
        MigrationConfiguration config = configuration();
        String original = service.inspect(config).getPlanHash();
        sourceTable.setEstimatedRowCount(98237L);
        try (Connection connection = DriverManager.getConnection(url)) {
            connection.createStatement().execute("INSERT INTO src_a.orders VALUES(1,'READY',CURRENT_TIMESTAMP)");
        }
        assertEquals(original, service.inspect(config).getPlanHash());
        config.getTasks().get(0).setDestSchema("dst_b");
        assertNotEquals(original, service.inspect(config).getPlanHash());
        config.getTasks().get(0).setDestSchema("dst_a");
        source.setHost("changed-host");
        assertNotEquals(original, service.inspect(config).getPlanHash());
        source.setHost("source");
        sourceTable.getColumns().get(1).setCharMaxLength(50);
        assertNotEquals(original, service.inspect(config).getPlanHash());
    }

    @Test
    void incompleteMetadataAndConnectionFailureCannotBecomeSuccessfulChecks() throws Exception {
        when(extractor.extractFullTable(any(), anyString(), anyString())).thenThrow(new IllegalStateException("metadata unavailable"));
        assertFalse(service.inspect(configuration()).isValid());
        when(connections.getConnection(source)).thenThrow(new java.sql.SQLException("offline"));
        MigrationPreflightService.Problem problem = assertThrows(MigrationPreflightService.Problem.class, () -> service.inspect(configuration()));
        assertEquals(503, problem.getStatus());
    }

    @Test
    void preflightDetailsFollowTheRequestLanguageAndDoNotChangeThePlanIdentity() {
        MigrationPreflightController controller = new MigrationPreflightController(service, mock(MigrationCreationService.class),
                new MigrationProjectScope(new ProjectAccessService(null), null),
                new I18nMessageService(new I18nConfig().messageSource()));
        LocaleContextHolder.setLocale(Locale.US);
        MigrationPreflightService.Report english = (MigrationPreflightService.Report) controller.preflight(configuration(), 7L, "ADMIN").getData();
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        MigrationPreflightService.Report chinese = (MigrationPreflightService.Report) controller.preflight(configuration(), 7L, "ADMIN").getData();

        assertEquals(chinese.getPlanHash(), english.getPlanHash());
        assertEquals("Source and target connections were established.", english.getChecks().stream()
                .filter(check -> "connections".equals(check.getCode())).findFirst().get().getDetail());
        assertEquals("源和目标连接已实际建立", chinese.getChecks().stream()
                .filter(check -> "connections".equals(check.getCode())).findFirst().get().getDetail());
        assertTrue(english.getTables().get(0).getChecks().stream().allMatch(check -> !check.getDetail().matches(".*[\\u4E00-\\u9FFF].*")));
    }

    @Test
    void reusingAnExistingTablePlansDataConversionsWithoutCreateTableRestrictions() throws Exception {
        try (Connection connection = DriverManager.getConnection(url)) {
            connection.createStatement().execute("CREATE TABLE dst_a.orders(id INT PRIMARY KEY,state VARCHAR(20),created_at TIMESTAMP)");
        }
        MigrationConfiguration config = configuration();
        config.getProject().setCreateTableStrategy(3);

        assertTrue(service.inspect(config).isValid());
        verify(planner).plan(eq("POSTGRESQL"), eq("POSTGRESQL"), any(), eq("dst_a"), eq("orders"), eq(false), eq(true));
    }

    private MigrationConfiguration configuration() {
        MigrationConfiguration config = new MigrationConfiguration();
        MigrationConfiguration.Project project = new MigrationConfiguration.Project();
        project.setName("migration"); project.setSrcSourceId(1L); project.setDestSourceId(2L);
        config.setProject(project); config.setTasks(Collections.singletonList(task("src_a", "dst_a")));
        return config;
    }

    private MigrationConfiguration.Task task(String source, String target) {
        MigrationConfiguration.Task task = new MigrationConfiguration.Task();
        task.setSrcSchema(source); task.setSrcTable("orders"); task.setDestSchema(target); task.setDestTable("orders");
        return task;
    }

    private TableMeta table(boolean primaryKey) {
        return TableMeta.builder().schemaName("src_a").tableName("orders").columns(Arrays.asList(
                ColumnMeta.builder().columnName("id").jdbcType(Types.INTEGER).originalTypeName("int4").precision(10).scale(0).primaryKey(primaryKey).build(),
                ColumnMeta.builder().columnName("state").jdbcType(Types.VARCHAR).originalTypeName("varchar").charMaxLength(20).nullable(true).build(),
                ColumnMeta.builder().columnName("created_at").jdbcType(Types.TIMESTAMP).originalTypeName("timestamp").nullable(true).build()))
                .primaryKey(primaryKey ? TableMeta.PrimaryKeyMeta.builder().columnNames(Collections.singletonList("id")).build() : null).build();
    }

    private static DataSource source(Long id, String host) {
        DataSource source = new DataSource(); source.setId(id); source.setHost(host); source.setDbType("POSTGRESQL");
        source.setDbName("migration"); source.setPort(5432); return source;
    }
}
