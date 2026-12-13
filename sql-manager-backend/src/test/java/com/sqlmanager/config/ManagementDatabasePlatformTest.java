package com.sqlmanager.config;

import com.baomidou.mybatisplus.annotation.DbType;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementDatabasePlatformTest {

    @Test
    void mapsSupportedPlatformNamesToPaginationDialectsAndRuntimeSql() {
        assertPlatform("MYSQL", ManagementDatabasePlatform.MYSQL, DbType.MYSQL,
                "classpath:sql/schema-mysql.sql", "classpath:sql/data-mysql.sql");
        assertPlatform("postgresql", ManagementDatabasePlatform.POSTGRESQL, DbType.POSTGRE_SQL,
                "classpath:sql/schema-postgresql.sql", "classpath:sql/data-postgresql.sql");
        assertPlatform(" H2 ", ManagementDatabasePlatform.H2, DbType.H2,
                "classpath:sql/schema-h2.sql", "classpath:sql/data-h2.sql");
    }

    @Test
    void rejectsUnknownManagementDatabasePlatforms() {
        assertThrows(IllegalArgumentException.class, () -> ManagementDatabasePlatform.from("oracle"));
        assertThrows(IllegalArgumentException.class, () -> ManagementDatabasePlatform.from(" "));
    }

    @Test
    void rejectsAPlatformThatDoesNotMatchTheManagementJdbcUrl() {
        assertThrows(IllegalArgumentException.class, () -> ManagementDatabaseConfiguration.validateDataSourceUrl(
                ManagementDatabasePlatform.MYSQL, "jdbc:postgresql://localhost/sql_manager"));
        assertThrows(IllegalArgumentException.class, () -> ManagementDatabaseConfiguration.validateDataSourceUrl(
                ManagementDatabasePlatform.POSTGRESQL, "jdbc:mysql://localhost/sql_manager"));
        ManagementDatabaseConfiguration.validateDataSourceUrl(
                ManagementDatabasePlatform.MYSQL, "jdbc:mysql://localhost:3306/sql_manager");
        ManagementDatabaseConfiguration.validateDataSourceUrl(
                ManagementDatabasePlatform.H2, "jdbc:h2:mem:sql_manager");
    }

    @Test
    void usesPlatformLocationsUnlessDeploymentProvidesAnExplicitOverride() {
        List<String> defaults = ManagementDatabaseConfiguration.selectLocations("",
                ManagementDatabasePlatform.MYSQL.getSchemaLocation());
        assertEquals(1, defaults.size());
        assertEquals("classpath:sql/schema-mysql.sql", defaults.get(0));

        List<String> override = ManagementDatabaseConfiguration.selectLocations(
                "classpath:sql/custom-schema.sql, classpath:sql/custom-extension.sql",
                ManagementDatabasePlatform.MYSQL.getSchemaLocation());
        assertEquals(2, override.size());
        assertEquals("classpath:sql/custom-schema.sql", override.get(0));
        assertEquals("classpath:sql/custom-extension.sql", override.get(1));
    }

    @Test
    void initializesTheH2RuntimeSchemaSelectedByThePlatform() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        // H2 脚本不能依赖 PostgreSQL 兼容模式；本机常见的 MySQL 模式也必须可启动。
        dataSource.setURL("jdbc:h2:mem:management-platform-test;MODE=MySQL;DB_CLOSE_DELAY=-1");

        SqlInitializationProperties properties = new SqlInitializationProperties();
        properties.setMode(DatabaseInitializationMode.ALWAYS);
        ManagementDatabaseConfiguration configuration = new ManagementDatabaseConfiguration();
        RuntimeExecutionGate gate = new RuntimeExecutionGate(60000);
        try (ManagementLockSession maintenance = ManagementLockSession.open(ManagementDatabasePlatform.H2,
                "SINGLE_PROCESS_SMOKE", dataSource.getURL(), null, null, 2000)) {
            assertTrue(maintenance.acquire());
            maintenance.initializeOwner("test", "first initialization", "isolated single-process H2 fixture");
        }
        try (ManagementInstanceGuard guard = new ManagementInstanceGuard(gate,
                () -> ManagementLockSession.open(ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE",
                        dataSource.getURL(), null, null, 2000), 1000)) {
        SqlDataSourceScriptDatabaseInitializer initializer = configuration.managementDatabaseScriptInitializer(
                dataSource, properties, ManagementDatabasePlatform.H2, guard,
                new ManagementSchemaManager(dataSource, gate, false), gate, "", "");
        initializer.setResourceLoader(new DefaultResourceLoader());
        initializer.afterPropertiesSet();

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM t_migration_config")) {
            assertTrue(result.next());
            assertEquals(0, result.getInt(1));
            assertTrue(connection.getMetaData().getColumns(null, null, "T_MIGRATION_TASK", "FAILURE_CODE").next());
            assertTrue(connection.getMetaData().getColumns(null, null, "T_MIGRATION_TASK", "FAILURE_ARGS").next());
            statement.executeUpdate("INSERT INTO t_type_mapping "
                    + "(src_db_type, dest_db_type, src_type, dest_type, priority, is_system) "
                    + "VALUES ('ORACLE', 'MYSQL', 'NUMBER', 'DECIMAL', 100, 1)");
            assertThrows(SQLException.class, () -> statement.executeUpdate("INSERT INTO t_type_mapping "
                    + "(src_db_type, dest_db_type, src_type, dest_type, priority, is_system) "
                    + "VALUES ('ORACLE', 'MYSQL', 'NUMBER', 'DECIMAL', 200, 1)"));
        }
        }
    }

    private void assertPlatform(String configured, ManagementDatabasePlatform expectedPlatform, DbType expectedDialect,
                                String expectedSchema, String expectedData) {
        ManagementDatabasePlatform platform = ManagementDatabasePlatform.from(configured);
        assertEquals(expectedPlatform, platform);
        assertEquals(expectedDialect, platform.getMybatisDbType());
        assertEquals(expectedSchema, platform.getSchemaLocation());
        assertEquals(expectedData, platform.getDataLocation());
        assertTrue(classPathResource(platform.getSchemaLocation()).exists());
        assertTrue(classPathResource(platform.getDataLocation()).exists());
    }

    private ClassPathResource classPathResource(String location) {
        return new ClassPathResource(location.substring("classpath:".length()));
    }
}
