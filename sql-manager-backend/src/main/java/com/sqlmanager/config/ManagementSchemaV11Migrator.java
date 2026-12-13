package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Management schema v10 -> v11 migrator (P6 Alert Center tables).
 */
@Slf4j
public class ManagementSchemaV11Migrator {

    static final int SOURCE_SCHEMA_VERSION = 10;
    public static final int SCHEMA_V11 = 11;
    static final int TARGET_SCHEMA_VERSION = 11;
    static final int MINIMUM_COMPATIBLE_VERSION = 7;

    private static final List<String> REQUIRED_TABLES = Arrays.asList(
            "etl_alert_channel",
            "etl_alert_rule",
            "etl_alert_delivery_log"
    );

    private final DataSource configuredDataSource;
    private final ManagementDatabasePlatform configuredPlatform;

    public ManagementSchemaV11Migrator() {
        this(null, null);
    }

    public ManagementSchemaV11Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.configuredDataSource = dataSource;
        this.configuredPlatform = platform;
    }

    public void migrate(int observedVersion) {
        if (observedVersion >= TARGET_SCHEMA_VERSION) {
            return;
        }
        if (configuredDataSource == null || configuredPlatform == null) {
            throw new IllegalStateException("ManagementSchemaV11Migrator requires dataSource and platform");
        }
        migrate(configuredDataSource, configuredPlatform);
    }

    public void migrate(DataSource dataSource, ManagementDatabasePlatform platform) {
        if (dataSource == null || platform == null) {
            throw new IllegalArgumentException("dataSource and platform must not be null");
        }
        int currentVersion = readCurrentSchemaVersion(dataSource);
        if (currentVersion >= TARGET_SCHEMA_VERSION) {
            return;
        }
        if (currentVersion != SOURCE_SCHEMA_VERSION) {
            throw new IllegalStateException(
                    "Management schema v11 migration requires version " + SOURCE_SCHEMA_VERSION
                            + ", found " + currentVersion);
        }

        String scriptPath = resolveMigrationScript(platform);
        log.info("Running management schema v11 migration using {}", scriptPath);
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.addScript(new ClassPathResource(scriptPath));
        populator.setSqlScriptEncoding("UTF-8");
        populator.setContinueOnError(false);
        populator.execute(dataSource);

        verifyRequiredTables(dataSource);
        advanceSchemaVersion(dataSource);
        log.info("Management schema migrated to version {}", TARGET_SCHEMA_VERSION);
    }

    static String resolveMigrationScript(ManagementDatabasePlatform platform) {
        switch (platform) {
            case H2:
                return "sql/migration/v11-h2.sql";
            case MYSQL:
                return "sql/migration/v11-mysql57.sql";
            case POSTGRESQL:
                return "sql/migration/v11-pg12.sql";
            default:
                throw new IllegalArgumentException("Unsupported management platform: " + platform);
        }
    }

    private int readCurrentSchemaVersion(DataSource dataSource) {
        String sql = "SELECT schema_version FROM t_management_schema_version WHERE scope = 'management'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("t_management_schema_version row scope='management' not found");
            }
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read management schema version: " + e.getMessage(), e);
        }
    }

    private void verifyRequiredTables(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            for (String table : REQUIRED_TABLES) {
                if (!tableExists(meta, table)) {
                    throw new IllegalStateException("Expected table missing after v11 migration: " + table);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify v11 tables: " + e.getMessage(), e);
        }
    }

    private boolean tableExists(DatabaseMetaData meta, String tableName) throws SQLException {
        for (String candidate : new String[]{tableName, tableName.toUpperCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT)}) {
            try (ResultSet rs = meta.getTables(null, null, candidate, new String[]{"TABLE"})) {
                if (rs.next()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void advanceSchemaVersion(DataSource dataSource) {
        String sql = "UPDATE t_management_schema_version SET schema_version = ?, minimum_runtime_version = ?, validated_at = CURRENT_TIMESTAMP WHERE scope = 'management'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, TARGET_SCHEMA_VERSION);
            ps.setInt(2, MINIMUM_COMPATIBLE_VERSION);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update schema version to 11: " + e.getMessage(), e);
        }
    }
}
