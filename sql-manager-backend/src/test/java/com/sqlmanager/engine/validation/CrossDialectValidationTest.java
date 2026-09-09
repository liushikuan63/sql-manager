package com.sqlmanager.engine.validation;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CrossDialectValidationTest {

    @Test
    void samplingUsesBoundPrimaryKeyValuesAndComparesBinaryColumns() throws Exception {
        try (Connection source = open("sampling-source"); Connection target = open("sampling-target")) {
            createSampleTable(source);
            createSampleTable(target);
            insert(source, "O'Reilly", "source", new byte[] {1, 2, 3});
            insert(target, "O'Reilly", "source", new byte[] {1, 2, 3});

            ValidationExecutor.ValidationResult result = new SamplingValidator().validate(context(source, target, 10, 2));

            assertEquals(1, result.getResult());
            assertEquals(0, result.getDiffCount());
        }
    }

    @Test
    void samplingDoesNotHideMeaningfulLeadingOrTrailingStringWhitespace() throws Exception {
        try (Connection source = open("sampling-whitespace-source"); Connection target = open("sampling-whitespace-target")) {
            createSampleTable(source);
            createSampleTable(target);
            insert(source, "row-1", " leading", new byte[] {1});
            insert(target, "row-1", "leading", new byte[] {1});
            insert(source, "row-2", "trailing ", new byte[] {2});
            insert(target, "row-2", "trailing", new byte[] {2});

            ValidationExecutor.ValidationResult result = new SamplingValidator().validate(context(source, target, 10, 2));

            assertEquals(2, result.getResult());
            assertEquals(2, result.getDiffCount());
        }
    }

    @Test
    void primaryKeyHashUsesSourceShardsWithoutLimitOffsetSyntax() throws Exception {
        try (Connection source = open("hash-source"); Connection target = open("hash-target")) {
            createSampleTable(source);
            createSampleTable(target);
            insert(source, "2", "two", new byte[] {2});
            insert(source, "10", "ten", new byte[] {10});
            insert(source, "30", "thirty", new byte[] {30});
            insert(target, "2", "two", new byte[] {2});
            insert(target, "10", "ten", new byte[] {10});
            insert(target, "30", "thirty", new byte[] {30});

            ValidationExecutor.ValidationResult matching = new PrimaryKeyHashValidator()
                    .validate(context(source, target, 10, 2));
            assertEquals(1, matching.getResult());

            try (Statement statement = target.createStatement()) {
                statement.executeUpdate("DELETE FROM sample_records WHERE id = '30'");
            }
            ValidationExecutor.ValidationResult mismatch = new PrimaryKeyHashValidator()
                    .validate(context(source, target, 10, 2));
            assertEquals(2, mismatch.getResult());
            // 哈希校验按源端主键分片报告差异；这里只缺失最后一个单行分片。
            assertEquals(1, mismatch.getDiffCount());
        }
    }

    private Connection open(String name) throws Exception {
        return DriverManager.getConnection("jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    private void createSampleTable(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE sample_records (id VARCHAR(64) PRIMARY KEY, note VARCHAR(64), payload VARBINARY(64))");
        }
    }

    private void insert(Connection connection, String id, String note, byte[] payload) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO sample_records (id, note, payload) VALUES (?, ?, ?)")) {
            statement.setString(1, id);
            statement.setString(2, note);
            statement.setBytes(3, payload);
            statement.executeUpdate();
        }
    }

    private ValidationExecutor.ValidationContext context(Connection source, Connection target, int sampleSize, int shardSize) {
        return ValidationExecutor.ValidationContext.builder()
                .taskId(1L)
                .sourceConnection(source)
                .targetConnection(target)
                .srcDbType("MYSQL")
                .destDbType("MYSQL")
                .srcTable("sample_records")
                .destTable("sample_records")
                .primaryKeyColumns(Arrays.asList("id"))
                .sampleSize(sampleSize)
                .shardSize(shardSize)
                .build();
    }
}
