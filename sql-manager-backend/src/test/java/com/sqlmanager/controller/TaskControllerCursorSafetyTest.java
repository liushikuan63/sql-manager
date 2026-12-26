package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.MigrationExecutor;
import com.sqlmanager.engine.migration.MigrationMode;
import com.sqlmanager.engine.typemapping.TypeMappingEngine;
import com.sqlmanager.engine.typemapping.TypeMatchResult;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.TargetForeignKeyInspector;
import com.sqlmanager.service.TargetTablePlanner;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskControllerCursorSafetyTest {
    private final TaskController controller = TestExecutionGate.wire(new TaskController());
    private final CheckpointManager checkpoints = mock(CheckpointManager.class);
    private final MigrationTask task = new MigrationTask();

    @BeforeAll
    static void initializeMyBatisMetadata() {
        if (TableInfoHelper.getTableInfo(MigrationTask.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "cursor-safety"),
                    MigrationTask.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL"})
    void missingPrimaryKeyAtExecutionPreservesTargetAndCheckpoint(String sourceType) throws Exception {
        ReflectionTestUtils.setField(controller, "migrationExecutor", TestExecutionGate.wire(new MigrationExecutor()));

        int survivingRows = executeReplacement(sourceType, MigrationMode.STRUCTURE_AND_DATA, false);

        assertEquals(4, task.getStatus());
        assertTrue(task.getLastError().contains("无主键"), task.getLastError());
        assertEquals(1, survivingRows, "The old row must survive a rejected migration");
        verify(checkpoints, never()).clearCheckpoint(task.getId());
    }

    @ParameterizedTest
    @CsvSource({"POSTGRESQL,1,false", "POSTGRESQL,3,true", "ORACLE,3,false", "DAMENG,3,false"})
    void allowedReplacementStillRuns(String sourceType, int mode, boolean hasPrimaryKey) throws Exception {
        MigrationExecutor executor = mock(MigrationExecutor.class);
        ReflectionTestUtils.setField(controller, "migrationExecutor", executor);

        int survivingRows = executeReplacement(sourceType, mode, hasPrimaryKey);

        assertEquals(3, task.getStatus(), task.getLastError());
        assertEquals(0, survivingRows);
        verify(checkpoints).clearCheckpoint(task.getId());
        verify(executor, MigrationMode.migratesData(mode) ? org.mockito.Mockito.times(1) : never()).execute(any());
    }

    private int executeReplacement(String sourceType, int mode, boolean hasPrimaryKey) throws Exception {
        task.setId(1L);
        task.setProjectId(2L);
        task.setSrcSchema("public");
        task.setSrcTable("events");
        task.setDestSchema("public");
        task.setDestTable("events");
        task.setMigrateMode(mode);
        task.setStatus(2);
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        when(tasks.selectById(1L)).thenReturn(task);
        when(tasks.update(isNull(), any())).thenReturn(1);
        when(checkpoints.completeTaskAndClearCheckpoint(eq(1L), eq(0L), eq(0L), any())).thenReturn(true);
        ReflectionTestUtils.setField(controller, "taskMapper", tasks);
        ReflectionTestUtils.setField(controller, "checkpointManager", checkpoints);

        MigrationProject project = new MigrationProject();
        project.setCreateTableStrategy(2);
        project.setSrcSourceId(3L);
        project.setDestSourceId(4L);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        when(projects.selectById(2L)).thenReturn(project);
        ReflectionTestUtils.setField(controller, "projectMapper", projects);
        DataSource source = new DataSource();
        source.setId(3L);
        source.setDbType(sourceType);
        DataSource destination = new DataSource();
        destination.setId(4L);
        destination.setDbType("POSTGRESQL");
        DataSourceMapper sources = mock(DataSourceMapper.class);
        when(sources.selectById(3L)).thenReturn(source);
        when(sources.selectById(4L)).thenReturn(destination);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", sources);

        Connection sourceConnection = mock(Connection.class);
        TableMeta table = TableMeta.builder().tableName("events").columns(Collections.singletonList(
                ColumnMeta.builder().columnName("id").jdbcType(Types.INTEGER).originalTypeName("INTEGER").build()))
                .build();
        if (hasPrimaryKey) {
            table.setPrimaryKey(TableMeta.PrimaryKeyMeta.builder().columnNames(Collections.singletonList("id")).build());
        }
        MetadataExtractorFactory extractors = mock(MetadataExtractorFactory.class);
        MetadataExtractor extractor = mock(MetadataExtractor.class);
        when(extractors.getExtractor(sourceType)).thenReturn(extractor);
        when(extractor.extractFullTable(sourceConnection, "public", "events")).thenReturn(table);
        ReflectionTestUtils.setField(controller, "metadataExtractorFactory", extractors);
        TypeMappingEngine types = mock(TypeMappingEngine.class);
        when(types.mapType(any(), any(), any())).thenReturn(TypeMatchResult.builder().success(true).destType("INTEGER").build());
        TargetTablePlanner planner = new TargetTablePlanner();
        ReflectionTestUtils.setField(planner, "typeMappingEngine", types);
        ReflectionTestUtils.setField(controller, "targetTablePlanner", planner);
        ReflectionTestUtils.setField(controller, "targetForeignKeyInspector", mock(TargetForeignKeyInspector.class));
        DDLGeneratorFactory generators = mock(DDLGeneratorFactory.class);
        DDLGenerator generator = mock(DDLGenerator.class);
        when(generators.getGenerator("POSTGRESQL")).thenReturn(generator);
        when(generator.handleConflict(any(), eq(2))).thenReturn("DROP TABLE public.events; CREATE TABLE public.events(id INT)");
        ReflectionTestUtils.setField(controller, "ddlGeneratorFactory", generators);

        // A separate connection observes the target after worker cleanup, including committed DDL.
        String url = "jdbc:h2:mem:cursor-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        try (Connection observer = DriverManager.getConnection(url);
             Connection target = DriverManager.getConnection(url);
             Statement statement = observer.createStatement()) {
            statement.execute("CREATE TABLE public.events(id INT)");
            statement.execute("INSERT INTO public.events VALUES (42)");
            JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
            when(connections.getConnection(source)).thenReturn(sourceConnection);
            when(connections.getConnection(destination)).thenReturn(target);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            controller.executeMigration(task);
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM public.events WHERE id=42")) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }
}
