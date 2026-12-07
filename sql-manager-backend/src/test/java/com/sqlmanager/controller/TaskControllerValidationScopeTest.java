package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.validation.RowCountValidator;
import com.sqlmanager.entity.*;
import com.sqlmanager.mapper.*;
import com.sqlmanager.service.validation.ValidationJobService;
import com.sqlmanager.service.validation.ValidationServiceTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TaskControllerValidationScopeTest {

    @Test
    void countsThePersistedSourceWindowAgainstTheWholeTarget() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceSql("INSERT INTO records VALUES (1,'READY',TIMESTAMP '2025-01-01 00:00:00','old')");
            f.sourceSql("INSERT INTO records VALUES (2,'READY',TIMESTAMP '2026-01-02 00:00:00','new')");
            f.sourceSql("INSERT INTO records VALUES (3,'OTHER',TIMESTAMP '2026-01-02 00:00:00','other')");
            f.targetSql("INSERT INTO records VALUES (2,'READY',TIMESTAMP '2026-01-02 00:00:00','new')");
            f.task.setWhereCondition("state = 'READY'");
            f.task.setTimeField("created_at");
            f.task.setTimeStart("2026-01-01 00:00:00");

            Result<?> response = f.controller.validate(71L, Collections.singletonMap("checkTypes", Collections.singletonList(1)));

            assertEquals(0, response.getCode());
            Map<?, ?> data = (Map<?, ?>) response.getData();
            assertEquals("一致", data.get("result"));
            assertEquals(1L, data.get("srcCount"));
            assertEquals(1L, data.get("destCount"));
        }
    }

    @Test
    void requestedKeySetStrategyFindsDifferentKeysAtTheSameCount() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceSql("INSERT INTO records VALUES (1,'READY',NULL,'same')");
            f.targetSql("INSERT INTO records VALUES (2,'READY',NULL,'same')");

            Result<?> response = f.controller.validate(71L, Collections.singletonMap("checkType", 2));

            assertEquals(0, response.getCode());
            Map<?, ?> data = (Map<?, ?>) response.getData();
            assertEquals(2, data.get("checkType"));
            assertEquals("不一致", data.get("result"));
            assertEquals(2L, data.get("diffCount"));
        }
    }

    @Test
    void requestedLeadingSampleStrategyChecksNonKeyFields() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceSql("INSERT INTO records VALUES (1,'READY',NULL,'source value')");
            f.targetSql("INSERT INTO records VALUES (1,'READY',NULL,'target value')");

            Result<?> response = f.controller.validate(71L, Collections.singletonMap("checkType", 3));

            assertEquals(0, response.getCode());
            Map<?, ?> data = (Map<?, ?>) response.getData();
            assertEquals(3, data.get("checkType"));
            assertEquals("不一致", data.get("result"));
            assertEquals(1L, data.get("diffCount"));
        }
    }

    @Test
    void sourceOrConditionStaysParenthesizedBeforeTheTimeWindow() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceSql("INSERT INTO records VALUES (1,'READY',TIMESTAMP '2025-01-01 00:00:00','old')");
            f.sourceSql("INSERT INTO records VALUES (2,'DONE',TIMESTAMP '2026-01-02 00:00:00','new')");
            f.targetSql("INSERT INTO records VALUES (2,'DONE',TIMESTAMP '2026-01-02 00:00:00','new')");
            f.task.setWhereCondition("state = 'READY' OR state = 'DONE'");
            f.task.setTimeField("created_at"); f.task.setTimeStart("2026-01-01 00:00:00");

            Result<?> response = f.controller.validate(71L, null);

            assertEquals(0, response.getCode());
            assertEquals(1L, ((Map<?, ?>) response.getData()).get("srcCount"));
            assertEquals("一致", ((Map<?, ?>) response.getData()).get("result"));
        }
    }

    @Test
    void reverseKeyLookupDoesNotAcceptSourceRowsOutsideTheMigratedSubset() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceSql("INSERT INTO records VALUES (1,'READY',NULL,'included'),(2,'OTHER',NULL,'excluded')");
            f.targetSql("INSERT INTO records VALUES (1,'READY',NULL,'included'),(2,'OTHER',NULL,'excluded')");
            f.task.setWhereCondition("state = 'READY'");

            Result<?> response = f.controller.validate(71L, Collections.singletonMap("checkType", 2));

            assertEquals(0, response.getCode());
            assertEquals(1L, ((Map<?, ?>) response.getData()).get("srcCount"));
            assertEquals(2L, ((Map<?, ?>) response.getData()).get("destCount"));
            assertEquals(1L, ((Map<?, ?>) response.getData()).get("diffCount"));
            assertEquals("不一致", ((Map<?, ?>) response.getData()).get("result"));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        private final MigrationTask task = new MigrationTask();
        private final ValidationJobService service;
        private final Connection source = DriverManager.getConnection("jdbc:h2:mem:source-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE");
        private final Connection target = DriverManager.getConnection("jdbc:h2:mem:target-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE");

        private Fixture() throws Exception {
            String ddl = "CREATE TABLE records (id INTEGER PRIMARY KEY, state VARCHAR(20), created_at TIMESTAMP, note VARCHAR(40))";
            sourceSql(ddl);
            targetSql(ddl);
            task.setId(71L); task.setProjectId(11L); task.setStatus(3);
            task.setSrcTable("records"); task.setDestTable("records"); task.setSrcSchema("public"); task.setDestSchema("public");
            MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
            MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
            DataSourceMapper sources = mock(DataSourceMapper.class);
            ValidationReportMapper reports = mock(ValidationReportMapper.class);
            JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
            MigrationProject project = new MigrationProject();
            project.setId(11L); project.setSrcSourceId(21L); project.setDestSourceId(22L);
            DataSource src = new DataSource(); src.setId(21L); src.setDbType("POSTGRESQL");
            DataSource dest = new DataSource(); dest.setId(22L); dest.setDbType("POSTGRESQL");
            when(tasks.selectById(71L)).thenReturn(task);
            when(projects.selectById(11L)).thenReturn(project);
            when(sources.selectById(21L)).thenReturn(src); when(sources.selectById(22L)).thenReturn(dest);
            when(connections.getConnection(src)).thenReturn(source); when(connections.getConnection(dest)).thenReturn(target);
            when(reports.insert(any(ValidationReport.class))).thenAnswer(invocation -> {
                ((ValidationReport) invocation.getArgument(0)).setId(901L); return 1;
            });
            ReflectionTestUtils.setField(controller, "taskMapper", tasks);
            ReflectionTestUtils.setField(controller, "projectMapper", projects);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", sources);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            ReflectionTestUtils.setField(controller, "rowCountValidator", new RowCountValidator());
            ReflectionTestUtils.setField(controller, "validationReportMapper", reports);
            when(reports.update(org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(1);
            service = ValidationServiceTestSupport.wire(tasks, projects, sources, reports, connections);
            service.initialize();
            ReflectionTestUtils.setField(controller, "validationJobService", service);
        }

        private void sourceSql(String sql) throws Exception { try (Statement s = source.createStatement()) { s.execute(sql); } }
        private void targetSql(String sql) throws Exception { try (Statement s = target.createStatement()) { s.execute(sql); } }
        public void close() throws Exception { service.shutdown(); source.close(); target.close(); }
    }
}
