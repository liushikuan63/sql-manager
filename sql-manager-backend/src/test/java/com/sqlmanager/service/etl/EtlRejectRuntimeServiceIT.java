package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/**
 * Java 8 parent, actual Java 21 ELF child, owning H2 transactions and native private files.
 * Missing explicit child paths or an unsupported host is a skip, never runtime acceptance.
 * No script process, synthetic protocol peer, source/factory injection or admission bypass.
 */
@Timeout(100)
class EtlRejectRuntimeServiceIT extends EtlResultSummaryFixture {
    private static final long ACTOR = 7L;
    private static final String INPUT = "{\"id\":-1,\"amount\":1.2300,\"flag\":false}\n"
            + "{\"id\":null,\"amount\":1.2300,\"flag\":null}\n"
            + "{\"id\":0,\"amount\":1.2300,\"flag\":false}\n"
            + "{\"id\":2,\"amount\":1.2300,\"flag\":true}\n";
    private static final String PRIMARY = "{\"id\":0,\"amount\":1.2300,\"flag\":false}\n"
            + "{\"id\":2,\"amount\":1.2300,\"flag\":true}\n";
    @TempDir Path temporary;
    Path workerJava, workerJar;
    String workerSha256, childVersion;

    @BeforeEach void requireExplicitNativeChild() throws Exception {
        String javaProperty = System.getProperty("etl.reject.runtime.java");
        String jarProperty = System.getProperty("etl.reject.runtime.workerJar");
        assumeTrue(javaProperty != null && !javaProperty.trim().isEmpty()
                        && jarProperty != null && !jarProperty.trim().isEmpty(),
                "NOT_RUN: supply etl.reject.runtime.java and etl.reject.runtime.workerJar for an actual Java 21 child");
        assumeTrue(System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("linux")
                        && "/".equals(FileSystems.getDefault().getSeparator())
                        && FileSystems.getDefault().supportedFileAttributeViews().containsAll(Arrays.asList("posix", "unix")),
                "NOT_RUN: this service IT needs Linux native POSIX/unix identity, not Windows bind-mounted publication");
        assertEquals("1.8", System.getProperty("java.specification.version"), "The service parent must really be Java 8");
        workerJava = Paths.get(javaProperty).normalize();
        workerJar = Paths.get(jarProperty).normalize();
        assertTrue(workerJava.isAbsolute() && workerJar.isAbsolute());
        assertTrue(Files.isRegularFile(workerJava) && Files.isExecutable(workerJava));
        assertTrue(Files.isRegularFile(workerJar, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(workerJar));
        try (InputStream input = Files.newInputStream(workerJava)) {
            byte[] magic = new byte[4];
            int read = 0;
            while (read < magic.length) {
                int count = input.read(magic, read, magic.length - read);
                if (count < 0) break;
                read += count;
            }
            assertEquals(4, read);
            assertArrayEquals(new byte[]{0x7f, 'E', 'L', 'F'}, magic, "Child java must be a native ELF executable, not a script");
        }
        workerSha256 = hash(Files.readAllBytes(workerJar));
        String expected = System.getProperty("etl.reject.runtime.workerSha256");
        if (expected != null) assertEquals(expected, workerSha256, "The mounted JAR must equal the runner's frozen JAR");
        Path versionLog = temporary.resolve("java21-version.log");
        Process version = new ProcessBuilder(workerJava.toString(), "-version")
                .redirectErrorStream(true).redirectOutput(versionLog.toFile()).start();
        try {
            assertTrue(version.waitFor(15, TimeUnit.SECONDS), "Actual child java -version did not terminate");
            assertEquals(0, version.exitValue());
            childVersion = new String(Files.readAllBytes(versionLog), StandardCharsets.UTF_8);
            assertTrue(childVersion.matches("(?s).*version \"21(?:[.\"][^\\r\\n]*).*"), childVersion);
        } finally {
            if (version.isAlive()) {
                version.destroyForcibly();
                version.waitFor(5, TimeUnit.SECONDS);
            }
        }
        System.out.println("REJECT_SERVICE_RUNTIME parent=" + System.getProperty("java.version")
                + " workerSha256=" + workerSha256 + " java=" + workerJava);
    }

    @Test void mixedSuccessPersistsIndependentFactsAndAllowsAnotherActualRunOnTheSameRoot() throws Exception {
        try (Fixture f = new Fixture()) {
            Published published = f.publish(null);
            Facts first = f.run(published, "mixed-first", "SUCCEEDED", 1);
            f.assertFacts(first, true);
            byte[] firstPrimary = Files.readAllBytes(first.primaryData);
            byte[] firstReject = Files.readAllBytes(first.rejectData);

            Map<String, Object> replay = f.service.createRun(ACTOR, published.flow, published.version, "mixed-first");
            assertEquals(first.run, replay.get("id"));
            assertEquals(1, f.children.size(), "Idempotent replay must not launch another child");

            Facts second = f.run(published, "mixed-second", "SUCCEEDED", 2);
            f.assertFacts(second, true);
            assertNotEquals(first.run, second.run);
            assertNotEquals(first.primaryId, second.primaryId);
            assertNotEquals(first.rejectId, second.rejectId);
            assertArrayEquals(firstPrimary, Files.readAllBytes(first.primaryData));
            assertArrayEquals(firstReject, Files.readAllBytes(first.rejectData));
            assertEquals(0, f.allLocks(), "Both settled runs must release their shared root reservation");
            f.assertSourceAndNoJdbc();
        }
    }

    @Test void thresholdFailureConfirmsFullRejectKeepsPrimaryAbsentAndThenAllowsSameRootSuccess() throws Exception {
        try (Fixture f = new Fixture()) {
            Published threshold = f.publish(0L);
            Facts failed = f.run(threshold, "threshold", "FAILED", 1);
            f.assertFacts(failed, false);
            byte[] confirmedRejected = Files.readAllBytes(failed.rejectData);

            Published passing = f.publish(null);
            assertEquals(threshold.snapshot.get("targetKeys"), passing.snapshot.get("targetKeys"),
                    "The second flow must reserve the same actual output root");
            Facts succeeded = f.run(passing, "after-threshold", "SUCCEEDED", 2);
            f.assertFacts(succeeded, true);
            assertNotEquals(failed.run, succeeded.run);
            assertNotEquals(failed.rejectId, succeeded.rejectId);
            assertArrayEquals(confirmedRejected, Files.readAllBytes(failed.rejectData));
            assertFalse(Files.exists(failed.primaryData, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(failed.primarySidecar, LinkOption.NOFOLLOW_LINKS));
            assertEquals(0, f.allLocks(), "A primary rollback plus confirmed reject must not strand the shared root");
            f.assertSourceAndNoJdbc();
        }
    }

    private final class Fixture implements AutoCloseable {
        final Path inputRoot = privateDirectory(temporary.resolve("input"));
        final Path outputRoot = privateDirectory(temporary.resolve("output"));
        final RuntimeExecutionGate gate = TestExecutionGate.ready();
        final EtlFileStore files = new EtlFileStore(inputRoot.toString());
        final EtlArtifactStore artifacts = new EtlArtifactStore(outputRoot.toString());
        final EtlRejectArtifactStore rejected = new EtlRejectArtifactStore(outputRoot.toString());
        final DataSourceMapper sources = mock(DataSourceMapper.class);
        final JdbcConnectionFactory connections = mock(JdbcConnectionFactory.class);
        final DataSourcePasswordCipher cipher = mock(DataSourcePasswordCipher.class);
        final EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        final EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, connections, gate, files, new EtlHttpPolicy(""), artifacts);
        final List<Process> children = new CopyOnWriteArrayList<>();
        final List<ExpectedChild> expectedChildren = new ArrayList<>();
        final String asset;
        final EtlRunService service;

        Fixture() throws Exception {
            byte[] input = INPUT.getBytes(StandardCharsets.UTF_8);
            asset = (String) files.put(ACTOR, UUID.randomUUID().toString(), input.length, hash(input),
                    new ByteArrayInputStream(input)).get("assetId");
            service = new EtlRunService(store, files, artifacts, rejected, new EtlHttpPolicy(""), admission,
                    sources, cipher, gate, json, workerJava.toString(), workerJar.toString()) {
                @Override Process startWorker(String[] command, boolean reject) throws IOException {
                    assertTrue(reject);
                    assertArrayEquals(new String[]{workerJava.toString(), workerJar.toString()}, command);
                    Process child = super.startWorker(command, reject);
                    children.add(child); // Observe only: super starts the actual production ProcessBuilder.
                    return child;
                }
            };
            service.recoverUnfinishedRuns();
        }

        Published publish(Long threshold) {
            ObjectNode graph = graph(asset, threshold);
            String flow = (String) store.create(ACTOR, UUID.randomUUID().toString(), "Actual reject child", "", graph).get("id");
            Map<String, Object> published = store.publish(ACTOR, flow, 1L, "publish", compiler::compile);
            Map<String, Object> version = newStore().getVersion(flow, (String) published.get("id"));
            assertEquals(published.get("snapshotHash"), version.get("snapshotHash"));
            ObjectNode frozen = ((ObjectNode) version.get("snapshot")).deepCopy();
            assertEquals(EtlRejectSnapshotContract.CAPABILITY, frozen.get("capabilityVersion").asText());
            assertEquals(0, frozen.get("connections").size());
            return new Published(flow, (String) version.get("id"), frozen);
        }

        Facts run(Published published, String key, String status, int childCount) throws Exception {
            assertTrue(Arrays.asList("SUCCEEDED", "FAILED").contains(status));
            assertEquals(childCount - 1, children.size(), "Exactly one new actual child is expected for this run");
            assertEquals(childCount - 1, expectedChildren.size(), "Run ordinals must advance by one");
            assertChildHistory();
            Map<String, Object> accepted = service.createRun(ACTOR, published.flow, published.version, key);
            String run = (String) accepted.get("id");
            assertFalse(expectedChildren.stream().anyMatch(previous -> previous.run.equals(run)));
            ExpectedChild expected = new ExpectedChild(childCount, run, status, "SUCCEEDED".equals(status) ? 0 : 1,
                    (String) accepted.get("snapshotHash"));
            expectedChildren.add(expected);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (System.nanoTime() < deadline) {
                Map<String, Object> current = newStore().getRun(run);
                String currentStatus = (String) current.get("status");
                assertNotEquals("COMMIT_OUTCOME_UNKNOWN", currentStatus,
                        "Unknown outcome must stop the case before another run is started");
                boolean stopped = children.size() == childCount && children.stream().noneMatch(Process::isAlive);
                if (stopped && Arrays.asList("FAILED", "SUCCEEDED", "CANCELLED").contains(currentStatus)) {
                    assertEquals(status, currentStatus, "Actual worker reached the wrong terminal state");
                }
                if (status.equals(currentStatus) && stopped && locks(run) == 0
                        && count("t_etl_run_result", run) == 1 && count("t_etl_run_diagnostics", run) == 1
                        && count("t_etl_run_reject", run) == 1) {
                    expected.process = children.get(childCount - 1);
                    expected.generation = ((Number) current.get("executionGeneration")).longValue();
                    assertChildHistory();
                    return new Facts(run, current, newStore().getRunDetails(run), published.snapshot, outputRoot);
                }
                Thread.sleep(20);
            }
            fail("Actual service did not fully settle: run=" + run + " status=" + store.getRun(run).get("status")
                    + " locks=" + locks(run) + " children=" + children.size()
                    + " alive=" + children.stream().filter(Process::isAlive).count());
            throw new AssertionError("unreachable");
        }

        void assertChildHistory() {
            assertEquals(expectedChildren.size(), children.size());
            for (int index = 0; index < expectedChildren.size(); index++) {
                ExpectedChild expected = expectedChildren.get(index);
                assertEquals(index + 1, expected.ordinal);
                assertNotNull(expected.process, "The owning run must be bound to its one actual child");
                assertSame(children.get(index), expected.process, "A historical run must retain its original Process");
                assertFalse(expected.process.isAlive());
                Map<String, Object> current = newStore().getRun(expected.run);
                assertEquals(expected.status, current.get("status"), "The owning run's status must remain settled");
                assertEquals(expected.generation, ((Number) current.get("executionGeneration")).longValue());
                assertEquals(expected.snapshotHash, current.get("snapshotHash"));
                JsonNode summary = (JsonNode) newStore().getRunDetails(expected.run).get("resultSummary");
                assertNotNull(summary);
                assertEquals(expected.status, summary.path("status").asText());
                assertEquals(expected.exitCode, expected.process.exitValue(),
                        "Actual child exit must match its own independently expected run status: " + expected.run);
            }
        }

        void assertFacts(Facts facts, boolean committed) throws Exception {
            assertEquals(committed ? "SUCCEEDED" : "FAILED", facts.summary.path("status").asText());
            assertEquals(committed ? "NONE" : "INVALID_VALUE", facts.summary.path("code").asText());
            assertEquals(committed ? "COMMITTED" : "ROLLED_BACK", facts.summary.path("targetState").asText());
            assertEquals(7, facts.summary.size(), "The legacy summary stays seven fields");
            assertEquals(4, facts.summary.path("readRows").longValue());
            assertEquals(2, facts.summary.path("batchedRows").longValue(), "Sink staging output is not commit evidence");
            assertTrue(facts.summary.path("valueBytes").longValue() > 0);
            assertTrue(facts.summary.path("elapsedMillis").longValue() >= 0);
            assertJson(facts.summary, json.readTree(jdbc.queryForObject(
                    "SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, facts.run)));
            assertJson(facts.diagnostics, EtlNodeDiagnostics.normalize(facts.diagnostics, facts.snapshot));
            assertJson(facts.diagnostics, json.readTree(jdbc.queryForObject(
                    "SELECT diagnostics_json FROM t_etl_run_diagnostics WHERE id=?", String.class, facts.run)));
            assertNode(facts.diagnostics, "read", 4, 4, 0);
            assertNode(facts.diagnostics, "guard", 4, 2, 2);
            assertNode(facts.diagnostics, "write", 2, 2, 0);
            assertEquals(committed ? 2 : 3, facts.diagnostics.path("events").size());
            assertFalse(facts.diagnostics.path("eventsTruncated").booleanValue());
            for (JsonNode event : facts.diagnostics.path("events")) {
                assertEquals("TRANSFORM_VALUE_INVALID", event.path("code").asText());
                assertEquals("guard", event.path("nodeId").asText());
                zeroIndex(event, "ruleIndex"); zeroIndex(event, "fieldIndex");
            }
            for (String table : Arrays.asList("t_etl_run_result", "t_etl_run_diagnostics", "t_etl_run_reject")) {
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                                + " WHERE id=? AND execution_generation=? AND snapshot_hash=?", Integer.class,
                        facts.run, facts.generation, facts.hash));
            }
            EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(facts.snapshot,
                    facts.run, facts.generation, facts.hash);
            ObjectNode observation = newStore().getRejectArtifactObservation(facts.run, facts.generation, facts.hash);
            assertEquals("CONFIRMED", observation.path("status").asText());
            assertJson(observation, EtlRejectArtifactContract.normalize(observation, plan));
            assertJson(observation, json.readTree(jdbc.queryForObject(
                    "SELECT observation_json FROM t_etl_run_reject WHERE id=?", String.class, facts.run)));
            assertEquals(plan.storageBindingHash(), jdbc.queryForObject(
                    "SELECT plan_hash FROM t_etl_run_reject WHERE id=?", String.class, facts.run));
            ObjectNode descriptor = (ObjectNode) observation.get("artifact");
            assertEquals(2, descriptor.path("rowCount").longValue());
            assertEquals(facts.rejectId, descriptor.path("artifactId").asText());
            assertEquals(facts.primaryId, descriptor.path("mainArtifactId").asText());
            assertJson(descriptor, rejected.inspect(plan, facts.rejectId));
            byte[] rejectBytes;
            try (InputStream input = rejected.open(plan, descriptor)) { rejectBytes = bytes(input); }
            assertEquals(rejectBytes.length, descriptor.path("sizeBytes").longValue());
            assertEquals(hash(rejectBytes), descriptor.path("sha256").asText());
            assertArrayEquals(rejectBytes, Files.readAllBytes(facts.rejectData));
            assertRejectRows(rejectBytes);
            privateFile(facts.rejectData); privateFile(facts.rejectSidecar);
            if (committed) {
                assertEquals(PRIMARY, new String(Files.readAllBytes(facts.primaryData), StandardCharsets.UTF_8));
                ObjectNode metadata = (ObjectNode) json.readTree(Files.readAllBytes(facts.primarySidecar));
                assertEquals(facts.run, metadata.path("runId").asText());
                assertEquals(facts.generation, metadata.path("generation").longValue());
                assertEquals(facts.hash, metadata.path("snapshotHash").asText());
                assertEquals(facts.primaryId, metadata.path("artifactId").asText());
                assertEquals("write", metadata.path("nodeId").asText());
                assertEquals("NDJSON", metadata.path("format").asText());
                assertEquals(2, metadata.path("rowCount").longValue());
                byte[] primary = Files.readAllBytes(facts.primaryData);
                assertEquals(primary.length, metadata.path("sizeBytes").longValue());
                assertEquals(hash(primary), metadata.path("sha256").asText());
                assertEquals(facts.snapshot.at("/plan/sink/storageIdentity"), metadata.get("storageIdentity"));
                privateFile(facts.primaryData); privateFile(facts.primarySidecar);
            } else {
                assertFalse(Files.exists(facts.primaryData, LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(facts.primarySidecar, LinkOption.NOFOLLOW_LINKS));
            }
            assertEquals(0, locks(facts.run));
            retain(facts, observation, committed, plan.storageBindingHash());
        }

        void assertSourceAndNoJdbc() throws Exception {
            assertArrayEquals(INPUT.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(inputRoot.resolve(asset + ".blob")));
            verifyNoInteractions(sources, connections, cipher);
        }
        int locks(String run) { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, run); }
        int allLocks() { return jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock", Integer.class); }
        int count(String table, String run) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id=?", Integer.class, run); }

        void retain(Facts facts, ObjectNode reject, boolean committed, String rejectPlanHash) throws Exception {
            String destination = System.getProperty("etl.reject.runtime.evidenceDir");
            if (destination == null || destination.trim().isEmpty()) return;
            assertChildHistory();
            ExpectedChild owning = expectedChildren.get(expectedChildren.size() - 1);
            assertEquals(facts.run, owning.run);
            assertEquals(facts.generation, owning.generation);
            assertEquals(facts.hash, owning.snapshotHash);
            Path base = Paths.get(destination).normalize();
            assertTrue(base.isAbsolute());
            Files.createDirectories(base);
            Path runDirectory = Files.createDirectory(base.resolve(facts.run));
            ObjectNode proof = json.createObjectNode().put("runId", facts.run).put("generation", facts.generation)
                    .put("snapshotHash", facts.hash).put("workerSha256", workerSha256).put("rejectPlanHash", rejectPlanHash)
                    .put("parentJavaVersion", System.getProperty("java.version")).put("childJavaVersion", childVersion)
                    .put("runOrdinal", owning.ordinal).put("actualChildrenExited", children.size()).put("remainingRootLocks", allLocks())
                    .put("primaryDataPresent", committed).put("primarySidecarPresent", committed);
            ArrayNode childExitCodes = proof.putArray("actualChildExitCodes");
            ArrayNode childResults = proof.putArray("childResults");
            for (ExpectedChild expected : expectedChildren) {
                Map<String, Object> current = newStore().getRun(expected.run);
                int actualExitCode = expected.process.exitValue();
                childExitCodes.add(actualExitCode);
                childResults.addObject().put("ordinal", expected.ordinal).put("runId", expected.run)
                        .put("generation", ((Number) current.get("executionGeneration")).longValue())
                        .put("snapshotHash", (String) current.get("snapshotHash")).put("status", (String) current.get("status"))
                        .put("expectedStatus", expected.status).put("expectedExitCode", expected.exitCode)
                        .put("actualExitCode", actualExitCode);
            }
            proof.set("snapshot", facts.snapshot); proof.set("resultSummary", facts.summary);
            proof.set("nodeDiagnostics", facts.diagnostics); proof.set("rejectArtifact", reject);
            Files.write(runDirectory.resolve("readback.json"), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(proof), StandardOpenOption.CREATE_NEW);
            for (Path file : Arrays.asList(facts.primaryData, facts.primarySidecar, facts.rejectData, facts.rejectSidecar)) {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) Files.copy(file, runDirectory.resolve(file.getFileName()));
            }
        }
        @Override public void close() { service.close(); }
    }

    private static ObjectNode graph(String asset, Long threshold) {
        ObjectNode graph = EtlFileOutputTestSupport.JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode source = nodes.addObject().put("id", "read").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", asset).put("format", "NDJSON");
        ArrayNode fields = source.putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", true);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 30).put("scale", 8);
        fields.addObject().put("name", "flag").put("type", "BOOLEAN").put("nullable", true);
        ObjectNode assertion = nodes.addObject().put("id", "guard").put("kind", "ASSERT").putObject("config");
        assertion.putObject("predicate").put("op", "GE").put("field", "id").put("value", 0);
        ObjectNode quality = assertion.putObject("quality").put("action", "REJECT");
        if (threshold != null) quality.put("maxFailures", threshold);
        nodes.addObject().put("id", "write").put("kind", "FILE_SINK").putObject("config").put("format", "NDJSON")
                .put("maxRows", 10).put("maxBytes", 8388608).put("maxValueBytes", 4096).put("timeoutSeconds", 20);
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "guard").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "guard").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        return graph;
    }

    private void assertRejectRows(byte[] raw) throws Exception {
        String[] lines = new String(raw, StandardCharsets.UTF_8).split("\n", -1);
        assertEquals(3, lines.length); assertEquals("", lines[2]);
        for (int index = 0; index < 2; index++) {
            JsonNode row = json.readTree(lines[index]);
            assertEquals(5, row.size()); assertEquals(1, row.path("schemaVersion").intValue());
            assertEquals("guard", row.path("nodeId").asText());
            zeroIndex(row, "ruleIndex"); zeroIndex(row, "fieldIndex");
            assertEquals(3, row.path("record").size());
            if (index == 0) {
                assertEquals(-1, row.at("/record/id").longValue());
                assertTrue(row.at("/record/flag").isBoolean()); assertFalse(row.at("/record/flag").booleanValue());
            } else {
                assertTrue(row.at("/record/id").isNull()); assertTrue(row.at("/record/flag").isNull());
            }
            assertEquals(0, row.at("/record/amount").decimalValue().compareTo(new java.math.BigDecimal("1.2300")));
        }
    }
    private static void assertNode(JsonNode diagnostics, String id, long input, long output, long rejected) {
        JsonNode found = null;
        for (JsonNode node : diagnostics.path("nodes")) if (id.equals(node.path("nodeId").asText())) found = node;
        assertNotNull(found, id); assertEquals(input, found.path("input").longValue());
        assertEquals(output, found.path("output").longValue()); assertEquals(rejected, found.path("rejected").longValue());
        assertEquals(0, found.path("dropped").longValue());
        JsonNode error = found.get("error");
        if (rejected > 0) {
            assertNotNull(error); assertTrue(error.isObject()); assertEquals(3, error.size());
            assertEquals("TRANSFORM_VALUE_INVALID", error.path("code").asText());
            zeroIndex(error, "ruleIndex"); zeroIndex(error, "fieldIndex");
        } else {
            assertNotNull(error); assertTrue(error.isNull());
        }
    }
    private static void zeroIndex(JsonNode parent, String field) {
        JsonNode index = parent.get(field);
        assertNotNull(index); assertTrue(index.isIntegralNumber()); assertEquals(0, index.intValue());
    }
    private static void assertJson(JsonNode expected, JsonNode actual) {
        assertEquals(EtlGraphContract.canonical(expected).toString(), EtlGraphContract.canonical(actual).toString());
    }
    private static Path privateDirectory(Path path) {
        try { return Files.createDirectory(path, PosixFilePermissions.asFileAttribute(EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
    }
    private static void privateFile(Path path) throws Exception {
        assertTrue(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)); assertFalse(Files.isSymbolicLink(path));
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(path));
        assertNotNull(Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey());
    }
    private static byte[] bytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int count;
        while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        return output.toByteArray();
    }
    private static String hash(byte[] raw) throws Exception {
        StringBuilder result = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(raw)) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
    private static final class Published {
        final String flow, version; final ObjectNode snapshot;
        Published(String flow, String version, ObjectNode snapshot) { this.flow = flow; this.version = version; this.snapshot = snapshot; }
    }
    private static final class ExpectedChild {
        final int ordinal, exitCode;
        final String run, status, snapshotHash;
        Process process;
        long generation;
        ExpectedChild(int ordinal, String run, String status, int exitCode, String snapshotHash) {
            this.ordinal = ordinal; this.run = run; this.status = status;
            this.exitCode = exitCode; this.snapshotHash = snapshotHash;
        }
    }
    private static final class Facts {
        final String run, hash, primaryId, rejectId;
        final long generation;
        final ObjectNode snapshot;
        final JsonNode summary, diagnostics;
        final Path primaryData, primarySidecar, rejectData, rejectSidecar;
        Facts(String run, Map<String, Object> current, Map<String, Object> detail, ObjectNode snapshot, Path root) {
            this.run = run; this.hash = (String) current.get("snapshotHash");
            this.generation = ((Number) current.get("executionGeneration")).longValue(); this.snapshot = snapshot.deepCopy();
            summary = (JsonNode) detail.get("resultSummary"); diagnostics = (JsonNode) detail.get("nodeDiagnostics");
            EtlRejectArtifactContract.Plan plan = EtlRejectSnapshotContract.derive(snapshot, run, generation, hash);
            primaryId = plan.identity().path("mainArtifactId").asText(); rejectId = plan.identity().path("artifactId").asText();
            primaryData = root.resolve(primaryId + ".ndjson"); primarySidecar = root.resolve(primaryId + ".confirmed");
            rejectData = root.resolve(rejectId + ".ndjson"); rejectSidecar = root.resolve(rejectId + ".reject-confirmed");
        }
    }
}
