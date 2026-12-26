package com.sqlmanager.service;

import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RowCountPrefetchServiceTest {
    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "HIGHGO"})
    void prefetchUsesTheExactSchemaTableAndTimeColumn(String dbType) throws Exception {
        MigrationTask task = new MigrationTask();
        task.setProjectId(11L);
        task.setSrcSchema("SRC");
        task.setSrcTable("ORD\"ERS");
        task.setTimeField("CREATED_AT");
        task.setTimeEnd("2026-01-01 00:00:00");
        MigrationProject project = new MigrationProject();
        project.setSrcSourceId(21L);
        DataSource source = new DataSource();
        source.setDbType(dbType);
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        DataSourceMapper sources = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(tasks.selectById(31L)).thenReturn(task);
        when(projects.selectById(11L)).thenReturn(project);
        when(sources.selectById(21L)).thenReturn(source);
        when(connections.getConnection(source)).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(mock(ResultSet.class));
        RowCountPrefetchService service = TestExecutionGate.wire(new RowCountPrefetchService());
        ReflectionTestUtils.setField(service, "taskMapper", tasks);
        ReflectionTestUtils.setField(service, "projectMapper", projects);
        ReflectionTestUtils.setField(service, "dataSourceMapper", sources);
        ReflectionTestUtils.setField(service, "jdbcConnectionFactory", connections);

        ReflectionTestUtils.invokeMethod(service, "countAndStore", 31L);

        verify(statement).executeQuery("SELECT COUNT(*) FROM \"SRC\".\"ORD\"\"ERS\" "
                + "WHERE (\"CREATED_AT\" <= TIMESTAMP '2026-01-01 00:00:00')");
    }
}
