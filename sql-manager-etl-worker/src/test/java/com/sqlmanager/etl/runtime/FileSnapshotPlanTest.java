package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Types;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.*;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FileSnapshotPlanTest {
    @Test void parsesAllFormatsWithOnlySinkCredentialsAndNoSourceTableOrKey() throws Exception {
        for (FileRecordSource.Format format : FileRecordSource.Format.values()) {
            ObjectNode frame = fileStart();
            ((ObjectNode) frame.at("/snapshot/plan/source")).put("format", format.name());
            ((ObjectNode) frame.at("/snapshot/definition/nodes/0/config")).put("format", format.name());
            WorkerStart start = WorkerStart.parse(rehash(frame));
            assertNull(start.plan);
            assertNotNull(start.filePlan);
            assertEquals(Set.of(2L), start.connections.keySet());
            assertEquals(Set.of(2L), start.filePlan.connectionHashes.keySet());
            assertEquals(JdbcDialect.POSTGRESQL16, start.connections.get(2L).dialect);
            assertEquals(format, start.filePlan.format);
            assertEquals(2, start.filePlan.schema.size());
            assertEquals("amount", start.filePlan.records.mappings().get(0).source());
            assertEquals(List.of("row_id"), start.filePlan.sink.jdbc.primaryKey());
            assertEquals(10_000, start.filePlan.records.budgets().maxRows());
        }
        assertNotNull(WorkerStart.parse(start()).plan);
        assertNull(WorkerStart.parse(start()).filePlan);
    }

    @Test void sourceConstructionDoesNotOpenFilesAndDoesNotClampBudgetsToAssetSize() throws Exception {
        String root = Path.of(System.getProperty("java.io.tmpdir"), "missing-p2-" + UUID.randomUUID()).toAbsolutePath().normalize().toString();
        ObjectNode frame = fileFrame(start(), root, "[]", "JSON_ARRAY", defaultFields());
        WorkerStart start = WorkerStart.parse(frame);
        assertEquals(2, start.filePlan.sizeBytes);
        try (RecordSource ignored = start.filePlan.source(start.fileRoot, null, 0L)) {
            assertNotNull(ignored);
        }
    }

    @Test void protocolTwoFileChainIsDerivedFromEdgesAndBindsFrozenSteps() throws Exception {
        String root = Path.of(System.getProperty("java.io.tmpdir"), "chain-" + UUID.randomUUID()).toAbsolutePath().normalize().toString();
        ObjectNode frame = fileChainFrame(start(), root, "[{\"id\":1,\"amount\":1.2300}]", "JSON_ARRAY", defaultFields());
        WorkerStart parsed = WorkerStart.parse(frame);
        assertNull(parsed.plan);
        assertNotNull(parsed.filePlan);
        assertEquals(Set.of(2L), parsed.connections.keySet());
        assertEquals("row_id", parsed.filePlan.records.mappings().get(0).source());
        assertEquals("total", parsed.filePlan.records.mappings().get(1).source());

        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                f -> ((ObjectNode) f.at("/snapshot/plan/steps/0/config/mappings/0")).put("target", "forged"),
                f -> ((ObjectNode) f.at("/snapshot/plan/steps/1/outputFields/0")).put("name", "forged"),
                f -> ((ObjectNode) f.at("/snapshot/definition/edges/1")).put("target", "write"),
                f -> ((ObjectNode) f.get("snapshot")).put("protocolVersion", 1))) {
            ObjectNode bad = frame.deepCopy();
            mutation.accept(bad);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(bad)));
        }
    }

    @Test void acceptsOptionalDefinitionParametersArrayAndRejectsAnythingElse() throws Exception {
        assertNotNull(WorkerStart.parse(fileStart()).filePlan);
        assertEquals(2, WorkerStart.parse(parameters(fileStart(), definitionParameters())).filePlan.schema.size());
        assertEquals(2, WorkerStart.parse(parameters(fileStart(), WorkerJson.JSON.createArrayNode())).filePlan.schema.size());
        for (JsonNode invalid : nonArrayParameters()) {
            ObjectNode frame = parameters(fileStart(), invalid);
            IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(frame), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = fileStart();
        object(unknown, "/snapshot/definition").put("parameterz", definitionParameters());
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown)));
    }

    @Test void rejectsUnknownFieldsAtEveryNewObjectBoundary() {
        for (String path : List.of("", "/file", "/snapshot", "/snapshot/definition", "/snapshot/definition/nodes/0",
                "/snapshot/definition/nodes/0/config", "/snapshot/definition/nodes/1/config", "/snapshot/definition/nodes/2/config",
                "/snapshot/definition/edges/0", "/snapshot/plan", "/snapshot/plan/source", "/snapshot/plan/source/fields/0",
                "/snapshot/plan/sink", "/snapshot/plan/sink/columns/0", "/snapshot/plan/mappings/0", "/snapshot/plan/budgets",
                "/snapshot/connections/0", "/connections/0")) {
            reject(frame -> ((ObjectNode) frame.at(path)).put("unexpected", true));
        }
        reject(f -> mutateField(f, 0, field -> field.put("unexpected", true)));
    }

    @Test void rejectsVersionGraphBindingsAndInvalidDirections() {
        List<Consumer<ObjectNode>> mutations = List.of(
                f -> f.put("protocolVersion", 2),
                f -> object(f, "/snapshot").put("protocolVersion", 2),
                f -> object(f, "/snapshot/definition").put("protocolVersion", 2),
                f -> object(f, "/snapshot/definition/nodes/0").put("kind", "JDBC_SOURCE"),
                f -> object(f, "/snapshot/definition/nodes/0").put("id", "bad id"),
                f -> object(f, "/snapshot/definition/nodes/0").put("id", "map"),
                f -> object(f, "/snapshot/definition/nodes/1").put("kind", "FILE_SOURCE"),
                f -> ((ArrayNode) f.at("/snapshot/definition/nodes")).remove(1),
                f -> ((ArrayNode) f.at("/snapshot/definition/edges")).remove(1),
                f -> object(f, "/snapshot/definition/edges/1").put("id", "e1"),
                f -> object(f, "/snapshot/definition/edges/0").put("id", "bad id"),
                f -> object(f, "/snapshot/definition/edges/0").put("sourcePort", "in"),
                f -> object(f, "/snapshot/definition/edges/0").put("targetPort", "out"),
                f -> object(f, "/snapshot/definition/edges/1").put("source", "write").put("target", "map"),
                f -> object(f, "/snapshot/definition/edges/1").put("source", "read").put("target", "map"),
                f -> object(f, "/snapshot/definition/edges/1").put("target", "absent"),
                f -> object(f, "/snapshot/plan/source").put("nodeId", "map"),
                f -> object(f, "/snapshot/plan/sink").put("nodeId", "map"),
                f -> object(f, "/snapshot/definition/nodes/2/config").put("table", "other"),
                f -> object(f, "/snapshot/definition/nodes/2/config").put("schema", "other"),
                f -> object(f, "/snapshot/definition/nodes/2/config").put("dataSourceId", 3),
                f -> object(f, "/snapshot/plan/mappings/0").put("source", "id"));
        mutations.forEach(FileSnapshotPlanTest::reject);
    }

    @Test void rejectsAssetFormatSchemaAndBootstrapDrift() {
        for (String id : List.of(ASSET.toUpperCase(), "12345678-1234-4123-8123-123456789abc", "12345678-1234-8123-7123-123456789abc", "bad")) {
            reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("assetId", id));
            reject(f -> object(f, "/snapshot/plan/source").put("assetId", id));
            reject(f -> object(f, "/file").put("assetId", id));
        }
        for (String format : List.of("csv", "JSON", "XML", "")) {
            reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("format", format));
            reject(f -> object(f, "/snapshot/plan/source").put("format", format));
        }
        for (String hash : List.of("A".repeat(64), "a".repeat(63), "g".repeat(64))) {
            for (String path : List.of("/snapshot/plan/source", "/file")) {
                reject(f -> object(f, path).put("sha256", hash));
                reject(f -> object(f, path).put("storageIdentity", hash));
            }
        }
        for (long size : new long[]{0, -1, 67_108_865}) {
            reject(f -> object(f, "/snapshot/plan/source").put("sizeBytes", size));
            reject(f -> object(f, "/file").put("sizeBytes", size));
        }
        reject(f -> object(f, "/file").put("sizeBytes", 3));
        reject(f -> object(f, "/file").put("sha256", "0".repeat(64)));
        reject(f -> object(f, "/file").put("storageIdentity", "0".repeat(64)));
        reject(f -> object(f, "/file").put("root", "x".repeat(4097)));
        reject(f -> object(f, "/file").put("root", ""));
        reject(f -> f.remove("file"));
        reject(f -> object(f, "/snapshot/plan/source/fields/0").put("nullable", true));
        reject(f -> object(f, "/snapshot/plan/source").put("sizeBytes", "1"));
        reject(f -> object(f, "/snapshot/plan/source").put("sizeBytes", 1.5));
    }

    @Test void rejectsFieldNamesDuplicatesCountsTypesAndInapplicableProperties() {
        for (String name : List.of("", "\n", "a\u0000b", "x\ud800", "x😀", "x".repeat(129))) {
            reject(f -> mutateField(f, 0, field -> field.put("name", name)));
        }
        reject(f -> mutateField(f, 1, field -> field.put("name", "id")));
        reject(f -> mutateField(f, 0, field -> field.put("type", "FLOAT64")));
        reject(f -> mutateField(f, 0, field -> field.put("nullable", "false")));
        reject(f -> mutateField(f, 0, field -> field.remove("nullable")));
        for (String type : List.of("BOOLEAN", "INT64", "DATE")) {
            for (String extra : List.of("precision", "scale", "maxLength", "fractionalSecondPrecision")) {
                reject(f -> mutateField(f, 0, field -> field.put("type", type).put(extra, 1)));
            }
        }
        reject(f -> setFields(f, WorkerJson.JSON.createArrayNode()));
        reject(f -> {
            ArrayNode fields = defaultFields();
            for (int i = 2; i < 257; i++) fields.addObject().put("name", "extra" + i).put("type", "BOOLEAN").put("nullable", true);
            setFields(f, fields);
        });
        reject(f -> mutateField(f, 1, field -> field.remove("precision")));
        reject(f -> mutateField(f, 1, field -> field.put("precision", 1001)));
        reject(f -> mutateField(f, 1, field -> field.put("precision", 0)));
        reject(f -> mutateField(f, 1, field -> field.put("scale", -1)));
        reject(f -> mutateField(f, 1, field -> field.put("scale", 31)));
        reject(f -> mutateField(f, 1, field -> field.put("maxLength", 4)));
    }

    @Test void validatesEveryFieldTypeAndRequiredBoundWithoutCoercion() throws Exception {
        for (String type : List.of("BOOLEAN", "INT64", "DECIMAL", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ObjectNode frame = fileStart();
            ArrayNode fields = defaultFields();
            ObjectNode extra = fields.addObject().put("name", "extra").put("type", type).put("nullable", true);
            if (type.equals("DECIMAL")) extra.put("precision", 1000).put("scale", 1000);
            if (List.of("STRING", "BINARY").contains(type)) extra.put("maxLength", 1_048_576);
            if (List.of("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) extra.put("fractionalSecondPrecision", 9);
            setFields(frame, fields);
            assertEquals(3, WorkerStart.parse(rehash(frame)).filePlan.schema.size());
            String bound = extra.has("maxLength") ? "maxLength" : extra.has("fractionalSecondPrecision") ? "fractionalSecondPrecision" : null;
            if (bound != null) {
                for (int invalid : new int[]{-1, bound.equals("maxLength") ? 1_048_577 : 10}) {
                    ObjectNode bad = frame.deepCopy();
                    mutateField(bad, 2, field -> field.put(bound, invalid));
                    assertThrows(IOException.class, () -> WorkerStart.parse(rehash(bad)));
                }
                ObjectNode missing = frame.deepCopy();
                mutateField(missing, 2, field -> field.remove(bound));
                assertThrows(IOException.class, () -> WorkerStart.parse(rehash(missing)));
                ObjectNode coercion = frame.deepCopy();
                mutateField(coercion, 2, field -> field.put(bound, "1"));
                assertThrows(IOException.class, () -> WorkerStart.parse(rehash(coercion)));
                ObjectNode extraProperty = frame.deepCopy();
                mutateField(extraProperty, 2, field -> field.put("scale", 0));
                assertThrows(IOException.class, () -> WorkerStart.parse(rehash(extraProperty)));
            }
        }
        reject(f -> {
            ArrayNode fields = defaultFields();
            fields.addObject().put("name", "extra").put("type", "STRING").put("nullable", true).put("maxLength", 0);
            setFields(f, fields);
        });
    }

    @Test void keepsConnectionsTargetAndCredentialsExactAndRetainsLegacyRejection() {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                f -> object(f, "/snapshot/connections/0").put("id", 1),
                f -> object(f, "/snapshot/connections/0").put("credentialRef", "datasource:1"),
                f -> object(f, "/snapshot/connections/0").put("configurationHash", "0".repeat(64)),
                f -> ((ArrayNode) f.at("/snapshot/connections")).add(f.at("/snapshot/connections/0").deepCopy()),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0, WorkerJson.JSON.getNodeFactory().textNode("0".repeat(64))),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).add("0".repeat(64)),
                f -> object(f, "/connections/0").put("id", 1),
                f -> object(f, "/connections/0").put("url", "jdbc:mysql://localhost/db"),
                f -> object(f, "/connections/0").put("url", "jdbc:postgresql:"),
                f -> object(f, "/connections/0").put("url", "jdbc:postgresql://localhost/db\n"),
                f -> ((ArrayNode) f.get("connections")).add(f.at("/connections/0").deepCopy()),
                f -> ((ArrayNode) f.get("connections")).removeAll(),
                f -> f.put("generation", 0), f -> f.put("runId", "bad"), f -> f.put("nonce", "bad"),
                f -> object(f, "/snapshot").put("capabilityVersion", "file-jdbc-v2"))) reject(mutation);
        ObjectNode jdbc = start();
        jdbc.set("file", fileStart().get("file"));
        assertThrows(IOException.class, () -> WorkerStart.parse(jdbc));
        ObjectNode unknown = start();
        object(unknown, "/snapshot").put("capabilityVersion", "unknown");
        assertThrows(IOException.class, () -> WorkerStart.parse(rehash(unknown)));
        ObjectNode hashDrift = fileStart();
        hashDrift.put("snapshotHash", "0".repeat(64));
        assertThrows(IOException.class, () -> WorkerStart.parse(hashDrift));
    }

    @Test void budgetsRemainStrictAndBoundToSinkConfig() {
        for (String key : List.of("dataSourceId", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes")) {
            reject(f -> object(f, "/snapshot/plan/budgets").put(key, 0));
            reject(f -> object(f, "/snapshot/plan/budgets").put(key, "1"));
            reject(f -> object(f, "/snapshot/plan/budgets").remove(key));
        }
        reject(f -> object(f, "/snapshot/plan/budgets").put("batchSize", 501));
        reject(f -> object(f, "/snapshot/plan/budgets").put("maxRows", 100_001));
        reject(f -> object(f, "/snapshot/plan/budgets").put("timeoutSeconds", 601));
        reject(f -> object(f, "/snapshot/plan/budgets").put("maxValueBytes", 1_048_577));
        reject(f -> object(f, "/snapshot/plan/budgets").put("batchSize", 199));
        reject(f -> object(f, "/snapshot/plan/budgets").put("schema", "elsewhere"));
        reject(f -> object(f, "/snapshot/plan/budgets").put("table", "elsewhere"));
        reject(f -> object(f, "/snapshot/plan/budgets").put("writeMode", "UPSERT"));
        reject(f -> object(f, "/snapshot/definition/nodes/2/config").put("maxRows", 99));
    }

    @Test void forbidsNarrowingUnsignedGeneratedMissingKeysAndMissingRequiredColumns() throws Exception {
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("sqlType", Types.INTEGER).put("typeName", "int4").put("precision", 10));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("unsigned", true).put("typeName", "BIGINT UNSIGNED"));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("generated", true));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("type", "UNSUPPORTED"));
        reject(f -> mutateField(f, 0, field -> field.put("nullable", true)));
        reject(f -> object(f, "/snapshot/plan/sink/columns/1").put("scale", 7));
        reject(f -> object(f, "/snapshot/plan/sink/columns/1").put("precision", 31));
        reject(f -> mutateMappings(f, mappings -> mappings.remove(1)));
        reject(f -> mutateMappings(f, mappings -> ((ObjectNode) mappings.get(1)).put("source", "missing")));
        reject(f -> mutateMappings(f, mappings -> ((ObjectNode) mappings.get(1)).put("target", "missing")));
        reject(f -> mutateMappings(f, mappings -> mappings.add(mappings.get(0).deepCopy())));
        for (String exception : List.of("defaultPresent", "autoIncrement", "generated")) {
            ObjectNode frame = fileStart();
            ArrayNode columns = (ArrayNode) frame.at("/snapshot/plan/sink/columns");
            ObjectNode required = column(columns, "required", Types.BIGINT, "int8", 19, 0, false, "INT64");
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
            required.put(exception, true);
            assertNotNull(WorkerStart.parse(rehash(frame)).filePlan);
            object(frame, "/snapshot/plan/sink/columns/0").put(exception, true);
            mutateMappings(frame, mappings -> mappings.remove(1));
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
    }

    @Test void stringBinaryAndTemporalBoundsMatchRealMysqlAndPostgresqlMetadata() throws Exception {
        for (boolean mysql : new boolean[]{false, true}) {
            for (String type : List.of("BOOLEAN", "DATE", "STRING", "BINARY", "TIME", "LOCAL_DATETIME", "INSTANT")) {
                ObjectNode frame = typedFrame(type, mysql);
                WorkerStart parsed = WorkerStart.parse(rehash(frame));
                assertEquals(mysql ? JdbcDialect.MYSQL8 : JdbcDialect.POSTGRESQL16, parsed.connections.get(2L).dialect);
                if (type.equals("BOOLEAN")) object(frame, "/snapshot/plan/sink/columns/1").put("precision", 2);
                else if (type.equals("DATE")) {
                    if (mysql) object(frame, "/snapshot/plan/sink/columns/1").put("typeName", "year");
                    else object(frame, "/snapshot/plan/sink/columns/1").put("sqlType", Types.TIMESTAMP);
                } else mutateField(frame, 1, field -> field.put(List.of("STRING", "BINARY").contains(type) ? "maxLength" : "fractionalSecondPrecision", 7));
                assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
            }
        }
    }

    @Test void toleratesDataSourceRefSinkBindingAndMirroredBudgets() throws Exception {
        ObjectNode base = fileStart();
        String sink = bindingConfig(base, "write");

        WorkerStart parsed = WorkerStart.parse(refBindings(base, sink, PLAN_BUDGETS));
        assertNotNull(parsed.filePlan);
        assertNull(parsed.plan);
        assertEquals(2L, parsed.filePlan.sink.connectionId);
        assertEquals(10_000, parsed.filePlan.records.budgets().maxRows());
        assertNotNull(WorkerStart.parse(fileStart()).filePlan); // Legacy ID-only frame stays unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(fileStart(), sink, PLAN_BUDGETS);
            change.accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        }
        for (String pointer : List.of(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(fileStart(), sink, PLAN_BUDGETS);
            unknownBindingKey(pointer).accept(frame);
            assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)), pointer);
        }
    }

    private static ObjectNode typedFrame(String type, boolean mysql) {
        ObjectNode frame = fileStart();
        ObjectNode sink = frozen(mysql, "write", 2, "warehouse", mysql ? "" : "public", "output_rows", mysql ? MYSQL_ID : PG_ID);
        ArrayNode columns = (ArrayNode) sink.get("columns");
        column(columns, "row_id", Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
        int sql = switch (type) { case "BOOLEAN" -> Types.BOOLEAN; case "DATE" -> Types.DATE; case "STRING" -> Types.VARCHAR; case "BINARY" -> Types.VARBINARY; case "TIME" -> Types.TIME; default -> Types.TIMESTAMP; };
        String typeName = switch (type) { case "BOOLEAN" -> "bool"; case "DATE" -> "date"; case "STRING" -> "varchar"; case "BINARY" -> "bytea"; case "TIME" -> "time"; case "LOCAL_DATETIME" -> mysql ? "datetime" : "timestamp"; default -> mysql ? "timestamp" : "timestamptz"; };
        int precision = type.equals("BOOLEAN") ? 1 : type.equals("DATE") ? 10 : List.of("STRING", "BINARY").contains(type) ? 6 : mysql ? (type.equals("TIME") ? 8 : 19) + 1 + 6 : 35;
        int scale = mysql || List.of("BOOLEAN", "DATE", "STRING", "BINARY").contains(type) ? 0 : 6;
        column(columns, "total", sql, typeName, precision, scale, false, type);
        sink.withArray("primaryKeys").add("row_id");
        object(frame, "/snapshot/plan").set("sink", sink);
        object(frame, "/snapshot/definition/nodes/2/config").put("schema", mysql ? "warehouse" : "public");
        object(frame, "/snapshot/plan/budgets").put("schema", mysql ? "warehouse" : "public");
        ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0, sink.get("tableIdentity"));
        object(frame, "/connections/0").put("url", mysql ? "jdbc:mysql://localhost/warehouse" : "jdbc:postgresql://localhost/warehouse");
        mutateField(frame, 1, field -> {
            field.removeAll();
            field.put("name", "amount").put("type", type).put("nullable", false);
            if (List.of("STRING", "BINARY").contains(type)) field.put("maxLength", 6);
            if (List.of("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) field.put("fractionalSecondPrecision", 6);
        });
        return frame;
    }

    private static void setFields(ObjectNode frame, ArrayNode fields) {
        object(frame, "/snapshot/plan/source").set("fields", fields.deepCopy());
        object(frame, "/snapshot/definition/nodes/0/config").set("fields", fields.deepCopy());
    }

    private static ObjectNode object(ObjectNode frame, String path) { return (ObjectNode) frame.at(path); }

    private static void reject(Consumer<ObjectNode> mutation) {
        ObjectNode frame = fileStart();
        mutation.accept(frame);
        IOException failure = assertThrows(IOException.class, () -> WorkerStart.parse(rehash(frame)));
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
    }
}
