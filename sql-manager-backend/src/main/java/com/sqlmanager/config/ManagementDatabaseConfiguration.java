package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Selects management-database SQL scripts after validating the configured platform. */
@Configuration
@EnableConfigurationProperties(SqlInitializationProperties.class)
public class ManagementDatabaseConfiguration {

    @Bean
    public ManagementDatabasePlatform managementDatabasePlatform(
            @Value("${app.management-database.platform:POSTGRESQL}") String configuredPlatform,
            @Value("${spring.datasource.url:}") String dataSourceUrl) {
        ManagementDatabasePlatform platform = ManagementDatabasePlatform.from(configuredPlatform);
        validateDataSourceUrl(platform, dataSourceUrl);
        return platform;
    }

    /**
     * Replaces Boot's default initializer so script selection and MyBatis use the
     * same validated platform. SQL_SCHEMA_LOCATIONS and SQL_DATA_LOCATIONS remain
     * available as explicit, deployment-owned overrides.
     */
    @Bean
    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            @Value("${app.management-database.schema-locations:}") String schemaLocations,
            @Value("${app.management-database.data-locations:}") String dataLocations) {
        DatabaseInitializationSettings settings = SqlDataSourceScriptDatabaseInitializer.getSettings(properties);
        settings.setSchemaLocations(selectLocations(schemaLocations, platform.getSchemaLocation()));
        settings.setDataLocations(selectLocations(dataLocations, platform.getDataLocation()));
        return new SqlDataSourceScriptDatabaseInitializer(dataSource, settings) {
            @Override
            public boolean initializeDatabase() {
                try {
                    guard.start();
                    schemaManager.prepareSqlInitialization();
                    boolean initialized = super.initializeDatabase();
                    executionGate.assertOwnershipHeld();
                    executionGate.complete(RuntimeExecutionGate.Stage.SQL_INITIALIZED);
                    return initialized;
                } catch (RuntimeException failure) {
                    executionGate.failClosed("MANAGEMENT_SQL_INITIALIZATION_FAILED");
                    throw failure;
                }
            }
        };
    }

    static List<String> selectLocations(String configuredLocations, String defaultLocation) {
        if (!StringUtils.hasText(configuredLocations)) {
            return Collections.singletonList(defaultLocation);
        }

        List<String> locations = new ArrayList<>();
        for (String location : StringUtils.commaDelimitedListToStringArray(configuredLocations)) {
            if (StringUtils.hasText(location)) {
                locations.add(location.trim());
            }
        }
        return locations.isEmpty() ? Collections.singletonList(defaultLocation) : locations;
    }

    /**
     * The selected scripts and MyBatis pagination dialect must describe the same
     * database as the JDBC URL. Checking the normal JDBC prefix before Boot runs
     * SQL initialization prevents a MySQL script from reaching a PostgreSQL
     * connection (or the reverse) with a confusing parser error.
     */
    static void validateDataSourceUrl(ManagementDatabasePlatform platform, String dataSourceUrl) {
        if (!StringUtils.hasText(dataSourceUrl)) {
            return;
        }
        String normalizedUrl = dataSourceUrl.trim().toLowerCase(Locale.ROOT);
        String requiredPrefix;
        switch (platform) {
            case MYSQL:
                requiredPrefix = "jdbc:mysql:";
                break;
            case POSTGRESQL:
                requiredPrefix = "jdbc:postgresql:";
                break;
            case H2:
                requiredPrefix = "jdbc:h2:";
                break;
            default:
                throw new IllegalStateException("未处理的管理数据库平台: " + platform);
        }
        if (!normalizedUrl.startsWith(requiredPrefix)) {
            throw new IllegalArgumentException("APP_MANAGEMENT_DATABASE_PLATFORM=" + platform.name()
                    + " 要求 APP_DB_URL 使用 " + requiredPrefix + " 前缀；未输出连接信息");
        }
    }
}
