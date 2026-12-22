package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;

/**
 * Private REJECT storage domain. This verifies physical bytes, actual typed envelopes/row counts
 * and their frozen budgets; it does not re-evaluate ASSERT or prove source EOF.
 * Filesystem durability is independent of the later SQL transaction and is never rolled back
 * by deleting a published sidecar. Runtime admission and download authorization are separate.
 */
@Component
final class EtlRejectArtifactStore {
    static final int METADATA_BYTES = EtlRejectArtifactContract.MAX_BYTES + 1024;
    private final String configuredRoot;
    private final EtlRejectPageCache pages = new EtlRejectPageCache();

    EtlRejectArtifactStore(@Value("${sql-manager.etl.artifacts.root:}") String configuredRoot) {
        this.configuredRoot = configuredRoot;
    }

    /** Called before any stage file exists; one root reservation covers both roles. */
    void checkReady(JsonNode snapshot) {
        EtlRejectSnapshotContract.validateSnapshot(snapshot);
        EtlFileRoot root = boundRoot(snapshot.path("plan").path("reject").path("storageIdentity").asText());
        try {
            if (EtlRejectSnapshotContract.jdbc(snapshot.path("capabilityVersion").asText())) {
                // A JDBC primary has no staged file. Only the reject set and its sidecar use this root.
                long bytes = snapshot.at("/plan/reject/budget/maxBytes").longValue();
                EtlArtifactStore.capacity(root, Math.max(2L * bytes, bytes + 2L * METADATA_BYTES), 3);
                return;
            }
            EtlArtifactStore.capacity(root, jointPeakBytes(snapshot.at("/plan/budgets/maxBytes").longValue(),
                    snapshot.at("/plan/reject/budget/maxBytes").longValue(),
                    EtlArtifactStore.METADATA_BYTES, METADATA_BYTES), 5);
        } catch (IOException failure) { throw unavailable(); }
    }

    static long jointPeakBytes(long main, long reject, long mainMetadata, long rejectMetadata) {
        try {
            if (main < 1 || reject < 1 || mainMetadata < 1 || rejectMetadata < 1) throw unavailable();
            long rejectPublish = Math.addExact(main, Math.multiplyExact(2L, reject));
            long rejectConfirm = Math.addExact(Math.addExact(main, reject), Math.multiplyExact(2L, rejectMetadata));
            long mainPublish = Math.addExact(Math.addExact(Math.multiplyExact(2L, main), reject), rejectMetadata);
            long mainConfirm = Math.addExact(Math.addExact(Math.addExact(main, reject), rejectMetadata),
                    Math.multiplyExact(2L, mainMetadata));
            return Math.max(Math.max(rejectPublish, rejectConfirm), Math.max(mainPublish, mainConfirm));
        } catch (ArithmeticException failure) { throw unavailable(); }
    }

    /** Pins actual root identity, not merely its pathname hash. Only the owning store mints permits. */
    Authority authorize(EtlRejectArtifactContract.Plan plan, ObjectNode descriptor) {
        ObjectNode candidate = EtlRejectArtifactContract.descriptor(descriptor, plan);
        EtlFileRoot root = boundRoot(plan.identity().path("storageIdentity").textValue());
        if (Files.exists(dataPath(root, candidate), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(sidecarPath(root, candidate), LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        try {
            // At this phase both sealed temp files already exist. Only the reject data hard link
            // is an additional entry; adding the entire readiness reservation would double charge.
            EtlArtifactStore.capacity(root, plan.budget().get("maxBytes").longValue(), 1);
            return new Authority(this, root, plan.storageBindingHash(), candidate);
        } catch (IOException failure) { throw unavailable(); }
    }

    ObjectNode confirm(Authority authority, EtlRejectArtifactContract.Plan plan, ObjectNode descriptor) {
        EtlFileRoot root = authorized(authority, plan, descriptor);
        ObjectNode expected = metadata(plan, descriptor);
        Path temporary = null;
        try (FileChannel ignored = verifiedData(root, plan, expected.get("artifact"))) {
            Path destination = sidecarPath(root, descriptor);
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                if (!same(expected, readMetadata(root, destination))) throw unavailable();
                EtlArtifactStore.forceDirectory(root);
                return descriptor.deepCopy();
            }
            EtlArtifactStore.capacity(root, 2L * METADATA_BYTES, 2);
            byte[] bytes = EtlGraphContract.canonical(expected).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (bytes.length > METADATA_BYTES) throw unavailable();
            temporary = root.path().resolve(".reject-confirm-" + UUID.randomUUID());
            try (FileChannel channel = FileChannel.open(temporary,
                    new HashSet<java.nio.file.OpenOption>(Arrays.asList(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                root.verifyFile(temporary);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            root.verify();
            Files.createLink(destination, temporary);
            Files.delete(temporary);
            temporary = null;
            root.verifyFile(destination);
            EtlArtifactStore.forceDirectory(root);
            if (!same(expected, readMetadata(root, destination))) throw unavailable();
            return descriptor.deepCopy();
        } catch (IOException | RuntimeException failure) { throw unavailable(); }
        finally {
            if (temporary != null) {
                try { root.verifyFile(temporary); Files.delete(temporary); }
                catch (IOException | RuntimeException ignored) { /* Leftovers remain charged. Never delete a final name. */ }
            }
        }
    }

    ObjectNode inspect(EtlRejectArtifactContract.Plan plan, String artifactId) {
        if (!plan.identity().path("artifactId").asText().equals(artifactId)) throw unavailable();
        EtlFileRoot root = boundRoot(plan.identity().path("storageIdentity").asText());
        try {
            ObjectNode found = readMetadata(root, root.path().resolve(artifactId + ".reject-confirmed"));
            ObjectNode descriptor = EtlRejectArtifactContract.descriptor(found.get("artifact"), plan);
            if (!same(metadata(plan, descriptor), found)) throw unavailable();
            try (FileChannel ignored = verifiedData(root, plan, descriptor)) { return descriptor; }
        } catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    /** Internal byte access only. The future role access service must separately authorize callers. */
    InputStream open(EtlRejectArtifactContract.Plan plan, ObjectNode descriptor) {
        ObjectNode found = inspect(plan, descriptor.path("artifactId").asText());
        if (!same(found, descriptor)) throw unavailable();
        EtlFileRoot root = boundRoot(plan.identity().path("storageIdentity").asText());
        try { return Channels.newInputStream(verifiedData(root, plan, found)); }
        catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    /** A cache hit never substitutes for the independent confirmation, private-root checks or page integrity. */
    InputStream openPage(EtlRejectArtifactContract.Plan plan, ObjectNode descriptor, int afterLine, int limit) {
        EtlFileRoot root = boundRoot(plan.identity().path("storageIdentity").asText());
        try {
            ObjectNode expected = metadata(plan, descriptor);
            if (!same(expected, readMetadata(root, sidecarPath(root, descriptor)))) throw unavailable();
            Path path = dataPath(root, descriptor);
            root.verifyFile(path);
            BasicFileAttributes before = EtlArtifactStore.attributes(path);
            if (before.size() != descriptor.path("sizeBytes").longValue()) throw unavailable();
            EtlRejectPageCache.Version version = version(path, before);
            try (FileChannel input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                byte[] page = pages.read(input, plan, descriptor, version, afterLine, limit);
                EtlArtifactStore.unchanged(root, path, before);
                if (!version.same(version(path, EtlArtifactStore.attributes(path)))) throw unavailable();
                return new ByteArrayInputStream(page);
            }
        } catch (IOException | RuntimeException failure) { throw unavailable(); }
    }

    private static EtlRejectPageCache.Version version(Path path, BasicFileAttributes attributes) throws IOException {
        return new EtlRejectPageCache.Version(attributes.fileKey(), attributes.lastModifiedTime(),
                (FileTime) Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS));
    }

    private EtlFileRoot authorized(Authority authority, EtlRejectArtifactContract.Plan plan, JsonNode descriptor) {
        if (authority == null || authority.owner != this || !authority.planHash.equals(plan.storageBindingHash())
                || !same(authority.candidate, descriptor)) throw unavailable();
        authority.root.verify();
        if (!authority.root.storageIdentity().equals(plan.identity().path("storageIdentity").asText())) throw unavailable();
        return authority.root;
    }

    private EtlFileRoot boundRoot(String identity) {
        if (!"/".equals(FileSystems.getDefault().getSeparator())
                || !FileSystems.getDefault().supportedFileAttributeViews().containsAll(Arrays.asList("posix", "unix"))) {
            throw new EtlFlowException("ETL_FILE_OUTPUT_HOST_UNSUPPORTED", 503);
        }
        EtlFileRoot root = EtlFileRoot.open(configuredRoot);
        if (!root.storageIdentity().equals(identity)) throw unavailable();
        return root;
    }

    private static ObjectNode metadata(EtlRejectArtifactContract.Plan plan, JsonNode descriptor) {
        ObjectNode result = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1)
                .put("planHash", plan.storageBindingHash());
        result.set("artifact", EtlRejectArtifactContract.descriptor(descriptor, plan));
        return result;
    }

    private static ObjectNode readMetadata(EtlFileRoot root, Path path) throws IOException {
        root.verifyFile(path);
        BasicFileAttributes before = EtlArtifactStore.attributes(path);
        if (before.size() < 1 || before.size() > METADATA_BYTES) throw unavailable();
        byte[] raw = new byte[(int) before.size()];
        try (FileChannel input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(raw);
            while (buffer.hasRemaining()) if (input.read(buffer) < 0) throw unavailable();
            if (input.read(ByteBuffer.allocate(1)) != -1) throw unavailable();
            EtlArtifactStore.unchanged(root, path, before);
        }
        ObjectNode value = EtlGraphContract.readObject(new ByteArrayInputStream(raw), METADATA_BYTES);
        EtlGraphContract.fields(value, "schemaVersion", "planHash", "artifact");
        if (value.size() != 3 || EtlGraphContract.integer(value, "schemaVersion", 1, 1) != 1) throw unavailable();
        return value;
    }

    private static FileChannel verifiedData(EtlFileRoot root, EtlRejectArtifactContract.Plan plan, JsonNode candidate) throws IOException {
        ObjectNode descriptor = EtlRejectArtifactContract.descriptor(candidate, plan);
        Path path = dataPath(root, descriptor);
        root.verifyFile(path);
        BasicFileAttributes before = EtlArtifactStore.attributes(path);
        if (before.size() != descriptor.path("sizeBytes").longValue()
                || before.size() > plan.budget().get("maxBytes").longValue()) throw unavailable();
        FileChannel input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            EtlRejectContentVerifier.verify(input, plan, descriptor);
            EtlArtifactStore.unchanged(root, path, before);
            input.position(0);
            return input;
        } catch (Exception failure) {
            input.close();
            throw unavailable();
        }
    }

    private static Path dataPath(EtlFileRoot root, JsonNode descriptor) {
        return root.path().resolve(descriptor.path("artifactId").asText() + ".ndjson");
    }
    private static Path sidecarPath(EtlFileRoot root, JsonNode descriptor) {
        return root.path().resolve(descriptor.path("artifactId").asText() + ".reject-confirmed");
    }
    private static boolean same(JsonNode left, JsonNode right) {
        return left != null && right != null && EtlGraphContract.canonical(left).toString().equals(EtlGraphContract.canonical(right).toString());
    }
    static final class Authority {
        private final EtlRejectArtifactStore owner;
        private final EtlFileRoot root;
        private final String planHash;
        private final ObjectNode candidate;
        private Authority(EtlRejectArtifactStore owner, EtlFileRoot root, String planHash, ObjectNode candidate) {
            this.owner = owner; this.root = root; this.planHash = planHash;
            this.candidate = candidate.deepCopy();
        }
    }
    private static EtlFlowException unavailable() { return new EtlFlowException("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409); }
}
