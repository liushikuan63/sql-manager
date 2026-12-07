package com.sqlmanager.etl.connector.file;

import java.io.IOException;
import java.io.OutputStream;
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
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Private, bounded output under an operator-provisioned POSIX root. */
public final class TrustedFileOutput implements AutoCloseable {
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};
    private final List<DirectoryIdentity> directories;
    private final Path root;
    private final Path temporary;
    private final Path destination;
    private final Object fileKey;
    private final long serviceUid;
    private final long minimumBytes;
    private final long maxBytes;
    private final FileChannel channel;
    private final MessageDigest digest;
    private final OutputStream output;
    private long size;
    private boolean finished;
    private boolean publishAttempted;
    private boolean published;
    private boolean closed;

    private TrustedFileOutput(List<DirectoryIdentity> directories, Path root, Path temporary, Path destination,
                              Object fileKey, long serviceUid, long minimumBytes, long maxBytes, FileChannel channel,
                              MessageDigest digest) {
        this.directories = List.copyOf(directories);
        this.root = root;
        this.temporary = temporary;
        this.destination = destination;
        this.fileKey = fileKey;
        this.serviceUid = serviceUid;
        this.minimumBytes = minimumBytes;
        this.maxBytes = maxBytes;
        this.channel = channel;
        this.digest = digest;
        OutputStream channelOutput = Channels.newOutputStream(channel);
        this.output = new OutputStream() {
            @Override public void write(int value) throws IOException {
                byte[] one = {(byte) value};
                write(one, 0, 1);
            }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (closed || finished || published || bytes == null || offset < 0 || length < 0
                        || offset > bytes.length - length || length > maxBytes - size) throw unsafe();
                channelOutput.write(bytes, offset, length);
                digest.update(bytes, offset, length);
                size += length;
            }
            @Override public void flush() throws IOException {
                if (closed || published) throw unsafe();
                channelOutput.flush();
            }
        };
    }

    public static TrustedFileOutput create(Path root, String expectedStorageIdentity, String artifactId, long maxBytes)
            throws IOException {
        return create(root, expectedStorageIdentity, artifactId, maxBytes, FileOutputFormat.CSV);
    }

    public static TrustedFileOutput create(Path root, String expectedStorageIdentity, String artifactId, long maxBytes,
                                           FileOutputFormat format) throws IOException {
        CreationAttempt attempt = new CreationAttempt();
        try {
            if (root == null || !root.isAbsolute() || !root.equals(root.normalize())
                    || expectedStorageIdentity == null || !expectedStorageIdentity.matches("[0-9a-f]{64}")
                    || artifactId == null || !artifactId.matches("[0-9a-f]{64}")
                    || format == null || maxBytes < format.minimumBytes() || maxBytes > RecordFileLimits.MAX_BYTES) throw unsafe();
            long uid = serviceUid();
            Path canonicalRoot = root.toRealPath(NOFOLLOW);
            if (!root.equals(canonicalRoot)) throw unsafe();
            if (!expectedStorageIdentity.equals(hash(root.toString()))) throw unsafe();
            List<DirectoryIdentity> directories = directories(root, uid);
            Path destination = root.resolve(artifactId + format.extension());
            if (!root.equals(destination.getParent()) || Files.exists(destination, NOFOLLOW)) throw unsafe();
            Path temporary = root.resolve(".output-" + UUID.randomUUID());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Even an open that throws can have created a name. Absence of a returned
            // channel or a captured fileKey is not proof that no side effect occurred.
            attempt.started = true;
            FileChannel opened = FileChannel.open(temporary,
                    java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            attempt.opened = opened;
            BasicFileAttributes attrs = file(temporary, uid);
            if (attrs.size() != 0) throw unsafe();
            TrustedFileOutput result = new TrustedFileOutput(directories, root, temporary, destination,
                    attrs.fileKey(), uid, format.minimumBytes(), maxBytes, opened, digest);
            attempt.cleanup = result::discardUnpublished;
            result.verifyTemporary();
            return result;
        } catch (IOException | ReflectiveOperationException | NoSuchAlgorithmException | RuntimeException | LinkageError failure) {
            throw attempt.failure();
        }
    }

    public OutputStream outputStream() { return output; }

    public Metadata finish() throws IOException {
        if (finished || closed || published) throw unsafe();
        if (size < minimumBytes || size > maxBytes) throw unsafe();
        output.flush();
        channel.force(true);
        verifyTemporary();
        String actualHash = hashChannel();
        verifyTemporary();
        finished = true;
        return new Metadata(size, actualHash);
    }

    /** Publish exactly once without replacement; failure after this call begins is ambiguous. */
    public void publish() throws IOException {
        if (!finished || closed || publishAttempted || published) throw unsafe();
        publishAttempted = true;
        channel.close();
        closed = true;
        verifyTemporary();
        verifyDirectories(directories, root, serviceUid);
        Files.createLink(destination, temporary);
        verifyDirectories(directories, root, serviceUid);
        Files.delete(temporary);
        verifyDirectories(directories, root, serviceUid);
        verifyFile(destination, fileKey, size, serviceUid);
        forceDirectory(root);
        published = true;
    }

    /** Remove only this invocation's unpublished temporary file. Never removes a published name. */
    public boolean discardUnpublished() {
        if (publishAttempted || published) return false;
        try {
            if (!closed) {
                channel.close();
                closed = true;
            }
            verifyDirectories(directories, root, serviceUid);
            BasicFileAttributes attrs = Files.readAttributes(temporary, BasicFileAttributes.class, NOFOLLOW);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()
                    || !fileKey.equals(attrs.fileKey())) return false;
            Map<String, Object> unix = Files.readAttributes(temporary, "unix:nlink", NOFOLLOW);
            if (!(unix.get("nlink") instanceof Number links) || links.longValue() != 1) return false;
            Files.delete(temporary);
            verifyDirectories(directories, root, serviceUid);
            forceDirectory(root);
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    public boolean publishAttempted() { return publishAttempted; }

    @Override public void close() throws IOException {
        if (!closed) {
            closed = true;
            channel.close();
        }
    }

    private String hashChannel() throws IOException {
        try {
            MessageDigest check = MessageDigest.getInstance("SHA-256");
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            long position = 0;
            while (position < size) {
                buffer.clear();
                buffer.limit((int) Math.min(buffer.capacity(), size - position));
                int count = channel.read(buffer, position);
                if (count <= 0) throw unsafe();
                check.update(buffer.array(), 0, count);
                position += count;
            }
            if (channel.read(ByteBuffer.allocate(1), size) != -1) throw unsafe();
            String computed = HexFormat.of().formatHex(check.digest());
            String streamed = HexFormat.of().formatHex(digest.digest());
            if (!computed.equals(streamed)) throw unsafe();
            return computed;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void verifyTemporary() throws IOException {
        verifyDirectories(directories, root, serviceUid);
        verifyFile(temporary, fileKey, size, serviceUid);
        verifyDirectories(directories, root, serviceUid);
    }

    private static List<DirectoryIdentity> directories(Path root, long uid) throws IOException {
        List<DirectoryIdentity> result = new ArrayList<>();
        Path current = root.getRoot();
        if (current == null) throw unsafe();
        result.add(directory(current, current.equals(root), uid));
        for (Path part : root) {
            current = current.resolve(part);
            result.add(directory(current, current.equals(root), uid));
        }
        return List.copyOf(result);
    }

    private static void verifyDirectories(List<DirectoryIdentity> expected, Path root, long uid) throws IOException {
        for (DirectoryIdentity identity : expected) {
            DirectoryIdentity actual = directory(identity.path(), identity.path().equals(root), uid);
            if (!identity.fileKey().equals(actual.fileKey())) throw unsafe();
        }
    }

    private static DirectoryIdentity directory(Path path, boolean root, long uid) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (!before.isDirectory() || before.isSymbolicLink() || before.isOther()) throw unsafe();
        canonical(path);
        permissions(path, root, false, uid);
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (before.fileKey() == null || !before.fileKey().equals(after.fileKey()) || !after.isDirectory()) throw unsafe();
        return new DirectoryIdentity(path, before.fileKey());
    }

    private static BasicFileAttributes file(Path path, long uid) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) throw unsafe();
        canonical(path);
        permissions(path, false, true, uid);
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (attrs.fileKey() == null || !attrs.fileKey().equals(after.fileKey()) || after.size() != attrs.size()) throw unsafe();
        return after;
    }

    private static void verifyFile(Path path, Object key, long size, long uid) throws IOException {
        BasicFileAttributes attrs = file(path, uid);
        if (!key.equals(attrs.fileKey()) || attrs.size() != size) throw unsafe();
    }

    private static void canonical(Path path) throws IOException {
        if (!path.equals(path.toRealPath(NOFOLLOW))) throw unsafe();
    }

    private static void permissions(Path path, boolean root, boolean isFile, long uid) throws IOException {
        Map<String, Object> attributes = Files.readAttributes(path,
                isFile ? "unix:uid,mode,nlink" : "unix:uid,mode", NOFOLLOW);
        if (!(attributes.get("uid") instanceof Number owner) || !(attributes.get("mode") instanceof Number modeValue)) throw unsafe();
        long ownerUid = owner.longValue();
        int mode = modeValue.intValue();
        if (ownerUid != 0 && ownerUid != uid) throw unsafe();
        if ((mode & 0022) != 0 && (root || isFile || (mode & 01000) == 0)) throw unsafe();
        if (isFile && (!(attributes.get("nlink") instanceof Number links) || links.longValue() != 1)) throw unsafe();
    }

    private static void forceDirectory(Path root) throws IOException {
        try (FileChannel directory = FileChannel.open(root, StandardOpenOption.READ)) { directory.force(true); }
    }

    private static long serviceUid() throws ReflectiveOperationException, IOException {
        var views = FileSystems.getDefault().supportedFileAttributeViews();
        if (!"/".equals(FileSystems.getDefault().getSeparator()) || !views.contains("posix") || !views.contains("unix")) throw unsafe();
        Class<?> type = Class.forName("com.sun.security.auth.module.UnixSystem");
        Object account = type.getDeclaredConstructor().newInstance();
        Object result = type.getMethod("getUid").invoke(account);
        if (!(result instanceof Number number) || number.longValue() < 0) throw unsafe();
        return number.longValue();
    }

    private static String hash(String value) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Sanitized failure that retains whether creation/cleanup has an unproven side effect. */
    public static final class CreationFailure extends IOException {
        private final boolean cleanupUncertain;

        public CreationFailure(boolean cleanupUncertain) {
            super("FILE_OUTPUT_UNSAFE");
            this.cleanupUncertain = cleanupUncertain;
        }

        public boolean cleanupUncertain() { return cleanupUncertain; }
    }

    @FunctionalInterface interface Cleanup { boolean discard(); }

    /** Tracks the effect boundary independently of whether open/fileKey acquisition returned. */
    static final class CreationAttempt {
        boolean started;
        AutoCloseable opened;
        Cleanup cleanup;

        CreationFailure failure() {
            boolean verified = !started;
            if (started && cleanup != null) {
                try { verified = cleanup.discard(); }
                catch (RuntimeException | LinkageError ignored) { verified = false; }
            }
            if (!verified && opened != null) {
                try { opened.close(); } catch (Exception | LinkageError ignored) { /* Not a cleanup proof. */ }
            }
            return new CreationFailure(!verified);
        }
    }

    private static IOException unsafe() { return new IOException("FILE_OUTPUT_UNSAFE"); }
    private record DirectoryIdentity(Path path, Object fileKey) { }
    public record Metadata(long sizeBytes, String sha256) { }
}
