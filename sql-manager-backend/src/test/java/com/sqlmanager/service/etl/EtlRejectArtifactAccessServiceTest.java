package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StreamUtils;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static com.sqlmanager.service.etl.EtlRejectArtifactCapacityTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Owning H2 transactions plus native POSIX confirmed files. No worker launch, synthetic caller
 * Plan, final-class mock, permission bypass or downloaded-byte re-encoding. Native skips are
 * not acceptance; this fixture checks access, not source/ASSERT execution or child lifecycle.
 */
class EtlRejectArtifactAccessServiceTest extends EtlResultSummaryFixture {
    @TempDir Path temporary;

    @Test void authorizedReadsPreserveAllThreeStatesAbsenceAndZeroWithoutFileIo() throws Exception {
        for (String state : Arrays.asList("ABSENT", "NOT_PUBLISHED", "UNKNOWN_NULL", "UNKNOWN_CANDIDATE", "CONFIRMED")) {
            RoleRun r = selected();
            ObjectNode descriptor = descriptor(r.plan, "");
            ObjectNode expected = null;
            if (!"ABSENT".equals(state)) {
                expected = roleObservation(state.startsWith("UNKNOWN") ? "UNKNOWN" : state,
                        "UNKNOWN_CANDIDATE".equals(state) || "CONFIRMED".equals(state) ? descriptor : null);
                seed(r, expected);
            }
            Object before = allFacts();
            // An intentionally unusable root proves that reading persistent facts has no file I/O.
            EtlRejectArtifactAccessService access = access(newStore(), "");
            ObjectNode actual = access.read(r.run, 7L, "DBA");
            if (expected == null) assertNull(actual); else assertJson(expected, actual);
            assertEquals(before, allFacts());
            if (actual != null) {
                actual.put("status", "tampered");
                assertJson(expected, access.read(r.run, 99L, "ADMIN"));
            }
        }
        String legacy = runIn("FAILED");
        assertNull(access(newStore(), "").read(legacy, 7L, "DBA"));
    }

    @Test void unauthorizedIdentityIsDeniedBeforeSnapshotObservationOrPhysicalReads() {
        RoleRun r = selected();
        seed(r, roleObservation("UNKNOWN", null));
        jdbc.update("UPDATE t_etl_flow_version SET snapshot_json='bad' WHERE id=?", r.version);
        jdbc.update("UPDATE t_etl_run_reject SET observation_json='bad' WHERE id=?", r.run);
        EtlRejectArtifactAccessService access = access(newStore(), "");
        Object before = allFacts();
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.read(r.run, 99L, "DBA"));
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.open(r.run, "ignored", 99L, "DBA"));
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.openPage(r.run, "ignored", 99L, "DBA", 0, 1));
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.openPage(r.run, r.id(), 7L, "VIEWER", -1, 0));
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.read(r.run, 7L, "VIEWER"));
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.read(r.run, 0L, "ADMIN"));
        assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> access.read(r.run, 99L, "ADMIN"));
        assertCode("ETL_NOT_FOUND", 404, () -> access.read(UUID.randomUUID().toString(), 7L, "DBA"));
        assertEquals(before, allFacts());
    }

    @Test void runVersionPlanAndObservationShareOneReadOnlyRepeatableReadConnection() {
        RoleRun r = selected();
        seed(r, roleObservation("UNKNOWN", null));
        AtomicReference<Connection> connection = new AtomicReference<>();
        AtomicInteger runReads = new AtomicInteger(), versionReads = new AtomicInteger(), roleReads = new AtomicInteger();
        JdbcTemplate observed = new JdbcTemplate(dataSource) {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... parameters) {
                boolean run = sql.contains(" FROM t_etl_run WHERE id=?");
                boolean version = sql.contains(" FROM t_etl_flow_version WHERE flow_id=?");
                boolean role = sql.contains(" FROM t_etl_run_reject WHERE id=?");
                if (run || version || role) {
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                    assertEquals(Integer.valueOf(TransactionDefinition.ISOLATION_REPEATABLE_READ),
                            TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
                    Connection current = DataSourceUtils.getConnection(dataSource);
                    try {
                        if (connection.get() == null) connection.set(current); else assertSame(connection.get(), current);
                    } finally { DataSourceUtils.releaseConnection(current, dataSource); }
                    if (run) runReads.incrementAndGet();
                    if (version) versionReads.incrementAndGet();
                    if (role) roleReads.incrementAndGet();
                }
                return super.query(sql, mapper, parameters);
            }
        };
        EtlFlowStore owning = new EtlFlowStore(observed, new DataSourceTransactionManager(dataSource), json);
        Object before = allFacts();
        assertEquals("UNKNOWN", access(owning, "").read(r.run, 7L, "DBA").path("status").asText());
        assertEquals(1, runReads.get()); assertEquals(1, versionReads.get()); assertEquals(1, roleReads.get());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(before, allFacts());
    }

    @Test void independentObservationReadNeverParsesCorruptPrimarySummaryOrDiagnostics() {
        RoleRun r = selected();
        seed(r, roleObservation("UNKNOWN", null));
        jdbc.update("INSERT INTO t_etl_run_result(id,execution_generation,snapshot_hash,summary_json,create_time) VALUES (?,?,?,?,?)",
                r.run, 2L, r.hash, "{}", new Timestamp(System.currentTimeMillis()));
        jdbc.update("INSERT INTO t_etl_run_diagnostics(id,execution_generation,snapshot_hash,diagnostics_json,create_time) VALUES (?,?,?,?,?)",
                r.run, 2L, r.hash, "{}", new Timestamp(System.currentTimeMillis()));
        Object before = allFacts();
        assertEquals("UNKNOWN", access(newStore(), "").read(r.run, 7L, "DBA").path("status").asText());
        assertEquals(before, allFacts());
        assertCode("ETL_RESULT_SUMMARY_CORRUPT", 503, () -> newStore().getRunDetails(r.run));
    }

    @Test void owningIdentityCorruptionIsRejectedWithoutReadTimeRepair() {
        for (String damage : Arrays.asList("versionNo", "protocol", "snapshotBytes", "hash", "generation", "planHash", "otherFlow")) {
            RoleRun r = selected();
            seed(r, roleObservation("UNKNOWN", null));
            String code = "ETL_SNAPSHOT_CORRUPT"; int status = 503;
            if ("versionNo".equals(damage)) jdbc.update("UPDATE t_etl_run SET version_no=2 WHERE id=?", r.run);
            if ("protocol".equals(damage)) jdbc.update("UPDATE t_etl_run SET protocol_version=1 WHERE id=?", r.run);
            if ("snapshotBytes".equals(damage)) jdbc.update("UPDATE t_etl_flow_version SET snapshot_json=CONCAT(snapshot_json,' ') WHERE id=?", r.version);
            if ("hash".equals(damage)) jdbc.update("UPDATE t_etl_run SET snapshot_hash=? WHERE id=?", repeat('e', 64), r.run);
            if ("generation".equals(damage)) {
                jdbc.update("UPDATE t_etl_run_reject SET execution_generation=3 WHERE id=?", r.run);
                code = "ETL_REJECT_ARTIFACT_CORRUPT";
            }
            if ("planHash".equals(damage)) {
                jdbc.update("UPDATE t_etl_run_reject SET plan_hash=? WHERE id=?", repeat('e', 64), r.run);
                code = "ETL_REJECT_ARTIFACT_CONFLICT"; status = 409;
            }
            if ("otherFlow".equals(damage)) {
                RoleRun other = selected();
                jdbc.update("UPDATE t_etl_run SET version_id=? WHERE id=?", other.version, r.run);
                code = "ETL_NOT_FOUND"; status = 404;
            }
            Object before = allFacts();
            final String expected = code; final int expectedStatus = status;
            assertCode(expected, expectedStatus, () -> access(newStore(), "").read(r.run, 7L, "DBA"));
            assertCode(expected, expectedStatus, () -> access(newStore(), "").open(r.run, r.id(), 7L, "DBA"));
            assertCode(expected, expectedStatus, () -> access(newStore(), "").openPage(r.run, r.id(), 7L, "DBA", 0, 1));
            assertEquals(before, allFacts());
        }
    }

    @Test void nonConfirmedOrWrongIdNeverReachesFilesEvenWhenACompleteCandidateExists() {
        for (String state : Arrays.asList("ABSENT", "NOT_PUBLISHED", "UNKNOWN_NULL", "UNKNOWN_CANDIDATE", "CONFIRMED")) {
            RoleRun r = selected();
            if (!"ABSENT".equals(state)) seed(r, roleObservation(state.startsWith("UNKNOWN") ? "UNKNOWN" : state,
                    "UNKNOWN_CANDIDATE".equals(state) || "CONFIRMED".equals(state) ? descriptor(r.plan, "") : null));
            Object before = allFacts();
            String requested = "CONFIRMED".equals(state) ? r.plan.identity().path("mainArtifactId").asText() : r.id();
            assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409,
                    () -> access(newStore(), "").open(r.run, requested, 7L, "DBA"));
            assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409,
                    () -> access(newStore(), "").openPage(r.run, requested, 7L, "DBA", 10000, 1));
            assertEquals(before, allFacts());
        }
    }

    @Test void pageArgumentsAreCheckedAfterAuthorizationAndBeforeFiles() {
        RoleRun r = selected();
        seed(r, roleObservation("CONFIRMED", descriptor(r.plan, "")));
        EtlRejectArtifactAccessService access = access(newStore(), "");
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> access.openPage(r.run, r.id(), 7L, "DBA", -1, 10));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> access.openPage(r.run, r.id(), 7L, "DBA", 0, 0));
        assertCode("ETL_INVALID_ARGUMENT", 400, () -> access.openPage(r.run, r.id(), 7L, "DBA", 0, -1));
        if (!nativeHost()) {
            assertCode("ETL_FILE_OUTPUT_HOST_UNSUPPORTED", 503, () -> access.openPage(r.run, r.id(), 7L, "DBA", 0, 1));
        }
    }

    @Test void confirmedPagesKeepFullMetadataReauthorizeAndRecheckDataAndSidecar() throws Exception {
        requireNative();
        NativeCase f = nativeCase(10000);
        EtlRejectArtifactAccessService access = access(newStore(), f.root.toString());
        Object before = allFacts();
        for (int line : new int[]{201, 2001, 10000}) {
            EtlRejectArtifactAccessService.Download page = access.openPage(f.r.run, f.r.id(), 7L, "DBA", line - 1, 2);
            assertJson(f.candidate, page.getMetadata());
            String expected = envelope(f.r.plan, line - 1) + (line == 10000 ? "" : envelope(f.r.plan, line));
            try (InputStream content = page.getContent()) {
                assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
            }
        }
        try (InputStream empty = access.openPage(f.r.run, f.r.id(), 99L, "ADMIN", 10000, 1).getContent()) {
            assertEquals(-1, empty.read());
        }
        assertCode("ETL_ARTIFACT_FORBIDDEN", 403, () -> access.openPage(f.r.run, f.r.id(), 99L, "DBA", 0, 1));
        Path path = data(f.root, f.candidate);
        Path moved = temporary.resolve("original-" + UUID.randomUUID() + ".ndjson");
        Files.move(path, moved);
        Files.createSymbolicLink(path, moved);
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1));
        Files.delete(path);
        Files.createLink(path, moved);
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1));
        Files.delete(path);
        Files.move(moved, path);
        // Warm the restored file before independently modifying its last row.
        try (InputStream content = access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1).getContent()) {
            assertArrayEquals(envelope(f.r.plan, 0).getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
        }
        java.nio.file.attribute.FileTime modified = Files.getLastModifiedTime(path);
        String changed = f.body.replace("\"id\":9999", "\"id\":9998");
        assertNotEquals(f.body, changed);
        Files.write(path, changed.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
        Files.setLastModifiedTime(path, modified);
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1));
        Files.write(path, f.body.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
        try (InputStream content = access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1).getContent()) {
            assertArrayEquals(envelope(f.r.plan, 0).getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
        }
        Files.write(sidecar(f.root, f.candidate), "{}".getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1));
        assertEquals(before, allFacts());
    }

    @Test void malformedOrFutureRejectIsIsolatedFromOrdinaryDetailsAndNeverRepaired() {
        for (String encoded : Arrays.asList("{}", "{\"schemaVersion\":2,\"status\":\"UNKNOWN\",\"artifact\":null}",
                "{\"schemaVersion\":1,\"status\":\"FUTURE\",\"artifact\":null}",
                "{\"schemaVersion\":1,\"status\":\"CONFIRMED\",\"artifact\":null}")) {
            RoleRun r = selected();
            seed(r, roleObservation("UNKNOWN", null));
            jdbc.update("UPDATE t_etl_run_reject SET observation_json=? WHERE id=?", encoded, r.run);
            Object before = allFacts();
            assertCode("ETL_REJECT_ARTIFACT_CORRUPT", 503, () -> access(newStore(), "").read(r.run, 7L, "DBA"));
            assertEquals("RUNNING", newStore().getRunDetails(r.run).get("status"));
            assertFalse(newStore().getRunDetails(r.run).containsKey("rejectArtifact"));
            assertEquals(before, allFacts());
        }
    }

    @Test void nonSelectedLegacyRunWithUnexpectedRejectRowFailsClosedWithoutRepair() throws Exception {
        String legacy = runIn("FAILED");
        jdbc.update("INSERT INTO t_etl_run_reject(id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES (?,?,?,?,?,?)",
                legacy, 2L, hash(legacy), repeat('a', 64),
                EtlGraphContract.canonical(roleObservation("UNKNOWN", null)).toString(),
                new Timestamp(System.currentTimeMillis()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Integer.class, legacy));
        Object before = allFacts();
        EtlRejectArtifactAccessService access = access(newStore(), "");
        assertCode("ETL_REJECT_ARTIFACT_CORRUPT", 503, () -> access.read(legacy, 7L, "DBA"));
        assertEquals(before, allFacts());
        assertCode("ETL_REJECT_ARTIFACT_CORRUPT", 503,
                () -> access.open(legacy, repeat('b', 64), 7L, "DBA"));
        assertEquals(before, allFacts());
    }

    @Test void zeroOrNullOwningGenerationFailsClosedWithoutRepairOrFileAccess() {
        // This isolated H2 fixture deliberately represents damaged/legacy storage. Production
        // keeps NOT NULL; relaxing this test database alone permits the null corruption case.
        jdbc.execute("ALTER TABLE t_etl_run ALTER COLUMN execution_generation DROP NOT NULL");
        for (Long generation : Arrays.asList(0L, (Long) null)) {
            RoleRun r = selected();
            seed(r, roleObservation("UNKNOWN", null));
            jdbc.update("UPDATE t_etl_run SET execution_generation=? WHERE id=?", generation, r.run);
            assertEquals(generation, jdbc.queryForObject(
                    "SELECT execution_generation FROM t_etl_run WHERE id=?", Long.class, r.run));
            Object before = allFacts();
            EtlRejectArtifactAccessService access = access(newStore(), "");
            assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> access.read(r.run, 7L, "DBA"));
            assertEquals(before, allFacts());
            assertCode("ETL_SNAPSHOT_CORRUPT", 503, () -> access.open(r.run, r.id(), 7L, "DBA"));
            assertEquals(before, allFacts());
        }
    }

    @Test void failedCancelledAndUnknownPrimaryCanDownloadConfirmedRejectWithoutAnySummary() throws Exception {
        requireNative();
        for (String phase : Arrays.asList("FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN")) {
            NativeCase f = nativeCase(false);
            if ("CANCELLED".equals(phase)) {
                store.transitionRun(f.r.run, 2L, "RUNNING", "CANCEL_REQUESTED", NONE);
                store.transitionRun(f.r.run, 2L, "CANCEL_REQUESTED", phase, PRE_COMMIT_ROLLBACK_CONFIRMED);
            } else store.transitionRun(f.r.run, 2L, "RUNNING", phase,
                    "FAILED".equals(phase) ? PRE_COMMIT_ROLLBACK_CONFIRMED : NONE);
            Object before = allFacts();
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, f.r.run));
            EtlRejectArtifactAccessService access = access(newStore(), f.root.toString());
            try (InputStream content = access.open(f.r.run, f.r.id(), 7L, "DBA").getContent()) {
                assertArrayEquals(f.body.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
            }
            try (InputStream content = access.open(f.r.run, f.r.id(), 99L, "ADMIN").getContent()) {
                assertArrayEquals(f.body.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
            }
            EtlArtifactAccessService primary = new EtlArtifactAccessService(newStore(), new EtlArtifactStore(f.root.toString()));
            assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.list(f.r.run, 7L, "DBA"));
            assertCode("ETL_ARTIFACT_UNAVAILABLE", 409,
                    () -> primary.open(f.r.run, f.r.plan.identity().path("mainArtifactId").asText(), 7L, "DBA"));
            assertEquals(before, allFacts());
        }
    }

    @Test void confirmedZeroBytesDownloadsAndRemainsAnIndependentHistoricalFact() throws Exception {
        requireNative(); NativeCase f = nativeCase(true);
        EtlRejectArtifactAccessService access = access(newStore(), f.root.toString());
        EtlRejectArtifactAccessService.Download download = access.open(f.r.run, f.r.id(), 7L, "DBA");
        try (InputStream content = download.getContent()) { assertEquals(-1, content.read()); }
        try (InputStream content = access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1).getContent()) {
            assertEquals(-1, content.read());
        }
        assertEquals(0, download.getMetadata().path("rowCount").longValue());
        assertEquals(0, download.getMetadata().path("sizeBytes").longValue());
        assertEquals(EtlJdbcCompiler.hash(""), download.getMetadata().path("sha256").asText());
        Object before = allFacts();
        Files.delete(data(f.root, f.candidate));
        assertEquals("CONFIRMED", access.read(f.r.run, 7L, "DBA").path("status").asText());
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.open(f.r.run, f.r.id(), 7L, "DBA"));
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.openPage(f.r.run, f.r.id(), 7L, "DBA", 0, 1));
        assertTrue(Files.exists(sidecar(f.root, f.candidate)));
        assertEquals(before, allFacts());
    }

    @Test void physicalSidecarAloneCannotAuthorizeUnknownNotPublishedOrMissingSqlFact() throws Exception {
        requireNative();
        for (String state : Arrays.asList("ABSENT", "UNKNOWN", "NOT_PUBLISHED")) {
            NativeCase f = nativeCase(true);
            if ("ABSENT".equals(state)) jdbc.update("DELETE FROM t_etl_run_reject WHERE id=?", f.r.run);
            else jdbc.update("UPDATE t_etl_run_reject SET observation_json=? WHERE id=?", roleObservation(state, null).toString(), f.r.run);
            Object before = allFacts();
            assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409,
                    () -> access(newStore(), f.root.toString()).open(f.r.run, f.r.id(), 7L, "DBA"));
            assertTrue(Files.exists(sidecar(f.root, f.candidate)));
            assertEquals(before, allFacts());
        }
    }

    @Test void downloadUsesTheVerifiedOpenHandleAndLaterTamperingCannotRewriteStoredConfirmation() throws Exception {
        requireNative(); NativeCase f = nativeCase(false);
        EtlRejectArtifactAccessService access = access(newStore(), f.root.toString());
        Object before = allFacts();
        try (InputStream content = access.open(f.r.run, f.r.id(), 7L, "DBA").getContent()) {
            Path original = data(f.root, f.candidate);
            Files.move(original, temporary.resolve("opened-" + UUID.randomUUID() + ".ndjson"));
            String altered = f.body.replace("\"id\":0", "\"id\":1");
            assertNotEquals(f.body, altered); assertEquals(f.body.length(), altered.length());
            write(original, altered);
            assertArrayEquals(f.body.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(content));
        }
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> access.open(f.r.run, f.r.id(), 7L, "DBA"));
        assertEquals("CONFIRMED", access.read(f.r.run, 7L, "DBA").path("status").asText());
        assertEquals(before, allFacts());
    }

    @Test void selectedPrimaryStrictBridgeKeepsSixFieldsDistinctCountsAndBothPurposeBoundaries() throws Exception {
        requireNative(); NativeCase f = nativeCase(false);
        String mainBody = "{\"id\":11}\n{\"id\":12}\n";
        String mainId = f.r.plan.identity().path("mainArtifactId").asText();
        ObjectNode main = json.createObjectNode().put("artifactId", mainId)
                .put("nodeId", f.r.snapshot.at("/plan/sink/nodeId").asText()).put("format", "NDJSON")
                .put("sizeBytes", mainBody.getBytes(StandardCharsets.UTF_8).length).put("sha256", EtlJdbcCompiler.hash(mainBody)).put("rowCount", 2);
        write(f.root.resolve(mainId + ".ndjson"), mainBody);
        EtlArtifactStore primaryFiles = new EtlArtifactStore(f.root.toString());
        primaryFiles.confirmRejectPrimary(f.r.snapshot, f.r.run, 2L, f.r.hash, main);
        store.transitionRun(f.r.run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(f.r.run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        store.recordResultSummary(f.r.run, 2L, f.r.hash, observation("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 3).put("batchedRows", 2));
        Object before = allFacts();
        EtlArtifactAccessService primary = new EtlArtifactAccessService(newStore(), primaryFiles);
        List<ObjectNode> listed = primary.list(f.r.run, 7L, "DBA");
        assertEquals(1, listed.size()); assertEquals(6, listed.get(0).size());
        assertEquals(2, listed.get(0).path("rowCount").longValue());
        EtlRejectArtifactAccessService reject = access(newStore(), f.root.toString());
        assertEquals(1, reject.read(f.r.run, 7L, "DBA").at("/artifact/rowCount").longValue());
        try (InputStream input = primary.open(f.r.run, mainId, 7L, "DBA").getContent()) {
            assertArrayEquals(mainBody.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(input));
        }
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.open(f.r.run, f.r.id(), 7L, "DBA"));
        assertCode("ETL_REJECT_ARTIFACT_UNAVAILABLE", 409, () -> reject.open(f.r.run, mainId, 7L, "DBA"));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(f.r.snapshot));
        assertEquals(before, allFacts());
        jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?",
                observation("SUCCEEDED", "NONE", "COMMITTED").put("batchedRows", 1).toString(), f.r.run);
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.list(f.r.run, 7L, "DBA"));
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.open(f.r.run, mainId, 7L, "DBA"));
        try (InputStream input = reject.open(f.r.run, f.r.id(), 7L, "DBA").getContent()) {
            assertArrayEquals(f.body.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(input));
        }
    }

    @Test void selectedPrimaryBridgeRechecksSidecarAndSameLengthContentWithoutAnyRepair() throws Exception {
        requireNative(); NativeCase f = nativeCase(true);
        String mainId = f.r.plan.identity().path("mainArtifactId").asText();
        String body = "{\"id\":0}\n";
        ObjectNode main = json.createObjectNode().put("artifactId", mainId)
                .put("nodeId", f.r.snapshot.at("/plan/sink/nodeId").asText()).put("format", "NDJSON")
                .put("sizeBytes", body.getBytes(StandardCharsets.UTF_8).length).put("sha256", EtlJdbcCompiler.hash(body)).put("rowCount", 1);
        Path path = f.root.resolve(mainId + ".ndjson"); write(path, body);
        EtlArtifactStore files = new EtlArtifactStore(f.root.toString());
        ObjectNode confirmed = files.confirmRejectPrimary(f.r.snapshot, f.r.run, 2L, f.r.hash, main);
        Object before = allFacts();
        try (InputStream input = files.openRejectPrimary(f.r.snapshot, confirmed)) {
            Files.move(path, temporary.resolve("main-opened-" + UUID.randomUUID() + ".ndjson"));
            write(path, "{\"id\":1}\n");
            assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), StreamUtils.copyToByteArray(input));
        }
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409,
                () -> files.inspectRejectPrimary(f.r.snapshot, f.r.run, 2L, f.r.hash, mainId));
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> files.openRejectPrimary(f.r.snapshot, confirmed));
        Files.write(path, body.getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
        Files.delete(f.root.resolve(mainId + ".confirmed"));
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> files.openRejectPrimary(f.r.snapshot, confirmed));
        ObjectNode invalid = f.r.snapshot.deepCopy();
        ((ObjectNode) invalid.at("/plan/reject")).put("nodeId", "other");
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> files.inspectRejectPrimary(invalid, f.r.run, 2L,
                EtlFileOutputTestSupport.hash(invalid), mainId));
        assertFalse(Files.exists(f.root.resolve(mainId + ".confirmed")));
        assertEquals(before, allFacts());
    }

    @Test void selectedPrimaryZeroRowsKeepsTheSuccessfulCommittedSummaryGate() throws Exception {
        requireNative(); NativeCase f = nativeCase(true);
        String mainId = f.r.plan.identity().path("mainArtifactId").asText();
        ObjectNode main = json.createObjectNode().put("artifactId", mainId)
                .put("nodeId", f.r.snapshot.at("/plan/sink/nodeId").asText()).put("format", "NDJSON")
                .put("sizeBytes", 0).put("sha256", EtlJdbcCompiler.hash("")).put("rowCount", 0);
        write(f.root.resolve(mainId + ".ndjson"), "");
        EtlArtifactStore files = new EtlArtifactStore(f.root.toString());
        files.confirmRejectPrimary(f.r.snapshot, f.r.run, 2L, f.r.hash, main);
        EtlArtifactAccessService primary = new EtlArtifactAccessService(newStore(), files);
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.list(f.r.run, 7L, "DBA"));
        store.transitionRun(f.r.run, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(f.r.run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        assertCode("ETL_ARTIFACT_UNAVAILABLE", 409, () -> primary.list(f.r.run, 7L, "DBA"));
        store.recordResultSummary(f.r.run, 2L, f.r.hash, observation("SUCCEEDED", "NONE", "COMMITTED")
                .put("readRows", 0).put("batchedRows", 0).put("valueBytes", 0));
        assertEquals(6, primary.list(f.r.run, 7L, "DBA").get(0).size());
        try (InputStream input = primary.open(f.r.run, mainId, 7L, "DBA").getContent()) { assertEquals(-1, input.read()); }
    }

    private NativeCase nativeCase(boolean empty) throws Exception {
        return nativeCase(empty ? 0 : 1);
    }

    private NativeCase nativeCase(int rows) throws Exception {
        Path root = privateRoot(temporary);
        RoleRun r = selected(frozen(root));
        EtlRejectArtifactStore files = new EtlRejectArtifactStore(root.toString());
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < rows; i++) lines.append(envelope(r.plan, i));
        String body = lines.toString();
        ObjectNode candidate = descriptor(r.plan, body).put("rowCount", rows);
        RuntimeExecutionGate gate = TestExecutionGate.ready();
        EtlAdmissionGuard guard = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlFlowStore.RejectPermit permit = store.permitRejectPublication(r.run, 2L, r.hash, repeat('a', 64), 1L,
                candidate, files, guard, gate);
        write(data(root, candidate), body);
        assertEquals("CONFIRMED", store.confirmRejectPublication(permit, repeat('a', 64), 1L).path("status").asText());
        assertJson(candidate, files.inspect(r.plan, r.id()));
        return new NativeCase(root, r, candidate, body);
    }

    private RoleRun selected() {
        ObjectNode snapshot = EtlRejectSnapshotContractTest.snapshot();
        // Non-I/O cases keep their live reservations. Give each run its own frozen storage
        // identity; native cases below retain the identity of their actual private root.
        String storageIdentity = EtlJdbcCompiler.hash(temporary.resolve(UUID.randomUUID().toString()).toString());
        return selected(EtlRejectSnapshotContract.compile((ObjectNode) snapshot.get("definition"),
                (ObjectNode) snapshot.at("/plan/source"), storageIdentity));
    }

    private RoleRun selected(ObjectNode snapshot) {
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Artifact access", "", snapshot.get("definition")).get("id");
        Map<String, Object> version = store.publish(7L, flow, 1L, "publish", graph -> snapshot.deepCopy());
        String versionId = (String) version.get("id");
        String run = (String) store.createRun(7L, flow, versionId, "run", () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
        return new RoleRun(run, versionId, snapshot, hash(run));
    }

    private EtlRejectArtifactAccessService access(EtlFlowStore owning, String root) {
        return new EtlRejectArtifactAccessService(owning, new EtlRejectArtifactStore(root));
    }
    private ObjectNode roleObservation(String status, JsonNode artifact) {
        ObjectNode result = json.createObjectNode().put("schemaVersion", 1).put("status", status);
        if (artifact == null) result.putNull("artifact"); else result.set("artifact", artifact.deepCopy());
        return result;
    }
    private void seed(RoleRun r, ObjectNode observation) {
        jdbc.update("INSERT INTO t_etl_run_reject(id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES (?,?,?,?,?,?)",
                r.run, 2L, r.hash, r.plan.storageBindingHash(), EtlGraphContract.canonical(observation).toString(), new Timestamp(System.currentTimeMillis()));
    }
    private Object allFacts() {
        return Arrays.asList(controls(), jdbc.queryForList("SELECT * FROM t_etl_run_result ORDER BY id"),
                jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics ORDER BY id"), jdbc.queryForList("SELECT * FROM t_etl_run_reject ORDER BY id"));
    }
    private void requireNative() { assumeTrue(nativeHost(), "NOT_EXECUTED: requires native POSIX/unix artifact files"); }
    private static final class RoleRun {
        final String run, version, hash; final ObjectNode snapshot; final EtlRejectArtifactContract.Plan plan;
        RoleRun(String run, String version, ObjectNode snapshot, String hash) {
            this.run = run; this.version = version; this.snapshot = snapshot; this.hash = hash;
            this.plan = EtlRejectSnapshotContract.derive(snapshot, run, 2L, hash);
        }
        String id() { return plan.identity().path("artifactId").asText(); }
    }
    private static final class NativeCase {
        final Path root; final RoleRun r; final ObjectNode candidate; final String body;
        NativeCase(Path root, RoleRun r, ObjectNode candidate, String body) {
            this.root = root; this.r = r; this.candidate = candidate; this.body = body;
        }
    }
}
