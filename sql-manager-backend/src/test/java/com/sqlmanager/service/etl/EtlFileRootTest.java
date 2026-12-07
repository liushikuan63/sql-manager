package com.sqlmanager.service.etl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-filesystem tests: no synthetic ACLs/providers stand in for host evidence.
 * Host/privilege limitations abort the relevant test visibly; an aborted link
 * test is NOT evidence that symlink/junction protection passed on that host.
 * A null native identity is separately tested as a fail-closed outcome.
 */
class EtlFileRootTest {
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};
    @TempDir Path temporary;

    @Test
    void missingConfigurationHasOnlyTheSafeCode() {
        assertCode("ETL_FILE_ROOT_NOT_CONFIGURED", () -> EtlFileRoot.open(null));
        assertCode("ETL_FILE_ROOT_NOT_CONFIGURED", () -> EtlFileRoot.open(""));
        assertCode("ETL_FILE_ROOT_NOT_CONFIGURED", () -> EtlFileRoot.open(" \t\r\n"));
    }

    @Test
    void relativeMalformedMissingAndNonDirectoryRootsFailClosed() throws Exception {
        assertUnsafe(() -> EtlFileRoot.open("relative-root"));
        assertUnsafe(() -> EtlFileRoot.open("\u0000"));
        Path base = privateBase();
        assertUnsafe(() -> EtlFileRoot.open(base.resolve("missing").toString()));
        Path file = Files.createFile(base.resolve("not-a-directory"));
        assertUnsafe(() -> EtlFileRoot.open(file.toString()));
    }

    @Test
    void lexicalParentTraversalIsNotNormalizedAway() throws Exception {
        Path root = privateRoot();
        Path alias = root.resolve("..").resolve(root.getFileName());
        assertUnsafe(() -> EtlFileRoot.open(alias.toString()));
    }

    @Test
    void aHostWithoutNativeFileKeysIsRejectedRatherThanUsingTimestamps() throws Exception {
        Path root = privateRoot();
        assumeTrue(hasMissingIdentity(root), "Host provides native keys; null-key rejection case is not applicable");
        assertUnsafe(() -> EtlFileRoot.open(root.toString()));
    }

    @Test
    void safeRootIsStableAndIdentityIsExactlyTheCanonicalPathDigest() throws Exception {
        Path path = usableRoot();
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        assertEquals(path.toRealPath(), root.path());
        root.verify();
        assertEquals(hex(MessageDigest.getInstance("SHA-256")
                .digest(path.toRealPath().toString().getBytes(StandardCharsets.UTF_8))), root.storageIdentity());
        assertTrue(root.storageIdentity().matches("[0-9a-f]{64}"));
        assertEquals(root.storageIdentity(), EtlFileRoot.open(path.toString()).storageIdentity());
        Path other = privateDirectory(path.getParent().resolve("other"));
        assertNotEquals(root.storageIdentity(), EtlFileRoot.open(other.toString()).storageIdentity());
    }

    @Test
    void replacingRootWithAnotherTrustedDirectoryInvalidatesCapturedAuthority() throws Exception {
        Path path = usableRoot();
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        Object oldKey = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW).fileKey();
        Files.move(path, path.resolveSibling("original-root"));
        privateDirectory(path);
        assertNotEquals(oldKey, Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW).fileKey());
        assertUnsafe(root::verify);
        // A new operation may use the new trusted directory; the old one cannot.
        EtlFileRoot.open(path.toString()).verify();
        assertUnsafe(root::verify);
    }

    @Test
    void replacingAnAncestorIsDetectedEvenWhenTheNewTreeHasSafePermissions() throws Exception {
        Path parent = usableRoot();
        Path path = privateDirectory(parent.resolve("assets"));
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        Files.move(parent, parent.resolveSibling("original-parent"));
        privateDirectory(parent);
        privateDirectory(path);
        assertUnsafe(root::verify);
    }

    @Test
    void removingRootInvalidatesVerification() throws Exception {
        Path path = usableRoot();
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        Files.delete(path);
        assertUnsafe(root::verify);
    }

    @Test
    void symbolicLinkRootIsRejectedOnALinkCapableHost() throws Exception {
        Path path = usableRoot();
        Path link = path.resolveSibling("root-link");
        createSymbolicLinkOrAbort(link, path);
        assertTrue(Files.isSymbolicLink(link));
        assertUnsafe(() -> EtlFileRoot.open(link.toString()));
    }

    @Test
    void symbolicLinkAncestorIsRejectedOnALinkCapableHost() throws Exception {
        Path parent = usableRoot();
        Path path = privateDirectory(parent.resolve("assets"));
        Path link = parent.resolveSibling("parent-link");
        createSymbolicLinkOrAbort(link, parent);
        assertTrue(Files.isSymbolicLink(link));
        assertUnsafe(() -> EtlFileRoot.open(link.resolve(path.getFileName()).toString()));
    }

    @Test
    void posixRootMustNotPermitGroupOrOtherWritesEvenWhenSticky() throws Exception {
        requireUnix();
        Path path = usableRoot();
        for (int mode : new int[]{0770, 0702, 01777}) {
            try {
                Files.setAttribute(path, "unix:mode", mode, NOFOLLOW);
                assertUnsafe(() -> EtlFileRoot.open(path.toString()));
            } finally {
                restrict(path);
            }
        }
    }

    @Test
    void writablePosixAncestorRequiresConfirmedStickyAndTrustedOwnership() throws Exception {
        requireUnix();
        Path parent = usableRoot();
        Path path = privateDirectory(parent.resolve("assets"));
        try {
            Files.setAttribute(parent, "unix:mode", 0777, NOFOLLOW);
            assertUnsafe(() -> EtlFileRoot.open(path.toString()));
            Files.setAttribute(parent, "unix:mode", 01777, NOFOLLOW);
            int mode = ((Number) Files.getAttribute(parent, "unix:mode", NOFOLLOW)).intValue();
            assertNotEquals(0, mode & 01000, "Fixture must actually possess sticky mode");
            EtlFileRoot.open(path.toString()).verify();
        } finally {
            restrict(parent);
        }
    }

    @Test
    void permissionRegressionOnRootOrAncestorPoisonsAnExistingOperation() throws Exception {
        requireUnix();
        Path parent = usableRoot();
        Path path = privateDirectory(parent.resolve("assets"));
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        try {
            Files.setAttribute(parent, "unix:mode", 0777, NOFOLLOW);
            assertUnsafe(root::verify);
        } finally {
            restrict(parent);
        }
        assertUnsafe(root::verify);
        EtlFileRoot.open(path.toString()).verify();
        EtlFileRoot another = EtlFileRoot.open(path.toString());
        try {
            Files.setAttribute(path, "unix:mode", 0770, NOFOLLOW);
            assertUnsafe(another::verify);
        } finally {
            restrict(path);
        }
    }

    @Test
    void existingAssetsRequireCanonicalDirectChildRegularFiles() throws Exception {
        Path path = usableRoot();
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        Path file = Files.createFile(path.resolve("asset.meta"));
        restrict(file);
        root.verifyFile(file);
        assertUnsafe(() -> root.verifyFile(null));
        assertUnsafe(() -> root.verifyFile(path.resolve("missing.blob")));
        assertUnsafe(() -> root.verifyFile(path));
        assertUnsafe(() -> root.verifyFile(path.resolve("..").resolve(path.getFileName()).resolve("asset.meta")));
        Path outside = Files.createFile(path.getParent().resolve("outside.meta"));
        restrict(outside);
        assertUnsafe(() -> root.verifyFile(outside));
        Path directory = privateDirectory(path.resolve("not-an-asset"));
        assertUnsafe(() -> root.verifyFile(directory));
    }

    @Test
    void assetSymlinkIsNotAcceptedAsARegularFile() throws Exception {
        Path path = usableRoot();
        Path file = Files.createFile(path.resolve("asset.blob"));
        restrict(file);
        Path link = path.resolve("link.blob");
        createSymbolicLinkOrAbort(link, file);
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        assertUnsafe(() -> root.verifyFile(link));
    }

    @Test
    void preExistingPosixWritableAssetsAndHardlinksAreRejected() throws Exception {
        requireUnix();
        Path path = usableRoot();
        Path file = Files.createFile(path.resolve("asset.meta"));
        restrict(file);
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        root.verifyFile(file);
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_WRITE));
            assertUnsafe(() -> root.verifyFile(file));
        } finally {
            restrict(file);
        }
        Path second = path.resolve("second.meta");
        Files.createLink(second, file);
        assertEquals(2, ((Number) Files.getAttribute(file, "unix:nlink", NOFOLLOW)).intValue());
        assertUnsafe(() -> root.verifyFile(file));
        assertUnsafe(() -> root.verifyFile(second));
    }

    @Test
    void windowsUntrustedMutationAllowIsRejectedEvenBesideADeny() throws Exception {
        requireWindows();
        Path path = usableRoot();
        UserPrincipal everyone = everyoneOrAbort();
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> changed = new ArrayList<>(original);
        changed.add(0, AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(everyone)
                .setPermissions(AclEntryPermission.DELETE_CHILD).build());
        changed.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(AclEntryPermission.DELETE_CHILD).build());
        try {
            view.setAcl(changed);
            assertUnsafe(() -> EtlFileRoot.open(path.toString()));
        } finally {
            view.setAcl(original);
        }
    }

    @Test
    void windowsExistingAssetAclIsCheckedRatherThanAssumingInheritance() throws Exception {
        requireWindows();
        Path path = usableRoot();
        EtlFileRoot root = EtlFileRoot.open(path.toString());
        Path file = Files.createFile(path.resolve("asset.blob"));
        restrict(file);
        root.verifyFile(file);
        AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class, NOFOLLOW);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> changed = new ArrayList<>(original);
        changed.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyoneOrAbort())
                .setPermissions(AclEntryPermission.WRITE_DATA).build());
        try {
            view.setAcl(changed);
            root.verify(); // Directory ACLs did not change.
            assertUnsafe(() -> root.verifyFile(file));
        } finally {
            view.setAcl(original);
        }
    }

    @Test
    void windowsInheritedMutationGrantsAreNotIgnored() throws Exception {
        requireWindows();
        Path parent = usableRoot();
        AclFileAttributeView view = Files.getFileAttributeView(parent, AclFileAttributeView.class, NOFOLLOW);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> changed = new ArrayList<>(original);
        UserPrincipal everyone = everyoneOrAbort();
        changed.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(AclEntryPermission.WRITE_DATA)
                .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT, AclEntryFlag.INHERIT_ONLY).build());
        try {
            view.setAcl(changed);
            Path inherited = Files.createDirectory(parent.resolve("inherited"));
            List<AclEntry> inheritedAcl = Files.getFileAttributeView(inherited, AclFileAttributeView.class, NOFOLLOW).getAcl();
            assertTrue(inheritedAcl.stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW
                    && entry.principal().equals(everyone) && entry.permissions().contains(AclEntryPermission.WRITE_DATA)),
                    "Fixture must actually inherit the unsafe grant");
            assertUnsafe(() -> EtlFileRoot.open(inherited.toString()));
            assertUnsafe(() -> EtlFileRoot.open(parent.toString()));
        } finally {
            view.setAcl(original);
        }
    }

    private Path privateBase() throws Exception {
        Path base = temporary.toRealPath();
        restrict(base); // Only our own @TempDir fixture is ever changed.
        return base;
    }

    private Path privateRoot() throws Exception {
        return privateDirectory(privateBase().resolve("root"));
    }

    private Path privateDirectory(Path path) throws Exception {
        Files.createDirectory(path);
        restrict(path);
        return path;
    }

    private Path usableRoot() throws Exception {
        Path path = privateRoot();
        assumeTrue(!hasMissingIdentity(path),
                "Host lacks native fileKey: positive/ACL/link coverage NOT exercised; null-key rejection is tested separately");
        // No catch-and-return: an unsafe ancestor or another unexpected policy
        // failure must fail this prerequisite, not masquerade as a passing test.
        EtlFileRoot.open(path.toString()).verify();
        return path;
    }

    private static boolean hasMissingIdentity(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW).fileKey() == null) return true;
        }
        return false;
    }

    private static void restrict(Path path) throws Exception {
        Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
        if (views.contains("posix")) {
            Set<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            if (Files.isDirectory(path, NOFOLLOW)) permissions.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(path, permissions);
        } else if (views.contains("acl") && "\\".equals(FileSystems.getDefault().getSeparator())) {
            Class<?> type = Class.forName("com.sun.security.auth.module.NTSystem");
            Object account = type.getDeclaredConstructor().newInstance();
            String domain = (String) type.getMethod("getDomain").invoke(account);
            String name = (String) type.getMethod("getName").invoke(account);
            UserPrincipal service = FileSystems.getDefault().getUserPrincipalLookupService()
                    .lookupPrincipalByName(domain.isEmpty() ? name : domain + "\\" + name);
            AclEntry.Builder entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(service)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (Files.isDirectory(path, NOFOLLOW)) entry.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT);
            Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW).setAcl(Collections.singletonList(entry.build()));
        } else {
            assumeTrue(false, "Unsupported host permission view; permission coverage NOT exercised");
        }
    }

    private static void createSymbolicLinkOrAbort(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | SecurityException denied) {
            assumeTrue(false, "Host cannot create symbolic-link fixture; link coverage NOT exercised");
        } catch (FileSystemException denied) {
            String reason = denied.getReason() == null ? "" : denied.getReason().toLowerCase(Locale.ROOT);
            if (denied instanceof AccessDeniedException || "\\".equals(FileSystems.getDefault().getSeparator())
                    || reason.contains("not permitted") || reason.contains("not supported")) {
                assumeTrue(false, "Host lacks symbolic-link permission/capability; link coverage NOT exercised");
            }
            throw denied;
        }
    }

    private static UserPrincipal everyoneOrAbort() throws IOException {
        try {
            return FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName("Everyone");
        } catch (java.nio.file.attribute.UserPrincipalNotFoundException localized) {
            assumeTrue(false, "Host principal localization prevents ACL fixture; ACL coverage NOT exercised");
            throw localized;
        }
    }

    private static void requireUnix() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("unix"), "POSIX-only host test");
    }

    private static void requireWindows() {
        assumeTrue("\\".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().contains("acl"), "Windows-only host test");
    }

    private static void assertUnsafe(Executable action) { assertCode("ETL_FILE_ROOT_UNSAFE", action); }

    private static void assertCode(String expected, Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(expected, failure.getCode());
        assertEquals(503, failure.getStatus());
        assertEquals(expected, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
