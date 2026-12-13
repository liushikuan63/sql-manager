package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
 * Executes the additive schema-v10 migration (SQL Workbench query history &amp; saved snippets)
 * and advances the management ledger from (9, 7) to (10, 7).
 */
@Slf4j
public class ManagementSchemaV10Migrator {

    static final int SCHEMA_V9 = 9;
    static final int SCHEMA_V10 = 10;
    static final int MINIMUM_RUNTIME_V7 = 7;

    static final String MIGRATION_DIR = "sql/migration/";

    static final List<String> REQUIRED_TABLES = Arrays.asList(
            "sql_query_history",
            "sql_saved_snippets"
    );

    public enum Phase {
        NOT_STARTED,
        DDL_APPLIED,
        GATE_PASSED,
        MARKER_ADVANCED
    }

    private final DataSource dataSource;
    private final ManagementDatabasePlatform platform;

    public ManagementSchemaV10Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.dataSource = dataSource;
        this.platform = platform;
    }

    public Phase migrate(int expectedLedgerVersion) {
        if (expectedLedgerVersion >= SCHEMA_V10) {
            try (Connection connection = dataSource.getConnection()) {
                verifyRequiredGate(connection);
                log.info("schema v10 already installed; required SQL workbench tables verified");
                return Phase.MARKER_ADVANCED;
            } catch (SQLException failure) {
                throw new IllegalStateException("schema v10 verification failed on " + platform, failure);
            }
        }
        if (expectedLedgerVersion != SCHEMA_V9) {
            throw new IllegalStateException("schema v10 migration requires ledger version " + SCHEMA_V9
                    + ", observed " + expectedLedgerVersion
                    + "; run the v9 upgrade first instead of skipping versions");
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try {
                applyDdl(connection);
                verifyRequiredGate(connection);
                advanceMarker(connection, expectedLedgerVersion);
                log.info("schema v10 migration completed on {}", platform);
                return Phase.MARKER_ADVANCED;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("schema v10 migration failed on " + platform
                    + "; previous ledger marker retained.", failure);
        }
    }

    private void applyDdl(Connection connection) throws SQLException {
        if (platform == ManagementDatabasePlatform.H2) {
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
            populator.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
            populator.addScript(new ClassPathResource(ddlResourcePath()));
            DatabasePopulatorUtils.execute(populator, dataSource);
            return;
        }
        String script = readResource(ddlResourcePath());
        List<String> statements = ManagementSchemaV9Migrator.splitSqlScript(script, platform);
        for (String statement : statements) {
            try (Statement st = connection.createStatement()) {
                st.execute(statement);
            }
        }
    }

    private static String readResource(String resourcePath) throws SQLException {
        try (InputStream in = new ClassPathResource(resourcePath).getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new SQLException("failed to read schema v10 resource " + resourcePath, ex);
        }
    }

    String ddlResourcePath() {
        switch (platform) {
            case MYSQL:
                return MIGRATION_DIR + "v10-mysql57.sql";
            case POSTGRESQL:
                return MIGRATION_DIR + "v10-pg12.sql";
            case H2:
                return MIGRATION_DIR + "v10-h2.sql";
            default:
                throw new IllegalStateException("unsupported platform for schema v10: " + platform);
        }
    }

    private void verifyRequiredGate(Connection connection) throws SQLException {
        for (String table : REQUIRED_TABLES) {
            if (!tableExists(connection, table)) {
                throw new SQLException("required schema v10 table missing after DDL: " + table);
            }
        }
    }

    private static boolean tableExists(Connection connection, String tableName) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = ManagementSchemaV8Migrator.currentSchema(connection);
        String escape = meta.getSearchStringEscape();
        for (String candidate : new String[]{
                tableName,
                tableName.toUpperCase(Locale.ROOT),
                tableName.toLowerCase(Locale.ROOT)
        }) {
            String escaped = escape != null && !escape.isEmpty()
                    ? candidate.replace(escape, escape + escape)
                            .replace("_", escape + "_")
                            .replace("%", escape + "%")
                    : candidate;
            try (ResultSet rs = meta.getTables(catalog, schema, escaped, new String[]{"TABLE"})) {
                while (rs.next()) {
                    if (candidate.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void advanceMarker(Connection connection, int expectedLedgerVersion) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE t_management_schema_version "
                        + "SET schema_version = ?, minimum_runtime_version = ?, validated_at = CURRENT_TIMESTAMP "
                        + "WHERE scope = 'management' AND schema_version = ? AND minimum_runtime_version = ?")) {
            ps.setInt(1, SCHEMA_V10);
            ps.setInt(2, MINIMUM_RUNTIME_V7);
            ps.setInt(3, expectedLedgerVersion);
            ps.setInt(4, MINIMUM_RUNTIME_V7);
            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new SQLException("schema v10 ledger CAS failed; expected (" + expectedLedgerVersion
                        + "," + MINIMUM_RUNTIME_V7 + ")");
            }
        }
    }
}
