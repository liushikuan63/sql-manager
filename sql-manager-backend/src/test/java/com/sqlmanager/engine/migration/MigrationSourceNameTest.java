package com.sqlmanager.engine.migration;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MigrationSourceNameTest {
    private final BatchReader reader = new BatchReader();

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "HIGHGO"})
    void countCursorAndShardsReadTheSelectedPhysicalNames(String dbType) throws Exception {
        try (Connection connection = openSource(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA src");
            statement.execute("CREATE TABLE src.items(id INT PRIMARY KEY, created_at TIMESTAMP)");
            statement.execute("INSERT INTO src.items VALUES(99, TIMESTAMP '2026-01-01 00:00:00')");
            statement.execute("CREATE SCHEMA \"SRC\"");
            statement.execute("CREATE TABLE \"SRC\".\"ITEMS\"(id UUID, \"ID\" INT PRIMARY KEY, "
                    + "created_at TIMESTAMP, \"CREATED_AT\" TIMESTAMP, \"LABEL\" VARCHAR(20))");
            statement.execute("INSERT INTO \"SRC\".\"ITEMS\" VALUES "
                    + "(NULL, 2, NULL, TIMESTAMP '2026-01-01 00:00:00', 'first'),"
                    + "(NULL, 5, NULL, TIMESTAMP '2026-01-02 00:00:00', 'second'),"
                    + "(NULL, 9, TIMESTAMP '2026-01-01 00:00:00', NULL, 'excluded')");
            MigrationContext context = MigrationContext.builder().srcDbType(dbType).srcSchema("SRC").srcTable("ITEMS")
                    .primaryKeyColumns(Collections.singletonList("ID"))
                    .sourceTableMeta(TableMeta.builder().columns(Arrays.asList(
                            ColumnMeta.builder().columnName("id").jdbcType(Types.OTHER).originalTypeName("uuid").build(),
                            ColumnMeta.builder().columnName("ID").jdbcType(Types.INTEGER).build())).build())
                    .columnMappings(Arrays.asList(column("LABEL"), column("ID")))
                    .timeField("CREATED_AT").timeStart("2026-01-01 00:00:00").timeEnd("2026-01-02 00:00:00")
                    .readBatchSize(1).build();

            assertEquals(2L, reader.countTotalRows(connection, context));
            assertArrayEquals(new long[]{2L, 5L}, reader.readPkMinMax(connection, context, "ID"));
            BatchReader.BatchResult first = reader.readBatch(connection, context, null);
            assertArrayEquals(new Object[]{"first", 2}, first.getRows().get(0));
            // A persisted cursor must use the type of ID, even when id precedes it in the metadata.
            BatchReader.BatchResult next = reader.readBatch(connection, context, first.getLastPkValue().toString());
            assertArrayEquals(new Object[]{"second", 5}, next.getRows().get(0));
            BatchReader.BatchResult shard = reader.readBatchShard(connection, context, null, 2L, 5L);
            assertArrayEquals(first.getRows().get(0), shard.getRows().get(0));
            BatchReader.BatchResult resumed = reader.readBatchShard(connection, context, shard.getLastPkValue(), 2L, 5L);
            assertArrayEquals(next.getRows().get(0), resumed.getRows().get(0));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "HIGHGO"})
    void escapedIdentifiersAndCompositeCursorKeepTheirPhysicalSpelling(String dbType) throws Exception {
        try (Connection connection = openSource(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE \"ORD\"\"ERS\"(\"TENANT\" INT, \"I\"\"D\" INT, PRIMARY KEY(\"TENANT\", \"I\"\"D\"))");
            statement.execute("INSERT INTO \"ORD\"\"ERS\" VALUES(2, 1), (1, 3), (1, 1)");
            MigrationContext context = MigrationContext.builder().srcDbType(dbType).srcTable("ORD\"ERS")
                    .primaryKeyColumns(Arrays.asList("TENANT", "I\"D"))
                    .columnMappings(Arrays.asList(column("TENANT"), column("I\"D"))).readBatchSize(1).build();

            BatchReader.BatchResult first = reader.readBatch(connection, context, null);
            assertArrayEquals(new Object[]{1, 1}, (Object[]) first.getLastPkValue());
            BatchReader.BatchResult next = reader.readBatch(connection, context, first.getLastPkValue());
            assertArrayEquals(new Object[]{1, 3}, (Object[]) next.getLastPkValue());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "HIGHGO"})
    void missingExactTableOrKeyCannotSilentlyUseItsLowercaseTwin(String dbType) throws Exception {
        try (Connection connection = openSource(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE items(id INT PRIMARY KEY)");
            MigrationContext context = MigrationContext.builder().srcDbType(dbType).srcTable("ITEMS")
                    .primaryKeyColumns(Collections.singletonList("ID"))
                    .columnMappings(Collections.singletonList(column("id"))).build();

            assertThrows(SQLException.class, () -> reader.countTotalRows(connection, context));
            assertThrows(SQLException.class, () -> reader.primaryKeyValueFromRow(new Object[]{7}, context, 0));
        }
    }

    private Connection openSource() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
    }

    private MigrationContext.ColumnMapping column(String name) {
        return MigrationContext.ColumnMapping.builder().srcColumnName(name).build();
    }
}
