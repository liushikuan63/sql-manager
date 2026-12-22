package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.MybatisPlusConfig;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DataSourcePaginationTest {
    @Test
    void tiedCreationTimesHaveStablePagesAndRespectFilters() throws Exception {
        DriverManagerDataSource db = new DriverManagerDataSource("jdbc:h2:mem:source-pages-" + UUID.randomUUID());
        try (Connection connection = db.getConnection(); Statement sql = connection.createStatement()) {
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).populate(connection);
            // Newest first even when its ID is smaller. The next 100 rows tie across the page boundary.
            sql.execute("INSERT INTO t_data_source (id,name,db_type,host,port,db_name,username,password,create_by,create_time,deleted) "
                    + "SELECT x,CONCAT('item-',x),CASE WHEN x=102 THEN 'MYSQL' ELSE 'POSTGRESQL' END,"
                    + "'localhost',5432,'sample','test','-',1,DATEADD('SECOND',CASE WHEN x=1 THEN 1 ELSE 0 END,CURRENT_TIMESTAMP),"
                    + "CASE WHEN x=103 THEN 1 ELSE 0 END FROM SYSTEM_RANGE(1,103)");
            MybatisConfiguration config = new MybatisConfiguration();
            config.setMapUnderscoreToCamelCase(true);
            config.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor(ManagementDatabasePlatform.H2));
            MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
            bean.setDataSource(db);
            bean.setConfiguration(config);
            try (SqlSession session = bean.getObject().openSession(true)) {
                config.addMapper(DataSourceMapper.class);
                DataSourceController controller = new DataSourceController();
                ReflectionTestUtils.setField(controller, "dataSourceMapper", session.getMapper(DataSourceMapper.class));
                int index = 0;
                for (int page = 1; page <= 2; page++) {
                    Page<?> result = (Page<?>) controller.list("item-", "POSTGRESQL", page, 100).getData();
                    assertEquals(101L, result.getTotal());
                    assertEquals(page == 1 ? 100 : 1, result.getRecords().size());
                    for (Object value : result.getRecords()) {
                        DataSource row = (DataSource) value;
                        assertEquals(index == 0 ? 1L : 102L - index, row.getId().longValue());
                        assertEquals("******", row.getPassword());
                        index++;
                    }
                }
                assertEquals(101, index);
            }
        }
    }
}
