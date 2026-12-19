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
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Management schema v11 -> v12 migrator using the single authoritative ledger table
 * {@code t_management_schema_version (scope = 'management')}.
 */
@Slf4j
public class ManagementSchemaV12Migrator {

    static final int SOURCE_SCHEMA_VERSION = 11;
    public static final int SCHEMA_V12 = 12;
    static final int TARGET_SCHEMA_VERSION = 12;
    static final int MINIMUM_COMPATIBLE_VERSION = 7;

    private static final List<String> REQUIRED_TABLES = Arrays.asList(
            "t_etl_run_log",
            "t_etl_node_metric",
            "t_schema_baseline",
            "t_etl_reconcile_report"
    );

    private final DataSource configuredDataSource;
    private final ManagementDatabasePlatform configuredPlatform;

    public ManagementSchemaV12Migrator() {
        this(null, null);
    }

    public ManagementSchemaV12Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.configuredDataSource = dataSource;
        this.configuredPlatform = platform;
    }

    public void migrate(int observedVersion) {
        if (observedVersion >= TARGET_SCHEMA_VERSION) {
            return;
        }
        if (configuredDataSource == null || configuredPlatform == null) {
            throw new IllegalStateException("ManagementSchemaV12Migrator requires dataSource and platform");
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
                    "Management schema v12 migration requires version " + SOURCE_SCHEMA_VERSION
                            + ", found " + currentVersion);
        }

        String scriptPath = resolveMigrationScript(platform);
        log.info("Running management schema v12 migration using {}", scriptPath);
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.addScript(new ClassPathResource(scriptPath));
        populator.setSqlScriptEncoding("UTF-8");
        populator.setContinueOnError(false);
        populator.execute(dataSource);

        ensureTokenVersionColumn(dataSource);
        verifyRequiredTables(dataSource);
        advanceSchemaVersion(dataSource);
        log.info("Management schema migrated to version {}", TARGET_SCHEMA_VERSION);
    }

    static String resolveMigrationScript(ManagementDatabasePlatform platform) {
        switch (platform) {
            case H2:
                return "sql/migration/v12-h2.sql";
            case MYSQL:
                return "sql/migration/v12-mysql57.sql";
            case POSTGRESQL:
                return "sql/migration/v12-pg12.sql";
            default:
                throw new IllegalArgumentException("Unsupported management platform: " + platform);
        }
    }

    private void ensureTokenVersionColumn(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            if (!columnExists(meta, "t_sys_user", "token_version")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE t_sys_user ADD COLUMN token_version INT NOT NULL DEFAULT 0");
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to ensure t_sys_user.token_version column: " + e.getMessage(), e);
        }
    }

    private boolean columnExists(DatabaseMetaData meta, String table, String column) throws SQLException {
        for (String t : new String[]{table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)}) {
            for (String c : new String[]{column, column.toUpperCase(Locale.ROOT), column.toLowerCase(Locale.ROOT)}) {
                try (ResultSet rs = meta.getColumns(null, null, t, c)) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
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
                    throw new IllegalStateException("Expected table missing after v12 migration: " + table);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify v12 tables: " + e.getMessage(), e);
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
            throw new IllegalStateException("Failed to update schema version to 12: " + e.getMessage(), e);
        }
    }
}
