package com.sqlmanager.etl.connector.file;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Exercises the production filesystem publisher, including fsync and final-name publication. */
class TrustedFileOutputPublicationTest {
    @TempDir Path temporary;
    private Path root;
    private String storageIdentity;
    private final String artifactId = "a".repeat(64);

    @BeforeEach void secureRoot() throws Exception {
        assumeTrue("/".equals(FileSystems.getDefault().getSeparator())
                && FileSystems.getDefault().supportedFileAttributeViews().containsAll(java.util.Set.of("posix", "unix")),
                "Native publication requires POSIX/unix file identity");
        root = Files.createDirectory(temporary.resolve("output"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath();
        storageIdentity = hash(root.toString());
    }

    @Test void emptyNdjsonPublishesExactlyZeroBytesAndNoTemporaryFile() throws Exception {
        try (TrustedFileOutput output = TrustedFileOutput.create(root, storageIdentity, artifactId, 1024, FileOutputFormat.NDJSON)) {
            TrustedFileOutput.Metadata metadata = output.finish();
            assertEquals(0, metadata.sizeBytes());
            assertEquals(hash(""), metadata.sha256());
            output.publish();
            assertTrue(output.publishAttempted());
            assertFalse(output.discardUnpublished());
        }
        Path destination = root.resolve(artifactId + ".ndjson");
        assertArrayEquals(new byte[0], Files.readAllBytes(destination));
        try (var entries = Files.list(root)) {
            assertEquals(java.util.List.of(destination), entries.toList());
        }
    }

    @ParameterizedTest @EnumSource(value = FileOutputFormat.class, names = {"CSV", "JSON_ARRAY"})
    void otherFormatsStillRejectAnUnwrittenFileAndRemoveOnlyTheirTemporaryOutput(FileOutputFormat format) throws Exception {
        try (TrustedFileOutput output = TrustedFileOutput.create(root, storageIdentity, artifactId, 1024, format)) {
            assertThrows(java.io.IOException.class, output::finish);
            assertFalse(output.publishAttempted());
            assertTrue(output.discardUnpublished());
        }
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
    }

    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
