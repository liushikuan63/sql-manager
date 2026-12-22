package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.MybatisPlusConfig;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ProjectControllerDashboardTest {
    private final ProjectController controller = new ProjectController();
    private final Queries queries = new Queries();
    private Connection keepAlive;
    private SqlSession session;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:dashboard-" + UUID.randomUUID());
        keepAlive = dataSource.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(keepAlive);
        try (Statement sql = keepAlive.createStatement()) {
            sql.execute("INSERT INTO t_migration_project (id,name,src_source_id,dest_source_id,src_schema,dest_schema,create_by,create_time) "
                    + "SELECT x, CONCAT('project-',x),11,12,'src','dst',1,DATEADD('SECOND',-x,CURRENT_TIMESTAMP) FROM SYSTEM_RANGE(1,501)");
            // Project 1 has no tasks. Project 2 includes a duplicate, two unreported states, an unknown state and a deleted failure.
            sql.execute("INSERT INTO t_migration_task (project_id,src_schema,src_table,dest_schema,dest_table,status,deleted) "
                    + "SELECT 2,'src','a','dst','b',s,d FROM (VALUES (1,0),(2,0),(2,0),(3,0),(4,0),(5,0),(6,0),(7,0),(8,0),(9,0),(4,1)) t(s,d)");
            sql.execute("INSERT INTO t_migration_task (project_id,src_schema,src_table,dest_schema,dest_table,status) "
                    + "SELECT x,'src','a','dst','b',3 FROM SYSTEM_RANGE(3,501)");
            sql.execute("INSERT INTO t_project_member (project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted) "
                    + "SELECT x,42,'VIEWER',1,1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CASE WHEN x=3 THEN 1 ELSE 0 END FROM SYSTEM_RANGE(2,4)");
        }
        // Measure all SELECTs at the database, including pagination counts whose MappedStatement can be cached across sessions.
        try (Statement sql = keepAlive.createStatement()) {
            sql.execute("SET QUERY_STATISTICS TRUE");
        }
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLogImpl(NoLoggingImpl.class);
        config.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor(ManagementDatabasePlatform.H2));
        config.addInterceptor(queries);
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        bean.setConfiguration(config);
        SqlSessionFactory factory = bean.getObject();
        config.addMapper(MigrationProjectMapper.class);
        config.addMapper(MigrationTaskMapper.class);
        session = factory.openSession(true);
        ReflectionTestUtils.setField(controller, "projectMapper", session.getMapper(MigrationProjectMapper.class));
        ReflectionTestUtils.setField(controller, "taskMapper", session.getMapper(MigrationTaskMapper.class));
    }

    @AfterEach
    void tearDown() throws Exception {
        RequestContextHolder.resetRequestAttributes();
        if (session != null) session.close();
        if (keepAlive != null) keepAlive.close();
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 100, 500})
    void oneGroupedQueryForThePageOnly(int size) throws SQLException {
        List<Map<String, Object>> records = list("ADMIN", null, size, 501L);
        assertEquals(size, records.size());
        for (int i = 0; i < size; i++) {
            Map<String, Object> row = records.get(i);
            assertEquals(i + 1L, row.get("id"));
            assertEquals(11L, row.get("srcSourceId"));
            assertEquals("dst", row.get("destSchema"));
            if (i == 0) assertCounts(row, 0, 0, 0, 0, 0, 0, 0);
            else if (i == 1) assertCounts(row, 10, 1, 2, 1, 1, 1, 1);
            else assertCounts(row, 1, 0, 0, 1, 0, 0, 0);
        }
        assertGroupedQuery(records);
    }

    @Test
    void viewerOnlyGetsActiveMembershipsAndNoSourceFields() throws SQLException {
        List<Map<String, Object>> records = list("VIEWER", null, 500, 2L);
        assertEquals(2, records.size());
        assertEquals(2L, records.get(0).get("id"));
        assertEquals(4L, records.get(1).get("id"));
        assertCounts(records.get(0), 10, 1, 2, 1, 1, 1, 1);
        assertCounts(records.get(1), 1, 0, 0, 1, 0, 0, 0);
        for (Map<String, Object> row : records) {
            for (String key : Arrays.asList("srcSourceId", "destSourceId", "srcSchema", "destSchema")) {
                assertFalse(row.containsKey(key), key);
            }
        }
        assertGroupedQuery(records);
    }

    @Test
    void emptyPageSkipsTaskQuery() throws SQLException {
        assertTrue(list("ADMIN", "absent", 10, 0L).isEmpty());
        assertTrue(queries.tasks.isEmpty());
        assertEquals(1, selectCount(), "only the project count");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(String role, String name, int size, long total) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", 42L);
        request.setAttribute("role", role);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Result<?> result = controller.list(name, 1, size);
        assertEquals(0, result.getCode());
        Map<String, Object> page = (Map<String, Object>) result.getData();
        assertEquals(total, page.get("total"));
        assertEquals((long) size, page.get("size"));
        assertEquals(1L, page.get("current"));
        return (List<Map<String, Object>>) page.get("records");
    }

    private static void assertCounts(Map<String, Object> row, int total, int pending, int running, int completed,
                                     int failed, int queued, int cancelling) {
        assertEquals(total, row.get("taskTotal"));
        assertEquals(pending, row.get("taskPending"));
        assertEquals(running, row.get("taskRunning"));
        assertEquals(completed, row.get("taskCompleted"));
        assertEquals(failed, row.get("taskFailed"));
        assertEquals(queued, row.get("taskQueued"));
        assertEquals(cancelling, row.get("taskCancelling"));
    }

    private int selectCount() throws SQLException {
        try (Statement sql = keepAlive.createStatement();
             ResultSet result = sql.executeQuery("SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                     + "WHERE LOWER(SQL_STATEMENT) LIKE 'select %'")) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private void assertGroupedQuery(List<Map<String, Object>> records) throws SQLException {
        assertEquals(1, queries.tasks.size(), "task SQL executions");
        assertEquals(3, selectCount(), "project count + page + task counts");
        BoundSql query = queries.tasks.get(0);
        String sql = query.getSql().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        assertTrue(sql.contains("groupbyproject_id,status"), sql);
        assertEquals(records.stream().map(r -> r.get("id")).collect(Collectors.toSet()),
                query.getParameterMappings().stream().map(p -> query.getAdditionalParameter(p.getProperty()))
                        .collect(Collectors.toSet()));
    }

    // Count only executed MyBatis queries, not setup SQL or cache hits.
    @Intercepts(@Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class}))
    static class Queries implements Interceptor {
        final List<BoundSql> tasks = new ArrayList<>();

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            Object result = invocation.proceed();
            BoundSql query = ((StatementHandler) invocation.getTarget()).getBoundSql();
            if (query.getSql().toLowerCase(Locale.ROOT).contains("t_migration_task")) tasks.add(query);
            return result;
        }
    }
}
