package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.validation.RowCountValidator;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.mapper.ValidationReportMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import com.sqlmanager.service.validation.ValidationJobService;
import com.sqlmanager.service.validation.ValidationServiceTestSupport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskControllerValidationTest {

    private final java.util.List<ValidationJobService> services = new java.util.ArrayList<>();

    @AfterEach
    void closeServices() { services.forEach(ValidationJobService::shutdown); }

    private static final String PRIVATE_DIAGNOSTIC = "private-driver-host-and-credential-detail";

    @ParameterizedTest
    @CsvSource({"0,0,1,0", "4,4,1,0", "4,2,2,2"})
    void persistsSuccessfulExecutionWithoutChangingHistoricalConclusions(long sourceRows, long targetRows,
                                                                        int expectedConclusion, long diff)
            throws Exception {
        Fixture fixture = new Fixture(sourceRows, targetRows);

        Result<?> response = fixture.controller.validate(71L, null);

        assertEquals(0, response.getCode());
        ValidationReport report = fixture.savedReport();
        assertEquals(expectedConclusion, report.getResult());
        assertEquals(sourceRows, report.getSrcCount());
        assertEquals(targetRows, report.getDestCount());
        assertEquals(diff, report.getDiffCount());
        assertEquals(1, report.getCheckType());
        assertEquals(71L, report.getTaskId());
        assertNotNull(report.getDurationMs());
        assertEquals(901L, ((Map<?, ?>) response.getData()).get("reportId"));
        fixture.assertConnectionsClosed();
    }

    @Test
    void sourceQueryFailurePersistsIndeterminateReportAndClosesConnections() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.source.statement.executeQuery(anyString())).thenThrow(new SQLException(PRIVATE_DIAGNOSTIC));

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        fixture.assertConnectionsClosed();
    }

    @Test
    void targetTimeoutPersistsIndeterminateReportInsteadOfKnownSourceCount() throws Exception {
        Fixture fixture = new Fixture(7, 0);
        when(fixture.target.statement.executeQuery(anyString())).thenThrow(new SQLTimeoutException(PRIVATE_DIAGNOSTIC));

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        fixture.assertConnectionsClosed();
    }

    @Test
    void missingCountRowPersistsIndeterminateReport() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.source.resultSet.next()).thenReturn(false);

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        fixture.assertConnectionsClosed();
    }

    @Test
    void countConversionFailurePersistsIndeterminateReport() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.target.resultSet.getLong(1)).thenThrow(new SQLException(PRIVATE_DIAGNOSTIC));

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        fixture.assertConnectionsClosed();
    }

    @Test
    void sourceConnectionFailureStillPersistsFailedExecution() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.connectionFactory.getConnection(fixture.sourceDataSource))
                .thenThrow(new SQLException(PRIVATE_DIAGNOSTIC));

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        verify(fixture.connectionFactory, never()).getConnection(fixture.targetDataSource);
    }

    @Test
    void targetConnectionFailurePersistsFailureAndClosesAlreadyOpenedSource() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.connectionFactory.getConnection(fixture.targetDataSource))
                .thenThrow(new SQLException(PRIVATE_DIAGNOSTIC));

        fixture.assertSavedExecutionFailure(fixture.controller.validate(71L, null));
        verify(fixture.source.connection).close();
    }

    @Test
    void reportInsertFailureDoesNotClaimAReportWasSavedOrExposeDriverDetails() throws Exception {
        Fixture fixture = new Fixture(0, 0);
        when(fixture.reportMapper.insert(any(ValidationReport.class)))
                .thenThrow(new IllegalStateException(PRIVATE_DIAGNOSTIC));

        Result<?> response = fixture.controller.validate(71L, null);

        assertSanitizedExecutionFailure(response);
        assertTrue(response.getData() == null || ((Map<?, ?>) response.getData()).get("reportId") == null);
        verify(fixture.reportMapper, times(1)).insert(any(ValidationReport.class));
        // Durable admission precedes JDBC access: failure here must not open a source or target.
        verify(fixture.connectionFactory, never()).getConnection(any(DataSource.class));
    }

    private static void assertSanitizedExecutionFailure(Result<?> response) {
        assertNotEquals(0, response.getCode());
        assertEquals("validation.executionFailed", response.getMessageKey());
        assertFalse(String.valueOf(response.getMessage()).contains(PRIVATE_DIAGNOSTIC));
        assertFalse(String.valueOf(response.getData()).contains(PRIVATE_DIAGNOSTIC));
    }

    private final class Fixture {
        private final TaskController controller = com.sqlmanager.config.TestExecutionGate.wire(new TaskController());
        private final ValidationReportMapper reportMapper = mock(ValidationReportMapper.class);
        private final JdbcConnectionFactory connectionFactory = mock(JdbcConnectionFactory.class);
        private final DataSource sourceDataSource = new DataSource();
        private final DataSource targetDataSource = new DataSource();
        private final CountQuery source;
        private final CountQuery target;

        private Fixture(long sourceCount, long targetCount) throws Exception {
            source = new CountQuery(sourceCount);
            target = new CountQuery(targetCount);
            MigrationTaskMapper taskMapper = mock(MigrationTaskMapper.class);
            MigrationProjectMapper projectMapper = mock(MigrationProjectMapper.class);
            DataSourceMapper dataSourceMapper = mock(DataSourceMapper.class);
            MigrationTask task = new MigrationTask();
            task.setId(71L);
            task.setProjectId(11L);
            task.setStatus(3);
            task.setSrcTable("records");
            task.setDestTable("records");
            MigrationProject project = new MigrationProject();
            project.setId(11L);
            project.setSrcSourceId(21L);
            project.setDestSourceId(22L);
            sourceDataSource.setId(21L);
            sourceDataSource.setDbType("MYSQL");
            targetDataSource.setId(22L);
            targetDataSource.setDbType("MYSQL");
            when(taskMapper.selectById(71L)).thenReturn(task);
            when(projectMapper.selectById(11L)).thenReturn(project);
            when(dataSourceMapper.selectById(21L)).thenReturn(sourceDataSource);
            when(dataSourceMapper.selectById(22L)).thenReturn(targetDataSource);
            when(connectionFactory.getConnection(sourceDataSource)).thenReturn(source.connection);
            when(connectionFactory.getConnection(targetDataSource)).thenReturn(target.connection);
            when(reportMapper.insert(any(ValidationReport.class))).thenAnswer(invocation -> {
                ((ValidationReport) invocation.getArgument(0)).setId(901L);
                return 1;
            });
            ReflectionTestUtils.setField(controller, "taskMapper", taskMapper);
            ReflectionTestUtils.setField(controller, "projectMapper", projectMapper);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", dataSourceMapper);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connectionFactory);
            ReflectionTestUtils.setField(controller, "rowCountValidator", new RowCountValidator());
            ReflectionTestUtils.setField(controller, "validationReportMapper", reportMapper);
            when(reportMapper.update(org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(1);
            ValidationJobService service = ValidationServiceTestSupport.wire(taskMapper, projectMapper, dataSourceMapper, reportMapper, connectionFactory);
            service.initialize();
            services.add(service);
            ReflectionTestUtils.setField(controller, "validationJobService", service);
        }

        private ValidationReport savedReport() {
            ArgumentCaptor<ValidationReport> captor = ArgumentCaptor.forClass(ValidationReport.class);
            verify(reportMapper).insert(captor.capture());
            return captor.getValue();
        }

        private void assertSavedExecutionFailure(Result<?> response) {
            assertSanitizedExecutionFailure(response);
            ValidationReport report = savedReport();
            assertEquals(3, report.getResult());
            assertEquals(1, report.getCheckType());
            assertEquals(71L, report.getTaskId());
            assertNull(report.getSrcCount());
            assertNull(report.getDestCount());
            assertNull(report.getDiffCount());
            assertNotNull(report.getDurationMs());
            assertFalse(String.valueOf(report.getDiffDetail()).contains(PRIVATE_DIAGNOSTIC));
            Map<?, ?> data = (Map<?, ?>) response.getData();
            assertNotNull(data);
            assertEquals(901L, data.get("reportId"));
            assertNull(data.get("srcCount"));
            assertNull(data.get("destCount"));
            assertNull(data.get("diffCount"));
        }

        private void assertConnectionsClosed() throws Exception {
            verify(source.connection).close();
            verify(target.connection).close();
        }
    }

    private static final class CountQuery {
        private final Connection connection = mock(Connection.class);
        private final Statement statement = mock(Statement.class);
        private final ResultSet resultSet = mock(ResultSet.class);

        private CountQuery(long count) throws Exception {
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true, false);
            when(resultSet.getLong(1)).thenReturn(count);
        }
    }
}
