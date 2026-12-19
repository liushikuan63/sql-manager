package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.http.HttpSourceV2Executor;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class P5TransformsAndConnectorsTest {

    @Test
    void jdbcDialectsGenerateCorrectQuotingAndUpsertSql() {
        List<String> cols = List.of("id", "name", "amount");
        List<String> pk = List.of("id");

        assertEquals("\"t\"", JdbcDialect.ORACLE.quoteIdentifier("t"));
        assertEquals("[t]", JdbcDialect.SQLSERVER.quoteIdentifier("t"));
        assertEquals("`t`", JdbcDialect.CLICKHOUSE.quoteIdentifier("t"));
        assertEquals("`t`", JdbcDialect.DORIS.quoteIdentifier("t"));
        assertEquals("`t`", JdbcDialect.STARROCKS.quoteIdentifier("t"));
        assertEquals("\"t\"", JdbcDialect.DAMENG.quoteIdentifier("t"));
        assertEquals("\"t\"", JdbcDialect.KINGBASE.quoteIdentifier("t"));

        assertTrue(JdbcDialect.ORACLE.upsertSql("\"s\".\"t\"", cols, pk, "").contains("MERGE INTO"));
        assertTrue(JdbcDialect.ORACLE.upsertSql("\"s\".\"t\"", cols, pk, "").contains("FROM DUAL"));
        assertTrue(JdbcDialect.SQLSERVER.upsertSql("[dbo].[t]", cols, pk, "").endsWith(";"));
        assertTrue(JdbcDialect.KINGBASE.upsertSql("\"public\".\"t\"", cols, pk, "").contains("ON CONFLICT"));
        assertTrue(JdbcDialect.DORIS.upsertSql("`db`.`t`", cols, pk, "").contains("ON DUPLICATE KEY UPDATE"));
        assertTrue(JdbcDialect.CLICKHOUSE.upsertSql("`db`.`t`", cols, pk, "").startsWith("INSERT INTO"));
        assertEquals("OFFSET 10 ROWS FETCH NEXT 20 ROWS ONLY", JdbcDialect.SQLSERVER.limitOffsetClause(20, 10));
    }

    @Test
    void maskStrategiesCoverAllSevenModes() {
        assertEquals("138****1234", TransformOperatorsP5.applyMask("13800131234", TransformOperatorsP5.MaskStrategy.PHONE, "", 0, 0, '*'));
        assertEquals("1101**********1234", TransformOperatorsP5.applyMask("110101199001011234", TransformOperatorsP5.MaskStrategy.ID_CARD, "", 0, 0, '*'));
        assertEquals("a***@example.com", TransformOperatorsP5.applyMask("alice@example.com", TransformOperatorsP5.MaskStrategy.EMAIL, "", 0, 0, '*'));
        assertEquals("张*丰", TransformOperatorsP5.applyMask("张三丰", TransformOperatorsP5.MaskStrategy.NAME, "", 0, 0, '*'));
        assertEquals("ab###fg", TransformOperatorsP5.applyMask("abcdefg", TransformOperatorsP5.MaskStrategy.CUSTOM, "", 2, 2, '#'));
        String hash = TransformOperatorsP5.applyMask("secret", TransformOperatorsP5.MaskStrategy.SHA256, "salt:", 0, 0, '*');
        assertEquals(64, hash.length());
    }

    @Test
    void safeExpressionEvaluatorHandlesArithmeticFunctionsAndRejectsUnsafe() {
        RecordSchema schema = new RecordSchema(List.of(
                new FieldDefinition("price", ValueType.DECIMAL, false, 18, 2),
                new FieldDefinition("qty", ValueType.INT64, false, null, null),
                new FieldDefinition("name", ValueType.STRING, true, null, null)
        ));
        TypedRecord row = new TypedRecord(schema, java.util.Arrays.asList(new BigDecimal("19.50"), 3L, "  alice  "));

        assertEquals(new BigDecimal("58.50"), SafeExpressionEvaluator.compile("price * qty").evaluate(row));
        assertEquals("ALICE", SafeExpressionEvaluator.compile("UPPER(TRIM(name))").evaluate(row));
        assertEquals("HIGH", SafeExpressionEvaluator.compile("price * qty > 50 ? 'HIGH' : 'LOW'").evaluate(row));
        assertThrows(IllegalArgumentException.class, () -> SafeExpressionEvaluator.compile("EXEC('rm -rf')"));
    }

    @Test
    void jsonExtractAndUnnestWorkCorrectly() {
        String json = "{\"user\":{\"id\":42,\"tags\":[\"vip\",\"beta\"]}}";
        assertEquals("42", TransformOperatorsP5.extractJsonPath(json, "$.user.id", "NULL", null));
        assertEquals("beta", TransformOperatorsP5.extractJsonPath(json, "$.user.tags[1]", "NULL", null));
        assertEquals("fallback", TransformOperatorsP5.extractJsonPath("{bad", "$.a", "DEFAULT", "fallback"));
        assertThrows(IllegalArgumentException.class, () -> TransformOperatorsP5.extractJsonPath("{bad", "$.a", "REJECT", null));

        RecordSchema inSchema = new RecordSchema(List.of(
                new FieldDefinition("id", ValueType.INT64, false, null, null),
                new FieldDefinition("tags", ValueType.STRING, true, null, null)
        ));
        RecordSchema outSchema = new RecordSchema(List.of(
                new FieldDefinition("id", ValueType.INT64, false, null, null),
                new FieldDefinition("tags", ValueType.STRING, true, null, null),
                new FieldDefinition("tag", ValueType.STRING, true, null, null),
                new FieldDefinition("idx", ValueType.INT64, true, null, null)
        ));
        TypedRecord row = new TypedRecord(inSchema, java.util.Arrays.asList(1L, "[\"a\",\"b\",\"c\"]"));
        List<TypedRecord> expanded = TransformOperatorsP5.expandUnnest(row, outSchema, "tags", "tag", "idx", null, false, 100);
        assertEquals(3, expanded.size());
        assertEquals("b", expanded.get(1).get("tag"));
        assertEquals(1L, expanded.get(1).get("idx"));
    }

    @Test
    void httpSourceV2FetchesAuthenticatedPaginatedPostApi() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/items", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer tok-123".equals(auth)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            String body = query != null && query.contains("page=1")
                    ? "{\"data\":{\"items\":[{\"id\":1},{\"id\":2}]}}"
                    : "{\"data\":{\"items\":[{\"id\":3}]}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/items";
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    url, "POST", Map.of("X-Client", "DataForge"), "{\"active\":true}",
                    HttpSourceV2Executor.AuthType.BEARER, "tok-123", null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.PAGE_NUMBER, "page", "size", 1, 2,
                    null, null, 10, "$.data.items", 10);
            List<Map<String, Object>> rows = new HttpSourceV2Executor().fetchAll(spec);
            assertEquals(3, rows.size());
            assertEquals(1, rows.get(0).get("id"));
            assertEquals(3, rows.get(2).get("id"));
        } finally {
            server.stop(0);
        }
    }
}
