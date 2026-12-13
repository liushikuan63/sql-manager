package com.sqlmanager.engine.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RowCountValidatorTest {

    @ParameterizedTest
    @CsvSource({"0,0,1,0", "3,3,1,0", "3,1,2,2", "1,3,2,2"})
    void comparesActualCountsIncludingEmptyTables(int sourceRows, int targetRows, int expectedResult,
                                                 long expectedDifference) throws Exception {
        try (Connection source = tableWithRows(sourceRows); Connection target = tableWithRows(targetRows)) {
            ValidationExecutor.ValidationResult result = new RowCountValidator().validate(context(source, target));

            assertEquals(expectedResult, result.getResult());
            assertEquals(sourceRows, result.getSrcCount());
            assertEquals(targetRows, result.getDestCount());
            assertEquals(expectedDifference, result.getDiffCount());
        }
    }

    @Test
    void sourceQueryFailureCannotBecomeAnEmptyTableMatch() throws Exception {
        CountQuery source = new CountQuery(0);
        CountQuery target = new CountQuery(0);
        when(source.statement.executeQuery(anyString())).thenThrow(new SQLException("source count failed"));

        assertExecutionFailed(source, target);

        verify(source.statement).close();
    }

    @Test
    void targetTimeoutCannotBecomeAnEmptyTableMatch() throws Exception {
        CountQuery source = new CountQuery(0);
        CountQuery target = new CountQuery(0);
        when(target.statement.executeQuery(anyString())).thenThrow(new SQLTimeoutException("count timed out"));

        assertExecutionFailed(source, target);

        verify(source.resultSet).close();
        verify(source.statement).close();
        verify(target.statement).close();
    }

    @Test
    void missingSourceCountRowIsNotAnEmptyTable() throws Exception {
        CountQuery source = new CountQuery(0);
        when(source.resultSet.next()).thenReturn(false);

        assertExecutionFailed(source, new CountQuery(0));
    }

    @Test
    void missingTargetCountRowIsNotAnEmptyTable() throws Exception {
        CountQuery target = new CountQuery(0);
        when(target.resultSet.next()).thenReturn(false);

        assertExecutionFailed(new CountQuery(0), target);
    }

    @Test
    void nullCountIsUnknownRatherThanZero() throws Exception {
        CountQuery source = new CountQuery(0);
        when(source.resultSet.wasNull()).thenReturn(true);

        assertExecutionFailed(source, new CountQuery(0));
    }

    @Test
    void negativeCountIsInvalidRatherThanAMatch() throws Exception {
        assertExecutionFailed(new CountQuery(-1), new CountQuery(-1));
    }

    @Test
    void countConversionFailureCannotBecomeAnEmptyTableMatch() throws Exception {
        CountQuery source = new CountQuery(0);
        when(source.resultSet.getLong(1)).thenThrow(new SQLException("numeric conversion failed"));

        assertExecutionFailed(source, new CountQuery(0));
    }

    private void assertExecutionFailed(CountQuery source, CountQuery target) {
        ValidationExecutor.ValidationResult result = new RowCountValidator()
                .validate(context(source.connection, target.connection));

        assertEquals(3, result.getResult(), "A query failure must remain indeterminate, never match or mismatch");
        assertEquals(1, result.getCheckType());
    }

    private Connection tableWithRows(int rows) throws Exception {
        Connection connection = DriverManager.getConnection("jdbc:h2:mem:row-count-" + UUID.randomUUID());
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE records (id INTEGER PRIMARY KEY)");
            for (int i = 0; i < rows; i++) {
                statement.executeUpdate("INSERT INTO records VALUES (" + i + ")");
            }
        }
        return connection;
    }

    private ValidationExecutor.ValidationContext context(Connection source, Connection target) {
        return ValidationExecutor.ValidationContext.builder()
                .taskId(71L).sourceConnection(source).targetConnection(target)
                .srcDbType("MYSQL").destDbType("MYSQL").srcTable("records").destTable("records")
                .build();
    }

    private static final class CountQuery {
        private final Connection connection = mock(Connection.class);
        private final Statement statement = mock(Statement.class);
        private final ResultSet resultSet = mock(ResultSet.class);

        private CountQuery(long count) throws Exception {
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true, false);
            when(resultSet.getLong(1)).thenReturn(count);
        }
    }
}
