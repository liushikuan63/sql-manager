package com.sqlmanager.service.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.SecretCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Single-host model settings. Only the authenticated orchestrator supplies the user id,
 * provider fingerprint and key requirement. No URL or user-supplied path is ever stored.
 * The configured parent is provisioned by the operator and must not be replaceable by other users.
 */
@Service
public class AiModelStore {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Object MUTEX = new Object();
    private static final long MAX_VERSION = 9_007_199_254_740_991L;
    private static final int MAX_BYTES = 64 * 1024;
    private static final LinkOption NO_LINK = LinkOption.NOFOLLOW_LINKS;
    private final SecretCipher cipher;
    private final Path directory;

    public AiModelStore(SecretCipher cipher, @Value("${app.ai.storage-dir:}") String storageDir) {
        this.cipher = cipher;
        this.directory = localPath(storageDir);
    }

    private static Path localPath(String location) {
        if (location == null || location.trim().isEmpty()) return null;
        try {
            Path path = Paths.get(location);
            return path.isAbsolute() && path.getParent() != null && path.equals(path.normalize())
                    && !path.toString().startsWith("\\\\") ? path : null;
        } catch (RuntimeException invalid) { return null; }
    }

    private static ObjectNode defaults(long version) {
        return JSON.createObjectNode().put("version", version).put("enabled", false)
                .put("maxTokens", 1024).put("timeoutSeconds", 30).put("dailyLimit", 30);
    }

    private static ObjectNode disabledPolicy(long version) {
        ObjectNode settings = defaults(version).put("localOnly", true).put("allowContext", false);
        settings.putArray("providerIds");
        return settings;
    }

    private static ObjectNode emptyProfile(long version) {
        return defaults(version).put("providerId", "").put("providerFingerprint", "").put("model", "").put("keyConfigured", false);
    }

    public boolean available() {
        if (directory == null || !cipher.canEncrypt()) return false;
        try { return locked(root -> { readPolicy(root); return true; }); }
        catch (IllegalArgumentException unavailable) { return false; }
    }

    public ObjectNode policy() {
        if (unprovisioned()) return disabledPolicy(0);
        return locked(root -> {
            ObjectNode record = record(root, 0);
            long version = record.get("version").longValue();
            if (!cipher.canEncrypt() || record.has("revoked")) return disabledPolicy(version);
            try { return decrypt(record, 0); }
            catch (IllegalArgumentException unreadable) { return disabledPolicy(version); }
        });
    }

    public ObjectNode profile(long userId) {
        user(userId);
        if (unprovisioned()) return emptyProfile(0);
        return locked(root -> {
            ObjectNode record = record(root, userId);
            long version = record.get("version").longValue();
            if (record.has("revoked")) return emptyProfile(version);
            if (cipher.canEncrypt()) {
                try { return view(decrypt(record, userId)); }
                catch (IllegalArgumentException unreadable) { /* allow revocation, never trust unauthenticated metadata */ }
            }
            return emptyProfile(version);
        });
    }

    public ObjectNode savePolicy(ObjectNode input) {
        requireStorage();
        ObjectNode policy = validatedPolicy(input);
        return locked(root -> {
            ObjectNode previous = readPolicy(root);
            long current = previous == null ? 0 : previous.get("version").longValue();
            policy.put("version", next(current, policy.get("version").longValue()));
            persist(root, 0, policy);
            return policy;
        });
    }

    public ObjectNode saveProfile(long userId, ObjectNode input) {
        user(userId);
        requireStorage();
        ObjectNode settings = validatedProfile(input);
        return locked(root -> {
            ObjectNode last = record(root, userId);
            long version = next(last.get("version").longValue(), settings.get("version").longValue());
            // A replacement key must not sidestep authentication of the prior version.
            ObjectNode previous = last.has("revoked") ? null : decrypt(last, userId);
            if (settings.get("enabled").booleanValue()) checkPolicy(root, settings.get("providerId").textValue());
            if (settings.get("requiresKey").booleanValue() && settings.get("apiKey").textValue().isEmpty()) {
                if (!(previous != null && previous.get("providerId").equals(settings.get("providerId"))
                        && previous.get("providerFingerprint").equals(settings.get("providerFingerprint"))
                        && previous.get("requiresKey").booleanValue())) throw failure("AI_CONFIG_REQUIRED");
                settings.put("apiKey", previous.get("apiKey").textValue());
            }
            settings.put("version", version);
            persist(root, userId, settings);
            return view(settings);
        });
    }

    public ObjectNode revoke(long userId, long version) {
        user(userId);
        if (directory == null) throw failure("AI_UNAVAILABLE");
        if (version < 0 || version > MAX_VERSION) throw invalid();
        return locked(root -> {
            // A version-only tombstone permits revocation even after loss of the decryption key.
            // It must replace, not delete, the old record: stale version-0 requests cannot recreate it.
            long revised = next(record(root, userId).get("version").longValue(), version);
            write(root, file(root, userId), JSON.createObjectNode().put("version", revised).put("revoked", true));
            return emptyProfile(revised);
        });
    }

    /** For immediate server-side dispatch only; never include the result in a response or audit. */
    public String apiKey(long userId, long version) {
        user(userId);
        requireStorage();
        return locked(root -> {
            ObjectNode record = record(root, userId);
            if (version != record.get("version").longValue()) throw failure("AI_CONFLICT");
            if (record.has("revoked")) throw failure("AI_CONFIG_REQUIRED");
            ObjectNode settings = decrypt(record, userId);
            if (!settings.get("enabled").booleanValue()) throw failure("AI_DISABLED");
            checkPolicy(root, settings.get("providerId").textValue());
            return settings.get("apiKey").textValue();
        });
    }

    private void checkPolicy(Path root, String provider) throws IOException {
        ObjectNode policy = readPolicy(root);
        if (policy == null || !policy.path("enabled").booleanValue()) throw failure("AI_DISABLED");
        for (JsonNode allowed : policy.get("providerIds")) if (provider.equals(allowed.textValue())) return;
        throw failure("AI_FORBIDDEN");
    }

    private static ObjectNode view(ObjectNode profile) {
        ObjectNode response = profile.deepCopy();
        response.remove("requiresKey");
        response.put("keyConfigured", !response.remove("apiKey").textValue().isEmpty());
        return response;
    }

    private static long next(long current, long expected) {
        if (expected != current || current >= MAX_VERSION) throw failure("AI_CONFLICT");
        return current + 1;
    }

    private boolean unprovisioned() {
        return directory == null || (!cipher.canEncrypt() && Files.notExists(directory, NO_LINK));
    }
    private void requireStorage() {
        if (directory == null || !cipher.canEncrypt()) throw failure("AI_UNAVAILABLE");
    }
    private static void user(long id) { if (id <= 0) throw failure("AI_FORBIDDEN"); }
    private static IllegalArgumentException invalid() { return failure("AI_INVALID_REQUEST"); }
    private static IllegalArgumentException failure(String code) { return new IllegalArgumentException(code); }

    private static long integer(JsonNode value, long minimum, long maximum) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < minimum || value.longValue() > maximum) throw invalid();
        return value.longValue();
    }

    private static ObjectNode common(ObjectNode input) {
        if (input == null || !input.path("enabled").isBoolean()) throw invalid();
        return JSON.createObjectNode().put("version", integer(input.get("version"), 0, MAX_VERSION))
                .put("enabled", input.get("enabled").booleanValue())
                .put("dailyLimit", (int) integer(input.get("dailyLimit"), 1, 1000))
                .put("maxTokens", (int) integer(input.get("maxTokens"), 1, 4096))
                .put("timeoutSeconds", (int) integer(input.get("timeoutSeconds"), 1, 60));
    }

    private static String provider(JsonNode node) {
        if (!node.isTextual() || !node.textValue().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw invalid();
        return node.textValue();
    }

    private static ObjectNode validatedPolicy(ObjectNode input) {
        ObjectNode value = common(input);
        JsonNode ids = input.path("providerIds");
        if (input.size() != 8 || !input.path("localOnly").isBoolean() || !input.path("allowContext").isBoolean()
                || !ids.isArray() || ids.size() > 256) throw invalid();
        Set<String> unique = new HashSet<>();
        for (JsonNode id : ids) if (!unique.add(provider(id))) throw invalid();
        value.set("providerIds", ids.deepCopy());
        return value.put("localOnly", input.get("localOnly").booleanValue()).put("allowContext", input.get("allowContext").booleanValue());
    }

    private static ObjectNode validatedProfile(ObjectNode input) {
        ObjectNode value = common(input);
        String id = provider(input.path("providerId"));
        String model = input.path("model").textValue(), fingerprint = input.path("providerFingerprint").textValue();
        String key = input.has("apiKey") ? input.get("apiKey").textValue() : "";
        if (input.size() != (input.has("apiKey") ? 10 : 9) || !input.path("requiresKey").isBoolean()
                || model == null || model.isEmpty() || model.length() > 256 || !model.trim().equals(model)
                || model.chars().anyMatch(Character::isISOControl) || !StandardCharsets.UTF_8.newEncoder().canEncode(model)
                || fingerprint == null || !fingerprint.matches("[a-fA-F0-9]{64}") || key == null || !key.matches("[!-~]{0,4096}")) throw invalid();
        boolean requiresKey = input.get("requiresKey").booleanValue();
        if (!requiresKey && !key.isEmpty()) throw invalid();
        return value.put("providerId", id).put("model", model).put("providerFingerprint", fingerprint)
                .put("requiresKey", requiresKey).put("apiKey", key);
    }

    private static Path file(Path root, long user) {
        return root.resolve(user == 0 ? "policy.json" : "profile-" + user + ".json");
    }

    private ObjectNode readPolicy(Path root) throws IOException {
        ObjectNode stored = record(root, 0);
        return stored.has("revoked") ? null : decrypt(stored, 0);
    }

    private ObjectNode decrypt(ObjectNode stored, long user) {
        long version = stored.get("version").longValue();
        try {
            String text = cipher.decrypt(stored.get("ciphertext").textValue(), "AI_MODEL", user,
                    user == 0 ? "policy" : "profile", version);
            ObjectNode record = (ObjectNode) JSON.readTree(text);
            ObjectNode value = user == 0 ? validatedPolicy(record) : validatedProfile(record);
            if (version != value.get("version").longValue() || user != 0 && value.get("requiresKey").booleanValue()
                    && value.get("apiKey").textValue().isEmpty()) throw invalid();
            return value;
        } catch (Exception malformed) { throw failure("AI_UNAVAILABLE"); }
    }

    private void persist(Path root, long user, ObjectNode value) throws IOException {
        long version = value.get("version").longValue();
        String encrypted;
        try {
            // The whole record, including provider id and endpoint fingerprint, is authenticated.
            encrypted = cipher.encrypt("AI_MODEL", user, user == 0 ? "policy" : "profile", version, value.toString());
        } catch (RuntimeException unavailable) { throw failure("AI_UNAVAILABLE"); }
        write(root, file(root, user), JSON.createObjectNode().put("version", version).put("ciphertext", encrypted));
    }

    private static ObjectNode record(Path root, long user) throws IOException {
        Path file = file(root, user);
        if (!exists(file)) return JSON.createObjectNode().put("version", 0L).put("revoked", true);
        privateFile(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, NO_LINK)) {
            if (channel.size() < 1 || channel.size() > MAX_BYTES) throw new IOException();
            ByteBuffer data = ByteBuffer.allocate((int) channel.size());
            while (data.hasRemaining()) if (channel.read(data) <= 0) throw new IOException();
            ObjectNode envelope = (ObjectNode) JSON.readTree(data.array());
            if (envelope == null || envelope.size() != 2) throw new IOException();
            integer(envelope.get("version"), 1, MAX_VERSION);
            if (user > 0 && envelope.path("revoked").isBoolean() && envelope.get("revoked").booleanValue()) return envelope;
            if (!envelope.path("ciphertext").isTextual() || !envelope.get("ciphertext").textValue().startsWith("v2:")) throw new IOException();
            return envelope;
        } catch (RuntimeException damaged) { throw new IOException(); }
    }

    private static void write(Path root, Path destination, ObjectNode envelope) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(envelope);
        if (bytes.length > MAX_BYTES) throw new IOException();
        Path tmp = root.resolve(".model-" + UUID.randomUUID() + ".tmp");
        createPrivate(tmp, false);
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE, NO_LINK)) {
                ByteBuffer data = ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) if (channel.write(data) <= 0) throw new IOException();
                channel.force(true);
            }
            verifyRoot(root);
            privateFile(tmp);
            if (exists(destination)) privateFile(destination);
            // No non-atomic fallback: retain the previous complete record if publication fails.
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    private interface Operation<T> { T run(Path root) throws IOException; }

    private <T> T locked(Operation<T> work) {
        synchronized (MUTEX) {
            try {
                Path root = directory;
                if (!exists(root)) {
                    if (!cipher.canEncrypt()) throw new IOException();
                    verifyPath(root.getParent());
                    try { createPrivate(root, true); }
                    catch (FileAlreadyExistsException race) { /* verify the winner, never change its permissions */ }
                }
                verifyRoot(root);
                Path guard = root.resolve(".lock");
                if (!exists(guard)) {
                    try { createPrivate(guard, false); }
                    catch (FileAlreadyExistsException race) { /* verify below */ }
                }
                privateFile(guard);
                try (FileChannel channel = FileChannel.open(guard, StandardOpenOption.WRITE, NO_LINK);
                     FileLock lock = channel.tryLock()) {
                    if (lock == null) throw failure("AI_CONFLICT");
                    verifyRoot(root);
                    return work.run(root);
                }
            } catch (OverlappingFileLockException busy) {
                throw failure("AI_CONFLICT");
            } catch (IllegalArgumentException bad) {
                // Never forward parser, provider, path or cryptography exception text or suppressed causes.
                if (bad.getMessage() != null && bad.getMessage().matches("AI_(UNAVAILABLE|INVALID_REQUEST|CONFLICT|FORBIDDEN|CONFIG_REQUIRED|DISABLED)")) {
                    throw failure(bad.getMessage());
                }
                throw failure("AI_UNAVAILABLE");
            } catch (Exception unavailable) { throw failure("AI_UNAVAILABLE"); }
        }
    }

    private static boolean exists(Path path) throws IOException {
        try { Files.readAttributes(path, BasicFileAttributes.class, NO_LINK); return true; }
        catch (NoSuchFileException absent) { return false; }
    }

    private static void verifyPath(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, NO_LINK);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()) throw new IOException();
            if (current.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                int mode = unixMode(current);
                if ((mode & 0022) != 0 && (mode & 01000) == 0) throw new IOException();
            }
        }
        if (!path.toRealPath().equals(path.toRealPath(NO_LINK))) throw new IOException();
    }

    private static void verifyRoot(Path root) throws IOException {
        verifyPath(root);
        checkPrivate(root, true);
        if (!Files.isWritable(root)) throw new IOException();
    }

    private static void privateFile(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, NO_LINK);
        if (!attrs.isRegularFile() || attrs.isOther() || attrs.isSymbolicLink()) throw new IOException();
        checkPrivate(path, false);
    }

    private static void createPrivate(Path path, boolean directory) throws IOException {
        boolean posix = path.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) {
            if (directory) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            UserPrincipal service = account(path);
            AclEntry.Builder rule = AclEntry.newBuilder().setPrincipal(service).setType(AclEntryType.ALLOW)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) rule.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT);
            if (directory) Files.createDirectory(path); else Files.createFile(path);
            // Newly created, empty object only. Never chmod, adopt or repair an existing location.
            Files.getFileAttributeView(path, AclFileAttributeView.class, NO_LINK).setAcl(Collections.singletonList(rule.build()));
        }
        checkPrivate(path, directory);
    }

    private static UserPrincipal account(Path path) throws IOException {
        try {
            Class<?> nt = Class.forName("com.sun.security.auth.module.NTSystem");
            Object user = nt.getDeclaredConstructor().newInstance();
            String domain = (String) nt.getMethod("getDomain").invoke(user);
            String name = (String) nt.getMethod("getName").invoke(user);
            return path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(
                    domain.isEmpty() ? name : domain + "\\" + name);
        } catch (ReflectiveOperationException | LinkageError failure) { throw new IOException(); }
    }

    private static int unixMode(Path path) throws IOException {
        long uid = ((Number) Files.getAttribute(path, "unix:uid", NO_LINK)).longValue();
        if (uid != 0) {
            try {
                Class<?> type = Class.forName("com.sun.security.auth.module.UnixSystem");
                Object user = type.getDeclaredConstructor().newInstance();
                if (uid != ((Number) type.getMethod("getUid").invoke(user)).longValue()) throw new IOException();
            } catch (ReflectiveOperationException | LinkageError failure) { throw new IOException(); }
        }
        return ((Number) Files.getAttribute(path, "unix:mode", NO_LINK)).intValue();
    }

    private static void checkPrivate(Path path, boolean directory) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            int mode = unixMode(path);
            if ((mode & 0777) != (directory ? 0700 : 0600)
                    || !directory && ((Number) Files.getAttribute(path, "unix:nlink", NO_LINK)).intValue() != 1) throw new IOException();
            return;
        }
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, NO_LINK);
        if (view == null) throw new IOException();
        UserPrincipalLookupService lookup = path.getFileSystem().getUserPrincipalLookupService();
        Set<UserPrincipal> trusted = new HashSet<>(Arrays.asList(account(path),
                lookup.lookupPrincipalByName("NT AUTHORITY\\SYSTEM"), lookup.lookupPrincipalByName("BUILTIN\\Administrators")));
        List<AclEntry> entries = view.getAcl();
        if (!trusted.contains(view.getOwner()) || entries.isEmpty()) throw new IOException();
        for (AclEntry rule : entries) {
            if (rule.type() == AclEntryType.ALLOW && !trusted.contains(rule.principal())) throw new IOException();
        }
    }
}
