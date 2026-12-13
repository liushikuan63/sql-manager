package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementGuardMaintenance;
import com.sqlmanager.config.ManagementInstanceGuard;
import com.sqlmanager.config.ManagementSchemaManager;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.config.RuntimeManagementConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;

/**
 * Opt-in component acceptance, NOT a production entry or a JUnit test.
 * The preview launcher supplies only two freshly created, dedicated database containers.
 * Every scenario gets a different database. No owner clear, worker, recovery or target JDBC runs.
 * This deliberately tests the guarded schema/Store boundary, not a full Spring application boot.
 */
public final class EtlResultSummaryDatabaseSmoke {
    private static final ObjectMapper JSON = new ObjectMapper();
    // Evidence only: Connector/J DATETIME values are LocalDateTime. Keep the Store mapper unchanged.
    private static final ObjectMapper ROW_EVIDENCE_JSON = rowEvidenceMapper();
    private static final String[] TABLES = {"t_etl_flow", "t_etl_flow_version", "t_etl_run", "t_etl_step_run", "t_etl_request", "t_etl_target_lock"};
    private static final String[] SCENARIOS = {"upgrade", "precreated", "disabled", "missing_old", "malformed_old", "malformed_result", "final_validation"};
    private static final List<ObjectNode> CHECKS = new ArrayList<>();
    private static String stage = "arguments";
    private static String activeEngine = "NONE";
    private static String activeScenario = "NONE";

    public static void main(String[] args) throws Exception {
        // Never allow framework/driver exception text, URLs or credentials into the preview log.
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.setLevel(ch.qos.logback.classic.Level.OFF);
        ObjectNode report = JSON.createObjectNode();
        Path output = null;
        boolean passed = false;
        boolean oracleOnly = false;
        try {
            oracleOnly = args.length == 2 && "--oracle-only".equals(args[0]);
            require(args.length == 1 || oracleOnly, "EVIDENCE_ARGUMENT_REQUIRED");
            output = Paths.get(args[oracleOnly ? 1 : 0]);
            require(!Files.exists(output), "EVIDENCE_ALREADY_EXISTS");
            stage = "offline-summary-oracle";
            summaryOracleAcceptance();
            if (!oracleOnly) {
            String token = env("RESULT_DB_BATCH");
            require(token.matches("[a-f0-9]{12}"), "INVALID_BATCH_ID");
            for (ManagementDatabasePlatform platform : Arrays.asList(ManagementDatabasePlatform.POSTGRESQL, ManagementDatabasePlatform.MYSQL)) {
                activeEngine = platform.name();
                activeScenario = "NONE";
                String portText = env(platform == ManagementDatabasePlatform.POSTGRESQL ? "RESULT_PG_PORT" : "RESULT_MYSQL_PORT");
                require(portText.matches("[0-9]{2,5}"), "INVALID_BOUND_PORT");
                int port = Integer.parseInt(portText);
                require(port > 1024 && port <= 65535 && port != 3306 && port != 5433, "UNSAFE_BOUND_PORT");
                String user = platform == ManagementDatabasePlatform.POSTGRESQL ? "summary_admin" : "root";
                String password = env(platform == ManagementDatabasePlatform.POSTGRESQL ? "RESULT_PG_PASSWORD" : "RESULT_MYSQL_PASSWORD");
                String adminDb = platform == ManagementDatabasePlatform.POSTGRESQL ? "summary_admin" : "mysql";
                DriverManagerDataSource admin = source(url(platform, port, adminDb), user, password);
                stage = "database-readiness";
                waitForReady(admin);
                try (Connection connection = admin.getConnection()) {
                    check("real-engine-version", connection.getMetaData().getDatabaseProductVersion()
                            .startsWith(platform == ManagementDatabasePlatform.POSTGRESQL ? "16." : "8."));
                }
                for (String scenario : SCENARIOS) {
                    activeScenario = scenario;
                    String db = "rs_" + token + "_" + scenario;
                    stage = "new-database";
                    try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
                        statement.execute("CREATE DATABASE " + db + (platform == ManagementDatabasePlatform.MYSQL ? " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin" : ""));
                    }
                    runScenario(platform, port, db, user, password, scenario, report);
                }
            }
            }
            passed = true;
        } catch (Throwable failure) {
            report.put("failedStage", stage).put("failedEngine", activeEngine).put("failedScenario", activeScenario);
            report.put("failureType", failure.getClass().getName());
            // No getMessage, cause, stack trace, SQL or connection details.
        } finally {
            report.put("passed", passed);
            report.put("scope", oracleOnly
                    ? "Offline summary-oracle assertions only; no database, HTTP server, Worker, crash, ACK-loss or recovery experiment."
                    : "Real PG16/MySQL8 guarded schema and Store components plus offline summary oracle; no HTTP server, Worker, crash, ACK-loss or recovery experiment.");
            report.put("credentialValuesIncludedInEvidence", false);
            report.put("ownerClearCalled", false);
            report.set("checks", JSON.valueToTree(CHECKS));
            if (output != null && !Files.exists(output)) {
                Files.write(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report), StandardOpenOption.CREATE_NEW);
            }
            System.out.println("RESULT_DATABASE_ACCEPTANCE " + JSON.createObjectNode().put("passed", passed).put("checks", CHECKS.size()));
        }
        if (!passed) { System.exit(1); }
    }

    private static void runScenario(ManagementDatabasePlatform platform, int port, String db, String user, String password,
                                    String scenario, ObjectNode report) throws Exception {
        String jdbcUrl = url(platform, port, db);
        DriverManagerDataSource direct = source(jdbcUrl, user, password);
        JdbcTemplate observer = new JdbcTemplate(direct);
        stage = "offline-fresh-v2-fixture";
        assertDatabaseIdentity(direct, platform, db, jdbcUrl);
        check("fresh-exclusive-database", !tableExists(direct, "t_etl_flow"));
        String currentSchema = resource(platform);
        Pattern resultDdl = Pattern.compile("(?is)CREATE TABLE IF NOT EXISTS t_etl_run_result\\s*\\(.*?;");
        Matcher matcher = resultDdl.matcher(currentSchema);
        int resultStatements = 0;
        while (matcher.find()) { resultStatements++; }
        require(resultStatements == 1, "EXPECTED_ONE_RESULT_DDL");
        // Offline legacy fixture construction in a new empty database, before any runtime owns it.
        script(direct, resultDdl.matcher(currentSchema).replaceFirst(""));
        observer.execute("CREATE TABLE t_management_schema_version (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
        observer.update("INSERT INTO t_management_schema_version VALUES ('management',2,2,CURRENT_TIMESTAMP)");
        EtlFlowStore fixtureStore = store(direct);
        Map<String, String> runs = new LinkedHashMap<>();
        runs.put("success", createRun(fixtureStore, "SUCCEEDED"));
        runs.put("unknown", createRun(fixtureStore, "COMMIT_OUTCOME_UNKNOWN"));
        runs.put("same", createRun(fixtureStore, "FAILED"));
        runs.put("different", createRun(fixtureStore, "FAILED"));
        runs.put("rollback", createRun(fixtureStore, "FAILED"));
        check("v2-has-no-result-table", !tableExists(direct, "t_etl_run_result"));
        if ("precreated".equals(scenario)) {
            matcher = resultDdl.matcher(currentSchema);
            require(matcher.find(), "RESULT_DDL_MISSING");
            script(direct, matcher.group());
        } else if ("missing_old".equals(scenario)) {
            observer.execute("DROP TABLE t_etl_request");
        } else if ("malformed_old".equals(scenario)) {
            observer.execute(platform == ManagementDatabasePlatform.POSTGRESQL
                    ? "ALTER TABLE t_etl_run ALTER COLUMN execution_generation DROP NOT NULL"
                    : "ALTER TABLE t_etl_run MODIFY COLUMN execution_generation BIGINT NULL");
        } else if ("malformed_result".equals(scenario)) {
            observer.execute("CREATE TABLE t_etl_run_result (id VARCHAR(36) NOT NULL PRIMARY KEY)");
        }
        Map<String, List<Map<String, Object>>> before = controls(observer, direct);
        List<Map<String, Object>> oldLedger = observer.queryForList("SELECT * FROM t_management_schema_version ORDER BY scope");
        JsonNode oldMetadata = metadata(direct);
        boolean resultBefore = tableExists(direct, "t_etl_run_result");
        ObjectNode outcome = JSON.createObjectNode().put("engine", platform.name()).put("scenario", scenario).put("database", db);
        outcome.set("oldRows", rowEvidence(before));
        report.withArray("scenarios").add(outcome);

        stage = "offline-first-owner-initialization";
        Map<String, String> maintenance = new HashMap<>();
        maintenance.put("APP_DB_URL", jdbcUrl);
        maintenance.put("APP_DB_USERNAME", user);
        maintenance.put("APP_DB_PASSWORD", password);
        maintenance.put("APP_MANAGEMENT_DATABASE_PLATFORM", platform.name());
        maintenance.put("APP_MANAGEMENT_GUARD_MODE", "GUARDED");
        try (PrintStream suppressed = new PrintStream(new ByteArrayOutputStream())) {
            int code = ManagementGuardMaintenance.run(new String[]{"--management-guard-maintenance=initialize",
                    "--confirm-all-processes-workers-jdbc-stopped", "--confirm-all-commit-outcomes-independently-reconciled",
                    "--operator=isolated-component-acceptance", "--reason=fresh synthetic database without workers",
                    "--evidence=new exclusive database; all offline fixture connections closed; no target JDBC ever started"}, maintenance, suppressed);
            check("legitimate-offline-owner-initialize", code == 0);
        }
        RuntimeManagementConfiguration config = new RuntimeManagementConfiguration();
        RuntimeExecutionGate gate = new RuntimeExecutionGate(10000);
        DataSourceProperties properties = new DataSourceProperties();
        properties.setUrl(jdbcUrl);
        properties.setUsername(user);
        properties.setPassword(password);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        Map<String, Object> poolSettings = new HashMap<>();
        poolSettings.put("spring.datasource.hikari.maximum-pool-size", "4");
        poolSettings.put("spring.datasource.hikari.minimum-idle", "0");
        poolSettings.put("spring.datasource.hikari.connection-timeout", "3000");
        environment.getPropertySources().addFirst(new MapPropertySource("exclusive-database-acceptance", poolSettings));
        RuntimeManagementConfiguration.ManagementConnectionTarget connectionTarget =
                config.managementConnectionTarget(properties, platform, environment);
        DataSource business = config.dataSource(properties, connectionTarget, gate, environment);
        ManagementInstanceGuard guard = config.managementInstanceGuard(
                properties, connectionTarget, platform, gate, "GUARDED", 2000, 250, 10000);
        boolean positive = "upgrade".equals(scenario) || "precreated".equals(scenario);
        try {
            stage = "real-guard-claim";
            guard.start();
            gate.assertOwnershipHeld();
            check("guard-claimed-real-unclean-owner", "UNCLEAN".equals(ownerState(observer, platform)));
            stage = "business-target-before-runtime-ddl";
            assertDatabaseIdentity(business, platform, db, jdbcUrl);
            check("minimal-environment-has-no-target-overrides", environment.getProperty("spring.datasource.hikari.jdbc-url") == null
                    && environment.getProperty("spring.datasource.hikari.data-source-class-name") == null);
            ManagementSchemaManager manager = new ManagementSchemaManager(business, gate, !"disabled".equals(scenario));
            stage = "schema-preflight";
            if (!positive && !"final_validation".equals(scenario)) {
                boolean refused = false;
                try { manager.prepareSqlInitialization(); }
                catch (IllegalStateException expected) { refused = expected.getMessage().startsWith("Management schema preflight failed."); }
                check("negative-refused-at-preflight-not-owner", refused && "CLOSED:MANAGEMENT_SCHEMA_PREFLIGHT_FAILED".equals(gate.getStateDescription()));
                check("negative-ledger-entire-row-unchanged", oldLedger.equals(observer.queryForList("SELECT * FROM t_management_schema_version ORDER BY scope")));
                check("negative-old-business-rows-unchanged", before.equals(controls(observer, direct)));
                check("negative-business-metadata-unchanged", oldMetadata.equals(metadata(direct)));
                check("negative-result-presence-not-repaired", resultBefore == tableExists(direct, "t_etl_run_result"));
                outcome.put("rejectedAt", "SCHEMA_PREFLIGHT").put("ledgerVersion", 2).put("minimumRuntimeVersion", 2);
            } else {
                manager.prepareSqlInitialization();
                check("preflight-does-not-create-result", resultBefore == tableExists(direct, "t_etl_run_result"));
                stage = "runtime-schema-script";
                script(business, currentSchema);
                gate.assertOwnershipHeld();
                gate.complete(RuntimeExecutionGate.Stage.SQL_INITIALIZED);
                if ("final_validation".equals(scenario)) {
                    new JdbcTemplate(business).execute(platform == ManagementDatabasePlatform.POSTGRESQL
                            ? "ALTER TABLE t_etl_run_result ALTER COLUMN summary_json DROP NOT NULL"
                            : "ALTER TABLE t_etl_run_result MODIFY COLUMN summary_json LONGTEXT NULL");
                    boolean refused = false;
                    try { manager.validateAndRecord(); }
                    catch (IllegalStateException expected) { refused = expected.getMessage().startsWith("Management schema validation/version recording failed;"); }
                    check("final-validation-refused-before-ledger", refused && "CLOSED:MANAGEMENT_SCHEMA_VALIDATION_FAILED".equals(gate.getStateDescription()));
                    check("final-validation-ledger-entire-row-unchanged", oldLedger.equals(observer.queryForList("SELECT * FROM t_management_schema_version ORDER BY scope")));
                    check("final-validation-old-rows-unchanged", before.equals(controls(observer, direct)));
                    check("final-validation-ddl-presence-recorded-not-assumed-rolled-back", tableExists(direct, "t_etl_run_result"));
                    outcome.put("rejectedAt", "FINAL_METADATA_VALIDATION").put("ledgerVersion", 2).put("minimumRuntimeVersion", 2);
                } else {
                    stage = "runtime-final-validation";
                    manager.validateAndRecord();
                    check("schema-version-advanced-to-three", observer.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class) == 3);
                    check("minimum-runtime-advanced-to-three", observer.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class) == 3);
                    check("six-old-etl-table-rows-exactly-preserved", before.size() == 6 && before.values().stream().allMatch(rows -> !rows.isEmpty()) && before.equals(controls(observer, direct)));
                    check("new-result-table-empty-no-backfill", observer.queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class) == 0);
                    outcome.put("ledgerVersion", 3).put("minimumRuntimeVersion", 3);
                    if ("upgrade".equals(scenario)) {
                        stage = "real-summary-transactions";
                        summaryAcceptance(business, direct, runs, before);
                    }
                    outcome.put("resultRows", observer.queryForObject("SELECT COUNT(*) FROM t_etl_run_result", Integer.class));
                }
            }
        } finally {
            guard.close();
            ((AutoCloseable) business).close();
            check("shutdown-preserves-unclean-no-owner-clear", "UNCLEAN".equals(ownerState(observer, platform)));
            outcome.put("ownerAfterShutdown", "UNCLEAN");
            outcome.put("poolClosed", true);
        }
        outcome.put("passed", true);
    }

    private static void summaryAcceptance(DataSource business, DataSource direct, Map<String, String> runs,
                                          Map<String, List<Map<String, Object>>> before) throws Exception {
        EtlFlowStore store = store(business);
        JdbcTemplate jdbc = new JdbcTemplate(business);
        JdbcTemplate independent = new JdbcTemplate(direct);
        ObjectNode success = observation("SUCCEEDED", "NONE", "COMMITTED");
        ObjectNode failed = observation("FAILED", "READ_FAILED", "ROLLED_BACK");
        ObjectNode otherFailure = observation("FAILED", "WRITE_FAILED", "ROLLED_BACK");
        ObjectNode unknown = observation("COMMIT_OUTCOME_UNKNOWN", "COMMIT_FAILED", "UNKNOWN");
        String successful = runs.get("success");
        check("details-explicit-null-before-result", ((JsonNode) store.getRunDetails(successful).get("resultSummary")).isNull());
        record(store, successful, success);
        String committed = independent.queryForObject("SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, successful);
        JsonNode independentlyDecoded = JSON.readTree(committed);
        check("summary-oracle-accepts-equivalent-integral-node-types", exactSummary(independentlyDecoded, success));
        ObjectNode changedCounter = ((ObjectNode) independentlyDecoded).deepCopy().put("readRows", 8);
        check("summary-oracle-rejects-changed-counter", !exactSummary(changedCounter, success));
        ObjectNode extraField = ((ObjectNode) independentlyDecoded).deepCopy().put("unexpected", true);
        check("summary-oracle-rejects-extra-field", !exactSummary(extraField, success));
        check("summary-committed-visible-on-independent-connection",
                exactSummary(independentlyDecoded, success));
        JsonNode detail = (JsonNode) store(direct).getRunDetails(successful).get("resultSummary");
        check("new-store-detail-reads-seven-fields", exactSummary(detail, success));
        Timestamp first = independent.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, successful);
        record(store, successful, success.deepCopy());
        check("same-summary-idempotent-preserves-time", first.equals(independent.queryForObject("SELECT create_time FROM t_etl_run_result WHERE id=?", Timestamp.class, successful)));
        expectCode("ETL_RESULT_SUMMARY_CONFLICT", 409, () -> record(store, successful, unknown));
        String reserved = runs.get("unknown");
        String reservedHash = (String) store.getRun(reserved).get("snapshotHash");
        expectCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultSummary(reserved, 3L, reservedHash, unknown));
        expectCode("ETL_STATE_CONFLICT", 409, () -> store.recordResultSummary(reserved, 2L, repeat('b', 64), unknown));
        check("fenced-result-did-not-write", independent.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, reserved) == 0);
        record(store, reserved, unknown);
        check("unknown-observation-preserves-reservation", independent.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=?", Integer.class, reserved) == 1
                && "COMMIT_OUTCOME_UNKNOWN".equals(store.getRun(reserved).get("status")));

        String rollback = runs.get("rollback");
        FailingAfterInsertJdbcTemplate failing = new FailingAfterInsertJdbcTemplate(business);
        EtlFlowStore failingStore = new EtlFlowStore(failing, new DataSourceTransactionManager(business), JSON);
        expectCode("ETL_STORE_UNAVAILABLE", 503, () -> record(failingStore, rollback, failed));
        check("failure-was-after-real-insert", failing.inserted && failing.pendingRows == 1);
        check("post-insert-failure-really-rolled-back", independent.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, rollback) == 0);

        String sameRun = runs.get("same");
        List<String> same = concurrent(() -> resultOf(() -> record(store(business), sameRun, failed.deepCopy())),
                () -> resultOf(() -> record(store(business), sameRun, failed.deepCopy())));
        check("concurrent-identical-results-one-row-two-successes", Collections.frequency(same, "stored") == 2
                && independent.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, sameRun) == 1);
        String different = runs.get("different");
        List<String> conflict = concurrent(() -> resultOf(() -> record(store(business), different, failed.deepCopy())),
                () -> resultOf(() -> record(store(business), different, otherFailure.deepCopy())));
        check("concurrent-different-results-one-conflict-one-row", Collections.frequency(conflict, "stored") == 1
                && Collections.frequency(conflict, "ETL_RESULT_SUMMARY_CONFLICT") == 1
                && independent.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, different) == 1);
        check("all-result-operations-preserve-six-control-tables", before.equals(controls(independent, direct)));
        check("stored-result-identity-bound", independent.queryForObject("SELECT execution_generation FROM t_etl_run_result WHERE id=?", Long.class, successful) == 2L
                && store.getRun(successful).get("snapshotHash").equals(independent.queryForObject("SELECT snapshot_hash FROM t_etl_run_result WHERE id=?", String.class, successful)));
        check("internal-run-read-has-no-observation", !store.getRun(successful).containsKey("resultSummary"));
        String original = jdbc.queryForObject("SELECT summary_json FROM t_etl_run_result WHERE id=?", String.class, successful);
        jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?", "{}", successful);
        expectCode("ETL_RESULT_SUMMARY_CORRUPT", 503, () -> store.getRunDetails(successful));
        check("corrupt-observation-does-not-break-internal-authority", "SUCCEEDED".equals(store.getRun(successful).get("status")));
        jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?", original, successful);
        JsonNode restored = (JsonNode) store.getRunDetails(successful).get("resultSummary");
        check("restored-synthetic-observation-readable", exactSummary(restored, success));
    }

    private static void summaryOracleAcceptance() throws Exception {
        ObjectNode expected = observation("SUCCEEDED", "NONE", "COMMITTED");
        ObjectNode decoded = (ObjectNode) JSON.readTree(JSON.writeValueAsBytes(expected));
        ObjectNode normalized = EtlResultSummary.read(decoded.toString());
        check("oracle-reproduces-int-long-node-inequality", !expected.equals(decoded)
                && expected.get("readRows").isLong() && decoded.get("readRows").isInt());
        check("oracle-accepts-parsed-integral-values", exactSummary(decoded, expected));
        check("oracle-accepts-production-detail-normalization", exactSummary(normalized, expected));
        String[] fields = {"status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"};
        for (String field : fields) {
            ObjectNode missing = decoded.deepCopy();
            missing.remove(field);
            check("oracle-rejects-missing-" + field, !exactSummary(missing, expected));
            ObjectNode changed = decoded.deepCopy();
            if (expected.get(field).isTextual()) { changed.put(field, "DIFFERENT"); }
            else { changed.put(field, expected.get(field).longValue() + 1L); }
            check("oracle-rejects-changed-" + field, !exactSummary(changed, expected));
        }
        check("oracle-rejects-extra-field", !exactSummary(decoded.deepCopy().put("unexpected", true), expected));
        check("oracle-rejects-fractional-counter", !exactSummary(decoded.deepCopy().put("readRows", 7.0), expected));
        check("oracle-rejects-text-counter", !exactSummary(decoded.deepCopy().put("readRows", "7"), expected));
        check("oracle-rejects-negative-counter", !exactSummary(decoded.deepCopy().put("readRows", -1L), expected));
        ObjectNode overflow = decoded.deepCopy();
        overflow.set("readRows", JSON.getNodeFactory().numberNode(new java.math.BigInteger("9223372036854775808")));
        check("oracle-rejects-overflow-counter", !exactSummary(overflow, expected));
        ObjectNode large = expected.deepCopy().put("readRows", Long.MAX_VALUE);
        check("oracle-preserves-exact-long-max", exactSummary(JSON.readTree(large.toString()), large));
        check("oracle-rejects-null", !exactSummary(null, expected));
    }

    private static boolean exactSummary(JsonNode actual, ObjectNode expected) {
        if (actual == null || !actual.isObject() || actual.size() != 7) { return false; }
        String[] fields = {"status", "code", "targetState", "readRows", "batchedRows", "valueBytes", "elapsedMillis"};
        for (String field : fields) {
            JsonNode value = actual.get(field);
            JsonNode wanted = expected.get(field);
            if (value == null || wanted == null) { return false; }
            if ("readRows".equals(field) || "batchedRows".equals(field)
                    || "valueBytes".equals(field) || "elapsedMillis".equals(field)) {
                if (!value.isIntegralNumber() || !value.canConvertToLong()
                        || value.longValue() != wanted.longValue() || value.longValue() < 0L) { return false; }
            } else if (!value.isTextual() || !value.equals(wanted)) { return false; }
        }
        java.util.Iterator<String> names = actual.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            boolean known = false;
            for (String expectedField : fields) { if (expectedField.equals(field)) { known = true; break; } }
            if (!known) { return false; }
        }
        return actual.get("batchedRows").longValue() <= actual.get("readRows").longValue();
    }

    private static String createRun(EtlFlowStore store, String phase) throws Exception {
        ObjectNode definition = (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(7L, UUID.randomUUID().toString(), "Synthetic summary fixture", "", definition).get("id");
        String version = (String) store.publish(7L, flow, 1L, UUID.randomUUID().toString(), graph -> {
            ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 1);
            snapshot.set("definition", graph.deepCopy());
            snapshot.putArray("connections");
            snapshot.putArray("targetKeys").add(repeat('a', 32) + flow.replace("-", ""));
            return snapshot;
        }).get("id");
        String run = (String) store.createRun(7L, flow, version, UUID.randomUUID().toString(), () -> { }).get("id");
        store.transitionRun(run, 1L, "QUEUED", "STARTING", NONE);
        if ("FAILED".equals(phase)) {
            store.transitionRun(run, 2L, "STARTING", "FAILED", NO_WRITE_ATTEMPT_CONFIRMED);
        } else {
            store.transitionRun(run, 2L, "STARTING", "RUNNING", NONE);
            if ("COMMIT_OUTCOME_UNKNOWN".equals(phase)) {
                store.transitionRun(run, 2L, "RUNNING", phase, NONE);
            } else {
                store.transitionRun(run, 2L, "RUNNING", "COMMITTING", NONE);
                store.transitionRun(run, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
            }
        }
        return run;
    }

    private static void assertDatabaseIdentity(DataSource ds, ManagementDatabasePlatform platform, String expectedDb, String expectedUrl) throws Exception {
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(platform == ManagementDatabasePlatform.POSTGRESQL ? "SELECT current_database()" : "SELECT DATABASE()")) {
            check("actual-database-identity-before-write", rows.next() && expectedDb.equals(rows.getString(1)));
            String actualUrl = connection.getMetaData().getURL();
            check("actual-jdbc-target-matches-explicit-loopback-binding", actualUrl.split("\\?", 2)[0].equals(expectedUrl.split("\\?", 2)[0]));
        }
    }

    private static Map<String, List<Map<String, Object>>> controls(JdbcTemplate jdbc, DataSource ds) throws Exception {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (String table : TABLES) {
            if (tableExists(ds, table)) { result.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id")); }
        }
        return result;
    }

    private static ObjectMapper rowEvidenceMapper() {
        SimpleModule timestamps = new SimpleModule();
        timestamps.addSerializer(Timestamp.class, new JsonSerializer<Timestamp>() {
            @Override
            public void serialize(Timestamp value, JsonGenerator output, SerializerProvider serializers)
                    throws java.io.IOException {
                // The default Date serializer loses Timestamp nanoseconds. Retain type and exact instant.
                output.writeStartObject();
                output.writeStringField("jdbcTemporalType", "java.sql.Timestamp");
                output.writeNumberField("epochSecond", value.toInstant().getEpochSecond());
                output.writeNumberField("nano", value.getNanos());
                output.writeEndObject();
            }
        });
        return new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(timestamps);
    }

    static ArrayNode rowEvidence(Map<String, List<Map<String, Object>>> rows) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            result.add(JSON.createObjectNode().put("table", entry.getKey()).put("rows", entry.getValue().size())
                    .put("sha256", hex(MessageDigest.getInstance("SHA-256").digest(ROW_EVIDENCE_JSON.writeValueAsBytes(entry.getValue())))));
        }
        return result;
    }

    private static JsonNode metadata(DataSource ds) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        try (Connection c = ds.getConnection()) {
            DatabaseMetaData meta = c.getMetaData();
            for (String table : Arrays.asList("t_etl_flow", "t_etl_flow_version", "t_etl_run", "t_etl_step_run", "t_etl_request", "t_etl_target_lock", "t_etl_run_result", "t_management_schema_version")) {
                try (ResultSet columns = meta.getColumns(c.getCatalog(), c.getSchema(), table, null)) {
                    while (columns.next()) { result.add(JSON.createObjectNode().put("table", table).put("column", columns.getString("COLUMN_NAME"))
                            .put("type", columns.getInt("DATA_TYPE")).put("size", columns.getInt("COLUMN_SIZE")).put("nullable", columns.getInt("NULLABLE"))); }
                }
            }
        }
        return result;
    }

    private static boolean tableExists(DataSource ds, String table) throws Exception {
        try (Connection c = ds.getConnection(); ResultSet rows = c.getMetaData().getTables(c.getCatalog(), c.getSchema(), table, new String[]{"TABLE"})) {
            return rows.next();
        }
    }
    private static String ownerState(JdbcTemplate jdbc, ManagementDatabasePlatform platform) throws Exception {
        String namespace;
        try (Connection connection = jdbc.getDataSource().getConnection()) {
            namespace = platform == ManagementDatabasePlatform.MYSQL
                    ? "`" + connection.getCatalog().replace("`", "``") + "`."
                    : "sql_manager_guard.";
        }
        return jdbc.queryForObject("SELECT state FROM " + namespace
                + "t_runtime_owner WHERE scope='management-runtime-v1'", String.class);
    }
    private static String resource(ManagementDatabasePlatform platform) throws Exception {
        try (InputStream input = new ClassPathResource("sql/schema-" + (platform == ManagementDatabasePlatform.POSTGRESQL ? "postgresql" : "mysql") + ".sql").getInputStream();
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) { bytes.write(buffer, 0, n); }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    private static void script(DataSource ds, String sql) {
        new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8))).execute(ds);
    }
    private static DriverManagerDataSource source(String url, String user, String password) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setUrl(url); ds.setUsername(user); ds.setPassword(password); return ds;
    }
    private static String url(ManagementDatabasePlatform platform, int port, String db) {
        return platform == ManagementDatabasePlatform.POSTGRESQL
                ? "jdbc:postgresql://127.0.0.1:" + port + "/" + db + "?connectTimeout=2&socketTimeout=10"
                : "jdbc:mysql://127.0.0.1:" + port + "/" + db + "?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=2000&socketTimeout=10000&serverTimezone=UTC";
    }
    private static void waitForReady(DataSource source) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (true) {
            try (Connection ignored = source.getConnection()) { return; }
            catch (java.sql.SQLException unavailable) {
                String state = unavailable.getSQLState();
                if (state != null && state.startsWith("28")) { throw new IllegalStateException("NEW_FIXTURE_AUTHENTICATION_REFUSED"); }
                if (System.nanoTime() >= deadline) { throw new IllegalStateException("NEW_FIXTURE_READINESS_TIMEOUT"); }
                Thread.sleep(500);
            }
        }
    }
    private static EtlFlowStore store(DataSource ds) { return new EtlFlowStore(new JdbcTemplate(ds), new DataSourceTransactionManager(ds), JSON); }
    private static void record(EtlFlowStore store, String run, JsonNode summary) { store.recordResultSummary(run, 2L, (String) store.getRun(run).get("snapshotHash"), summary); }
    private static ObjectNode observation(String state, String code, String target) {
        return JSON.createObjectNode().put("status", state).put("code", code).put("targetState", target).put("readRows", 7L).put("batchedRows", 5L).put("valueBytes", 32L).put("elapsedMillis", 11L);
    }
    private static void expectCode(String code, int status, Runnable call) {
        try { call.run(); throw new AssertionError("EXPECTED_SAFE_REJECTION"); }
        catch (EtlFlowException failure) { check("safe-rejection-" + code, code.equals(failure.getCode()) && status == failure.getStatus() && failure.getCause() == null); }
    }
    private static String resultOf(Runnable call) {
        try { call.run(); return "stored"; }
        catch (EtlFlowException failure) { return failure.getCode(); }
    }
    @SafeVarargs
    private static List<String> concurrent(Callable<String>... actions) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(actions.length);
        CountDownLatch ready = new CountDownLatch(actions.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> action : actions) { futures.add(executor.submit(() -> { ready.countDown(); if (!start.await(5, TimeUnit.SECONDS)) { throw new IllegalStateException("START_BARRIER_TIMEOUT"); } return action.call(); })); }
            if (!ready.await(5, TimeUnit.SECONDS)) { throw new IllegalStateException("READY_BARRIER_TIMEOUT"); }
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) { results.add(future.get(30, TimeUnit.SECONDS)); }
            return results;
        } finally { executor.shutdownNow(); }
    }
    private static String env(String name) { String value = System.getenv(name); require(value != null && !value.isEmpty(), "REQUIRED_ENV_MISSING"); return value; }
    private static String repeat(char c, int length) { char[] text = new char[length]; Arrays.fill(text, c); return new String(text); }
    private static String hex(byte[] bytes) { StringBuilder result = new StringBuilder(); for (byte value : bytes) { result.append(String.format(Locale.ROOT, "%02x", value & 255)); } return result.toString(); }
    private static void require(boolean value, String code) { if (!value) { throw new IllegalStateException(code); } }
    private static void check(String name, boolean value) {
        CHECKS.add(JSON.createObjectNode().put("engine", activeEngine).put("scenario", activeScenario).put("name", name).put("passed", value));
        if (!value) { throw new AssertionError("ACCEPTANCE_CHECK_FAILED"); }
    }
    private static final class FailingAfterInsertJdbcTemplate extends JdbcTemplate {
        boolean inserted;
        int pendingRows;
        FailingAfterInsertJdbcTemplate(DataSource source) { super(source); }
        @Override public int update(String sql, Object... args) {
            int changed = super.update(sql, args);
            if (sql.toUpperCase(Locale.ROOT).contains("INSERT INTO T_ETL_RUN_RESULT")) {
                inserted = true;
                pendingRows = queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Integer.class, args[0]);
                throw new DataAccessResourceFailureException("simulated-post-insert-summary-failure");
            }
            return changed;
        }
    }
}
