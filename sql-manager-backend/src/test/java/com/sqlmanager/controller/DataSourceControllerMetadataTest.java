package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.exception.BusinessException;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DataSourceControllerMetadataTest {

    @Test
    void listsMySqlCatalogsAsSelectableNamespaces() throws Exception {
        Fixture f = new Fixture("MYSQL");
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("TABLE_CAT")).thenReturn("database_a", "database_b");
        when(f.metadata.getCatalogs()).thenReturn(rows);

        Result<List<String>> response = f.controller.getSchemas(1L);

        assertEquals(0, response.getCode());
        assertEquals(Arrays.asList("database_a", "database_b"), response.getData());
        verify(f.metadata, never()).getSchemas();
        verify(rows).close();
        verify(f.connection).close();
    }

    @Test
    void keepsPostgresSchemaMetadataUnchanged() throws Exception {
        Fixture f = new Fixture("POSTGRESQL");
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("TABLE_SCHEM")).thenReturn("public");
        when(f.metadata.getSchemas()).thenReturn(rows);

        Result<List<String>> response = f.controller.getSchemas(1L);

        assertEquals(0, response.getCode());
        assertEquals(Collections.singletonList("public"), response.getData());
        verify(f.metadata, never()).getCatalogs();
    }

    @Test
    void isolatesSameNamedMySqlTablesBySelectedCatalog() throws Exception {
        Fixture f = new Fixture("MYSQL");
        ResultSet a = table("TABLE_CAT", "database_a");
        ResultSet b = table("TABLE_CAT", "database_b");
        when(f.metadata.getTables("database_a", null, "%", new String[]{"TABLE"})).thenReturn(a);
        when(f.metadata.getTables("database_b", null, "%", new String[]{"TABLE"})).thenReturn(b);

        Result<List<Map<String, Object>>> response = f.controller.getTables(1L,
                " database_a, database_b ,database_a ");

        assertEquals(0, response.getCode());
        assertEquals(2, response.getData().size());
        assertEquals("database_a", response.getData().get(0).get("schema"));
        assertEquals("database_b", response.getData().get(1).get("schema"));
        assertEquals("orders", response.getData().get(0).get("tableName"));
        assertEquals("orders", response.getData().get(1).get("tableName"));
        verify(f.metadata).getTables("database_a", null, "%", new String[]{"TABLE"});
        verify(f.metadata).getTables("database_b", null, "%", new String[]{"TABLE"});
        verify(a).close();
        verify(b).close();
    }

    @Test
    void retainsMySqlCatalogIdentityWhenNoNamespaceIsSelected() throws Exception {
        Fixture f = new Fixture("MYSQL");
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString("TABLE_CAT")).thenReturn("information_schema", "database_a");
        when(rows.getString("TABLE_NAME")).thenReturn("orders");
        when(f.metadata.getTables(null, null, "%", new String[]{"TABLE"})).thenReturn(rows);

        Result<List<Map<String, Object>>> response = f.controller.getTables(1L, null);

        assertEquals(0, response.getCode());
        assertEquals(1, response.getData().size());
        assertEquals("database_a", response.getData().get(0).get("schema"));
        verify(rows).close();
    }

    @Test
    void keepsPostgresTableFilteringInTheSchemaArgument() throws Exception {
        Fixture f = new Fixture("POSTGRESQL");
        ResultSet rows = table("TABLE_SCHEM", "public");
        when(f.metadata.getTables(null, "public", "%", new String[]{"TABLE"})).thenReturn(rows);

        Result<List<Map<String, Object>>> response = f.controller.getTables(1L, "public");

        assertEquals(0, response.getCode());
        assertEquals("public", response.getData().get(0).get("schema"));
        verify(f.metadata).getTables(null, "public", "%", new String[]{"TABLE"});
    }

    @Test
    void doesNotConvertCatalogFailuresIntoEmptySuccess() throws Exception {
        Fixture f = new Fixture("MYSQL");
        when(f.metadata.getCatalogs()).thenThrow(new SQLException("metadata unavailable"));

        Result<List<String>> response = f.controller.getSchemas(1L);

        assertEquals(500, response.getCode());
        verify(f.metadata, never()).getSchemas();
        verify(f.connection).close();
    }

    @Test
    void rejectsUnknownSourceWithoutOpeningAConnection() throws Exception {
        Fixture f = new Fixture("MYSQL");
        when(f.sources.selectById(1L)).thenReturn(null);

        assertEquals(404, f.controller.getSchemas(1L).getCode());
        assertEquals(404, f.controller.getTables(1L, null).getCode());
        assertEquals(404, f.controller.getColumns(1L, "database_a", "orders").getCode());
        verify(f.connections, never()).getConnection(any());
        verifyNoInteractions(f.extractors);
    }

    @Test
    void readsMySqlColumnAttributesFromTheSelectedCatalog() throws Exception {
        ColumnFixture f = new ColumnFixture("MYSQL");
        Map<String, Object> id = f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls);
        id.put("IS_AUTOINCREMENT", "YES");
        Map<String, Object> amount = f.column("金额", Types.DECIMAL, DatabaseMetaData.columnNullable);
        amount.put("COLUMN_SIZE", 18);
        amount.put("DECIMAL_DIGITS", 4);
        f.setColumns(Arrays.asList(id, amount));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(0, response.getCode());
        assertEquals(2, response.getData().size());
        Map<String, Object> idResult = response.getData().get(0);
        assertEquals("id", idResult.get("columnName"));
        assertEquals(Types.BIGINT, idResult.get("dataType"));
        assertTrue(idResult.get("dataType") instanceof Integer);
        assertEquals(true, idResult.get("primaryKey"));
        assertEquals(false, idResult.get("nullable"));
        assertEquals(true, idResult.get("autoIncrement"));
        Map<String, Object> amountResult = response.getData().get(1);
        assertEquals("金额", amountResult.get("columnName"));
        assertEquals(Types.DECIMAL, amountResult.get("dataType"));
        assertEquals("DECIMAL", amountResult.get("typeName"));
        assertEquals(18, amountResult.get("columnSize"));
        assertEquals(18, amountResult.get("precision"));
        assertEquals(4, amountResult.get("scale"));
        assertEquals(4, amountResult.get("decimalDigits"));
        assertEquals(false, amountResult.get("primaryKey"));
        assertEquals(true, amountResult.get("nullable"));
        assertEquals(false, amountResult.get("autoIncrement"));
        verify(f.metadata).getTables("database_a", null, "orders", new String[]{"TABLE"});
        verify(f.metadata).getPrimaryKeys("database_a", null, "orders");
        verify(f.metadata).getColumns("database_a", null, "orders", "%");
        f.verifyClosed();
        verifyNoInteractions(f.extractors);
    }

    @Test
    void preservesTemporalDecimalDigitsWithoutReportingDecimalScale() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        Map<String, Object> timestamp = f.column("event_time", Types.TIMESTAMP, DatabaseMetaData.columnNullable);
        timestamp.put("COLUMN_SIZE", 29);
        timestamp.put("DECIMAL_DIGITS", 6);
        f.setColumns(Arrays.asList(f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls), timestamp));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(0, response.getCode());
        Map<String, Object> result = response.getData().get(1);
        assertEquals(6, result.get("decimalDigits"));
        assertNull(result.get("precision"));
        assertNull(result.get("scale"));
        f.verifyClosed();
    }

    @Test
    void keepsPostgresColumnsInTheExactCatalogAndSchema() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");

        assertEquals(0, f.readColumns().getCode());

        verify(f.connection).getCatalog();
        verify(f.metadata).getTables("catalog_a", "reporting", "orders", new String[]{"TABLE"});
        verify(f.metadata).getPrimaryKeys("catalog_a", "reporting", "orders");
        verify(f.metadata).getColumns("catalog_a", "reporting", "orders", "%");
        f.verifyClosed();
    }

    @Test
    void acceptsPostgresNullCatalogAcrossTablesColumnsAndPrimaryKeys() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        Map<String, Object> table = f.tableRow("TABLE");
        Map<String, Object> key = f.key("id");
        Map<String, Object> column = f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls);
        for (Map<String, Object> row : Arrays.asList(table, key, column)) {
            row.put("TABLE_CAT", null);
        }
        f.setTables(Collections.singletonList(table));
        f.setPrimaryKeys(Collections.singletonList(key));
        f.setColumns(Collections.singletonList(column));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(0, response.getCode());
        assertEquals(1, response.getData().size());
        assertEquals("id", response.getData().get(0).get("columnName"));
        assertEquals(true, response.getData().get(0).get("primaryKey"));
        verify(f.metadata).getTables("catalog_a", "reporting", "orders", new String[]{"TABLE"});
        verify(f.metadata).getPrimaryKeys("catalog_a", "reporting", "orders");
        verify(f.metadata).getColumns("catalog_a", "reporting", "orders", "%");
        f.verifyClosed();
    }

    @Test
    void keepsMysqlCatalogMandatoryAcrossMetadataResults() throws Exception {
        for (String stage : Arrays.asList("table", "key", "column")) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            Map<String, Object> row = f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls);
            row.put("TABLE_CAT", null);
            row.put("TABLE_TYPE", "TABLE");
            if ("table".equals(stage)) {
                f.setTables(Collections.singletonList(row));
            } else if ("key".equals(stage)) {
                f.setPrimaryKeys(Collections.singletonList(row));
            } else {
                f.setColumns(Collections.singletonList(row));
            }

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals("table".equals(stage) ? 404 : "column".equals(stage) ? 500 : 0,
                    response.getCode(), stage);
            if ("key".equals(stage)) {
                assertEquals(false, response.getData().get(0).get("primaryKey"));
            }
            verify(f.tableRows).close();
            verify(f.connection).close();
        }
    }

    @Test
    void excludesPostgresSchemaAndTableNeighborsWhenCatalogIsNull() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        Map<String, Object> table = f.tableRow("TABLE");
        Map<String, Object> key = f.key("id");
        Map<String, Object> column = f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls);
        Map<String, Object> otherSchema = f.column("leaked_schema", Types.BIGINT, 0);
        otherSchema.put("TABLE_SCHEM", "other_schema");
        Map<String, Object> otherTable = f.column("leaked_table", Types.BIGINT, 0);
        otherTable.put("TABLE_NAME", "other_table");
        for (Map<String, Object> row : Arrays.asList(table, key, column, otherSchema, otherTable)) {
            row.put("TABLE_CAT", null);
        }
        otherSchema.put("TABLE_TYPE", "TABLE");
        otherTable.put("TABLE_TYPE", "TABLE");
        f.setTables(Arrays.asList(otherSchema, otherTable, table));
        f.setPrimaryKeys(Arrays.asList(otherSchema, otherTable, key));
        f.setColumns(Arrays.asList(otherSchema, otherTable, column));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(0, response.getCode());
        assertEquals(1, response.getData().size());
        assertEquals("id", response.getData().get(0).get("columnName"));
        assertEquals(true, response.getData().get(0).get("primaryKey"));
        f.verifyClosed();
    }

    @Test
    void preservesSpacesUnicodeQuotesAndEscapesOnlyMetadataPatterns() throws Exception {
        String schema = " 数据库\\_%'\" ";
        String table = " 订单\\_%'\",备份 ";
        for (String dbType : Arrays.asList("MYSQL", "POSTGRESQL")) {
            ColumnFixture f = new ColumnFixture(dbType, schema, table);

            assertEquals(0, f.readColumns().getCode());

            verify(f.metadata).getTables(f.catalog, f.schemaPattern, pattern(table), new String[]{"TABLE"});
            verify(f.metadata).getColumns(f.catalog, f.schemaPattern, pattern(table), "%");
            verify(f.metadata).getPrimaryKeys(f.catalog, f.literalSchema, table);
            f.verifyClosed();
        }
    }

    @Test
    void isolatesPercentUnderscoreAndSameNamedTableNeighborsInEveryMetadataResult() throws Exception {
        for (String dbType : Arrays.asList("MYSQL", "POSTGRESQL")) {
            ColumnFixture f = new ColumnFixture(dbType, "database_50%", "orders_50%");
            Map<String, Object> otherCatalog = f.column("leaked_catalog", Types.VARCHAR, 1);
            otherCatalog.put("TABLE_CAT", f.catalog + "_neighbor");
            Map<String, Object> otherSchema = f.column("leaked_schema", Types.VARCHAR, 1);
            otherSchema.put("TABLE_SCHEM", "neighbor_schema");
            Map<String, Object> otherTable = f.column("leaked_table", Types.VARCHAR, 1);
            otherTable.put("TABLE_NAME", "ordersX50anything");
            f.setTables(Arrays.asList(otherCatalog, otherSchema, otherTable, f.tableRow("TABLE")));
            f.setPrimaryKeys(Arrays.asList(otherCatalog, otherSchema, otherTable, f.key("id")));
            f.setColumns(Arrays.asList(otherCatalog, otherSchema, otherTable,
                    f.column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls)));

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(0, response.getCode());
            assertEquals(1, response.getData().size());
            assertEquals("id", response.getData().get(0).get("columnName"));
            assertEquals(true, response.getData().get(0).get("primaryKey"));
            verify(f.metadata).getTables(f.catalog, f.schemaPattern, "orders\\_50\\%", new String[]{"TABLE"});
            verify(f.metadata).getColumns(f.catalog, f.schemaPattern, "orders\\_50\\%", "%");
            verify(f.metadata).getPrimaryKeys(f.catalog, f.literalSchema, "orders_50%");
            f.verifyClosed();
        }
    }

    @Test
    void doesNotResolveAMissingExactTableFromPatternNeighborsOrViews() throws Exception {
        for (String dbType : Arrays.asList("MYSQL", "POSTGRESQL")) {
            ColumnFixture f = new ColumnFixture(dbType, "database_50%", "orders_50%");
            Map<String, Object> otherCatalog = f.tableRow("TABLE");
            otherCatalog.put("TABLE_CAT", f.catalog + "x");
            Map<String, Object> otherSchema = f.tableRow("TABLE");
            otherSchema.put("TABLE_SCHEM", "other");
            Map<String, Object> otherTable = f.tableRow("TABLE");
            otherTable.put("TABLE_NAME", "ordersX50anything");
            f.setTables(Arrays.asList(otherCatalog, otherSchema, otherTable, f.tableRow("VIEW")));

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(404, response.getCode());
            assertNull(response.getData());
            verify(f.metadata, never()).getPrimaryKeys(any(), any(), any());
            verify(f.metadata, never()).getColumns(any(), any(), any(), any());
            verify(f.tableRows).close();
            verify(f.connection).close();
        }
    }

    @Test
    void rejectsColumnSourcesWithNoRegisteredExtractorWithoutOpeningAConnection() throws Exception {
        // H2 and an absent dbType have no extractor at all, so the request must be refused before
        // any connection is opened. ORACLE/SQLSERVER/DAMENG/HIGHGO used to sit in this list only
        // because the endpoint had a two-product whitelist; they now route through their own
        // extractors (see readsColumnsForEveryOtherProductThroughItsRegisteredExtractor).
        for (String dbType : Arrays.asList("H2", null)) {
            Fixture f = new Fixture(dbType);

            Result<List<Map<String, Object>>> response = f.controller.getColumns(1L, "public", "orders");

            assertEquals(422, response.getCode());
            assertNull(response.getData());
            verifyNoInteractions(f.connections, f.metadata);
        }
    }

    @Test
    void rejectsMissingBlankOversizedAndControlCharacterColumnIdentifiersBeforeLookup() throws Exception {
        Fixture f = new Fixture("MYSQL");
        List<String> invalid = Arrays.asList(null, "", "   ", "　",
                String.join("", Collections.nCopies(257, "a")), "bad\nname", "bad\tname",
                "bad" + (char) 0, "bad" + (char) 127, "bad" + (char) 133);
        for (String identifier : invalid) {
            assertEquals(400, f.controller.getColumns(1L, identifier, "orders").getCode());
            assertEquals(400, f.controller.getColumns(1L, "public", identifier).getCode());
        }
        verify(f.sources, never()).selectById(any());
        verifyNoInteractions(f.connections, f.metadata, f.extractors);
    }

    @Test
    void acceptsColumnIdentifiersAtTheDocumentedLengthLimit() throws Exception {
        String identifier = String.join("", Collections.nCopies(256, "a"));
        ColumnFixture f = new ColumnFixture("POSTGRESQL", identifier, identifier);

        assertEquals(0, f.readColumns().getCode());
        f.verifyClosed();
    }

    @Test
    void doesNotConvertColumnReadFailuresIntoEmptySuccessOrExposeDriverDetails() throws Exception {
        ColumnFixture f = new ColumnFixture("MYSQL");
        when(f.metadata.getColumns(f.catalog, f.schemaPattern, f.tablePattern, "%"))
                .thenThrow(new SQLException("SELECT secret FROM metadata jdbc:mysql://private-host/db password=secret-token"));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(500, response.getCode());
        assertNull(response.getData());
        String json = new ObjectMapper().writeValueAsString(response);
        for (String secret : Arrays.asList("SELECT", "jdbc:mysql", "private-host", "password", "secret-token")) {
            assertFalse(json.contains(secret));
        }
        verify(f.tableRows).close();
        verify(f.primaryKeyRows).close();
        verify(f.connection).close();
    }

    @Test
    void failsClosedInsteadOfReturningPartiallyReadColumns() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        f.setColumns(Arrays.asList(f.column("id", Types.BIGINT, 0), f.column("amount", Types.DECIMAL, 1)));
        doReturn(Types.BIGINT).doThrow(new SQLException("interrupted column stream"))
                .when(f.columnRows).getInt("DATA_TYPE");

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(500, response.getCode());
        assertNull(response.getData());
        f.verifyClosed();
    }

    @Test
    void failsClosedWhenThePrimaryKeyQueryFailsInsteadOfInventingNoPrimaryKey() throws Exception {
        ColumnFixture f = new ColumnFixture("MYSQL");
        when(f.metadata.getPrimaryKeys(f.catalog, f.literalSchema, f.table))
                .thenThrow(new SQLException("password=secret-token"));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(500, response.getCode());
        assertNull(response.getData());
        assertFalse(response.getMessage().contains("secret-token"));
        verify(f.metadata, never()).getColumns(any(), any(), any(), any());
        verify(f.tableRows).close();
        verify(f.connection).close();
    }

    @Test
    void failsClosedWhenReadingPrimaryKeyRowsFails() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        f.setPrimaryKeys(Arrays.asList(f.key("id"), f.key("tenant_id")));
        doReturn("id").doThrow(new SQLException("interrupted primary key stream"))
                .when(f.primaryKeyRows).getString("COLUMN_NAME");

        assertEquals(500, f.readColumns().getCode());
        verify(f.metadata, never()).getColumns(any(), any(), any(), any());
        verify(f.primaryKeyRows).close();
        verify(f.connection).close();
    }

    @Test
    void rejectsUnknownTypesNullabilityAndIncompleteColumnsWithoutReturningPartialData() throws Exception {
        for (String field : Arrays.asList("DATA_TYPE", "NULLABLE", "TYPE_NAME", "COLUMN_NAME")) {
            for (Object value : Arrays.asList(null, "invalid")) {
                ColumnFixture f = new ColumnFixture("MYSQL");
                Map<String, Object> incomplete = f.column("incomplete", Types.DECIMAL, 1);
                Object invalidValue = null;
                if (value != null) {
                    if ("DATA_TYPE".equals(field)) {
                        invalidValue = 987654;
                    } else if ("NULLABLE".equals(field)) {
                        invalidValue = DatabaseMetaData.columnNullableUnknown;
                    } else {
                        invalidValue = "";
                    }
                }
                incomplete.put(field, invalidValue);
                incomplete.put("IS_NULLABLE", "YES");
                f.setColumns(Arrays.asList(f.column("id", Types.BIGINT, 0), incomplete));

                Result<List<Map<String, Object>>> response = f.readColumns();

                assertEquals(500, response.getCode(), field + ": " + value);
                assertNull(response.getData());
                f.verifyClosed();
            }
        }
    }

    @Test
    void failsWhenTableExistenceCannotBeRead() throws Exception {
        ColumnFixture f = new ColumnFixture("MYSQL");
        when(f.metadata.getTables(f.catalog, f.schemaPattern, f.tablePattern, new String[]{"TABLE"}))
                .thenThrow(new SQLException("metadata unavailable"));

        Result<List<Map<String, Object>>> response = f.readColumns();

        assertEquals(500, response.getCode());
        assertNull(response.getData());
        verify(f.metadata, never()).getPrimaryKeys(any(), any(), any());
        verify(f.metadata, never()).getColumns(any(), any(), any(), any());
        verify(f.connection).close();
    }

    @Test
    void rejectsSqlNullTypesAndDuplicateColumnMetadata() throws Exception {
        for (boolean duplicateName : Arrays.asList(false, true)) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            Map<String, Object> bad = f.column(duplicateName ? "id" : "bad_type", Types.BIGINT, 0);
            if (!duplicateName) {
                bad.put("DATA_TYPE", Types.NULL);
            }
            f.setColumns(Arrays.asList(f.column("id", Types.BIGINT, 0), bad));

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(500, response.getCode());
            assertNull(response.getData());
            f.verifyClosed();
        }
    }

    @Test
    void preservesRealJdbcOtherTypesAndDoesNotInventUnknownOptionalMetadata() throws Exception {
        ColumnFixture f = new ColumnFixture("POSTGRESQL");
        Map<String, Object> column = f.column("id", Types.OTHER, DatabaseMetaData.columnNoNulls);
        column.put("TYPE_NAME", "uuid");
        column.put("IS_AUTOINCREMENT", "");
        f.setColumns(Collections.singletonList(column));

        Map<String, Object> response = f.readColumns().getData().get(0);

        assertEquals(Types.OTHER, response.get("dataType"));
        assertEquals("uuid", response.get("typeName"));
        assertNull(response.get("precision"));
        assertNull(response.get("scale"));
        assertFalse(response.containsKey("autoIncrement"));
        f.verifyClosed();
    }

    @Test
    void rejectsMissingOrInconsistentPrimaryKeyColumns() throws Exception {
        for (String key : Arrays.asList(null, "", "missing_column")) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            f.setPrimaryKeys(Collections.singletonList(f.key(key)));

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(500, response.getCode());
            assertNull(response.getData());
            verify(f.primaryKeyRows).close();
            verify(f.connection).close();
        }
    }

    @Test
    void acceptsTablesWithoutPrimaryKeysButRejectsMissingColumns() throws Exception {
        ColumnFixture withoutKey = new ColumnFixture("POSTGRESQL");
        withoutKey.setPrimaryKeys(Collections.emptyList());
        Result<List<Map<String, Object>>> success = withoutKey.readColumns();
        assertEquals(0, success.getCode());
        assertEquals(false, success.getData().get(0).get("primaryKey"));
        withoutKey.verifyClosed();

        ColumnFixture withoutColumns = new ColumnFixture("MYSQL");
        withoutColumns.setPrimaryKeys(Collections.emptyList());
        withoutColumns.setColumns(Collections.emptyList());
        Result<List<Map<String, Object>>> failure = withoutColumns.readColumns();
        assertEquals(500, failure.getCode());
        assertNull(failure.getData());
        withoutColumns.verifyClosed();
    }

    @Test
    void enforcesThe512ColumnLimitWithoutReturningATruncatedSuccess() throws Exception {
        for (int count : Arrays.asList(512, 513)) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            f.setPrimaryKeys(Collections.emptyList());
            List<Map<String, Object>> columns = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                columns.add(f.column("column_" + i, Types.INTEGER, 1));
            }
            f.setColumns(columns);

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(count == 512 ? 0 : 500, response.getCode());
            if (count == 512) {
                assertEquals(512, response.getData().size());
            } else {
                assertNull(response.getData());
            }
            f.verifyClosed();
        }
    }

    @Test
    void failsClosedWhenPostgresCatalogIdentityOrPatternEscapingIsUnavailable() throws Exception {
        ColumnFixture missingCatalog = new ColumnFixture("POSTGRESQL");
        when(missingCatalog.connection.getCatalog()).thenReturn(null);
        assertEquals(500, missingCatalog.readColumns().getCode());
        verify(missingCatalog.metadata, never()).getTables(any(), any(), any(), any());
        verify(missingCatalog.connection).close();

        ColumnFixture missingEscape = new ColumnFixture("MYSQL", "database_a", "orders_%");
        when(missingEscape.metadata.getSearchStringEscape()).thenReturn("");
        assertEquals(500, missingEscape.readColumns().getCode());
        verify(missingEscape.metadata, never()).getTables(any(), any(), any(), any());
        verify(missingEscape.connection).close();
    }

    @Test
    void returnsFailureWhenTheColumnConnectionCannotBeOpened() throws Exception {
        Fixture f = new Fixture("MYSQL");
        when(f.connections.getConnection(any())).thenThrow(new SQLException("jdbc:private password=secret-token"));

        Result<List<Map<String, Object>>> response = f.controller.getColumns(1L, "database_a", "orders");

        assertEquals(500, response.getCode());
        assertNull(response.getData());
        assertFalse(response.getMessage().contains("secret-token"));
        verifyNoInteractions(f.metadata, f.extractors);
    }

    @Test
    void returnsFailureWhenClosingColumnResourcesFails() throws Exception {
        for (boolean closeConnection : Arrays.asList(false, true)) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            if (closeConnection) {
                doThrow(new SQLException("password=secret-token")).when(f.connection).close();
            } else {
                doThrow(new SQLException("password=secret-token")).when(f.columnRows).close();
            }

            Result<List<Map<String, Object>>> response = f.readColumns();

            assertEquals(500, response.getCode());
            assertNull(response.getData());
            assertFalse(response.getMessage().contains("secret-token"));
            f.verifyClosed();
        }
    }

    @Test
    void keepsColumnMetadataRestrictedToAdminsAndDbasOnTheRealRoute() throws Exception {
        Fixture viewer = new Fixture("MYSQL");
        MockMvc viewerMvc = MockMvcBuilders.standaloneSetup(viewer.controller)
                .addInterceptors(new RoleAuthorizationInterceptor()).build();
        viewerMvc.perform(get("/sources/1/columns").param("schema", "database_a").param("table", "orders")
                        .requestAttr("role", "VIEWER"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verify(viewer.sources, never()).selectById(any());
        verifyNoInteractions(viewer.connections, viewer.metadata, viewer.extractors);

        for (String role : Arrays.asList("ADMIN", "DBA")) {
            ColumnFixture f = new ColumnFixture("MYSQL");
            MockMvc mvc = MockMvcBuilders.standaloneSetup(f.controller)
                    .addInterceptors(new RoleAuthorizationInterceptor()).build();
            mvc.perform(get("/sources/1/columns").param("schema", "database_a").param("table", "orders")
                            .requestAttr("role", role))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data[0].columnName").value("id"))
                    .andExpect(jsonPath("$.data[0].dataType").value(Types.BIGINT))
                    .andExpect(jsonPath("$.data[0].primaryKey").value(true))
                    .andExpect(jsonPath("$.data[0].nullable").value(false));
            f.verifyClosed();
        }
    }

    @Test
    void returnsAClientFailureForMissingColumnQueryParametersOnTheRealRoute() throws Exception {
        Fixture f = new Fixture("MYSQL");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(f.controller)
                .addInterceptors(new RoleAuthorizationInterceptor()).build();

        mvc.perform(get("/sources/1/columns").requestAttr("role", "DBA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400));

        verify(f.sources, never()).selectById(any());
        verifyNoInteractions(f.connections, f.metadata, f.extractors);
    }

    @Test
    void readsColumnsForEveryOtherProductThroughItsRegisteredExtractor() throws Exception {
        // DBX-06/07 regression: before this branch, every product except MYSQL/POSTGRESQL got
        // 422 on /sources/{id}/columns, so 21 of 23 selectable products could not drive the
        // migration dialog even though they connected and listed tables fine.
        Fixture f = new Fixture("HIVE");
        MetadataExtractor hive = mock(MetadataExtractor.class);
        when(f.extractors.isSupported("HIVE")).thenReturn(true);
        when(f.extractors.getExtractor("HIVE")).thenReturn(hive);
        ColumnMeta id = new ColumnMeta();
        id.setColumnName("id");
        id.setJdbcType(Types.INTEGER);
        id.setOriginalTypeName("int");
        id.setNullable(false);
        id.setPrimaryKey(true);
        id.setAutoIncrement(false);
        ColumnMeta created = new ColumnMeta();
        created.setColumnName("created_at");
        created.setJdbcType(Types.TIMESTAMP);
        created.setOriginalTypeName("timestamp");
        created.setNullable(true);
        created.setPrimaryKey(false);
        created.setAutoIncrement(false);
        when(hive.extractColumns(f.connection, "default", "dbx_hive"))
                .thenReturn(Arrays.asList(id, created));

        Result<List<Map<String, Object>>> response =
                f.controller.getColumns(1L, "default", "dbx_hive");

        assertEquals(0, response.getCode());
        assertEquals(2, response.getData().size());
        assertEquals("id", response.getData().get(0).get("columnName"));
        assertEquals(Boolean.TRUE, response.getData().get(0).get("primaryKey"));
        assertEquals(Boolean.FALSE, response.getData().get(0).get("nullable"));
        assertEquals("int", response.getData().get(0).get("typeName"));
        assertEquals("created_at", response.getData().get(1).get("columnName"));
        assertEquals(Boolean.TRUE, response.getData().get(1).get("nullable"));
        // The strict JDBC metadata path must not run for a product routed to its extractor.
        verify(f.metadata, never()).getColumns(any(), any(), any(), any());
        verify(f.connection).close();
    }

    @Test
    void reportsAMissingTableInsteadOfAnEmptyColumnList() throws Exception {
        Fixture f = new Fixture("TDENGINE");
        MetadataExtractor td = mock(MetadataExtractor.class);
        when(f.extractors.isSupported("TDENGINE")).thenReturn(true);
        when(f.extractors.getExtractor("TDENGINE")).thenReturn(td);
        when(td.extractColumns(f.connection, "dbx", "absent"))
                .thenReturn(Collections.emptyList());
        when(td.extractTables(f.connection, "dbx")).thenReturn(Collections.emptyList());

        Result<List<Map<String, Object>>> response =
                f.controller.getColumns(1L, "dbx", "absent");

        assertEquals(404, response.getCode());
        assertNull(response.getData());
    }

    @Test
    void reportsAFailureWhenTheTableExistsButItsColumnsCannotBeRead() throws Exception {
        Fixture f = new Fixture("CASSANDRA");
        MetadataExtractor cassandra = mock(MetadataExtractor.class);
        when(f.extractors.isSupported("CASSANDRA")).thenReturn(true);
        when(f.extractors.getExtractor("CASSANDRA")).thenReturn(cassandra);
        when(cassandra.extractColumns(f.connection, "dbx", "dbx_rel"))
                .thenReturn(Collections.emptyList());
        TableMeta existing = new TableMeta();
        existing.setTableName("dbx_rel");
        when(cassandra.extractTables(f.connection, "dbx"))
                .thenReturn(Collections.singletonList(existing));

        Result<List<Map<String, Object>>> response =
                f.controller.getColumns(1L, "dbx", "dbx_rel");

        // An existing table with zero readable columns is a read failure, not "not found".
        assertEquals(500, response.getCode());
        assertNull(response.getData());
    }

    @Test
    void reportsAnUnsupportedProductAs422WithoutOpeningAConnection() throws Exception {
        // No registered extractor: this is a client error and must be reported before any
        // connection is opened, never as a 500 from the connection attempt.
        Fixture f = new Fixture("MONGODB");
        when(f.extractors.isSupported("MONGODB")).thenReturn(false);

        Result<List<Map<String, Object>>> response =
                f.controller.getColumns(1L, "db", "coll");

        assertEquals(422, response.getCode());
        assertNull(response.getData());
        verifyNoInteractions(f.connections);
    }

    @Test
    void listsTablesForOtherProductsThroughTheirExtractorInsteadOfJdbcMetadata() throws Exception {
        // TDengine REST ignores the schema argument (82 rows, 36 of them ins_*/perf_* system
        // tables) and Cassandra's DatabaseMetaData returns nothing at all. Both must come from
        // the product extractor so the list matches what the migration engine reads.
        Fixture f = new Fixture("TDENGINE");
        MetadataExtractor td = mock(MetadataExtractor.class);
        when(f.extractors.isSupported("TDENGINE")).thenReturn(true);
        when(f.extractors.getExtractor("TDENGINE")).thenReturn(td);
        TableMeta rel = new TableMeta();
        rel.setTableName("dbx_rel");
        rel.setSchemaName("dbx");
        rel.setComment("rel table");
        when(td.extractTables(f.connection, "dbx")).thenReturn(Collections.singletonList(rel));

        Result<List<Map<String, Object>>> response = f.controller.getTables(1L, "dbx");

        assertEquals(0, response.getCode());
        assertEquals(1, response.getData().size());
        assertEquals("dbx_rel", response.getData().get(0).get("tableName"));
        assertEquals("dbx", response.getData().get(0).get("schema"));
        assertEquals("rel table", response.getData().get(0).get("remarks"));
        verify(f.metadata, never()).getTables(any(), any(), any(), any());
    }

    @Test
    void fallsBackToTheDataSourceDatabaseWhenTheDriverReportsNoSchemas() throws Exception {
        // Cassandra's getSchemas() is empty; without this fallback the table list would be empty
        // even though the extractor can read system_schema for the configured keyspace.
        Fixture f = new Fixture("CASSANDRA", "dbx");
        MetadataExtractor cassandra = mock(MetadataExtractor.class);
        when(f.extractors.isSupported("CASSANDRA")).thenReturn(true);
        when(f.extractors.getExtractor("CASSANDRA")).thenReturn(cassandra);
        ResultSet emptySchemas = mock(ResultSet.class);
        when(emptySchemas.next()).thenReturn(false);
        when(f.metadata.getSchemas()).thenReturn(emptySchemas);
        TableMeta rel = new TableMeta();
        rel.setTableName("dbx_rel");
        when(cassandra.extractTables(f.connection, "dbx")).thenReturn(Collections.singletonList(rel));

        Result<List<Map<String, Object>>> response = f.controller.getTables(1L, null);

        assertEquals(0, response.getCode());
        assertEquals(1, response.getData().size());
        assertEquals("dbx_rel", response.getData().get(0).get("tableName"));
        verify(cassandra).extractTables(f.connection, "dbx");
    }

    private static String pattern(String identifier) {
        return identifier.replace("\\", "\\\\").replace("_", "\\_").replace("%", "\\%");
    }

    private static ResultSet metadataRows(List<Map<String, Object>> definitions) throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        int[] index = {-1};
        boolean[] wasNull = {false};
        when(rows.next()).thenAnswer(invocation -> ++index[0] < definitions.size());
        when(rows.getString(anyString())).thenAnswer(invocation -> {
            Object value = definitions.get(index[0]).get(invocation.getArgument(0));
            wasNull[0] = value == null;
            return value == null ? null : String.valueOf(value);
        });
        when(rows.getInt(anyString())).thenAnswer(invocation -> {
            Object value = definitions.get(index[0]).get(invocation.getArgument(0));
            wasNull[0] = value == null;
            return value == null ? 0 : ((Number) value).intValue();
        });
        when(rows.wasNull()).thenAnswer(invocation -> wasNull[0]);
        return rows;
    }

    private static ResultSet table(String namespaceColumn, String namespace) throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(namespaceColumn)).thenReturn(namespace);
        when(rows.getString("TABLE_NAME")).thenReturn("orders");
        return rows;
    }

    private static class ColumnFixture extends Fixture {
        final String namespace;
        final String catalog;
        final String literalSchema;
        final String table;
        final String schemaPattern;
        final String tablePattern;
        ResultSet tableRows;
        ResultSet primaryKeyRows;
        ResultSet columnRows;

        ColumnFixture(String dbType) throws Exception {
            this(dbType, "MYSQL".equalsIgnoreCase(dbType) ? "database_a" : "reporting", "orders");
        }

        ColumnFixture(String dbType, String namespace, String table) throws Exception {
            super(dbType);
            this.namespace = namespace;
            this.table = table;
            boolean mysql = "MYSQL".equalsIgnoreCase(dbType);
            this.catalog = mysql ? namespace : "catalog_a";
            this.literalSchema = mysql ? null : namespace;
            this.schemaPattern = mysql ? null : pattern(namespace);
            this.tablePattern = pattern(table);
            when(connection.getCatalog()).thenReturn("catalog_a");
            when(metadata.getSearchStringEscape()).thenReturn("\\");
            setTables(Collections.singletonList(tableRow("TABLE")));
            setPrimaryKeys(Collections.singletonList(key("id")));
            setColumns(Collections.singletonList(column("id", Types.BIGINT, DatabaseMetaData.columnNoNulls)));
        }

        Result<List<Map<String, Object>>> readColumns() {
            return controller.getColumns(1L, namespace, table);
        }

        Map<String, Object> identity() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("TABLE_CAT", catalog);
            row.put("TABLE_SCHEM", literalSchema);
            row.put("TABLE_NAME", table);
            return row;
        }

        Map<String, Object> tableRow(String type) {
            Map<String, Object> row = identity();
            row.put("TABLE_TYPE", type);
            return row;
        }

        Map<String, Object> key(String name) {
            Map<String, Object> row = identity();
            row.put("COLUMN_NAME", name);
            return row;
        }

        Map<String, Object> column(String name, int jdbcType, int nullable) {
            Map<String, Object> row = key(name);
            row.put("DATA_TYPE", jdbcType);
            row.put("TYPE_NAME", JDBCType.valueOf(jdbcType).getName());
            row.put("NULLABLE", nullable);
            row.put("IS_AUTOINCREMENT", "NO");
            return row;
        }

        void setTables(List<Map<String, Object>> rows) throws SQLException {
            tableRows = metadataRows(rows);
            when(metadata.getTables(catalog, schemaPattern, tablePattern, new String[]{"TABLE"})).thenReturn(tableRows);
        }

        void setPrimaryKeys(List<Map<String, Object>> rows) throws SQLException {
            primaryKeyRows = metadataRows(rows);
            when(metadata.getPrimaryKeys(catalog, literalSchema, table)).thenReturn(primaryKeyRows);
        }

        void setColumns(List<Map<String, Object>> rows) throws SQLException {
            columnRows = metadataRows(rows);
            when(metadata.getColumns(catalog, schemaPattern, tablePattern, "%")).thenReturn(columnRows);
        }

        void verifyClosed() throws SQLException {
            verify(tableRows).close();
            verify(primaryKeyRows).close();
            verify(columnRows).close();
            verify(connection).close();
        }
    }

    private static class Fixture {
        final DataSourceController controller = new DataSourceController();
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final MetadataExtractorFactory extractors = mock(MetadataExtractorFactory.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);

        Fixture(String databaseType) throws Exception {
            this(databaseType, null);
        }

        Fixture(String databaseType, String databaseName) throws Exception {
            DataSource source = new DataSource();
            source.setId(1L);
            source.setDbType(databaseType);
            source.setDbName(databaseName);
            when(sources.selectById(1L)).thenReturn(source);
            when(connections.getConnection(source)).thenReturn(connection);
            when(connection.getMetaData()).thenReturn(metadata);
            ReflectionTestUtils.setField(controller, "dataSourceMapper", sources);
            ReflectionTestUtils.setField(controller, "jdbcConnectionFactory", connections);
            ReflectionTestUtils.setField(controller, "metadataExtractorFactory", extractors);
        }
    }
}
