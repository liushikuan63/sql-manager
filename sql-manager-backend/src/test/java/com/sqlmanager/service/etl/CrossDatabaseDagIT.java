package com.sqlmanager.service.etl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.DataSourceCredentialResolver;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.TestExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit IT: H2 holds management state only. The launcher owns two disposable df28-* containers;
 * each invocation creates entirely new tables and never drops or reuses any existing table.
 */
class CrossDatabaseDagIT extends EtlResultSummaryFixture {
    private static final long ACTOR = 7L;
    private static final int PG = 1, MYSQL = 2;
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String orders = "df28orders" + suffix, rates = "df28rates" + suffix;
    private final String report = "df28report" + suffix, audit = "df28audit" + suffix;
    private final RuntimeExecutionGate gate = TestExecutionGate.ready();
    private final List<Process> workers = new CopyOnWriteArrayList<>();
    private DataSourceMapper sources;
    private JdbcConnectionFactory connections;
    private final ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
    private final ArrayNode nodes = graph.putArray("nodes"), edges = graph.putArray("edges");

    @Test void mappedLeftJoinRoutesMatchesAndOrphansToDifferentDatabases() throws Exception {
        inputs();
        map("orders_map", "order_no", "sale", "customer_ref", "buyer", "amount", "total");
        map("rates_map", "account_no", "member", "rate_points", "points");
        edge("orders", "orders_map");
        edge("rates", "rates_map");
        ObjectNode join = node("combine", "JOIN").put("type", "LEFT");
        join.putArray("keys").addObject().put("left", "buyer").put("right", "member");
        join.putArray("project").addObject().put("right", "points").put("as", "matched");
        edge("orders_map", "out", "combine", "left");
        edge("rates_map", "out", "combine", "right");
        node("split", "ROUTE").put("matchMode", "FIRST_MATCH").put("defaultPort", "default")
                .putArray("cases").addObject().put("port", "case_0").putObject("predicate")
                .put("op", "IS_NOT_NULL").put("field", "matched");
        edge("combine", "split");
        // A LEFT projection stays nullable in the frozen schema even on the IS_NOT_NULL branch.
        // Assert that invariant before using (sale, matched) as the mapped report primary key.
        node("matched_only", "NULL_POLICY").putArray("fields").addObject()
                .put("name", "matched").put("action", "FAIL");
        map("report_map", "sale", "item_code", "matched", "rate_applied", "total", "item_amount");
        map("audit_map", "buyer", "audit_no", "sale", "audit_units", "matched", "audit_rate");
        edge("split", "case_0", "matched_only", "in");
        edge("matched_only", "report_map");
        edge("split", "default", "audit_map", "in");
        targets();

        // One-to-many on 10, one match on 20, a true SQL NULL on 30, and no right-only 40.
        exercise("LEFT_ROUTE", Arrays.asList("1:100:100", "1:101:100", "2:240:200"),
                Arrays.asList("30:3:null"));
    }

    @Test void bothMappedSourcesAndForkOfSameSourceUnionWithoutDeduplication() throws Exception {
        inputs();
        map("by_customer", "customer_ref", "entry_id", "amount", "units");
        map("by_order", "order_no", "entry_id", "amount", "units");
        map("by_account", "account_no", "entry_id", "rate_points", "units");
        edge("orders", "by_customer");
        edge("orders", "by_order");
        edge("rates", "by_account");
        node("combine", "UNION_ALL");
        edge("by_customer", "out", "combine", "in0");
        edge("by_account", "out", "combine", "in1");
        edge("by_order", "out", "combine", "in2");
        // Every JDBC sink must map its full primary key. Count complete identical tuples *after*
        // UNION_ALL so (10,100) must be present twice, not just two equal business IDs.
        ObjectNode copies = node("copies", "GROUP_BY");
        copies.putArray("groupBy").add("entry_id").add("units");
        copies.putArray("aggregates").addObject().put("name", "multiplicity").put("function", "COUNT");
        edge("combine", "copies");
        map("report_map", "entry_id", "item_code", "units", "rate_applied", "multiplicity", "item_amount");
        map("audit_map", "units", "audit_no", "entry_id", "audit_units", "multiplicity", "audit_rate");
        edge("copies", "report_map");
        edge("copies", "audit_map");
        targets();

        // 3 + 4 + 3 = 10 arrivals, 9 groups per sink. The second sink reverses the two key columns.
        exercise("UNION_FORK", Arrays.asList("1:100:1", "2:200:1", "3:300:1", "10:100:2", "10:101:1",
                        "20:200:1", "20:240:1", "30:300:1", "40:400:1"),
                Arrays.asList("100:1:1", "100:10:2", "101:10:1", "200:2:1", "200:20:1", "240:20:1",
                        "300:3:1", "300:30:1", "400:40:1"));
    }

    private ObjectNode node(String id, String kind) {
        return nodes.addObject().put("id", id).put("kind", kind).putObject("config");
    }

    private void inputs() {
        node("orders", "JDBC_SOURCE").put("dataSourceId", PG).put("schema", "public").put("table", orders);
        node("rates", "JDBC_SOURCE").put("dataSourceId", MYSQL).put("schema", "df28_it").put("table", rates);
    }

    private void targets() {
        node("write_pg", "JDBC_SINK").put("dataSourceId", PG).put("schema", "public").put("table", report).put("batchSize", 2);
        node("write_mysql", "JDBC_SINK").put("dataSourceId", MYSQL).put("schema", "df28_it").put("table", audit).put("batchSize", 2);
        edge("report_map", "write_pg");
        edge("audit_map", "write_mysql");
    }

    private void map(String id, String... pairs) {
        ArrayNode mappings = node(id, "MAP").putArray("mappings");
        for (int i = 0; i < pairs.length; i += 2) {
            mappings.addObject().put("source", pairs[i]).put("target", pairs[i + 1]);
        }
    }

    private void edge(String from, String to) { edge(from, "out", to, "in"); }

    private void edge(String from, String out, String to, String in) {
        edges.addObject().put("id", "e" + edges.size()).put("source", from).put("sourcePort", out)
                .put("target", to).put("targetPort", in);
    }

    private void exercise(String scenario, List<String> pgRows, List<String> mysqlRows) throws Exception {
        // The base H2 fixture predates the reconciliation report. Use the same migration as the app.
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v12-h2.sql")).execute(dataSource);
        ObjectNode initial = graph.deepCopy();
        ((ObjectNode) initial.at("/nodes/" + (nodes.size() - 1) + "/config")).put("batchSize", 1);
        String flow = (String) store.create(ACTOR, "create", scenario, "", initial).get("id");
        store.updateDraft(ACTOR, flow, 1L, scenario, "", graph);
        JsonNode draft = (JsonNode) newStore().getDraftForValidation(flow, 2L).get("definition");
        // The store materializes numbers as BigInteger rather than Jackson's IntNode.
        assertEquals(EtlGraphContract.canonical(graph).toString(), EtlGraphContract.canonical(draft).toString());
        EtlGraphContract.validate(draft);

        // Reject the entire environment before opening either external connection.
        int pgPort = isolatedPort("DF28_PG_");
        int mysqlPort = isolatedPort("DF28_MYSQL_");
        assertNotEquals(pgPort, mysqlPort);
        assertNotEquals(required("DF28_PG_CONTAINER"), required("DF28_MYSQL_CONTAINER"));
        Path java = Paths.get(required("DF28_WORKER_JAVA")).normalize();
        Path jar = Paths.get(required("DF28_WORKER_JAR")).normalize();
        checkWorker(java, jar);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(Base64.getEncoder().encodeToString(key));
        DataSourceCredentialResolver credentials = new DataSourceCredentialResolver(cipher);
        connections = new JdbcConnectionFactory(credentials, gate, null);
        sources = mapper();
        register(PG, "POSTGRESQL", "DF28_PG_", pgPort, cipher);
        register(MYSQL, "MYSQL", "DF28_MYSQL_", mysqlPort, cipher);
        seed();

        EtlFileStore files = new EtlFileStore("");
        EtlHttpPolicy http = new EtlHttpPolicy("");
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, connections, gate, files, http);
        compiler.setCredentialResolver(credentials);
        Map<String, Object> published = store.publish(ACTOR, flow, 2L, "publish", compiler::compile);
        String version = (String) published.get("id");
        Map<String, Object> frozen = newStore().getVersion(flow, version);
        String hash = (String) frozen.get("snapshotHash");
        assertEquals(published.get("snapshotHash"), hash);
        assertTrue(hash.matches("[0-9a-f]{64}"));
        JsonNode snapshot = (JsonNode) frozen.get("snapshot");
        assertEquals(draft, snapshot.get("definition"));
        assertEquals("file-dag-v7", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.path("connections").size());
        assertEquals(2, snapshot.path("targetKeys").size());
        JsonNode inputs = snapshot.at("/plan/sources"), outputs = snapshot.at("/plan/sinks");
        assertEquals(2, inputs.size());
        assertEquals(2, outputs.size());
        assertBinding(inputs.get(0), "orders", PG, orders);
        assertBinding(inputs.get(1), "rates", MYSQL, rates);
        assertBinding(outputs.get(0), "write_mysql", MYSQL, audit);
        assertBinding(outputs.get(1), "write_pg", PG, report);
        assertNotEquals(outputs.get(0).get("tableIdentity"), outputs.get(1).get("tableIdentity"));
        assertTables(new ArrayList<>(), new ArrayList<>());

        EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlRunService runs = new EtlRunService(store, files, http, admission, sources, cipher, gate, json,
                java.toString(), jar.toString()) {
            @Override Process startWorker(String[] command, boolean reject) throws IOException {
                assertFalse(reject);
                assertArrayEquals(new String[]{java.toString(), jar.toString()}, command);
                Process child = super.startWorker(command, reject);
                workers.add(child);
                return child;
            }
        };
        String run;
        try {
            runs.setDataSourceCredentialResolver(credentials);
            runs.setReconcileService(new EtlReconcileService(jdbc, sources, connections, newStore(), json));
            runs.recoverUnfinishedRuns();
            run = (String) runs.createRun(ACTOR, flow, version, "run").get("id");
            awaitWorker(run);
        } finally {
            runs.close();
        }
        Map<String, Object> result = newStore().getRunDetails(run);
        assertEquals(flow, result.get("flowId"));
        assertEquals(version, result.get("versionId"));
        assertEquals(hash, result.get("snapshotHash"));
        assertEquals("SUCCEEDED", result.get("status"));
        long generation = ((Number) result.get("executionGeneration")).longValue();
        assertEquals(2L, generation);
        assertCommitted((JsonNode) result.get("resultSummary"), pgRows.size() + mysqlRows.size());
        assertReceipts(run, generation, hash, outputs, mysqlRows.size(), pgRows.size());
        assertReportedOutcomes(run, hash, result, outputs, mysqlRows.size(), pgRows.size());
        assertTables(pgRows, mysqlRows);
        System.out.println("DF28_CROSS_DATABASE_DAG_EVIDENCE scenario=" + scenario + " run=" + run
                + " generation=" + generation + " snapshotHash=" + hash + " workerExit=" + workers.get(0).exitValue()
                + " mysql8=" + audit + ":" + mysqlRows.size() + " pg16=" + report + ":" + pgRows.size()
                + " receipts=2 untouchedControls=2 sourcesUnchanged=2 report=INCOMPLETE readback=MULTI_ENDPOINT");
    }

    private void assertReportedOutcomes(String run, String hash, Map<String, Object> result,
                                        JsonNode outputs, int... expected) {
        JsonNode receipts = json.valueToTree(result.get("sinkReceipts"));
        assertTrue(receipts.isArray(), "Run details must include each frozen destination");
        assertEquals(expected.length, receipts.size());
        int total = 0;
        for (int i = 0; i < expected.length; i++) {
            JsonNode row = receipts.get(i);
            assertEquals(outputs.get(i).get("nodeId"), row.get("nodeId"));
            assertEquals(i + 1, row.path("commitOrder").asInt());
            assertEquals("COMMITTED", row.path("status").asText());
            assertEquals("COMMITTED", row.path("targetState").asText());
            assertEquals(expected[i], row.path("readRows").asInt(-1));
            assertEquals(expected[i], row.path("batchedRows").asInt(-1));
            assertEquals(6, row.size(), "No physical table keys or raw worker payloads");
            total += expected[i];
        }
        EtlReconcileService writer = new EtlReconcileService(jdbc, sources, connections, newStore(), json);
        EtlReconcileService reader = new EtlReconcileService(jdbc, sources, connections, newStore(), json);
        // Check the automatically persisted report before an explicit reconciliation can replace it.
        Map<String, Object> automatic = reader.getReport(run);
        assertNotNull(automatic, "Expected automatic reconciliation after Worker success");
        for (Map<String, Object> report : Arrays.asList(automatic, writer.reconcileRun(run), reader.getReport(run))) {
            assertNotNull(report);
            assertEquals(run, report.get("runId"));
            assertEquals(hash, report.get("snapshotHash"));
            assertEquals(2L, report.get("executionGeneration"));
            assertEquals("INCOMPLETE", report.get("status"));
            assertEquals(Boolean.FALSE, report.get("matched"));
            assertEquals((long) total, report.get("targetCount"));
            for (String key : Arrays.asList("sourceCount", "rejectCount", "diffCount", "counterGap", "exactDiffCount")) {
                assertNull(report.get(key), key);
            }
            Map<?, ?> detail = (Map<?, ?>) report.get("detail");
            assertEquals("MULTI_ENDPOINT", detail.get("inconclusiveReason"));
            assertEquals("COUNTERS_ONLY", detail.get("coverageMode"));
            assertEquals(Boolean.FALSE, detail.get("counterApplicable"));
        }
    }

    private static void assertBinding(JsonNode node, String id, int database, String table) {
        assertEquals(id, node.path("nodeId").asText());
        assertEquals(database, node.path("connectionId").asInt());
        assertEquals(database == PG ? "POSTGRESQL" : "MYSQL", node.path("dialect").asText());
        assertEquals(database == PG ? 16 : 8, node.path("serverMajorVersion").asInt());
        assertEquals("df28_it", node.path("catalog").asText());
        assertEquals(database == PG ? "public" : "", node.path("schema").textValue());
        assertEquals(table, node.path("table").asText());
        assertTrue(node.path("tableIdentity").asText().matches("[0-9a-f]{64}"));
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), "Missing isolated IT setting: " + key);
        return value;
    }

    private static int isolatedPort(String prefix) {
        assertTrue(required(prefix + "CONTAINER").matches("df28-[a-zA-Z0-9_.-]+"), prefix + "CONTAINER");
        assertEquals("df28_it", required(prefix + "DATABASE"));
        String port = required(prefix + "PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535, prefix + "PORT");
        required(prefix + "USER");
        required(prefix + "PASSWORD");
        return Integer.parseInt(port);
    }

    private static void checkWorker(Path java, Path jar) throws Exception {
        assertEquals("1.8", System.getProperty("java.specification.version"));
        assertTrue(java.isAbsolute() && Files.isRegularFile(java) && Files.isExecutable(java));
        assertTrue(jar.isAbsolute() && Files.isRegularFile(jar) && Files.isReadable(jar));
        Process version = new ProcessBuilder(java.toString(), "-version").redirectErrorStream(true).start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(version.getInputStream(), StandardCharsets.UTF_8))) {
            assertTrue(version.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, version.exitValue());
            assertTrue(reader.lines().anyMatch(line -> line.matches(".*version \"21[.\"].*")), "Expected Java 21");
        } finally {
            if (version.isAlive()) version.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    private DataSourceMapper mapper() throws Exception {
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLogImpl(NoLoggingImpl.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(config);
        SqlSessionFactory sessions = factory.getObject();
        sessions.getConfiguration().addMapper(DataSourceMapper.class);
        return new SqlSessionTemplate(sessions).getMapper(DataSourceMapper.class);
    }

    private void register(int id, String dialect, String prefix, int port, DataSourcePasswordCipher cipher) {
        DataSource source = new DataSource();
        source.setId((long) id);
        source.setName("df28-dag-" + dialect);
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
        DataSource stored = sources.selectById((long) id);
        assertEquals(dialect, stored.getDbType());
        assertTrue(cipher.isEncrypted(stored.getPassword()));
    }

    private Connection open(int id) throws Exception {
        return connections.getConnection(sources.selectById((long) id));
    }

    private void seed() throws Exception {
        try (Connection p = open(PG); Connection m = open(MYSQL);
             Statement pg = p.createStatement(); Statement mysql = m.createStatement()) {
            assertEquals("PostgreSQL", p.getMetaData().getDatabaseProductName());
            assertEquals(16, p.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", p.getCatalog());
            assertEquals("MySQL", m.getMetaData().getDatabaseProductName());
            assertEquals(8, m.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", m.getCatalog());
            pg.execute("CREATE TABLE public." + orders + " (order_no BIGINT PRIMARY KEY,customer_ref BIGINT NOT NULL,amount BIGINT NOT NULL)");
            mysql.execute("CREATE TABLE " + rates + " (account_no BIGINT NOT NULL,rate_points BIGINT NOT NULL,"
                    + "PRIMARY KEY(account_no,rate_points)) ENGINE=InnoDB");
            assertEquals(3, pg.executeUpdate("INSERT INTO public." + orders + " VALUES (1,10,100),(2,20,200),(3,30,300)"));
            assertEquals(4, mysql.executeUpdate("INSERT INTO " + rates + " VALUES (10,100),(10,101),(20,240),(40,400)"));
            String reportDDL = report + " (item_code BIGINT NOT NULL,rate_applied BIGINT NOT NULL,item_amount BIGINT NOT NULL,"
                    + "PRIMARY KEY(item_code,rate_applied))";
            String auditDDL = audit + " (audit_no BIGINT NOT NULL,audit_units BIGINT NOT NULL,audit_rate BIGINT,"
                    + "PRIMARY KEY(audit_no,audit_units))";
            // Mirror each sink in the wrong database: misbinding would succeed but leave conspicuous extra rows.
            pg.execute("CREATE TABLE public." + reportDDL);
            pg.execute("CREATE TABLE public." + auditDDL);
            mysql.execute("CREATE TABLE " + reportDDL + " ENGINE=InnoDB");
            mysql.execute("CREATE TABLE " + auditDDL + " ENGINE=InnoDB");
            assertEquals(1, pg.executeUpdate("INSERT INTO public." + audit + " VALUES (91,92,93)"));
            assertEquals(1, mysql.executeUpdate("INSERT INTO " + report + " VALUES (94,95,96)"));
        }
    }

    private void assertTables(List<String> pgRows, List<String> mysqlRows) throws Exception {
        try (Connection pg = open(PG); Connection mysql = open(MYSQL)) {
            assertEquals(pgRows, rows(pg, "public." + report, 3));
            assertEquals(mysqlRows, rows(mysql, audit, 3));
            assertEquals(Arrays.asList("91:92:93"), rows(pg, "public." + audit, 3));
            assertEquals(Arrays.asList("94:95:96"), rows(mysql, report, 3));
            assertEquals(Arrays.asList("1:10:100", "2:20:200", "3:30:300"), rows(pg, "public." + orders, 3));
            assertEquals(Arrays.asList("10:100", "10:101", "20:240", "40:400"), rows(mysql, rates, 2));
        }
    }

    private static List<String> rows(Connection connection, String table, int columns) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Statement query = connection.createStatement();
             ResultSet rs = query.executeQuery("SELECT * FROM " + table + (columns == 3 ? " ORDER BY 1,2,3" : " ORDER BY 1,2"))) {
            assertEquals(columns, rs.getMetaData().getColumnCount());
            while (rs.next()) rows.add(rs.getString(1) + ":" + rs.getString(2) + (columns == 3 ? ":" + rs.getString(3) : ""));
        }
        return rows;
    }

    private void awaitWorker(String run) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            Object status = newStore().getRun(run).get("status");
            if (Arrays.asList("FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN").contains(status)) {
                fail("Worker run=" + run + " status=" + status + " code=" + newStore().getRunFacts(run).get("errorCode"));
            }
            if ("SUCCEEDED".equals(status) && workers.size() == 1 && !workers.get(0).isAlive() && !store.hasTargetLocks()
                    && jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_reconcile_report WHERE run_id=?", Integer.class, run) == 1) {
                assertEquals(0, workers.get(0).exitValue());
                return;
            }
            Thread.sleep(25);
        }
        fail("Run did not settle: " + run + " status=" + store.getRun(run).get("status")
                + " children=" + workers.size() + " locked=" + store.hasTargetLocks());
    }

    private static void assertCommitted(JsonNode result, int rows) {
        assertEquals("SUCCEEDED", result.path("status").asText());
        assertEquals("COMMITTED", result.path("targetState").asText());
        assertEquals("NONE", result.path("code").asText());
        assertEquals(rows, result.path("readRows").asInt(-1));
        assertEquals(rows, result.path("batchedRows").asInt(-1));
    }

    private void assertReceipts(String run, long generation, String hash, JsonNode outputs, int... expected) throws Exception {
        List<String> receipts = jdbc.query("SELECT node_id,execution_generation,snapshot_hash,target_key,commit_order,"
                        + "status,code,target_state,read_rows,batched_rows,sink_json FROM t_etl_run_sink_result "
                        + "WHERE run_id=? ORDER BY commit_order", (rs, i) -> {
            assertTrue(i < expected.length, "Unexpected extra sink receipt");
            assertEquals(generation, rs.getLong("execution_generation"));
            assertEquals(hash, rs.getString("snapshot_hash"));
            assertEquals(outputs.get(i).get("nodeId").textValue(), rs.getString("node_id"));
            assertEquals(outputs.get(i).get("tableIdentity").textValue(), rs.getString("target_key"));
            assertEquals(i + 1, rs.getInt("commit_order"));
            assertEquals("COMMITTED", rs.getString("status"));
            assertEquals("NONE", rs.getString("code"));
            assertEquals("COMMITTED", rs.getString("target_state"));
            assertEquals(expected[i], rs.getLong("read_rows"));
            assertEquals(expected[i], rs.getLong("batched_rows"));
            return rs.getString("sink_json");
        }, run);
        assertEquals(expected.length, receipts.size());
        for (int i = 0; i < receipts.size(); i++) {
            JsonNode receipt = json.readTree(receipts.get(i));
            assertEquals(outputs.get(i).get("nodeId"), receipt.get("nodeId"));
            assertCommitted(receipt, expected[i]);
        }
    }
}
