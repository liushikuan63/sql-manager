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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Explicit IT only. Same disposable df28-* launcher as CrossDatabaseDagIT. H2 is management only;
 * each invocation owns new names, and the launcher disposes of the containers after inspection.
 */
class EtlTargetCreationIT extends EtlResultSummaryFixture {
    private static final long ACTOR = 7L;
    private static final String MANUAL = "BEFORE_PUBLISH", AUTO = "ON_RUN";
    private static final String DATABASE = "df28_it";
    private static final List<String> INPUT = Arrays.asList("1:7:-15", "1:9:101", "2:9:null");
    private static final List<String> REVERSED = Arrays.asList("7:1:-15", "9:1:101", "9:2:null");
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String source = "df28input" + suffix;
    private final Target pg = new Target(1, "pg", "POSTGRESQL", "public", "sale_id", "region_id", "net_units");
    private final Target mysql = new Target(2, "mysql", "MYSQL", DATABASE, "district_ref", "invoice_ref", "audit_value");
    private final RuntimeExecutionGate gate = TestExecutionGate.ready();
    private final EtlFileStore files = new EtlFileStore("");
    private final EtlHttpPolicy http = new EtlHttpPolicy("");
    private final List<Process> workers = new CopyOnWriteArrayList<>();
    private volatile Throwable launchFailure;
    private DataSourceMapper sources;
    private DataSourcePasswordCipher cipher;
    private DataSourceCredentialResolver credentials;
    private JdbcConnectionFactory connections;
    private EtlJdbcCompiler compiler;
    private Path java, jar;
    private String flow;
    private long revision;
    private JsonNode draft;

    @Test void postgresBeforePublishAndMysqlOnRun() throws Exception {
        mixed(pg, mysql);
    }

    @Test void mysqlBeforePublishAndPostgresOnRun() throws Exception {
        mixed(mysql, pg);
    }

    private void mixed(Target manual, Target automatic) throws Exception {
        missingTarget();
        // Opting one branch in must not let the other silently inherit its policy.
        automatic.mode = AUTO;
        save(pg.mode, mysql.mode);
        missingTarget();
        manual.mode = MANUAL;
        save(pg.mode, mysql.mode);
        missingTarget();

        String confirmed = missingPlan(manual);
        String other = missingPlan(automatic);
        assertNotEquals(confirmed, other);
        assertEquals(confirmed, missingPlan(manual));
        rejected(409, "ETL_TABLE_PLAN_CHANGED", () -> create(manual, other));
        assertAbsentBoth();
        rejected(422, "ETL_TABLE_CREATION_INVALID", () -> create(automatic, other));
        assertAbsentBoth();

        ObjectNode created = create(manual, confirmed);
        assertFlags(created, manual, true, true);
        checkTable(manual, manual.keys, Collections.emptyList());
        checkAbsent(automatic);
        assertFlags(preview(manual), manual, true, false);
        missingPlan(automatic);
        // Re-open the saved draft and recompile against the real, now existing manual table.
        draft = savedDraft();
        assertFrozen(compiler.compile(draft, store::resolveSubflow));
        checkTable(manual, manual.keys, Collections.emptyList());
        checkAbsent(automatic);
        publishAndRun(false);
    }

    @Test void existingOnRunTargetsKeepBothSentinelsAndTheirKeys() throws Exception {
        save(AUTO, AUTO);
        seedTarget(pg, pg.keys);
        seedTarget(mysql, mysql.keys);
        for (Target target : Arrays.asList(pg, mysql)) {
            assertFlags(preview(target), target, true, false);
            checkTable(target, target.keys, target.sentinel());
        }
        publishAndRun(true);
    }

    @Test void existingOptInRejectsNonPortableMappedNamesBeforePublication() throws Exception {
        save(AUTO, AUTO);
        seedTarget(mysql, mysql.keys);
        checkAbsent(pg);
        try (Connection db = open(pg); Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE " + pg.qualified() + " (sale_id BIGINT NOT NULL,region_id BIGINT NOT NULL,"
                    + "\"item-no\" BIGINT,PRIMARY KEY(region_id,sale_id))");
        }
        ObjectNode graph = draft.deepCopy();
        for (JsonNode n : graph.path("nodes")) {
            if (("map_" + pg.node).equals(n.path("id").asText())) ((ObjectNode) n.at("/config/mappings/2")).put("target", "item-no");
        }
        ObjectNode legacy = graph.deepCopy();
        ((ObjectNode) sink(legacy.path("nodes"), pg, "id").get("config")).remove("tableCreation");
        assertNotNull(compiler.compile(legacy, store::resolveSubflow));
        rejected(422, "ETL_TABLE_CREATION_INVALID", () -> compiler.compile(graph, store::resolveSubflow));
        assertUnpublished();
        checkSourceAndNamespaces();
    }

    @Test void uncertainMetadataReadAfterCreateSurvivesReopenWithoutWritingRows() throws Exception {
        save(AUTO, AUTO);
        String version = (String) publish().get("id");
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        EtlJdbcCompiler interrupted = new EtlJdbcCompiler(sources, connections, gate, files, http) {
            @Override ObjectNode inspect(JsonNode node, boolean target, Map<Long, String> references) {
                if (target && pg.node.equals(node.path("id").textValue())) {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("synthetic metadata failure");
                }
                return super.inspect(node, target, references);
            }
        };
        interrupted.setCredentialResolver(credentials);
        EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlRunService runs = new EtlRunService(store, files, http, admission, sources, cipher, gate, json,
                java.toString(), jar.toString()) {
            @Override Process startWorker(String[] command, boolean reject) throws IOException {
                launchFailure = new AssertionError("worker must not start");
                throw new IOException();
            }
        };
        String run;
        try {
            runs.setTableCompiler(interrupted);
            runs.setDataSourceCredentialResolver(credentials);
            runs.recoverUnfinishedRuns();
            run = (String) runs.createRun(ACTOR, flow, version, "uncertain-test").get("id");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!"FAILED".equals(store.getRun(run).get("status")) && System.nanoTime() < deadline) Thread.sleep(25);
            assertEquals("FAILED", store.getRun(run).get("status"));
        } finally { runs.close(); }
        assertNull(launchFailure);
        assertEquals(1, attempts.get());
        checkTable(pg, pg.keys, Collections.emptyList());
        checkTable(mysql, mysql.keys, Collections.emptyList());
        Map<String,Object> reopened = newStore().getRunDetails(run);
        assertTrue(json.valueToTree(reopened.get("resultSummary")).isNull());
        JsonNode receipts = json.valueToTree(reopened.get("tablePreparation"));
        assertEquals(2, receipts.size(), "separate DDL outcomes after restart");
        assertEquals("CREATED", sink(receipts, mysql, "nodeId").path("status").asText());
        assertEquals("UNCERTAIN", sink(receipts, pg, "nodeId").path("status").asText());
        assertEquals("ETL_TABLE_CREATION_UNCERTAIN", sink(receipts, pg, "nodeId").path("code").asText());
        assertFalse(receipts.toString().contains("synthetic"));
        checkSourceAndNamespaces();
        System.out.println("DF28_DDL_ONLY verified=1 uncertain=1 worker=0 written=0");
    }

    @Test void wrongPrimaryKeyOrderIsNotTreatedAsAMissingTable() throws Exception {
        save(AUTO, AUTO);
        seedTarget(pg, pg.keys);
        List<String> wrongOrder = mysql.columns.subList(0, 2);
        seedTarget(mysql, wrongOrder);
        rejected(422, null, () -> compiler.compile(draft, store::resolveSubflow));
        rejected(422, null, this::publish);
        assertUnpublished();
        checkTable(pg, pg.keys, pg.sentinel());
        checkTable(mysql, wrongOrder, mysql.sentinel());
        // Positive control: only change the requested key order, not the database.
        ObjectNode corrected = draft.deepCopy();
        ObjectNode option = (ObjectNode) sink(corrected.path("nodes"), mysql, "id").at("/config/tableCreation");
        option.set("primaryKeys", json.valueToTree(wrongOrder));
        JsonNode plan = compiler.compile(corrected, store::resolveSubflow);
        assertEquals(json.valueToTree(wrongOrder), sink(plan.at("/plan/sinks"), mysql, "nodeId").get("primaryKeys"));
        checkTable(mysql, wrongOrder, mysql.sentinel());
        checkSourceAndNamespaces();
    }

    private void missingTarget() throws Exception {
        rejected(422, "ETL_TABLE_NOT_FOUND", () -> compiler.compile(draft, store::resolveSubflow));
        rejected(422, "ETL_TABLE_NOT_FOUND", this::publish);
        assertUnpublished();
        assertAbsentBoth();
    }

    private void assertUnpublished() {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow_version WHERE flow_id=?", Integer.class, flow));
        assertFalse(store.hasTargetLocks());
    }

    private static void rejected(int status, String code, Executable action) {
        RuntimeException failure = assertThrows(RuntimeException.class, action);
        String actual;
        if (failure instanceof EtlJdbcCompiler.CompilationException) {
            EtlJdbcCompiler.CompilationException ex = (EtlJdbcCompiler.CompilationException) failure;
            assertEquals(status, ex.getStatus(), ex.getCode());
            actual = ex.getCode();
        } else {
            assertTrue(failure instanceof EtlFlowException, failure.getClass().getName());
            EtlFlowException ex = (EtlFlowException) failure;
            assertEquals(status, ex.getStatus(), ex.getCode());
            actual = ex.getCode();
        }
        assertNotNull(actual);
        assertNotEquals("ETL_INVALID_SNAPSHOT", actual);
        if (code == null) assertNotEquals("ETL_TABLE_NOT_FOUND", actual);
        else assertEquals(code, actual);
    }

    private String missingPlan(Target target) throws Exception {
        ObjectNode plan = preview(target);
        assertFlags(plan, target, false, false);
        assertEquals(target.mode, plan.path("mode").textValue());
        assertEquals(target.dialect, plan.path("dialect").textValue());
        assertEquals(target.namespace, plan.path("namespace").textValue());
        assertEquals(target.table, plan.path("table").textValue());
        assertEquals(json.valueToTree(target.keys), plan.get("primaryKeys"));
        assertFields(target, plan.path("columns"));
        String ddl = plan.path("ddl").asText().replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ").trim();
        assertTrue(ddl.startsWith("create table "));
        assertTrue(ddl.contains(target.qualified()));
        assertTrue(ddl.replace(" ", "").contains("primarykey(" + String.join(",", target.keys) + ")"));
        for (String name : target.columns) assertTrue(ddl.contains(name + " bigint"), name);
        String hash = plan.path("planHash").asText();
        assertTrue(hash.matches("[a-f0-9]{64}"));
        checkAbsent(target);
        return hash;
    }

    private static void assertFlags(JsonNode result, Target target, boolean exists, boolean created) {
        assertEquals(target.node, result.path("nodeId").textValue());
        assertTrue(result.path("exists").isBoolean());
        assertTrue(result.path("created").isBoolean());
        assertEquals(exists, result.get("exists").booleanValue());
        assertEquals(created, result.get("created").booleanValue());
    }

    // The three new public entry points are integrated independently. Missing methods are test
    // errors, never a skip or a fallback; propagate the original compiler exception for assertions.
    private ObjectNode preview(Target target) throws Exception {
        Method method = EtlJdbcCompiler.class.getMethod("previewTarget", JsonNode.class,
                EtlSubflowContract.Resolver.class, String.class);
        return (ObjectNode) invoke(method, compiler, savedDraft(), (EtlSubflowContract.Resolver) store::resolveSubflow, target.node);
    }

    private ObjectNode create(Target target, String hash) throws Exception {
        Method method = EtlJdbcCompiler.class.getMethod("createTarget", JsonNode.class,
                EtlSubflowContract.Resolver.class, String.class, String.class);
        return (ObjectNode) invoke(method, compiler, savedDraft(), (EtlSubflowContract.Resolver) store::resolveSubflow, target.node, hash);
    }

    private static Object invoke(Method method, Object receiver, Object... args) throws Exception {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException ex) {
            if (ex.getCause() instanceof Exception) throw (Exception) ex.getCause();
            throw ex;
        }
    }

    private void save(String pgMode, String mysqlMode) {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes"), edges = graph.putArray("edges");
        nodes.addObject().put("id", "orders").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", pg.id).put("schema", pg.namespace).put("table", source);
        pg.mode = pgMode;
        mysql.mode = mysqlMode;
        for (Target target : Arrays.asList(pg, mysql)) {
            String map = "map_" + target.node;
            ArrayNode mappings = nodes.addObject().put("id", map).put("kind", "MAP").putObject("config").putArray("mappings");
            String[] from = target == pg ? new String[]{"sale_no", "outlet_no", "units"}
                    : new String[]{"outlet_no", "sale_no", "units"};
            for (int i = 0; i < from.length; i++) {
                mappings.addObject().put("source", from[i]).put("target", target.columns.get(i));
            }
            ObjectNode config = nodes.addObject().put("id", target.node).put("kind", "JDBC_SINK").putObject("config")
                    .put("dataSourceId", target.id).put("schema", target.namespace).put("table", target.table).put("batchSize", 2);
            if (target.mode != null) {
                config.putObject("tableCreation").put("mode", target.mode).set("primaryKeys", json.valueToTree(target.keys));
            }
            edge(edges, "orders", map);
            edge(edges, map, target.node);
        }
        if (flow == null) flow = (String) store.create(ACTOR, "create", "Target creation", "", graph).get("id");
        else store.updateDraft(ACTOR, flow, revision, "Target creation", "", graph);
        revision++;
        draft = savedDraft();
        assertEquals(EtlGraphContract.canonical(graph).toString(), EtlGraphContract.canonical(draft).toString());
        EtlGraphContract.validate(draft);
    }

    private static void edge(ArrayNode edges, String from, String to) {
        edges.addObject().put("id", "e" + edges.size()).put("source", from).put("sourcePort", "out")
                .put("target", to).put("targetPort", "in");
    }

    private JsonNode savedDraft() {
        return (JsonNode) newStore().getDraftForValidation(flow, revision).get("definition");
    }

    private Map<String, Object> publish() {
        return store.publish(ACTOR, flow, revision, UUID.randomUUID().toString(), definition -> {
            try {
                return compiler.compile(definition, store::resolveSubflow);
            } catch (EtlJdbcCompiler.CompilationException rejected) {
                // Same safe error boundary as EtlFlowController.publish.
                throw new EtlFlowException(rejected.getCode(), rejected.getStatus());
            }
        });
    }

    private static JsonNode sink(JsonNode nodes, Target target, String key) {
        for (JsonNode node : nodes) if (target.node.equals(node.path(key).asText())) return node;
        throw new AssertionError("Missing target: " + target.node);
    }

    private static void assertFields(Target target, JsonNode fields) {
        assertEquals(target.columns.size(), fields.size());
        for (int i = 0; i < target.columns.size(); i++) {
            JsonNode field = fields.get(i);
            assertEquals(target.columns.get(i), field.path("name").textValue());
            assertEquals("INT64", field.path("type").textValue());
            assertTrue(field.path("nullable").isBoolean());
            assertEquals(i == 2, field.get("nullable").booleanValue());
        }
    }

    private void assertFrozen(JsonNode snapshot) {
        assertEquals(draft, snapshot.get("definition"));
        assertEquals("file-dag-v7", snapshot.path("capabilityVersion").asText());
        assertEquals(2, snapshot.path("targetKeys").size());
        assertNotEquals(snapshot.at("/targetKeys/0"), snapshot.at("/targetKeys/1"));
        assertEquals(2, snapshot.at("/plan/sinks").size());
        for (Target target : Arrays.asList(pg, mysql)) {
            JsonNode node = sink(snapshot.at("/plan/sinks"), target, "nodeId");
            assertEquals(target.id, node.path("connectionId").asInt());
            assertEquals(target.dialect, node.path("dialect").asText());
            assertEquals(DATABASE, node.path("catalog").asText());
            assertEquals(target == pg ? "public" : "", node.path("schema").textValue());
            assertEquals(target.table, node.path("table").asText());
            assertEquals(json.valueToTree(target.keys), node.get("primaryKeys"));
            assertFields(target, node.path("columns"));
            assertFields(target, node.path("outputFields"));
            assertEquals(target.mode, node.at("/budgets/tableCreation/mode").textValue());
            assertEquals(sink(draft.path("nodes"), target, "id").at("/config/tableCreation"), node.at("/budgets/tableCreation"));
        }
    }

    private void publishAndRun(boolean existing) throws Exception {
        String version = (String) publish().get("id");
        Map<String, Object> frozen = newStore().getVersion(flow, version);
        String hash = (String) frozen.get("snapshotHash");
        JsonNode snapshot = (JsonNode) frozen.get("snapshot");
        assertFrozen(snapshot);
        for (Target target : Arrays.asList(pg, mysql)) {
            if (existing) checkTable(target, target.keys, target.sentinel());
            else if (AUTO.equals(target.mode)) checkAbsent(target);
            else checkTable(target, target.keys, Collections.emptyList());
        }
        assertFalse(store.hasTargetLocks());
        EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlRunService runs = new EtlRunService(store, files, http, admission, sources, cipher, gate, json,
                java.toString(), jar.toString()) {
            @Override Process startWorker(String[] command, boolean reject) throws IOException {
                try {
                    assertFalse(reject);
                    assertArrayEquals(new String[]{java.toString(), jar.toString()}, command);
                    // The real backend must have created and re-read both tables BEFORE the worker
                    // can connect. Observe from independent sessions while both target locks are held.
                    for (JsonNode key : snapshot.path("targetKeys")) {
                        assertTrue(EtlTargetCreationIT.this.store.isTargetLocked(key.textValue()));
                    }
                    for (Target target : Arrays.asList(pg, mysql)) {
                        checkTable(target, target.keys, existing ? target.sentinel() : Collections.emptyList());
                    }
                } catch (Exception | AssertionError problem) {
                    launchFailure = problem;
                    throw new IOException("Pre-worker target verification failed");
                }
                Process child = super.startWorker(command, reject);
                workers.add(child);
                return child;
            }
        };
        String run;
        try {
            invoke(EtlRunService.class.getMethod("setTableCompiler", EtlJdbcCompiler.class), runs, compiler);
            runs.setDataSourceCredentialResolver(credentials);
            runs.setReconcileService(new EtlReconcileService(jdbc, sources, connections, newStore(), json));
            runs.recoverUnfinishedRuns();
            run = (String) runs.createRun(ACTOR, flow, version, "run").get("id");
            awaitWorker(run);
        } finally {
            runs.close();
        }
        Map<String, Object> details = newStore().getRunDetails(run);
        assertEquals(version, details.get("versionId"));
        assertEquals(hash, details.get("snapshotHash"));
        assertEquals("SUCCEEDED", details.get("status"));
        JsonNode result = (JsonNode) details.get("resultSummary");
        assertEquals("COMMITTED", result.path("targetState").asText());
        assertEquals(6, result.path("batchedRows").asInt(-1));
        JsonNode receipts = json.valueToTree(details.get("sinkReceipts"));
        assertEquals(2, receipts.size());
        for (Target target : Arrays.asList(pg, mysql)) {
            JsonNode receipt = sink(receipts, target, "nodeId");
            assertEquals("COMMITTED", receipt.path("status").asText());
            assertEquals("COMMITTED", receipt.path("targetState").asText());
            assertEquals(3, receipt.path("readRows").asInt(-1));
            assertEquals(3, receipt.path("batchedRows").asInt(-1));
            List<String> rows = new ArrayList<>(target == pg ? INPUT : REVERSED);
            if (existing) rows.addAll(target.sentinel());
            checkTable(target, target.keys, rows);
        }
        checkSourceAndNamespaces();
        System.out.println("DF28_TARGET_CREATION run=" + run + " snapshotHash=" + hash + " workerExit=" + workers.get(0).exitValue()
                + " pg16=" + pg.table + ":" + pg.mode + " mysql8=" + mysql.table + ":" + mysql.mode
                + " committed=3+3 preexisting=" + existing);
    }

    @Test void appendOnlyPostgresToMysql() throws Exception { appendOnly(pg, mysql, Delta.INTEGER); }
    @Test void appendOnlyMysqlToPostgres() throws Exception { appendOnly(mysql, pg, Delta.INTEGER); }
    @Test void appendOnlyMissingTargetNeverRecreated() throws Exception { appendOnly(mysql, pg, Delta.MISSING); }
    @Test void appendOnlyDecimalRemainsExact() throws Exception { appendOnly(pg, mysql, Delta.DECIMAL); }
    @Test void appendOnlyInstantCrossesWholeSecond() throws Exception { appendOnly(pg, mysql, Delta.INSTANT); }
    @Test void appendOnlyFailedCheckpointBlocksNextRun() throws Exception { appendOnly(pg, mysql, Delta.CONFLICT); }

    @Test void appendOnlyMysqlStringRespectsSourceCollation() throws Exception { appendOnly(mysql, pg, Delta.TEXT); }

    @Test void appendOnlyBooleanUsesTypedJson() throws Exception { appendOnly(pg, mysql, Delta.BOOL); }
    @Test void appendOnlyPgStringRespectsSourceCollation() throws Exception { appendOnly(pg, mysql, Delta.TEXT); }

    @Test void previousBooleanTextIsTypedOnlyOnTheWire() throws Exception {
        JsonNode input = json.readTree("{\"cols\":[\"a\",\"b\",\"c\",\"d\"],\"typeTags\":[\"BOOLEAN\",\"BOOLEAN\",\"STRING\",\"BOOLEAN\"],"
                + "\"values\":[\"true\",\"false\",\"false\",\"not-a-bool\"]}");
        String original = input.toString();
        JsonNode normalized = EtlWatermarkStore.forWorker(input);
        assertTrue(normalized.at("/values/0").isBoolean() && normalized.at("/values/0").booleanValue());
        assertTrue(normalized.at("/values/1").isBoolean() && !normalized.at("/values/1").booleanValue());
        assertEquals("false", normalized.at("/values/2").textValue());
        assertEquals("not-a-bool", normalized.at("/values/3").textValue());
        assertEquals(original, input.toString());
    }

    private enum Delta { INTEGER, MISSING, DECIMAL, INSTANT, CONFLICT, TEXT, BOOL }

    private void appendOnly(Target input, Target output, Delta mode) throws Exception {
        String textType = input == mysql ? "VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" : "VARCHAR(8) COLLATE \"C\"";
        String keyType = mode == Delta.BOOL ? "BOOLEAN" : mode == Delta.TEXT ? textType
                : mode == Delta.DECIMAL ? "DECIMAL(20,2)" : mode == Delta.INSTANT ? "TIMESTAMPTZ(3)" : "BIGINT";
        String[] ids = mode == Delta.DECIMAL ? new String[]{"9007199254740993.09", "9007199254740993.10", "9007199254740993.11"}
                : mode == Delta.INSTANT ? new String[]{"'2026-01-01T23:59:59Z'", "'2026-01-02T00:00:00Z'", "'2026-01-02T00:00:00.100Z'"}
                : mode == Delta.TEXT ? (input == mysql ? new String[]{"'0'", "'a'", "'B'"}
                        : new String[]{"'0'", "'\uE000'", "'\uD800\uDC00'"})
                : mode == Delta.BOOL ? new String[]{"false", "true"}
                : new String[]{"1", "2", "3"};
        String delta = "df28delta" + suffix;
        String qualified = input.namespace + "." + delta;
        try (Connection db = open(input); Statement sql = db.createStatement()) {
            assertFalse(exists(db, input.namespace, delta));
            sql.execute("CREATE TABLE " + qualified + " (id " + keyType + " NOT NULL PRIMARY KEY, amount BIGINT NOT NULL)"
                    + (input == mysql ? " ENGINE=InnoDB" : ""));
        }
        checkAbsent(output);
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes"), edges = graph.putArray("edges");
        nodes.addObject().put("id", "delta").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", input.id).put("schema", input.namespace).put("table", delta)
                .put("watermarkMode", "APPEND_ONLY").putArray("watermarkColumns").add("id");
        ArrayNode mappings = nodes.addObject().put("id", "rename").put("kind", "MAP").putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "delta_id");
        mappings.addObject().put("source", "amount").put("target", "net");
        nodes.addObject().put("id", "destination").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", output.id).put("schema", output.namespace).put("table", output.table)
                .putObject("tableCreation").put("mode", AUTO).putArray("primaryKeys").add("delta_id");
        edge(edges, "delta", "rename");
        edge(edges, "rename", "destination");
        store.updateDraft(ACTOR, flow, revision++, "Append to new table", "", graph);
        String version = (String) publish().get("id");
        checkAbsent(output);
        EtlWatermarkStore ledger = new EtlWatermarkStore(jdbc,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource), json) {
            @Override public Map<String,Object> advance(String f, String v, String node, String hash, long prior,
                    String run, long generation, List<String> columns, List<String> tags, List<Object> values) {
                if (mode == Delta.CONFLICT) throw new EtlFlowException("ETL_WATERMARK_CONFLICT", 409);
                return super.advance(f, v, node, hash, prior, run, generation, columns, tags, values);
            }
        };
        assertNull(ledger.load(flow, version, "delta"));
        EtlAdmissionGuard admission = new EtlAdmissionGuard(store, jdbc, gate, new ValidationRepairGuard(jdbc, gate));
        EtlRunService runs = new EtlRunService(store, files, http, admission, sources, cipher, gate, json,
                java.toString(), jar.toString()) {
            @Override Process startWorker(String[] command, boolean reject) throws IOException {
                Process child = super.startWorker(command, reject);
                workers.add(child);
                return child;
            }
        };
        try {
            runs.setTableCompiler(compiler);
            runs.setDataSourceCredentialResolver(credentials);
            runs.setWatermarkStore(ledger);
            runs.setReconcileService(new EtlReconcileService(jdbc, sources, connections, newStore(), json));
            runs.recoverUnfinishedRuns();
            Map<String,Object> last = null;
            int[] counts = mode == Delta.BOOL ? new int[]{0, 2, 0} : new int[]{0, 2, 1, 0};
            for (int step = 0; step < counts.length; step++) {
                int count = counts[step];
                if (count > 0) {
                    try (Connection db = open(input); Statement sql = db.createStatement()) {
                        assertEquals(count, sql.executeUpdate("INSERT INTO " + qualified + " VALUES "
                                + (count == 2 ? "(" + ids[0] + ",10),(" + ids[1] + ",20)" : "(" + ids[2] + ",30)")));
                    }
                }
                workers.clear();
                String preserved = "df28preserved" + suffix;
                if (mode == Delta.MISSING && step == 2) {
                    try (Connection db = open(output); Statement sql = db.createStatement()) {
                        assertTrue(exists(db, output.namespace, output.table));
                        assertFalse(exists(db, output.namespace, preserved));
                        assertNotEquals(source, output.table);
                        sql.execute("ALTER TABLE " + output.qualified() + " RENAME TO " + preserved);
                    }
                    checkAbsent(output);
                }
                String run = (String) runs.createRun(ACTOR, flow, version, "delta-" + step).get("id");
                if (mode == Delta.MISSING && step == 2) {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (store.hasTargetLocks() && System.nanoTime() < until) Thread.sleep(25);
                    Map<String,Object> blocked = newStore().getRunDetails(run);
                    assertEquals("FAILED", blocked.get("status"));
                    assertEquals("WATERMARK_BLOCKED", json.valueToTree(blocked.get("tablePreparation")).at("/0/status").asText());
                    assertTrue(workers.isEmpty());
                    assertFalse(store.hasTargetLocks());
                    checkAbsent(output);
                    assertEquals(last, ledger.load(flow, version, "delta"));
                    try (Connection db = open(output); Statement sql = db.createStatement();
                         ResultSet rows = sql.executeQuery("SELECT delta_id,net FROM " + output.namespace + "." + preserved + " ORDER BY delta_id")) {
                        for (int i = 1; i <= 2; i++) {
                            assertTrue(rows.next()); assertEquals(i, rows.getLong(1)); assertEquals(i * 10L, rows.getLong(2));
                        }
                        assertFalse(rows.next());
                    }
                    System.out.println("DF28_INCREMENTAL_MISSING ddl=0 workers=0 preserved=2 cursor=2");
                    return;
                }
                awaitWorker(run);
                Map<String,Object> detail = newStore().getRunDetails(run);
                JsonNode summary = (JsonNode) detail.get("resultSummary");
                assertEquals("COMMITTED", summary.path("targetState").textValue());
                assertEquals(count, summary.path("readRows").asInt(-1));
                assertEquals(count, summary.path("batchedRows").asInt(-1));
                assertEquals(step == 0 ? "CREATED" : "EXISTING", json.valueToTree(detail.get("tablePreparation")).at("/0/status").asText());
                int total = step == 0 ? 0 : step == 1 || mode == Delta.BOOL ? 2 : 3;
                Map<String,Object> cursor = ledger.load(flow, version, "delta");
                if (mode == Delta.CONFLICT && step == 1) {
                    assertNull(cursor);
                    assertEquals(Boolean.TRUE, detail.get("checkpointPending"));
                    assertEquals("SUCCEEDED", detail.get("status"));
                    EtlFlowException conflict = assertThrows(EtlFlowException.class, () -> newStore().createRun(
                            ACTOR, flow, version, "next-after-conflict", () -> {}));
                    assertEquals("ETL_WATERMARK_UNCONFIRMED", conflict.getCode());
                    assertFalse(store.hasTargetLocks());
                    try (Connection db = open(output); Statement sql = db.createStatement();
                         ResultSet rows = sql.executeQuery("SELECT COUNT(*),SUM(net) FROM " + output.qualified())) {
                        assertTrue(rows.next()); assertEquals(2, rows.getInt(1)); assertEquals(30, rows.getInt(2));
                    }
                    System.out.println("DF28_INCREMENTAL_CONFLICT pending=true next=blocked committed=2");
                    return;
                }
                assertFalse(detail.containsKey("checkpointPending"));
                if (count == 0) assertEquals(last, cursor);
                else {
                    assertNotNull(cursor);
                    assertEquals(run, cursor.get("committedRunId"));
                    JsonNode key = ((JsonNode) cursor.get("cursor")).at("/values/0");
                    if (mode == Delta.BOOL) assertTrue(key.isBoolean() && key.booleanValue(), key.toString());
                    else if (mode == Delta.INSTANT || mode == Delta.TEXT) assertEquals(ids[total - 1].replace("'", ""), key.asText());
                    else assertEquals(0, new java.math.BigDecimal(ids[total - 1]).compareTo(key.decimalValue()), key.toString());
                }
                last = cursor;
                try (Connection db = open(output); Statement sql = db.createStatement();
                     ResultSet rows = sql.executeQuery("SELECT delta_id,net FROM " + output.qualified()
                             + (mode == Delta.TEXT ? " ORDER BY net" : " ORDER BY delta_id"))) {
                    for (int i = 1; i <= total; i++) {
                        assertTrue(rows.next());
                        if (mode == Delta.BOOL) assertEquals(i == 2, rows.getBoolean(1));
                        else if (mode == Delta.TEXT) assertEquals(ids[i - 1].replace("'", ""), rows.getString(1));
                        else if (mode == Delta.INSTANT) assertEquals(ids[i - 1].replace("'", ""), rows.getTimestamp(1).toInstant().toString());
                        else assertEquals(0, new java.math.BigDecimal(ids[i - 1]).compareTo(rows.getBigDecimal(1)));
                        assertEquals(10L * i, rows.getLong(2));
                    }
                    assertFalse(rows.next());
                }
            }
            if (mode == Delta.TEXT) {
                JsonNode frozen = ((JsonNode) store.getVersion(flow, version).get("snapshot")).at("/plan/source");
                Map<String, Object> after = ledger.load(flow, version, "delta");
                for (String wrong : new String[]{ids[1], ids[2], "'notthere'"}) {
                    // Also exercise true rollback: both test sources order ids[1] before ids[2], unlike Java.
                    EtlFlowException rejected = assertThrows(EtlFlowException.class, () -> ledger.advanceText(
                            flow, version, "delta", (String) after.get("cursorHash"),
                            ((Number) after.get("committedGeneration")).longValue(), "stale-run", 2L,
                            Arrays.asList("id"), Arrays.asList("STRING"), Arrays.asList(wrong.replace("'", "")), compiler, frozen));
                    assertEquals("ETL_WATERMARK_STALE", rejected.getCode());
                    assertEquals(after, ledger.load(flow, version, "delta"));
                }
            }
            System.out.println("DF28_INCREMENTAL " + input.dialect + "->" + output.dialect
                    + " version=" + version + " type=" + mode + (mode == Delta.BOOL
                    ? " reads=0,2,0 exactCursors=3 target=2 workers=3" : " reads=0,2,1,0 exactCursors=4 target=3 workers=4"));
        } finally { runs.close(); }
    }

    private void awaitWorker(String run) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            Object status = newStore().getRun(run).get("status");
            if (launchFailure != null) throw new AssertionError("Pre-worker verification", launchFailure);
            if (Arrays.asList("FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED").contains(status)) {
                fail("run=" + run + " status=" + status + " code=" + store.getRunFacts(run).get("errorCode"));
            }
            if ("SUCCEEDED".equals(status) && workers.size() == 1 && !workers.get(0).isAlive() && !store.hasTargetLocks()
                    && jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_reconcile_report WHERE run_id=?", Integer.class, run) == 1) {
                assertEquals(0, workers.get(0).exitValue());
                return;
            }
            Thread.sleep(25);
        }
        fail("Unsettled run=" + run + " status=" + store.getRun(run).get("status") + " workers=" + workers.size());
    }

    @BeforeEach void isolatedLauncher() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v8-h2.sql"),
                new ClassPathResource("sql/migration/v12-h2.sql")).execute(dataSource);
        jdbc.update("INSERT INTO t_sys_user(id,username,password,role,status,deleted) VALUES(?,?,?,'DBA',1,0)",
                ACTOR, "isolated-operator", UUID.randomUUID().toString());
        save(null, null);
        // Validate ALL launcher inputs before contacting either database.
        int pgPort = isolatedPort(pg), mysqlPort = isolatedPort(mysql);
        assertNotEquals(pgPort, mysqlPort);
        assertNotEquals(required(pg.prefix + "CONTAINER"), required(mysql.prefix + "CONTAINER"));
        java = Paths.get(required("DF28_WORKER_JAVA")).normalize();
        jar = Paths.get(required("DF28_WORKER_JAR")).normalize();
        checkWorker();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        cipher = new DataSourcePasswordCipher(Base64.getEncoder().encodeToString(key));
        credentials = new DataSourceCredentialResolver(cipher);
        connections = new JdbcConnectionFactory(credentials, gate, null);
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLogImpl(NoLoggingImpl.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(config);
        SqlSessionFactory sessions = factory.getObject();
        sessions.getConfiguration().addMapper(DataSourceMapper.class);
        sources = new SqlSessionTemplate(sessions).getMapper(DataSourceMapper.class);
        register(pg, pgPort);
        register(mysql, mysqlPort);
        compiler = new EtlJdbcCompiler(sources, connections, gate, files, http);
        compiler.setCredentialResolver(credentials);
        try (Connection p = open(pg); Connection m = open(mysql); Statement statement = p.createStatement()) {
            assertFalse(exists(p, pg.namespace, source));
            assertFalse(exists(m, mysql.namespace, source));
            assertAbsentBoth();
            statement.execute("CREATE TABLE public." + source + " (sale_no BIGINT NOT NULL, outlet_no BIGINT NOT NULL, "
                    + "units BIGINT, PRIMARY KEY(sale_no,outlet_no))");
            assertTrue(rows(p, "public." + source).isEmpty());
            assertEquals(3, statement.executeUpdate("INSERT INTO public." + source + " VALUES (1,7,-15),(1,9,101),(2,9,NULL)"));
        }
        checkSourceAndNamespaces();
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertTrue(value != null && !value.trim().isEmpty(), "Missing isolated IT setting: " + key);
        return value;
    }

    private static int isolatedPort(Target target) {
        String prefix = target.prefix;
        assertTrue(required(prefix + "CONTAINER").matches("df28-[a-zA-Z0-9_.-]+"), prefix + "CONTAINER");
        assertTrue(DATABASE.equals(required(prefix + "DATABASE")), prefix + "DATABASE");
        String port = required(prefix + "PORT");
        assertTrue(port.matches("[1-9][0-9]{4}") && Integer.parseInt(port) <= 65535, prefix + "PORT");
        required(prefix + "USER");
        required(prefix + "PASSWORD");
        return Integer.parseInt(port);
    }

    private void checkWorker() throws Exception {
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

    private void register(Target target, int port) {
        DataSource ds = new DataSource();
        ds.setId((long) target.id);
        ds.setName("df28-create-" + target.dialect);
        ds.setDbType(target.dialect);
        ds.setHost("127.0.0.1");
        ds.setPort(port);
        ds.setDbName(DATABASE);
        ds.setUsername(required(target.prefix + "USER"));
        ds.setPassword(cipher.encrypt(required(target.prefix + "PASSWORD")));
        ds.setCharset("UTF-8");
        ds.setCreateBy(ACTOR);
        ds.setCreateTime(LocalDateTime.now());
        ds.setUpdateTime(ds.getCreateTime());
        ds.setDeleted(0);
        assertEquals(1, sources.insert(ds));
        assertTrue(cipher.isEncrypted(sources.selectById((long) target.id).getPassword()));
    }

    private Connection open(Target target) throws Exception {
        Connection connection = connections.getConnection(sources.selectById((long) target.id));
        try {
            assertEquals(target == pg ? "PostgreSQL" : "MySQL", connection.getMetaData().getDatabaseProductName());
            assertEquals(target == pg ? 16 : 8, connection.getMetaData().getDatabaseMajorVersion());
            assertEquals(DATABASE, connection.getCatalog());
            return connection;
        } catch (Exception | AssertionError failure) {
            connection.close();
            throw failure;
        }
    }

    private void seedTarget(Target target, List<String> keys) throws Exception {
        checkAbsent(target);
        try (Connection db = open(target); Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE " + target.qualified() + " (" + target.columns.get(0) + " BIGINT NOT NULL, "
                    + target.columns.get(1) + " BIGINT NOT NULL, " + target.columns.get(2) + " BIGINT, PRIMARY KEY("
                    + String.join(",", keys) + "))" + (target == mysql ? " ENGINE=InnoDB" : ""));
            // A non-planned secondary index and an out-of-band row make replacement observable.
            sql.execute("CREATE INDEX ix" + target.table + " ON " + target.qualified() + " (" + target.columns.get(2) + ")");
            assertTrue(rows(db, target.qualified()).isEmpty());
            assertEquals(1, sql.executeUpdate("INSERT INTO " + target.qualified() + " VALUES (91,92," + target.id + ")"));
            target.seeded = true;
        }
        checkTable(target, keys, target.sentinel());
    }

    private void assertAbsentBoth() throws Exception {
        checkAbsent(pg);
        checkAbsent(mysql);
    }

    private void checkAbsent(Target target) throws Exception {
        try (Connection p = open(pg); Connection m = open(mysql)) {
            assertFalse(exists(p, pg.namespace, target.table), target.table);
            assertFalse(exists(m, mysql.namespace, target.table), target.table);
        }
    }

    private void checkSourceAndNamespaces() throws Exception {
        try (Connection p = open(pg); Connection m = open(mysql)) {
            assertEquals(INPUT, rows(p, "public." + source));
            assertFalse(exists(p, pg.namespace, mysql.table));
            assertFalse(exists(m, mysql.namespace, pg.table));
            assertFalse(exists(m, mysql.namespace, source));
        }
    }

    private static boolean exists(Connection db, String namespace, String table) throws Exception {
        try (PreparedStatement query = db.prepareStatement(
                "SELECT 1 FROM information_schema.tables WHERE table_schema=? AND table_name=?")) {
            query.setString(1, namespace);
            query.setString(2, table);
            try (ResultSet rs = query.executeQuery()) { return rs.next(); }
        }
    }

    private void checkTable(Target target, List<String> keys, List<String> expected) throws Exception {
        try (Connection db = open(target)) {
            assertTrue(exists(db, target.namespace, target.table), target.table);
            DatabaseMetaData metadata = db.getMetaData();
            String schema = target == pg ? pg.namespace : null;
            List<String> columns = new ArrayList<>();
            try (ResultSet rs = metadata.getColumns(DATABASE, schema, target.table, "%")) {
                while (rs.next()) {
                    assertEquals(Types.BIGINT, rs.getInt("DATA_TYPE"));
                    assertEquals(columns.size() == 2 ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                            rs.getInt("NULLABLE"));
                    columns.add(rs.getString("COLUMN_NAME"));
                }
            }
            assertEquals(target.columns, columns);
            Map<Integer, String> byOrder = new TreeMap<>();
            try (ResultSet rs = metadata.getPrimaryKeys(DATABASE, schema, target.table)) {
                while (rs.next()) assertNull(byOrder.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME")));
            }
            assertEquals(keys, new ArrayList<>(byOrder.values()));
            if (target.seeded) {
                boolean index = false;
                try (ResultSet rs = metadata.getIndexInfo(DATABASE, schema, target.table, false, true)) {
                    while (rs.next()) {
                        if (("ix" + target.table).equals(rs.getString("INDEX_NAME"))
                                && columns.get(2).equals(rs.getString("COLUMN_NAME"))) index = true;
                    }
                }
                assertTrue(index, "Original secondary index must survive");
            }
            assertEquals(expected, rows(db, target.qualified()), target.table);
        }
    }

    private static List<String> rows(Connection db, String table) throws Exception {
        List<String> values = new ArrayList<>();
        try (Statement sql = db.createStatement(); ResultSet rs = sql.executeQuery("SELECT * FROM " + table + " ORDER BY 1,2")) {
            assertEquals(3, rs.getMetaData().getColumnCount());
            while (rs.next()) values.add(rs.getString(1) + ":" + rs.getString(2) + ":" + rs.getString(3));
        }
        return values;
    }

    private final class Target {
        final int id;
        final String prefix, node, dialect, namespace, table;
        final List<String> columns, keys;
        String mode;
        boolean seeded;

        Target(int id, String label, String dialect, String namespace, String first, String second, String value) {
            this.id = id;
            this.prefix = "DF28_" + label.toUpperCase(Locale.ROOT) + "_";
            this.node = "write_" + label;
            this.dialect = dialect;
            this.namespace = namespace;
            this.table = "df28" + label + suffix;
            this.columns = Arrays.asList(first, second, value);
            // Deliberately different from output column order. Neither component alone is unique.
            this.keys = Arrays.asList(second, first);
        }

        String qualified() { return namespace + "." + table; }
        List<String> sentinel() { return Collections.singletonList("91:92:" + id); }
    }
}
