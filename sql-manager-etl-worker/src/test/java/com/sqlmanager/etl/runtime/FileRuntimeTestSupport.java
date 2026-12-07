package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class FileRuntimeTestSupport {
    static final String ASSET = "12345678-1234-8123-8123-123456789abc";

    private FileRuntimeTestSupport() { }

    static ObjectNode fileStart() {
        return fileFrame(start(), Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().toString(),
                "[{\"id\":1,\"amount\":1.2300}]", "JSON_ARRAY", defaultFields());
    }

    static ObjectNode fileChainFrame(ObjectNode frame, String root, String content, String format, ArrayNode fields) {
        frame = fileFrame(frame, root, content, format, fields);
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("protocolVersion", 2).put("capabilityVersion", "file-chain-v1");
        ObjectNode definition = (ObjectNode) snapshot.get("definition");
        definition.put("protocolVersion", 2);
        ArrayNode nodes = (ArrayNode) definition.get("nodes");
        ObjectNode source = ((ObjectNode) nodes.get(0)).deepCopy();
        ObjectNode sink = ((ObjectNode) nodes.get(2)).deepCopy();
        ObjectNode mapConfig = WorkerJson.JSON.createObjectNode();
        ArrayNode projections = mapConfig.putArray("mappings");
        projections.addObject().put("source", "id").put("target", "row_id");
        projections.addObject().put("source", "amount").put("target", "total");
        ObjectNode map = WorkerJson.JSON.createObjectNode().put("id", "project").put("kind", "MAP");
        map.set("config", mapConfig);
        ObjectNode filterConfig = WorkerJson.JSON.createObjectNode();
        filterConfig.putObject("predicate").put("op", "GE").put("field", "row_id").put("value", 2);
        ObjectNode filter = WorkerJson.JSON.createObjectNode().put("id", "filter").put("kind", "FILTER");
        filter.set("config", filterConfig);
        nodes.removeAll();
        nodes.add(sink); nodes.add(filter); nodes.add(map); nodes.add(source);
        ArrayNode edges = (ArrayNode) definition.get("edges");
        edges.removeAll();
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "project").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "project").put("sourcePort", "out").put("target", "filter").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "filter").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        ArrayNode sourceFields = (ArrayNode) snapshot.at("/plan/source/fields");
        ArrayNode outputFields = WorkerJson.JSON.createArrayNode();
        ObjectNode rowIdField = ((ObjectNode) sourceFields.get(0)).deepCopy();
        rowIdField.put("name", "row_id");
        outputFields.add(rowIdField);
        ObjectNode totalField = ((ObjectNode) sourceFields.get(1)).deepCopy();
        totalField.put("name", "total");
        outputFields.add(totalField);
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ArrayNode steps = plan.putArray("steps");
        ObjectNode mapStep = steps.addObject().put("nodeId", "project").put("kind", "MAP");
        mapStep.set("config", mapConfig.deepCopy()); mapStep.set("inputFields", sourceFields.deepCopy()); mapStep.set("outputFields", outputFields.deepCopy());
        ObjectNode filterStep = steps.addObject().put("nodeId", "filter").put("kind", "FILTER");
        filterStep.set("config", filterConfig.deepCopy()); filterStep.set("inputFields", outputFields.deepCopy()); filterStep.set("outputFields", outputFields.deepCopy());
        plan.set("outputFields", outputFields);
        ArrayNode mappings = plan.putArray("mappings");
        mappings.addObject().put("source", "row_id").put("target", "row_id");
        mappings.addObject().put("source", "total").put("target", "total");
        return rehash(frame);
    }

    static ArrayNode defaultFields() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 30).put("scale", 8);
        return fields;
    }

    static ObjectNode fileFrame(ObjectNode frame, String root, String content, String format, ArrayNode fields) {
        ObjectNode snapshot = (ObjectNode) frame.get("snapshot");
        snapshot.put("capabilityVersion", "file-jdbc-v1");
        ObjectNode fileNode = (ObjectNode) frame.at("/snapshot/definition/nodes/0");
        fileNode.put("kind", "FILE_SOURCE");
        ObjectNode config = fileNode.putObject("config").put("assetId", ASSET).put("format", format);
        config.set("fields", fields.deepCopy());
        ObjectNode source = ((ObjectNode) snapshot.get("plan")).putObject("source")
                .put("nodeId", fileNode.get("id").textValue()).put("assetId", ASSET)
                .put("sizeBytes", content.getBytes(StandardCharsets.UTF_8).length)
                .put("sha256", WorkerJson.hash(content)).put("storageIdentity", WorkerJson.hash(root)).put("format", format);
        source.set("fields", fields.deepCopy());
        ((ArrayNode) snapshot.get("connections")).remove(0);
        ((ArrayNode) frame.get("connections")).remove(0);
        frame.putObject("file").put("root", root).put("assetId", ASSET)
                .put("sizeBytes", source.get("sizeBytes").longValue()).put("sha256", source.get("sha256").textValue())
                .put("storageIdentity", source.get("storageIdentity").textValue());
        return rehash(frame);
    }

    static void mutateField(ObjectNode frame, int index, Consumer<ObjectNode> change) {
        change.accept((ObjectNode) frame.at("/snapshot/plan/source/fields/" + index));
        ((ObjectNode) frame.at("/snapshot/definition/nodes/0/config")).set("fields", frame.at("/snapshot/plan/source/fields").deepCopy());
    }

    static void mutateMappings(ObjectNode frame, Consumer<ArrayNode> change) {
        ArrayNode mappings = (ArrayNode) frame.at("/snapshot/plan/mappings");
        change.accept(mappings);
        ((ObjectNode) frame.at("/snapshot/definition/nodes/1/config")).set("mappings", mappings.deepCopy());
    }

    static Path posixRoot(Path temporary) throws IOException {
        assumeTrue(FileSystems.getDefault().getSeparator().equals("/"), "POSIX file source only");
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().containsAll(Set.of("posix", "unix")), "native POSIX identity required");
        assumeTrue(Files.readAttributes(temporary, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey() != null,
                "native fileKey required");
        return Files.createTempDirectory(temporary, "assets-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath();
    }

    static void writeAsset(Path root, String content) throws IOException {
        Path path = root.resolve(ASSET + ".blob");
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
