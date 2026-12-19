package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Executes the additive schema-v8 migration and records durable progress.
 *
 * <p>Design constraints that shaped this class (each verified against a real engine, see
 * {@code docs/EXP-15B-V8-VERIFICATION.md}):
 * <ul>
 *   <li>MySQL 5.7 has no {@code ADD COLUMN IF NOT EXISTS}, so the DDL script guards the pointer
 *       column through {@code information_schema} and is safe to rerun.</li>
 *   <li>{@code DELIMITER} is a CLI directive, not SQL, so trigger bodies are split here and
 *       executed one statement at a time.</li>
 *   <li>The activation timestamp anchors the 90-day plaintext deadline. It is written once and
 *       never rewritten, so a crash cannot silently extend the deadline.</li>
 *   <li>The schema marker is the very last step and only advances on a successful
 *       compare-and-set from the preflight version.</li>
 * </ul>
 *
 * <p>Ordering: caller must hold the management owner lease and must have completed the read-only
 * v7 preflight ({@link ManagementSchemaManager#prepareSqlInitialization()}).
 */
@Slf4j
public class ManagementSchemaV8Migrator {

    static final int SCHEMA_V8 = 8;
    static final int SCHEMA_V7 = 7;
    static final int MINIMUM_RUNTIME_V7 = 7;
    /** Days after activation during which unencrypted legacy plaintext is still accepted. */
    static final int PLAINTEXT_DEADLINE_DAYS = 90;

    static final String MIGRATION_DIR = "sql/migration/";
    static final String STATE_TABLE = "t_security_migration_state";

    /** Durable progress markers. Ordered: only forward transitions are accepted. */
    public enum Phase {
        /** No state row yet; nothing applied. */
        NOT_STARTED,
        /** v8 DDL statements applied (idempotently) but the required gate has not passed. */
        DDL_APPLIED,
        /** Activation timestamp persisted; deadline is now anchored. */
        ACTIVATED,
        /** Every required v8 object and index was re-read and matched. */
        GATE_PASSED,
        /** Ledger marker compare-and-set to (8,7) succeeded. */
        MARKER_ADVANCED
    }

    private final DataSource dataSource;
    private final ManagementDatabasePlatform platform;

    public ManagementSchemaV8Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.dataSource = dataSource;
        this.platform = platform;
    }

    /**
     * Applies the additive v8 migration for the current platform and returns the phase reached.
     *
     * <p>Idempotent: every step checks persisted state first, so a restart resumes instead of
     * replaying. The caller decides whether a partial result is fatal.
     *
     * @param expectedLedgerVersion the ledger version observed by the read-only preflight; the
     *                              marker is only advanced from this exact value
     * @return the phase reached, or {@link Phase#MARKER_ADVANCED} if the ledger was already v8
     */
    public Phase migrate(int expectedLedgerVersion) {
        if (expectedLedgerVersion >= SCHEMA_V8) {
            // The structure is already v8, but the audit chain must still be verified on EVERY
            // startup. Skipping verification here would mean a chain corrupted between restarts
            // is never detected, which is exactly the failure the chain exists to catch.
            ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);
            ManagementSchemaV8Backfill.Result audit = backfill.initializeAuditChain();
            if (!audit.complete) {
                throw new IllegalStateException("audit chain did not verify at startup;"
                        + " readiness stays closed until an audited manual repair");
            }
            log.info("schema v8 already installed; audit chain re-verified [{}]", audit);
            return Phase.MARKER_ADVANCED;
        }
        // v8 is strictly the v7 -> v8 step. Anything older must first pass the existing v6/v7
        // upgrade path (which validates those schemas); jumping straight to 8 here would skip
        // those validations and accept an unverified database.
        if (expectedLedgerVersion != SCHEMA_V7) {
            throw new IllegalStateException("schema v8 migration requires ledger version " + SCHEMA_V7
                    + ", observed " + expectedLedgerVersion
                    + "; run the v7 upgrade first instead of skipping versions");
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try {
                applyDdl(connection);
                ensureActivated(connection);
                verifyRequiredGate(connection);
                advanceMarker(connection, expectedLedgerVersion);
                // Data backfill runs only after the marker is at (8,7): the additive structure is
                // proven first, so a backfill failure can never leave an unverified schema.
                ManagementSchemaV8Backfill backfill = new ManagementSchemaV8Backfill(dataSource);
                ManagementSchemaV8Backfill.Result credentials = backfill.backfillCredentialVersions(1L);
                ManagementSchemaV8Backfill.Result snapshots = backfill.backfillSnapshotMap();
                ManagementSchemaV8Backfill.Result audit = backfill.initializeAuditChain();
                if (!audit.complete) {
                    throw new SQLException("audit chain did not verify; readiness must fail closed");
                }
                backfill.recordComplete();
                log.info("schema v8 backfill: credentials [{}], snapshots [{}], audit [{}]",
                        credentials, snapshots, audit);
                return Phase.MARKER_ADVANCED;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("schema v8 migration failed on " + platform
                    + "; previous ledger marker retained. Inspect " + STATE_TABLE
                    + " and rerun after repair.", failure);
        }
    }

    // ------------------------------------------------------------------
    // Step 1: additive DDL (idempotent)
    // ------------------------------------------------------------------

    void applyDdl(Connection connection) throws SQLException {
        String resourceName = "v8-" + suffix() + ".sql";
        Resource ddl = new ClassPathResource(MIGRATION_DIR + resourceName);
        if (!ddl.exists()) {
            throw new SQLException("missing v8 DDL resource for platform " + platform + ": " + ddl.getDescription());
        }
        if (platform == ManagementDatabasePlatform.POSTGRESQL) {
            String script = read(resourceName);
            for (String statement : ManagementSchemaV9Migrator.splitPostgresScript(script)) {
                try (Statement st = connection.createStatement()) {
                    st.execute(statement);
                }
            }
        } else {
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator(ddl);
            populator.setContinueOnError(false);
            populator.setSeparator(";");
            DatabasePopulatorUtils.execute(populator, dataSource);
        }
        log.info("schema v8 additive DDL applied for {}", platform);
        if (platform == ManagementDatabasePlatform.MYSQL) {
            applyMysqlTriggers(connection);
        }
    }

    /**
     * MySQL trigger bodies contain {@code ;}, so they cannot go through the standard separator
     * runner. They are executed one statement at a time, which also keeps {@code DELIMITER}
     * out of the SQL that reaches the driver.
     */
    private void applyMysqlTriggers(Connection connection) throws SQLException {
        String script = read("v8-triggers-mysql57.sql");
        for (String statement : splitTriggerScript(script)) {
            try (Statement st = connection.createStatement()) {
                st.execute(statement);
            }
        }
        log.info("schema v8 append-only triggers applied for MySQL");
    }

    /** Visible for tests: splits a {@code DELIMITER}-style trigger script into plain statements. */
    static List<String> splitTriggerScript(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String delimiter = ";";
        for (String rawLine : script.split("\r?\n", -1)) {
            String line = rawLine;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            if (trimmed.regionMatches(true, 0, "DELIMITER ", 0, 10)) {
                delimiter = trimmed.substring(10).trim();
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(delimiter)) {
                String statement = current.toString().trim();
                statement = statement.substring(0, statement.length() - delimiter.length()).trim();
                if (!statement.isEmpty()) statements.add(statement);
                current.setLength(0);
            }
        }
        String trailing = current.toString().trim();
        if (!trailing.isEmpty()) statements.add(trailing);
        return statements;
    }

    private String suffix() {
        switch (platform) {
            case MYSQL: return "mysql57";
            case POSTGRESQL: return "pg12";
            case H2: return "h2";
            default: throw new IllegalStateException("no v8 script for platform " + platform);
        }
    }

    private String read(String resource) throws SQLException {
        try (InputStream in = new ClassPathResource(MIGRATION_DIR + resource).getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new SQLException("unable to read migration resource " + resource, failure);
        }
    }

    // ------------------------------------------------------------------
    // Step 2: activation timestamp, written once
    // ------------------------------------------------------------------

    /**
     * Persists the singleton migration-state row with an immutable activation timestamp.
     * A restart reuses the stored value; it never recomputes it.
     */
    Timestamp ensureActivated(Connection connection) throws SQLException {
        Timestamp existing = readActivatedAt(connection);
        if (existing != null) {
            log.info("schema v8 activation timestamp preserved: {}", existing);
            return existing;
        }
        Timestamp activatedAt = new Timestamp(System.currentTimeMillis());
        Timestamp deadline = new Timestamp(activatedAt.getTime()
                + PLAINTEXT_DEADLINE_DAYS * 24L * 60L * 60L * 1000L);
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + STATE_TABLE
                        + " (id,status,activated_at,plaintext_deadline,cursor_kind,cursor_value,"
                        + "verified_head_sequence,verified_head_hash,attempt_count,revision,updated_at)"
                        + " VALUES (1,?,?,?,NULL,NULL,NULL,NULL,0,0,CURRENT_TIMESTAMP)")) {
            insert.setString(1, Phase.ACTIVATED.name());
            insert.setTimestamp(2, activatedAt);
            insert.setTimestamp(3, deadline);
            insert.executeUpdate();
        } catch (SQLException conflict) {
            // A concurrent migrator won the insert; reuse its timestamp rather than overwrite it.
            Timestamp raced = readActivatedAt(connection);
            if (raced == null) throw conflict;
            log.info("schema v8 activation timestamp already written by another migrator: {}", raced);
            return raced;
        }
        log.info("schema v8 activated at {} with plaintext deadline {}", activatedAt, deadline);
        return activatedAt;
    }

    Timestamp readActivatedAt(Connection connection) throws SQLException {
        if (!tableExists(connection, STATE_TABLE)) return null;
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery(
                     "SELECT activated_at FROM " + STATE_TABLE + " WHERE id=1")) {
            if (!rows.next()) return null;
            return rows.getTimestamp(1);
        }
    }

    // ------------------------------------------------------------------
    // Step 3: required-object gate
    // ------------------------------------------------------------------

    /**
     * Re-reads the catalogue and asserts every v8 object plus the S1 compatibility metadata.
     * Table existence alone is not acceptance: the S1 pointer type/nullability and the credential
     * version table shape are checked exactly as {@code validateV7CompatSchema8} requires, so a
     * partially applied migration cannot advance the marker.
     */
    void verifyRequiredGate(Connection connection) throws SQLException {
        for (String table : REQUIRED_V8_TABLES) {
            if (!tableExists(connection, table)) {
                throw new SQLException("required v8 table missing: " + table);
            }
        }
        if (!columnExists(connection, "t_data_source", "current_credential_version_no")) {
            throw new SQLException("required v8 pointer column missing: t_data_source.current_credential_version_no");
        }
        // The pointer must be nullable BIGINT so the S1 compat reader can treat NULL as legacy.
        Map<String, Column> source = columns(connection, "t_data_source");
        Column pointer = source.get("current_credential_version_no");
        if (pointer == null
                || pointer.type != java.sql.Types.BIGINT
                || pointer.nullable != DatabaseMetaData.columnNullable) {
            throw new SQLException("v8 pointer column has wrong type or nullability");
        }
        // Credential version table: exact S1 shape.
        Map<String, Column> versions = columns(connection, "t_data_source_credential_version");
        for (String name : new String[]{"datasource_id", "version_no", "key_id", "cipher_text",
                "credential_digest", "digest_algorithm", "created_by", "created_at"}) {
            if (!versions.containsKey(name)) {
                throw new SQLException("credential version column missing: " + name);
            }
        }
        requireColumn(versions, "datasource_id", java.sql.Types.BIGINT, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "version_no", java.sql.Types.BIGINT, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "key_id", java.sql.Types.VARCHAR, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "credential_digest", java.sql.Types.VARCHAR, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "digest_algorithm", java.sql.Types.VARCHAR, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "created_by", java.sql.Types.BIGINT, DatabaseMetaData.columnNoNulls);
        requireColumn(versions, "created_at", java.sql.Types.TIMESTAMP, DatabaseMetaData.columnNoNulls);
        Column cipher = versions.get("cipher_text");
        boolean acceptedCipher = cipher.type == java.sql.Types.CLOB
                || cipher.type == java.sql.Types.LONGVARCHAR
                || cipher.type == java.sql.Types.LONGNVARCHAR
                || ((cipher.type == java.sql.Types.VARCHAR || cipher.type == java.sql.Types.NVARCHAR)
                        && cipher.size >= 4096);
        if (!acceptedCipher || cipher.nullable != DatabaseMetaData.columnNoNulls) {
            throw new SQLException("credential version cipher_text rejected by the S1 gate");
        }
        // No dangling pointer may survive the gate.
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery("SELECT d.id FROM t_data_source d"
                     + " LEFT JOIN t_data_source_credential_version v"
                     + " ON v.datasource_id=d.id AND v.version_no=d.current_credential_version_no"
                     + " WHERE d.current_credential_version_no IS NOT NULL AND v.datasource_id IS NULL")) {
            if (rows.next()) {
                throw new SQLException("dangling datasource credential pointer after migration");
            }
        }
        log.info("schema v8 required gate passed: {} tables plus S1 compatibility metadata",
                REQUIRED_V8_TABLES.size());
    }

    static final List<String> REQUIRED_V8_TABLES = java.util.Collections.unmodifiableList(
            java.util.Arrays.asList(
                    "t_data_source_credential_version",
                    "t_etl_flow_project",
                    "t_secret",
                    "t_secret_version",
                    "t_secret_request",
                    "t_etl_run_secret_binding",
                    "t_operation_event",
                    "t_operation_event_head",
                    "t_security_migration_state",
                    "legacy_snapshot_hash_map"));

    // ------------------------------------------------------------------
    // Step 4: marker CAS, always last
    // ------------------------------------------------------------------

    /**
     * Advances the ledger to {@code (8,7)} only from the exact preflight version.
     * A concurrent winner is accepted only when the resulting ledger is exactly {@code (8,7)}.
     */
    void advanceMarker(Connection connection, int expected) throws SQLException {
        int changed;
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE t_management_schema_version SET schema_version=?, minimum_runtime_version=?,"
                        + " validated_at=CURRENT_TIMESTAMP"
                        + " WHERE scope='management' AND schema_version=? AND minimum_runtime_version=?")) {
            update.setInt(1, SCHEMA_V8);
            update.setInt(2, MINIMUM_RUNTIME_V7);
            update.setInt(3, expected);
            update.setInt(4, expected);
            changed = update.executeUpdate();
        }
        if (changed == 1) {
            log.info("schema v8 marker advanced {} -> (8,7)", expected);
            recordPhase(connection, Phase.MARKER_ADVANCED);
            return;
        }
        // Lost the race: accept only a fully v8 ledger.
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery("SELECT schema_version,minimum_runtime_version"
                     + " FROM t_management_schema_version WHERE scope='management'")) {
            if (rows.next() && rows.getInt(1) == SCHEMA_V8 && rows.getInt(2) == MINIMUM_RUNTIME_V7) {
                log.info("schema v8 marker already advanced by another migrator");
                recordPhase(connection, Phase.MARKER_ADVANCED);
                return;
            }
        }
        throw new SQLException("schema v8 marker CAS refused from version " + expected);
    }

    void recordPhase(Connection connection, Phase phase) throws SQLException {
        if (!tableExists(connection, STATE_TABLE)) return;
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + STATE_TABLE + " SET status=?, attempt_count=attempt_count+1,"
                        + " revision=revision+1, updated_at=CURRENT_TIMESTAMP WHERE id=1")) {
            update.setString(1, phase.name());
            update.executeUpdate();
        }
    }

    // ------------------------------------------------------------------
    // Catalogue helpers (same candidate/escape handling as the schema manager)
    // ------------------------------------------------------------------

    private static final class Column {
        final int type;
        final int nullable;
        final int size;

        Column(int type, int nullable, int size) {
            this.type = type;
            this.nullable = nullable;
            this.size = size;
        }
    }

    private static void requireColumn(Map<String, Column> columns, String name, int type, int nullable)
            throws SQLException {
        Column column = columns.get(name);
        if (column == null || column.type != type || column.nullable != nullable) {
            throw new SQLException("column shape mismatch: " + name);
        }
    }

    private boolean tableExists(Connection connection, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        for (String candidate : candidates(table)) {
            try (ResultSet rows = metadata.getTables(connection.getCatalog(), currentSchema(connection),
                    pattern(metadata, candidate), new String[]{"TABLE"})) {
                while (rows.next()) {
                    if (candidate.equalsIgnoreCase(rows.getString("TABLE_NAME"))) return true;
                }
            }
        }
        return false;
    }

    private boolean columnExists(Connection connection, String table, String column) throws SQLException {
        return columns(connection, table).containsKey(column.toLowerCase(Locale.ROOT));
    }

    private Map<String, Column> columns(Connection connection, String table) throws SQLException {
        Map<String, Column> result = new LinkedHashMap<>();
        DatabaseMetaData metadata = connection.getMetaData();
        for (String candidate : candidates(table)) {
            try (ResultSet rows = metadata.getColumns(connection.getCatalog(), currentSchema(connection),
                    pattern(metadata, candidate), null)) {
                while (rows.next()) {
                    if (candidate.equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
                        result.put(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                                new Column(rows.getInt("DATA_TYPE"), rows.getInt("NULLABLE"),
                                        rows.getInt("COLUMN_SIZE")));
                    }
                }
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }

    static String currentSchema(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if ("MySQL".equalsIgnoreCase(product)) {
            if (connection.getCatalog() == null) throw new SQLException("management catalog required");
            return null;
        }
        String schema = connection.getSchema();
        if (schema == null || schema.isEmpty()) throw new SQLException("management schema required");
        return schema;
    }

    private static String pattern(DatabaseMetaData metadata, String identifier) throws SQLException {
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) throw new SQLException("metadata identifier escape unavailable");
        return identifier.replace(escape, escape + escape)
                .replace("_", escape + "_")
                .replace("%", escape + "%");
    }

    private static String[] candidates(String name) {
        return new String[]{name, name.toUpperCase(Locale.ROOT)};
    }
}
