package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProjectControllerTaskValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL"})
    void persistsNormalizedWhereTogetherWithTheRequestedTimeWindow(String sourceType) {
        FilterFixture fixture = new FilterFixture(sourceType);
        Map<String, Object> request = fixture.request("orders", "  state = 'READY' OR state = 'DONE'  ");
        request.put("timeField", "created_at"); request.put("timeStart", "2026-01-01 00:00:00");

        Result<?> response = fixture.controller.batchCreateTasks(30L, Collections.singletonList(request));

        assertEquals(0, response.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(fixture.tasks).insert(inserted.capture());
        assertEquals("state = 'READY' OR state = 'DONE'", inserted.getValue().getWhereCondition());
        assertEquals("2026-01-01 00:00:00", inserted.getValue().getTimeStart());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ORACLE", "DAMENG"})
    void rejectsWhereForSourcesWhoseHistoricalRowidReaderCanIgnoreIt(String sourceType) {
        FilterFixture fixture = new FilterFixture(sourceType);

        Result<?> response = fixture.controller.batchCreateTasks(30L,
                Collections.singletonList(fixture.request("orders", "id >= 1")));

        assertEquals(422, response.getCode()); assertEquals("project.task.filterUnsupported", response.getMessageKey());
        verify(fixture.tasks, never()).insert(any()); verifyNoInteractions(fixture.connections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id = 1; DELETE FROM records", "id = 1 -- comment", "id IN (SELECT id FROM records)",
            "sleep(10) = 0", "CURRENT_TIMESTAMP > '2026-01-01'"})
    void validatesEveryWhereBeforeInsertingAnyTask(String unsafeFilter) {
        FilterFixture fixture = new FilterFixture("POSTGRESQL");

        Result<?> response = fixture.controller.batchCreateTasks(30L, Arrays.asList(
                fixture.request("first", "id >= 1"), fixture.request("second", unsafeFilter)));

        assertEquals(422, response.getCode()); assertEquals("project.task.filterUnsupported", response.getMessageKey());
        verify(fixture.tasks, never()).insert(any()); verifyNoInteractions(fixture.connections);
    }

    @Test
    void enforcesPersistedFilterLengthAndDoesNotConvertNonStringValues() {
        FilterFixture fixture = new FilterFixture("POSTGRESQL");
        char[] value = new char[1015]; Arrays.fill(value, 'a');
        Result<?> tooLong = fixture.controller.batchCreateTasks(30L,
                Collections.singletonList(fixture.request("orders", "state = '" + new String(value) + "'")));
        Result<?> wrongType = fixture.controller.batchCreateTasks(30L,
                Collections.singletonList(fixture.request("orders", 12)));

        assertEquals(400, tooLong.getCode()); assertEquals("project.task.filterInvalid", tooLong.getMessageKey());
        assertEquals(400, wrongType.getCode());
        verify(fixture.tasks, never()).insert(any()); verifyNoInteractions(fixture.connections);
    }

    @Test
    void acceptsExactly1024CharactersAndKeepsBlankFiltersAsNull() {
        FilterFixture fixture = new FilterFixture("POSTGRESQL");
        char[] value = new char[1014]; Arrays.fill(value, 'a');
        String filter = "state = '" + new String(value) + "'";
        assertEquals(1024, filter.length());

        Result<?> response = fixture.controller.batchCreateTasks(30L, Arrays.asList(
                fixture.request("first", filter), fixture.request("second", "  "), fixture.request("third", null)));

        assertEquals(0, response.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(fixture.tasks, org.mockito.Mockito.times(3)).insert(inserted.capture());
        assertEquals(filter, inserted.getAllValues().get(0).getWhereCondition());
        assertNull(inserted.getAllValues().get(1).getWhereCondition());
        assertNull(inserted.getAllValues().get(2).getWhereCondition());
    }

    private final class FilterFixture {
        final MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final ProjectController controller;
        FilterFixture(String sourceType) {
            MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
            DataSourceMapper sources = mock(DataSourceMapper.class);
            MigrationProject project = project(30L); project.setSrcSourceId(98L);
            when(projects.selectById(30L)).thenReturn(project); when(projects.selectActiveByIdForUpdate(30L)).thenReturn(project);
            when(sources.selectById(99L)).thenReturn(destination(99L, "POSTGRESQL"));
            when(sources.selectById(98L)).thenReturn(destination(98L, sourceType));
            controller = controller(projects, tasks, sources, connections);
            MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
            when(metadata.isSupported(sourceType)).thenReturn(true);
            ReflectionTestUtils.setField(controller, "metadataExtractorFactory", metadata);
            wireSourceMetadata(controller, sources, connections, sourceType);
        }
        Map<String, Object> request(String table, Object where) {
            Map<String, Object> request = task(table); request.put("destTable", table); request.put("whereCondition", where); return request;
        }
    }

    @Test
    void rejectsInvalidMigrationModeBeforeOpeningConnectionsOrInsertingTasks() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        MigrationProject project = project(17L);
        when(projectMapper.selectById(17L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(17L)).thenReturn(project);
        when(dataSourceMapper.selectById(99L)).thenReturn(destination(99L, "POSTGRESQL"));
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);

        Map<String, Object> task = new HashMap<>();
        task.put("srcTable", "order_items");
        task.put("destTable", "order_items");
        task.put("migrateMode", 4);
        Result<?> result = controller.batchCreateTasks(17L, Collections.singletonList(task));

        assertEquals(400, result.getCode());
        assertEquals("迁移模式无效：仅支持 1（仅结构）、2（仅数据）或 3（结构和数据）", result.getMessage());
        verifyNoInteractions(taskMapper, connectionFactory);
    }

    @Test
    void rejectsNullTaskListNullElementAndMissingSourceTable() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(24L);
        when(projectMapper.selectById(24L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(24L)).thenReturn(project);
        when(dataSourceMapper.selectById(99L)).thenReturn(destination(99L, "POSTGRESQL"));
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);

        Result<?> nullList = controller.batchCreateTasks(24L, null);
        Result<?> nullElement = controller.batchCreateTasks(24L,
                Collections.singletonList(null));
        Map<String, Object> missingSource = new HashMap<>();
        missingSource.put("destTable", "orders");
        Result<?> missingSourceResult = controller.batchCreateTasks(
                24L, Collections.singletonList(missingSource));

        assertEquals(400, nullList.getCode());
        assertEquals("project.task.requestRequired", nullList.getMessageKey());
        assertEquals(400, nullElement.getCode());
        assertEquals("project.task.requestRequired", nullElement.getMessageKey());
        assertEquals(400, missingSourceResult.getCode());
        assertEquals("project.task.sourceRequired", missingSourceResult.getMessageKey());
        verifyNoInteractions(taskMapper, connectionFactory);
    }

    @Test
    void rejectsTargetUsedByAnotherProjectThroughEquivalentLoopbackDataSource() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject current = project(25L);
        MigrationProject other = project(26L);
        other.setDestSourceId(100L);
        when(projectMapper.selectById(25L)).thenReturn(current);
        when(projectMapper.selectActiveByIdForUpdate(25L)).thenReturn(current);
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(current, other));
        DataSource localhost = destination(99L, "POSTGRESQL");
        localhost.setHost("localhost");
        localhost.setDbType("MYSQL");
        localhost.setPort(3306);
        localhost.setDbName("tenant_a");
        DataSource loopback = destination(100L, "postgres");
        loopback.setHost("127.0.0.1");
        loopback.setDbType("MYSQL");
        loopback.setPort(3306);
        loopback.setDbName("tenant_b");
        when(dataSourceMapper.selectById(99L)).thenReturn(localhost);
        when(dataSourceMapper.selectList(null)).thenReturn(Arrays.asList(localhost, loopback));
        MigrationTask occupied = new MigrationTask();
        occupied.setId(901L);
        occupied.setProjectId(26L);
        occupied.setDestSchema(" PUBLIC ");
        occupied.setDestTable("Orders");
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(occupied));
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        Map<String, Object> requested = task("orders_source");
        requested.put("destSchema", "public");
        requested.put("destTable", " orders ");

        Result<?> result = controller.batchCreateTasks(25L, Collections.singletonList(requested));

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationConflict", result.getMessageKey());
        verify(taskMapper, never()).insert(any());
        verifyNoInteractions(connectionFactory);
    }

    @Test
    void allowsSameMysqlTableNameInDifferentExplicitSchemasAcrossEquivalentSources() throws Exception {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject current = project(251L);
        current.setSrcSourceId(98L);
        current.setDestSchema("tenant_a");
        MigrationProject other = project(252L);
        other.setDestSourceId(100L);
        other.setDestSchema("tenant_b");
        when(projectMapper.selectById(251L)).thenReturn(current);
        when(projectMapper.selectActiveByIdForUpdate(251L)).thenReturn(current);
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(current, other));
        DataSource first = destination(99L, "MYSQL");
        first.setHost("localhost");
        first.setPort(3306);
        first.setDbName("tenant_a");
        DataSource second = destination(100L, "MYSQL");
        second.setHost("127.0.0.1");
        second.setPort(3306);
        second.setDbName("tenant_b");
        when(dataSourceMapper.selectById(99L)).thenReturn(first);
        when(dataSourceMapper.selectList(null)).thenReturn(Arrays.asList(first, second));
        MigrationTask occupied = new MigrationTask();
        occupied.setId(902L);
        occupied.setProjectId(252L);
        occupied.setDestSchema("tenant_b");
        occupied.setDestTable("orders");
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(occupied));
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        wireSourceMetadata(controller, dataSourceMapper, connectionFactory, "POSTGRESQL");
        Map<String, Object> requested = task("orders_source");
        requested.put("destSchema", "tenant_a");
        requested.put("destTable", "orders");

        Result<?> result = controller.batchCreateTasks(251L, Collections.singletonList(requested));

        assertEquals(0, result.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(taskMapper).insert(inserted.capture());
        assertEquals("tenant_a", inserted.getValue().getDestSchema());
        assertEquals("orders", inserted.getValue().getDestTable());
        verify(connectionFactory).getConnection(any());
    }

    @Test
    void rejectsCreationWhenDestinationChangesAfterIdentityLockWasChosen() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject observed = project(253L);
        MigrationProject locked = project(253L);
        locked.setDestSourceId(100L);
        when(projectMapper.selectById(253L)).thenReturn(observed);
        when(projectMapper.selectActiveByIdForUpdate(253L)).thenReturn(locked);
        when(dataSourceMapper.selectById(99L)).thenReturn(destination(99L, "POSTGRESQL"));
        when(dataSourceMapper.selectById(100L)).thenReturn(destination(100L, "POSTGRESQL"));
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        Map<String, Object> requested = task("orders_source");
        requested.put("destTable", "orders");

        Result<?> result = controller.batchCreateTasks(253L, Collections.singletonList(requested));

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationChanged", result.getMessageKey());
        verifyNoInteractions(taskMapper, connectionFactory);
    }

    @Test
    void readsDestinationIdentityBeforeTakingProjectRowLock() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(27L);
        DataSource destination = destination(99L, "POSTGRESQL");
        when(projectMapper.selectById(27L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(27L)).thenReturn(project);
        when(dataSourceMapper.selectById(99L)).thenReturn(destination);
        ProjectController controller = controller(
                projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        Map<String, Object> invalid = task("orders");
        invalid.put("destTable", "orders");
        invalid.put("migrateMode", 9);

        controller.batchCreateTasks(27L, Collections.singletonList(invalid));

        InOrder lockOrder = inOrder(projectMapper, dataSourceMapper);
        lockOrder.verify(projectMapper).selectById(27L);
        lockOrder.verify(dataSourceMapper).selectById(99L);
        lockOrder.verify(projectMapper).selectActiveByIdForUpdate(27L);
    }

    @Test
    void taskCreationTransactionsUseReadCommittedSnapshots() throws Exception {
        Method batch = ProjectController.class.getMethod(
                "batchCreateTasks", Long.class, java.util.List.class);
        Method fill = ProjectController.class.getMethod("fillMissingTasks", Long.class);

        assertEquals(Isolation.READ_COMMITTED,
                batch.getAnnotation(Transactional.class).isolation());
        assertEquals(Isolation.READ_COMMITTED,
                fill.getAnnotation(Transactional.class).isolation());
    }

    @Test
    void rejectsMissingAndBlankDestinationTableBeforeDatabaseWork() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(18L);
        when(projectMapper.selectById(18L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(18L)).thenReturn(project);
        ProjectController controller = controller(projectMapper, taskMapper, connectionFactory);

        Map<String, Object> missing = task("orders");
        Result<?> missingResult = controller.batchCreateTasks(18L, Collections.singletonList(missing));
        Map<String, Object> blank = task("customers");
        blank.put("destTable", "   ");
        Result<?> blankResult = controller.batchCreateTasks(18L, Collections.singletonList(blank));

        assertEquals(400, missingResult.getCode());
        assertEquals("project.task.destinationRequired", missingResult.getMessageKey());
        assertEquals(400, blankResult.getCode());
        assertEquals("project.task.destinationRequired", blankResult.getMessageKey());
        verifyNoInteractions(taskMapper, connectionFactory);
    }

    @Test
    void rejectsDuplicateDestinationWithinBatchUsingConservativeNormalization() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(19L);
        when(projectMapper.selectById(19L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(19L)).thenReturn(project);
        ProjectController controller = controller(projectMapper, taskMapper, connectionFactory);
        Map<String, Object> first = task("orders_a");
        first.put("destSchema", " Sales ");
        first.put("destTable", " Orders ");
        Map<String, Object> second = task("orders_b");
        second.put("destSchema", "sales");
        second.put("destTable", "orders");

        Result<?> result = controller.batchCreateTasks(19L, Arrays.asList(first, second));

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationConflict", result.getMessageKey());
        assertNotNull(result.getMessageArgs());
        assertEquals("sales.orders", result.getMessageArgs()[0]);
        verify(taskMapper, never()).insert(any());
        verifyNoInteractions(connectionFactory);
    }

    @Test
    void rejectsDestinationAlreadyUsedByExistingProjectTask() {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(20L);
        when(projectMapper.selectById(20L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(20L)).thenReturn(project);
        MigrationTask existing = new MigrationTask();
        existing.setProjectId(20L);
        existing.setDestSchema("PUBLIC");
        existing.setDestTable(" Customer ");
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(existing));
        ProjectController controller = controller(projectMapper, taskMapper, connectionFactory);
        Map<String, Object> requested = task("customer_source");
        requested.put("destSchema", " public ");
        requested.put("destTable", "customer");

        Result<?> result = controller.batchCreateTasks(20L, Collections.singletonList(requested));

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationConflict", result.getMessageKey());
        assertEquals("public.customer", result.getMessageArgs()[0]);
        verify(taskMapper, never()).insert(any());
        verifyNoInteractions(connectionFactory);
    }

    @Test
    void treatsBlankSchemaAsResolvedDefaultWhenCheckingExistingTasks() throws Exception {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(21L);
        project.setDestSchema(" ");
        when(projectMapper.selectById(21L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(21L)).thenReturn(project);
        DataSource destination = destination(99L, "POSTGRESQL");
        when(dataSourceMapper.selectById(99L)).thenReturn(destination);
        Connection destinationConnection = mock(Connection.class);
        when(destinationConnection.getSchema()).thenReturn("public");
        when(connectionFactory.getConnection(destination)).thenReturn(destinationConnection);
        MigrationTask existing = new MigrationTask();
        existing.setProjectId(21L);
        existing.setDestSchema(" ");
        existing.setDestTable("Orders");
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(existing));
        ProjectController controller = controller(projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        Map<String, Object> requested = task("orders_source");
        requested.put("destSchema", " PUBLIC ");
        requested.put("destTable", " orders ");

        Result<?> result = controller.batchCreateTasks(21L, Collections.singletonList(requested));

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationConflict", result.getMessageKey());
        assertEquals("PUBLIC.orders", result.getMessageArgs()[0]);
        verify(destinationConnection).close();
        verify(taskMapper, never()).insert(any());
    }

    @Test
    void persistsResolvedMysqlDatabaseForBlankDestinationSchema() throws Exception {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MigrationProject project = project(22L);
        project.setSrcSourceId(98L);
        project.setDestSchema("");
        when(projectMapper.selectById(22L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(22L)).thenReturn(project);
        DataSource destination = destination(99L, "MYSQL");
        destination.setDbName("app_db");
        when(dataSourceMapper.selectById(99L)).thenReturn(destination);
        when(taskMapper.selectList(any())).thenReturn(Collections.emptyList());
        ProjectController controller = controller(projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        wireSourceMetadata(controller, dataSourceMapper, connectionFactory, "POSTGRESQL");
        Map<String, Object> requested = task("orders_source");
        requested.put("destSchema", " ");
        requested.put("destTable", " Orders ");

        Result<?> result = controller.batchCreateTasks(22L, Collections.singletonList(requested));

        assertEquals(0, result.getCode());
        ArgumentCaptor<MigrationTask> inserted = ArgumentCaptor.forClass(MigrationTask.class);
        verify(taskMapper).insert(inserted.capture());
        assertEquals("app_db", inserted.getValue().getDestSchema());
        assertEquals("Orders", inserted.getValue().getDestTable());
        verify(connectionFactory).getConnection(any());
    }

    @Test
    void fillMissingTasksRejectsNewSourceTableThatWouldReuseOccupiedDestination() throws Exception {
        MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
        MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        MetadataExtractorFactory extractorFactory = mock(MetadataExtractorFactory.class);
        MetadataExtractor extractor = mock(MetadataExtractor.class);
        MigrationProject project = project(23L);
        project.setSrcSourceId(98L);
        project.setSrcSchema("public");
        MigrationProject otherProject = project(230L);
        otherProject.setDestSourceId(100L);
        when(projectMapper.selectById(23L)).thenReturn(project);
        when(projectMapper.selectActiveByIdForUpdate(23L)).thenReturn(project);
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(project, otherProject));
        DataSource source = destination(98L, "POSTGRESQL");
        DataSource destination = destination(99L, "POSTGRESQL");
        destination.setHost("localhost");
        DataSource equivalentDestination = destination(100L, "POSTGRESQL");
        equivalentDestination.setHost("127.0.0.1");
        when(dataSourceMapper.selectById(98L)).thenReturn(source);
        when(dataSourceMapper.selectById(99L)).thenReturn(destination);
        when(dataSourceMapper.selectList(null)).thenReturn(
                Arrays.asList(destination, equivalentDestination));
        MigrationTask existing = new MigrationTask();
        existing.setProjectId(230L);
        existing.setSrcSchema("archive");
        existing.setSrcTable("legacy_orders");
        existing.setDestSchema("public");
        existing.setDestTable("orders");
        when(taskMapper.selectList(any())).thenReturn(Collections.singletonList(existing));
        Connection sourceConnection = mock(Connection.class);
        when(connectionFactory.getConnection(source)).thenReturn(sourceConnection);
        when(extractorFactory.getExtractor("POSTGRESQL")).thenReturn(extractor);
        TableMeta newSourceTable = new TableMeta();
        newSourceTable.setSchemaName("public");
        newSourceTable.setTableName("Orders");
        when(extractor.extractTables(sourceConnection, "public"))
                .thenReturn(Collections.singletonList(newSourceTable));
        ProjectController controller = controller(projectMapper, taskMapper, dataSourceMapper, connectionFactory);
        ReflectionTestUtils.setField(controller, "metadataExtractorFactory", extractorFactory);

        Result<?> result = controller.fillMissingTasks(23L);

        assertEquals(409, result.getCode());
        assertEquals("project.task.destinationConflict", result.getMessageKey());
        assertEquals("public.Orders", result.getMessageArgs()[0]);
        verify(taskMapper, never()).insert(any());
        verify(sourceConnection).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"commitPending", "commitOutcomeUnknown", "targetRowMismatch", "checkpointReconciliationRequired",
            "task.commitPending", "task.commitOutcomeUnknown", "task.targetRowMismatch", "task.checkpointReconciliationRequired"})
    void deletionCannotEraseUnresolvedTargetEvidence(String code) {
        assertDeletionOutcome(code, 0L, 409);
    }

    @Test
    void deletionCannotEraseAnOrphanedShardCommitIntent() {
        assertDeletionOutcome(null, 1L, 409);
    }

    @Test
    void ordinaryFailedProjectsCanStillBeDeleted() {
        assertDeletionOutcome("sourceUnavailable", 0L, 0);
    }

    private void assertDeletionOutcome(String code, long pendingShards, int expectedCode) {
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        com.sqlmanager.mapper.MigrationShardCkptMapper shards = mock(com.sqlmanager.mapper.MigrationShardCkptMapper.class);
        when(projects.selectActiveByIdForUpdate(30L)).thenReturn(project(30L));
        when(projects.selectById(30L)).thenReturn(project(30L));
        MigrationTask task = new MigrationTask();
        task.setId(31L); task.setProjectId(30L); task.setStatus(4); task.setFailureCode(code);
        when(tasks.selectList(any())).thenReturn(Collections.singletonList(task));
        when(shards.selectCount(any())).thenReturn(pendingShards);
        ProjectController controller = controller(projects, tasks, mock(JdbcConnectionFactory.class));
        ReflectionTestUtils.setField(controller, "shardCkptMapper", shards);

        assertEquals(expectedCode, controller.delete(30L).getCode());

        if (expectedCode == 409) {
            verify(shards, never()).delete(any());
            verify(tasks, never()).delete(any());
            verify(projects, never()).deleteById(30L);
        } else {
            verify(shards).delete(any());
            verify(tasks).delete(any());
            verify(projects).deleteById(30L);
        }
    }

    private ProjectController controller(MigrationProjectMapper projectMapper,
                                         MigrationTaskMapper taskMapper,
                                         JdbcConnectionFactory connectionFactory) {
        DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
        DataSource destination = destination(99L, "POSTGRESQL");
        when(dataSourceMapper.selectById(99L)).thenReturn(destination);
        return controller(projectMapper, taskMapper, dataSourceMapper, connectionFactory);
    }

    private ProjectController controller(MigrationProjectMapper projectMapper,
                                         MigrationTaskMapper taskMapper,
                                         DataSourceMapper dataSourceMapper,
                                         JdbcConnectionFactory connectionFactory) {
        ProjectController controller = new ProjectController();
        when(taskMapper.insert(any())).thenReturn(1);
        ReflectionTestUtils.setField(controller, "projectMapper", projectMapper);
        ReflectionTestUtils.setField(controller, "taskMapper", taskMapper);
        ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSourceMapper);
        ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connectionFactory);
        ReflectionTestUtils.setField(controller, "repairGuard", mock(com.sqlmanager.service.validation.ValidationRepairGuard.class));
        ReflectionTestUtils.setField(controller, "defaultBatchSize", 10000);
        return controller;
    }

    private void wireSourceMetadata(ProjectController controller, DataSourceMapper sources,
                                    JdbcConnectionFactory connections, String sourceType) {
        DataSource source = destination(98L, sourceType);
        when(sources.selectById(98L)).thenReturn(source);
        MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
        MetadataExtractor extractor = mock(MetadataExtractor.class);
        when(metadata.isSupported(sourceType)).thenReturn(true);
        when(metadata.getExtractor(sourceType)).thenReturn(extractor);
        when(extractor.extractFullTable(any(), any(), any())).thenReturn(TableMeta.builder().columns(Arrays.asList(
                ColumnMeta.builder().columnName("id").jdbcType(java.sql.Types.INTEGER).build(),
                ColumnMeta.builder().columnName("created_at").jdbcType(java.sql.Types.TIMESTAMP).build())).build());
        try { when(connections.getConnection(source)).thenReturn(mock(Connection.class)); }
        catch (Exception failure) { throw new AssertionError(failure); }
        ReflectionTestUtils.setField(controller, "metadataExtractorFactory", metadata);
    }

    private MigrationProject project(Long id) {
        MigrationProject project = new MigrationProject();
        project.setId(id);
        project.setDestSourceId(99L);
        project.setDestSchema("public");
        return project;
    }

    private DataSource destination(Long id, String dbType) {
        DataSource dataSource = new DataSource();
        dataSource.setId(id);
        dataSource.setDbType(dbType);
        dataSource.setHost("db.example.test");
        dataSource.setPort(5432);
        dataSource.setDbName("application");
        return dataSource;
    }

    private Map<String, Object> task(String sourceTable) {
        Map<String, Object> task = new HashMap<>();
        task.put("srcTable", sourceTable);
        return task;
    }
}
