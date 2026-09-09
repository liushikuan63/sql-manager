package com.sqlmanager.engine.validation;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrimaryKeyHashValidatorCompatibilityTest {

    @Test
    void binaryPrimaryKeysMatchAcrossIndependentJdbcArrays() throws Exception {
        try (Connection source = open("hash-binary-source"); Connection target = open("hash-binary-target")) {
            createBinaryTable(source);
            createBinaryTable(target);
            insertBytes(source, new byte[] {0x00, 0x01, (byte) 0xff});
            insertBytes(target, new byte[] {0x00, 0x01, (byte) 0xff});

            ValidationExecutor.ValidationResult result = new PrimaryKeyHashValidator()
                    .validate(context(source, target, "binary_keys", 8));

            assertEquals(1, result.getResult());
            assertEquals(0, result.getDiffCount());
        }
    }

    @Test
    void numericScaleAndNanosecondTimestampKeysHaveStableCanonicalHashes() throws Exception {
        try (Connection source = open("hash-typed-source"); Connection target = open("hash-typed-target")) {
            try (Statement statement = source.createStatement()) {
                statement.execute("CREATE TABLE numeric_keys (id DECIMAL(12, 4) PRIMARY KEY)");
                statement.execute("CREATE TABLE timestamp_keys (id TIMESTAMP(9) PRIMARY KEY)");
            }
            try (Statement statement = target.createStatement()) {
                statement.execute("CREATE TABLE numeric_keys (id DECIMAL(12, 2) PRIMARY KEY)");
                statement.execute("CREATE TABLE timestamp_keys (id TIMESTAMP(9) PRIMARY KEY)");
            }
            insertNumber(source, new BigDecimal("1.0000"));
            insertNumber(target, new BigDecimal("1.00"));
            Timestamp timestamp = Timestamp.from(Instant.ofEpochSecond(1_710_000_000L, 123_456_789));
            insertTimestamp(source, timestamp);
            insertTimestamp(target, Timestamp.from(timestamp.toInstant()));

            PrimaryKeyHashValidator validator = new PrimaryKeyHashValidator();
            assertEquals(1, validator.validate(context(source, target, "numeric_keys", 8)).getResult());
            assertEquals(1, validator.validate(context(source, target, "timestamp_keys", 8)).getResult());
        }
    }

    @Test
    void mismatchReportsRealMissingAndUnexpectedPrimaryKeysInsteadOfShardSize() throws Exception {
        try (Connection source = open("hash-diff-source"); Connection target = open("hash-diff-target")) {
            createTextTable(source);
            createTextTable(target);
            insertText(source, "alpha");
            insertText(source, "bravo");
            insertText(target, "alpha");
            insertText(target, "charlie");

            ValidationExecutor.ValidationResult result = new PrimaryKeyHashValidator()
                    .validate(context(source, target, "text_keys", 10));

            assertEquals(2, result.getResult());
            assertEquals(2, result.getDiffCount());
            assertTrue(result.getDiffDetail().contains("text:bravo"));
            assertTrue(result.getDiffDetail().contains("text:charlie"));
        }
    }

    @Test
    void dialectSpecificInParameterLimitsStayBelowKnownDriverLimits() {
        assertEquals(1_000, PrimaryKeyHashValidator.inParameterLimit("ORACLE"));
        assertEquals(1_000, PrimaryKeyHashValidator.inParameterLimit("DAMENG"));
        assertEquals(2_000, PrimaryKeyHashValidator.inParameterLimit("SQLSERVER"));
        assertEquals(10_000, PrimaryKeyHashValidator.inParameterLimit("POSTGRESQL"));
        assertEquals(1_000, PrimaryKeyHashValidator.inParameterLimit("UNKNOWN"));
    }

    private Connection open(String name) throws Exception {
        return DriverManager.getConnection("jdbc:h2:mem:" + name
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    private void createBinaryTable(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE binary_keys (id VARBINARY(32) PRIMARY KEY)");
        }
    }

    private void createTextTable(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE text_keys (id VARCHAR(64) PRIMARY KEY)");
        }
    }

    private void insertBytes(Connection connection, byte[] value) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO binary_keys (id) VALUES (?)")) {
            statement.setBytes(1, value);
            statement.executeUpdate();
        }
    }

    private void insertNumber(Connection connection, BigDecimal value) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO numeric_keys (id) VALUES (?)")) {
            statement.setBigDecimal(1, value);
            statement.executeUpdate();
        }
    }

    private void insertTimestamp(Connection connection, Timestamp value) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO timestamp_keys (id) VALUES (?)")) {
            statement.setTimestamp(1, value);
            statement.executeUpdate();
        }
    }

    private void insertText(Connection connection, String value) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO text_keys (id) VALUES (?)")) {
            statement.setString(1, value);
            statement.executeUpdate();
        }
    }

    private ValidationExecutor.ValidationContext context(Connection source, Connection target, String table, int shardSize) {
        return ValidationExecutor.ValidationContext.builder()
                .taskId(1L)
                .sourceConnection(source)
                .targetConnection(target)
                .srcDbType("MYSQL")
                .destDbType("MYSQL")
                .srcTable(table)
                .destTable(table)
                .primaryKeyColumns(Arrays.asList("id"))
                .shardSize(shardSize)
                .build();
    }
}
