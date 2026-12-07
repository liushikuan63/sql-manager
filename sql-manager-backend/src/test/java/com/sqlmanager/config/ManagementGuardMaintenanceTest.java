package com.sqlmanager.config;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ManagementGuardMaintenanceTest {
    @Test
    void requiresBothOfflineAcknowledgementsBeforeAnyConnectionOrDdl() throws Exception {
        Map<String, String> env = environment();
        assertEquals(2, run(env, "--management-guard-maintenance=initialize", "--operator=test",
                "--reason=initial", "--evidence=checked"));
        try (Connection connection = DriverManager.getConnection(env.get("APP_DB_URL"), "sa", "")) {
            assertFalse(ManagementSchemaManager.tableExists(connection, "t_migration_task"));
            try (ResultSet rows = connection.getMetaData().getTables(null, "SQL_MANAGER_GUARD", "T_RUNTIME_OWNER", null)) {
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void firstInitializationCannotSilentlyCleanAnExistingUncleanOwner() throws Exception {
        Map<String, String> env = environment();
        assertEquals(0, run(env, arguments("initialize")));
        try (ManagementLockSession owner = smoke(env)) {
            assertTrue(owner.acquire());
            assertTrue(owner.proveHeld());
            owner.claimOwner();
        }
        assertEquals(2, run(env, arguments("initialize")));
        try (ManagementLockSession next = smoke(env)) {
            assertTrue(next.acquire());
            assertThrows(java.sql.SQLException.class, next::claimOwner);
        }
        assertEquals("UNCLEAN", field(env, "state"));
    }

    @Test
    void clearRequiresExactOldTokenAuditsEvidenceAndNeverClearsCommitMarkers() throws Exception {
        Map<String, String> env = environment();
        assertEquals(0, run(env, arguments("initialize")));
        try (ManagementLockSession owner = smoke(env)) { assertTrue(owner.acquire()); owner.claimOwner(); }
        String token = field(env, "owner_token");
        try (Connection connection = DriverManager.getConnection(env.get("APP_DB_URL"), "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t_migration_task (id BIGINT, failure_code VARCHAR(64), execution_generation BIGINT)");
            statement.execute("INSERT INTO t_migration_task VALUES (1,'task.commitOutcomeUnknown',7)");
            statement.execute("CREATE TABLE t_migration_shard_ckpt (task_id BIGINT, status INT)");
            statement.execute("INSERT INTO t_migration_shard_ckpt VALUES (1,3)");
        }
        env.put("APP_MANAGEMENT_GUARD_EXPECTED_OWNER_TOKEN", UUID.randomUUID().toString());
        assertEquals(2, run(env, arguments("clear")));
        assertEquals("UNCLEAN", field(env, "state"));
        env.put("APP_MANAGEMENT_GUARD_EXPECTED_OWNER_TOKEN", token);
        assertEquals(0, run(env, arguments("clear")));
        assertEquals("CLEAN", field(env, "state"));
        assertEquals("offline-test", field(env, "cleared_by"));
        assertEquals("independent-ledger-42", field(env, "clear_evidence"));
        assertEquals(2, run(env, arguments("clear"))); // Exact token alone cannot clear a CLEAN row twice.
        try (Connection connection = DriverManager.getConnection(env.get("APP_DB_URL"), "sa", "");
             Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT failure_code,execution_generation FROM t_migration_task")) {
                assertTrue(rows.next()); assertEquals("task.commitOutcomeUnknown", rows.getString(1)); assertEquals(7L, rows.getLong(2));
            }
            try (ResultSet rows = statement.executeQuery("SELECT status FROM t_migration_shard_ckpt")) {
                assertTrue(rows.next()); assertEquals(3, rows.getInt(1));
            }
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM sql_manager_guard.t_runtime_owner_audit")) {
                assertTrue(rows.next()); assertEquals(2L, rows.getLong(1));
            }
        }
        try (ManagementLockSession next = smoke(env)) { assertTrue(next.acquire()); next.claimOwner(); }
        assertEquals("UNCLEAN", field(env, "state"));
    }

    @Test
    void errorsNeverPrintUrlPasswordTokenOrDriverDiagnostics() throws Exception {
        Map<String, String> env = environment();
        env.put("APP_DB_URL", "jdbc:postgresql://sensitive.invalid/private_database");
        env.put("APP_DB_PASSWORD", "private-password-marker");
        env.put("APP_MANAGEMENT_GUARD_EXPECTED_OWNER_TOKEN", "private-owner-token-marker");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(2, ManagementGuardMaintenance.run(arguments("clear"), env, new PrintStream(output, true, "UTF-8")));
        String text = output.toString("UTF-8");
        assertFalse(text.contains("sensitive.invalid")); assertFalse(text.contains("private_database"));
        assertFalse(text.contains("private-password-marker")); assertFalse(text.contains("private-owner-token-marker"));
        assertTrue(text.contains("REFUSED"));
    }

    @Test
    void missingOwnerTableOrMalformedOwnerCannotBeClaimed() throws Exception {
        Map<String, String> env = environment();
        try (ManagementLockSession missing = smoke(env)) {
            assertTrue(missing.acquire()); assertThrows(java.sql.SQLException.class, missing::claimOwner);
        }
        assertEquals(0, run(env, arguments("initialize")));
        try (Connection connection = DriverManager.getConnection(env.get("APP_DB_URL"), "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("UPDATE sql_manager_guard.t_runtime_owner SET owner_token='not-a-uuid'");
        }
        try (ManagementLockSession malformed = smoke(env)) {
            assertTrue(malformed.acquire()); assertThrows(java.sql.SQLException.class, malformed::claimOwner);
        }
    }

    private static String[] arguments(String action) {
        return new String[]{"--management-guard-maintenance=" + action,
                "--confirm-all-processes-workers-jdbc-stopped", "--confirm-all-commit-outcomes-independently-reconciled",
                "--operator=offline-test", "--reason=isolated-test", "--evidence=independent-ledger-42"};
    }
    private static int run(Map<String, String> env, String... args) throws Exception {
        return ManagementGuardMaintenance.run(args, env, new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"));
    }
    private static Map<String, String> environment() {
        Map<String, String> env = new HashMap<>();
        env.put("APP_DB_URL", "jdbc:h2:mem:offline-guard-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        env.put("APP_DB_USERNAME", "sa"); env.put("APP_DB_PASSWORD", "");
        env.put("APP_MANAGEMENT_DATABASE_PLATFORM", "H2"); env.put("APP_MANAGEMENT_GUARD_MODE", "SINGLE_PROCESS_SMOKE");
        return env;
    }
    private static ManagementLockSession smoke(Map<String, String> env) throws Exception {
        return ManagementLockSession.open(ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", env.get("APP_DB_URL"), "sa", "", 2000);
    }
    private static String field(Map<String, String> env, String column) throws Exception {
        try (Connection connection = DriverManager.getConnection(env.get("APP_DB_URL"), "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT " + column + " FROM sql_manager_guard.t_runtime_owner")) {
            assertTrue(rows.next()); return rows.getString(1);
        }
    }
}
