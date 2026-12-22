package com.sqlmanager.engine.validation;

import com.sqlmanager.engine.validation.ValidationExecutor.ValidationContext;
import com.sqlmanager.engine.validation.ValidationExecutor.ValidationResult;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SamplingValidatorBatchTest {

    @Test
    void thousandRowsRequireFiveTargetQueriesBesidesCount() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            for (Connection connection : Arrays.asList(source, target)) {
                execute(connection, "CREATE TABLE items (id INT PRIMARY KEY, note VARCHAR(64), payload VARBINARY(8))",
                        "INSERT INTO items SELECT x, CASE WHEN MOD(x,3)=0 THEN NULL ELSE 'ok' END, X'01ff'"
                                + " FROM SYSTEM_RANGE(1,1000) AS r(x)");
            }
            execute(target, "UPDATE items SET note='different' WHERE id=1000");
            long start = System.nanoTime();
            ValidationResult result = new SamplingValidator().validate(context(source, target, 1000));
            long elapsed = System.nanoTime() - start;
            assertEquals(2, result.getResult());
            assertEquals(1000, result.getSampledRows());
            assertEquals(1000, result.getSrcCount());
            assertEquals(1000, result.getDestCount());
            assertEquals(1, result.getDiffCount());
            assertEquals("PK=1000, 列=note, 源值=ok, 目标值=different", result.getDiffDetail());
            assertEquals(1, result.getDetails().size());
            assertEquals("1000", result.getDetails().get(0).get("pkValue"));
            assertFalse(result.isDetailsTruncated());
            int lookups = targetLookups(target);
            System.out.printf("SamplingValidator rows=1000 lookups=%d elapsedNs=%d%n", lookups, elapsed);
            assertEquals(5, lookups);
        }
    }

    @Test
    void scopedPrefixAndDetailsStayInSourceOrderAcrossPartialBatch() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            execute(source, "CREATE TABLE items (id INT PRIMARY KEY, note VARCHAR(64), payload VARBINARY(8))",
                    "INSERT INTO items SELECT x, NULL, X'01ff' FROM SYSTEM_RANGE(0,205) AS r(x)");
            execute(target, "CREATE TABLE items (payload VARBINARY(8), id DECIMAL(12,2) PRIMARY KEY, note VARCHAR(64))",
                    "INSERT INTO items SELECT X'01ff', x, NULL FROM SYSTEM_RANGE(1,205) AS r(x) WHERE x NOT IN (1,201,205)",
                    "UPDATE items SET note='changed', payload=X'00' WHERE id=200",
                    "UPDATE items SET note='outside' WHERE id=202");
            ValidationContext context = context(source, target, 201);
            context.setSourcePredicate("id > 0");
            ValidationResult result = new SamplingValidator().validate(context);
            assertEquals(2, result.getResult());
            assertEquals(201, result.getSampledRows());
            assertEquals(205, result.getSrcCount());
            assertEquals(202, result.getDestCount());
            assertEquals(4, result.getDiffCount());
            List<Map<String, Object>> details = result.getDetails();
            assertEquals(Arrays.asList("MISSING_TARGET_ROW", "FIELD_MISMATCH", "FIELD_MISMATCH", "MISSING_TARGET_ROW", "ROW_COUNT_MISMATCH"),
                    details.stream().map(d -> d.get("diffType")).collect(Collectors.toList()));
            assertEquals(Arrays.asList("1", "200", "200", "201", null),
                    details.stream().map(d -> d.get("pkValue")).collect(Collectors.toList()));
            assertEquals("note", details.get(1).get("column"));
            assertNull(details.get(1).get("srcValue"));
            assertEquals("changed", details.get(1).get("destValue"));
            assertEquals("payload", details.get(2).get("column"));
            assertEquals("0x01ff", details.get(2).get("srcValue"));
            assertEquals("0x00", details.get(2).get("destValue"));
            assertEquals(2, targetLookups(target));
        }
    }

    @Test
    void targetCollationCanMatchMultipleDistinctSourceKeysToTheSameRow() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            execute(source, "CREATE TABLE items (id VARCHAR(32) PRIMARY KEY, note VARCHAR(16))",
                    "INSERT INTO items VALUES ('A','upper'),('a','lower'),('O''Reilly','author')");
            execute(target, "CREATE TABLE items (id VARCHAR_IGNORECASE(32) PRIMARY KEY, note VARCHAR(16))",
                    "INSERT INTO items VALUES ('a','lower'),('O''Reilly','author'),('unused',NULL)");
            ValidationResult result = new SamplingValidator().validate(context(source, target, 3));
            assertEquals(2, result.getResult());
            assertEquals(2, result.getDiffCount());
            assertEquals("PK=A, 列=id, 源值=A, 目标值=a\nPK=A, 列=note, 源值=upper, 目标值=lower", result.getDiffDetail());
            assertEquals(1, targetLookups(target));
        }
    }

    @Test
    void binaryKeysAreMatchedByValueAndDisplayedAsHex() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            execute(source, "CREATE TABLE items (id VARBINARY(8) PRIMARY KEY, note INT)",
                    "INSERT INTO items VALUES (X'00ff',1),(X'01',NULL),(X'02',2)");
            execute(target, "CREATE TABLE items (id VARBINARY(8) PRIMARY KEY, note INT)",
                    "INSERT INTO items VALUES (X'02',2),(X'00ff',NULL)");
            ValidationResult result = new SamplingValidator().validate(context(source, target, 10));
            assertEquals(2, result.getResult());
            assertEquals(2, result.getDiffCount());
            assertEquals("0x00ff", result.getDetails().get(0).get("pkValue"));
            assertNull(result.getDetails().get(0).get("destValue"));
            assertEquals("0x01", result.getDetails().get(1).get("pkValue"));
            assertEquals("MISSING_TARGET_ROW", result.getDetails().get(1).get("diffType"));
            assertEquals(1, targetLookups(target));
        }
    }

    @Test
    void truncationDoesNotStopCountingAndEmptySourceSkipsLookup() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            execute(source, "CREATE TABLE items (id INT PRIMARY KEY)", "INSERT INTO items SELECT x FROM SYSTEM_RANGE(1,401) AS r(x)");
            execute(target, "CREATE TABLE items (id INT PRIMARY KEY)");
            ValidationContext context = context(source, target, 401);
            ValidationResult result = new SamplingValidator().validate(context);
            assertEquals(2, result.getResult());
            assertEquals(401, result.getDiffCount());
            assertEquals(100, result.getDetails().size());
            assertEquals("100", result.getDetails().get(99).get("pkValue"));
            assertEquals(100, result.getDiffDetail().split("\n").length);
            assertTrue(result.isDetailsTruncated());
            context.setSourcePredicate("id < 0");
            result = new SamplingValidator().validate(context);
            assertEquals(1, result.getResult());
            assertEquals(0, result.getSampledRows());
            assertEquals(0, result.getDiffCount());
            assertTrue(result.getDetails().isEmpty());
            assertFalse(result.isDetailsTruncated());
            assertEquals(3, targetLookups(target));
        }
    }

    @Test
    void integerJoinBindsAtMostTwoHundredKeysEvenBeyondDialectLimit() throws Exception {
        // Direct executor calls exercise budgets above the service's 1000-row request cap.
        assertBatchSizes("ORACLE", "Oracle", 1003);
        assertBatchSizes("DAMENG", "Oracle", 1003);
        assertBatchSizes("SQLSERVER", "MSSQLServer", 2003);
        assertBatchSizes("POSTGRESQL", "PostgreSQL", 403);
        assertBatchSizes("HIGHGO", "PostgreSQL", 403);
        assertBatchSizes("MYSQL", "MySQL", 403);
    }

    private void assertBatchSizes(String dialect, String mode, int size) throws Exception {
        try (Connection source = open(); Connection target = open(mode)) {
            // Keep a real column named like the final ordinal; it must not disappear from comparison.
            execute(source, "CREATE TABLE items (id DECIMAL(20,0) PRIMARY KEY, sample_pos INT)",
                    "INSERT INTO items SELECT 9007199254740992+x, x FROM SYSTEM_RANGE(1," + size + ") AS r(x)");
            execute(target, "CREATE TABLE items (id BIGINT PRIMARY KEY, sample_pos INT)",
                    "INSERT INTO items SELECT 9007199254740992+x, CASE WHEN x=" + size + " THEN -1 ELSE x END"
                            + " FROM SYSTEM_RANGE(1," + size + ") AS r(x)");
            ValidationContext context = context(source, target, size);
            context.setDestDbType(dialect);
            ValidationResult result = new SamplingValidator().validate(context);
            assertEquals(2, result.getResult(), dialect);
            assertEquals(size, result.getSampledRows(), dialect);
            assertEquals(1, result.getDiffCount(), dialect);
            assertEquals(String.valueOf(9007199254740992L + size), result.getDetails().get(0).get("pkValue"), dialect);
            assertEquals("sample_pos", result.getDetails().get(0).get("column"), dialect);
            List<String> queries = lookupStatements(target);
            assertEquals(size / 200 + 1, queries.size(), dialect);
            List<Long> counts = new ArrayList<>();
            for (String query : queries) {
                assertTrue(query.contains(" JOIN "), dialect);
                long parameters = query.chars().filter(c -> c == '?').count();
                assertTrue(parameters <= PrimaryKeyHashValidator.inParameterLimit(dialect), dialect);
                counts.add(parameters);
            }
            assertEquals(size / 200, Collections.frequency(counts, 200L), dialect);
            assertEquals(1, Collections.frequency(counts, 3L), dialect);
        }
    }

    @Test
    void decimalKeysAreNotRoundedAndCountOnlyMismatchRetainsOriginalMeaning() throws Exception {
        try (Connection source = open(); Connection target = open()) {
            execute(source, "CREATE TABLE items (id DECIMAL(14,4) PRIMARY KEY)",
                    "INSERT INTO items VALUES (1.0001),(1.0002)");
            execute(target, "CREATE TABLE items (id DECIMAL(16,6) PRIMARY KEY)",
                    "INSERT INTO items VALUES (1.0002),(1.0001),(1.0003),(1.0004)");
            ValidationResult result = new SamplingValidator().validate(context(source, target, 0));
            assertEquals(2, result.getResult());
            assertEquals(2, result.getSampledRows());
            assertEquals(2, result.getDiffCount());
            assertNull(result.getDiffDetail());
            assertEquals(1, result.getDetails().size());
            assertEquals("ROW_COUNT_MISMATCH", result.getDetails().get(0).get("diffType"));
            assertEquals(1, targetLookups(target));
        }
    }

    @Test
    void cancellationDuringFirstBatchClosesCursorsAndStatementsWithoutClosingBorrowedConnections() throws Exception {
        ValidationControl control = new ValidationControl(60000, 30);
        Connection source = mock(Connection.class);
        Connection target = mock(Connection.class);
        Statement sourceCount = countStatement();
        Statement targetCount = countStatement();
        Statement sample = mock(Statement.class);
        PreparedStatement lookup = mock(PreparedStatement.class);
        ResultSet srcRows = mock(ResultSet.class);
        ResultSet dstRows = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(source.createStatement()).thenReturn(sourceCount, sample);
        when(target.createStatement()).thenReturn(targetCount);
        when(sample.executeQuery(anyString())).thenReturn(srcRows);
        when(srcRows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnName(1)).thenReturn("id");
        when(srcRows.next()).thenReturn(true);
        when(srcRows.getObject("id")).thenReturn(1);
        when(srcRows.getObject(1)).thenReturn(1);
        when(target.prepareStatement(anyString())).thenReturn(lookup);
        when(lookup.executeQuery()).thenReturn(dstRows);
        when(dstRows.getMetaData()).thenReturn(metadata);
        when(dstRows.next()).thenAnswer(invocation -> {
            control.requestCancel("validation.cancelled");
            control.cancelStatements();
            return true;
        });
        ValidationContext context = context(control.wrap(source, Runnable::run), control.wrap(target, Runnable::run), 401);
        ValidationResult result = new SamplingValidator().validate(context);
        assertEquals(3, result.getResult());
        assertEquals("validation.executionFailed", result.getErrorKey());
        assertEquals("validation.cancelled", control.cancellationKey());
        assertNull(result.getSampledRows());
        verify(srcRows, times(200)).next();
        verify(target).prepareStatement(anyString());
        verify(lookup).setQueryTimeout(30);
        verify(lookup).executeQuery();
        verify(lookup).cancel();
        verify(sample).cancel();
        verify(dstRows).close();
        verify(srcRows).close();
        verify(lookup).close();
        verify(sample).close();
        verify(sourceCount).close();
        verify(targetCount).close();
        verify(source, never()).close();
        verify(target, never()).close();
    }

    private static Statement countStatement() throws Exception {
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(count);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(401L);
        return statement;
    }

    private static Connection open() throws Exception {
        return open("MySQL");
    }

    private static Connection open(String mode) throws Exception {
        return DriverManager.getConnection("jdbc:h2:mem:;MODE=" + mode + ";DATABASE_TO_LOWER=TRUE;QUERY_STATISTICS=TRUE");
    }

    private static void execute(Connection connection, String... statements) throws Exception {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) statement.execute(sql);
        }
    }

    // Read completed statements from the database itself, not prepareStatement calls or a planned count.
    private static int targetLookups(Connection target) throws Exception {
        return lookupStatements(target).size();
    }

    private static List<String> lookupStatements(Connection target) throws Exception {
        List<String> executed = new ArrayList<>();
        try (Statement statement = target.createStatement();
             ResultSet rows = statement.executeQuery("SELECT sql_statement, execution_count FROM information_schema.query_statistics")) {
            while (rows.next()) {
                String sql = rows.getString(1);
                if (sql.startsWith("SELECT ") && !sql.startsWith("SELECT COUNT(*)") && sql.contains("items")) {
                    executed.addAll(Collections.nCopies(rows.getInt(2), sql));
                }
            }
        }
        return executed;
    }

    private static ValidationContext context(Connection source, Connection target, int sampleSize) {
        return ValidationContext.builder().taskId(1L).sourceConnection(source).targetConnection(target)
                .srcDbType("MYSQL").destDbType("MYSQL").srcTable("items").destTable("items")
                .primaryKeyColumns(Collections.singletonList("id")).sampleSize(sampleSize).build();
    }
}
