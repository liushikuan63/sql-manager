package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchWriterCompatibilityTest {

    @Test
    void ignoreDuplicateKeepsNonDuplicateRowsOnMySqlFamilyTargets() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:writer;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE destination_records (id INT PRIMARY KEY, value_text VARCHAR(64))");
            }

            MigrationContext context = MigrationContext.builder()
                    .taskId(7L)
                    .destDbType("MYSQL")
                    .destTable("destination_records")
                    .ignoreDup(true)
                    .primaryKeyColumns(Arrays.asList("id"))
                    .columnMappings(Arrays.asList(
                            MigrationContext.ColumnMapping.builder().destColumnName("id").build(),
                            MigrationContext.ColumnMapping.builder().destColumnName("value_text").build()))
                    .build();

            new BatchWriter().writeBatch(connection, context, Arrays.asList(
                    new Object[] {1, "first"},
                    new Object[] {1, "duplicate"},
                    new Object[] {2, "second"}));
            connection.commit();

            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM destination_records")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void ignoreDuplicateDoesNotHideNonPrimaryUniqueConstraintConflicts() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:writer-unique;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE destination_records (id INT PRIMARY KEY, code VARCHAR(64) UNIQUE)");
            }

            MigrationContext context = MigrationContext.builder()
                    .taskId(8L)
                    .destDbType("MYSQL")
                    .destTable("destination_records")
                    .ignoreDup(true)
                    .primaryKeyColumns(Arrays.asList("id"))
                    .columnMappings(Arrays.asList(
                            MigrationContext.ColumnMapping.builder().destColumnName("id").build(),
                            MigrationContext.ColumnMapping.builder().destColumnName("code").build()))
                    .build();

            BatchWriter writer = new BatchWriter();
            writer.writeBatch(connection, context, Arrays.<Object[]>asList(new Object[] {1, "already-used"}));
            connection.commit();

            assertThrows(SQLException.class, () -> writer.writeBatch(connection, context,
                    Arrays.<Object[]>asList(new Object[] {2, "already-used"})));
            connection.rollback();
        }
    }

    @Test
    void postgresIgnoreDuplicateTargetsTheCompletePrimaryKeyOnly() throws Exception {
        MigrationContext context = MigrationContext.builder()
                .destDbType("POSTGRESQL")
                .destTable("destination_records")
                .ignoreDup(true)
                .primaryKeyColumns(Arrays.asList("tenant_id", "record_id"))
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().destColumnName("tenant_id").build(),
                        MigrationContext.ColumnMapping.builder().destColumnName("record_id").build(),
                        MigrationContext.ColumnMapping.builder().destColumnName("code").build()))
                .build();
        BatchWriter writer = new BatchWriter();

        Method resolve = BatchWriter.class.getDeclaredMethod("resolvePrimaryKeyBinding", MigrationContext.class);
        resolve.setAccessible(true);
        Object binding = resolve.invoke(writer, context);
        Method build = BatchWriter.class.getDeclaredMethod("buildInsertSQL", MigrationContext.class,
                resolve.getReturnType());
        build.setAccessible(true);

        String sql = (String) build.invoke(writer, context, binding);

        assertTrue(sql.contains("ON CONFLICT (\"tenant_id\", \"record_id\") DO NOTHING"));
    }

    @Test
    void sqlServerWithoutPrimaryKeyRejectsUnstableOffsetFallback() {
        MigrationContext context = MigrationContext.builder()
                .srcDbType("SQLSERVER")
                .srcTable("source_records")
                .readBatchSize(50)
                .columnMappings(Arrays.asList(
                        MigrationContext.ColumnMapping.builder().srcColumnName("id").build()))
                .build();
        assertThrows(SQLException.class, () -> new BatchReader().readBatch(null, context, 100L));
    }
}
