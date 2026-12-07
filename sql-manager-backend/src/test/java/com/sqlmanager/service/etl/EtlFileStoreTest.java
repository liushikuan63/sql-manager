package com.sqlmanager.service.etl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EtlFileStoreTest {
    private static final byte[] DATA = "id,name\n1,中文\n".getBytes(StandardCharsets.UTF_8);
    private static final String HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    @TempDir Path temporary;

    @Test
    void missingRootFailsClosedWithoutCreatingDirectories() {
        EtlFileStore store = new EtlFileStore("");
        code("ETL_FILE_ROOT_NOT_CONFIGURED", 503, () -> store.put(1L, "key", 1, HASH, new ByteArrayInputStream(new byte[]{1})));
        assertFalse(Files.exists(temporary.resolve("assets")));
    }

    @Test
    void actorRequestKeyAndInputBoundsAreCheckedBeforeFilesystemUse() {
        EtlFileStore store = new EtlFileStore("");
        code("ETL_AUTH_REQUIRED", 401, () -> store.put(0L, "key", 1, HASH, null));
        for (String key : new String[]{null, "", "../key", " key", "a,b"}) {
            code("ETL_IDEMPOTENCY_KEY_REQUIRED", 400, () -> store.put(1L, key, 1, HASH, null));
        }
        for (long size : new long[]{-1, 0, EtlFileStore.MAX_FILE_BYTES + 1, Long.MAX_VALUE}) {
            code("ETL_FILE_SIZE_INVALID", 413, () -> store.put(1L, "key", size, HASH, null));
        }
        for (String digest : new String[]{null, "", "aa", HASH.toUpperCase()}) {
            code("ETL_FILE_DIGEST_INVALID", 400, () -> store.put(1L, "key", 1, digest, null));
        }
    }

    @Test
    void clientIdsCannotNameFilesystemPaths() {
        EtlFileStore store = new EtlFileStore("");
        for (String id : new String[]{null, "", "../outside", "C:\\outside", "10000000-0000-4000-8000-000000000001"}) {
            code("ETL_FILE_ID_INVALID", 400, () -> store.inspect(id));
        }
    }

    @Nested
    class PosixAssets {
        private Path root;
        private EtlFileStore store;

        @BeforeEach
        void secureRoot() throws Exception {
            assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"),
                    "Positive asset tests require a real POSIX provider with native identity; not counted as passes otherwise");
            root = Files.createDirectory(temporary.resolve("assets"), PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            EtlFileRoot.open(root.toString());
            store = new EtlFileStore(root.toString());
        }

        @Test
        void publishesClosedPrivateFilesAndReturnsNoFilesystemPath() throws Exception {
            Map<String, Object> asset = put(7, "upload", DATA);
            String id = (String) asset.get("assetId");
            assertTrue(id.matches("[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
            assertEquals((long) DATA.length, asset.get("sizeBytes"));
            assertEquals(hash(DATA), asset.get("sha256"));
            assertArrayEquals(DATA, Files.readAllBytes(root.resolve(id + ".blob")));
            assertEquals(52, Files.size(root.resolve(id + ".meta")));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(root.resolve(id + ".blob")));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(root.resolve(id + ".meta")));
            assertFalse(asset.toString().contains(root.toString()));
            assertFalse(asset.containsKey("owner"));
            assertEquals(asset, store.inspect(id));
            assertEquals(asset, store.inspectUpload(7, "upload"));
            assertEquals(2, entryCount());
        }

        @Test
        void replayIsStableAcrossStoreInstancesButActorScopeIsDistinct() throws Exception {
            Map<String, Object> original = put(7, "same", DATA);
            store = new EtlFileStore(root.toString());
            assertEquals(original, put(7, "same", DATA));
            assertEquals(2, entryCount());
            assertNotEquals(original.get("assetId"), put(8, "same", DATA).get("assetId"));
            assertEquals(4, entryCount());
        }

        @Test
        void changedReplayHeadersCannotReplacePublishedData() throws Exception {
            Map<String, Object> original = put(7, "same", DATA);
            byte[] changed = "different".getBytes(StandardCharsets.UTF_8);
            code("ETL_FILE_ID_CONFLICT", 409, () -> store.put(7, "same", changed.length, hash(changed), new ByteArrayInputStream(changed)));
            assertArrayEquals(DATA, Files.readAllBytes(root.resolve(original.get("assetId") + ".blob")));
            assertEquals(original, store.inspectUpload(7, "same"));
        }

        @Test
        void replayStillConsumesAndChecksItsBody() throws Exception {
            Map<String, Object> original = put(7, "same", DATA);
            byte[] changed = DATA.clone();
            changed[0] = (byte) 'x';
            code("ETL_FILE_DIGEST_MISMATCH", 422, () -> store.put(7, "same", DATA.length, hash(DATA), new ByteArrayInputStream(changed)));
            assertEquals(original, store.inspectUpload(7, "same"));
            assertArrayEquals(DATA, Files.readAllBytes(root.resolve(original.get("assetId") + ".blob")));
        }

        @Test
        void badDigestAndShortOrExcessiveBodiesPublishNothing() throws Exception {
            code("ETL_FILE_DIGEST_MISMATCH", 422, () -> store.put(7, "digest", DATA.length, HASH, new ByteArrayInputStream(DATA)));
            code("ETL_FILE_SIZE_MISMATCH", 422, () -> store.put(7, "short", DATA.length + 1, hash(DATA), new ByteArrayInputStream(DATA)));
            code("ETL_FILE_SIZE_MISMATCH", 422, () -> store.put(7, "long", DATA.length - 1, hash(DATA), new ByteArrayInputStream(DATA)));
            assertEquals(0, entryCount());
            code("ETL_FILE_NOT_FOUND", 404, () -> store.inspectUpload(7, "digest"));
        }

        @Test
        void readFailureIsRedactedAndLeavesNoReadyAsset() throws Exception {
            InputStream broken = new InputStream() {
                @Override public int read() throws IOException { throw new IOException("SECRET private path"); }
            };
            EtlFlowException failure = code("ETL_FILE_STORAGE_UNAVAILABLE", 503,
                    () -> store.put(7, "broken", 1, HASH, broken));
            assertNull(failure.getCause());
            assertFalse(failure.toString().contains("SECRET"));
            assertEquals(0, entryCount());
        }

        @Test
        void callerRetainsOwnershipOfItsInputStream() throws Exception {
            AtomicBoolean closed = new AtomicBoolean();
            InputStream input = new ByteArrayInputStream(DATA) {
                @Override public void close() { closed.set(true); }
            };
            store.put(7, "owned", DATA.length, hash(DATA), input);
            assertFalse(closed.get());
        }

        @Test
        void configuredRootIsNeverCreatedOrMadeWritableByTheStore() {
            Path absent = temporary.resolve("missing");
            EtlFileStore missing = new EtlFileStore(absent.toString());
            code("ETL_FILE_ROOT_UNSAFE", 503, () -> missing.put(7, "key", 1, HASH, new ByteArrayInputStream(new byte[]{1})));
            assertFalse(Files.exists(absent, LinkOption.NOFOLLOW_LINKS));
        }

        @Test
        void assetAclOverridesAreNotInferredFromTheSafeDirectory() throws Exception {
            Map<String, Object> asset = put(7, "permissions", DATA);
            Path blob = root.resolve(asset.get("assetId") + ".blob");
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-rw----"));
            code("ETL_FILE_ROOT_UNSAFE", 503, () -> store.inspect((String) asset.get("assetId")));
        }

        @Test
        void hardlinkedAssetIsRejectedUntilItsExternalAliasIsRemoved() throws Exception {
            Map<String, Object> asset = put(7, "hardlink", DATA);
            Path alias = temporary.resolve("alias");
            Files.createLink(alias, root.resolve(asset.get("assetId") + ".blob"));
            code("ETL_FILE_ROOT_UNSAFE", 503, () -> store.inspect((String) asset.get("assetId")));
            Files.delete(alias);
            assertEquals(asset, store.inspect((String) asset.get("assetId")));
        }

        @Test
        void truncatedManifestAndChangedBlobSizeCannotBeUsed() throws Exception {
            Map<String, Object> metadata = put(7, "metadata", DATA);
            Files.write(root.resolve(metadata.get("assetId") + ".meta"), new byte[]{1});
            code("ETL_FILE_INCOMPLETE", 409, () -> store.inspect((String) metadata.get("assetId")));
            Map<String, Object> data = put(7, "data", DATA);
            Files.write(root.resolve(data.get("assetId") + ".blob"), new byte[]{1});
            code("ETL_FILE_CHANGED", 409, () -> store.inspect((String) data.get("assetId")));
        }

        @Test
        void frozenBindingMustMatchAssetHashSizeAndStorage() throws Exception {
            Map<String, Object> asset = put(7, "binding", DATA);
            String id = (String) asset.get("assetId");
            String identity = (String) asset.get("storageIdentity");
            Map<String, Object> bootstrap = store.bootstrap(id, DATA.length, hash(DATA), identity);
            assertEquals(root.toString(), bootstrap.get("root"));
            assertFalse(asset.containsKey("root"));
            code("ETL_FILE_CHANGED", 409, () -> store.bootstrap(id, DATA.length + 1, hash(DATA), identity));
            code("ETL_FILE_CHANGED", 409, () -> store.bootstrap(id, DATA.length, HASH, identity));
            code("ETL_FILE_CHANGED", 409, () -> store.bootstrap(id, DATA.length, hash(DATA), HASH));
        }

        @Test
        void unknownRootEntriesStopAdmission() throws Exception {
            Files.write(root.resolve("unmanaged"), new byte[]{1});
            code("ETL_FILE_ROOT_UNSAFE", 503, () -> put(7, "refused", DATA));
            assertEquals(1, entryCount());
        }

        @Test
        void logicalByteQuotaRejectsBeforeReadingTheRequest() throws Exception {
            Path occupied = root.resolve("10000000-0000-8000-8000-000000000001.blob");
            try (FileChannel file = FileChannel.open(occupied, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                file.position(512L * 1024 * 1024);
                file.write(ByteBuffer.wrap(new byte[]{1}));
            }
            AtomicBoolean read = new AtomicBoolean();
            InputStream input = new InputStream() {
                @Override public int read() { read.set(true); return -1; }
            };
            code("ETL_FILE_STORE_FULL", 507, () -> store.put(7, "full", 1, HASH, input));
            assertFalse(read.get());
            assertEquals(1, entryCount());
        }

        @Test
        void concurrentUploadsFailFastWithoutWaitingForAnotherBody() throws Exception {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            InputStream input = new InputStream() {
                final InputStream delegate = new ByteArrayInputStream(DATA);
                @Override public int read() throws IOException { return delegate.read(); }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test release timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("test interrupted");
                    }
                    return delegate.read(bytes, offset, length);
                }
            };
            try {
                Future<Map<String, Object>> first = pool.submit(() -> store.put(7, "first", DATA.length, hash(DATA), input));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                code("ETL_FILE_UPLOAD_BUSY", 429, () -> put(7, "second", DATA));
                release.countDown();
                assertNotNull(first.get(5, TimeUnit.SECONDS).get("assetId"));
                assertEquals(2, entryCount());
            } finally {
                release.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
        }

        private Map<String, Object> put(long actor, String key, byte[] bytes) throws Exception {
            return store.put(actor, key, bytes.length, hash(bytes), new ByteArrayInputStream(bytes));
        }

        private int entryCount() throws Exception {
            int count = 0;
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
                for (Path ignored : entries) count++;
            }
            return count;
        }
    }

    private static String hash(byte[] bytes) throws Exception {
        StringBuilder result = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) result.append(String.format("%02x", value & 255));
        return result.toString();
    }

    private static EtlFlowException code(String code, int status, Throwing operation) {
        EtlFlowException error = assertThrows(EtlFlowException.class, operation::run);
        assertEquals(code, error.getCode());
        assertEquals(status, error.getStatus());
        return error;
    }

    private interface Throwing { void run() throws Exception; }
}
