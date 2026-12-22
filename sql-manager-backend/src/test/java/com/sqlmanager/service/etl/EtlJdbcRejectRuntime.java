package com.sqlmanager.service.etl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.ecosystem.EcosystemService;
import com.sqlmanager.service.ecosystem.EtlReplayReceiptStore;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Real H2 management database and isolated JDBC targets; the PG path also starts the Java 21 worker. */
abstract class EtlJdbcRejectRuntime extends EtlResultSummaryFixture {
    static final long ACTOR = 7L;
    @TempDir Path root;
    final String table = "df28-reject-" + UUID.randomUUID().toString().replace("-", "");
    final List<Process> children = new CopyOnWriteArrayList<>();
    final RuntimeExecutionGate gate = TestExecutionGate.ready();
    DataSourceMapper sources;
    private JdbcConnectionFactory connections;
    private EtlJdbcCompiler compiler;
    private EtlRunService runs;
    private EtlAdmissionGuard admission;
    private DataSourcePasswordCipher cipher;
    DataSourceCredentialResolver credentials;
    private EtlRejectArtifactStore rejected;
    long dataSourceId;
    Path input, output, patches;

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.trim().isEmpty(), "Required isolated IT setting: " + name);
        return value;
    }

    private Path privateDir(String name) throws IOException {
        return Files.createDirectory(root.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private void checkWorker(Path java, Path jar) throws Exception {
        assertEquals("1.8", System.getProperty("java.specification.version"));
        assertEquals("Linux", System.getProperty("os.name"));
        assertTrue(java.isAbsolute() && Files.isRegularFile(java) && Files.isExecutable(java));
        assertTrue(jar.isAbsolute() && Files.isRegularFile(jar) && Files.isReadable(jar));
        try (DataInputStream input = new DataInputStream(Files.newInputStream(java))) {
            assertEquals(0x7f454c46, input.readInt(), "Native Linux executable required");
        }
        Path log = root.resolve("worker-version.log");
        Process version = new ProcessBuilder(java.toString(), "-version")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(version.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, version.exitValue());
            assertTrue(new String(Files.readAllBytes(log), StandardCharsets.UTF_8)
                    .matches("(?s).*version \"21[.\"].*"), "Expected Java 21");
        } finally {
            if (version.isAlive()) version.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    void configureManagement(String dialect, String prefix) throws Exception {
        assertTrue(required(prefix + "CONTAINER").matches("df28-[a-zA-Z0-9_.-]+"));
        int port = Integer.parseInt(required(prefix + "PORT"));
        assertTrue(port > 1024 && port <= 65535 && port != 5432 && port != 3306);
        assertEquals("df28_it", required(prefix + "DATABASE"));
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v12-h2.sql"),
                new ClassPathResource("sql/migration/v13-h2.sql")).execute(dataSource);
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLogImpl(NoLoggingImpl.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(config);
        SqlSessionFactory sessions = factory.getObject();
        sessions.getConfiguration().addMapper(DataSourceMapper.class);
        sources = new SqlSessionTemplate(sessions).getMapper(DataSourceMapper.class);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        cipher = new DataSourcePasswordCipher(Base64.getEncoder().encodeToString(key));
        credentials = new DataSourceCredentialResolver(cipher);
        connections = new JdbcConnectionFactory(credentials, gate, null);

        DataSource source = new DataSource();
        source.setName("df28-it");
        source.setDbType(dialect);
        source.setHost("127.0.0.1");
        source.setPort(port);
        source.setDbName("df28_it");
        source.setUsername(required(prefix + "USER"));
        source.setPassword(cipher.encrypt(required(prefix + "PASSWORD")));
        source.setCharset("UTF-8");
        source.setCreateBy(ACTOR);
        source.setCreateTime(LocalDateTime.now());
        source.setUpdateTime(source.getCreateTime());
        source.setDeleted(0);
        assertEquals(1, sources.insert(source));
        dataSourceId = source.getId();
        DataSource stored = sources.selectById(dataSourceId);
        assertEquals(dialect, stored.getDbType());
        assertTrue(cipher.isEncrypted(stored.getPassword()));
    }

    Connection target() throws Exception {
        return connections.getConnection(sources.selectById(dataSourceId));
    }

    static void assertMappedIdentity(JsonNode snapshot, String table, String marker) {
        JsonNode sink = snapshot.at("/plan/sink");
        assertEquals(table, sink.path("table").textValue());
        assertEquals("id", sink.at("/columns/0/name").textValue());
        assertTrue(sink.at("/columns/0/autoIncrement").booleanValue());
        assertEquals(marker, sink.at("/columns/1/name").textValue());
        assertEquals("id", snapshot.at("/plan/mappings/0/target").textValue());
        assertEquals(marker, snapshot.at("/plan/mappings/1/target").textValue());
    }

    String launch(String inputRows) throws Exception {
        Path java = Paths.get(required("DF28_WORKER_JAVA")).normalize();
        Path jar = Paths.get(required("DF28_WORKER_JAR")).normalize();
        checkWorker(java, jar);
        configureManagement("POSTGRESQL", "DF28_PG_");
        try (Connection connection = target(); Statement sql = connection.createStatement()) {
            assertEquals("PostgreSQL", connection.getMetaData().getDatabaseProductName());
            assertEquals(16, connection.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", connection.getCatalog());
            // A writer dropping the mapped key must not accidentally generate the expected IDs 1 and 2.
            sql.execute("CREATE TABLE public.\"" + table + "\" (id BIGINT GENERATED ALWAYS AS IDENTITY "
                    + "(START WITH 1000) PRIMARY KEY, \"标记\" BIGINT NOT NULL, \"备注\" VARCHAR(8))");
            try (PreparedStatement check = connection.prepareStatement("SELECT identity_generation, identity_start FROM "
                    + "information_schema.columns WHERE table_schema='public' AND table_name=? AND column_name='id'")) {
                check.setString(1, table);
                try (ResultSet rows = check.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("ALWAYS", rows.getString(1));
                    assertEquals("1000", rows.getString(2));
                    assertFalse(rows.next());
                }
            }
        }
        assertTrue(targetRows().isEmpty());
        input = privateDir("input");
        output = privateDir("output");
        patches = privateDir("patches");
        EtlFileStore files = new EtlFileStore(input.toString());
        EtlArtifactStore artifacts = new EtlArtifactStore(output.toString());
        rejected = new EtlRejectArtifactStore(output.toString());
        EtlHttpPolicy policy = new EtlHttpPolicy("");
        compiler = new EtlJdbcCompiler(sources, connections, gate, files, policy, artifacts);
        compiler.setCredentialResolver(credentials);
        admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        runs = new EtlRunService(store, files, artifacts, rejected, policy, admission,
                sources, cipher, gate, json, java.toString(), jar.toString()) {
            @Override Process startWorker(String[] command, boolean reject) throws IOException {
                assertTrue(reject);
                assertArrayEquals(new String[]{java.toString(), jar.toString()}, command);
                Process child = super.startWorker(command, reject);
                children.add(child);
                return child;
            }
        };
        runs.setDataSourceCredentialResolver(credentials);
        runs.recoverUnfinishedRuns();
        byte[] bytes = inputRows.getBytes(StandardCharsets.UTF_8);
        return (String) files.put(ACTOR, UUID.randomUUID().toString(), bytes.length, EtlJdbcCompiler.hash(inputRows),
                new ByteArrayInputStream(bytes)).get("assetId");
    }

    /** Include physical row versions so even an UPDATE of identical values is visible. */
    Map<String, String> targetRows() throws Exception {
        Map<String, String> rows = new TreeMap<>();
        try (Connection connection = target(); Statement sql = connection.createStatement();
             ResultSet rs = sql.executeQuery("SELECT id, \"标记\", xmin::text, ctid::text, \"备注\" FROM public.\"" + table + "\"")) {
            while (rs.next()) {
                assertNull(rs.getString(5), "Unmapped optional column must stay NULL");
                assertNull(rows.put(rs.getLong(1) + ":" + rs.getLong(2), rs.getString(3) + ":" + rs.getString(4)));
            }
        }
        return rows;
    }

    String publishAndRun(ObjectNode graph, String capability, int ordinal) throws InterruptedException {
        boolean jdbcSink = "JDBC_SINK".equals(graph.at("/nodes/2/kind").asText());
        String flow = (String) store.create(ACTOR, UUID.randomUUID().toString(), "DF28 reject", "", graph).get("id");
        Map<String, Object> published = store.publish(ACTOR, flow, 1L, "publish", compiler::compile);
        String version = (String) published.get("id");
        Map<String, Object> frozen = newStore().getVersion(flow, version);
        JsonNode snapshot = (JsonNode) frozen.get("snapshot");
        assertEquals(capability, snapshot.path("capabilityVersion").asText());
        assertEquals(jdbcSink ? 1 : 0, snapshot.path("connections").size());
        assertEquals(jdbcSink ? 2 : 1, snapshot.path("targetKeys").size());
        if (jdbcSink) {
            assertMappedIdentity(snapshot, table, "标记");
            assertEquals(2, snapshot.at("/plan/mappings").size());
            assertEquals("备注", snapshot.at("/plan/sink/columns/2/name").textValue());
            assertTrue(snapshot.at("/plan/sink/columns/2/nullable").booleanValue());
        }
        assertEquals(ordinal - 1, children.size());
        String run = (String) runs.createRun(ACTOR, flow, version, "df28-" + ordinal).get("id");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            Map<String, Object> state = newStore().getRun(run);
            Object status = state.get("status");
            if (Arrays.asList("FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN").contains(status)) {
                // The base run row has no error code. Read the generation-bound RESULT or supervisor fact.
                Object code = newStore().getRunFacts(run).get("errorCode");
                fail("Actual worker failed: " + run + " status=" + status + " code=" + code);
            }
            if ("SUCCEEDED".equals(status) && children.size() == ordinal
                    && !children.get(ordinal - 1).isAlive() && !store.hasTargetLocks()) {
                assertEquals(0, children.get(ordinal - 1).exitValue());
                assertEquals(frozen.get("snapshotHash"), state.get("snapshotHash"));
                return run;
            }
            Thread.sleep(25);
        }
        return fail("Worker did not settle: " + run + " status=" + store.getRun(run).get("status")
                + " children=" + children.size() + " locked=" + store.hasTargetLocks());
    }

    EtlReconcileService reconcile() {
        return new EtlReconcileService(jdbc, sources, connections, newStore(), json);
    }

    EtlReplayReceiptStore receipts() {
        return new EtlReplayReceiptStore(jdbc, new DataSourceTransactionManager(dataSource), json);
    }

    EcosystemService ecosystem() {
        EcosystemService service = new EcosystemService(patches.toString());
        service.setEtlRunService(runs);
        service.setAdmissionGuard(admission);
        service.setEtlFlowStore(newStore());
        service.setDataSourceMapper(sources);
        service.setJdbcConnectionFactory(connections);
        service.setReplayReceiptStore(receipts());
        service.setRejectArtifactAccessService(new EtlRejectArtifactAccessService(newStore(), rejected));
        return service;
    }

    @AfterEach void shutdown() {
        if (runs != null) runs.close();
    }
}
