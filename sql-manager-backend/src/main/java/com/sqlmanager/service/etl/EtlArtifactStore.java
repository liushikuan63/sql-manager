package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Server-confirmed run artifacts, in an operator-provisioned root distinct from uploaded assets. */
@Component
public class EtlArtifactStore {
    static final int METADATA_BYTES = 4096;
    static final long MAX_STORE_BYTES = 512L * 1024 * 1024;
    static final int MAX_ENTRIES = 256;
    private final String configuredRoot;

    public EtlArtifactStore(@Value("${sql-manager.etl.artifacts.root:}") String configuredRoot) {
        this.configuredRoot = configuredRoot;
    }

    String storageIdentity() { return root().storageIdentity(); }

    String rootPath() { return root().path().toString(); }

    void checkReady(JsonNode snapshot) {
        EtlFileOutputContract.validateSnapshot(snapshot);
        EtlFileRoot root = boundRoot(snapshot);
        try { outputCapacity(root, snapshot); }
        catch (IOException unsafe) { throw unavailable(); }
    }

    ObjectNode bootstrap(JsonNode snapshot, String runId, long generation, String hash) {
        EtlFileOutputContract.validateSnapshot(snapshot);
        EtlFileRoot root = boundRoot(snapshot);
        try { outputCapacity(root, snapshot); }
        catch (IOException unsafe) { throw unavailable(); }
        String nodeId = snapshot.path("plan").path("sink").path("nodeId").textValue();
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("root", root.path().toString()).put("storageIdentity", root.storageIdentity())
                .put("artifactId", EtlFileOutputContract.artifactId(runId, generation, hash, nodeId));
    }

    /** Dedicated bridge: the strict REJECT snapshot is never passed through the legacy executor. */
    ObjectNode bootstrapRejectPrimary(JsonNode snapshot, String runId, long generation, String hash) {
        EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, runId, generation, hash);
        EtlFileRoot root = boundRoot(snapshot);
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("root", root.path().toString()).put("storageIdentity", root.storageIdentity())
                .put("artifactId", plan.identity().path("mainArtifactId").textValue());
    }

    ObjectNode confirmRejectPrimary(JsonNode snapshot, String runId, long generation, String hash, JsonNode descriptor) {
        EtlRejectSnapshotContract.derive(snapshot, runId, generation, hash);
        ObjectNode expected = metadata(snapshot, runId, generation, hash, descriptor, EtlArtifactFormat.NDJSON);
        return confirm(expected, boundRoot(snapshot));
    }

    /** Called before the successful run transition and its ACK; failures leave COMMITTING unresolved. */
    ObjectNode confirm(JsonNode snapshot, String runId, long generation, String hash, JsonNode descriptor) {
        ObjectNode expected = metadata(snapshot, runId, generation, hash, descriptor);
        return confirm(expected, boundRoot(snapshot));
    }

    /** Confirms a single FILE_SINK branch artifact inside a file-dag-v7 multi-sink snapshot. */
    ObjectNode confirmDagFileSink(JsonNode snapshot, String runId, long generation, String hash,
                                  String sinkNodeId, JsonNode descriptor) {
        if (snapshot == null || !EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(snapshot.path("capabilityVersion").asText())
                || sinkNodeId == null || sinkNodeId.isEmpty() || descriptor == null || !descriptor.isObject()
                || descriptor.size() != 6 || generation < 1
                || !hash.equals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()))) {
            throw unavailable();
        }
        JsonNode sink = null;
        for (JsonNode entry : snapshot.path("plan").path("sinks")) {
            if ("FILE_SINK".equals(entry.path("kind").asText()) && sinkNodeId.equals(entry.path("nodeId").asText())) {
                sink = entry;
                break;
            }
        }
        if (sink == null) throw unavailable();
        EtlArtifactFormat format = EtlArtifactFormat.fromName(sink.path("format").asText());
        EtlFileOutputContract.descriptor(descriptor, format);
        String artifactId = EtlFileOutputContract.artifactId(runId, generation, hash, sinkNodeId);
        if (!artifactId.equals(descriptor.path("artifactId").asText())
                || !sinkNodeId.equals(descriptor.path("nodeId").asText())
                || !format.name().equals(descriptor.path("format").asText())) {
            throw unavailable();
        }
        EtlFileOutputContract.lowerHash(descriptor, "sha256");
        EtlGraphContract.integer(descriptor, "sizeBytes", format.minimumBytes(), sink.path("budgets").path("maxBytes").longValue());
        EtlGraphContract.integer(descriptor, "rowCount", 0, sink.path("budgets").path("maxRows").longValue());
        String storageIdentity = sink.path("storageIdentity").asText();
        EtlFileRoot root = root();
        if (!root.storageIdentity().equals(storageIdentity)) throw unavailable();
        ObjectNode expected = project(descriptor);
        expected.put("runId", runId).put("generation", generation).put("snapshotHash", hash)
                .put("storageIdentity", storageIdentity);
        return confirm(expected, root);
    }

    private ObjectNode confirm(ObjectNode expected, EtlFileRoot root) {
        Path temporary = null;
        try (FileChannel ignored = verifiedData(root, expected)) {
            Path destination = root.path().resolve(expected.get("artifactId").textValue() + ".confirmed");
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                if (!sameMetadata(expected, readMetadata(root, destination))) throw unavailable();
                forceDirectory(root);
                return expected;
            }
            // The hard-link publication temporarily keeps both the metadata temp and final name.
            capacity(root, 2L * METADATA_BYTES, 2);
            byte[] bytes = EtlGraphContract.canonical(expected).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (bytes.length > METADATA_BYTES) throw unavailable();
            temporary = root.path().resolve(".confirm-" + UUID.randomUUID());
            try (FileChannel channel = FileChannel.open(temporary,
                    new HashSet<java.nio.file.OpenOption>(Arrays.asList(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                root.verifyFile(temporary);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            root.verify();
            // ATOMIC_MOVE may replace an existing target. A hard-link publication is explicitly no-clobber.
            Files.createLink(destination, temporary);
            Files.delete(temporary);
            temporary = null;
            root.verifyFile(destination);
            forceDirectory(root);
            if (!sameMetadata(expected, readMetadata(root, destination))) throw unavailable();
            return expected;
        } catch (IOException | RuntimeException failure) {
            throw unavailable();
        } finally {
            if (temporary != null) {
                try { root.verifyFile(temporary); Files.delete(temporary); }
                catch (IOException | RuntimeException ignored) { /* Count leftovers; never delete a published artifact. */ }
            }
        }
    }

    ObjectNode inspect(JsonNode snapshot, String runId, long generation, String hash, String artifactId) {
        id(artifactId);
        EtlFileRoot root = boundRoot(snapshot);
        try {
            ObjectNode found = readMetadata(root, root.path().resolve(artifactId + ".confirmed"));
            ObjectNode expected = metadata(snapshot, runId, generation, hash, project(found));
            if (!sameMetadata(expected, found)) throw unavailable();
            try (FileChannel ignored = verifiedData(root, found)) { return found; }
        } catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    /** Read bridge for the exact selected capability. The legacy format contract stays closed. */
    ObjectNode inspectRejectPrimary(JsonNode snapshot, String runId, long generation, String hash, String artifactId) {
        rejectPrimaryPlan(snapshot, runId, generation, hash, artifactId);
        EtlFileRoot root = boundRoot(snapshot);
        try {
            ObjectNode found = readMetadata(root, root.path().resolve(artifactId + ".confirmed"));
            ObjectNode expected = metadata(snapshot, runId, generation, hash, project(found), EtlArtifactFormat.NDJSON);
            if (!sameMetadata(expected, found)) throw unavailable();
            try (FileChannel ignored = verifiedData(root, found)) { return found; }
        } catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    /** Recheck the durable PRIMARY sidecar, then return the same handle whose bytes were verified. */
    InputStream openRejectPrimary(JsonNode snapshot, ObjectNode metadata) {
        if (metadata == null || !metadata.path("generation").isIntegralNumber()
                || !metadata.path("generation").canConvertToLong()) throw unavailable();
        String runId = metadata.path("runId").asText();
        long generation = metadata.path("generation").longValue();
        String hash = metadata.path("snapshotHash").asText();
        String artifactId = metadata.path("artifactId").asText();
        ObjectNode found = inspectRejectPrimary(snapshot, runId, generation, hash, artifactId);
        if (!sameMetadata(found, metadata)) throw unavailable();
        EtlFileRoot root = boundRoot(snapshot);
        try { return Channels.newInputStream(verifiedData(root, found)); }
        catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    private static void rejectPrimaryPlan(JsonNode snapshot, String runId, long generation, String hash, String artifactId) {
        try {
            EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, runId, generation, hash);
            if (!plan.identity().path("mainArtifactId").asText().equals(artifactId)) throw unavailable();
        } catch (RuntimeException invalid) { throw unavailable(); }
    }

    InputStream open(JsonNode snapshot, ObjectNode metadata) {
        EtlArtifactFormat format = EtlFileOutputContract.format(snapshot);
        EtlFileOutputContract.descriptor(project(metadata), format);
        if (!snapshot.at("/plan/sink/storageIdentity").asText().equals(metadata.path("storageIdentity").asText())) throw unavailable();
        EtlFileRoot root = boundRoot(snapshot);
        try { return Channels.newInputStream(verifiedData(root, metadata)); }
        catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    static ObjectNode publicView(JsonNode metadata) { return project(metadata); }

    private static ObjectNode project(JsonNode value) {
        ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (String name : new String[]{"artifactId", "nodeId", "format", "sizeBytes", "sha256", "rowCount"}) {
            if (!value.has(name)) throw unavailable();
            result.set(name, value.get(name).deepCopy());
        }
        return result;
    }

    private static ObjectNode metadata(JsonNode snapshot, String runId, long generation, String hash, JsonNode descriptor) {
        EtlArtifactFormat format = EtlFileOutputContract.format(snapshot);
        return metadata(snapshot, runId, generation, hash, descriptor, format);
    }

    private static ObjectNode metadata(JsonNode snapshot, String runId, long generation, String hash,
                                       JsonNode descriptor, EtlArtifactFormat format) {
        EtlFileOutputContract.descriptor(descriptor, format);
        if (descriptor.size() != 6 || generation < 1 || !hash.equals(EtlJdbcCompiler.hash(EtlGraphContract.canonical(snapshot).toString()))) throw unavailable();
        JsonNode sink = snapshot.path("plan").path("sink");
        String nodeId = sink.path("nodeId").textValue();
        String artifactId = EtlFileOutputContract.artifactId(runId, generation, hash, nodeId);
        if (!artifactId.equals(descriptor.path("artifactId").asText()) || !nodeId.equals(descriptor.path("nodeId").asText())
                || !format.name().equals(descriptor.path("format").asText())) throw unavailable();
        EtlFileOutputContract.lowerHash(descriptor, "sha256");
        EtlGraphContract.integer(descriptor, "sizeBytes", format.minimumBytes(), snapshot.path("plan").path("budgets").path("maxBytes").longValue());
        EtlGraphContract.integer(descriptor, "rowCount", 0, snapshot.path("plan").path("budgets").path("maxRows").longValue());
        ObjectNode result = project(descriptor);
        result.put("runId", runId).put("generation", generation).put("snapshotHash", hash)
                .put("storageIdentity", sink.path("storageIdentity").textValue());
        return result;
    }

    private EtlFileRoot boundRoot(JsonNode snapshot) {
        EtlFileRoot root = root();
        if (!root.storageIdentity().equals(snapshot.path("plan").path("sink").path("storageIdentity").asText())) throw unavailable();
        return root;
    }

    private EtlFileRoot root() {
        Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
        if (!"/".equals(FileSystems.getDefault().getSeparator()) || !views.contains("posix") || !views.contains("unix")) {
            throw new EtlFlowException("ETL_FILE_OUTPUT_HOST_UNSUPPORTED", 503);
        }
        return EtlFileRoot.open(configuredRoot);
    }

    private static ObjectNode readMetadata(EtlFileRoot root, Path path) throws IOException {
        root.verifyFile(path);
        BasicFileAttributes before = attributes(path);
        if (before.size() < 1 || before.size() > METADATA_BYTES) throw unavailable();
        byte[] bytes = new byte[(int) before.size()];
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw unavailable();
            if (channel.read(ByteBuffer.allocate(1)) != -1) throw unavailable();
            unchanged(root, path, before);
        }
        return EtlGraphContract.readObject(new ByteArrayInputStream(bytes));
    }

    private static FileChannel verifiedData(EtlFileRoot root, JsonNode metadata) throws IOException {
        String artifactId = metadata.path("artifactId").asText();
        id(artifactId);
        EtlArtifactFormat format = EtlArtifactFormat.fromName(metadata.path("format").asText());
        Path path = root.path().resolve(artifactId + format.extension());
        root.verifyFile(path);
        BasicFileAttributes before = attributes(path);
        if (before.size() != metadata.path("sizeBytes").longValue() || before.size() < format.minimumBytes()
                || before.size() > EtlFileOutputContract.MAX_BYTES) throw unavailable();
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            long count = 0;
            while (channel.read(buffer) != -1) {
                int size = buffer.position();
                count += size;
                if (count > before.size()) throw unavailable();
                digest.update(buffer.array(), 0, size);
                buffer.clear();
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            if (count != before.size() || !hex.toString().equals(metadata.path("sha256").asText())) throw unavailable();
            unchanged(root, path, before);
            channel.position(0);
            return channel;
        } catch (Exception failure) {
            channel.close();
            throw unavailable();
        }
    }

    static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static void unchanged(EtlFileRoot root, Path path, BasicFileAttributes before) throws IOException {
        root.verifyFile(path);
        BasicFileAttributes after = attributes(path);
        if (before.fileKey() == null || !before.fileKey().equals(after.fileKey()) || before.size() != after.size()) throw unavailable();
    }

    static void forceDirectory(EtlFileRoot root) throws IOException {
        root.verify();
        try (FileChannel directory = FileChannel.open(root.path(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { directory.force(true); }
        root.verify();
    }

    private static void outputCapacity(EtlFileRoot root, JsonNode snapshot) throws IOException {
        long maxBytes = snapshot.path("plan").path("budgets").path("maxBytes").longValue();
        // Quota charges every directory entry, including transient hard links. The root target
        // reservation serializes writers; this is a readiness check, not a second reservation.
        long peakBytes = Math.max(2 * maxBytes, maxBytes + 2L * METADATA_BYTES);
        capacity(root, peakBytes, 3);
    }

    static void capacity(EtlFileRoot root, long additionalBytes, int additionalEntries) throws IOException {
        if (additionalBytes < 1 || additionalBytes > MAX_STORE_BYTES || additionalEntries < 1
                || additionalEntries > MAX_ENTRIES) throw unavailable();
        long total = 0;
        int entries = 0;
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root.path())) {
            for (Path file : files) {
                if (++entries > MAX_ENTRIES) throw unavailable();
                BasicFileAttributes attrs = attributes(file);
                if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) throw unavailable();
                String name = file.getFileName().toString();
                if (!(name.matches("[0-9a-f]{64}\\.(csv|json|ndjson|confirmed|reject-confirmed)")
                        || name.matches("\\.(confirm|output|reject-confirm)-[0-9a-f-]{36}"))) {
                    throw unavailable();
                }
                root.verifyFile(file);
                if (attrs.size() < 0 || attrs.size() > MAX_STORE_BYTES - total) throw unavailable();
                total += attrs.size();
                unchanged(root, file, attrs);
            }
        }
        checkCapacity(total, entries, additionalBytes, additionalEntries);
        root.verify();
    }

    /** Counts bytes per directory entry, so a transient hard link is charged twice, not ignored. */
    static void checkCapacity(long total, int entries, long additionalBytes, int additionalEntries) {
        if (total < 0 || total > MAX_STORE_BYTES || entries < 0 || entries > MAX_ENTRIES
                || additionalBytes < 1 || additionalBytes > MAX_STORE_BYTES
                || additionalEntries < 1 || additionalEntries > MAX_ENTRIES
                || entries > MAX_ENTRIES - additionalEntries || additionalBytes > MAX_STORE_BYTES - total) throw unavailable();
    }

    private static boolean sameMetadata(JsonNode expected, JsonNode actual) {
        return EtlChainPlanner.same(expected, actual);
    }

    private static void id(String id) { if (id == null || !id.matches("[0-9a-f]{64}")) throw new EtlFlowException("ETL_ARTIFACT_ID_INVALID", 400); }
    private static EtlFlowException unavailable() { return new EtlFlowException("ETL_ARTIFACT_UNAVAILABLE", 409); }
}
