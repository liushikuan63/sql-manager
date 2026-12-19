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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Executes the additive schema-v9 migration (ETL asset registry, consumer revisions, asset
 * sharing, and flow lifecycle heads) and advances the management ledger from (8, 7) to (9, 7).
 */
@Slf4j
public class ManagementSchemaV9Migrator {

    static final int SCHEMA_V8 = 8;
    static final int SCHEMA_V9 = 9;
    static final int MINIMUM_RUNTIME_V7 = 7;

    static final String MIGRATION_DIR = "sql/migration/";

    static final List<String> REQUIRED_TABLES = Arrays.asList(
            "t_etl_asset",
            "t_etl_asset_version",
            "t_etl_consumer_revision",
            "t_etl_consumer_head",
            "t_etl_asset_ref",
            "t_etl_asset_share_event",
            "t_etl_asset_share_head",
            "t_etl_flow_lifecycle_head"
    );

    public enum Phase {
        NOT_STARTED,
        DDL_APPLIED,
        GATE_PASSED,
        MARKER_ADVANCED
    }

    private final DataSource dataSource;
    private final ManagementDatabasePlatform platform;

    public ManagementSchemaV9Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.dataSource = dataSource;
        this.platform = platform;
    }

    public Phase migrate(int expectedLedgerVersion) {
        if (expectedLedgerVersion >= SCHEMA_V9) {
            try (Connection connection = dataSource.getConnection()) {
                verifyRequiredGate(connection);
                log.info("schema v9 already installed; required ETL asset tables verified");
                return Phase.MARKER_ADVANCED;
            } catch (SQLException failure) {
                throw new IllegalStateException("schema v9 verification failed on " + platform, failure);
            }
        }
        if (expectedLedgerVersion != SCHEMA_V8) {
            throw new IllegalStateException("schema v9 migration requires ledger version " + SCHEMA_V8
                    + ", observed " + expectedLedgerVersion
                    + "; run the v8 upgrade first instead of skipping versions");
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try {
                applyDdl(connection);
                verifyRequiredGate(connection);
                advanceMarker(connection, expectedLedgerVersion);
                log.info("schema v9 migration completed on {}", platform);
                return Phase.MARKER_ADVANCED;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("schema v9 migration failed on " + platform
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
        List<String> statements = splitSqlScript(script, platform);
        for (String statement : statements) {
            try (Statement st = connection.createStatement()) {
                st.execute(statement);
            }
        }
    }

    static List<String> splitSqlScript(String script, ManagementDatabasePlatform platform) {
        if (platform == ManagementDatabasePlatform.MYSQL) {
            return ManagementSchemaV8Migrator.splitTriggerScript(script);
        }
        if (platform == ManagementDatabasePlatform.POSTGRESQL) {
            return splitPostgresScript(script);
        }
        return ManagementSchemaV8Migrator.splitTriggerScript(script);
    }

    static List<String> splitPostgresScript(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.isEmpty()) {
            return statements;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inLineComment = false;
        int blockCommentDepth = 0;
        String dollarTag = null;
        int len = script.length();
        for (int i = 0; i < len; ) {
            char c = script.charAt(i);
            char next = (i + 1 < len) ? script.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    if (current.length() > 0) current.append('\n');
                }
                i++;
                continue;
            }
            if (blockCommentDepth > 0) {
                if (c == '/' && next == '*') {
                    blockCommentDepth++;
                    i += 2;
                    continue;
                }
                if (c == '*' && next == '/') {
                    blockCommentDepth--;
                    i += 2;
                    continue;
                }
                i++;
                continue;
            }
            if (dollarTag != null) {
                if (c == '$' && script.startsWith(dollarTag, i)) {
                    current.append(dollarTag);
                    i += dollarTag.length();
                    dollarTag = null;
                    continue;
                }
                current.append(c);
                i++;
                continue;
            }
            if (inSingleQuote) {
                current.append(c);
                if (c == '\'' && next == '\'') {
                    current.append(next);
                    i += 2;
                    continue;
                }
                if (c == '\'') {
                    inSingleQuote = false;
                }
                i++;
                continue;
            }
            if (inDoubleQuote) {
                current.append(c);
                if (c == '"' && next == '"') {
                    current.append(next);
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inDoubleQuote = false;
                }
                i++;
                continue;
            }

            if (c == '-' && next == '-') {
                inLineComment = true;
                i += 2;
                continue;
            }
            if (c == '/' && next == '*') {
                blockCommentDepth = 1;
                i += 2;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                current.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                current.append(c);
                i++;
                continue;
            }
            if (c == '$') {
                String tag = matchDollarQuoteTag(script, i);
                if (tag != null) {
                    dollarTag = tag;
                    current.append(tag);
                    i += tag.length();
                    continue;
                }
            }
            if (c == ';') {
                String statement = current.toString().trim();
                if (!statement.isEmpty()) {
                    statements.add(statement);
                }
                current.setLength(0);
                i++;
                continue;
            }
            if (c != '\r') {
                current.append(c);
            }
            i++;
        }
        String trailing = current.toString().trim();
        if (!trailing.isEmpty()) {
            statements.add(trailing);
        }
        return statements;
    }

    private static String matchDollarQuoteTag(String script, int start) {
        int len = script.length();
        if (start + 1 >= len || script.charAt(start) != '$') return null;
        if (script.charAt(start + 1) == '$') return "$$";
        char first = script.charAt(start + 1);
        if (!Character.isLetter(first) && first != '_') return null;
        int j = start + 2;
        while (j < len) {
            char ch = script.charAt(j);
            if (ch == '$') {
                return script.substring(start, j + 1);
            }
            if (!Character.isLetterOrDigit(ch) && ch != '_') {
                return null;
            }
            j++;
        }
        return null;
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
            throw new SQLException("failed to read schema v9 resource " + resourcePath, ex);
        }
    }

    String ddlResourcePath() {
        switch (platform) {
            case MYSQL:
                return MIGRATION_DIR + "v9-mysql57.sql";
            case POSTGRESQL:
                return MIGRATION_DIR + "v9-pg12.sql";
            case H2:
                return MIGRATION_DIR + "v9-h2.sql";
            default:
                throw new IllegalStateException("unsupported platform for schema v9: " + platform);
        }
    }

    private void verifyRequiredGate(Connection connection) throws SQLException {
        for (String table : REQUIRED_TABLES) {
            if (!tableExists(connection, table)) {
                throw new SQLException("required schema v9 table missing after DDL: " + table);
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
            ps.setInt(1, SCHEMA_V9);
            ps.setInt(2, MINIMUM_RUNTIME_V7);
            ps.setInt(3, expectedLedgerVersion);
            ps.setInt(4, MINIMUM_RUNTIME_V7);
            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new SQLException("schema v9 ledger CAS failed; expected (" + expectedLedgerVersion
                        + "," + MINIMUM_RUNTIME_V7 + ")");
            }
        }
    }
}
