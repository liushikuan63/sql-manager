package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class AiModelStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIRST = String.join("", Collections.nCopies(64, "a"));
    private static final String SECOND = String.join("", Collections.nCopies(64, "b"));
    private static final String KEY = "fixture-" + UUID.randomUUID();
    private static final String NEXT = "fixture-" + UUID.randomUUID();
    @TempDir Path root;

    private Path directory() { return root.resolve("models"); }
    private static SecretCipher cipher() {
        return new SecretCipher(Collections.singletonMap("test", Base64.getEncoder().encodeToString(new byte[32])), "test");
    }
    private AiModelStore open() { return new AiModelStore(cipher(), directory().toString()); }
    private static ObjectNode policy(long version) {
        ObjectNode policy = JSON.createObjectNode().put("version", version).put("enabled", true).put("localOnly", false)
                .put("allowContext", true).put("maxTokens", 1024).put("timeoutSeconds", 30).put("dailyLimit", 30);
        policy.putArray("providerIds").add("first").add("second");
        return policy;
    }
    private static ObjectNode profile(long version) {
        return JSON.createObjectNode().put("version", version).put("providerId", "first").put("model", "team/model:latest")
                .put("enabled", true).put("maxTokens", 1024).put("timeoutSeconds", 30).put("dailyLimit", 30)
                .put("requiresKey", true).put("providerFingerprint", FIRST);
    }
    private static void error(String code, Executable action) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, action);
        assertEquals(code, ex.getMessage());
        assertNull(ex.getCause());
        assertEquals(0, ex.getSuppressed().length);
    }
    private static void privateResponse(ObjectNode profile) {
        assertEquals(9, profile.size());
        assertFalse(profile.has("apiKey") || profile.has("requiresKey") || profile.has("ciphertext"));
        assertFalse(profile.toString().contains(KEY) || profile.toString().contains(NEXT));
    }

    @Test void absentStorageAndMissingKeyRingDisableWritesWithoutBlockingReads() {
        for (AiModelStore store : Arrays.asList(new AiModelStore(cipher(), ""), new AiModelStore(cipher(), "relative"),
                new AiModelStore(new SecretCipher(Collections.emptyMap(), ""), directory().toString()))) {
            assertFalse(store.available());
            assertFalse(store.policy().get("enabled").booleanValue());
            assertEquals(0L, store.profile(1L).get("version").longValue());
            error("AI_UNAVAILABLE", () -> store.savePolicy(policy(0)));
            error("AI_UNAVAILABLE", () -> store.saveProfile(1, profile(0).put("apiKey", KEY)));
            error("AI_UNAVAILABLE", () -> store.apiKey(1, 0));
        }
        assertFalse(Files.exists(directory()));
    }

    @Test void defaultsPolicyAndVersionConflictsSurviveAReopen() {
        AiModelStore store = open();
        assertTrue(store.available());
        ObjectNode initial = store.policy();
        assertEquals(0L, initial.get("version").longValue());
        assertFalse(initial.get("enabled").booleanValue());
        assertTrue(initial.get("localOnly").booleanValue());
        assertFalse(initial.get("allowContext").booleanValue());
        assertTrue(initial.get("providerIds").isArray() && initial.get("providerIds").size() == 0);
        assertEquals(30, initial.get("timeoutSeconds").intValue());
        assertEquals(30, initial.get("dailyLimit").intValue());
        assertEquals(1024, initial.get("maxTokens").intValue());
        assertFalse(initial.has("providers"));
        assertEquals(1L, store.savePolicy(policy(0)).get("version").longValue());
        error("AI_CONFLICT", () -> open().savePolicy(policy(0).put("enabled", false)));
        assertTrue(open().policy().get("enabled").booleanValue());
        assertEquals(2L, store.savePolicy(policy(1).put("enabled", false)).get("version").longValue());
        assertFalse(open().policy().get("enabled").booleanValue());
    }

    @Test void encryptedWriteOnlyProfilesAreScopedByUserProviderAndVersion() throws Exception {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        ObjectNode first = store.saveProfile(11, profile(0).put("apiKey", KEY));
        privateResponse(first);
        assertTrue(first.get("keyConfigured").booleanValue());
        assertEquals(FIRST, first.get("providerFingerprint").textValue());
        assertEquals(1L, first.get("version").longValue());
        first.put("model", "modified-outside");
        privateResponse(open().profile(11));
        assertEquals("team/model:latest", open().profile(11).get("model").textValue());
        assertTrue(KEY.equals(open().apiKey(11, 1)));
        assertEquals(0L, store.profile(12).get("version").longValue());
        error("AI_CONFIG_REQUIRED", () -> store.saveProfile(12, profile(0)));
        privateResponse(store.saveProfile(12, profile(0).put("apiKey", NEXT)));
        assertTrue(NEXT.equals(open().apiKey(12, 1)));
        try (Stream<Path> files = Files.list(directory())) {
            List<Path> names = new ArrayList<>();
            files.forEach(names::add);
            assertTrue(names.size() >= 3);
            for (Path file : names) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                assertFalse(text.contains(KEY) || text.contains(NEXT) || text.contains("team/model:latest") || text.contains(FIRST));
                assertFalse(file.toString().contains(KEY));
            }
        }
        privateResponse(store.saveProfile(11, profile(1).put("apiKey", "").put("model", "new-model")));
        assertTrue(KEY.equals(open().apiKey(11, 2)));
        error("AI_CONFLICT", () -> store.apiKey(11, 1));
        error("AI_CONFLICT", () -> store.saveProfile(11, profile(1).put("apiKey", NEXT)));
        error("AI_CONFIG_REQUIRED", () -> store.saveProfile(11, profile(2).put("providerId", "second")));
        error("AI_CONFIG_REQUIRED", () -> store.saveProfile(11, profile(2).put("providerFingerprint", SECOND)));
        assertTrue(KEY.equals(store.apiKey(11, 2)));
        privateResponse(store.saveProfile(11, profile(2).put("providerFingerprint", SECOND).put("apiKey", NEXT)));
        assertTrue(NEXT.equals(open().apiKey(11, 3)));
    }

    @Test void noKeyProviderCannotReceiveAnInheritedKey() {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        store.saveProfile(3, profile(0).put("apiKey", KEY));
        ObjectNode noKey = profile(1).put("providerId", "second").put("providerFingerprint", SECOND).put("requiresKey", false);
        error("AI_INVALID_REQUEST", () -> store.saveProfile(3, noKey.deepCopy().put("apiKey", NEXT)));
        assertFalse(store.saveProfile(3, noKey).get("keyConfigured").booleanValue());
        assertEquals("", open().apiKey(3, 2));
        error("AI_CONFIG_REQUIRED", () -> store.saveProfile(3, profile(2)));
    }

    @Test void profileAndPolicyChangesDenyResolutionButNeverPreventRevocation() {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        store.saveProfile(3, profile(0).put("apiKey", KEY));
        store.saveProfile(3, profile(1).put("enabled", false));
        error("AI_DISABLED", () -> store.apiKey(3, 2));
        store.saveProfile(3, profile(2));
        assertTrue(KEY.equals(store.apiKey(3, 3)));
        ObjectNode removed = policy(1);
        removed.putArray("providerIds").add("second");
        store.savePolicy(removed);
        error("AI_FORBIDDEN", () -> store.apiKey(3, 3));
        store.savePolicy(policy(2).put("enabled", false));
        error("AI_DISABLED", () -> store.apiKey(3, 3));
        AiModelStore unavailable = new AiModelStore(new SecretCipher(Collections.emptyMap(), ""), directory().toString());
        assertFalse(unavailable.available());
        assertEquals(3L, unavailable.profile(3).get("version").longValue());
        assertFalse(unavailable.profile(3).get("enabled").booleanValue());
        error("AI_CONFLICT", () -> unavailable.revoke(3, 2));
        ObjectNode revoked = unavailable.revoke(3, 3);
        assertEquals(4L, revoked.get("version").longValue());
        assertFalse(revoked.get("enabled").booleanValue());
        assertFalse(revoked.get("keyConfigured").booleanValue());
        privateResponse(revoked);
        assertEquals(4L, open().profile(3).get("version").longValue());
        store.savePolicy(policy(3));
        error("AI_CONFLICT", () -> store.saveProfile(3, profile(3).put("apiKey", KEY)));
        error("AI_CONFLICT", () -> store.apiKey(3, 3));
        error("AI_CONFIG_REQUIRED", () -> store.saveProfile(3, profile(4)));
        error("AI_CONFIG_REQUIRED", () -> store.apiKey(3, 4));
        assertEquals(5L, store.saveProfile(3, profile(4).put("apiKey", NEXT)).get("version").longValue());
        assertTrue(NEXT.equals(open().apiKey(3, 5)));
    }

    @Test void validatesIdentityTypesLimitsAndServerOnlyMetadata() {
        AiModelStore store = open();
        error("AI_FORBIDDEN", () -> store.profile(0));
        error("AI_FORBIDDEN", () -> store.revoke(-4, 1));
        error("AI_FORBIDDEN", () -> store.apiKey(0, 1));
        error("AI_FORBIDDEN", () -> store.saveProfile(0, profile(0)));
        for (ObjectNode invalid : Arrays.asList(policy(0).put("version", 0.0), policy(0).put("enabled", 1),
                policy(0).put("localOnly", "false"), policy(0).put("timeoutSeconds", 61), policy(0).put("dailyLimit", 1001),
                policy(0).put("allowContext", "true"), policy(0).put("maxTokens", 4097), policy(0).put("providerIds", KEY))) {
            error("AI_INVALID_REQUEST", () -> store.savePolicy(invalid));
        }
        ObjectNode duplicate = policy(0);
        duplicate.withArray("providerIds").add("first");
        error("AI_INVALID_REQUEST", () -> store.savePolicy(duplicate));
        store.savePolicy(policy(0));
        for (ObjectNode invalid : Arrays.asList(profile(0).put("enabled", 1), profile(0).put("version", 0.0),
                profile(0).put("version", -1), profile(0).put("providerId", "../provider"), profile(0).put("userId", 2),
                profile(0).put("model", "unsafe\nmodel"), profile(0).put("model", ""), profile(0).put("apiKey", "unsafe\r\n"),
                profile(0).put("maxTokens", "10"), profile(0).put("dailyLimit", 0), profile(0).put("timeoutSeconds", 1.5),
                profile(0).put("providerFingerprint", "not-a-fingerprint"), profile(0).put("endpoint", KEY),
                profile(0).putNull("apiKey"), profile(0).put("requiresKey", "false"))) {
            error("AI_INVALID_REQUEST", () -> store.saveProfile(4, invalid));
        }
        assertEquals(0L, store.profile(4).get("version").longValue());
        assertEquals(1L, store.policy().get("version").longValue());
    }

    @Test void concurrentStoresHaveOneWinnerAndNeverRestoreAStaleVersion() throws Exception {
        AiModelStore a = open(), b = open();
        a.savePolicy(policy(0));
        a.saveProfile(1, profile(0).put("apiKey", KEY));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<String> one = pool.submit(() -> outcome(go, () -> a.saveProfile(1, profile(1).put("apiKey", NEXT))));
            Future<String> two = pool.submit(() -> outcome(go, () -> b.revoke(1, 1)));
            go.countDown();
            List<String> results = Arrays.asList(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
            assertTrue(results.contains("saved") && results.contains("AI_CONFLICT"));
            assertEquals(2L, open().profile(1).get("version").longValue());
            error("AI_CONFLICT", () -> open().apiKey(1, 1));
        } finally { go.countDown(); pool.shutdownNow(); }
    }

    private static String outcome(CountDownLatch go, Runnable operation) throws Exception {
        go.await();
        try { operation.run(); return "saved"; }
        catch (IllegalArgumentException expected) { return expected.getMessage(); }
    }

    @Test void obsoleteCipherRetainsOnlyTheVersionForRevocation() throws Exception {
        AiModelStore original = open();
        original.savePolicy(policy(0));
        original.saveProfile(5, profile(0).put("apiKey", KEY));
        byte[] replacement = new byte[32];
        Arrays.fill(replacement, (byte) 7);
        SecretCipher wrongKey = new SecretCipher(Collections.singletonMap("test", Base64.getEncoder().encodeToString(replacement)), "test");
        AiModelStore unreadable = new AiModelStore(wrongKey, directory().toString());
        assertFalse(unreadable.available());
        assertFalse(unreadable.policy().get("enabled").booleanValue());
        assertEquals(1L, unreadable.policy().get("version").longValue());
        ObjectNode profile = unreadable.profile(5);
        privateResponse(profile);
        assertFalse(profile.get("enabled").booleanValue());
        assertEquals(1L, profile.get("version").longValue());
        assertEquals("", profile.get("model").textValue());
        error("AI_UNAVAILABLE", () -> unreadable.apiKey(5, 1));
        assertEquals(2L, unreadable.revoke(5, 1).get("version").longValue());
        error("AI_CONFLICT", () -> original.apiKey(5, 1));
        assertFalse(original.profile(5).get("keyConfigured").booleanValue());
        assertFalse(new String(Files.readAllBytes(directory().resolve("profile-5.json")), StandardCharsets.UTF_8).contains("ciphertext"));
    }

    @Test void staleVersionZeroAndVersionEditedOutsideTheCipherAreRejected() throws Exception {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        assertEquals(1L, store.revoke(3, 0).get("version").longValue());
        error("AI_CONFLICT", () -> store.saveProfile(3, profile(0).put("apiKey", KEY)));
        store.saveProfile(3, profile(1).put("apiKey", KEY));
        Path path = directory().resolve("profile-3.json");
        ObjectNode envelope = (ObjectNode) JSON.readTree(Files.readAllBytes(path));
        Files.write(path, JSON.writeValueAsBytes(envelope.put("version", 1L)));
        error("AI_UNAVAILABLE", () -> open().apiKey(3, 1));
        error("AI_UNAVAILABLE", () -> open().saveProfile(3, profile(1).put("apiKey", NEXT)));
        Files.write(path, JSON.writeValueAsBytes(envelope.put("version", 2L)));
        assertTrue(KEY.equals(open().apiKey(3, 2)));
    }

    @Test void aContendedLockNeverReplacesThePriorProfile() throws Exception {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        store.saveProfile(7, profile(0).put("apiKey", KEY));
        try (FileChannel channel = FileChannel.open(directory().resolve(".lock"), StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            error("AI_CONFLICT", () -> store.saveProfile(7, profile(1).put("apiKey", NEXT)));
            error("AI_CONFLICT", () -> store.revoke(7, 1));
        }
        assertTrue(KEY.equals(open().apiKey(7, 1)));
        assertEquals(2L, store.saveProfile(7, profile(1).put("apiKey", NEXT)).get("version").longValue());
        try (Stream<Path> files = Files.list(directory())) {
            assertFalse(files.anyMatch(file -> file.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test void rootAndProfilePermissionDriftBlockReadAndWrites() throws Exception {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        store.saveProfile(8, profile(0).put("apiKey", KEY));
        Path path = directory().resolve("profile-8.json");
        byte[] original = Files.readAllBytes(path);
        grantRead(path);
        error("AI_UNAVAILABLE", () -> store.profile(8));
        error("AI_UNAVAILABLE", () -> store.apiKey(8, 1));
        error("AI_UNAVAILABLE", () -> store.saveProfile(8, profile(1).put("apiKey", NEXT)));
        error("AI_UNAVAILABLE", () -> store.revoke(8, 1));
        grantRead(directory());
        assertFalse(store.available());
        error("AI_UNAVAILABLE", () -> store.savePolicy(policy(1)));
        assertTrue(Arrays.equals(original, Files.readAllBytes(path)));
    }

    @Test void unsafeExistingDirectoryAndFileAreNeverUsedOrRepaired() throws Exception {
        Files.createDirectory(directory());
        grantRead(directory());
        assertFalse(open().available());
        error("AI_UNAVAILABLE", () -> open().savePolicy(policy(0)));
        try (Stream<Path> files = Files.list(directory())) { assertEquals(0, files.count()); }
        Path file = Files.createFile(root.resolve("regular-file"));
        assertFalse(new AiModelStore(cipher(), file.toString()).available());
    }

    private static void grantRead(Path path) throws Exception {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(Files.isDirectory(path) ? "rwxr-xr-x" : "rw-r--r--"));
        } else {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            List<AclEntry> acl = new ArrayList<>(view.getAcl());
            acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("Everyone"))
                    .setPermissions(AclEntryPermission.READ_DATA).build());
            view.setAcl(acl);
        }
    }

    @Test void swappingTwoProfileFilesFailsClosedAndLeaksNoContent() throws Exception {
        AiModelStore store = open();
        store.savePolicy(policy(0));
        store.saveProfile(1, profile(0).put("apiKey", KEY));
        store.saveProfile(2, profile(0).put("apiKey", NEXT));
        Path first = directory().resolve("profile-1.json"), second = directory().resolve("profile-2.json");
        byte[] saved = Files.readAllBytes(second);
        Files.write(second, Files.readAllBytes(first));
        error("AI_UNAVAILABLE", () -> open().apiKey(2, 1));
        assertTrue(KEY.equals(open().apiKey(1, 1)));
        Files.write(second, saved);
        assertTrue(NEXT.equals(open().apiKey(2, 1)));
        Files.write(second, ("{bad:" + KEY).getBytes(StandardCharsets.UTF_8));
        error("AI_UNAVAILABLE", () -> open().profile(2));
        error("AI_UNAVAILABLE", () -> open().saveProfile(2, profile(0).put("apiKey", NEXT)));
        assertTrue(KEY.equals(open().apiKey(1, 1)));
    }
}
