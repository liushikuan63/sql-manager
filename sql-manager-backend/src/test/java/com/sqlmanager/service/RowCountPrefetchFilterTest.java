package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;

class RowCountPrefetchFilterTest {
    @Test
    void unsupportedVendorPredicatesAreRejectedBeforeOpeningASourceConnection() {
        assertRejectedBeforeConnection("ORACLE", "state = 'READY'", null, null);
        assertRejectedBeforeConnection("DAMENG", "state = 'READY'", null, null);
    }

    @Test
    void malformedPersistedScopeCannotProduceAPrefetchedCount() {
        assertRejectedBeforeConnection("POSTGRESQL", "LOWER(state) = 'ready'", null, null);
        assertRejectedBeforeConnection("MYSQL", "id IN (SELECT id FROM secrets)", null, null);
        assertRejectedBeforeConnection("POSTGRESQL", null, "created_at", "invalid-date");
        assertRejectedBeforeConnection("POSTGRESQL", null, null, "2026-01-01 00:00:00");
    }

    private void assertRejectedBeforeConnection(String dbType, String predicate, String timeField, String timeStart) {
        MigrationTask task = new MigrationTask();
        task.setId(31L);
        task.setProjectId(11L);
        task.setSrcSchema("public");
        task.setSrcTable("records");
        task.setMigrateMode(3);
        task.setWhereCondition(predicate);
        task.setTimeField(timeField);
        task.setTimeStart(timeStart);
        MigrationTaskMapper tasks = mock(MigrationTaskMapper.class);
        MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
        DataSourceMapper sources = mock(DataSourceMapper.class);
        JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        MigrationProject project = new MigrationProject();
        project.setId(11L);
        project.setSrcSourceId(21L);
        DataSource source = new DataSource();
        source.setId(21L);
        source.setDbType(dbType);
        when(tasks.selectById(31L)).thenReturn(task);
        when(projects.selectById(11L)).thenReturn(project);
        when(sources.selectById(21L)).thenReturn(source);
        RowCountPrefetchService service = com.sqlmanager.config.TestExecutionGate.wire(new RowCountPrefetchService());
        ReflectionTestUtils.setField(service, "taskMapper", tasks);
        ReflectionTestUtils.setField(service, "projectMapper", projects);
        ReflectionTestUtils.setField(service, "dataSourceMapper", sources);
        ReflectionTestUtils.setField(service, "jdbcConnectionFactory", connections);

        ReflectionTestUtils.invokeMethod(service, "countAndStore", 31L);

        verifyNoInteractions(connections);
        verify(tasks, never()).update(isNull(), any());
    }

    @Test
    void persistsTheCountOfTheParenthesizedFilterWithinTheTimeWindow() throws Exception {
        DriverManagerDataSource manager = new DriverManagerDataSource("jdbc:h2:mem:prefetch-manager-" + UUID.randomUUID(), "sa", "");
        try (Connection keepAlive = manager.getConnection();
             Connection source = DriverManager.getConnection("jdbc:h2:mem:prefetch-source-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE")) {
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(keepAlive);
            try (Statement statement = source.createStatement()) {
                statement.execute("CREATE TABLE records (id INT, state VARCHAR(20), created_at TIMESTAMP)");
                statement.execute("INSERT INTO records VALUES (1,'READY',TIMESTAMP '2025-01-01 00:00:00'),"
                        + "(2,'DONE',TIMESTAMP '2026-01-02 00:00:00'),(3,'OTHER',TIMESTAMP '2026-01-02 00:00:00')");
            }
            MybatisConfiguration configuration = new MybatisConfiguration(); configuration.setMapUnderscoreToCamelCase(true);
            MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean(); bean.setDataSource(manager); bean.setConfiguration(configuration);
            SqlSessionFactory factory = bean.getObject(); factory.getConfiguration().addMapper(MigrationTaskMapper.class);
            try (SqlSession session = factory.openSession(true)) {
                MigrationTaskMapper tasks = session.getMapper(MigrationTaskMapper.class);
                MigrationTask task = new MigrationTask(); task.setProjectId(11L); task.setSrcSchema("public"); task.setSrcTable("records");
                task.setDestSchema("public"); task.setDestTable("records"); task.setStatus(1); task.setMigrateMode(3);
                task.setCreateTime(java.time.LocalDateTime.now()); task.setUpdateTime(java.time.LocalDateTime.now());
                task.setWhereCondition("state = 'READY' OR state = 'DONE'"); task.setTimeField("created_at"); task.setTimeStart("2026-01-01 00:00:00");
                tasks.insert(task);
                MigrationProjectMapper projects = mock(MigrationProjectMapper.class);
                DataSourceMapper sources = mock(DataSourceMapper.class);
                JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
                MigrationProject project = new MigrationProject(); project.setId(11L); project.setSrcSourceId(21L);
                DataSource src = new DataSource(); src.setId(21L); src.setDbType("POSTGRESQL");
                when(projects.selectById(11L)).thenReturn(project); when(sources.selectById(21L)).thenReturn(src);
                when(connections.getConnection(src)).thenReturn(source);
                RowCountPrefetchService service = com.sqlmanager.config.TestExecutionGate.wire(new RowCountPrefetchService());
                ReflectionTestUtils.setField(service, "taskMapper", tasks); ReflectionTestUtils.setField(service, "projectMapper", projects);
                ReflectionTestUtils.setField(service, "dataSourceMapper", sources); ReflectionTestUtils.setField(service, "jdbcConnectionFactory", connections);

                ReflectionTestUtils.invokeMethod(service, "countAndStore", task.getId());

                session.clearCache();
                assertEquals(1L, tasks.selectById(task.getId()).getTotalRows());
            }
        }
    }
}
