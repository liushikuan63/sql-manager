package com.sqlmanager.service.etl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pins an existing, operator-provisioned directory for one storage operation.
 * NOFOLLOW_LINKS alone does not protect pathname ancestors: every ancestor must
 * first exclude untrusted replacement/permission changes. The running account,
 * root (POSIX), and SYSTEM/Administrators (Windows) are trusted administrators;
 * this is not a lock against another process running as one of those identities.
 * Call verify() around I/O/publication, verifyFile() before opening existing
 * assets, and create new assets with private permissions (not inherited defaults).
 * No directories, permissions, or files are changed by this class.
 */
final class EtlFileRoot {
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};
    private final Path path;
    private final List<DirectoryIdentity> directories;
    private final PermissionPolicy permissions;
    private final String storageIdentity;
    private volatile boolean invalid;

    private EtlFileRoot(Path path, List<DirectoryIdentity> directories, PermissionPolicy permissions) {
        this.path = path;
        this.directories = directories;
        this.permissions = permissions;
        this.storageIdentity = sha256(path.toString());
    }

    static EtlFileRoot open(String configuredRoot) {
        if (configuredRoot == null || configuredRoot.matches("[ \\t\\r\\n]*")) {
            throw new EtlFlowException("ETL_FILE_ROOT_NOT_CONFIGURED", 503);
        }
        try {
            Path requested = Paths.get(configuredRoot);
            if (!requested.isAbsolute() || !requested.equals(requested.normalize())) throw unsafe();
            PermissionPolicy permissions = PermissionPolicy.forHost();
            // Walk from the filesystem anchor, not from the leaf. No untrusted
            // directory may replace a later pathname component during this walk.
            List<DirectoryIdentity> directories = new ArrayList<>();
            Path current = requested.getRoot();
            if (current == null) throw unsafe();
            directories.add(readDirectory(current, current.equals(requested), permissions));
            for (Path component : requested) {
                current = current.resolve(component);
                directories.add(readDirectory(current, current.equals(requested), permissions));
            }
            EtlFileRoot root = new EtlFileRoot(requested.toRealPath(), directories, permissions);
            if (!requested.equals(root.path)) throw unsafe();
            root.verify();
            return root;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            throw unsafe();
        }
    }

    Path path() { return path; }

    String storageIdentity() { return storageIdentity; }

    void verify() {
        if (invalid) throw unsafe();
        try {
            for (DirectoryIdentity directory : directories) {
                DirectoryIdentity actual = readDirectory(directory.path, directory.path.equals(path), permissions);
                if (!directory.fileKey.equals(actual.fileKey)) throw unsafe();
            }
            if (!path.equals(path.toRealPath())) throw unsafe();
        } catch (IOException | RuntimeException | LinkageError failure) {
            // Once a boundary check has failed, restoration cannot revive this
            // operation's previously captured authority.
            invalid = true;
            throw unsafe();
        }
    }

    /** Checks direct-child assets; existing ACLs must not be inferred from directory inheritance. */
    void verifyFile(Path file) {
        try {
            verify();
            if (file == null || !file.isAbsolute() || !file.equals(file.normalize())
                    || !path.equals(file.getParent())) throw unsafe();
            BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW);
            if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther()) throw unsafe();
            requireCanonical(file);
            permissions.check(file, false, true);
            requireSameIdentity(before, Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW));
            verify();
        } catch (IOException | RuntimeException | LinkageError failure) {
            throw unsafe();
        }
    }

    private static DirectoryIdentity readDirectory(Path directory, boolean root, PermissionPolicy permissions)
            throws IOException {
        BasicFileAttributes before = Files.readAttributes(directory, BasicFileAttributes.class, NOFOLLOW);
        // Windows junctions/reparse points are exposed as symbolic links or
        // "other" by the default provider; neither is an ordinary directory.
        if (!before.isDirectory() || before.isSymbolicLink() || before.isOther()) throw unsafe();
        requireCanonical(directory);
        permissions.check(directory, root, false);
        BasicFileAttributes after = Files.readAttributes(directory, BasicFileAttributes.class, NOFOLLOW);
        requireSameIdentity(before, after);
        return new DirectoryIdentity(directory, before.fileKey());
    }

    private static void requireCanonical(Path value) throws IOException {
        if (!value.equals(value.toRealPath()) || !value.equals(value.toRealPath(NOFOLLOW))) throw unsafe();
    }

    private static void requireSameIdentity(BasicFileAttributes before, BasicFileAttributes after) {
        // Timestamps are mutable and not a unique identity. In particular, stock
        // Java 8 Windows providers may return null fileKey: that host is rejected,
        // not silently downgraded to a path/timestamp-only stability claim.
        if (before.fileKey() == null || after.fileKey() == null
                || !before.fileKey().equals(after.fileKey())
                || before.isDirectory() != after.isDirectory()
                || before.isRegularFile() != after.isRegularFile()
                || after.isSymbolicLink() || after.isOther()) throw unsafe();
    }

    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            char[] alphabet = "0123456789abcdef".toCharArray();
            StringBuilder result = new StringBuilder(64);
            for (byte b : bytes) result.append(alphabet[(b & 255) >>> 4]).append(alphabet[b & 15]);
            return result.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw unsafe();
        }
    }

    private static EtlFlowException unsafe() { return new EtlFlowException("ETL_FILE_ROOT_UNSAFE", 503); }

    private static final class DirectoryIdentity {
        final Path path;
        final Object fileKey;
        DirectoryIdentity(Path path, Object fileKey) { this.path = path; this.fileKey = fileKey; }
    }

    private abstract static class PermissionPolicy {
        abstract void check(Path value, boolean root, boolean file) throws IOException;

        static PermissionPolicy forHost() throws IOException, ReflectiveOperationException {
            Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
            if ("\\".equals(FileSystems.getDefault().getSeparator()) && views.contains("acl")) {
                // user.name is configurable and is not proof of the OS account.
                Class<?> type = Class.forName("com.sun.security.auth.module.NTSystem");
                Object account = type.getDeclaredConstructor().newInstance();
                String name = (String) type.getMethod("getName").invoke(account);
                String domain = (String) type.getMethod("getDomain").invoke(account);
                if (name == null || name.isEmpty() || domain == null) throw unsafe();
                UserPrincipalLookupService lookup = FileSystems.getDefault().getUserPrincipalLookupService();
                UserPrincipal service = lookup.lookupPrincipalByName(domain.isEmpty() ? name : domain + "\\" + name);
                // Localized/unsupported principal lookup fails closed; matching
                // display-name suffixes would permit impersonating these names.
                return new WindowsPermissions(new HashSet<>(Arrays.asList(service,
                        lookup.lookupPrincipalByName("NT AUTHORITY\\SYSTEM"),
                        lookup.lookupPrincipalByName("BUILTIN\\Administrators"))));
            }
            if (views.contains("unix") && views.contains("posix")) {
                Class<?> type = Class.forName("com.sun.security.auth.module.UnixSystem");
                Object account = type.getDeclaredConstructor().newInstance();
                long uid = ((Number) type.getMethod("getUid").invoke(account)).longValue();
                if (uid < 0) throw unsafe();
                return new UnixPermissions(uid);
            }
            throw unsafe();
        }
    }

    private static final class UnixPermissions extends PermissionPolicy {
        private final long serviceUid;
        UnixPermissions(long serviceUid) { this.serviceUid = serviceUid; }

        @Override
        void check(Path value, boolean root, boolean file) throws IOException {
            Map<String, Object> attrs = Files.readAttributes(value, file ? "unix:uid,mode,nlink" : "unix:uid,mode", NOFOLLOW);
            Object owner = attrs.get("uid");
            Object permissions = attrs.get("mode");
            if (!(owner instanceof Number) || !(permissions instanceof Number)) throw unsafe();
            long uid = ((Number) owner).longValue();
            int mode = ((Number) permissions).intValue();
            if (uid != 0 && uid != serviceUid) throw unsafe();
            if ((mode & 0022) != 0) {
                // Sticky directories protect trusted-owned children, not the
                // mutable contents of the configured root or a regular file.
                if (root || file || (mode & 01000) == 0) throw unsafe();
            }
            if (file) {
                Object links = attrs.get("nlink");
                if (!(links instanceof Number) || ((Number) links).longValue() != 1) throw unsafe();
            }
        }
    }

    private static final class WindowsPermissions extends PermissionPolicy {
        private static final Set<AclEntryPermission> MUTATION = EnumSet.of(
                AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
                AclEntryPermission.WRITE_NAMED_ATTRS, AclEntryPermission.WRITE_ATTRIBUTES,
                AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD,
                AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER);
        private final Set<UserPrincipal> trusted;
        WindowsPermissions(Set<UserPrincipal> trusted) { this.trusted = trusted; }

        @Override
        void check(Path value, boolean root, boolean file) throws IOException {
            AclFileAttributeView view = Files.getFileAttributeView(value, AclFileAttributeView.class, NOFOLLOW);
            if (view == null || !trusted.contains(view.getOwner())) throw unsafe();
            List<AclEntry> entries = view.getAcl();
            // Do not interpret an absent/empty DACL as evidence of safety.
            if (entries == null || entries.isEmpty()) throw unsafe();
            for (AclEntry entry : entries) {
                if (entry.type() != AclEntryType.ALLOW || trusted.contains(entry.principal())) continue;
                for (AclEntryPermission permission : entry.permissions()) {
                    // Includes inherited and INHERIT_ONLY grants. A DENY entry
                    // is not used to excuse an otherwise unsafe ALLOW entry.
                    if (MUTATION.contains(permission)) throw unsafe();
                }
            }
        }
    }
}
