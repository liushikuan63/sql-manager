package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** EXP-11D: the frozen v6 snapshot shape, without any database or file dependency. */
class MultiSinkDagTest {
    @Test
    void twoAndThreeSinkSnapshotsParseWithAscendingSinkOrderAndOneConnection() throws Exception {
        FileDagSnapshotPlan plan = FileDagSnapshotPlan.parse(snapshot(2));
        assertTrue(plan.multiSink());
        assertNull(plan.sink);
        assertEquals(Set.of("write_a", "write_b"), plan.sinks.keySet());
        assertEquals(Set.of(2L), plan.connectionHashes.keySet());
        assertEquals(Set.of("read_a"), plan.roots(files()).keySet());
        // Each sink owns an independent write plan over its own projected subgraph.
        assertNotSame(plan.sink("write_a").records, plan.sink("write_b").records);
        assertEquals("write_a", plan.sink("write_a").table.nodeId);
        assertEquals("write_b", plan.sink("write_b").table.nodeId);
        assertNotEquals(plan.sink("write_a").table.tableIdentity, plan.sink("write_b").table.tableIdentity);

        FileDagSnapshotPlan three = FileDagSnapshotPlan.parse(snapshot(3));
        assertEquals(List.of("write_a", "write_b", "write_c"), List.copyOf(three.sinks.keySet()));
        assertEquals(3, three.sinks.size());
    }

    @TestFactory
    Stream<DynamicTest> rejectsMislabelledShapesOrderTargetsAndConnections() {
        List<Consumer<ObjectNode>> changes = List.of(
                s -> s.put("capabilityVersion", "file-dag-v5"),
                s -> s.put("capabilityVersion", "file-dag-v4"),
                s -> ((ObjectNode) s.at("/plan")).putObject("sink"),
                s -> ((ObjectNode) s.at("/plan")).putArray("outputFields"),
                s -> ((ObjectNode) s.at("/plan")).putObject("budgets"),
                s -> ((ArrayNode) s.at("/plan/sinks")).remove(1),
                s -> swap((ArrayNode) s.at("/plan/sinks")),
                s -> ((ArrayNode) s.at("/plan/sinks")).remove(0),
                s -> ((ArrayNode) s.get("targetKeys")).remove(1),
                s -> ((ArrayNode) s.get("targetKeys")).set(0, repeat('f')),
                s -> ((ArrayNode) s.get("connections")).addObject().put("id", 9)
                        .put("configurationHash", repeat('c')).put("credentialRef", "datasource:9"),
                s -> ((ObjectNode) s.at("/plan/sinks/0")).put("connectionId", 9),
                s -> ((ObjectNode) s.at("/plan/sinks/0/budgets")).put("maxRows", 1),
                s -> ((ObjectNode) s.at("/plan/sinks/0")).put("extra", true),
                s -> ((ObjectNode) s.at("/plan/sinks/0/outputFields/0")).put("name", "changed"),
                s -> ((ObjectNode) s.at("/plan/sinks/1/mappings/0")).put("source", "other"),
                s -> ((ArrayNode) s.at("/plan/sinks/0/primaryKeys")).set(0, "other"),
                s -> ((ArrayNode) s.at("/plan/steps")).remove(0));
        return IntStream.range(0, changes.size()).mapToObj(index -> DynamicTest.dynamicTest("multi_parse_" + index, () -> {
            ObjectNode snapshot = snapshot(2);
            changes.get(index).accept(snapshot);
            assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot), "mutation " + index);
        }));
    }

    private static void swap(ArrayNode sinks) {
        var first = sinks.get(0).deepCopy();
        var second = sinks.get(1).deepCopy();
        sinks.set(0, second);
        sinks.set(1, first);
    }

    static ObjectNode snapshot(int sinks) {
        ObjectNode snapshot = WorkerJson.JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", "file-dag-v6");
        ObjectNode definition = snapshot.putObject("definition").put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "12345678-1234-8123-8123-123456789abc").put("format", "JSON_ARRAY")
                .set("fields", fields.deepCopy());
        ObjectNode project = nodes.addObject().put("id", "project").put("kind", "MAP").putObject("config");
        project.putArray("mappings").addObject().put("source", "id").put("target", "id");
        for (int index = 0; index < sinks; index++) {
            String suffix = suffix(index);
            nodes.addObject().put("id", "write_" + suffix).put("kind", "JDBC_SINK").putObject("config")
                    .put("dataSourceId", 2).put("schema", "PUBLIC").put("table", "OUT" + suffix.toUpperCase())
                    .put("batchSize", 200).put("maxRows", 10000).put("timeoutSeconds", 300).put("maxValueBytes", 65536)
                    .put("writeMode", "INSERT");
        }
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e0").put("source", "read_a").put("sourcePort", "out")
                .put("target", "project").put("targetPort", "in");
        for (int index = 0; index < sinks; index++) {
            edges.addObject().put("id", "e" + (index + 1)).put("source", "project").put("sourcePort", "out")
                    .put("target", "write_" + suffix(index)).put("targetPort", "in");
        }
        ObjectNode plan = snapshot.putObject("plan");
        plan.putArray("sources").addObject().put("nodeId", "read_a")
                .put("assetId", "12345678-1234-8123-8123-123456789abc").put("sizeBytes", 100)
                .put("sha256", repeat('a')).put("storageIdentity", repeat('b')).put("format", "JSON_ARRAY")
                .set("fields", fields.deepCopy());
        ObjectNode step = plan.putArray("steps").addObject().put("nodeId", "project").put("kind", "MAP");
        step.set("config", project.deepCopy());
        step.set("inputFields", fields.deepCopy());
        step.set("outputFields", fields.deepCopy());
        ArrayNode declared = plan.putArray("sinks");
        for (int index = 0; index < sinks; index++) {
            String suffix = suffix(index);
            ObjectNode sink = declared.addObject().put("nodeId", "write_" + suffix).put("connectionId", 2)
                    .put("configurationHash", repeat('c')).put("dialect", "POSTGRESQL").put("catalog", "warehouse")
                    .put("schema", "PUBLIC").put("table", "OUT" + suffix.toUpperCase())
                    .put("tableIdentity", repeat((char) ('d' + index))).put("serverIdentity", repeat('e'))
                    .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1")
                    .put("serverMajorVersion", 16);
            ArrayNode columns = sink.putArray("columns");
            columns.addObject().put("name", "id").put("sqlType", java.sql.Types.BIGINT).put("typeName", "int8")
                    .put("precision", 19).put("scale", 0).put("nullable", false).put("autoIncrement", false)
                    .put("generated", false).put("defaultPresent", false).put("unsigned", false).put("type", "INT64");
            sink.putArray("primaryKeys").add("id");
            sink.set("outputFields", fields.deepCopy());
            sink.putArray("mappings").addObject().put("source", "id").put("target", "id");
            sink.set("budgets", nodes.get(2 + index).get("config").deepCopy());
        }
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", repeat('c'))
                .put("credentialRef", "datasource:2");
        ArrayNode targets = snapshot.putArray("targetKeys");
        for (int index = 0; index < sinks; index++) targets.add(repeat((char) ('d' + index)));
        return snapshot;
    }

    private static String suffix(int index) {
        return String.valueOf((char) ('a' + index));
    }

    static ArrayNode files() {
        ArrayNode files = WorkerJson.JSON.createArrayNode();
        files.addObject().put("nodeId", "read_a").set("file", fileEntry());
        return files;
    }

    static ObjectNode fileEntry() {
        return WorkerJson.JSON.createObjectNode().put("root", "/tmp/dag-a")
                .put("assetId", "12345678-1234-8123-8123-123456789abc").put("sizeBytes", 100)
                .put("sha256", repeat('a')).put("storageIdentity", repeat('b'));
    }

    static String repeat(char value) {
        char[] chars = new char[64];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }
}
