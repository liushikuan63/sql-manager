package com.sqlmanager.service.validation;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.engine.migration.BatchWriter;
import com.sqlmanager.engine.migration.MigrationContext;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.etl.EtlFlowStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 显式运行。H2 仅存管理台账，迁移写入、校验、修复和提交后读回均在隔离的 PostgreSQL 上。 */
class ValidationPhysicalTargetPgIT {
    private final String schema = "df28_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final DriverManagerDataSource manager = new DriverManagerDataSource("jdbc:h2:mem:" + schema, "sa", "");
    private final JdbcTemplate ledger = new JdbcTemplate(manager);

    @ParameterizedTest
    @CsvSource({"1,1", "2,3", "3,4"})
    void validatesAndRepairsOnlyTheBatchWriterTarget(int checkType, long differences) throws Exception {
        DriverManagerDataSource postgres = isolatedPostgres();
        try (Connection probe = postgres.getConnection(); Connection keepAlive = manager.getConnection()) {
            JdbcTemplate pg = new JdbcTemplate(new SingleConnectionDataSource(probe, true));
            assertEquals("PostgreSQL", probe.getMetaData().getDatabaseProductName());
            assertTrue(probe.getMetaData().getDatabaseMajorVersion() >= 12);
            assertTrue(pg.queryForObject("SELECT current_database()='df28_it' AND current_user=?",
                    Boolean.class, required("DF28_PG_USER")), "unexpected database or role");
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(keepAlive);
            // 服务自行打开、提交和复验连接，使用独占的随机 schema 让各连接看见同一组普通表。
            pg.execute("CREATE SCHEMA " + schema);
            try {
                seedTables(pg, probe);
                assertOriginalTargets(pg);
                exerciseServices(postgres, pg, checkType, differences);
            } finally {
                pg.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private void seedTables(JdbcTemplate pg, Connection writer) throws Exception {
        for (String table : Arrays.asList("source_items", "items", "\"ITEMS\"")) {
            pg.execute("CREATE TABLE " + schema + "." + table + "(id BIGINT PRIMARY KEY, name VARCHAR(20), qty INTEGER)");
        }
        pg.execute("INSERT INTO " + schema + ".source_items VALUES (1,'new',1),(2,'two',2),(3,'three',3)");
        pg.execute("INSERT INTO " + schema + ".\"ITEMS\" VALUES (1,'guard',101),(2,'guard',102),(3,'guard',103)");
        MigrationContext migration = MigrationContext.builder().taskId(1L).destDbType("POSTGRESQL")
                .destSchema(schema).destTable("ITEMS").columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().destColumnName("id").destTypeName("BIGINT").build(),
                        MigrationContext.ColumnMapping.builder().destColumnName("name").destTypeName("VARCHAR").build(),
                        MigrationContext.ColumnMapping.builder().destColumnName("qty").destTypeName("INTEGER").build())).build();
        new BatchWriter().writeBatch(writer, migration, Arrays.asList(
                new Object[]{1L, "old", -1}, new Object[]{9L, "extra", 9}));
    }

    private void exerciseServices(DriverManagerDataSource postgres, JdbcTemplate pg, int checkType, long differences) throws Exception {
        SqlSessionTemplate session = managementSession();
        MigrationTaskMapper tasks = session.getMapper(MigrationTaskMapper.class);
        MigrationProjectMapper projects = session.getMapper(MigrationProjectMapper.class);
        DataSourceMapper sources = session.getMapper(DataSourceMapper.class);
        ValidationReportMapper reports = session.getMapper(ValidationReportMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        when(connections.getConnection(any(DataSource.class))).thenAnswer(call -> postgres.getConnection());
        ValidationJobService jobs = ValidationServiceTestSupport.wire(tasks, projects, sources, reports, connections);
        MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        ValidationRepairGuard guard = new ValidationRepairGuard(ledger, gate);
        EtlAdmissionGuard admission = new EtlAdmissionGuard(mock(EtlFlowStore.class), ledger, gate, guard);
        ValidationRepairService repairs = new ValidationRepairService(ledger, new DataSourceTransactionManager(manager),
                gate, tasks, projects, sources, reports, connections, json, jobs, admission, guard,
                new ValidationRepairSnapshot(metadata, json));
        jobs.initialize();
        try {
            Result<?> submitted = jobs.submit(1L, Collections.singletonMap("checkType", checkType));
            assertEquals(0, submitted.getCode(), submitted.getMessageKey());
            Long reportId = (Long) ((Map<?, ?>) submitted.getData()).get("reportId");
            ValidationReportView report = jobs.detail(reportId);
            assertEquals("SUCCEEDED", report.getStatus());
            assertEquals(checkType, report.getCheckType());
            assertEquals(2, report.getResult());
            assertEquals(3L, report.getSrcCount());
            assertEquals(2L, report.getDestCount());
            assertEquals(differences, report.getDiffCount());
            Map<?, ?> target = (Map<?, ?>) report.getScope().get("target");
            assertEquals(schema, target.get("schema"));
            assertEquals("items", target.get("table"));
            assertEquals(schema, target.get("configuredSchema"));
            assertEquals("ITEMS", target.get("configuredTable"));

            assertOldReportBlocked(repairs, reports, reportId);
            ValidationRepairView preview = repairs.preview(reportId, 7L);
            assertEquals("PREVIEWED", preview.getStatus());
            assertEquals(4, preview.getChanges().size());
            assertOriginalTargets(pg);
            ValidationRepairView result = repairs.apply(preview.getId(), 7L, true);
            assertEquals("SUCCEEDED", result.getStatus());
            assertEquals("COMMITTED", result.getTargetState());
            assertEquals("MATCH", result.getResult().get("verification"));
            assertEquals(Arrays.asList("1:new:1", "2:two:2", "3:three:3"), rows(pg, "items"));
            assertEquals(rows(pg, "items"), rows(pg, "source_items"));
            assertUppercaseTwin(pg);
            assertEquals("ITEMS", tasks.selectById(1L).getDestTable());
        } finally {
            jobs.shutdown();
        }
    }

    private void assertOldReportBlocked(ValidationRepairService repairs, ValidationReportMapper reports, Long reportId) throws Exception {
        // 旧报告只有配置表名，无法证明校验读过迁移实际写入的对象。
        ValidationReport old = reports.selectById(reportId);
        ObjectNode envelope = (ObjectNode) json.readTree(old.getDiffDetail());
        ObjectNode target = (ObjectNode) envelope.at("/scope/target");
        target.put("table", "ITEMS");
        target.remove(Arrays.asList("configuredTable", "configuredSchema"));
        old.setId(null);
        old.setDiffDetail(json.writeValueAsString(envelope));
        assertEquals(1, reports.insert(old));
        ValidationRepairException failure = assertThrows(ValidationRepairException.class, () -> repairs.preview(old.getId(), 7L));
        assertEquals(422, failure.getStatus());
        assertEquals("validation.repairFlow.reportUnsupported", failure.getMessageKey());
        assertEquals(0, ledger.queryForObject("SELECT COUNT(*) FROM t_validation_repair", Integer.class));
    }

    private SqlSessionTemplate managementSession() throws Exception {
        for (long id : new long[]{21L, 22L}) {
            ledger.update("INSERT INTO t_data_source(id,name,db_type,host,port,db_name,username,password,charset,create_by) "
                    + "VALUES(?,?,'POSTGRESQL','127.0.0.1',?,'df28_it','fixture','fixture','UTF8',7)",
                    id, "endpoint" + id, Integer.parseInt(required("DF28_PG_PORT")));
        }
        ledger.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by) VALUES(11,'physical',21,22,7)");
        ledger.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,migrate_mode,execution_generation) "
                + "VALUES(1,11,?,'source_items',?,'ITEMS',3,2,0)", schema, schema);
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(manager);
        bean.setConfiguration(config);
        SqlSessionTemplate session = new SqlSessionTemplate(bean.getObject());
        config.addMapper(MigrationTaskMapper.class);
        config.addMapper(MigrationProjectMapper.class);
        config.addMapper(DataSourceMapper.class);
        config.addMapper(ValidationReportMapper.class);
        return session;
    }

    private void assertOriginalTargets(JdbcTemplate pg) {
        assertEquals(Arrays.asList("1:old:-1", "9:extra:9"), rows(pg, "items"));
        assertUppercaseTwin(pg);
    }

    private void assertUppercaseTwin(JdbcTemplate pg) {
        assertEquals(Arrays.asList("1:guard:101", "2:guard:102", "3:guard:103"), rows(pg, "\"ITEMS\""));
    }

    private List<String> rows(JdbcTemplate pg, String table) {
        return pg.queryForList("SELECT id || ':' || name || ':' || qty FROM " + schema + "." + table + " ORDER BY id", String.class);
    }

    private static DriverManagerDataSource isolatedPostgres() {
        assertTrue(required("DF28_PG_CONTAINER").matches("df28-[A-Za-z0-9][A-Za-z0-9_.-]*"), "df28- container required");
        assertEquals("df28_it", required("DF28_PG_DATABASE"));
        String port = required("DF28_PG_PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535, "high loopback port required");
        DriverManagerDataSource postgres = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + port + "/df28_it?connectTimeout=5&socketTimeout=30",
                required("DF28_PG_USER"), required("DF28_PG_PASSWORD"));
        Properties settings = new Properties();
        settings.setProperty("options", "-c lock_timeout=3s -c statement_timeout=10s");
        postgres.setConnectionProperties(settings);
        return postgres;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.trim().isEmpty(), name + " required");
        return value;
    }
}
