package com.sqlmanager.etl.connector.file;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class TrustedFileAsset implements AutoCloseable {
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};
    private final List<DirectoryIdentity> directories;
    private final Path root;
    private final Path file;
    private final Object fileKey;
    private final long size;
    private final long serviceUid;
    private final FileChannel channel;
    private final InputStream input;
    private boolean invalid;
    private boolean closed;
    private IOException closeFailure;

    private TrustedFileAsset(List<DirectoryIdentity> directories, Path root, Path file, Object fileKey,
                             long size, long serviceUid, FileChannel channel) {
        this.directories = List.copyOf(directories);
        this.root = root;
        this.file = file;
        this.fileKey = fileKey;
        this.size = size;
        this.serviceUid = serviceUid;
        this.channel = channel;
        this.input = Channels.newInputStream(channel);
    }

    static TrustedFileAsset open(Path root, String assetId, long size) throws IOException {
        FileChannel opened = null;
        try {
            if (root == null || !root.isAbsolute() || !root.equals(root.normalize())
                    || assetId == null || !assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                    || size < 1 || size > RecordFileLimits.MAX_BYTES) throw unsafe();
            long uid = serviceUid();
            List<DirectoryIdentity> directories = new ArrayList<>();
            Path current = root.getRoot();
            if (current == null) throw unsafe();
            directories.add(directory(current, current.equals(root), uid));
            for (Path component : root) {
                current = current.resolve(component);
                directories.add(directory(current, current.equals(root), uid));
            }
            Path file = root.resolve(assetId + ".blob");
            if (!root.equals(file.getParent())) throw unsafe();
            BasicFileAttributes before = asset(file, size, uid);
            verifyDirectories(directories, root, uid);
            opened = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            TrustedFileAsset result = new TrustedFileAsset(directories, root, file, before.fileKey(), size, uid, opened);
            result.verify();
            return result;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            if (opened != null) {
                try { opened.close(); } catch (IOException | RuntimeException ignored) { }
            }
            throw unsafe();
        }
    }

    InputStream input() { return input; }

    void verify() throws IOException {
        if (invalid) throw changed();
        try {
            verifyDirectories(directories, root, serviceUid);
            BasicFileAttributes actual = asset(file, size, serviceUid);
            if (!fileKey.equals(actual.fileKey())) throw changed();
            verifyDirectories(directories, root, serviceUid);
        } catch (IOException | RuntimeException | LinkageError failure) {
            invalid = true;
            throw changed();
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            if (closeFailure != null) throw closeFailure;
            return;
        }
        closed = true;
        IOException failure = null;
        try { verify(); } catch (IOException problem) { failure = problem; }
        try { channel.close(); }
        catch (IOException | RuntimeException problem) {
            if (failure == null) failure = new IOException("FILE_ASSET_IO");
        }
        try { verify(); } catch (IOException problem) { if (failure == null) failure = problem; }
        closeFailure = failure;
        if (failure != null) throw failure;
    }

    private static void verifyDirectories(List<DirectoryIdentity> directories, Path root, long uid) throws IOException {
        for (DirectoryIdentity expected : directories) {
            DirectoryIdentity actual = directory(expected.path(), expected.path().equals(root), uid);
            if (!expected.fileKey().equals(actual.fileKey())) throw changed();
        }
    }

    private static DirectoryIdentity directory(Path path, boolean root, long uid) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (!before.isDirectory() || before.isSymbolicLink() || before.isOther()) throw unsafe();
        canonical(path);
        permissions(path, root, false, uid);
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        same(before, after);
        return new DirectoryIdentity(path, before.fileKey());
    }

    private static BasicFileAttributes asset(Path path, long size, long uid) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther() || before.size() != size) throw unsafe();
        canonical(path);
        permissions(path, false, true, uid);
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        same(before, after);
        if (after.size() != size) throw changed();
        return after;
    }

    private static void canonical(Path path) throws IOException {
        if (!path.equals(path.toRealPath()) || !path.equals(path.toRealPath(NOFOLLOW))) throw unsafe();
    }

    private static void same(BasicFileAttributes before, BasicFileAttributes after) throws IOException {
        if (before.fileKey() == null || after.fileKey() == null || !before.fileKey().equals(after.fileKey())
                || before.isDirectory() != after.isDirectory() || before.isRegularFile() != after.isRegularFile()
                || after.isSymbolicLink() || after.isOther()) throw unsafe();
    }

    private static void permissions(Path path, boolean root, boolean file, long serviceUid) throws IOException {
        Map<String, Object> attributes = Files.readAttributes(path,
                file ? "unix:uid,mode,nlink" : "unix:uid,mode", NOFOLLOW);
        if (!(attributes.get("uid") instanceof Number owner) || !(attributes.get("mode") instanceof Number permissions)) throw unsafe();
        long uid = owner.longValue();
        int mode = permissions.intValue();
        if (uid != 0 && uid != serviceUid) throw unsafe();
        if ((mode & 0022) != 0 && (root || file || (mode & 01000) == 0)) throw unsafe();
        if (file && (!(attributes.get("nlink") instanceof Number links) || links.longValue() != 1)) throw unsafe();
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

    private static IOException unsafe() { return new IOException("FILE_ASSET_UNSAFE"); }
    private static IOException changed() { return new IOException("FILE_ASSET_CHANGED"); }
    private record DirectoryIdentity(Path path, Object fileKey) { }
}
