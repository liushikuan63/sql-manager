package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.SqlManagerApplication;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.ManagementLockSession;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.MapPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;

/**
 * Opt-in preview entry, not a JUnit test or production endpoint. Runs the real application,
 * creates only synthetic management records in a fresh process-local H2 database, and
 * exercises the existing authenticated HTTP route. It never starts an ETL worker.
 */
public final class EtlResultSummaryHttpSmoke {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "http://127.0.0.1:9081/sql-manager/api";
    private static final List<ObjectNode> CHECKS = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (args.length != 1) { throw new IllegalArgumentException("SMOKE_EVIDENCE_PATH_REQUIRED"); }
        Path evidence = Paths.get(args[0]);
        if (Files.exists(evidence)) { throw new IllegalStateException("SMOKE_EVIDENCE_ALREADY_EXISTS"); }
        ConfigurableApplicationContext context = null;
        String stage = "isolated-setup";
        try {
            String username = "summary_" + UUID.randomUUID().toString().replace("-", "");
            String password = randomSecret();
            property("server.address", "127.0.0.1");
            property("server.port", "9081");
            String databaseUrl = "jdbc:h2:mem:summary-smoke-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
            property("spring.datasource.url", databaseUrl);
            property("spring.datasource.username", "sa");
            property("spring.datasource.password", "");
            property("spring.sql.init.mode", "always");
            stage = "offline-owner-initialization";
            try (java.sql.Connection fresh = java.sql.DriverManager.getConnection(databaseUrl, "sa", "");
                    java.sql.Statement statement = fresh.createStatement();
                    java.sql.ResultSet tables = statement.executeQuery(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC'")) {
                check("fresh-process-local-h2-has-no-tables", tables.next() && tables.getInt(1) == 0);
            }
            try (ManagementLockSession maintenance = ManagementLockSession.open(
                    ManagementDatabasePlatform.H2, "SINGLE_PROCESS_SMOKE", databaseUrl, "sa", "", 2000)) {
                if (!maintenance.acquire() || !maintenance.proveHeld()) {
                    throw new IllegalStateException("SMOKE_OWNER_SESSION_UNAVAILABLE");
                }
                maintenance.initializeOwner("result-summary-http-smoke",
                        "initialize fresh process-local H2 owner",
                        "fresh random H2 URL with no prior application process");
            }
            property("app.management-database.platform", "H2");
            property("app.management-guard.mode", "SINGLE_PROCESS_SMOKE");
            property("app.schema-migration.enabled", "false");
            property("app.bootstrap.enabled", "true");
            property("app.bootstrap.admin-username", username);
            property("app.bootstrap.admin-password", password);
            property("app.bootstrap.admin-real-name", "Isolated summary smoke");
            property("jwt.secret", randomSecret());
            property("app.security.data-source-encryption-key", randomSecret());
            property("mybatis-plus.configuration.log-impl", "org.apache.ibatis.logging.nologging.NoLoggingImpl");
            // Only allowlisted evidence is emitted; driver/Spring exception messages may contain credentials.
            property("logging.level.root", "OFF");
            property("logging.level.com.sqlmanager", "OFF");
            property("logging.level.com.sqlmanager.engine", "OFF");
            property("spring.main.banner-mode", "off");
            check("no-transaction-test-configuration-in-runtime", EtlResultSummaryHttpSmoke.class.getClassLoader()
                    .getResource("com/sqlmanager/engine/migration/CheckpointManagerTransactionTest$TestConfiguration.class") == null);
            check("no-mockito-in-runtime", EtlResultSummaryHttpSmoke.class.getClassLoader()
                    .getResource("org/mockito/Mockito.class") == null);
            stage = "application-start";
            SpringApplication application = new SpringApplication(SqlManagerApplication.class);
            application.addInitializers(initialized -> {
                Map<String, Object> isolated = new HashMap<>();
                isolated.put("spring.datasource.url", databaseUrl);
                isolated.put("spring.datasource.username", "sa");
                isolated.put("spring.datasource.password", "");
                isolated.put("app.management-database.platform", "H2");
                isolated.put("app.management-guard.mode", "SINGLE_PROCESS_SMOKE");
                initialized.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("resultSummaryHttpSmoke", isolated));
                if (!databaseUrl.equals(initialized.getEnvironment().getProperty("spring.datasource.url"))) {
                    throw new IllegalStateException("SMOKE_MANAGEMENT_DATABASE_CONFIGURATION_MISMATCH");
                }
            });
            context = application.run();
            stage = "authenticated-http-acceptance";
            context.getBean(RuntimeExecutionGate.class).assertReady();
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            EtlFlowStore store = context.getBean(EtlFlowStore.class);
            Long actor = jdbc.queryForObject("SELECT id FROM t_sys_user WHERE username=?", Long.class, username);
            check("schema-v3", jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version", Integer.class) == 3);
            check("minimum-runtime-v3", jdbc.queryForObject("SELECT minimum_runtime_version FROM t_management_schema_version", Integer.class) == 3);
            Response ready = request("GET", "/health/ready", null, null);
            expect("ready", ready, 200, 0);
            ObjectNode login = JSON.createObjectNode().put("username", username).put("password", password);
            Response authenticated = request("POST", "/auth/login", null, login);
            expect("normal-login", authenticated, 200, 0);
            String token = authenticated.body.path("data").path("token").asText();
            check("token-present-not-recorded", !token.isEmpty());

            String absent = terminalRun(store, actor, "absent");
            String recorded = terminalRun(store, actor, "recorded");
            ObjectNode summary = JSON.createObjectNode().put("status", "SUCCEEDED").put("code", "NONE")
                    .put("targetState", "COMMITTED").put("readRows", 7L).put("batchedRows", 5L)
                    .put("valueBytes", 32L).put("elapsedMillis", 11L);
            Map<String, Object> run = store.getRun(recorded);
            store.recordResultSummary(recorded, 2L, (String) run.get("snapshotHash"), summary);

            Response noSummary = request("GET", "/etl/runs/" + absent, token, null);
            expect("detail-without-result", noSummary, 200, 0);
            JsonNode without = noSummary.body.path("data");
            check("explicit-null-under-non-null-jackson", without.has("resultSummary") && without.get("resultSummary").isNull());
            check("no-result-does-not-change-authoritative-success", "SUCCEEDED".equals(without.path("status").asText()));
            Response found = request("GET", "/etl/runs/" + recorded, token, null);
            expect("detail-with-result", found, 200, 0);
            // Compare independently parsed wire JSON, not in-memory IntNode versus LongNode types.
            check("exact-seven-fields-and-values", JSON.readTree(summary.toString()).equals(
                    found.body.path("data").path("resultSummary")));
            check("batched-not-committed", !found.body.path("data").path("resultSummary").has("committedRows"));
            expect("authenticated-missing-route", request("GET", "/__result_summary_nonexistent__", token, null), 404, null);
            expect("anonymous-detail-refused", request("GET", "/etl/runs/" + recorded, null, null), 401, 401);

            jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?", "{}", recorded);
            Response corrupt = request("GET", "/etl/runs/" + recorded, token, null);
            expect("corrupt-result-safe-error", corrupt, 503, 503);
            check("safe-summary-error-key", corrupt.body.toString().contains("ETL_RESULT_SUMMARY_CORRUPT"));
            check("corrupt-details-do-not-break-internal-status", "SUCCEEDED".equals(store.getRun(recorded).get("status")));
            check("no-reservations", !store.hasTargetLocks());
            jdbc.update("UPDATE t_etl_run_result SET summary_json=? WHERE id=?", summary.toString(), recorded);
            expect("restored-synthetic-result-readable", request("GET", "/etl/runs/" + recorded, token, null), 200, 0);
            check("exactly-two-synthetic-runs", jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run", Integer.class) == 2);

            ObjectNode report = JSON.createObjectNode().put("passed", true).put("engine", "H2")
                    .put("guardMode", "SINGLE_PROCESS_SMOKE").put("port", 9081)
                    .put("workerStarted", false).put("externalDataSourceUsed", false);
            report.set("checks", JSON.valueToTree(CHECKS));
            report.set("nullResultSummary", without.get("resultSummary"));
            report.set("recordedResultSummary", found.body.path("data").path("resultSummary"));
            Files.write(evidence, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
            System.out.println("RESULT_SUMMARY_HTTP_ACCEPTANCE " + JSON.writeValueAsString(report));
            // Tomcat remains alive for preview_logs/network inspection; preview_stop owns shutdown.
        } catch (Throwable failure) {
            ObjectNode report = JSON.createObjectNode().put("passed", false)
                    .put("stage", stage).put("failureType", failure.getClass().getName());
            int causeDepth = 0;
            for (Throwable current = failure; current != null && causeDepth < 8;
                    current = current.getCause(), causeDepth++) {
                ObjectNode trace = JSON.createObjectNode().put("type", current.getClass().getName());
                StackTraceElement[] frames = current.getStackTrace();
                com.fasterxml.jackson.databind.node.ArrayNode traceFrames = trace.putArray("frames");
                for (int i = 0; i < Math.min(16, frames.length); i++) {
                    StackTraceElement frame = frames[i];
                    traceFrames.add(frame.getClassName() + "#" + frame.getMethodName()
                            + ":" + frame.getLineNumber());
                }
                report.withArray("failureTrace").add(trace);
            }
            report.set("checks", JSON.valueToTree(CHECKS));
            Files.write(evidence, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
            System.err.println("RESULT_SUMMARY_HTTP_ACCEPTANCE_FAILED " + report);
            if (context != null) { context.close(); }
            System.exit(1);
        }
    }

    private static String terminalRun(EtlFlowStore store, Long actor, String key) throws Exception {
        ObjectNode definition = (ObjectNode) JSON.readTree("{\"protocolVersion\":1,\"nodes\":[{\"id\":\"source\",\"kind\":\"JDBC_SOURCE\",\"config\":{}},{\"id\":\"sink\",\"kind\":\"JDBC_SINK\",\"config\":{}}],\"edges\":[]}");
        String flow = (String) store.create(actor, "create-" + key, "Summary HTTP smoke", "", definition).get("id");
        String version = (String) store.publish(actor, flow, 1L, "publish-" + key, graph -> {
            ObjectNode frozen = JSON.createObjectNode().put("protocolVersion", 1);
            frozen.set("definition", graph.deepCopy());
            frozen.putArray("connections");
            frozen.putArray("targetKeys").add(flow.replace("-", "") + flow.replace("-", ""));
            return frozen;
        }).get("id");
        String id = (String) store.createRun(actor, flow, version, "run-" + key, () -> { }).get("id");
        store.transitionRun(id, 1L, "QUEUED", "STARTING", NONE);
        store.transitionRun(id, 2L, "STARTING", "RUNNING", NONE);
        store.transitionRun(id, 2L, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(id, 2L, "COMMITTING", "SUCCEEDED", COMMIT_CONFIRMED);
        return id;
    }

    private static Response request(String method, String path, String token, JsonNode body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setInstanceFollowRedirects(false);
        if (token != null) { connection.setRequestProperty("Authorization", "Bearer " + token); }
        try {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) { out.write(JSON.writeValueAsBytes(body)); }
            }
            int status = connection.getResponseCode();
            String contentType = connection.getContentType();
            boolean json = contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("json");
            try (InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while (input != null && (count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 65536) { throw new IllegalStateException("SMOKE_RESPONSE_TOO_LARGE"); }
                    bytes.write(buffer, 0, count);
                }
                // A missing route may be a container HTML error page. Do not retain its raw body.
                // API assertions with a business code below still require a JSON object.
                JsonNode parsed = json ? JSON.readTree(bytes.toByteArray()) : JSON.getNodeFactory().nullNode();
                return new Response(status, parsed == null ? JSON.getNodeFactory().nullNode() : parsed,
                        bytes.size() == 0 ? "EMPTY" : json ? "JSON" : "NON_JSON");
            }
        } finally { connection.disconnect(); }
    }

    private static void expect(String name, Response response, int status, Integer code) {
        boolean passed = response.status == status && (code == null
                || ("JSON".equals(response.bodyFormat) && response.body.isObject()
                    && response.body.path("code").asInt(-1) == code));
        ObjectNode result = JSON.createObjectNode().put("name", name).put("passed", passed)
                .put("httpStatus", response.status).put("expectedHttpStatus", status)
                .put("responseBodyFormat", response.bodyFormat);
        if (response.body.has("code") && response.body.path("code").canConvertToInt()) {
            result.put("responseCode", response.body.path("code").asInt());
        }
        if (code != null) { result.put("expectedCode", code); }
        CHECKS.add(result);
        if (!passed) { throw new AssertionError(name); }
    }
    private static void check(String name, boolean passed) {
        CHECKS.add(JSON.createObjectNode().put("name", name).put("passed", passed));
        if (!passed) { throw new AssertionError(name); }
    }
    private static void property(String key, String value) { System.setProperty(key, value); }
    private static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
    private static final class Response {
        final int status;
        final JsonNode body;
        final String bodyFormat;
        Response(int status, JsonNode body, String bodyFormat) {
            this.status = status;
            this.body = body;
            this.bodyFormat = bodyFormat;
        }
    }
}
