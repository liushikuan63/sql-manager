package com.sqlmanager.config;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Additive v12 -> v13 migration for durable reject-replay receipts. */
public class ManagementSchemaV13Migrator {
    static final int SOURCE_SCHEMA_VERSION = 12;
    public static final int SCHEMA_V13 = 13;
    static final int TARGET_SCHEMA_VERSION = 13;
    private static final List<String> REQUIRED_TABLES = Arrays.asList("t_etl_replay_receipt");
    private final DataSource dataSource;
    private final ManagementDatabasePlatform platform;

    public ManagementSchemaV13Migrator(DataSource dataSource, ManagementDatabasePlatform platform) {
        this.dataSource = dataSource;
        this.platform = platform;
    }

    public void migrate(int observedVersion) {
        if (dataSource == null || platform == null) throw new IllegalStateException("ManagementSchemaV13Migrator requires dataSource and platform");
        LedgerState ledger = readLedgerState(dataSource);
        int actual = ledger.schemaVersion;
        validateLedger(ledger);
        if (actual > TARGET_SCHEMA_VERSION) {
            throw new IllegalStateException("Unsupported future management schema version: " + actual);
        }
        if (actual == TARGET_SCHEMA_VERSION) {
            if (observedVersion != actual) throw new IllegalStateException("Observed management schema version is stale: observed=" + observedVersion + ", actual=" + actual);
            verifyStructure(dataSource);
            return;
        }
        if (actual != SOURCE_SCHEMA_VERSION || observedVersion != SOURCE_SCHEMA_VERSION) {
            throw new IllegalStateException("Management schema v13 migration requires actual and observed version " + SOURCE_SCHEMA_VERSION + ", found actual=" + actual + ", observed=" + observedVersion);
        }
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.addScript(new ClassPathResource(script(platform)));
        populator.setSqlScriptEncoding("UTF-8");
        populator.setContinueOnError(false);
        populator.execute(dataSource);
        verifyStructure(dataSource);
        advance(dataSource);
    }

    private LedgerState readLedgerState(DataSource source) {
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT schema_version, minimum_runtime_version, validated_at FROM t_management_schema_version WHERE scope='management'");
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Management schema ledger missing");
            LedgerState state = new LedgerState(rows.getInt(1), rows.getInt(2), rows.getTimestamp(3));
            if (rows.next()) throw new IllegalStateException("Management schema ledger is ambiguous: duplicate management rows");
            return state;
        } catch (Exception failure) {
            throw new IllegalStateException("Failed to read management schema v13 source version", failure);
        }
    }

    private static void validateLedger(LedgerState ledger) {
        if (ledger.minimumRuntimeVersion != ManagementSchemaManager.CURRENT_VERSION) {
            throw new IllegalStateException("Management schema ledger minimum runtime version is incompatible: " + ledger.minimumRuntimeVersion);
        }
        if (ledger.validatedAt == null) {
            throw new IllegalStateException("Management schema ledger validation timestamp is missing");
        }
    }

    static String script(ManagementDatabasePlatform platform) {
        switch (platform) {
            case H2: return "sql/migration/v13-h2.sql";
            case MYSQL: return "sql/migration/v13-mysql57.sql";
            case POSTGRESQL: return "sql/migration/v13-pg12.sql";
            default: throw new IllegalArgumentException("Unsupported management platform: " + platform);
        }
    }

    private void verifyStructure(DataSource source) {
        try (Connection connection = source.getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            String currentSchema;
            try { currentSchema = connection.getSchema(); }
            catch (java.sql.SQLFeatureNotSupportedException unsupported) { currentSchema = null; }
            if (ManagementDatabasePlatform.POSTGRESQL == platform && (currentSchema == null || currentSchema.trim().isEmpty())) {
                try (java.sql.Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery("SELECT current_schema()")) {
                    if (rs.next()) currentSchema = rs.getString(1);
                } catch (Exception ignored) { }
            }
            String expectedSchema = ManagementDatabasePlatform.MYSQL == platform ? null : currentSchema;
            String expectedCatalog = ManagementDatabasePlatform.POSTGRESQL == platform ? null : connection.getCatalog();
            java.util.List<TableIdentity> matches = new java.util.ArrayList<>();
            try (ResultSet tables = metadata.getTables(expectedCatalog, expectedSchema, null, new String[]{"TABLE"})) {
                while (tables.next()) {
                    String candidate = tables.getString("TABLE_NAME");
                    String rowCatalog = tables.getString("TABLE_CAT");
                    boolean catalogMatches = ManagementDatabasePlatform.POSTGRESQL == platform
                            ? (rowCatalog == null || java.util.Objects.equals(connection.getCatalog(), rowCatalog))
                            : java.util.Objects.equals(connection.getCatalog(), rowCatalog);
                    if (candidate == null
                            || !catalogMatches
                            || !java.util.Objects.equals(expectedSchema, tables.getString("TABLE_SCHEM"))) continue;
                    if (matchesUnquotedIdentifier(metadata, candidate, "t_etl_replay_receipt")) {
                        matches.add(new TableIdentity(rowCatalog, tables.getString("TABLE_SCHEM"), candidate));
                    }
                }
            }
            if (matches.size() != 1) throw new IllegalStateException("Expected exactly one replay receipt table in the migration schema, found " + matches.size());
            TableIdentity table = matches.get(0);
            java.util.Map<String, Integer> columnTypes = new java.util.HashMap<>();
            java.util.Map<String, Integer> columnSizes = new java.util.HashMap<>();
            java.util.Set<String> nullableColumns = new java.util.HashSet<>();
            try (ResultSet rows = metadata.getColumns(table.catalog, table.schema, table.name, null)) {
                while (rows.next()) {
                    if (!java.util.Objects.equals(table.catalog, rows.getString("TABLE_CAT"))
                            || !java.util.Objects.equals(table.schema, rows.getString("TABLE_SCHEM"))
                            || !java.util.Objects.equals(table.name, rows.getString("TABLE_NAME"))) continue;
                    String actualName = rows.getString("COLUMN_NAME");
                    String name = logicalRequiredIdentifier(metadata, actualName);
                    if (name == null) continue;
                    columnTypes.put(name, rows.getInt("DATA_TYPE"));
                    columnSizes.put(name, rows.getInt("COLUMN_SIZE"));
                    if (rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls) nullableColumns.add(name);
                }
            }
            java.util.Set<String> required = new java.util.HashSet<>(Arrays.asList("id", "parent_run_id", "actor_id",
                    "idempotency_key_hash", "request_hash", "replay_id", "state", "response_json", "created_at", "updated_at"));
            if (!columnTypes.keySet().containsAll(required)) {
                throw new IllegalStateException("V13 replay receipt columns are missing");
            }
            java.util.Set<String> nullableRequiredColumns = new java.util.HashSet<>(nullableColumns);
            nullableRequiredColumns.retainAll(required);
            if (!nullableRequiredColumns.isEmpty()) throw new IllegalStateException("V13 replay receipt required columns are nullable: " + nullableRequiredColumns);
            assertCharacterColumn(columnTypes, columnSizes, "id", 64);
            assertCharacterColumn(columnTypes, columnSizes, "parent_run_id", 128);
            assertCharacterColumn(columnTypes, columnSizes, "idempotency_key_hash", 64);
            assertCharacterColumn(columnTypes, columnSizes, "request_hash", 64);
            assertCharacterColumn(columnTypes, columnSizes, "replay_id", 128);
            assertCharacterColumn(columnTypes, columnSizes, "state", 32);
            assertTextColumn(columnTypes, columnSizes, "response_json", platform);
            assertExactType(columnTypes, "actor_id", java.sql.Types.BIGINT);
            assertExactType(columnTypes, "created_at", java.sql.Types.TIMESTAMP);
            assertExactType(columnTypes, "updated_at", java.sql.Types.TIMESTAMP);

            java.util.Set<String> primaryKeyColumns = new java.util.TreeSet<>();
            try (ResultSet keys = metadata.getPrimaryKeys(table.catalog, table.schema, table.name)) {
                while (keys.next()) {
                    if (!sameTableIdentity(table, keys.getString("TABLE_CAT"), keys.getString("TABLE_SCHEM"), keys.getString("TABLE_NAME"))) continue;
                    String actual = keys.getString("COLUMN_NAME");
                    String logical = logicalRequiredIdentifier(metadata, actual);
                    if (logical == null) primaryKeyColumns.add("<invalid>");
                    else primaryKeyColumns.add(logical);
                }
            }
            if (!primaryKeyColumns.equals(java.util.Collections.singleton("id"))) {
                throw new IllegalStateException("V13 replay receipt primary key must be id");
            }
            boolean identityUnique = false;
            try (ResultSet indexes = metadata.getIndexInfo(table.catalog, table.schema, table.name, true, false)) {
                java.util.Map<String, IndexShape> uniqueIndexes = new java.util.HashMap<>();
                while (indexes.next()) {
                    if (!sameTableIdentity(table, indexes.getString("TABLE_CAT"), indexes.getString("TABLE_SCHEM"), indexes.getString("TABLE_NAME"))) continue;
                    if (indexes.getBoolean("NON_UNIQUE")) continue;
                    String indexName = indexes.getString("INDEX_NAME");
                    if (indexName == null) continue;
                    String group = String.valueOf(indexes.getString("TABLE_CAT")) + "|"
                            + String.valueOf(indexes.getString("TABLE_SCHEM")) + "|"
                            + String.valueOf(indexes.getString("TABLE_NAME")) + "|" + indexName;
                    IndexShape shape = uniqueIndexes.computeIfAbsent(group, ignored -> new IndexShape());
                    String filter = indexes.getString("FILTER_CONDITION");
                    if (filter != null && !filter.trim().isEmpty()) shape.filtered = true;
                    short ordinal = indexes.getShort("ORDINAL_POSITION");
                    if (ordinal <= 0) continue;
                    String logical = logicalIdentityIdentifier(metadata, indexes.getString("COLUMN_NAME"));
                    if (logical == null) shape.invalidKey = true;
                    else shape.keys.put((int) ordinal, logical);
                }
                java.util.Set<String> expectedIdentity = new java.util.TreeSet<>(Arrays.asList("actor_id", "parent_run_id", "idempotency_key_hash"));
                identityUnique = uniqueIndexes.values().stream().anyMatch(shape -> {
                    if (shape.filtered || shape.invalidKey || shape.keys.size() != 3) return false;
                    if (!shape.keys.keySet().equals(new java.util.TreeSet<>(Arrays.asList(1, 2, 3)))) return false;
                    return new java.util.HashSet<>(shape.keys.values()).size() == 3 && new java.util.TreeSet<>(shape.keys.values()).equals(expectedIdentity);
                });
            }
            if (!identityUnique) throw new IllegalStateException("V13 replay identity unique constraint missing");
        } catch (Exception failure) {
            throw new IllegalStateException("Failed to verify v13 replay receipt structure", failure);
        }
    }

    private static void assertExactType(Map<String, Integer> actual, String column, int expected) {
        Integer type = actual.get(column);
        if (type == null || type != expected) throw new IllegalStateException("V13 replay receipt column has incompatible SQL type: " + column + "=" + type);
    }

    private static void assertCharacterColumn(Map<String, Integer> types, Map<String, Integer> sizes, String column, int minimumSize) {
        assertExactType(types, column, java.sql.Types.VARCHAR);
        Integer size = sizes.get(column);
        if (size == null || size < minimumSize) throw new IllegalStateException("V13 replay receipt column is too short: " + column + "=" + size);
    }

    static void assertTextColumn(Map<String, Integer> types, Map<String, Integer> sizes, String column, ManagementDatabasePlatform platform) {
        Integer type = types.get(column);
        Integer size = sizes.get(column);
        if (type == null) throw new IllegalStateException("V13 replay receipt text column is missing: " + column);
        if (type == java.sql.Types.VARCHAR) {
            if (size == null || size < 65535) throw new IllegalStateException("V13 replay receipt text column is too short: " + column + "=" + size);
        } else if (type == java.sql.Types.LONGVARCHAR || type == java.sql.Types.LONGNVARCHAR) {
            // MySQL Connector/J reports LONGTEXT COLUMN_SIZE in characters under utf8mb4 (e.g. 536870911 or 1073741823)
            // rather than 2147483647; > 16_777_215 strictly enforces LONGTEXT over TEXT(65535)/MEDIUMTEXT(16777215).
            long minimum = platform == ManagementDatabasePlatform.MYSQL ? 16_777_216L : 65535L;
            if (size == null || size < minimum) throw new IllegalStateException("V13 replay receipt long text column is too short: " + column + "=" + size);
        } else if (type != java.sql.Types.CLOB && type != java.sql.Types.NCLOB) {
            throw new IllegalStateException("V13 replay receipt text column has incompatible SQL type: " + column + "=" + type);
        }
    }

    private static boolean sameTableIdentity(TableIdentity expected, String catalog, String schema, String table) {
        return java.util.Objects.equals(expected.catalog, catalog)
                && java.util.Objects.equals(expected.schema, schema)
                && java.util.Objects.equals(expected.name, table);
    }

    private static boolean matchesUnquotedIdentifier(DatabaseMetaData metadata, String actual, String logical) throws java.sql.SQLException {
        if (logical.equals(actual)) return true;
        if (metadata.storesLowerCaseIdentifiers() && logical.toLowerCase(Locale.ROOT).equals(actual)) return true;
        return metadata.storesUpperCaseIdentifiers() && logical.toUpperCase(Locale.ROOT).equals(actual);
    }

    private static String logicalRequiredIdentifier(DatabaseMetaData metadata, String actual) throws java.sql.SQLException {
        for (String logical : Arrays.asList("id", "parent_run_id", "actor_id", "idempotency_key_hash", "request_hash", "replay_id", "state", "response_json", "created_at", "updated_at")) {
            if (actual != null && matchesUnquotedIdentifier(metadata, actual, logical)) return logical;
        }
        return null;
    }

    private static String logicalIdentityIdentifier(DatabaseMetaData metadata, String actual) throws java.sql.SQLException {
        if (actual == null) return null;
        for (String logical : Arrays.asList("actor_id", "parent_run_id", "idempotency_key_hash")) {
            if (matchesUnquotedIdentifier(metadata, actual, logical)) return logical;
        }
        return null;
    }

    private static final class IndexShape {
        private final TreeMap<Integer, String> keys = new TreeMap<>();
        private boolean filtered;
        private boolean invalidKey;
    }


    private static final class LedgerState {
        private final int schemaVersion;
        private final int minimumRuntimeVersion;
        private final java.sql.Timestamp validatedAt;
        private LedgerState(int schemaVersion, int minimumRuntimeVersion, java.sql.Timestamp validatedAt) {
            this.schemaVersion = schemaVersion;
            this.minimumRuntimeVersion = minimumRuntimeVersion;
            this.validatedAt = validatedAt;
        }
    }

    private static final class TableIdentity {
        private final String catalog;
        private final String schema;
        private final String name;
        private TableIdentity(String catalog, String schema, String name) {
            this.catalog = catalog;
            this.schema = schema;
            this.name = name;
        }
    }

    private void advance(DataSource source) {
        try (Connection connection = source.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                int ledgerVersion;
                try (PreparedStatement lock = connection.prepareStatement("SELECT schema_version, minimum_runtime_version FROM t_management_schema_version WHERE scope='management' FOR UPDATE");
                     ResultSet rows = lock.executeQuery()) {
                    if (!rows.next()) throw new IllegalStateException("Management schema ledger missing during v13 advance");
                    ledgerVersion = rows.getInt(1);
                    int minimumRuntimeVersion = rows.getInt(2);
                    if (rows.next()) throw new IllegalStateException("Management schema ledger is ambiguous during v13 advance");
                    if (ledgerVersion != SOURCE_SCHEMA_VERSION || minimumRuntimeVersion != ManagementSchemaManager.CURRENT_VERSION) {
                        throw new IllegalStateException("Management schema v13 ledger changed before advance");
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement("UPDATE t_management_schema_version SET schema_version=?, minimum_runtime_version=?, validated_at=CURRENT_TIMESTAMP WHERE scope='management' AND schema_version=? AND minimum_runtime_version=?")) {
                    statement.setInt(1, TARGET_SCHEMA_VERSION);
                    statement.setInt(2, ManagementSchemaManager.CURRENT_VERSION);
                    statement.setInt(3, SOURCE_SCHEMA_VERSION);
                    statement.setInt(4, ManagementSchemaManager.CURRENT_VERSION);
                    if (statement.executeUpdate() != 1) throw new IllegalStateException("Management schema v13 ledger CAS refused");
                }
                connection.commit();
            } catch (Exception failure) {
                try { connection.rollback(); } catch (Exception rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            } finally {
                try { connection.setAutoCommit(previousAutoCommit); } catch (Exception ignored) { }
            }
        } catch (Exception failure) {
            throw new IllegalStateException("Failed to advance management schema to v13", failure);
        }
    }
}
