package com.sqlmanager.service.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.dialect.DatabaseDialectFamily;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.ManagementDatabasePlatform;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.OperationLog;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.OperationLogMapper;
import com.sqlmanager.service.etl.QuerySqlContract;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Interactive SQL Workbench execution, export, history, saved snippets, and ETL draft conversion (P4-B1).
 */
@Slf4j
@Service
public class SqlWorkbenchService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DataSourceMapper dataSourceMapper;
    private final JdbcConnectionFactory connectionFactory;
    private final JdbcTemplate jdbcTemplate;
    private final OperationLogMapper operationLogMapper;

    public SqlWorkbenchService(DataSourceMapper dataSourceMapper,
                               JdbcConnectionFactory connectionFactory,
                               JdbcTemplate jdbcTemplate,
                               OperationLogMapper operationLogMapper) {
        this.dataSourceMapper = dataSourceMapper;
        this.connectionFactory = connectionFactory;
        this.jdbcTemplate = jdbcTemplate;
        this.operationLogMapper = operationLogMapper;
    }

    @Data
    public static class ExecuteRequest {
        private Long datasourceId;
        private String schemaName;
        private String sql;
        private boolean allowWrite;
        private Integer maxRows;
        private Integer timeoutSeconds;
        private boolean explain;
        private boolean saveHistory;
    }

    @Data
    public static class ExportRequest {
        private Long datasourceId;
        private String schemaName;
        private String sql;
        private String format; // CSV or JSON
        private Integer maxRows;
        private Integer timeoutSeconds;
    }

    @Data
    public static class SnippetRequest {
        private String id;
        private Long datasourceId;
        private String title;
        private String description;
        private String sqlText;
        private List<String> tags;
        private boolean shared;
    }

    @Autowired
    private RuntimeExecutionGate executionGate;

    @Autowired
    private ManagementDatabasePlatform managementPlatform;

    @Value("${workbench.history.retention-days:7}")
    private int retentionDays = 7;

    private int historyDays() {
        return Math.max(1, Math.min(retentionDays, 365));
    }

    private final AtomicLong historyFailures = new AtomicLong();
    private final AtomicLong auditFailures = new AtomicLong();
    private final AtomicLong historyBackloggedSweeps = new AtomicLong();

    public long getHistoryFailureCount() { return historyFailures.get(); }
    public long getAuditFailureCount() { return auditFailures.get(); }
    public long getHistoryBackloggedSweepCount() { return historyBackloggedSweeps.get(); }

    /** Never carry a JDBC exception, request token or SQL fragment across the service boundary. */
    public static final class WorkbenchFailure extends RuntimeException {
        public final int code;
        public final String correlationId;
        public final String messageKey;

        private WorkbenchFailure(int code, String correlationId, String messageKey) {
            super("Workbench request failed; correlationId=" + correlationId);
            this.code = code;
            this.correlationId = correlationId;
            this.messageKey = messageKey;
        }
    }

    public Map<String, Object> execute(Long userId, String clientIp, ExecuteRequest req) throws Exception {
        return run(userId, clientIp, req, null);
    }

    public Map<String, Object> export(Long userId, String clientIp, ExportRequest req) throws Exception {
        ExecuteRequest query = new ExecuteRequest();
        if (req != null) {
            query.setDatasourceId(req.getDatasourceId());
            query.setSchemaName(req.getSchemaName());
            query.setMaxRows(req.getMaxRows());
            query.setTimeoutSeconds(req.getTimeoutSeconds());
            query.setSql(req.getSql());
        }
        String format = req == null || req.getFormat() == null ? "CSV" : req.getFormat().trim().toUpperCase(Locale.ROOT);
        return run(userId, clientIp, query, format);
    }

    private Map<String, Object> run(Long userId, String clientIp, ExecuteRequest req, String format) {
        String id = UUID.randomUUID().toString();
        long started = System.nanoTime();
        Long dsId = req == null ? null : req.getDatasourceId();
        String action = format == null ? "WORKBENCH_SQL_EXECUTE" : "WORKBENCH_SQL_EXPORT";
        SqlWorkbenchGuard.GuardDecision decision = null;
        String type = "OTHER";
        try {
            if (dsId == null || (format != null && !"CSV".equals(format) && !"JSON".equals(format))) {
                throw new IllegalArgumentException();
            }
            if (req.isSaveHistory() && (userId == null || userId <= 0)) {
                throw new WorkbenchFailure(403, id, "dfWorkbench.forbidden");
            }
            String sql = req.getSql();
            if (req.isExplain() && sql != null && !sql.trim().toUpperCase(Locale.ROOT).startsWith("EXPLAIN")) {
                sql = "EXPLAIN " + sql.trim();
            }
            decision = SqlWorkbenchGuard.validate(sql, req.isAllowWrite(), req.getMaxRows(),
                    req.getTimeoutSeconds(), format != null);
            // The guard permits driver-specific verbs in write mode; don't log arbitrary first tokens.
            type = safeStatementType(decision.statementType);
            if (format == null) action = "WORKBENCH_SQL_" + type;
            DataSource ds = requireDataSource(dsId);
            WorkbenchResult result = new WorkbenchResult(decision.maxRows);
            try (Connection conn = connectionFactory.getConnection(ds)) {
                if (!req.isAllowWrite()) {
                    try {
                        conn.setReadOnly(true);
                    } catch (SQLFeatureNotSupportedException unsupported) {
                        // Advisory hint only; the read-only SQL guard above remains mandatory.
                    }
                }
                selectNamespace(conn, ds.getDbType(), req.getSchemaName(), id);
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(decision.timeoutSeconds);
                    if (decision.readOnly) stmt.setMaxRows(decision.maxRows + 1);
                    if (format != null) {
                        try (ResultSet rs = stmt.executeQuery(decision.normalizedSql)) {
                            result.read(rs);
                        }
                    } else if (stmt.execute(decision.normalizedSql)) {
                        try (ResultSet rs = stmt.getResultSet()) {
                            result.read(rs);
                        }
                    } else {
                        result.updated(stmt.getUpdateCount());
                    }
                }
            }
            Map<String, Object> out = result.response(format, JSON);
            long duration = elapsedMs(started);
            out.put("datasourceId", dsId);
            out.put("schemaName", req.getSchemaName());
            out.put("durationMs", duration);
            if (format == null) {
                out.put("statementType", decision.statementType);
                out.put("readOnly", decision.readOnly);
                out.put("historyId", historyId(id));
                out.put("historySaved", req.isSaveHistory() && recordHistory(id, userId, req, type,
                        "SUCCESS", result.rowCount(), duration));
            }
            recordAudit(userId, clientIp, action, dsId, id, "status=SUCCESS, rows=" + result.rowCount()
                    + ", durationMs=" + duration + ", truncated=" + out.get("truncated")
                    + (format == null ? "" : ", format=" + format));
            return out;
        } catch (Exception ex) {
            long duration = elapsedMs(started);
            WorkbenchFailure failure = ex instanceof WorkbenchFailure ? (WorkbenchFailure) ex
                    : ex instanceof IllegalArgumentException ? new WorkbenchFailure(400, id, "dfWorkbench.invalid")
                    : new WorkbenchFailure(500, id, "dfWorkbench.failed");
            if (decision != null && req.isSaveHistory()) {
                recordHistory(id, userId, req, type, "FAILED", 0, duration);
            }
            recordAudit(userId, clientIp, action, dsId, id, "status=FAILED, durationMs=" + duration
                    + ", reason=" + failure.messageKey);
            throw failure;
        }
    }

    private static long elapsedMs(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }

    private static String safeStatementType(String type) {
        switch (type) {
            case "SELECT": case "WITH": case "SHOW": case "DESCRIBE": case "DESC": case "VALUES":
            case "EXPLAIN": case "INSERT": case "UPDATE": case "DELETE": case "MERGE": case "CREATE":
            case "ALTER": case "GRANT": case "REVOKE": return type;
            default: return "OTHER";
        }
    }

    private static void selectNamespace(Connection conn, String dbType, String name, String id) {
        if (name == null || name.isEmpty()) return;
        boolean catalog = DatabaseProductRegistry.familyOf(dbType) == DatabaseDialectFamily.MYSQL
                || (dbType != null && "MARIADB".equalsIgnoreCase(dbType.trim()));
        try {
            if (catalog) conn.setCatalog(name);
            else conn.setSchema(name);
            if (name.equals(catalog ? conn.getCatalog() : conn.getSchema())) return;
        } catch (Exception | AbstractMethodError ignored) {
            // Driver refusal, unsupported API and a silent no-op are all terminal for this request.
        }
        throw new WorkbenchFailure(400, id, "dfWorkbench.namespaceFailed");
    }

    public Map<String, Object> listHistory(Long userId, Long datasourceId, int page, int pageSize) {
        return listHistory(userId, datasourceId, page, pageSize, null);
    }

    public Map<String, Object> listHistory(Long userId, Long datasourceId, int page, int pageSize, String ip) {
        String id = UUID.randomUUID().toString();
        if (userId == null || userId <= 0) {
            recordAudit(userId, ip, "WORKBENCH_HISTORY_READ", datasourceId, id, "status=DENIED");
            throw new WorkbenchFailure(403, id, "dfWorkbench.forbidden");
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, pageSize));
        List<Object> params = new ArrayList<>();
        String where = " WHERE user_id = ? AND created_at > ?";
        params.add(userId);
        try {
            params.add(cutoff());
            if (datasourceId != null) {
                where += " AND datasource_id = ?";
                params.add(datasourceId);
            }
            Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM sql_query_history" + where,
                    params.toArray(), Long.class);
            params.add(safeSize);
            params.add((long) (safePage - 1) * safeSize);
            // Never select legacy error messages: old JDBC diagnostics can include bound values.
            List<Map<String, Object>> databaseRows = jdbcTemplate.queryForList(
                    "SELECT id, user_id, datasource_id, schema_name, sql_text, statement_type, allow_write, "
                            + "status, row_count, duration_ms, created_at, CASE WHEN id LIKE 'wb2-%' "
                            + "THEN error_message ELSE NULL END AS error_message FROM sql_query_history" + where
                            + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?", params.toArray());
            List<Map<String, Object>> records = new ArrayList<>();
            for (Map<String, Object> row : databaseRows) {
                Map<String, Object> record = new LinkedHashMap<>();
                row.forEach((key, value) -> record.put(key.toLowerCase(Locale.ROOT), value));
                records.add(record);
                Object error = record.get("error_message");
                if (error != null && !error.toString().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                    record.put("error_message", null);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", total == null ? 0L : total);
            out.put("page", safePage);
            out.put("pageSize", safeSize);
            out.put("records", records);
            out.put("retentionDays", historyDays());
            recordAudit(userId, ip, "WORKBENCH_HISTORY_READ", datasourceId, id, "status=SUCCESS, rows=" + records.size());
            return out;
        } catch (Exception ex) {
            countFailure(historyFailures, "history.read", id);
            recordAudit(userId, ip, "WORKBENCH_HISTORY_READ", datasourceId, id, "status=FAILED");
            throw new WorkbenchFailure(503, id, "dfWorkbench.failed");
        }
    }

    public List<Map<String, Object>> listSnippets(Long userId, Long datasourceId) {
        try {
            if (datasourceId != null) {
                return jdbcTemplate.queryForList(
                        "SELECT id, user_id, datasource_id, title, description, sql_text, tags_json, shared, created_at, updated_at "
                                + "FROM sql_saved_snippets WHERE (user_id = ? OR shared = TRUE) AND (datasource_id = ? OR datasource_id IS NULL) "
                                + "ORDER BY updated_at DESC",
                        userId, datasourceId);
            }
            return jdbcTemplate.queryForList(
                    "SELECT id, user_id, datasource_id, title, description, sql_text, tags_json, shared, created_at, updated_at "
                            + "FROM sql_saved_snippets WHERE user_id = ? OR shared = TRUE ORDER BY updated_at DESC",
                    userId);
        } catch (Exception ex) {
            log.warn("Workbench snippet list unavailable");
            return Collections.emptyList();
        }
    }

    public Map<String, Object> saveSnippet(Long userId, SnippetRequest req) throws Exception {
        if (req == null || req.getTitle() == null || req.getTitle().trim().isEmpty()) {
            throw new IllegalArgumentException("title is required");
        }
        if (req.getSqlText() == null || req.getSqlText().trim().isEmpty()) {
            throw new IllegalArgumentException("sqlText is required");
        }
        Timestamp now = Timestamp.from(Instant.now());
        String tagsJson = req.getTags() == null ? "[]" : JSON.writeValueAsString(req.getTags());
        String id = (req.getId() != null && !req.getId().trim().isEmpty())
                ? req.getId().trim()
                : UUID.randomUUID().toString();

        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sql_saved_snippets WHERE id = ?", new Object[]{id}, Integer.class);
        if (exists != null && exists > 0) {
            jdbcTemplate.update(
                    "UPDATE sql_saved_snippets SET datasource_id = ?, title = ?, description = ?, sql_text = ?, "
                            + "tags_json = ?, shared = ?, updated_at = ? WHERE id = ? AND user_id = ?",
                    req.getDatasourceId(), req.getTitle().trim(), req.getDescription(), req.getSqlText(),
                    tagsJson, req.isShared(), now, id, userId);
        } else {
            jdbcTemplate.update(
                    "INSERT INTO sql_saved_snippets (id, user_id, datasource_id, title, description, sql_text, "
                            + "tags_json, shared, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    id, userId, req.getDatasourceId(), req.getTitle().trim(), req.getDescription(),
                    req.getSqlText(), tagsJson, req.isShared(), now, now);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("title", req.getTitle().trim());
        out.put("datasourceId", req.getDatasourceId());
        out.put("sqlText", req.getSqlText());
        out.put("shared", req.isShared());
        return out;
    }

    public boolean deleteSnippet(Long userId, String id) {
        int deleted = jdbcTemplate.update(
                "DELETE FROM sql_saved_snippets WHERE id = ? AND user_id = ?", id, userId);
        return deleted > 0;
    }

    /**
     * R8-B11: Real read-only dialect EXPLAIN execution against the target datasource.
     * Rejects non-SELECT/WITH statements via SqlWorkbenchGuard before touching the database.
     */
    public Map<String, Object> explain(Long userId, String clientIp, Long datasourceId,
                                       String schemaName, String sql) throws Exception {
        if (sql == null || sql.trim().isEmpty()) {
            throw new IllegalArgumentException("sql is required");
        }
        String trimmed = sql.trim();
        SqlWorkbenchGuard.GuardDecision preCheck = SqlWorkbenchGuard.validate(trimmed, false, null, null, false);
        if (!"SELECT".equals(preCheck.statementType) && !"WITH".equals(preCheck.statementType)) {
            throw new IllegalArgumentException("EXPLAIN_SELECT_ONLY");
        }
        if (datasourceId == null) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        DataSource ds = requireDataSource(datasourceId);
        String dialect = ds.getDbType() == null ? "" : ds.getDbType().trim().toUpperCase(Locale.ROOT);
        String explainSql;
        if ("POSTGRESQL".equals(dialect) || "POSTGRES".equals(dialect) || "PG".equals(dialect)) {
            explainSql = "EXPLAIN (FORMAT JSON) " + preCheck.normalizedSql;
        } else if ("SQLITE".equals(dialect)) {
            explainSql = "EXPLAIN QUERY PLAN " + preCheck.normalizedSql;
        } else {
            explainSql = "EXPLAIN " + preCheck.normalizedSql;
        }

        ExecuteRequest execReq = new ExecuteRequest();
        execReq.setDatasourceId(datasourceId);
        execReq.setSchemaName(schemaName);
        execReq.setSql(explainSql);
        execReq.setAllowWrite(false);
        execReq.setExplain(false);
        execReq.setMaxRows(500);
        execReq.setTimeoutSeconds(30);
        Map<String, Object> result = execute(userId, clientIp, execReq);
        result.put("explainSql", explainSql);
        result.put("dialect", dialect);
        result.put("readOnly", true);
        return result;
    }

    /**
     * Converts a verified read-only SELECT query into an ETL flow draft (file-dag-v7)
     * with a pre-configured JDBC_SOURCE node.
     */
    public Map<String, Object> convertToEtlDraft(Long datasourceId, String schemaName, String sql) {
        if (datasourceId == null) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        DataSource ds = requireDataSource(datasourceId);
        SqlWorkbenchGuard.GuardDecision decision = SqlWorkbenchGuard.validate(sql, false, null, null, true);
        if (!"MYSQL".equalsIgnoreCase(ds.getDbType()) && !"POSTGRESQL".equalsIgnoreCase(ds.getDbType())) {
            throw new WorkbenchFailure(400, UUID.randomUUID().toString(), "dfWorkbench.etlDialect");
        }
        boolean usesDefaultNamespace;
        try {
            usesDefaultNamespace = QuerySqlContract.workbenchQueryUsesDefaultNamespace(decision.normalizedSql);
        } catch (IllegalArgumentException unsupported) {
            throw new WorkbenchFailure(400, UUID.randomUUID().toString(), "dfWorkbench.etlQuery");
        }
        // QUERY opens a fresh connection with the datasource defaults. Never drop a meaningful
        // catalog/schema selection or rewrite the user's SQL to force it through validation.
        if (usesDefaultNamespace && schemaName != null && !schemaName.isEmpty()) {
            throw new WorkbenchFailure(400, UUID.randomUUID().toString(), "dfWorkbench.etlNamespace");
        }

        Map<String, Object> sourceConfig = new LinkedHashMap<>();
        sourceConfig.put("datasourceId", ds.getId());
        sourceConfig.put("datasourceName", ds.getName());
        sourceConfig.put("dbType", ds.getDbType());
        sourceConfig.put("schemaName", "");
        sourceConfig.put("sourceMode", "QUERY");
        sourceConfig.put("querySql", decision.normalizedSql);

        Map<String, Object> sourceNode = new LinkedHashMap<>();
        sourceNode.put("id", "src_workbench_1");
        sourceNode.put("kind", "JDBC_SOURCE");
        sourceNode.put("label", "SQL Workbench Source");
        sourceNode.put("config", sourceConfig);

        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("schemaVersion", "file-dag-v7");
        draft.put("name", "Workbench ETL - " + ds.getName());
        draft.put("nodes", Collections.singletonList(sourceNode));
        draft.put("edges", Collections.emptyList());
        return draft;
    }

    private DataSource requireDataSource(Long id) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) {
            throw new IllegalArgumentException("DataSource not found: " + id);
        }
        return ds;
    }

    // The prefix distinguishes rows covered by the opt-in policy from pre-upgrade UUIDs.
    private static String historyId(String id) {
        return "wb2-" + id.replace("-", "");
    }

    private boolean recordHistory(String id, Long userId, ExecuteRequest req, String type, String status,
                                  long rows, long duration) {
        try {
            int count = jdbcTemplate.update(
                    "INSERT INTO sql_query_history (id, user_id, datasource_id, schema_name, sql_text, "
                            + "statement_type, allow_write, status, row_count, duration_ms, error_message, created_at) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                    historyId(id), userId, req.getDatasourceId(), req.getSchemaName(), req.getSql(), type,
                    req.isAllowWrite(), status, rows, duration, "FAILED".equals(status) ? id : null);
            if (count == 1) return true;
        } catch (Exception ignored) {
            // Never log exception text: it may contain the entire insert and its arguments.
        }
        countFailure(historyFailures, "history.insert", id);
        return false;
    }

    private void recordAudit(Long userId, String ip, String action, Long datasourceId, String id, String summary) {
        try {
            OperationLog entry = new OperationLog();
            entry.setUserId(userId == null ? 0L : userId);
            entry.setAction(action);
            entry.setTarget(datasourceId == null ? "workbench" : "datasource:" + datasourceId);
            entry.setDetail("wb2:correlationId=" + id + ", " + summary);
            entry.setIpAddress(ip);
            entry.setCreateTime(LocalDateTime.now());
            if (operationLogMapper != null && operationLogMapper.insert(entry) == 1) return;
        } catch (Exception ignored) {
            // An unavailable audit store must not make a committed statement look retryable.
        }
        countFailure(auditFailures, "audit.insert", id);
    }

    private static void countFailure(AtomicLong counter, String operation, String id) {
        log.warn("Workbench recording failed operation={} count={} correlationId={}", operation, counter.incrementAndGet(), id);
    }

    private Timestamp cutoff() {
        // Match the management DB clock used by the insert, even if a backend host's clock drifts.
        Timestamp now = jdbcTemplate.queryForObject("SELECT CURRENT_TIMESTAMP", Timestamp.class);
        if (now == null) throw new IllegalStateException("WORKBENCH_CLOCK_UNAVAILABLE");
        return Timestamp.from(now.toInstant().minus(historyDays(), java.time.temporal.ChronoUnit.DAYS));
    }

    private static final int EXPIRY_BATCH_SIZE = 256;
    private static final int EXPIRY_SWEEP_LIMIT = 8 * EXPIRY_BATCH_SIZE;
    private static final String HISTORY_KEY = "^wb2-[0-9a-f]{32}$";

    // Filter before LIMIT: malformed or legacy ids must neither be deleted nor starve the queue.
    private String expiryPredicate() {
        String match = "id REGEXP ";
        if (managementPlatform == ManagementDatabasePlatform.POSTGRESQL) {
            match = "id COLLATE \"C\" ~ ";
        } else if (managementPlatform == ManagementDatabasePlatform.MYSQL) {
            // A case-insensitive management collation would otherwise accept uppercase ids.
            match = "CONVERT(id USING utf8mb4) COLLATE utf8mb4_bin REGEXP ";
        }
        return "id LIKE 'wb2-%' AND created_at <= ? AND " + match + "'" + HISTORY_KEY + "'";
    }

    /** Read one bounded, oldest-first candidate list. The extra row is a backlog sentinel only. */
    @Scheduled(initialDelay = 60000L, fixedDelay = 3600000L)
    public void expireWorkbenchRecords() {
        if (executionGate == null || !executionGate.isReady()) return;
        try {
            Timestamp until = cutoff();
            String predicate = expiryPredicate();
            List<Map<String, Object>> candidates = jdbcTemplate.queryForList(
                    "SELECT id, created_at FROM sql_query_history WHERE " + predicate
                            + " ORDER BY created_at ASC, id ASC LIMIT ?", until, EXPIRY_SWEEP_LIMIT + 1);
            int limit = Math.min(candidates.size(), EXPIRY_SWEEP_LIMIT);
            int deleted = 0;
            for (int start = 0; start < limit; start += EXPIRY_BATCH_SIZE) {
                int end = Math.min(start + EXPIRY_BATCH_SIZE, limit);
                List<Object> args = new ArrayList<>();
                for (int i = start; i < end; i++) {
                    String key = (String) candidates.get(i).get("id");
                    if (key != null && key.matches(HISTORY_KEY)) args.add(key);
                }
                if (args.isEmpty()) continue;
                String placeholders = String.join(",", Collections.nCopies(args.size(), "?"));
                args.add(until);
                executionGate.assertReady();
                deleted += jdbcTemplate.update("DELETE FROM sql_query_history WHERE id IN (" + placeholders
                        + ") AND " + predicate, args.toArray());
            }
            if (candidates.size() > limit) {
                log.warn("Workbench history.expire.backlog sweeps={} deleted={} oldestRemainingAt={}",
                        historyBackloggedSweeps.incrementAndGet(), deleted, candidates.get(limit).get("created_at"));
            }
        } catch (Exception ignored) {
            countFailure(historyFailures, "history.expire", UUID.randomUUID().toString());
        }
    }
}
