package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Per-store LRU of verified offsets and line digests. Never retains records, open handles or authorization. */
final class EtlRejectPageCache {
    private static final int HASH_BYTES = 32;
    static final int MAX_ENTRIES = 32;
    static final int MAX_ROWS = 200_000; // 36 bytes per row in two primitive arrays, plus one int per entry.
    private final Map<String, Index> entries = new LinkedHashMap<>(16, 0.75f, true);
    private int rows;
    private final Object[] loaders = new Object[8];

    EtlRejectPageCache() { Arrays.setAll(loaders, ignored -> new Object()); }

    byte[] read(FileChannel input, EtlRejectArtifactContract.Plan plan, ObjectNode descriptor,
                Version version, int afterLine, int limit) throws IOException {
        // Enforce the frozen budgets before sizing any arrays, including on a cache hit.
        ObjectNode expected = EtlRejectArtifactContract.descriptor(descriptor, plan);
        if (afterLine < 0 || limit <= 0 || input.size() != expected.path("sizeBytes").longValue()) throw new IOException();
        String id = expected.path("artifactId").textValue();
        Index index = find(id);
        if (index == null || !index.matches(version, expected)) {
            // Coalesce concurrent first reads without holding the LRU lock over I/O.
            synchronized (loaders[Math.floorMod(id.hashCode(), loaders.length)]) {
                index = find(id);
                if (index == null || !index.matches(version, expected)) {
                    index = new Index(input, plan, expected, version);
                    remember(id, index);
                }
            }
        }
        return index.page(input, afterLine, limit);
    }

    private synchronized Index find(String id) { return entries.get(id); }

    private synchronized void remember(String id, Index index) {
        Index previous = entries.put(id, index);
        rows += index.rowCount() - (previous == null ? 0 : previous.rowCount());
        while (entries.size() > MAX_ENTRIES || rows > MAX_ROWS) {
            rows -= entries.remove(entries.keySet().iterator().next()).rowCount();
        }
    }

    /** File identity plus both write time and Unix change time (mtime alone can be restored). */
    static final class Version {
        private final Object key;
        private final FileTime modified, changed;

        Version(Object key, FileTime modified, FileTime changed) {
            this.key = Objects.requireNonNull(key);
            this.modified = Objects.requireNonNull(modified);
            this.changed = Objects.requireNonNull(changed);
        }

        boolean same(Version other) {
            return key.equals(other.key) && modified.equals(other.modified) && changed.equals(other.changed);
        }
    }

    private static final class Index {
        final Version version;
        final String sha256;
        final int[] offsets;
        final byte[] hashes;

        Index(FileChannel input, EtlRejectArtifactContract.Plan plan, ObjectNode expected, Version version) {
            this.version = version;
            this.sha256 = expected.path("sha256").textValue();
            int count = expected.path("rowCount").intValue();
            offsets = new int[count + 1];
            hashes = new byte[count * HASH_BYTES];
            MessageDigest digest = digest();
            // The verifier checks typed envelopes, all physical LFs, budgets and the entire SHA-256
            // before this constructor returns. The index is never published after a failed scan.
            EtlRejectContentVerifier.verify(input, plan, expected, (row, line, length) -> {
                offsets[row + 1] = offsets[row] + length;
                digest.update(line, 0, length);
                System.arraycopy(digest.digest(), 0, hashes, row * HASH_BYTES, HASH_BYTES);
            });
        }

        int rowCount() { return offsets.length - 1; }

        boolean matches(Version current, ObjectNode expected) {
            return version.same(current) && sha256.equals(expected.path("sha256").textValue())
                    && rowCount() == expected.path("rowCount").intValue()
                    && offsets[rowCount()] == expected.path("sizeBytes").intValue();
        }

        byte[] page(FileChannel input, int afterLine, int limit) throws IOException {
            if (afterLine >= rowCount()) return new byte[0];
            int end = afterLine + Math.min(limit, rowCount() - afterLine);
            int start = offsets[afterLine];
            byte[] page = new byte[offsets[end] - start];
            ByteBuffer buffer = ByteBuffer.wrap(page);
            input.position(start);
            while (buffer.hasRemaining()) if (input.read(buffer) <= 0) throw new IOException();
            // Check the exact bytes we will release, even when attributes appear unchanged.
            MessageDigest digest = digest();
            for (int row = afterLine; row < end; row++) {
                digest.update(page, offsets[row] - start, offsets[row + 1] - offsets[row]);
                if (!MessageDigest.isEqual(digest.digest(),
                        Arrays.copyOfRange(hashes, row * HASH_BYTES, (row + 1) * HASH_BYTES))) throw new IOException();
            }
            return page;
        }

        private static MessageDigest digest() {
            try { return MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
    }
}
