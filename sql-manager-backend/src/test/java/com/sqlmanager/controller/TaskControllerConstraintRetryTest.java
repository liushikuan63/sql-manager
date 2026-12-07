package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.CheckpointReconciliationRequiredException;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.ProjectDependencyPlanner;
import com.sqlmanager.service.TargetConstraintInstaller;
import com.sqlmanager.service.TaskPhaseService;
import com.sqlmanager.service.etl.EtlAdmissionGuard;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.validation.ValidationJobService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskControllerConstraintRetryTest {
    @Test
    void installsAndRepeatsIdempotentlyWithoutChangingDataProgressOrGeneration() throws Exception {
        Fixture f = new Fixture();
        Result<?> first = f.retry(0L);
        assertEquals(0, first.getCode(), first.getMessage());
        assertEquals(1, ((Map<?, ?>) first.getData()).get("createdCount"));
        assertEquals("SUCCEEDED", f.constraintStatus());
        Result<?> repeated = f.retry(0L);
        assertEquals(0, repeated.getCode(), repeated.getMessage());
        assertEquals(0, ((Map<?, ?>) repeated.getData()).get("createdCount"));
        assertEquals(1, ((Map<?, ?>) repeated.getData()).get("alreadyPresentCount"));
        assertEquals(1, f.target.queryForObject("SELECT COUNT(*) FROM PUBLIC.CHILD", Integer.class));
        assertEquals(3, f.child.getStatus());
        assertEquals(17L, f.child.getMigratedRows());
        assertEquals("saved-checkpoint", f.child.getLastPkValue());
        assertEquals(0L, f.child.getExecutionGeneration());
        verify(f.tasks, never()).updateById(any(MigrationTask.class));
        verify(f.tasks, atLeastOnce()).update(isNull(), argThat(wrapper -> {
            String sql = wrapper.getSqlSet().replace("_", "").toLowerCase(java.util.Locale.ROOT);
            return sql.contains("failurecode") && !sql.contains("status=")
                    && !sql.contains("migratedrows") && !sql.contains("lastpkvalue")
                    && !sql.contains("executiongeneration=");
        }));
    }

    @Test
    void staleGenerationNeverReadsSourceOrWritesTarget() throws Exception {
        Fixture f = new Fixture();
        assertEquals("task.constraintRetry.scopeChanged", f.retry(1L).getMessageKey());
        verify(f.connections, never()).getConnection(any(DataSource.class));
        assertEquals("UNKNOWN", f.constraintStatus());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 5, 7, 8})
    void anyActiveTaskOnDestinationRejectsDdl(int state) throws Exception {
        Fixture f = new Fixture();
        f.parent.setStatus(state);
        assertEquals("task.constraintRetry.busy", f.retry(0L).getMessageKey());
        verify(f.connections, never()).getConnection(any(DataSource.class));
    }

    @Test
    void validationAndEtlAdmissionBlockIndependentConstraintWrites() throws Exception {
        Fixture f = new Fixture();
        when(f.validation.hasActiveJobs(anySet())).thenReturn(true);
        assertEquals("task.constraintRetry.busy", f.retry(0L).getMessageKey());
        when(f.validation.hasActiveJobs(anySet())).thenReturn(false);
        when(f.reports.selectCount(any())).thenReturn(1L);
        assertEquals("task.constraintRetry.busy", f.retry(0L).getMessageKey());
        when(f.reports.selectCount(any())).thenReturn(0L);
        when(f.admission.enterLegacy()).thenThrow(new EtlFlowException("ETL_TARGET_RESERVED", 409));
        assertEquals("task.constraintRetry.protected", f.retry(0L).getMessageKey());
        verify(f.connections, never()).getConnection(any(DataSource.class));
    }

    @Test
    void mainAndShardCommitProtectionNeverGetsCleared() throws Exception {
        Fixture f = new Fixture();
        f.parent.setFailureCode("task.commitOutcomeUnknown");
        assertEquals("task.constraintRetry.protected", f.retry(0L).getMessageKey());
        f.parent.setFailureCode(null);
        doThrow(new CheckpointReconciliationRequiredException("shard protection"))
                .when(f.checkpoints).assertNoUnresolvedState(2L);
        assertEquals("task.constraintRetry.protected", f.retry(0L).getMessageKey());
        verify(f.tasks, never()).update(any(), any());
        verify(f.connections, never()).getConnection(any(DataSource.class));
    }

    @Test
    void partialOrExternalParentRefusesConstraintInstallation() throws Exception {
        Fixture f = new Fixture();
        f.parent.setWhereCondition("id > 1");
        assertEquals("task.constraintRetry.dependencyUnmet", f.retry(0L).getMessageKey());
        f.parent.setWhereCondition(null);
        when(f.tasks.selectList(any())).thenReturn(Collections.singletonList(f.child));
        assertEquals("task.constraintRetry.dependencyUnmet", f.retry(0L).getMessageKey());
        verify(f.connections, never()).getConnection(f.destination);
    }

    @Test
    void failedDdlPersistsConstraintFailureAndKeepsCompletedData() throws Exception {
        Fixture f = new Fixture();
        f.target.update("UPDATE PUBLIC.CHILD SET PARENT_ID=999");
        assertEquals("task.constraintRetry.installFailed", f.retry(0L).getMessageKey());
        assertEquals("FAILED", f.constraintStatus());
        assertEquals(999, f.target.queryForObject("SELECT PARENT_ID FROM PUBLIC.CHILD", Integer.class));
        assertEquals(3, f.child.getStatus());
        assertEquals(17L, f.child.getMigratedRows());
        assertEquals("saved-checkpoint", f.child.getLastPkValue());
        verify(f.tasks, never()).updateById(any(MigrationTask.class));
    }

    @Test
    void destinationLeaseCoversTheIntervalBetweenChecksAndDdl() throws Exception {
        Fixture f = new Fixture();
        TargetConstraintInstaller installer = new TargetConstraintInstaller();
        TargetConstraintInstaller observing = mock(TargetConstraintInstaller.class);
        when(observing.install(any(), anyString(), anyList(), anyCollection())).thenAnswer(invocation -> {
            Boolean occupied = CompletableFuture.supplyAsync(() -> {
                try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(f.destination)) {
                    return lease == null;
                }
            }).get(5, TimeUnit.SECONDS);
            assertTrue(occupied, "Validation admission must not enter between retry checks and target DDL");
            return installer.install(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3));
        });
        ReflectionTestUtils.setField(f.controller, "targetConstraintInstaller", observing);
        assertEquals(0, f.retry(0L).getCode());
    }

    private static class Fixture {
        final TaskController controller = TestExecutionGate.wire(new TaskController());
        final MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        final MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        final DataSourceMapper dataSources = mock(DataSourceMapper.class);
        final ValidationReportMapper reports = mock(ValidationReportMapper.class);
        final ValidationJobService validation = mock(ValidationJobService.class);
        final CheckpointManager checkpoints = mock(CheckpointManager.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final EtlAdmissionGuard admission = mock(EtlAdmissionGuard.class);
        final DataSource source = dataSource(21L);
        final DataSource destination = dataSource(22L);
        final MigrationTask parent = task(1L, "PARENT");
        final MigrationTask child = task(2L, "CHILD");
        final JdbcDataSource sourceDb = database("source");
        final JdbcDataSource targetDb = database("target");
        final JdbcTemplate target = new JdbcTemplate(targetDb);
        final TaskPhaseService phases;

        Fixture() throws Exception {
            for (Class<?> entity : new Class<?>[]{MigrationTask.class, MigrationProject.class, DataSource.class, ValidationReport.class}) {
                TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "constraint"), entity);
            }
            JdbcTemplate src = new JdbcTemplate(sourceDb);
            src.execute("CREATE TABLE PARENT(ID INT PRIMARY KEY)");
            src.execute("CREATE TABLE CHILD(ID INT PRIMARY KEY,PARENT_ID INT,CONSTRAINT SOURCE_FK FOREIGN KEY(PARENT_ID) REFERENCES PARENT(ID))");
            target.execute("CREATE TABLE PARENT(ID INT PRIMARY KEY)");
            target.execute("CREATE TABLE CHILD(ID INT PRIMARY KEY,PARENT_ID INT)");
            target.update("INSERT INTO PARENT VALUES(1)");
            target.update("INSERT INTO CHILD VALUES(1,1)");
            JdbcDataSource management = database("management");
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(management);
            JdbcTemplate state = new JdbcTemplate(management);
            state.update("INSERT INTO t_migration_task(id,project_id,src_schema,src_table,dest_schema,dest_table,status,execution_generation) VALUES(2,10,'PUBLIC','CHILD','PUBLIC','CHILD',3,0)");
            phases = new TaskPhaseService(state, new DataSourceTransactionManager(management), TestExecutionGate.ready());
            MigrationProject project = new MigrationProject();
            project.setId(10L); project.setSrcSourceId(21L); project.setDestSourceId(22L);
            List<MigrationTask> members = Arrays.asList(parent, child);
            when(tasks.selectById(1L)).thenReturn(parent); when(tasks.selectById(2L)).thenReturn(child);
            when(tasks.selectList(any())).thenReturn(members);
            when(projects.selectById(10L)).thenReturn(project);
            when(projects.selectList(any())).thenReturn(Collections.singletonList(project));
            when(dataSources.selectById(21L)).thenReturn(source); when(dataSources.selectById(22L)).thenReturn(destination);
            when(dataSources.selectList(null)).thenReturn(Arrays.asList(source, destination));
            when(reports.selectCount(any())).thenReturn(0L);
            when(connections.getConnection(source)).thenAnswer(invocation -> sourceDb.getConnection());
            when(connections.getConnection(destination)).thenAnswer(invocation -> targetDb.getConnection());
            when(admission.enterLegacy()).thenReturn(() -> {});
            ReflectionTestUtils.setField(controller, "taskMapper", tasks);
            ReflectionTestUtils.setField(controller, "projectMapper", projects);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSources);
            ReflectionTestUtils.setField(controller, "validationReportMapper", reports);
            ReflectionTestUtils.setField(controller, "validationJobService", validation);
            ReflectionTestUtils.setField(controller, "checkpointManager", checkpoints);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            ReflectionTestUtils.setField(controller, "projectDependencyPlanner", new ProjectDependencyPlanner());
            ReflectionTestUtils.setField(controller, "taskPhases", phases);
            ReflectionTestUtils.setField(controller, "etlAdmission", admission);
        }

        Result<?> retry(long generation) {
            return controller.retryConstraints(2L, Collections.singletonMap("expectedExecutionGeneration", generation));
        }

        String constraintStatus() {
            return (String) phases.view(2L, 0L).stream().filter(phase -> "CONSTRAINT".equals(phase.get("phase"))).findFirst().get().get("status");
        }
    }

    private static JdbcDataSource database(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return ds;
    }

    private static DataSource dataSource(long id) {
        DataSource ds = new DataSource(); ds.setId(id); ds.setDbType("POSTGRESQL");
        ds.setHost(UUID.randomUUID().toString()); ds.setDbName("test"); ds.setPort(5432);
        return ds;
    }

    private static MigrationTask task(long id, String table) {
        MigrationTask task = new MigrationTask();
        task.setId(id); task.setProjectId(10L); task.setSrcSchema("public"); task.setDestSchema("public");
        task.setSrcTable(table.toLowerCase(java.util.Locale.ROOT)); task.setDestTable(table.toLowerCase(java.util.Locale.ROOT));
        task.setStatus(3); task.setMigrateMode(3);
        task.setExecutionGeneration(0L); task.setMigratedRows(17L); task.setLastPkValue("saved-checkpoint");
        return task;
    }
}
