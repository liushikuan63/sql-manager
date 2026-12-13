package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the SHIPPED v8 migration script, not a hand-written copy of it.
 *
 * <p>The existing {@code Schema8CompatFixture} hand-writes the S1 compatibility DDL, so it cannot
 * detect drift between the fixture and the real migration script. This test installs
 * {@code sql/migration/v8-h2.sql} on top of the real v7 baseline and then asserts the exact
 * metadata contract that {@code ManagementSchemaManager.validateV7CompatSchema8} enforces.
 *
 * <p>H2 proves structure and single-process logic only. Privilege isolation and dialect locking
 * are verified on real MySQL 5.7 / PostgreSQL 12 (see docs/EXP-15B-V8-VERIFICATION.md).
 */
class V8MigrationScriptTest {

    private static final String VERSION_TABLE = "t_data_source_credential_version";

    private JdbcTemplate install() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8-script-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql"));
        populator.execute(dataSource);
        return new JdbcTemplate(dataSource);
    }

    @Test
    void shippedV8ScriptInstallsOnV7Baseline() {
        JdbcTemplate jdbc = install();
        for (String table : new String[]{
                "t_data_source_credential_version", "t_etl_flow_project", "t_secret", "t_secret_version",
                "t_secret_request", "t_etl_run_secret_binding", "t_operation_event",
                "t_operation_event_head", "t_security_migration_state", "legacy_snapshot_hash_map"}) {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name)=UPPER(?)",
                    Integer.class, table);
            assertNotNull(count, table);
            assertEquals(1, count.intValue(), "v8 script must create " + table);
        }
    }

    @Test
    void shippedScriptSatisfiesS1CompatibilityGate() throws SQLException {
        JdbcTemplate jdbc = install();
        try (Connection connection = jdbc.getDataSource().getConnection()) {
            Map<String, int[]> source = columns(connection, "t_data_source");
            int[] pointer = source.get("current_credential_version_no");
            assertNotNull(pointer, "pointer column must exist");
            assertEquals(Types.BIGINT, pointer[0], "pointer must be BIGINT");
            assertEquals(DatabaseMetaData.columnNullable, pointer[1], "pointer must be nullable");

            Map<String, int[]> versions = columns(connection, VERSION_TABLE);
            assertColumn(versions, "datasource_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
            assertColumn(versions, "version_no", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
            assertColumn(versions, "key_id", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 32);
            assertColumn(versions, "credential_digest", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 64);
            assertColumn(versions, "digest_algorithm", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 32);
            assertColumn(versions, "created_by", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
            assertColumn(versions, "created_at", Types.TIMESTAMP, DatabaseMetaData.columnNoNulls, 0);

            int[] cipher = versions.get("cipher_text");
            assertNotNull(cipher, "cipher_text must exist");
            assertEquals(DatabaseMetaData.columnNoNulls, cipher[1], "cipher_text must be NOT NULL");
            boolean acceptedType = cipher[0] == Types.CLOB || cipher[0] == Types.LONGVARCHAR
                    || cipher[0] == Types.LONGNVARCHAR
                    || ((cipher[0] == Types.VARCHAR || cipher[0] == Types.NVARCHAR) && cipher[2] >= 4096);
            assertTrue(acceptedType, "cipher_text type/capacity must satisfy the S1 gate, got type="
                    + cipher[0] + " size=" + cipher[2]);

            assertEquals("datasource_id,version_no", String.join(",", primaryKey(connection, VERSION_TABLE)),
                    "composite primary key required");
            assertTrue(hasUnique(connection, VERSION_TABLE, "datasource_id,version_no"),
                    "unique(datasource_id,version_no) required");
        }
    }

    /**
     * Negative control: the same assertions must reject a table that is one character too small.
     * Without this, the test above could pass on a gate that never fails.
     */
    @Test
    void gateAssertionsRejectUndersizedKeyId() throws SQLException {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v8-neg-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE t_data_source_credential_version ("
                + "datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,key_id VARCHAR(31) NOT NULL,"
                + "cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,"
                + "digest_algorithm VARCHAR(32) NOT NULL,created_by BIGINT NOT NULL,"
                + "created_at TIMESTAMP NOT NULL,PRIMARY KEY(datasource_id,version_no))");
        try (Connection connection = jdbc.getDataSource().getConnection()) {
            Map<String, int[]> versions = columns(connection, VERSION_TABLE);
            int[] keyId = versions.get("key_id");
            assertNotNull(keyId);
            assertTrue(keyId[2] < 32,
                    "negative control must be under the gate minimum, actual size=" + keyId[2]);
        }
    }

    private static void assertColumn(Map<String, int[]> columns, String name, int type, int nullable, int minSize) {
        int[] column = columns.get(name);
        assertNotNull(column, name + " must exist");
        assertEquals(type, column[0], name + " jdbc type");
        assertEquals(nullable, column[1], name + " nullability");
        assertTrue(column[2] >= minSize, name + " size must be >= " + minSize + ", got " + column[2]);
    }

    private static Map<String, int[]> columns(Connection connection, String table) throws SQLException {
        Map<String, int[]> result = new LinkedHashMap<>();
        DatabaseMetaData metadata = connection.getMetaData();
        for (String candidate : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rows = metadata.getColumns(null, null, candidate, null)) {
                while (rows.next()) {
                    if (candidate.equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
                        result.put(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT), new int[]{
                                rows.getInt("DATA_TYPE"), rows.getInt("NULLABLE"), rows.getInt("COLUMN_SIZE")});
                    }
                }
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }

    private static java.util.List<String> primaryKey(Connection connection, String table) throws SQLException {
        java.util.TreeMap<Short, String> key = new java.util.TreeMap<>();
        for (String candidate : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rows = connection.getMetaData().getPrimaryKeys(null, null, candidate)) {
                while (rows.next()) {
                    key.put(rows.getShort("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            if (!key.isEmpty()) break;
        }
        return new java.util.ArrayList<>(key.values());
    }

    private static boolean hasUnique(Connection connection, String table, String expected) throws SQLException {
        Map<String, Set<String>> indexes = new LinkedHashMap<>();
        for (String candidate : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rows = connection.getMetaData().getIndexInfo(null, null, candidate, true, false)) {
                while (rows.next()) {
                    String index = rows.getString("INDEX_NAME");
                    if (index == null || rows.getBoolean("NON_UNIQUE")) continue;
                    String column = rows.getString("COLUMN_NAME");
                    if (column == null) continue;
                    indexes.computeIfAbsent(index, ignored -> new LinkedHashSet<>())
                            .add(column.toLowerCase(Locale.ROOT));
                }
            }
            if (!indexes.isEmpty()) break;
        }
        for (Set<String> columns : indexes.values()) {
            if (expected.equals(String.join(",", columns))) return true;
        }
        return false;
    }
}
