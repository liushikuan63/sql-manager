package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.jdbc.FailureCode;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;

/** Physical identity checks happen before the executor can issue any target DML. */
final class PhysicalConnectionVerifier {
    static final int NETWORK_TIMEOUT_MILLIS = 10_000;
    static final int QUERY_TIMEOUT_SECONDS = 10;

    private PhysicalConnectionVerifier() { }

    static void verify(Connection connection, SnapshotPlan.FrozenTable frozen) throws Exception {
        boolean mysql = frozen.jdbc.dialect() == JdbcDialect.MYSQL8;
        Server physical = verifyServer(connection, mysql, frozen.serverMajorVersion, frozen.driverName, frozen.driverVersion);
        String server = physical.identity();
        String namespace = frozen.catalog;
        String table = frozen.jdbc.table();
        if (physical.foldCase()) {
            namespace = namespace.toLowerCase(Locale.ROOT);
            table = table.toLowerCase(Locale.ROOT);
        }
        if (!mysql) {
            if (!frozen.catalog.equals(connection.getCatalog())) throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
            namespace = frozen.catalog + "\u0000" + frozen.schema;
        }
        String identity = WorkerJson.hash("jdbc-target-v1\u0000" + server + "\u0000" + namespace + "\u0000" + table);
        if (!WorkerJson.sameHash(server, frozen.serverIdentity) || !WorkerJson.sameHash(identity, frozen.tableIdentity)) {
            throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
        }
        if (connection.getWarnings() != null) throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
    }

    static void verifyQuery(Connection connection, FrozenQuery frozen) throws Exception {
        boolean mysql = frozen.dialect == JdbcDialect.MYSQL8;
        Server physical = verifyServer(connection, mysql, mysql ? 8 : 16, frozen.driverName, frozen.driverVersion);
        if (!WorkerJson.sameHash(physical.identity(), frozen.serverIdentity) || !frozen.catalog.equals(connection.getCatalog())
                || !mysql && !frozen.schema.equals(connection.getSchema()) || connection.getWarnings() != null) {
            throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
        }
    }

    private record Server(String identity, boolean foldCase) { }

    private static Server verifyServer(Connection connection, boolean mysql, int major, String name, String version) throws Exception {
        if (connection == null || connection.isClosed() || !connection.getAutoCommit()) {
            throw new PreflightFailure(FailureCode.INVALID_CONNECTION);
        }
        connection.setNetworkTimeout(Runnable::run, NETWORK_TIMEOUT_MILLIS);
        int timeout = connection.getNetworkTimeout();
        if (timeout <= 0 || timeout > NETWORK_TIMEOUT_MILLIS) throw new PreflightFailure(FailureCode.INVALID_CONNECTION);
        DatabaseMetaData metadata = connection.getMetaData();
        if (metadata == null || !(mysql ? "MySQL" : "PostgreSQL").equalsIgnoreCase(metadata.getDatabaseProductName())
                || metadata.getDatabaseMajorVersion() != major || !metadata.supportsTransactions()) {
            throw new PreflightFailure(FailureCode.UNSUPPORTED_DATABASE);
        }
        if (!name.equals(metadata.getDriverName()) || !version.equals(metadata.getDriverVersion())) {
            throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
        }
        String identifier;
        boolean foldCase = false;
        try (Statement query = connection.createStatement()) {
            query.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rows = query.executeQuery(mysql
                    ? "SELECT @@server_uuid, @@lower_case_table_names"
                    : "SELECT system_identifier::text FROM pg_control_system()")) {
                if (!rows.next()) throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
                identifier = rows.getString(1);
                if (identifier == null || identifier.isEmpty() || identifier.length() > 128
                        || !identifier.matches("[A-Za-z0-9_-]+")) throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
                if (mysql) {
                    int casing = rows.getInt(2);
                    if (rows.wasNull() || casing < 0 || casing > 2) throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
                    foldCase = casing != 0;
                }
                if (rows.next() || rows.getWarnings() != null || query.getWarnings() != null) {
                    throw new PreflightFailure(FailureCode.SCHEMA_DRIFT);
                }
            }
        }
        String server = WorkerJson.hash((mysql ? "MYSQL" : "POSTGRESQL") + "\u0000" + identifier);
        return new Server(server, foldCase);
    }

    static final class PreflightFailure extends Exception {
        final FailureCode code;
        PreflightFailure(FailureCode code) { super(code.name()); this.code = code; }
    }
}
