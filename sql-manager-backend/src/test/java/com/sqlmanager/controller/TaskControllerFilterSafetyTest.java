package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.WsEventEndpoint;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.CheckpointReconciliationRequiredException;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.ProjectDependencyPlanner;
import com.sqlmanager.service.TaskSchedulingService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TaskControllerFilterSafetyTest {
    @BeforeAll
    static void initializeMybatisMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new Configuration(), "task-filter-safety-test"),
                    MigrationTask.class);
        }
    }

    @Test
    void persistedOracleFilterCannotOpenEitherConnectionEvenWithDestructiveCreateStrategy() {
        for (String type : Arrays.asList("ORACLE", "DAMENG")) {
            Fixture fixture = new Fixture(type, 3, "state = 'READY'");

            fixture.execute();

            assertEquals(4, fixture.task.getStatus());
            assertTrue(fixture.task.getLastError().contains("过滤范围"), fixture.task.getLastError());
            verifyNoInteractions(fixture.connections);
        }
    }

    @Test
    void malformedPersistedPredicateIsRejectedBeforeSourceMetadataOrTargetDdl() {
        for (String predicate : Arrays.asList("LOWER(state) = 'ready'", "id IN (SELECT id FROM secrets)",
                "id = 1; DELETE FROM records")) {
            Fixture fixture = new Fixture("POSTGRESQL", 3, predicate);

            fixture.execute();

            assertEquals(4, fixture.task.getStatus());
            assertTrue(fixture.task.getLastError().contains("过滤范围"), fixture.task.getLastError());
            verifyNoInteractions(fixture.connections);
        }
    }

    @Test
    void validSourcePredicatePassesTheGateAndReachesTheConnectionProbe() throws Exception {
        Fixture fixture = new Fixture("MYSQL", 3, "state = 'READY' OR state = 'DONE'");
        when(fixture.connections.getConnection(fixture.source)).thenThrow(new SQLException("connection-probe-reached"));

        fixture.execute();

        verify(fixture.connections).getConnection(fixture.source);
        assertTrue(fixture.task.getLastError().contains("connection-probe-reached"), fixture.task.getLastError());
    }

    @Test
    void structureOnlyDoesNotApplyTheStoredDataPredicate() throws Exception {
        Fixture fixture = new Fixture("ORACLE", 1, "state = 'READY'");
        when(fixture.connections.getConnection(fixture.source)).thenThrow(new SQLException("structure-probe-reached"));

        fixture.execute();

        verify(fixture.connections).getConnection(fixture.source);
        assertTrue(fixture.task.getLastError().contains("structure-probe-reached"), fixture.task.getLastError());
    }

    @Test
    void unresolvedCheckpointPreventsAllTargetConnectionsIncludingDestructiveDdl() {
        for (int mode : Arrays.asList(1, 2, 3)) {
            Fixture fixture = new Fixture("MYSQL", mode, null);
            doThrow(new CheckpointReconciliationRequiredException("unresolved-checkpoint-probe"))
                    .when(fixture.checkpoints).assertNoUnresolvedState(fixture.task.getId());

            fixture.execute();

            assertEquals(4, fixture.task.getStatus());
            assertEquals(CheckpointManager.CHECKPOINT_RECONCILIATION_CODE, fixture.task.getFailureCode());
            verifyNoInteractions(fixture.connections);
        }
    }

    @Test
    void publicStartAndResumeRejectUnsupportedFiltersBeforeDependencyMetadata() {
        for (String type : Arrays.asList("ORACLE", "DAMENG")) {
            for (int mode : Arrays.asList(2, 3)) {
                for (String action : Arrays.asList("start", "resume")) {
                    Fixture fixture = new Fixture(type, mode, "state = 'READY'");
                    int status = "resume".equals(action) ? 5 : 1;
                    fixture.task.setStatus(status);

                    Result<?> result = fixture.controller.action(fixture.task.getId(), action);

                    assertFilterRejected(result, fixture, status);
                }
            }
        }
    }

    @Test
    void publicStartRejectsMalformedPersistedPredicateOrTimeBeforeMetadata() {
        String[][] scopes = {
                {"LOWER(state) = 'ready'", null, null},
                {"id IN (SELECT id FROM secrets)", null, null},
                {"id = 1; DELETE FROM records", null, null},
                {"id = 1", "updated_at", "2026-02-30 00:00:00"},
                {"id = 1", null, "2026-01-01 00:00:00"}
        };
        for (String[] scope : scopes) {
            Fixture fixture = new Fixture("POSTGRESQL", 3, scope[0]);
            fixture.task.setStatus(1);
            fixture.task.setTimeField(scope[1]);
            fixture.task.setTimeStart(scope[2]);

            Result<?> result = fixture.controller.action(fixture.task.getId(), "start");

            assertFilterRejected(result, fixture, 1);
        }
    }

    @Test
    void publicBatchStartChecksEveryRequestedTaskBeforeAnyMetadataRead() {
        Fixture fixture = new Fixture("POSTGRESQL", 3, "id = 1");
        fixture.task.setStatus(1);
        MigrationTask invalid = new MigrationTask();
        invalid.setId(802L);
        invalid.setProjectId(fixture.task.getProjectId());
        invalid.setStatus(1);
        invalid.setMigrateMode(3);
        invalid.setWhereCondition("LOWER(state) = 'ready'");
        invalid.setSrcTable("other_records");
        invalid.setDestTable("other_records_copy");
        when(fixture.tasks.selectById(invalid.getId())).thenReturn(invalid);
        when(fixture.tasks.selectList(any())).thenReturn(Arrays.asList(fixture.task, invalid));
        Map<String, Object> params = new HashMap<>();
        params.put("action", "start");
        params.put("taskIds", Arrays.asList(fixture.task.getId(), invalid.getId()));

        Result<?> result = fixture.controller.batchAction(params, 1L, "ADMIN");

        assertFilterRejected(result, fixture, 1);
        assertEquals(1, invalid.getStatus());
    }

    @Test
    void publicProjectStartRejectsUnsupportedFilterBeforeAnyConnection() {
        Fixture fixture = new Fixture("ORACLE", 3, "state = 'READY'");
        fixture.task.setStatus(1);

        Result<?> result = fixture.controller.executeAll(fixture.task.getProjectId(), 1L, "ADMIN");

        assertFilterRejected(result, fixture, 1);
    }

    @Test
    void publicAdmissionPreservesValidDataAndStructureOnlyModes() throws Exception {
        for (int mode : Arrays.asList(1, 3)) {
            Fixture fixture = new Fixture(mode == 1 ? "ORACLE" : "MYSQL", mode,
                    "state = 'READY' OR state = 'DONE'");
            fixture.task.setStatus(1);
            when(fixture.connections.getConnection(fixture.source))
                    .thenThrow(new SQLException("dependency-probe-reached"));

            Result<?> result = fixture.controller.action(fixture.task.getId(), "start");

            assertEquals("task.dependencyPlan.inspectFailed", result.getMessageKey());
            assertTrue(result.getMessage().contains("dependency-probe-reached"), result.getMessage());
            verify(fixture.connections).getConnection(fixture.source);
            verifyNoInteractions(fixture.scheduling);
            assertEquals(1, fixture.task.getStatus());
        }
    }

    private static void assertFilterRejected(Result<?> result, Fixture fixture, int status) {
        assertEquals(409, result.getCode());
        assertEquals("project.task.filterUnsupported", result.getMessageKey(), result.getMessage());
        assertEquals(status, fixture.task.getStatus());
        verifyNoInteractions(fixture.connections, fixture.planner, fixture.scheduling);
        verify(fixture.tasks, never()).update(isNull(), any());
    }

    private static final class Fixture {
        final MigrationTask task = new MigrationTask();
        final DataSource source = new DataSource();
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        final ProjectDependencyPlanner planner = mock(ProjectDependencyPlanner.class);
        final TaskSchedulingService scheduling = mock(TaskSchedulingService.class);
        final CheckpointManager checkpoints = mock(CheckpointManager.class);
        final TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());

        @SuppressWarnings("unchecked")
        Fixture(String type, int mode, String predicate) {
            task.setId(801L);
            task.setProjectId(701L);
            task.setStatus(2);
            task.setExecutionGeneration(1L);
            task.setSrcTable("records");
            task.setDestTable("records_copy");
            task.setMigrateMode(mode);
            task.setWhereCondition(predicate);
            source.setId(601L);
            source.setDbType(type);
            DataSource target = new DataSource();
            target.setId(602L);
            target.setDbType("POSTGRESQL");
            MigrationProject project = new MigrationProject();
            project.setId(701L);
            project.setCreateTableStrategy(2);
            project.setSrcSourceId(601L);
            project.setDestSourceId(602L);
            when(tasks.selectById(801L)).thenReturn(task);
            when(tasks.selectList(any())).thenReturn(Collections.singletonList(task));
            when(tasks.update(isNull(), any())).thenReturn(1);
            MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
            when(projects.selectById(701L)).thenReturn(project);
            DataSourceMapper sources = mock(DataSourceMapper.class);
            when(sources.selectById(601L)).thenReturn(source);
            when(sources.selectById(602L)).thenReturn(target);
            ReflectionTestUtils.setField(controller, "projectAccess", mock(com.sqlmanager.service.ProjectAccessService.class));
            ReflectionTestUtils.setField(controller, "taskMapper", tasks);
            ReflectionTestUtils.setField(controller, "projectMapper", projects);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", sources);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            ReflectionTestUtils.setField(controller, "projectDependencyPlanner", planner);
            ReflectionTestUtils.setField(controller, "taskSchedulingService", scheduling);
            ReflectionTestUtils.setField(controller, "checkpointManager", checkpoints);
            ReflectionTestUtils.setField(controller, "wsEventEndpoint", mock(WsEventEndpoint.class));
        }

        void execute() {
            ReflectionTestUtils.invokeMethod(controller, "executeClaimedMigration", task);
        }
    }
}
