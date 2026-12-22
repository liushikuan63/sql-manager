package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.boot.sql.init.DatabaseInitializationSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/** Selects and stages the management-database SQL scripts after validating the configured platform. */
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
     * Replaces Boot's default initializer so the management schema can be executed in an explicit
     * order: read-only preflight, base schema, v7 member schema, v7 backfill/gate/CAS, then the
     * deployment data scripts. A deployment-supplied schema override is refused because it could
     * bypass the owner preflight or the member DDL stage; data overrides stay supported because they
     * only seed business data after the ledger has been verified.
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
            @Value("${app.management-database.data-locations:}") String dataLocations,
            @Value("${app.schema-migration.v8-enabled:false}") boolean schema8MigrationEnabled,
            @Value("${app.schema-migration.v9-enabled:false}") boolean schema9MigrationEnabled,
            @Value("${app.schema-migration.v10-enabled:false}") boolean schema10MigrationEnabled,
            @Value("${app.schema-migration.v11-enabled:false}") boolean schema11MigrationEnabled,
            @Value("${app.schema-migration.v12-enabled:false}") boolean schema12MigrationEnabled,
            @Value("${app.schema-migration.v13-enabled:false}") boolean schema13MigrationEnabled) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, schema8MigrationEnabled, schema9MigrationEnabled,
                schema10MigrationEnabled, schema11MigrationEnabled, schema12MigrationEnabled, schema13MigrationEnabled);
    }

    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations,
            boolean schema8MigrationEnabled,
            boolean schema9MigrationEnabled,
            boolean schema10MigrationEnabled,
            boolean schema11MigrationEnabled) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, schema8MigrationEnabled, schema9MigrationEnabled,
                schema10MigrationEnabled, schema11MigrationEnabled, false, false);
    }

    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations,
            boolean schema8MigrationEnabled,
            boolean schema9MigrationEnabled,
            boolean schema10MigrationEnabled) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, schema8MigrationEnabled, schema9MigrationEnabled,
                schema10MigrationEnabled, false, false, false);
    }

    /**
     * Overload without the v10 switch, kept for existing callers and tests so that adding the
     * optional v10 step did not change the established signature.
     */
    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations,
            boolean schema8MigrationEnabled,
            boolean schema9MigrationEnabled) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, schema8MigrationEnabled, schema9MigrationEnabled,
                false, false, false, false);
    }

    /**
     * Overload without the v9 switch, kept for existing callers and tests so that adding the
     * optional v9 step did not change the established signature.
     */
    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations,
            boolean schema8MigrationEnabled) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, schema8MigrationEnabled, false, false, false, false, false);
    }

    /**
     * Overload without the v8/v9 switches, kept for existing callers and tests so that adding the
     * optional v8/v9 steps did not change the established signature. Behaviour is identical to
     * {@code app.schema-migration.v8-enabled=false, v9-enabled=false}.
     */
    public SqlDataSourceScriptDatabaseInitializer managementDatabaseScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations) {
        return buildScriptInitializer(dataSource, properties, platform, guard, schemaManager, executionGate,
                schemaLocations, dataLocations, false, false, false, false, false, false);
    }

    private SqlDataSourceScriptDatabaseInitializer buildScriptInitializer(
            DataSource dataSource,
            SqlInitializationProperties properties,
            ManagementDatabasePlatform platform,
            ManagementInstanceGuard guard,
            ManagementSchemaManager schemaManager,
            RuntimeExecutionGate executionGate,
            String schemaLocations,
            String dataLocations,
            boolean schema8MigrationEnabled,
            boolean schema9MigrationEnabled,
            boolean schema10MigrationEnabled,
            boolean schema11MigrationEnabled,
            boolean schema12MigrationEnabled,
            boolean schema13MigrationEnabled) {
        if (StringUtils.hasText(schemaLocations)) {
            throw new IllegalStateException("APP_SCHEMA schema override is not supported for the staged management"
                    + " schema initialization; remove APP_MANAGEMENT_DATABASE_SCHEMA_LOCATIONS and keep the platform"
                    + " schema plus its v7 member DDL.");
        }
        // spring.sql.init.schema-locations would be silently dropped by the assignment below, so refuse it too.
        if (properties.getSchemaLocations() != null
                && properties.getSchemaLocations().stream().anyMatch(StringUtils::hasText)) {
            throw new IllegalStateException("spring.sql.init.schema-locations is not supported for the staged"
                    + " management schema initialization; remove SQL_SCHEMA_LOCATIONS and keep the platform schema"
                    + " plus its v7 member DDL.");
        }
        DatabaseInitializationSettings settings = SqlDataSourceScriptDatabaseInitializer.getSettings(properties);
        settings.setSchemaLocations(selectLocations("", platform.getSchemaLocation()));
        settings.setDataLocations(selectLocations(dataLocations, platform.getDataLocation()));
        AtomicReference<ResourceLoader> resourceLoader = new AtomicReference<>(new DefaultResourceLoader());
        return new SqlDataSourceScriptDatabaseInitializer(dataSource, settings) {
            @Override
            public void setResourceLoader(ResourceLoader loader) {
                super.setResourceLoader(loader);
                if (loader != null) resourceLoader.set(loader);
            }

            @Override
            public boolean initializeDatabase() {
                try {
                    guard.start();
                    schemaManager.prepareSqlInitialization();
                    boolean initialized = false;
                    if (settings.getMode() != DatabaseInitializationMode.NEVER) {
                        ManagementSqlScripts scripts = new ManagementSqlScripts(dataSource, resourceLoader.get(),
                                settings.isContinueOnError(), settings.getSeparator(), settings.getEncoding());
                        if (schemaManager.branch() == ManagementSchemaManager.Branch.COMPATIBLE) {
                            // The v7-compatible runtime must never re-run the v7 baseline or deployment data
                            // against a database whose ledger already records schema 8.
                            schemaManager.finishStagedInitialization();
                        } else {
                            initialized |= scripts.run(settings.getSchemaLocations());
                            initialized |= scripts.run(settings.getDataLocations());
                            // The ledger marker is written only after deployment data scripts ran, so a seeded
                            // project also receives its initial OWNER row inside the same staged step.
                            schemaManager.finishStagedInitialization();
                        }
                    }
                    // Optional additive schema-v8 / v9 steps. Deliberately OUTSIDE the SQL_INIT_MODE
                    // branch: that switch governs baseline script execution, not additive upgrades.
                    // Enabling v9 automatically ensures v8 runs first so fresh v7 databases reach v9 cleanly.
                    // Re-read after fresh schema initialization: preflight's null describes the pre-script state,
                    // while the staged initializer has now recorded the fresh baseline as v7.
                    Integer observed = schemaManager.preflightVersion();
                    if (observed == null && schemaManager.branch() == ManagementSchemaManager.Branch.FRESH
                            && settings.getMode() != DatabaseInitializationMode.NEVER) {
                        observed = schemaManager.currentSchemaVersion();
                    }
                    boolean runV11 = schema11MigrationEnabled || schema12MigrationEnabled || schema13MigrationEnabled;
                    if (schema8MigrationEnabled || schema9MigrationEnabled || schema10MigrationEnabled || runV11) {
                        if (observed != null) {
                            new ManagementSchemaV8Migrator(dataSource, platform).migrate(observed);
                            if (observed < ManagementSchemaV8Migrator.SCHEMA_V8) {
                                observed = ManagementSchemaV8Migrator.SCHEMA_V8;
                            }
                        }
                    } else if (observed != null && observed >= ManagementSchemaV8Migrator.SCHEMA_V8) {
                        // A normal restart must verify the installed chain even with all migrations off.
                        // Only an explicitly enabled migration may create genesis or write migration state.
                        new ManagementSchemaV8Backfill(dataSource).verifyAuditChainReadOnly();
                    }
                    if ((schema9MigrationEnabled || schema10MigrationEnabled || runV11) && observed != null) {
                        new ManagementSchemaV9Migrator(dataSource, platform).migrate(observed);
                        if (observed < ManagementSchemaV9Migrator.SCHEMA_V9) {
                            observed = ManagementSchemaV9Migrator.SCHEMA_V9;
                        }
                    }
                    if ((schema10MigrationEnabled || runV11) && observed != null) {
                        new ManagementSchemaV10Migrator(dataSource, platform).migrate(observed);
                        if (observed < ManagementSchemaV10Migrator.SCHEMA_V10) {
                            observed = ManagementSchemaV10Migrator.SCHEMA_V10;
                        }
                    }
                    if (runV11 && observed != null) {
                        new ManagementSchemaV11Migrator(dataSource, platform).migrate(observed);
                        if (observed < ManagementSchemaV11Migrator.SCHEMA_V11) {
                            observed = ManagementSchemaV11Migrator.SCHEMA_V11;
                        }
                    }
                    if ((schema12MigrationEnabled || schema13MigrationEnabled) && observed != null) {
                        new ManagementSchemaV12Migrator(dataSource, platform).migrate(observed);
                        if (observed < ManagementSchemaV12Migrator.SCHEMA_V12) {
                            observed = ManagementSchemaV12Migrator.SCHEMA_V12;
                        }
                    }
                    if (schema13MigrationEnabled && observed != null) {
                        new ManagementSchemaV13Migrator(dataSource, platform).migrate(observed);
                    }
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
