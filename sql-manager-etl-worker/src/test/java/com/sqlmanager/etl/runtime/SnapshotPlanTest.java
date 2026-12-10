package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotPlanTest {
    @Test void mapsFrozenMetadataWithoutLosingDecimalOrUnsupportedColumns() throws Exception {
        WorkerStart start = WorkerStart.parse(start());
        SnapshotPlan plan = start.plan;
        assertEquals(JdbcDialect.MYSQL8, plan.jdbc.source().dialect());
        assertEquals("SourceDb", plan.jdbc.source().schema());
        assertEquals(JdbcDialect.POSTGRESQL16, plan.jdbc.target().dialect());
        assertEquals("public", plan.jdbc.target().schema());
        assertEquals(List.of("amount", "id"), plan.jdbc.mappings().stream().map(m -> m.source()).toList());
        assertEquals(List.of("total", "row_id"), plan.jdbc.mappings().stream().map(m -> m.target()).toList());
        assertEquals(30, plan.jdbc.source().columns().get(1).field().precision());
        assertEquals(8, plan.jdbc.source().columns().get(1).field().scale());
        assertEquals(38, plan.jdbc.target().columns().get(1).field().precision());
        assertEquals(10, plan.jdbc.target().columns().get(1).field().scale());
        assertNull(plan.jdbc.source().columns().get(2).field());
        assertEquals(ValueType.INT64, plan.jdbc.source().columns().get(0).field().type());
        assertNull(plan.jdbc.source().columns().get(0).field().precision());
        assertNull(plan.jdbc.source().columns().get(0).field().scale());
        assertEquals(8 * 1024 * 1024, plan.jdbc.budgets().maxBatchBytes());
        assertEquals(200, plan.jdbc.budgets().fetchSize());
        assertEquals("amount >= 1.2300", plan.source.whereCondition);
        assertEquals(plan.jdbc.source().recordSchema(), plan.jdbc.predicate().schema());
    }

    @Test void omittedOriginalDslDefaultsAreAllowedButPublishedBudgetsAreNeverDefaulted() throws Exception {
        ObjectNode frame = start();
        ObjectNode sinkConfig = (ObjectNode) frame.at("/snapshot/definition/nodes/2/config");
        for (String field : List.of("batchSize", "maxRows", "timeoutSeconds", "maxValueBytes", "writeMode")) sinkConfig.remove(field);
        assertNotNull(WorkerStart.parse(rehash(frame)));
        ((ObjectNode) frame.at("/snapshot/plan/budgets")).remove("maxRows");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }

    @Test void fetchSizeIsCappedAtTwoHundred() throws Exception {
        ObjectNode frame = start();
        ((ObjectNode) frame.at("/snapshot/definition/nodes/2/config")).put("batchSize", 500);
        ((ObjectNode) frame.at("/snapshot/plan/budgets")).put("batchSize", 500);
        assertEquals(200, WorkerStart.parse(rehash(frame)).plan.jdbc.budgets().fetchSize());
        ((ObjectNode) frame.at("/snapshot/definition/nodes/2/config")).put("batchSize", 7);
        ((ObjectNode) frame.at("/snapshot/plan/budgets")).put("batchSize", 7);
        assertEquals(7, WorkerStart.parse(rehash(frame)).plan.jdbc.budgets().fetchSize());
    }

    @Test void rejectsUnknownAndMissingFieldsAtEveryBoundary() {
        for (String pointer : List.of("/snapshot", "/snapshot/plan", "/snapshot/plan/source", "/snapshot/plan/sink",
                "/snapshot/plan/budgets", "/snapshot/plan/source/columns/0", "/snapshot/connections/0",
                "/snapshot/definition", "/snapshot/definition/nodes/0", "/snapshot/definition/nodes/0/config",
                "/snapshot/definition/edges/0", "/snapshot/plan/mappings/0")) {
            ObjectNode frame = start();
            ((ObjectNode) frame.at(pointer)).put("unexpected", true);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), pointer);
        }
        for (String field : List.of("catalog", "schema", "columns", "serverMajorVersion", "driverVersion", "whereCondition")) {
            ObjectNode frame = start();
            ((ObjectNode) frame.at("/snapshot/plan/source")).remove(field);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), field);
        }
    }

    @Test void rejectsCoercionNullMissingReferencesAndInconsistentMetadata() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> ((ObjectNode) f.at("/snapshot/plan/budgets")).put("maxRows", "10000"),
                f -> ((ObjectNode) f.at("/snapshot/plan/budgets")).putNull("batchSize"),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/0")).put("nullable", "false"),
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("serverMajorVersion", 9),
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("schema", "unexpected"),
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("dialect", "ORACLE"),
                f -> ((ObjectNode) f.at("/snapshot/connections/0")).put("credentialRef", "datasource:2"),
                f -> ((ObjectNode) f.at("/snapshot/connections/0")).put("configurationHash", "d4".repeat(32)),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0, WorkerJson.JSON.getNodeFactory().textNode("e5".repeat(32))),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/1")).put("scale", 31),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/0")).put("unsigned", true)
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = start(); change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void rejectsPlanThatNoLongerMatchesPublishedDefinition() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("nodeId", "wrong"),
                f -> ((ObjectNode) f.at("/snapshot/plan/source")).put("whereCondition", ""),
                f -> ((ObjectNode) f.at("/snapshot/plan/budgets")).put("dataSourceId", 1),
                f -> ((ObjectNode) f.at("/snapshot/plan/budgets")).put("schema", "other"),
                f -> ((ObjectNode) f.at("/snapshot/plan/budgets")).put("maxRows", 1),
                f -> ((ObjectNode) f.at("/snapshot/plan/mappings/0")).put("target", "row_id"),
                f -> ((ObjectNode) f.at("/snapshot/definition/edges/1")).put("target", "read"),
                f -> ((ObjectNode) f.at("/snapshot/definition/nodes/2/config")).put("writeMode", "UPSERT")
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = start(); change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void rejectsMappedGeneratedUnsupportedAndNarrowedColumnsBeforeConnecting() {
        List<Consumer<ObjectNode>> changes = List.of(
                f -> ((ObjectNode) f.at("/snapshot/plan/sink/columns/1")).put("generated", true),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/1")).put("type", "UNSUPPORTED"),
                f -> ((ObjectNode) f.at("/snapshot/plan/sink/columns/1")).put("precision", 20),
                f -> ((ObjectNode) f.at("/snapshot/plan/sink/columns/1")).put("scale", 7),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/1")).put("nullable", true),
                f -> ((ObjectNode) f.at("/snapshot/plan/source/columns/0")).put("sqlType", java.sql.Types.VARCHAR)
        );
        for (Consumer<ObjectNode> change : changes) {
            ObjectNode frame = start(); change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void crossDialectTemporalMappingsUseDeclaredFractionalPrecisionWithoutChangingRawScale() throws Exception {
        for (String type : List.of("TIME", "DATETIME", "TIMESTAMP")) {
            for (boolean sourceMysql : List.of(true, false)) {
                for (int digits : List.of(0, 1, 6)) {
                    ObjectNode frame = temporalFrame(sourceMysql, !sourceMysql, type, digits, 6);
                    SnapshotPlan plan = WorkerStart.parse(frame).plan;
                    assertEquals(sourceMysql ? 0 : digits, plan.jdbc.source().columns().get(1).scale());
                    assertEquals(sourceMysql ? 6 : 0, plan.jdbc.target().columns().get(1).scale());
                }
            }
        }
    }

    @Test void crossDialectAndMysqlTemporalNarrowingIsRejectedBeforeConnecting() {
        for (String type : List.of("TIME", "DATETIME", "TIMESTAMP")) {
            for (boolean[] dialects : List.of(new boolean[]{true, false}, new boolean[]{false, true}, new boolean[]{true, true})) {
                for (int digits : List.of(0, 3)) {
                    ObjectNode frame = temporalFrame(dialects[0], dialects[1], type, 6, digits);
                    assertThrows(IOException.class, () -> WorkerStart.parse(frame));
                }
            }
        }
    }

    private static ObjectNode temporalFrame(boolean sourceMysql, boolean sinkMysql, String mysqlType, int sourceDigits, int sinkDigits) {
        ObjectNode frame = start();
        ObjectNode source = temporalTable(sourceMysql, true, mysqlType, sourceDigits);
        ObjectNode sink = temporalTable(sinkMysql, false, mysqlType, sinkDigits);
        ObjectNode plan = (ObjectNode) frame.at("/snapshot/plan");
        plan.set("source", source); plan.set("sink", sink);
        ((ObjectNode) frame.at("/snapshot/definition/nodes/0/config")).put("schema", sourceMysql ? "SourceDb" : "public").put("whereCondition", "");
        ((ObjectNode) frame.at("/snapshot/definition/nodes/2/config")).put("schema", sinkMysql ? "SourceDb" : "public");
        ((ObjectNode) plan.get("budgets")).put("schema", sinkMysql ? "SourceDb" : "public");
        ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0, sink.get("tableIdentity"));
        ((ObjectNode) frame.at("/connections/0")).put("url", sourceMysql ? "jdbc:mysql://127.0.0.1/SourceDb" : "jdbc:postgresql://127.0.0.1/warehouse");
        ((ObjectNode) frame.at("/connections/1")).put("url", sinkMysql ? "jdbc:mysql://127.0.0.1/SourceDb" : "jdbc:postgresql://127.0.0.1/warehouse");
        return rehash(frame);
    }

    private static ObjectNode temporalTable(boolean mysql, boolean source, String mysqlType, int digits) {
        ObjectNode table = frozen(mysql, source ? "read" : "write", source ? 1 : 2,
                mysql ? "SourceDb" : "warehouse", mysql ? "" : "public", source ? "input_rows" : "output_rows", mysql ? MYSQL_ID : PG_ID);
        if (source) table.put("whereCondition", "");
        ArrayNode columns = (ArrayNode) table.get("columns");
        String id = source ? "id" : "row_id";
        column(columns, id, java.sql.Types.BIGINT, mysql ? "BIGINT" : "int8", 19, 0, false, "INT64");
        String logical = mysqlType.equals("TIME") ? "TIME" : mysqlType.equals("TIMESTAMP") ? "INSTANT" : "LOCAL_DATETIME";
        String typeName = mysql ? mysqlType : mysqlType.equals("TIME") ? "time" : mysqlType.equals("TIMESTAMP") ? "timestamptz" : "timestamp";
        int base = mysqlType.equals("TIME") ? 8 : 19;
        column(columns, source ? "amount" : "total", mysqlType.equals("TIME") ? java.sql.Types.TIME : java.sql.Types.TIMESTAMP,
                typeName, mysql ? digits == 0 ? base : base + 1 + digits : 35, mysql ? 0 : digits, false, logical);
        table.withArray("primaryKeys").add(id);
        return table;
    }

    @Test void predicateMustBeSupportedExpressionNotSqlScript() {
        for (String predicate : List.of("1=1; DELETE FROM output_rows", "id IN (SELECT id FROM output_rows)", "unknown = 1")) {
            ObjectNode frame = start();
            ((ObjectNode) frame.at("/snapshot/plan/source")).put("whereCondition", predicate);
            ((ObjectNode) frame.at("/snapshot/definition/nodes/0/config")).put("whereCondition", predicate);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void snapshotHashBindsTheExactDecimalAwareCanonicalSnapshot() throws Exception {
        ObjectNode frame = start();
        assertNotNull(WorkerStart.parse(frame));
        ((ObjectNode) frame.at("/snapshot/plan/source")).put("driverVersion", "tampered");
        assertThrows(IOException.class, () -> WorkerStart.parse(frame));
        assertNotNull(WorkerStart.parse(rehash(frame))); // Driver drift is then checked against a real connection.
    }

    @Test void optionalDefinitionParametersArrayIsAcceptedAndOtherUnknownKeysStillRejected() throws Exception {
        SnapshotPlan withoutParameters = WorkerStart.parse(start()).plan;
        assertNotNull(WorkerStart.parse(parameters(start(), definitionParameters())).plan);
        assertNotNull(WorkerStart.parse(parameters(start(), WorkerJson.JSON.createArrayNode())).plan);
        assertEquals(withoutParameters.jdbc.mappings(), WorkerStart.parse(parameters(start(), definitionParameters())).plan.jdbc.mappings());
        for (JsonNode invalid : nonArrayParameters()) {
            ObjectNode frame = parameters(start(), invalid);
            IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(frame), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = start();
        ((ObjectNode) unknown.at("/snapshot/definition")).put("parameterz", definitionParameters());
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown)));
    }

    @Test void toleratesDataSourceRefBindingsAndMirroredBudgetsWithoutResolvingThem() throws Exception {
        ObjectNode base = start();
        String source = bindingConfig(base, "read");
        String sink = bindingConfig(base, "write");

        SnapshotPlan plan = WorkerStart.parse(refBindings(base, source, sink, PLAN_BUDGETS)).plan;
        assertEquals(1L, plan.source.connectionId);
        assertEquals(2L, plan.sink.connectionId);
        assertEquals(200, plan.jdbc.budgets().batchSize());
        assertNotNull(WorkerStart.parse(start()).plan); // Legacy ID-only frames stay unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(source, sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(start(), source, sink, PLAN_BUDGETS);
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
        for (String pointer : List.of(source, sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(start(), source, sink, PLAN_BUDGETS);
            unknownBindingKey(pointer).accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), pointer);
        }
    }

    @Test void sourceAndSinkSameIdentityAreRejected() {
        ObjectNode frame = start();
        JsonNode sourceIdentity = frame.at("/snapshot/plan/source/tableIdentity");
        ((ObjectNode) frame.at("/snapshot/plan/sink")).set("tableIdentity", sourceIdentity);
        ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0, sourceIdentity);
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
    }
}
