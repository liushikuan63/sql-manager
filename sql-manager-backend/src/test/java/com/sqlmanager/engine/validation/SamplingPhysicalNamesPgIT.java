package com.sqlmanager.engine.validation;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Explicit, disposable local PG only: -Dtest=SamplingPhysicalNamesPgIT. No performance instrumentation. */
class SamplingPhysicalNamesPgIT {

    @Test
    void quotedTableSchemaAndKeyStayDistinctOnPostgres() throws SQLException {
        assertTrue(required("DF28_PG_CONTAINER").matches("df28-[A-Za-z0-9][A-Za-z0-9_.-]*"), "df28- container required");
        assertTrue("df28_it".equals(required("DF28_PG_DATABASE")), "isolated test database required");
        String port = required("DF28_PG_PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535, "high loopback port required");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/df28_it?connectTimeout=5&socketTimeout=30";
        String user = required("DF28_PG_USER");
        try (Connection source = DriverManager.getConnection(url, user, required("DF28_PG_PASSWORD"));
             Connection target = DriverManager.getConnection(url, user, required("DF28_PG_PASSWORD"))) {
            source.setAutoCommit(false);
            target.setAutoCommit(false);
            try {
                checkFixture(source);
                checkFixture(target);
                SamplingPhysicalNamesTest.assertDistinctTables(source, target, "POSTGRESQL");
                SamplingPhysicalNamesTest.assertDistinctSchemasAndKeys(source, target, "POSTGRESQL");
            } finally {
                try { target.rollback(); } finally { source.rollback(); }
            }
        }
    }

    private static void checkFixture(Connection connection) throws SQLException {
        assertTrue("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName()));
        assertTrue(connection.getMetaData().getDatabaseMajorVersion() >= 12);
        try (Statement statement = connection.createStatement()) {
            try (ResultSet result = statement.executeQuery("SELECT current_database(), current_user")) {
                assertTrue(result.next() && "df28_it".equals(result.getString(1))
                        && required("DF28_PG_USER").equals(result.getString(2)), "unexpected database or role");
            }
            statement.execute("SET LOCAL lock_timeout = '3s'");
            statement.execute("SET LOCAL statement_timeout = '10s'");
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.trim().isEmpty(), name + " required");
        return value;
    }
}
