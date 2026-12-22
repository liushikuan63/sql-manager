package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.sql.Types;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class EtlTargetDdlTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String PG = "POSTGRESQL";
    private static final String MY = "MYSQL";
    private static final String INVALID = "ETL_TABLE_CREATION_INVALID";
    private static final String UNSUPPORTED = "ETL_TABLE_CREATION_UNSUPPORTED";
    private static final String REQUIRED = "ETL_PRIMARY_KEY_MAPPING_REQUIRED";

    @Test void postgresUsesMappedNamesAndOrderedKeysAndFreezesPgJdbcMetadata() {
        ArrayNode fields = allFields();
        ObjectNode plan = EtlTargetDdl.plan(PG, "业务", "Order", fields, keys("code", "id"));
        assertEquals("CREATE TABLE \"业务\".\"Order\" (\"id\" BIGINT NOT NULL, \"code\" VARCHAR(36) NOT NULL, "
                + "\"amount\" NUMERIC(18,4) NULL, \"flag\" BOOLEAN NOT NULL, \"payload\" BYTEA NULL, "
                + "\"day\" DATE NULL, \"local_time\" TIME(1) NULL, \"local_dt\" TIMESTAMP(3) NULL, "
                + "\"observed\" TIMESTAMP(6) WITH TIME ZONE NOT NULL, PRIMARY KEY (\"code\", \"id\"))", plan.get("ddl").textValue());
        assertPlan(plan, fields, PG);
        assertColumn(plan, 0, Types.BIGINT, "int8", 19, 0);
        assertColumn(plan, 1, Types.VARCHAR, "varchar", 36, 0);
        assertColumn(plan, 2, Types.NUMERIC, "numeric", 18, 4);
        assertColumn(plan, 3, Types.BIT, "bool", 1, 0);
        assertColumn(plan, 4, Types.BINARY, "bytea", Integer.MAX_VALUE, 0);
        assertColumn(plan, 5, Types.DATE, "date", 13, 0);
        assertColumn(plan, 6, Types.TIME, "time", 11, 1);
        assertColumn(plan, 7, Types.TIMESTAMP, "timestamp", 26, 3);
        assertColumn(plan, 8, Types.TIMESTAMP, "timestamptz", 35, 6);
    }

    @Test void mysqlUsesInnoDbAndConnectorJColumnSizeForTemporalPrecision() {
        ArrayNode fields = allFields();
        ObjectNode plan = EtlTargetDdl.plan(MY, "db_1", "Order", fields, keys("code", "id"));
        assertEquals("CREATE TABLE `db_1`.`Order` (`id` BIGINT NOT NULL, `code` VARCHAR(36) NOT NULL, "
                + "`amount` DECIMAL(18,4) NULL, `flag` BIT(1) NOT NULL, `payload` VARBINARY(128) NULL, "
                + "`day` DATE NULL, `local_time` TIME(1) NULL, `local_dt` DATETIME(3) NULL, "
                + "`observed` TIMESTAMP(6) NOT NULL, PRIMARY KEY (`code`, `id`)) ENGINE=InnoDB ROW_FORMAT=DYNAMIC "
                + "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin", plan.get("ddl").textValue());
        assertPlan(plan, fields, MY);
        assertColumn(plan, 0, Types.BIGINT, "BIGINT", 19, 0);
        assertColumn(plan, 1, Types.VARCHAR, "VARCHAR", 36, 0);
        assertColumn(plan, 2, Types.DECIMAL, "DECIMAL", 18, 4);
        assertColumn(plan, 3, Types.BIT, "BIT", 1, 0);
        assertColumn(plan, 4, Types.VARBINARY, "VARBINARY", 128, 0);
        assertColumn(plan, 5, Types.DATE, "DATE", 10, 0);
        assertColumn(plan, 6, Types.TIME, "TIME", 10, 0);
        assertColumn(plan, 7, Types.TIMESTAMP, "DATETIME", 23, 0);
        assertColumn(plan, 8, Types.TIMESTAMP, "TIMESTAMP", 26, 0);
    }

    @Test void roundTripsJdbcFieldsWithoutMutatingInputsOrSharingKeys() {
        for (String dialect : new String[]{PG, MY}) {
            ArrayNode fields = allFields();
            if (PG.equals(dialect)) ((ObjectNode) fields.get(4)).put("maxLength", 1048576L);
            String original = fields.toString();
            ArrayNode keys = keys("code", "id");
            ObjectNode planned = EtlTargetDdl.plan(dialect, "ns", "target", fields, keys);
            ObjectNode frozen = planned.deepCopy();
            frozen.put("dialect", dialect);
            ArrayNode roundTrip = EtlChainPlanner.jdbcFields(frozen);
            assertEquals(original, roundTrip.toString());
            assertEquals(original, fields.toString());
            assertEquals(planned, EtlTargetDdl.plan(dialect, "ns", "target", roundTrip, keys));
            ((ArrayNode) planned.get("primaryKeys")).removeAll();
            ((ObjectNode) planned.at("/columns/1")).put("name", "modified");
            assertEquals(keys("code", "id"), keys);
            assertEquals(original, fields.toString());
        }
    }

    @Test void subsecondPrecisionIncludesZeroAndDriverSpecialCaseForOneDigit() {
        for (int fsp = 0; fsp <= 6; fsp++) {
            ArrayNode fields = allFields();
            for (int i = 6; i <= 8; i++) ((ObjectNode) fields.get(i)).put("fractionalSecondPrecision", fsp);
            ObjectNode pg = EtlTargetDdl.plan(PG, "ns", "t", fields, keys("id"));
            int pgExtra = new int[]{0, 3, 3, 4, 5, 6, 7}[fsp];
            assertColumn(pg, 6, Types.TIME, "time", 8 + pgExtra, fsp);
            assertColumn(pg, 7, Types.TIMESTAMP, "timestamp", 22 + pgExtra, fsp);
            assertColumn(pg, 8, Types.TIMESTAMP, "timestamptz", 28 + pgExtra, fsp);
            ObjectNode mysql = EtlTargetDdl.plan(MY, "ns", "t", fields, keys("id"));
            int myExtra = new int[]{0, 2, 3, 4, 5, 6, 7}[fsp];
            assertColumn(mysql, 6, Types.TIME, "TIME", 8 + myExtra, 0);
            assertColumn(mysql, 7, Types.TIMESTAMP, "DATETIME", 19 + myExtra, 0);
            assertColumn(mysql, 8, Types.TIMESTAMP, "TIMESTAMP", 19 + myExtra, 0);
        }
    }

    @Test void rejectsNonCanonicalFieldsAndUnsupportedDialectsOrTypes() {
        for (String dialect : new String[]{null, "postgresql", "POSTGRES", "MYSQL8", "H2"}) {
            fails(UNSUPPORTED, dialect, "db", "t", base(), keys("id"));
        }
        fails(INVALID, PG, "db", "t", null, keys("id"));
        fails(INVALID, PG, "db", "t", JSON.arrayNode(), keys("id"));
        fails(INVALID, PG, "db", "t", JSON.arrayNode().addNull(), keys("id"));
        for (String bad : new String[]{"nullable", "name", "type"}) {
            ArrayNode fields = base();
            ((ObjectNode) fields.get(0)).remove(bad);
            fails(INVALID, PG, "db", "t", fields, keys("id"));
        }
        ArrayNode fields = base();
        field(fields, "v", "UUID", true);
        fails(UNSUPPORTED, PG, "db", "t", fields, keys("id"));
        fields = base();
        field(fields, "v", "STRING", true).put("maxLength", 3).put("sql", "unknown");
        fails(INVALID, MY, "db", "t", fields, keys("id"));
        fields = base();
        ObjectNode value = field(fields, "v", "STRING", true);
        for (JsonNode size : JSON.arrayNode().add(0).add(1048577).add(9.0).add("12").add(BigInteger.ONE.shiftLeft(64))) {
            value.set("maxLength", size);
            fails(INVALID, PG, "db", "t", fields, keys("id"));
        }
        fields = base();
        for (int i = 1; i <= 256; i++) field(fields, "c" + i, "INT64", false);
        fails(INVALID, PG, "db", "t", fields, keys("id"));
        fields.remove(256);
        assertEquals(256, EtlTargetDdl.plan(PG, "db", "t", fields, keys("id")).get("columns").size());
    }

    @Test void rejectsUnmappedNullableAndMalformedKeysWithoutCoercingNames() {
        ArrayNode fields = allFields();
        for (JsonNode bad : new JsonNode[]{null, JSON.nullNode(), JSON.textNode("id"), JSON.objectNode(), keys(),
                keys("id", "id"), keys("id", " "), keys("id").addNull(), keys().add(1)}) {
            fails(INVALID, PG, "ns", "t", fields, bad);
        }
        for (String name : new String[]{"ID", "unmapped", "amount"}) {
            fails(REQUIRED, MY, "ns", "t", fields, keys("id", name));
        }
        ArrayNode keys = keys();
        fields = JSON.arrayNode();
        for (int i = 0; i < 16; i++) {
            field(fields, "k" + i, "INT64", false);
            keys.add("k" + i);
        }
        assertEquals(keys, EtlTargetDdl.plan(MY, "ns", "t", fields, keys).get("primaryKeys"));
        field(fields, "k16", "INT64", false);
        fails(INVALID, MY, "ns", "t", fields, keys.add("k16"));
    }

    @Test void validatesNamesBeforeQuotingAndRejectsTruncationOrCollision() {
        for (String dialect : new String[]{MY, PG}) {
            for (String name : new String[]{null, "", "a.b", "a`b", "a\"b", "a;", "a--b", " x", "a\n", "1bad", "\uD800", "\uD840\uDC00"}) {
                fails(INVALID, dialect, name, "t", base(), keys("id"));
                fails(INVALID, dialect, "ns", name, base(), keys("id"));
                ArrayNode fields = base();
                field(fields, name, "DATE", true);
                fails(INVALID, dialect, "ns", "t", fields, keys("id"));
            }
            for (String name : new String[]{"id", "ID"}) {
                ArrayNode fields = base();
                field(fields, name, "INT64", false);
                fails(INVALID, dialect, "ns", "t", fields, keys("id"));
            }
        }
        String pg = String.join("", Collections.nCopies(21, "列"));
        String my = String.join("", Collections.nCopies(64, "名"));
        assertNotNull(EtlTargetDdl.plan(PG, pg, pg, base(), keys("id")));
        assertNotNull(EtlTargetDdl.plan(MY, my, my, base(), keys("id")));
        fails(INVALID, PG, "ns", pg + "x", base(), keys("id"));
        fails(INVALID, MY, my + "x", "t", base(), keys("id"));
        ArrayNode fields = base();
        field(fields, "ctid", "INT64", false);
        fails(INVALID, PG, "ns", "t", fields, keys("id"));
        fields = base();
        field(fields, "DB_ROW_ID", "INT64", false);
        fails(INVALID, MY, "ns", "t", fields, keys("id"));
    }

    @Test void enforcesNumericAndTemporalBoundsWithoutRounding() {
        ArrayNode fields = base();
        ObjectNode amount = field(fields, "n", "DECIMAL", true).put("precision", 65).put("scale", 30);
        assertColumn(EtlTargetDdl.plan(MY, "db", "t", fields, keys("id")), 1, Types.DECIMAL, "DECIMAL", 65, 30);
        amount.put("scale", 31);
        fails(UNSUPPORTED, MY, "db", "t", fields, keys("id"));
        amount.put("precision", 66).put("scale", 0);
        fails(UNSUPPORTED, MY, "db", "t", fields, keys("id"));
        amount.put("precision", 1000).put("scale", 1000);
        assertColumn(EtlTargetDdl.plan(PG, "db", "t", fields, keys("id")), 1, Types.NUMERIC, "numeric", 1000, 1000);
        amount.put("precision", 999);
        fails(INVALID, PG, "db", "t", fields, keys("id"));
        for (String type : new String[]{"LOCAL_DATETIME", "INSTANT", "TIME"}) {
            fields = base();
            field(fields, "ts", type, true).put("fractionalSecondPrecision", 7);
            for (String dialect : new String[]{MY, PG}) fails(UNSUPPORTED, dialect, "db", "t", fields, keys("id"));
        }
    }

    @Test void neverNarrowsWideStringsOrBinaryToFitMysqlRowLimits() {
        ArrayNode fields = base();
        ObjectNode msg = field(fields, "msg", "STRING", true).put("maxLength", 16380);
        assertColumn(EtlTargetDdl.plan(MY, "ns", "t", fields, keys("id")), 1, Types.VARCHAR, "VARCHAR", 16380, 0);
        msg.put("maxLength", 16383);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
        msg.put("maxLength", 1048576);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
        assertColumn(EtlTargetDdl.plan(PG, "ns", "t", fields, keys("id")), 1, Types.VARCHAR, "varchar", 1048576, 0);
        msg.put("type", "BINARY");
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
        assertColumn(EtlTargetDdl.plan(PG, "ns", "t", fields, keys("id")), 1, Types.BINARY, "bytea", Integer.MAX_VALUE, 0);
        msg.put("maxLength", 65535);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
        msg.put("maxLength", 65524);
        assertColumn(EtlTargetDdl.plan(MY, "ns", "t", fields, keys("id")), 1, Types.VARBINARY, "VARBINARY", 65524, 0);
    }

    @Test void mysqlRejectsRowsOfShortValuesThatCannotSpillOffPage() {
        ArrayNode fields = base();
        for (int i = 1; i < 256; i++) field(fields, "b" + i, "BINARY", true).put("maxLength", 40);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
        assertEquals(256, EtlTargetDdl.plan(PG, "ns", "t", fields, keys("id")).get("columns").size());
        ArrayNode spillable = base();
        for (int i = 1; i <= 20; i++) field(spillable, "v" + i, "BINARY", true).put("maxLength", 1500);
        assertEquals(21, EtlTargetDdl.plan(MY, "ns", "t", spillable, keys("id")).get("columns").size());
    }

    @Test void keyAndRowBudgetsAreCumulativeAndRespectUtf8mb4() {
        ArrayNode fields = base();
        ObjectNode code = field(fields, "code", "STRING", false).put("maxLength", 768);
        assertNotNull(EtlTargetDdl.plan(MY, "ns", "t", fields, keys("code")));
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id", "code"));
        code.put("maxLength", 769);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("code"));
        fails(UNSUPPORTED, PG, "ns", "t", fields, keys("code"));
        code.put("maxLength", 600);
        field(fields, "k", "BINARY", false).put("maxLength", 512);
        assertNotNull(EtlTargetDdl.plan(PG, "ns", "t", fields, keys("code")));
        fails(UNSUPPORTED, PG, "ns", "t", fields, keys("code", "k"));
        field(fields, "msg1", "STRING", true).put("maxLength", 9000);
        field(fields, "msg2", "STRING", true).put("maxLength", 9000);
        fails(UNSUPPORTED, MY, "ns", "t", fields, keys("id"));
    }

    private static void assertPlan(ObjectNode plan, ArrayNode fields, String dialect) {
        assertEquals(3, plan.size());
        assertEquals(keys("code", "id"), plan.get("primaryKeys"));
        assertEquals(fields.size(), plan.get("columns").size());
        ObjectNode source = JSON.objectNode();
        source.set("fields", fields);
        ObjectNode sink = plan.deepCopy().put("dialect", dialect);
        ArrayNode mappings = JSON.arrayNode();
        for (int i = 0; i < fields.size(); i++) {
            JsonNode field = fields.get(i);
            JsonNode column = plan.get("columns").get(i);
            assertEquals(11, column.size());
            for (String key : new String[]{"name", "type", "nullable"}) assertEquals(field.get(key), column.get(key));
            for (String key : new String[]{"generated", "defaultPresent", "autoIncrement", "unsigned"}) {
                assertEquals(JSON.booleanNode(false), column.get(key));
            }
            String name = field.get("name").asText();
            mappings.addObject().put("source", name).put("target", name);
        }
        EtlJdbcCompiler.validateRecordMappings(source, sink, mappings);
    }

    private static void assertColumn(ObjectNode plan, int index, int sqlType, String typeName, int precision, int scale) {
        JsonNode c = plan.get("columns").get(index);
        assertEquals(JSON.numberNode(sqlType), c.get("sqlType"));
        assertEquals(JSON.textNode(typeName), c.get("typeName"));
        assertEquals(JSON.numberNode(precision), c.get("precision"));
        assertEquals(JSON.numberNode(scale), c.get("scale"));
    }

    private static void fails(String error, String dialect, String namespace, String table, ArrayNode fields, JsonNode keys) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> EtlTargetDdl.plan(dialect, namespace, table, fields, keys));
        assertEquals(422, failure.getStatus());
        assertEquals(error, failure.getCode());
    }

    private static ArrayNode keys(String... names) {
        ArrayNode keys = JSON.arrayNode();
        for (String name : names) keys.add(name);
        return keys;
    }

    private static ObjectNode field(ArrayNode fields, String name, String type, boolean nullable) {
        return fields.addObject().put("name", name).put("type", type).put("nullable", nullable);
    }

    private static ArrayNode base() {
        ArrayNode fields = JSON.arrayNode();
        field(fields, "id", "INT64", false);
        return fields;
    }

    private static ArrayNode allFields() {
        ArrayNode fields = base();
        field(fields, "code", "STRING", false).put("maxLength", 36L);
        field(fields, "amount", "DECIMAL", true).put("precision", BigInteger.valueOf(18)).put("scale", 4L);
        field(fields, "flag", "BOOLEAN", false);
        field(fields, "payload", "BINARY", true).put("maxLength", 128L);
        field(fields, "day", "DATE", true);
        field(fields, "local_time", "TIME", true).put("fractionalSecondPrecision", 1);
        field(fields, "local_dt", "LOCAL_DATETIME", true).put("fractionalSecondPrecision", 3);
        field(fields, "observed", "INSTANT", false).put("fractionalSecondPrecision", 6);
        return fields;
    }
}
