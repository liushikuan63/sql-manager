package com.sqlmanager.service.etl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.OpenOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class EtlFileStore {
    public static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_STORE_BYTES = 512L * 1024 * 1024;
    private static final int MAX_ASSETS = 128;
    private static final int MAGIC = 0x45544631;
    private final String configuredRoot;
    private final ReentrantLock uploading = new ReentrantLock();

    public EtlFileStore(@Value("${sql-manager.etl.files.root:}") String configuredRoot) {
        this.configuredRoot = configuredRoot;
    }

    public Map<String, Object> put(long actor, String requestKey, long sizeBytes,
                                    String sha256, InputStream input) {
        if (actor < 1) throw failure("ETL_AUTH_REQUIRED", 401);
        String assetId = assetId(actor, requestKey);
        if (sizeBytes < 1 || sizeBytes > MAX_FILE_BYTES) throw failure("ETL_FILE_SIZE_INVALID", 413);
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) throw failure("ETL_FILE_DIGEST_INVALID", 400);
        if (!uploading.tryLock()) throw failure("ETL_FILE_UPLOAD_BUSY", 429);
        try { return upload(actor, assetId, sizeBytes, sha256, input); }
        finally { uploading.unlock(); }
    }

    private Map<String, Object> upload(long actor, String assetId, long sizeBytes,
                                       String sha256, InputStream input) {
        EtlFileRoot root = root();
        Path data = root.path().resolve(assetId + ".blob");
        Path metadata = root.path().resolve(assetId + ".meta");
        Path manifest = null;
        boolean ownsData = false;
        boolean published = false;
        long started = System.nanoTime();
        try {
            Asset existing = null;
            if (Files.exists(metadata, LinkOption.NOFOLLOW_LINKS)) {
                existing = read(root, assetId);
                if (existing.owner != actor || existing.size != sizeBytes || !existing.hash.equals(sha256)) {
                    throw failure("ETL_FILE_ID_CONFLICT", 409);
                }
                verifyData(root, assetId, existing.size);
            } else {
                if (Files.exists(data, LinkOption.NOFOLLOW_LINKS)) throw failure("ETL_FILE_INCOMPLETE", 409);
                capacity(root, sizeBytes);
            }
            MessageDigest digest = digest();
            long count = 0;
            try (FileChannel channel = existing == null ? newPrivateFile(data) : null) {
                ownsData = channel != null;
                if (channel != null) root.verifyFile(data);
                OutputStream output = channel == null ? null : Channels.newOutputStream(channel);
                byte[] buffer = new byte[8192];
                while (true) {
                    deadline(started);
                    int length = input.read(buffer, 0, (int) Math.min(buffer.length, sizeBytes - count + 1));
                    deadline(started);
                    if (length < 0) break;
                    if (length == 0) throw failure("ETL_FILE_READ_FAILED", 422);
                    count += length;
                    if (count > sizeBytes) throw failure("ETL_FILE_SIZE_MISMATCH", 422);
                    digest.update(buffer, 0, length);
                    if (output != null) output.write(buffer, 0, length);
                }
                if (count != sizeBytes) throw failure("ETL_FILE_SIZE_MISMATCH", 422);
                if (!hex(digest.digest()).equals(sha256)) throw failure("ETL_FILE_DIGEST_MISMATCH", 422);
                root.verify();
                if (channel != null) channel.force(true);
            }
            if (existing != null) return existing.publicView(assetId, root.storageIdentity());
            manifest = Files.createTempFile(root.path(), ".upload-", "", privatePermissions());
            root.verifyFile(manifest);
            try (FileChannel channel = FileChannel.open(manifest, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                DataOutputStream output = new DataOutputStream(Channels.newOutputStream(channel));
                output.writeInt(MAGIC);
                output.writeLong(actor);
                output.writeLong(sizeBytes);
                output.write(unhex(sha256));
                output.flush();
                channel.force(true);
            }
            root.verify();
            // Linking the fully closed manifest publishes without replacing an existing leaf.
            Files.createLink(metadata, manifest);
            published = true;
            root.verify();
            Files.delete(manifest);
            manifest = null;
            root.verifyFile(metadata);
            return new Asset(actor, sizeBytes, sha256).publicView(assetId, root.storageIdentity());
        } catch (EtlFlowException safe) {
            throw safe;
        } catch (IOException | RuntimeException unsafe) {
            throw failure("ETL_FILE_STORAGE_UNAVAILABLE", 503);
        } finally {
            removeTemporary(root, manifest);
            if (ownsData && !published) removeTemporary(root, data);
        }
    }

    public Map<String, Object> inspect(String assetId) {
        validateId(assetId);
        EtlFileRoot root = root();
        try {
            Asset asset = read(root, assetId);
            verifyData(root, assetId, asset.size);
            return asset.publicView(assetId, root.storageIdentity());
        } catch (EtlFlowException safe) {
            throw safe;
        } catch (IOException | RuntimeException unsafe) {
            throw failure("ETL_FILE_STORAGE_UNAVAILABLE", 503);
        }
    }

    public Map<String, Object> inspectUpload(long actor, String requestKey) {
        if (actor < 1) throw failure("ETL_AUTH_REQUIRED", 401);
        return inspect(assetId(actor, requestKey));
    }

    public Map<String, Object> bootstrap(String assetId, long sizeBytes, String sha256, String storageIdentity) {
        Map<String, Object> asset = inspect(assetId);
        EtlFileRoot root = root();
        if (!Long.valueOf(sizeBytes).equals(asset.get("sizeBytes")) || !sha256.equals(asset.get("sha256"))
                || !storageIdentity.equals(asset.get("storageIdentity")) || !storageIdentity.equals(root.storageIdentity())) {
            throw failure("ETL_FILE_CHANGED", 409);
        }
        Map<String, Object> bootstrap = new LinkedHashMap<>(asset);
        bootstrap.put("root", root.path().toString());
        return bootstrap;
    }

    private EtlFileRoot root() { return EtlFileRoot.open(configuredRoot); }

    private static FileChannel newPrivateFile(Path file) throws IOException {
        java.util.Set<OpenOption> options = new java.util.HashSet<>();
        options.add(StandardOpenOption.CREATE_NEW);
        options.add(StandardOpenOption.WRITE);
        options.add(LinkOption.NOFOLLOW_LINKS);
        return FileChannel.open(file, options, privatePermissions());
    }

    private static FileAttribute<java.util.Set<PosixFilePermission>> privatePermissions() {
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    }

    private static Asset read(EtlFileRoot root, String assetId) throws IOException {
        Path path = root.path().resolve(assetId + ".meta");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw failure("ETL_FILE_NOT_FOUND", 404);
        root.verifyFile(path);
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() != 52) throw failure("ETL_FILE_INCOMPLETE", 409);
        try (InputStream stream = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            DataInputStream input = new DataInputStream(stream);
            if (input.readInt() != MAGIC) throw failure("ETL_FILE_INCOMPLETE", 409);
            long owner = input.readLong();
            long size = input.readLong();
            byte[] hash = new byte[32];
            input.readFully(hash);
            if (owner < 1 || size < 1 || size > MAX_FILE_BYTES || input.read() != -1) throw failure("ETL_FILE_INCOMPLETE", 409);
            root.verify();
            return new Asset(owner, size, hex(hash));
        }
    }

    private static void verifyData(EtlFileRoot root, String id, long expectedSize) throws IOException {
        Path data = root.path().resolve(id + ".blob");
        root.verifyFile(data);
        BasicFileAttributes attrs = Files.readAttributes(data, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() != expectedSize) throw failure("ETL_FILE_CHANGED", 409);
        root.verify();
    }

    private static void capacity(EtlFileRoot root, long additionalBytes) throws IOException {
        long total = 0;
        int assets = 0;
        int entries = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(root.path())) {
            for (Path file : files) {
                if (++entries > MAX_ASSETS * 3 + 4) throw failure("ETL_FILE_STORE_FULL", 507);
                BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) throw failure("ETL_FILE_ROOT_UNSAFE", 503);
                String name = file.getFileName().toString();
                if (!name.matches("[0-9a-f-]{36}\\.(blob|meta)") && !name.matches("\\.upload-[A-Za-z0-9-]{1,80}")) {
                    throw failure("ETL_FILE_ROOT_UNSAFE", 503);
                }
                total += attrs.size();
                if (name.endsWith(".blob")) assets++;
                if (total > MAX_STORE_BYTES) throw failure("ETL_FILE_STORE_FULL", 507);
            }
        }
        if (assets >= MAX_ASSETS || additionalBytes + 52 > MAX_STORE_BYTES - total) throw failure("ETL_FILE_STORE_FULL", 507);
        root.verify();
    }

    private static void removeTemporary(EtlFileRoot root, Path file) {
        if (file == null) return;
        try { root.verify(); Files.deleteIfExists(file); }
        catch (IOException | RuntimeException ignored) { /* Unpublished leftovers still count against the store quota. */ }
    }

    private static String assetId(long actor, String requestKey) {
        if (requestKey == null || !requestKey.matches("[A-Za-z0-9_.:-]{1,128}")) throw failure("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        byte[] bytes = digest().digest(("etl-file-v1\n" + actor + "\n" + requestKey).getBytes(StandardCharsets.UTF_8));
        bytes[6] = (byte) ((bytes[6] & 15) | 0x80);
        bytes[8] = (byte) ((bytes[8] & 63) | 0x80);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong()).toString();
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw failure("ETL_FILE_ID_INVALID", 400);
        }
    }

    private static void deadline(long started) {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() - started > TimeUnit.SECONDS.toNanos(120)) {
            throw failure("ETL_FILE_UPLOAD_TIMEOUT", 408);
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String hex(byte[] bytes) {
        char[] alphabet = "0123456789abcdef".toCharArray();
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) value.append(alphabet[(b & 255) >>> 4]).append(alphabet[b & 15]);
        return value.toString();
    }

    private static byte[] unhex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return result;
    }

    private static EtlFlowException failure(String code, int status) { return new EtlFlowException(code, status); }

    private static final class Asset {
        final long owner;
        final long size;
        final String hash;
        Asset(long owner, long size, String hash) { this.owner = owner; this.size = size; this.hash = hash; }
        Map<String, Object> publicView(String id, String storageIdentity) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("assetId", id);
            result.put("sizeBytes", size);
            result.put("sha256", hash);
            result.put("storageIdentity", storageIdentity);
            return result;
        }
    }
}
