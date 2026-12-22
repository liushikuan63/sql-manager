package com.sqlmanager.service.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.PostgreSQLMetadataExtractor;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationTask;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ValidationRepairSnapshotTest {
    @Test
    void previewUsesOnlyTheSelectedSchemaAndTableEvenWithGeneratedNeighbours() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA dst_1");
            sql.execute("CREATE SCHEMA dsta1");
            sql.execute("CREATE TABLE public.orders (id INTEGER PRIMARY KEY, qty INTEGER)");
            sql.execute("CREATE TABLE dst_1.order_1 (id INTEGER PRIMARY KEY, qty INTEGER)");
            sql.execute("CREATE TABLE dst_1.ordera1 (id INTEGER PRIMARY KEY, qty INTEGER GENERATED ALWAYS AS (id + 1))");
            sql.execute("CREATE TABLE dsta1.order_1 (id INTEGER PRIMARY KEY, qty INTEGER GENERATED ALWAYS AS (id + 2))");
            sql.execute("INSERT INTO public.orders VALUES (1, 97)");
            sql.execute("INSERT INTO dst_1.order_1 VALUES (1, 42)");
            sql.execute("INSERT INTO dst_1.ordera1 (id) VALUES (1)");
            DataSource pg = new DataSource();
            pg.setDbType("POSTGRESQL");
            MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
            when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
            ValidationRepairSnapshot snapshot = new ValidationRepairSnapshot(metadata, new ObjectMapper());
            MigrationTask task = new MigrationTask();
            task.setSrcSchema("public"); task.setSrcTable("orders");
            task.setDestSchema("dst_1"); task.setDestTable("order_1");
            ValidationRepairManifest preview = snapshot.inspect(db, db, task, pg, pg);
            assertEquals(1, preview.getChanges().size());
            assertEquals("UPDATE", preview.getChanges().get(0).getOperation());
            assertEquals("42", preview.getChanges().get(0).getBefore().get(1).getValue());
            assertEquals("97", preview.getChanges().get(0).getAfter().get(1).getValue());

            task.setDestTable("ordera1");
            ValidationRepairException rejected = assertThrows(ValidationRepairException.class,
                    () -> snapshot.inspect(db, db, task, pg, pg));
            assertEquals("validation.repairFlow.unsupported", rejected.getMessageKey());
        }
    }

    @Test
    void previewAndRepairUseTheMetadataNameWithoutCaseFolding() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, qty INTEGER)");
            sql.execute("CREATE TABLE \"ORDER_1\" (id INTEGER PRIMARY KEY, qty INTEGER)");
            sql.execute("CREATE TABLE order_1 (id INTEGER PRIMARY KEY, qty INTEGER)");
            sql.execute("INSERT INTO orders VALUES (1, 97)");
            sql.execute("INSERT INTO \"ORDER_1\" VALUES (1, 42)");
            sql.execute("INSERT INTO order_1 VALUES (1, 99)");
            DataSource pg = new DataSource();
            pg.setDbType("POSTGRESQL");
            MetadataExtractorFactory metadata = mock(MetadataExtractorFactory.class);
            when(metadata.getExtractor("POSTGRESQL")).thenReturn(new PostgreSQLMetadataExtractor());
            ValidationRepairSnapshot snapshot = new ValidationRepairSnapshot(metadata, new ObjectMapper());
            MigrationTask task = new MigrationTask();
            task.setSrcTable("orders"); task.setDestTable("ORDER_1");
            ValidationRepairManifest preview = snapshot.inspect(db, db, task, pg, pg);
            assertEquals("42", preview.getChanges().get(0).getBefore().get(1).getValue());
            snapshot.apply(db, pg, task, preview);
            assertEquals(0, snapshot.inspect(db, db, task, pg, pg).getChanges().size());
            task.setDestTable("order_1");
            assertEquals("99", snapshot.inspect(db, db, task, pg, pg).getChanges().get(0).getBefore().get(1).getValue());
        }
    }

    @Test
    void columnExtractorDoesNotMergeLiteralPercentWithOtherTables() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE \"rate%1\" (id INTEGER PRIMARY KEY, actual INTEGER)");
            sql.execute("CREATE TABLE rates1 (id INTEGER PRIMARY KEY, neighbour INTEGER)");
            PostgreSQLMetadataExtractor extractor = new PostgreSQLMetadataExtractor();
            assertEquals(2, extractor.extractColumns(db, "public", "rate%1").size());
            assertEquals("actual", extractor.extractFullTable(db, "public", "rate%1").getColumns().get(1).getColumnName());
        }
    }
}
