package com.sqlmanager.service.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.OperationLog;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.OperationLogMapper;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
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

    public Map<String, Object> execute(Long userId, String clientIp, ExecuteRequest req) throws Exception {
        if (req == null || req.getDatasourceId() == null) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        DataSource ds = requireDataSource(req.getDatasourceId());
        String effectiveSql = req.getSql();
        if (req.isExplain() && effectiveSql != null && !effectiveSql.trim().toUpperCase(Locale.ROOT).startsWith("EXPLAIN")) {
            effectiveSql = "EXPLAIN " + effectiveSql.trim();
        }
        SqlWorkbenchGuard.GuardDecision decision = SqlWorkbenchGuard.validate(
                effectiveSql, req.isAllowWrite(), req.getMaxRows(), req.getTimeoutSeconds(), false);

        long startMs = System.currentTimeMillis();
        String historyId = UUID.randomUUID().toString();
        try (Connection conn = connectionFactory.getConnection(ds)) {
            if (!req.isAllowWrite()) {
                try {
                    conn.setReadOnly(true);
                } catch (Exception ignored) {
                    // Some JDBC drivers do not support setReadOnly(true)
                }
            }
            if (req.getSchemaName() != null && !req.getSchemaName().trim().isEmpty()) {
                try {
                    conn.setSchema(req.getSchemaName().trim());
                } catch (Exception ignored) {
                    // Some drivers use catalog instead of schema
                }
            }

            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(decision.timeoutSeconds);
                if (decision.readOnly) {
                    stmt.setMaxRows(decision.maxRows + 1);
                }
                boolean hasResultSet = stmt.execute(decision.normalizedSql);
                long durationMs = System.currentTimeMillis() - startMs;

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("historyId", historyId);
                result.put("statementType", decision.statementType);
                result.put("readOnly", decision.readOnly);
                result.put("durationMs", durationMs);

                long rowCount;
                if (hasResultSet) {
                    try (ResultSet rs = stmt.getResultSet()) {
                        ResultSetMetaData meta = rs.getMetaData();
                        int colCount = meta.getColumnCount();
                        List<Map<String, Object>> columns = new ArrayList<>(colCount);
                        for (int i = 1; i <= colCount; i++) {
                            Map<String, Object> col = new LinkedHashMap<>();
                            col.put("name", meta.getColumnName(i));
                            col.put("label", meta.getColumnLabel(i));
                            col.put("typeName", meta.getColumnTypeName(i));
                            columns.add(col);
                        }
                        List<Map<String, Object>> rows = new ArrayList<>();
                        boolean truncated = false;
                        while (rs.next()) {
                            if (rows.size() >= decision.maxRows) {
                                truncated = true;
                                break;
                            }
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= colCount; i++) {
                                String label = meta.getColumnLabel(i);
                                Object val = rs.getObject(i);
                                row.put(label, val == null ? null : String.valueOf(val));
                            }
                            rows.add(row);
                        }
                        rowCount = rows.size();
                        result.put("columns", columns);
                        result.put("rows", rows);
                        result.put("rowCount", rowCount);
                        result.put("truncated", truncated);
                    }
                } else {
                    int affected = stmt.getUpdateCount();
                    rowCount = Math.max(0, affected);
                    result.put("columns", Collections.emptyList());
                    result.put("rows", Collections.emptyList());
                    result.put("affectedRows", rowCount);
                    result.put("rowCount", rowCount);
                    result.put("truncated", false);
                }

                recordHistory(historyId, userId, ds.getId(), req.getSchemaName(), decision.normalizedSql,
                        decision.statementType, req.isAllowWrite(), "SUCCESS", rowCount, durationMs, null);
                recordAudit(userId, clientIp, "WORKBENCH_SQL_" + decision.statementType,
                        "datasource:" + ds.getId(),
                        "status=SUCCESS, rows=" + rowCount + ", durationMs=" + durationMs);
                return result;
            }
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - startMs;
            recordHistory(historyId, userId, ds.getId(), req.getSchemaName(), decision.normalizedSql,
                    decision.statementType, req.isAllowWrite(), "FAILED", 0L, durationMs, ex.getMessage());
            recordAudit(userId, clientIp, "WORKBENCH_SQL_" + decision.statementType,
                    "datasource:" + ds.getId(),
                    "status=FAILED, error=" + truncate(ex.getMessage(), 300));
            throw ex;
        }
    }

    public Map<String, Object> export(Long userId, String clientIp, ExportRequest req) throws Exception {
        if (req == null || req.getDatasourceId() == null) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        DataSource ds = requireDataSource(req.getDatasourceId());
        SqlWorkbenchGuard.GuardDecision decision = SqlWorkbenchGuard.validate(
                req.getSql(), false, req.getMaxRows(), req.getTimeoutSeconds(), true);
        String format = req.getFormat() == null ? "CSV" : req.getFormat().trim().toUpperCase(Locale.ROOT);
        if (!"CSV".equals(format) && !"JSON".equals(format)) {
            throw new IllegalArgumentException("Unsupported export format: " + format);
        }

        List<String> headers = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = connectionFactory.getConnection(ds)) {
            try {
                conn.setReadOnly(true);
            } catch (Exception ignored) {
                // ignore
            }
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(decision.timeoutSeconds);
                stmt.setMaxRows(decision.maxRows);
                try (ResultSet rs = stmt.executeQuery(decision.normalizedSql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    for (int i = 1; i <= colCount; i++) {
                        headers.add(meta.getColumnLabel(i));
                    }
                    while (rs.next() && rows.size() < decision.maxRows) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            Object val = rs.getObject(i);
                            row.put(headers.get(i - 1), val == null ? null : String.valueOf(val));
                        }
                        rows.add(row);
                    }
                }
            }
        }

        String content;
        String contentType;
        String fileName;
        if ("JSON".equals(format)) {
            content = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rows);
            contentType = "application/json;charset=UTF-8";
            fileName = "workbench-export.json";
        } else {
            StringBuilder csv = new StringBuilder();
            for (int i = 0; i < headers.size(); i++) {
                if (i > 0) csv.append(',');
                csv.append(escapeCsv(headers.get(i)));
            }
            csv.append('\n');
            for (Map<String, Object> row : rows) {
                for (int i = 0; i < headers.size(); i++) {
                    if (i > 0) csv.append(',');
                    Object v = row.get(headers.get(i));
                    csv.append(v == null ? "" : escapeCsv(String.valueOf(v)));
                }
                csv.append('\n');
            }
            content = csv.toString();
            contentType = "text/csv;charset=UTF-8";
            fileName = "workbench-export.csv";
        }

        recordAudit(userId, clientIp, "WORKBENCH_SQL_EXPORT", "datasource:" + ds.getId(),
                "format=" + format + ", rows=" + rows.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", format);
        out.put("fileName", fileName);
        out.put("contentType", contentType);
        out.put("rowCount", rows.size());
        out.put("content", content);
        return out;
    }

    public Map<String, Object> listHistory(Long userId, Long datasourceId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, pageSize));
        int offset = (safePage - 1) * safeSize;

        List<Object> params = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        if (userId != null) {
            where.append(" AND user_id = ? ");
            params.add(userId);
        }
        if (datasourceId != null) {
            where.append(" AND datasource_id = ? ");
            params.add(datasourceId);
        }

        try {
            Long total = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sql_query_history" + where, params.toArray(), Long.class);
            List<Object> listParams = new ArrayList<>(params);
            listParams.add(safeSize);
            listParams.add(offset);
            List<Map<String, Object>> records = jdbcTemplate.queryForList(
                    "SELECT id, user_id, datasource_id, schema_name, sql_text, statement_type, allow_write, "
                            + "status, row_count, duration_ms, error_message, created_at "
                            + "FROM sql_query_history" + where
                            + " ORDER BY created_at DESC LIMIT ? OFFSET ?",
                    listParams.toArray());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("total", total == null ? 0L : total);
            res.put("page", safePage);
            res.put("pageSize", safeSize);
            res.put("records", records);
            return res;
        } catch (Exception ex) {
            log.warn("sql_query_history query failed (v10 migration may not be applied): {}", ex.getMessage());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("total", 0L);
            res.put("page", safePage);
            res.put("pageSize", safeSize);
            res.put("records", Collections.emptyList());
            return res;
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
            log.warn("sql_saved_snippets query failed: {}", ex.getMessage());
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

        Map<String, Object> sourceConfig = new LinkedHashMap<>();
        sourceConfig.put("datasourceId", ds.getId());
        sourceConfig.put("datasourceName", ds.getName());
        sourceConfig.put("dbType", ds.getDbType());
        sourceConfig.put("schemaName", schemaName == null ? "" : schemaName);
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

    private void recordHistory(String id, Long userId, Long dsId, String schemaName, String sql,
                               String statementType, boolean allowWrite, String status,
                               long rowCount, long durationMs, String errorMessage) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO sql_query_history (id, user_id, datasource_id, schema_name, sql_text, "
                            + "statement_type, allow_write, status, row_count, duration_ms, error_message, created_at) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    id, userId == null ? 0L : userId, dsId, schemaName, sql, statementType, allowWrite,
                    status, rowCount, durationMs, truncate(errorMessage, 2000), Timestamp.from(Instant.now()));
        } catch (Exception ex) {
            log.debug("Skipping sql_query_history insert: {}", ex.getMessage());
        }
    }

    private void recordAudit(Long userId, String clientIp, String action, String target, String detail) {
        if (operationLogMapper == null) {
            return;
        }
        try {
            OperationLog entry = new OperationLog();
            entry.setUserId(userId == null ? 0L : userId);
            entry.setAction(action);
            entry.setTarget(target);
            entry.setDetail(truncate(detail, 500));
            entry.setIpAddress(clientIp == null ? "127.0.0.1" : clientIp);
            entry.setCreateTime(LocalDateTime.now());
            operationLogMapper.insert(entry);
        } catch (Exception ex) {
            log.debug("Skipping operation_log insert: {}", ex.getMessage());
        }
    }

    private static String escapeCsv(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) return text;
        return text.substring(0, maxLen);
    }
}
