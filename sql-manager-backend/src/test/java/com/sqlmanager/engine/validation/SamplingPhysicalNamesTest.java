package com.sqlmanager.engine.validation;

import com.sqlmanager.engine.validation.ValidationExecutor.ValidationContext;
import com.sqlmanager.engine.validation.ValidationExecutor.ValidationResult;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SamplingPhysicalNamesTest {

    @Test
    void uppercaseTableDoesNotReadIdenticalLowercaseTables() throws SQLException {
        try (Connection source = open(); Connection target = open()) {
            assertDistinctTables(source, target, "POSTGRESQL");
        }
    }

    @Test
    void uppercaseSchemaAndKeyRemainDistinctFromLowercaseNames() throws SQLException {
        try (Connection source = open(); Connection target = open()) {
            assertDistinctSchemasAndKeys(source, target, "HIGHGO");
        }
    }

    @Test
    void embeddedDoubleQuotesBelongToTheName() throws SQLException {
        try (Connection source = open(); Connection target = open()) {
            for (Connection connection : Arrays.asList(source, target)) {
                execute(connection, "CREATE SCHEMA \"X\"\"Y\"",
                        "CREATE TABLE \"X\"\"Y\".\"I\"\"T\" (\"I\"\"D\" VARCHAR(8) PRIMARY KEY, note TEXT)",
                        "INSERT INTO \"X\"\"Y\".\"I\"\"T\" VALUES ('a','ok'), ('b','ok')");
            }
            ValidationResult result = new SamplingValidator().validate(context(source, target,
                    "POSTGRESQL", "X\"Y", "I\"T", "I\"D"));
            assertEquals(1, result.getResult());
            assertEquals(2, result.getSampledRows());
            assertEquals(0, result.getDiffCount());
        }
    }

    // Also run these fixtures with the real driver in SamplingPhysicalNamesPgIT.
    static void assertDistinctTables(Connection source, Connection target, String dbType) throws SQLException {
        String srcSchema = newSchema();
        String destSchema = newSchema();
        for (Connection connection : Arrays.asList(source, target)) {
            String schema = connection == source ? srcSchema : destSchema;
            execute(connection, "CREATE SCHEMA " + schema,
                    "CREATE TABLE " + schema + ".items (id INT PRIMARY KEY, note TEXT)",
                    "INSERT INTO " + schema + ".items VALUES (1, 'equal')",
                    "CREATE TABLE " + schema + ".\"ITEMS\" (id INT PRIMARY KEY, note TEXT)",
                    "INSERT INTO " + schema + ".\"ITEMS\" VALUES (2, 'same'), (1, '"
                            + (connection == source ? "before" : "after") + "')");
        }
        ValidationContext context = context(source, target, dbType, srcSchema, "ITEMS", "id");
        context.setDestSchema(destSchema);
        assertSingleDifference(new SamplingValidator().validate(context), 2);
        context.setSrcTable("items");
        context.setDestTable("items");
        ValidationResult matching = new SamplingValidator().validate(context);
        assertEquals(1, matching.getResult());
        assertEquals(1, matching.getSampledRows());
        assertEquals(0, matching.getDiffCount());
        assertNull(matching.getDiffDetail());
    }

    static void assertDistinctSchemasAndKeys(Connection source, Connection target, String dbType) throws SQLException {
        String srcSchema = newSchema().toUpperCase(Locale.ROOT);
        String destSchema = newSchema().toUpperCase(Locale.ROOT);
        for (Connection connection : Arrays.asList(source, target)) {
            String upper = connection == source ? srcSchema : destSchema;
            String lower = upper.toLowerCase(Locale.ROOT);
            String table = "\"" + upper + "\".items";
            execute(connection, "CREATE SCHEMA " + lower, "CREATE SCHEMA \"" + upper + "\"",
                    "CREATE TABLE " + lower + ".items (id INT PRIMARY KEY, note TEXT)",
                    "INSERT INTO " + lower + ".items VALUES (1, 'equal')",
                    "CREATE TABLE " + table + " (id INT, \"ID\" INT PRIMARY KEY, note TEXT)",
                    "INSERT INTO " + table + " VALUES (10,3,'same'), (20,2,'same'), (30,1,'"
                            + (connection == source ? "before" : "after") + "')");
        }
        ValidationContext context = context(source, target, dbType, srcSchema, "items", "ID");
        context.setDestSchema(destSchema);
        assertSingleDifference(new SamplingValidator().validate(context), 3);
    }

    private static String newSchema() {
        return "df28_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static void assertSingleDifference(ValidationResult result, int count) {
        assertEquals(2, result.getResult());
        assertEquals(count, result.getSrcCount());
        assertEquals(count, result.getDestCount());
        assertEquals(2, result.getSampledRows());
        assertEquals(1, result.getDiffCount());
        assertEquals("PK=1, 列=note, 源值=before, 目标值=after", result.getDiffDetail());
        assertEquals("1", result.getDetails().get(0).get("pkValue"));
    }

    private static ValidationContext context(Connection source, Connection target, String dbType,
                                             String schema, String table, String key) {
        return ValidationContext.builder().taskId(1L).sourceConnection(source).targetConnection(target)
                .srcDbType(dbType).destDbType(dbType).srcSchema(schema).destSchema(schema)
                .srcTable(table).destTable(table).primaryKeyColumns(Collections.singletonList(key))
                .sampleSize(2).build();
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
    }

    private static void execute(Connection connection, String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) statement.execute(sql);
        }
    }
}
