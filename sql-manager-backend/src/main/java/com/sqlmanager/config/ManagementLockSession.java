package com.sqlmanager.config;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dedicated, non-pooled physical connection. No application SQL is exposed on this session. */
public class ManagementLockSession implements AutoCloseable {
    static final int PG_LOCK_CLASS = 1397576530;
    static final int PG_LOCK_OBJECT = 1163152464;
    static final String SCOPE = "management-runtime-v1";
    private static final ExecutorService NETWORK_TIMEOUT_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "management-guard-network-timeout");
        thread.setDaemon(true);
        return thread;
    });

    private final Connection connection;
    private final ManagementDatabasePlatform platform;
    private final int queryTimeoutSeconds;
    private final boolean smoke;
    private String catalog;
    private String lockName;
    private long sessionId;
    private boolean acquired;

    ManagementLockSession(Connection connection, ManagementDatabasePlatform platform,
                          int timeoutMillis, boolean smoke) throws SQLException {
        this.connection = connection;
        this.platform = platform;
        this.smoke = smoke;
        this.queryTimeoutSeconds = Math.max(1, (timeoutMillis + 999) / 1000);
        connection.setNetworkTimeout(NETWORK_TIMEOUT_EXECUTOR, timeoutMillis);
    }

    public static ManagementLockSession open(ManagementDatabasePlatform platform, String mode,
                                              String url, String username, String password,
                                              int timeoutMillis) throws SQLException {
        boolean smoke = "SINGLE_PROCESS_SMOKE".equals(mode);
        if (platform == ManagementDatabasePlatform.H2 ? !smoke : !"GUARDED".equals(mode)) {
            throw new SQLException("H2 requires explicit SINGLE_PROCESS_SMOKE; PG/MySQL require GUARDED");
        }
        if (timeoutMillis < 1000 || timeoutMillis > 10000) { throw new SQLException("invalid guard timeout"); }
        if (url == null || !url.startsWith(platform == ManagementDatabasePlatform.POSTGRESQL
                ? "jdbc:postgresql:" : platform == ManagementDatabasePlatform.MYSQL ? "jdbc:mysql:" : "jdbc:h2:")) {
            throw new SQLException("management JDBC platform mismatch");
        }
        Properties properties = new Properties();
        if (username != null) { properties.setProperty("user", username); }
        if (password != null) { properties.setProperty("password", password); }
        String boundedUrl = boundedUrl(platform, url, timeoutMillis);
        Connection connection = DriverManager.getConnection(boundedUrl, properties);
        try {
            return new ManagementLockSession(connection, platform, timeoutMillis, smoke);
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException ignored) { }
            throw failure;
        }
    }

    static String boundedUrl(ManagementDatabasePlatform platform, String url, int timeoutMillis) {
        if (platform == ManagementDatabasePlatform.H2) { return url; }
        String[] parts = url.split("\\?", 2);
        if (platform == ManagementDatabasePlatform.MYSQL) {
            // Multi-host/failover drivers can change the underlying physical session. Do not use
            // their URL modes for a session lock, even if ordinary business pools use them.
            String prefix = "jdbc:mysql://";
            int path = parts[0].indexOf('/', prefix.length());
            if (!parts[0].startsWith(prefix) || path < 0
                    || !parts[0].substring(prefix.length(), path).matches("[A-Za-z0-9._:\\[\\]-]+")) {
                throw new IllegalArgumentException("Management lock requires a single-host MySQL JDBC URL without failover");
            }
        }
        StringBuilder bounded = new StringBuilder(parts[0]).append('?');
        if (parts.length == 2) {
            for (String parameter : parts[1].split("&")) {
                String name;
                try { name = URLDecoder.decode(parameter.split("=", 2)[0], "UTF-8"); }
                catch (Exception malformed) { throw new IllegalArgumentException("Invalid management JDBC option encoding"); }
                if (platform == ManagementDatabasePlatform.MYSQL
                        && ("useConfigs".equalsIgnoreCase(name) || "propertiesTransform".equalsIgnoreCase(name))) {
                    throw new IllegalArgumentException("Management lock cannot use JDBC configuration transforms");
                }
                if (!"connectTimeout".equalsIgnoreCase(name) && !"socketTimeout".equalsIgnoreCase(name)
                        && !"autoReconnect".equalsIgnoreCase(name) && !"autoReconnectForPools".equalsIgnoreCase(name)
                        && !"reconnectAtTxEnd".equalsIgnoreCase(name)) {
                    bounded.append(parameter).append('&');
                }
            }
        }
        if (platform == ManagementDatabasePlatform.MYSQL) {
            bounded.append("autoReconnect=false&autoReconnectForPools=false&reconnectAtTxEnd=false&");
        }
        int connectTimeout = platform == ManagementDatabasePlatform.POSTGRESQL
                ? (timeoutMillis + 999) / 1000 : timeoutMillis;
        return bounded.append("connectTimeout=").append(connectTimeout)
                .append("&socketTimeout=").append(connectTimeout).toString();
    }

    public boolean acquire() throws SQLException {
        if (acquired) { throw new SQLException("lock acquisition is not reentrant"); }
        if (platform == ManagementDatabasePlatform.POSTGRESQL) {
            try (PreparedStatement statement = statement("SELECT pg_backend_pid(), pg_try_advisory_lock(?, ?)")) {
                statement.setInt(1, PG_LOCK_CLASS);
                statement.setInt(2, PG_LOCK_OBJECT);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) { return false; }
                    sessionId = rows.getLong(1);
                    acquired = rows.getBoolean(2) && !rows.wasNull();
                }
            }
        } else if (platform == ManagementDatabasePlatform.MYSQL) {
            int lowerCase;
            try (PreparedStatement statement = statement("SELECT CONNECTION_ID(), DATABASE(), @@lower_case_table_names");
                 ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) { return false; }
                sessionId = rows.getLong(1);
                catalog = rows.getString(2);
                lowerCase = rows.getInt(3);
            }
            if (catalog == null || catalog.trim().isEmpty()) { throw new SQLException("management database required"); }
            if (lowerCase != 0) { catalog = catalog.toLowerCase(Locale.ROOT); }
            lockName = mysqlLockName(catalog);
            try (PreparedStatement statement = statement("SELECT GET_LOCK(?, 0)")) {
                statement.setString(1, lockName);
                try (ResultSet rows = statement.executeQuery()) {
                    acquired = rows.next() && rows.getInt(1) == 1 && !rows.wasNull();
                }
            }
        } else {
            if (!smoke) { throw new SQLException("H2 is not a multi-process guard"); }
            acquired = !connection.isClosed();
        }
        return acquired;
    }

    public boolean proveHeld() throws SQLException {
        if (!acquired || connection.isClosed()) { return false; }
        if (platform == ManagementDatabasePlatform.POSTGRESQL) {
            String sql = "SELECT pg_backend_pid() = ? AND EXISTS (SELECT 1 FROM pg_catalog.pg_locks "
                    + "WHERE locktype='advisory' AND pid=? AND database=(SELECT oid FROM pg_catalog.pg_database "
                    + "WHERE datname=current_database()) AND classid=CAST(? AS oid) AND objid=CAST(? AS oid) "
                    + "AND objsubid=2 AND mode='ExclusiveLock' AND granted)";
            try (PreparedStatement statement = statement(sql)) {
                statement.setLong(1, sessionId);
                statement.setLong(2, sessionId);
                statement.setLong(3, PG_LOCK_CLASS);
                statement.setLong(4, PG_LOCK_OBJECT);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() && rows.getBoolean(1) && !rows.wasNull();
                }
            }
        }
        if (platform == ManagementDatabasePlatform.MYSQL) {
            try (PreparedStatement statement = statement("SELECT CONNECTION_ID(), IS_USED_LOCK(?)")) {
                statement.setString(1, lockName);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next() || rows.getLong(1) != sessionId) { return false; }
                    long holder = rows.getLong(2);
                    return !rows.wasNull() && holder == sessionId;
                }
            }
        }
        // This is deliberately only a connectivity check in explicitly unsafe single-process smoke mode.
        try (PreparedStatement statement = statement("SELECT 1"); ResultSet rows = statement.executeQuery()) {
            return rows.next() && rows.getInt(1) == 1;
        }
    }

    static String mysqlLockName(String normalizedCatalog) throws SQLException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                    ("sql-manager-runtime-v1:" + normalizedCatalog).getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder("sqlmgr:");
            for (int i = 0; i < 28; i++) { name.append(String.format(Locale.ROOT, "%02x", hash[i] & 0xff)); }
            return name.toString(); // 63 ASCII characters, independent of JDBC URL/host spelling.
        } catch (Exception failure) { throw new SQLException("lock identity unavailable"); }
    }

    public void claimOwner() throws SQLException {
        requireProof();
        OwnerRecord old = readOwner();
        if (!"CLEAN".equals(old.state)) { throw new SQLException("offline UNCLEAN reconciliation required"); }
        String newToken = UUID.randomUUID().toString();
        connection.setAutoCommit(false);
        try (PreparedStatement statement = statement("UPDATE " + ownerTable()
                + " SET owner_token=?, state='UNCLEAN', claimed_at=CURRENT_TIMESTAMP"
                + " WHERE scope=? AND owner_token=? AND state='CLEAN'")) {
            statement.setString(1, newToken);
            statement.setString(2, SCOPE);
            statement.setString(3, old.token);
            if (statement.executeUpdate() != 1) { throw new SQLException("owner claim CAS refused"); }
            requireProof();
            connection.commit(); // Any exception, including acknowledgement loss, refuses startup.
            connection.setAutoCommit(true);
        } catch (SQLException failure) {
            rollbackQuietly();
            throw failure;
        }
        OwnerRecord current = readOwner();
        if (!newToken.equals(current.token) || !"UNCLEAN".equals(current.state)) {
            throw new SQLException("owner claim not durable");
        }
    }

    /** Offline only. Never called from ordinary startup or a schema/data SQL script. */
    public void initializeOwner(String operator, String reason, String evidence) throws SQLException {
        requireProof();
        validateEvidence(operator, reason, evidence);
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            if (platform != ManagementDatabasePlatform.MYSQL) {
                statement.execute("CREATE SCHEMA IF NOT EXISTS sql_manager_guard");
            }
            statement.execute("CREATE TABLE IF NOT EXISTS " + ownerTable() + " (scope VARCHAR(64) PRIMARY KEY, "
                    + "owner_token VARCHAR(36) NOT NULL, state VARCHAR(7) NOT NULL, claimed_at TIMESTAMP NULL, "
                    + "cleared_at TIMESTAMP NOT NULL, cleared_by VARCHAR(128) NOT NULL, "
                    + "clear_reason VARCHAR(512) NOT NULL, clear_evidence VARCHAR(2000) NOT NULL)");
            statement.execute("CREATE TABLE IF NOT EXISTS " + auditTable() + " (owner_token VARCHAR(36) NOT NULL, "
                    + "operation VARCHAR(16) NOT NULL, operator_name VARCHAR(128) NOT NULL, "
                    + "reason VARCHAR(512) NOT NULL, evidence VARCHAR(2000) NOT NULL, recorded_at TIMESTAMP NOT NULL)");
        }
        requireProof();
        connection.setAutoCommit(false);
        try (PreparedStatement statement = statement("INSERT INTO " + ownerTable()
                + " (scope,owner_token,state,claimed_at,cleared_at,cleared_by,clear_reason,clear_evidence) "
                + "VALUES (?,?,'CLEAN',NULL,CURRENT_TIMESTAMP,?,?,?)")) {
            String token = UUID.randomUUID().toString();
            statement.setString(1, SCOPE);
            statement.setString(2, token);
            statement.setString(3, operator);
            statement.setString(4, reason);
            statement.setString(5, evidence);
            // A pre-existing row is an error, not an initialization success or an implicit clear.
            if (statement.executeUpdate() != 1) { throw new SQLException("owner initialization refused"); }
            audit(token, "INITIALIZE", operator, reason, evidence);
            requireProof();
            connection.commit();
            connection.setAutoCommit(true);
        } catch (SQLException failure) { rollbackQuietly(); throw failure; }
    }

    /** Offline exact-token CAS. Does not touch task, checkpoint or commit-intent tables. */
    public void clearOwner(String expectedToken, String operator, String reason, String evidence) throws SQLException {
        requireProof();
        validateEvidence(operator, reason, evidence);
        if (!validToken(expectedToken)) { throw new SQLException("exact owner token required"); }
        OwnerRecord old = readOwner();
        if (!expectedToken.equals(old.token) || !"UNCLEAN".equals(old.state)) {
            throw new SQLException("owner reconciliation CAS refused");
        }
        connection.setAutoCommit(false);
        try (PreparedStatement statement = statement("UPDATE " + ownerTable()
                + " SET state='CLEAN', cleared_at=CURRENT_TIMESTAMP, cleared_by=?, clear_reason=?, clear_evidence=? "
                + "WHERE scope=? AND owner_token=? AND state='UNCLEAN'")) {
            statement.setString(1, operator);
            statement.setString(2, reason);
            statement.setString(3, evidence);
            statement.setString(4, SCOPE);
            statement.setString(5, expectedToken);
            if (statement.executeUpdate() != 1) { throw new SQLException("owner reconciliation CAS refused"); }
            audit(expectedToken, "CLEAR_UNCLEAN", operator, reason, evidence);
            requireProof();
            connection.commit();
            connection.setAutoCommit(true);
        } catch (SQLException failure) { rollbackQuietly(); throw failure; }
    }

    private OwnerRecord readOwner() throws SQLException {
        try (PreparedStatement statement = statement("SELECT scope,owner_token,state,claimed_at,cleared_at,"
                + "cleared_by,clear_reason,clear_evidence FROM " + ownerTable());
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) { throw new SQLException("offline owner initialization required"); }
            String scope = rows.getString(1);
            String token = rows.getString(2);
            String state = rows.getString(3);
            Timestamp claimedAt = rows.getTimestamp(4);
            Timestamp clearedAt = rows.getTimestamp(5);
            String operator = rows.getString(6);
            String reason = rows.getString(7);
            String evidence = rows.getString(8);
            if (!SCOPE.equals(scope) || !validToken(token)
                    || !("CLEAN".equals(state) || "UNCLEAN".equals(state))
                    || ("UNCLEAN".equals(state) && claimedAt == null) || clearedAt == null || rows.next()) {
                throw new SQLException("malformed runtime owner record");
            }
            validateEvidence(operator, reason, evidence);
            return new OwnerRecord(token, state);
        }
    }

    private void audit(String token, String operation, String operator, String reason, String evidence) throws SQLException {
        try (PreparedStatement statement = statement("INSERT INTO " + auditTable()
                + " (owner_token,operation,operator_name,reason,evidence,recorded_at) VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)")) {
            statement.setString(1, token);
            statement.setString(2, operation);
            statement.setString(3, operator);
            statement.setString(4, reason);
            statement.setString(5, evidence);
            if (statement.executeUpdate() != 1) { throw new SQLException("owner audit write refused"); }
        }
    }

    private void requireProof() throws SQLException {
        if (!proveHeld()) { throw new SQLException("session ownership proof failed"); }
    }

    private PreparedStatement statement(String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(queryTimeoutSeconds);
        return statement;
    }

    private String ownerTable() { return namespace() + "t_runtime_owner"; }
    private String auditTable() { return namespace() + "t_runtime_owner_audit"; }
    private String namespace() {
        return platform == ManagementDatabasePlatform.MYSQL
                ? "`" + catalog.replace("`", "``") + "`." : "sql_manager_guard.";
    }

    private static boolean validToken(String token) {
        if (token == null) { return false; }
        try { return UUID.fromString(token).toString().equals(token); }
        catch (IllegalArgumentException failure) { return false; }
    }

    private static void validateEvidence(String operator, String reason, String evidence) throws SQLException {
        if (blank(operator) || operator.length() > 128 || blank(reason) || reason.length() > 512
                || blank(evidence) || evidence.length() > 2000) {
            throw new SQLException("operator, reason and reconciliation evidence are required");
        }
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private void rollbackQuietly() { try { connection.rollback(); } catch (SQLException ignored) { } }
    @Override public void close() throws SQLException { connection.close(); }

    private static final class OwnerRecord {
        final String token;
        final String state;
        OwnerRecord(String token, String state) { this.token = token; this.state = state; }
    }
}
