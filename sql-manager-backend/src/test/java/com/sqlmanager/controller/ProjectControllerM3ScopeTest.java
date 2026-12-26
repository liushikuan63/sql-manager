package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ProjectControllerM3ScopeTest {
    @Test
    void createsTasksUsingLegacyBatchSizeStringsAndPerTableIntervals() {
        Fixture f = new Fixture();
        Map<String, Object> first = f.task();
        first.put("batchSize", "1000000");
        first.put("batchIntervalMs", Integer.MAX_VALUE);
        Map<String, Object> second = f.task();
        second.put("srcTable", "items");
        second.put("destTable", "items");

        Result<?> result = f.controller.batchCreateTasks(9L, Arrays.asList(first, second));

        assertEquals(0, result.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(f.tasks, times(2)).insert(inserted.capture());
        assertEquals(1000000, inserted.getAllValues().get(0).getBatchSize());
        assertEquals(Integer.MAX_VALUE, inserted.getAllValues().get(0).getBatchIntervalMs());
        assertEquals(10000, inserted.getAllValues().get(1).getBatchSize());
        assertEquals(0, inserted.getAllValues().get(1).getBatchIntervalMs());
    }

    @ParameterizedTest
    @MethodSource("invalidBatchFields")
    void rejectsInvalidBatchSettingsBeforeWritingAnyTask(String field, Object value) {
        Fixture f = new Fixture();
        Map<String, Object> second = f.task();
        second.put("srcTable", "items");
        second.put("destTable", "items");
        second.put(field, value);

        Result<?> result = f.controller.batchCreateTasks(9L, Arrays.asList(f.task(), second));

        assertEquals(400, result.getCode());
        assertEquals("m3.invalidConfiguration", result.getMessageKey());
        verify(f.tasks, never()).insert(any());
        verifyNoInteractions(f.connections);
    }

    private static Stream<Arguments> invalidBatchFields() {
        return Stream.of(Arguments.of("batchSize", null), Arguments.of("batchSize", 0),
                Arguments.of("batchSize", "-1"), Arguments.of("batchSize", 1000001),
                Arguments.of("batchSize", 1.5), Arguments.of("batchIntervalMs", null),
                Arguments.of("batchIntervalMs", -1), Arguments.of("batchIntervalMs", 2147483648L),
                Arguments.of("batchIntervalMs", 0.5), Arguments.of("batchIntervalMs", "20"),
                Arguments.of("batchIntervalMs", false));
    }

    @Test
    void sourceConnectionFailureCannotCreateAnUnverifiedTask() throws Exception {
        Fixture f = new Fixture();
        when(f.connections.getConnection(f.source)).thenThrow(new SQLException("connection unavailable"));
        Result<?> result = f.controller.batchCreateTasks(9L, Collections.singletonList(f.task()));
        assertEquals(503, result.getCode());
        verify(f.tasks, never()).insert(any());
    }

    @Test
    void missingTimeColumnCannotBeChangedToAnotherColumnOrFullTable() {
        Fixture f = new Fixture();
        Map<String, Object> task = f.task();
        task.put("timeField", "missing_time");
        task.put("timeStart", "2026-01-01 00:00:00");
        Result<?> result = f.controller.batchCreateTasks(9L, Collections.singletonList(task));
        assertEquals(422, result.getCode());
        verify(f.tasks, never()).insert(any());
    }

    @Test
    void aTimeBoundaryWithoutAColumnCannotBecomeAFullTableMigration() {
        Fixture f = new Fixture();
        Map<String, Object> task = f.task();
        task.put("timeEnd", "2026-01-01 00:00:00");
        Result<?> result = f.controller.batchCreateTasks(9L, Collections.singletonList(task));
        assertEquals(422, result.getCode());
        verify(f.tasks, never()).insert(any());
    }

    @Test
    void unconfirmedTaskInsertMustFailTheTransaction() {
        Fixture f = new Fixture();
        when(f.tasks.insert(any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
                () -> f.controller.batchCreateTasks(9L, Collections.singletonList(f.task())));
    }

    @Test
    void timeFieldVerificationPreservesAnInvalidSavedScopeAndDoesNotWrite() {
        Fixture f = new Fixture();
        MigrationTask task = f.existingTask("src", "dst");
        task.setTimeField("missing_time");
        task.setTimeStart("2026-01-01 00:00:00");
        task.setTimeEnd("2026-02-01 00:00:00");
        when(f.tasks.selectList(any())).thenReturn(Collections.singletonList(task));

        Result<?> result = f.controller.fixTimeFields(9L);

        assertEquals(422, result.getCode());
        assertEquals("missing_time", task.getTimeField());
        assertEquals("2026-01-01 00:00:00", task.getTimeStart());
        assertEquals("2026-02-01 00:00:00", task.getTimeEnd());
        verify(f.tasks, never()).updateById(any());
    }

    @Test
    void missingTaskUsesTheExistingMappingForItsSourceSchema() {
        Fixture f = new Fixture();
        f.project.setSrcSchema("src,other");
        f.project.setDestSchema("dst,mapped");
        when(f.tasks.selectList(any())).thenReturn(Arrays.asList(
                f.existingTask("src", "dst"), f.existingTask("other", "mapped")));
        when(f.extractor.extractTables(any(), eq("src"))).thenReturn(Collections.emptyList());
        when(f.extractor.extractTables(any(), eq("other"))).thenReturn(Collections.singletonList(f.table("other", "new_table")));
        when(f.tasks.insert(any())).thenReturn(1);

        Result<?> result = f.controller.fillMissingTasks(9L);

        assertEquals(0, result.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(f.tasks).insert(inserted.capture());
        assertEquals("other", inserted.getValue().getSrcSchema());
        assertEquals("mapped", inserted.getValue().getDestSchema());
        assertEquals("new_table", inserted.getValue().getDestTable());
    }

    @Test
    void unmappedSourceSchemaInAMultipleTargetProjectRequiresExplicitConfiguration() {
        Fixture f = new Fixture();
        f.project.setSrcSchema("src,other");
        f.project.setDestSchema("dst,mapped");
        when(f.tasks.selectList(any())).thenReturn(Collections.singletonList(f.existingTask("src", "dst")));
        when(f.extractor.extractTables(any(), eq("src"))).thenReturn(Collections.emptyList());
        when(f.extractor.extractTables(any(), eq("other"))).thenReturn(Collections.singletonList(f.table("other", "new_table")));

        Result<?> result = f.controller.fillMissingTasks(9L);

        assertEquals(422, result.getCode());
        verify(f.tasks, never()).insert(any());
    }

    @Test
    void metadataFailureOnALaterMissingTableCannotSaveTheEarlierTable() {
        Fixture f = new Fixture();
        f.project.setSrcSchema("src");
        when(f.extractor.extractTables(any(), eq("src"))).thenReturn(Arrays.asList(f.table("src", "first"), f.table("src", "last")));
        when(f.extractor.extractFullTable(any(), eq("src"), eq("last"))).thenThrow(new IllegalStateException("metadata unavailable"));

        Result<?> result = f.controller.fillMissingTasks(9L);

        assertEquals(500, result.getCode());
        verify(f.tasks, never()).insert(any());
    }

    private static class Fixture {
        final MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final DataSource source = new DataSource();
        final ProjectController controller = new ProjectController();
        final MigrationProject project = new MigrationProject();
        final MetadataExtractor extractor = mock(MetadataExtractor.class);
        Fixture() {
            MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
            DataSourceMapper sources = mock(DataSourceMapper.class);
            MetadataExtractorFactory factory = mock(MetadataExtractorFactory.class);
            project.setId(9L); project.setSrcSourceId(1L); project.setDestSourceId(2L); project.setDestSchema("dst");
            source.setId(1L); source.setDbType("POSTGRESQL");
            DataSource target = new DataSource(); target.setId(2L); target.setDbType("POSTGRESQL");
            when(projects.selectById(9L)).thenReturn(project);
            when(projects.selectActiveByIdForUpdate(9L)).thenReturn(project);
            when(sources.selectById(1L)).thenReturn(source);
            when(sources.selectById(2L)).thenReturn(target);
            when(projects.selectList(any())).thenReturn(Collections.singletonList(project));
            when(tasks.insert(any())).thenReturn(1);
            when(factory.isSupported("POSTGRESQL")).thenReturn(true);
            when(factory.getExtractor("POSTGRESQL")).thenReturn(extractor);
            TableMeta table = TableMeta.builder().schemaName("src").tableName("orders").columns(Arrays.asList(
                    ColumnMeta.builder().columnName("id").jdbcType(Types.INTEGER).primaryKey(true).build(),
                    ColumnMeta.builder().columnName("created_at").jdbcType(Types.TIMESTAMP).build())).build();
            when(extractor.extractFullTable(any(), any(), any())).thenReturn(table);
            when(extractor.extractColumns(any(), any(), any())).thenReturn(table.getColumns());
            try { when(connections.getConnection(source)).thenReturn(mock(Connection.class)); }
            catch (Exception failure) { throw new AssertionError(failure); }
            ReflectionTestUtils.setField(controller, "projectMapper", projects);
            ReflectionTestUtils.setField(controller, "taskMapper", tasks);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", sources);
            ReflectionTestUtils.setField(controller, "metadataExtractorFactory", factory);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            ReflectionTestUtils.setField(controller, "defaultBatchSize", 10000);
            ReflectionTestUtils.setField(controller, "repairGuard", mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        }
        Map<String, Object> task() {
            Map<String, Object> task = new HashMap<>();
            task.put("srcSchema", "src"); task.put("srcTable", "orders");
            task.put("destSchema", "dst"); task.put("destTable", "orders"); task.put("migrateMode", 3);
            return task;
        }
        MigrationTask existingTask(String sourceSchema, String targetSchema) {
            MigrationTask task = new MigrationTask();
            task.setProjectId(9L); task.setSrcSchema(sourceSchema); task.setSrcTable("orders");
            task.setDestSchema(targetSchema); task.setDestTable("orders"); task.setMigrateMode(3);
            return task;
        }
        TableMeta table(String schema, String name) {
            return TableMeta.builder().schemaName(schema).tableName(name).build();
        }
    }
}
